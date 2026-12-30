package org.wip.plugintoolkit.core.utils

import co.touchlab.kermit.Logger
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.io.readString
import kotlinx.io.writeString
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path as NioPath
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

actual object FileUtils {
    private const val IO_BUFFER_SIZE = 8192
    private const val DOWNLOAD_CONNECT_TIMEOUT_MS = 15_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
    private const val DOWNLOAD_MAX_REDIRECTS = 5
    private const val HTTP_OK_MIN = 200
    private const val HTTP_OK_MAX = 299
    private val ALLOWED_DOWNLOAD_SCHEMES = setOf("http", "https")
    private val REDIRECT_STATUS_CODES = setOf(
        HttpURLConnection.HTTP_MOVED_PERM,
        HttpURLConnection.HTTP_MOVED_TEMP,
        HttpURLConnection.HTTP_SEE_OTHER,
        307,
        308
    )
    private val WINDOWS_DRIVE_PREFIX_REGEX = Regex("^[a-zA-Z]:")

    actual val isWindows: Boolean = System.getProperty("os.name", "").lowercase().contains("win")
    actual val isLinux: Boolean = System.getProperty("os.name", "").lowercase().contains("nux")
    actual val isMac: Boolean = System.getProperty("os.name", "").lowercase().contains("mac")

    actual fun copyFile(source: String, destination: String) {
        Logger.d { "Copying file from $source to $destination" }
        val src = Path(source)
        val dst = Path(destination)
        SystemFileSystem.source(src).buffered().use { bufferedSource ->
            SystemFileSystem.sink(dst).buffered().use { bufferedSink ->
                val buffer = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    val read = bufferedSource.readAtMostTo(buffer)
                    if (read == -1) break
                    bufferedSink.write(buffer, 0, read)
                }
            }
        }
    }

    actual fun copyDirectory(source: String, destination: String): Boolean {
        return try {
            val src = File(source)
            val dst = File(destination)
            if (!src.exists()) return false
            src.copyRecursively(dst, overwrite = true)
        } catch (e: Exception) {
            Logger.e(e) { "Failed to copy directory from $source to $destination" }
            false
        }
    }

    actual fun downloadFile(url: String, destination: String): Result<Unit> =
        downloadFile(
            url = url,
            destination = destination,
            connectTimeoutMs = DOWNLOAD_CONNECT_TIMEOUT_MS,
            readTimeoutMs = DOWNLOAD_READ_TIMEOUT_MS
        )

    internal fun downloadFile(
        url: String,
        destination: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): Result<Unit> {
        try {
            require(connectTimeoutMs > 0) { "connectTimeoutMs must be positive" }
            require(readTimeoutMs > 0) { "readTimeoutMs must be positive" }

            var currentUri = parseAndValidateHttpUri(url)
            var redirects = 0
            while (true) {
                val connection = (currentUri.toURL().openConnection() as? HttpURLConnection)
                    ?: throw IllegalArgumentException("URL did not open an HTTP/HTTPS connection: $currentUri")
                try {
                    connection.instanceFollowRedirects = false
                    connection.connectTimeout = connectTimeoutMs
                    connection.readTimeout = readTimeoutMs
                    connection.requestMethod = "GET"

                    val status = connection.responseCode
                    if (status in REDIRECT_STATUS_CODES) {
                        val location = connection.getHeaderField("Location")
                            ?.takeIf { it.isNotBlank() }
                            ?: throw IOException("HTTP redirect ($status) missing Location header for $currentUri")
                        if (redirects >= DOWNLOAD_MAX_REDIRECTS) {
                            throw IOException("Exceeded maximum HTTP redirects ($DOWNLOAD_MAX_REDIRECTS) for $url")
                        }
                        redirects++
                        currentUri = parseAndValidateHttpUri(currentUri.resolve(location).toString())
                        continue
                    }

                    if (status !in HTTP_OK_MIN..HTTP_OK_MAX) {
                        throw IOException("HTTP download failed with status $status for $currentUri")
                    }

                    val dstPath = File(destination).absoluteFile.toPath()
                    val parentPath = dstPath.parent ?: File(".").absoluteFile.toPath()
                    Files.createDirectories(parentPath)
                    val tempPath = parentPath.resolve("${dstPath.fileName}.${UUID.randomUUID()}.tmp")
                    try {
                        connection.inputStream.use { input ->
                            Files.newOutputStream(tempPath).use { output ->
                                val buffer = ByteArray(IO_BUFFER_SIZE)
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    output.write(buffer, 0, read)
                                }
                            }
                        }
                        moveAtomicallyOrReplace(tempPath, dstPath)
                    } catch (ioe: Exception) {
                        try {
                            Files.deleteIfExists(tempPath)
                        } catch (_: Exception) {
                        }
                        throw ioe
                    }
                    return Result.success(Unit)
                } finally {
                    connection.disconnect()
                }
            }
        } catch (e: Exception) {
            Logger.e(e) { "Failed to download file from $url to $destination" }
            return Result.failure(e)
        }
    }

    private fun moveAtomicallyOrReplace(source: NioPath, target: NioPath) {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun parseAndValidateHttpUri(rawUrl: String): URI {
        val uri = URI(rawUrl.trim())
        val scheme = uri.scheme?.lowercase()
        if (scheme !in ALLOWED_DOWNLOAD_SCHEMES) {
            throw IllegalArgumentException(
                "Unsupported URL scheme '$scheme' in downloadFile; only http and https are allowed"
            )
        }
        if (uri.host.isNullOrBlank()) {
            throw IllegalArgumentException("Invalid download URL: missing host in '$rawUrl'")
        }
        return uri
    }

    /**
     * Extracts [source] ZIP archive into [destination] while enforcing:
     * - Real-path target containment and ancestor link inspection (blocking Zip-Slip,
     *   POSIX symlinks, and Windows NTFS directory junctions inside [destination]).
     * - Streaming decompressed byte cap ([maxDecompressedSize]) measured on actual inflated bytes,
     *   never trusting spoofable ZIP header sizes.
     * - Maximum entry count ([maxEntries]).
     * - Central-directory pre-validation and rollback of newly created files/directories on failure
     *   so pre-existing destination files are preserved and partial outputs are not left behind.
     */
    actual fun unzip(
        source: String,
        destination: String,
        maxDecompressedSize: Long,
        maxEntries: Int
    ): Result<Unit> {
        val createdPaths = ArrayDeque<NioPath>()
        return try {
            require(maxDecompressedSize >= 0L) { "maxDecompressedSize must be non-negative" }
            require(maxEntries >= 0) { "maxEntries must be non-negative" }

            val destPath = File(destination).absoluteFile.toPath()
            Files.createDirectories(destPath)
            val realDestPath = destPath.toRealPath()

            Logger.d { "Unzipping $source to $destination" }
            var totalDecompressedBytes = 0L

            ZipFile(source).use { zip ->
                // Pass 1: Pre-validate entry count and every entry's target path before touching disk.
                val validatedEntries = mutableListOf<ValidatedZipEntry>()
                val preScanEntries = zip.entries()
                while (preScanEntries.hasMoreElements()) {
                    val entry = preScanEntries.nextElement()
                    if (validatedEntries.size >= maxEntries) {
                        throw IOException("ZIP archive exceeds maximum allowed entry count ($maxEntries)")
                    }
                    val normalizedSlashes = normalizeAndValidateZipEntryName(entry.name)
                    val isDirectoryEntry = entry.isDirectory || normalizedSlashes.endsWith("/")
                    val targetPath = resolveContainedZipTarget(realDestPath, entry.name, normalizedSlashes)
                    if (!isDirectoryEntry && targetPath == realDestPath) {
                        throw IOException("ZIP file entry cannot overwrite destination root: ${entry.name}")
                    }
                    assertNoEscapingSymlinkOrJunction(realDestPath, targetPath, entry.name)
                    validatedEntries.add(ValidatedZipEntry(entry, targetPath, isDirectoryEntry))
                }

                // Pass 2: Stream extraction while tracking newly created paths for clean rollback.
                val buffer = ByteArray(IO_BUFFER_SIZE)
                for ((entry, targetPath, isDirectoryEntry) in validatedEntries) {
                    assertNoEscapingSymlinkOrJunction(realDestPath, targetPath, entry.name)
                    if (isDirectoryEntry) {
                        createDirectoriesTracked(realDestPath, targetPath, createdPaths, entry.name)
                    } else {
                        val parent = targetPath.parent
                        if (parent != null) {
                            createDirectoriesTracked(realDestPath, parent, createdPaths, entry.name)
                        }
                        val existedBefore = Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)
                        if (!existedBefore) {
                            createdPaths.addLast(targetPath)
                        }
                        zip.getInputStream(entry).use { input ->
                            Files.newOutputStream(targetPath).use { output ->
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    totalDecompressedBytes += read
                                    if (totalDecompressedBytes > maxDecompressedSize) {
                                        throw IOException(
                                            "ZIP decompressed size exceeds maximum allowed limit ($maxDecompressedSize bytes)"
                                        )
                                    }
                                    output.write(buffer, 0, read)
                                }
                            }
                        }
                    }
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            rollbackCreatedPaths(createdPaths)
            Logger.e(e) { "Failed to unzip $source to $destination" }
            Result.failure(e)
        }
    }

    private data class ValidatedZipEntry(
        val entry: ZipEntry,
        val targetPath: NioPath,
        val isDirectory: Boolean
    )

    private fun normalizeAndValidateZipEntryName(entryName: String): String {
        if (entryName.isEmpty()) {
            throw IOException("Invalid empty ZIP entry name")
        }
        if (entryName.indexOf('\u0000') >= 0) {
            throw IOException("Invalid ZIP entry name containing null byte: $entryName")
        }
        val normalizedSlashes = entryName.replace('\\', '/')
        if (normalizedSlashes.startsWith("/") || WINDOWS_DRIVE_PREFIX_REGEX.containsMatchIn(normalizedSlashes)) {
            throw IOException("ZIP entry escapes destination via absolute or drive-prefixed path: $entryName")
        }
        return normalizedSlashes
    }

    private fun resolveContainedZipTarget(
        realDestPath: NioPath,
        entryName: String,
        normalizedSlashes: String
    ): NioPath {
        val resolvedPath = realDestPath.resolve(normalizedSlashes).normalize()
        if (!resolvedPath.startsWith(realDestPath)) {
            throw IOException("ZIP entry escapes destination directory (Zip-Slip): $entryName")
        }
        return resolvedPath
    }

    private fun assertNoEscapingSymlinkOrJunction(
        realDestPath: NioPath,
        targetPath: NioPath,
        entryName: String
    ) {
        if (targetPath == realDestPath) return
        val relative = realDestPath.relativize(targetPath)
        var current = realDestPath
        for (segment in relative) {
            current = current.resolve(segment)
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                break
            }
            val attrs = Files.readAttributes(current, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (isSymlinkOrJunction(current, attrs)) {
                throw IOException("ZIP entry traverses or targets a symlink/junction outside containment: $entryName")
            }
            val realCurrent = current.toRealPath()
            if (!realCurrent.startsWith(realDestPath)) {
                throw IOException("ZIP entry real path escapes destination directory: $entryName")
            }
        }
    }

    private fun createDirectoriesTracked(
        realDestPath: NioPath,
        dirPath: NioPath,
        createdPaths: ArrayDeque<NioPath>,
        entryName: String
    ) {
        if (dirPath == realDestPath) return
        val relative = realDestPath.relativize(dirPath)
        var current = realDestPath
        for (segment in relative) {
            current = current.resolve(segment)
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                val attrs = Files.readAttributes(current, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (isSymlinkOrJunction(current, attrs)) {
                    throw IOException("ZIP entry parent traverses symlink/junction: $entryName")
                }
                if (!attrs.isDirectory) {
                    throw IOException("ZIP entry parent conflicts with existing non-directory: $entryName")
                }
                if (!current.toRealPath().startsWith(realDestPath)) {
                    throw IOException("ZIP entry parent real path escapes destination directory: $entryName")
                }
            } else {
                Files.createDirectory(current)
                createdPaths.addLast(current)
            }
        }
    }

    private fun rollbackCreatedPaths(createdPaths: ArrayDeque<NioPath>) {
        while (createdPaths.isNotEmpty()) {
            val path = createdPaths.removeLast()
            try {
                Files.deleteIfExists(path)
            } catch (_: Exception) {
            }
        }
    }

    actual fun getUnzippedSize(zipPath: String): Long {
        return try {
            ZipFile(zipPath).use { zip ->
                zip.entries().asSequence().sumOf { it.size.coerceAtLeast(0L) }
            }
        } catch (e: Exception) {
            Logger.e(e) { "Error calculating unzipped size for $zipPath" }
            0L
        }
    }

    /**
     * Recursively deletes [path] without traversing symbolic links or Windows directory junctions.
     * Symlinks and junctions are unlinked directly so external targets are never modified.
     */
    actual fun deleteDirectory(path: String): Boolean {
        Logger.d { "Deleting directory: $path" }
        return try {
            deleteRecursivelyNio(File(path).toPath())
            true
        } catch (e: Exception) {
            Logger.e(e) { "Error deleting directory $path: ${e.message}" }
            false
        }
    }

    private fun deleteRecursivelyNio(path: NioPath) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return
        }
        val attrs = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return
        }

        if (isSymlinkOrJunction(path, attrs)) {
            Files.deleteIfExists(path)
            return
        }

        if (attrs.isDirectory) {
            Files.newDirectoryStream(path).use { stream ->
                for (child in stream) {
                    deleteRecursivelyNio(child)
                }
            }
        }
        Files.deleteIfExists(path)
    }

    private fun isSymlinkOrJunction(path: NioPath, attrs: BasicFileAttributes): Boolean {
        if (Files.isSymbolicLink(path) || attrs.isSymbolicLink) {
            return true
        }
        // On Windows NTFS, directory junctions (reparse points) report isOther == true
        // alongside isDirectory == true and must be unlinked rather than traversed.
        return isWindows && attrs.isOther
    }

    actual fun exists(path: String): Boolean {
        return SystemFileSystem.exists(Path(path))
    }

    actual fun mkdirs(path: String): Boolean {
        SystemFileSystem.createDirectories(Path(path))
        return true
    }

    actual fun listDirectories(path: String): List<String> {
        return SystemFileSystem.list(Path(path))
            .filter { SystemFileSystem.metadataOrNull(it)?.isDirectory == true }
            .map { it.toString() }
    }

    actual fun listFiles(path: String): List<String> {
        return SystemFileSystem.list(Path(path))
            .filter { SystemFileSystem.metadataOrNull(it)?.isDirectory == false }
            .map { it.toString() }
    }

    actual fun readFile(path: String): String? {
        val p = Path(path)
        return if (SystemFileSystem.exists(p)) {
            SystemFileSystem.source(p).buffered().use { it.readString() }
        } else null
    }

    actual fun writeFile(path: String, content: String) {
        val p = Path(path)
        p.parent?.let { SystemFileSystem.createDirectories(it) }
        SystemFileSystem.sink(p).buffered().use { it.writeString(content) }
    }

    actual fun readBytes(path: String): ByteArray? {
        val p = Path(path)
        return if (SystemFileSystem.exists(p)) {
            SystemFileSystem.source(p).buffered().use { it.readByteArray() }
        } else null
    }

    actual fun readFileFromZip(zipPath: String, fileName: String): String? {
        return try {
            ZipFile(zipPath).use { zip ->
                val entry = zip.getEntry(fileName) ?: zip.entries().asSequence()
                    .find { it.name.equals(fileName, ignoreCase = true) }
                    ?: return null
                zip.getInputStream(entry).use { it.bufferedReader().readText() }
            }
        } catch (e: Exception) {
            Logger.e(e) { "Error reading $fileName from $zipPath" }
            null
        }
    }

    actual fun readBytesFromZip(zipPath: String, fileName: String): ByteArray? {
        return try {
            ZipFile(zipPath).use { zip ->
                val entry = zip.getEntry(fileName) ?: zip.entries().asSequence()
                    .find { it.name.equals(fileName, ignoreCase = true) }
                    ?: return null
                zip.getInputStream(entry).use { it.readBytes() }
            }
        } catch (e: Exception) {
            Logger.e(e) { "Error reading bytes for $fileName from $zipPath" }
            null
        }
    }

    actual fun zipEntries(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                val entry = ZipEntry(name)
                zos.putNextEntry(entry)
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    /**
     * Extracts text entries from [zipBytes] in memory while enforcing actual streaming
     * decompressed byte ([maxDecompressedSize]) and entry count ([maxEntries]) caps.
     */
    actual fun unzipEntries(
        zipBytes: ByteArray,
        maxDecompressedSize: Long,
        maxEntries: Int
    ): Map<String, String> {
        val result = linkedMapOf<String, String>()
        streamZipEntries(zipBytes, maxDecompressedSize, maxEntries) { name, bytes ->
            result[name] = bytes.decodeToString()
        }
        return result
    }

    /**
     * Extracts binary entries from [zipBytes] in memory while enforcing actual streaming
     * decompressed byte ([maxDecompressedSize]) and entry count ([maxEntries]) caps.
     */
    actual fun unzipBytesEntries(
        zipBytes: ByteArray,
        maxDecompressedSize: Long,
        maxEntries: Int
    ): Map<String, ByteArray> {
        val result = linkedMapOf<String, ByteArray>()
        streamZipEntries(zipBytes, maxDecompressedSize, maxEntries) { name, bytes ->
            result[name] = bytes
        }
        return result
    }

    private inline fun streamZipEntries(
        zipBytes: ByteArray,
        maxDecompressedSize: Long,
        maxEntries: Int,
        onEntry: (name: String, bytes: ByteArray) -> Unit
    ) {
        require(maxDecompressedSize >= 0L) { "maxDecompressedSize must be non-negative" }
        require(maxEntries >= 0) { "maxEntries must be non-negative" }

        var entryCount = 0
        var totalDecompressedBytes = 0L
        val buffer = ByteArray(IO_BUFFER_SIZE)

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                entryCount++
                if (entryCount > maxEntries) {
                    throw IOException("ZIP archive exceeds maximum allowed entry count ($maxEntries)")
                }

                val isDirectoryEntry = entry.isDirectory || entry.name.endsWith("\\")
                if (!isDirectoryEntry) {
                    val baos = ByteArrayOutputStream()
                    while (true) {
                        val read = zis.read(buffer)
                        if (read == -1) break
                        totalDecompressedBytes += read
                        if (totalDecompressedBytes > maxDecompressedSize) {
                            throw IOException(
                                "ZIP decompressed size exceeds maximum allowed limit ($maxDecompressedSize bytes)"
                            )
                        }
                        baos.write(buffer, 0, read)
                    }
                    onEntry(entry.name, baos.toByteArray())
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    actual fun calculateFileChecksum(path: String): String? {
        return try {
            val file = File(path)
            if (!file.exists()) return null

            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buffer = ByteArray(IO_BUFFER_SIZE)
                var bytesRead: Int
                while (fis.read(buffer).also { bytesRead = it } != -1) {
                    digest.update(buffer, 0, bytesRead)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            Logger.e(e) { "Error calculating checksum for $path" }
            null
        }
    }
}
