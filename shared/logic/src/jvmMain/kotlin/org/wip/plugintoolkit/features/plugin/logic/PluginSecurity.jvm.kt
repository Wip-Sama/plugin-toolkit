package org.wip.plugintoolkit.features.plugin.logic

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.Job
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.CodeSigner
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.EdECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.jar.JarFile
import java.util.jar.Manifest

actual object PluginSecurity {
    private const val IO_BUFFER_SIZE = 8192
    private const val MAX_SIGNATURE_FILE_BYTES = 10L * 1024L * 1024L
    private const val VERIFIED_JAR_FILE_NAME = "verified.jar"

    // Only top-level signature block / SF files directly under META-INF/ are exempt from signing.
    // Explicitly exclude forward slashes, backslashes, and leading-dot basenames to prevent smuggling.
    private val TOP_LEVEL_SIGNATURE_FILE_REGEX =
        Regex("^META-INF/([^/\\\\.][^/\\\\]*)\\.(SF|RSA|DSA|EC)$", RegexOption.IGNORE_CASE)
    private val PEM_BLOCK_REGEX =
        Regex("-----BEGIN ([A-Z0-9 ]+)-----([\\s\\S]*?)-----END \\1-----")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val SUPPORTED_SPKI_ALGORITHMS = listOf("RSA", "EC", "Ed25519", "EdDSA")

    actual fun verify(jarPath: String, publicKeyBase64: String): Boolean {
        return try {
            val publicKey = loadPublicKey(publicKeyBase64)
            verifyJar(File(jarPath), publicKey)
        } catch (e: Exception) {
            Logger.e(e) { "Failed to verify signature for $jarPath" }
            false
        }
    }

    actual fun verifyDetached(data: String, signatureBase64: String, publicKeyBase64: String): Boolean {
        return try {
            val publicKey = loadPublicKey(publicKeyBase64)
            val sigAlg = signatureAlgorithmFor(publicKey)
            val sig = Signature.getInstance(sigAlg)
            sig.initVerify(publicKey)
            sig.update(data.toByteArray(Charsets.UTF_8))
            val signatureBytes = Base64.getDecoder().decode(signatureBase64.replace(WHITESPACE_REGEX, ""))
            sig.verify(signatureBytes)
        } catch (e: Exception) {
            Logger.e(e) { "Failed to verify detached signature" }
            false
        }
    }

    actual fun publicKeyFingerprint(publicKeyBase64: String): String? {
        val trimmed = publicKeyBase64.trim()
        if (trimmed.isEmpty()) return null
        val canonicalBytes = runCatching { loadPublicKey(trimmed).encoded }
            .getOrElse { trimmed.toByteArray(Charsets.UTF_8) }
        return computeSha256Hex(canonicalBytes)
    }

    actual fun computeSha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(bytes).toHexLower()
    }

    actual fun computeFileSha256(path: String): String? {
        return try {
            val file = File(path)
            if (!file.isFile) return null
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buffer = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    val read = fis.read(buffer)
                    if (read == -1) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().toHexLower()
        } catch (e: Exception) {
            Logger.e(e) { "Failed to compute SHA-256 for $path" }
            null
        }
    }

    actual fun stageVerifiedReadOnlyJar(jarPath: String, publicKeyBase64: String): StagedVerifiedJar? {
        val sourceFile = File(jarPath)
        if (!sourceFile.isFile) return null

        val stagingDir = createPrivateStagingDirectory("ptk-verified-jar-")
        val stagedFile = File(stagingDir, VERIFIED_JAR_FILE_NAME)
        return try {
            val copyDigest = MessageDigest.getInstance("SHA-256")
            FileInputStream(sourceFile).use { input ->
                BufferedOutputStream(FileOutputStream(stagedFile)).use { output ->
                    val buffer = ByteArray(IO_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        copyDigest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
            val copiedSha256 = copyDigest.digest().toHexLower()

            setFileReadOnlyBestEffort(stagedFile)

            if (!verify(stagedFile.absolutePath, publicKeyBase64)) {
                deleteFileOrDirectoryQuietly(stagingDir)
                return null
            }

            val postVerifySha256 = computeFileSha256(stagedFile.absolutePath)
            if (postVerifySha256 == null || !postVerifySha256.equals(copiedSha256, ignoreCase = true)) {
                Logger.w { "Staged JAR digest changed during verification for $jarPath" }
                deleteFileOrDirectoryQuietly(stagingDir)
                return null
            }

            trackStagedDirForShutdownCleanup(stagingDir)
            StagedVerifiedJar(stagedJarPath = stagedFile.absolutePath, sha256 = postVerifySha256)
        } catch (e: Exception) {
            Logger.e(e) { "Failed to stage and verify read-only JAR for $jarPath" }
            deleteFileOrDirectoryQuietly(stagingDir)
            null
        }
    }

    internal fun loadPublicKey(publicKeyInput: String): PublicKey {
        val derBytes = decodeKeyMaterial(publicKeyInput)

        // 1. Try X.509 certificate first (covers PEM certificates and raw Base64 DER certificates).
        val certKey = runCatching {
            val cf = CertificateFactory.getInstance("X.509")
            val cert = cf.generateCertificate(ByteArrayInputStream(derBytes)) as? X509Certificate
            cert?.publicKey
        }.getOrNull()
        if (certKey != null) {
            return certKey
        }

        // 2. Try raw SubjectPublicKeyInfo (SPKI) across RSA, EC, and Ed25519/EdDSA.
        val spec = X509EncodedKeySpec(derBytes)
        var lastError: Throwable? = null
        for (algorithm in SUPPORTED_SPKI_ALGORITHMS) {
            try {
                return KeyFactory.getInstance(algorithm).generatePublic(spec)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IllegalArgumentException(
            "Unable to decode public key as X.509 certificate or RSA/EC/Ed25519 SPKI key",
            lastError
        )
    }

    private fun decodeKeyMaterial(input: String): ByteArray {
        val trimmed = input.trim()
        val pemMatch = PEM_BLOCK_REGEX.find(trimmed)
        val rawBase64 = if (pemMatch != null) {
            pemMatch.groupValues[2]
        } else {
            trimmed
        }
        val cleaned = rawBase64.replace(WHITESPACE_REGEX, "")
        if (cleaned.isEmpty()) {
            throw IllegalArgumentException("Public key material is empty")
        }
        return Base64.getDecoder().decode(cleaned)
    }

    private fun signatureAlgorithmFor(publicKey: PublicKey): String {
        if (publicKey is EdECPublicKey) {
            return publicKey.params?.name ?: "EdDSA"
        }
        return when (publicKey.algorithm.uppercase()) {
            "RSA" -> "SHA256withRSA"
            "EC", "ECDSA" -> "SHA256withECDSA"
            "ED25519" -> "Ed25519"
            "ED448" -> "Ed448"
            "EDDSA" -> "EdDSA"
            else -> throw IllegalArgumentException("Unsupported public key algorithm: ${publicKey.algorithm}")
        }
    }

    private fun verifyJar(file: File, trustedPublicKey: PublicKey): Boolean {
        val trustedKeyBytes = trustedPublicKey.encoded
        val jar = JarFile(file, true)
        try {
            val entries = jar.entries()
            val seenEntryNames = HashSet<String>()
            val seenMetaInfLowerNames = HashSet<String>()
            val sfBases = HashSet<String>()
            val blockBases = HashSet<String>()
            var hasSignedEntries = false
            var manifestEntryCount = 0
            var manifestSigners: Array<CodeSigner>? = null

            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!seenEntryNames.add(entry.name)) {
                    Logger.w { "Duplicate entry found in JAR: ${entry.name}" }
                    return false
                }
                if (entry.name.startsWith("META-INF/", ignoreCase = true) &&
                    !seenMetaInfLowerNames.add(entry.name.lowercase())
                ) {
                    Logger.w { "Case-variant duplicate META-INF entry found in JAR: ${entry.name}" }
                    return false
                }

                if (entry.isDirectory) {
                    if (entry.size > 0L) {
                        Logger.w { "Directory entry has non-zero size in JAR: ${entry.name}" }
                        return false
                    }
                    jar.getInputStream(entry).use { stream ->
                        if (stream.read() != -1) {
                            Logger.w { "Directory entry contains unexpected unsigned bytes in JAR: ${entry.name}" }
                            return false
                        }
                    }
                    continue
                }

                // Only paired top-level META-INF/<base>.(SF|RSA|DSA|EC) signature files are exempt.
                val sigMatch = TOP_LEVEL_SIGNATURE_FILE_REGEX.matchEntire(entry.name)
                if (sigMatch != null && !entry.name.contains("..")) {
                    val base = sigMatch.groupValues[1].uppercase()
                    val ext = sigMatch.groupValues[2].uppercase()
                    val sigOut = if (ext == "SF") ByteArrayOutputStream() else null
                    var sigBytesRead = 0L
                    jar.getInputStream(entry).use { stream ->
                        val buffer = ByteArray(IO_BUFFER_SIZE)
                        while (true) {
                            val read = stream.read(buffer)
                            if (read == -1) break
                            sigBytesRead += read
                            if (sigBytesRead > MAX_SIGNATURE_FILE_BYTES) {
                                Logger.w { "Signature file exceeds maximum allowed size in JAR: ${entry.name}" }
                                return false
                            }
                            sigOut?.write(buffer, 0, read)
                        }
                    }
                    if (sigBytesRead <= 0L) {
                        Logger.w { "Empty signature file found in JAR: ${entry.name}" }
                        return false
                    }
                    if (ext == "SF") {
                        val sfManifest = runCatching {
                            Manifest(ByteArrayInputStream(sigOut!!.toByteArray()))
                        }.getOrNull()
                        if (sfManifest == null || sfManifest.mainAttributes.getValue("Signature-Version").isNullOrBlank()) {
                            Logger.w { "Malformed .SF signature file found in JAR: ${entry.name}" }
                            return false
                        }
                        if (!sfBases.add(base)) {
                            Logger.w { "Duplicate .SF signature base found in JAR: ${entry.name}" }
                            return false
                        }
                    } else {
                        if (!blockBases.add(base)) {
                            Logger.w { "Multiple signature block files for base '$base' found in JAR: ${entry.name}" }
                            return false
                        }
                    }
                    continue
                }

                // Consume the entire entry stream to trigger JDK JarVerifier signature validation.
                jar.getInputStream(entry).use { stream ->
                    val buffer = ByteArray(IO_BUFFER_SIZE)
                    while (stream.read(buffer) != -1) {
                        // Intentionally discarding bytes after reading.
                    }
                }

                val signers = entry.codeSigners
                if (signers == null || signers.isEmpty()) {
                    Logger.w { "Unsigned entry found in JAR: ${entry.name}" }
                    return false
                }

                if (entry.name.equals("META-INF/MANIFEST.MF", ignoreCase = true)) {
                    manifestEntryCount++
                    if (manifestEntryCount > 1) {
                        Logger.w { "Duplicate MANIFEST.MF entry found in JAR: ${file.name}" }
                        return false
                    }
                    manifestSigners = signers
                }
                hasSignedEntries = true

                val isTrusted = signers.any { signer -> isTrustedSigner(signer, trustedKeyBytes) }
                if (!isTrusted) {
                    Logger.w { "Entry signed with untrusted key: ${entry.name}" }
                    return false
                }
            }

            if (sfBases.isEmpty() || sfBases != blockBases) {
                Logger.w { "Unpaired or missing META-INF signature files in JAR: ${file.name} (sf=$sfBases, blocks=$blockBases)" }
                return false
            }

            if (!hasSignedEntries) {
                Logger.w { "JAR file contains no signed entries: ${file.name}" }
                return false
            }

            val verifiedManifestSigners = manifestSigners
            if (manifestEntryCount != 1 || verifiedManifestSigners == null) {
                Logger.w { "MANIFEST.MF is not signed or missing in JAR: ${file.name}" }
                return false
            }

            // Every top-level META-INF signature pair must correspond to a verified trusted signer
            // on MANIFEST.MF so bogus or untrusted co-signed .SF/.RSA pairs cannot smuggle data.
            if (verifiedManifestSigners.size != sfBases.size ||
                !verifiedManifestSigners.all { signer -> isTrustedSigner(signer, trustedKeyBytes) }
            ) {
                Logger.w {
                    "Unexpected or unverified META-INF signature pairs in JAR: ${file.name} " +
                        "(sfPairs=${sfBases.size}, verifiedManifestSigners=${verifiedManifestSigners.size})"
                }
                return false
            }

            return true
        } finally {
            jar.close()
        }
    }

    private fun isTrustedSigner(signer: CodeSigner, trustedKeyBytes: ByteArray): Boolean {
        val certs = signer.signerCertPath.certificates
        return certs.isNotEmpty() && MessageDigest.isEqual(certs[0].publicKey.encoded, trustedKeyBytes)
    }
}

private val isWindowsOs: Boolean = System.getProperty("os.name", "").lowercase().contains("win")

private val trackedStagedDirs = ConcurrentHashMap.newKeySet<String>()
private val stagedShutdownHookRegistered = AtomicBoolean(false)

private fun trackStagedDirForShutdownCleanup(stagingDir: String) {
    val normalized = File(stagingDir).absolutePath
    trackedStagedDirs.add(normalized)
    if (stagedShutdownHookRegistered.compareAndSet(false, true)) {
        runCatching {
            Runtime.getRuntime().addShutdownHook(
                Thread(
                    {
                        for (dir in trackedStagedDirs.toList()) {
                            runCatching { deleteRecursivelyNoFollow(File(dir).toPath()) }
                        }
                        trackedStagedDirs.clear()
                    },
                    "ptk-verified-jar-cleanup"
                )
            )
        }
    }
}

private fun ByteArray.toHexLower(): String = joinToString("") { "%02x".format(it) }

private fun setFileReadOnlyBestEffort(file: File) {
    try {
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("r--------"))
    } catch (_: UnsupportedOperationException) {
        // Windows / non-POSIX filesystem
    } catch (_: Exception) {
        // Fallback below
    }
    file.setReadOnly()
}

internal actual fun resolveCanonicalPath(path: String): String {
    require(path.isNotBlank()) { "Path must not be blank" }
    require(path.indexOf('\u0000') < 0) { "Path contains null byte" }
    return try {
        File(path).absoluteFile.canonicalPath
    } catch (e: IOException) {
        throw SecurityException("Failed to resolve canonical path for '$path'", e)
    }
}

internal actual fun assertPathContainedIn(
    baseDir: String,
    candidatePath: String,
    allowEqual: Boolean
) {
    require(baseDir.isNotBlank()) { "Base directory must not be blank" }
    require(candidatePath.isNotBlank()) { "Candidate path must not be blank" }
    require(baseDir.indexOf('\u0000') < 0) { "Base directory contains null byte" }
    require(candidatePath.indexOf('\u0000') < 0) { "Path contains null byte" }

    val baseFile = File(baseDir).absoluteFile
    val candidateFile = File(candidatePath).absoluteFile
    val baseCanonical = try {
        baseFile.canonicalFile.toPath().normalize()
    } catch (e: IOException) {
        throw SecurityException("Invalid base directory path '$baseDir'", e)
    } catch (e: InvalidPathException) {
        throw SecurityException("Invalid base directory path '$baseDir'", e)
    }
    val candidateCanonical = try {
        candidateFile.canonicalFile.toPath().normalize()
    } catch (e: IOException) {
        throw SecurityException("Invalid candidate path '$candidatePath'", e)
    } catch (e: InvalidPathException) {
        throw SecurityException("Invalid candidate path '$candidatePath'", e)
    }

    if (!candidateCanonical.startsWith(baseCanonical) || (!allowEqual && candidateCanonical == baseCanonical)) {
        throw SecurityException("Path '$candidatePath' escapes allowed directory '$baseDir'")
    }

    val baseRaw = try {
        baseFile.toPath().normalize()
    } catch (e: InvalidPathException) {
        throw SecurityException("Invalid base directory path '$baseDir'", e)
    }
    val candidateRaw = try {
        candidateFile.toPath().normalize()
    } catch (e: InvalidPathException) {
        throw SecurityException("Invalid candidate path '$candidatePath'", e)
    }
    if (candidateRaw.startsWith(baseRaw)) {
        for (segment in baseRaw.relativize(candidateRaw)) {
            val segmentStr = segment.toString()
            if (segmentStr.contains(':')) {
                throw SecurityException("Path '$candidatePath' contains illegal colon/stream segment '$segmentStr'")
            }
        }
    }
    if (Files.exists(baseRaw, LinkOption.NOFOLLOW_LINKS)) {
        val realBase = baseRaw.toRealPath()
        val walkBase = when {
            candidateRaw.startsWith(baseRaw) -> baseRaw
            candidateRaw.startsWith(realBase) -> realBase
            else -> null
        }
        if (walkBase != null) {
            var current: Path = walkBase
            val relative = walkBase.relativize(candidateRaw)
            for (segment in relative) {
                val segmentStr = segment.toString()
                if (segmentStr.isEmpty()) continue
                if (segmentStr.contains(':')) {
                    throw SecurityException("Path '$candidatePath' contains illegal colon/stream segment '$segmentStr'")
                }
                current = current.resolve(segment)
                if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) break
                val attrs = Files.readAttributes(current, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (isSymlinkOrJunction(current, attrs)) {
                    val realCurrent = try {
                        current.toRealPath()
                    } catch (e: IOException) {
                        throw SecurityException(
                            "Path '$candidatePath' traverses dangling or unreadable symlink/junction inside '$baseDir'",
                            e
                        )
                    }
                    if (!realCurrent.startsWith(realBase)) {
                        throw SecurityException(
                            "Path '$candidatePath' traverses symlink or junction escaping '$baseDir'"
                        )
                    }
                }
            }
        }
    }
}

private fun isSymlinkOrJunction(path: Path, attrs: BasicFileAttributes): Boolean {
    if (Files.isSymbolicLink(path) || attrs.isSymbolicLink) return true
    return isWindowsOs && attrs.isOther
}

internal actual fun createPrivateStagingDirectory(prefix: String): String {
    val dirPath = try {
        val perms = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        Files.createTempDirectory(prefix, perms)
    } catch (_: UnsupportedOperationException) {
        Files.createTempDirectory(prefix)
    }
    return dirPath.toAbsolutePath().toString()
}

internal actual fun deleteFileOrDirectoryQuietly(path: String) {
    val normalized = File(path).absolutePath
    trackedStagedDirs.remove(normalized)
    try {
        deleteRecursivelyNoFollow(File(path).toPath())
    } catch (e: Exception) {
        Logger.w { "Failed to clean up temporary path '$path': ${e.message}" }
    }
}

private fun deleteRecursivelyNoFollow(path: Path) {
    if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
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
        path.toFile().setWritable(true)
        Files.newDirectoryStream(path).use { stream ->
            for (child in stream) {
                deleteRecursivelyNoFollow(child)
            }
        }
    } else {
        path.toFile().setWritable(true)
    }
    Files.deleteIfExists(path)
}

internal actual fun getLocalFileSize(path: String): Long? {
    return try {
        val file = File(path)
        if (file.isFile) file.length() else null
    } catch (_: Exception) {
        null
    }
}

internal actual fun readLocalFileBytesCapped(path: String, maxBytes: Long): ByteArray? {
    require(maxBytes >= 0L) { "maxBytes must be non-negative" }
    val file = File(path)
    if (!file.isFile) return null
    if (file.length() > maxBytes) {
        throw IOException("Local file '$path' size (${file.length()} bytes) exceeds limit of $maxBytes bytes")
    }
    val output = ByteArrayOutputStream()
    FileInputStream(file).use { input ->
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw IOException("Local file '$path' exceeds maximum allowed size of $maxBytes bytes")
            }
            output.write(buffer, 0, read)
        }
    }
    return output.toByteArray()
}

internal actual fun createStreamingSha256Hasher(): StreamingSha256Hasher {
    val digest = MessageDigest.getInstance("SHA-256")
    return object : StreamingSha256Hasher {
        override fun update(bytes: ByteArray, offset: Int, length: Int) {
            digest.update(bytes, offset, length)
        }

        override fun digestHex(): String = digest.digest().toHexLower()
    }
}

internal actual fun openStreamingFileWriter(path: String): StreamingFileWriter {
    val file = File(path).absoluteFile
    file.parentFile?.mkdirs()
    val stream = BufferedOutputStream(FileOutputStream(file))
    return object : StreamingFileWriter {
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            stream.write(bytes, offset, length)
        }

        override fun flush() {
            stream.flush()
        }

        override fun close() {
            stream.close()
        }
    }
}

internal actual fun moveOrCopyStagingFile(sourcePath: String, destinationPath: String) {
    val src = File(sourcePath).toPath()
    val dst = File(destinationPath).absoluteFile.toPath()
    dst.parent?.let { Files.createDirectories(it) }
    try {
        Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
        try {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: IOException) {
            Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING)
            Files.deleteIfExists(src)
        }
    } catch (_: IOException) {
        // Cross-volume or locked-file fallback
        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING)
        Files.deleteIfExists(src)
    }
}

internal actual fun parseHttpUrl(rawUrl: String): ParsedHttpUrl {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) {
        throw IllegalArgumentException("URL must not be blank")
    }
    if (trimmed.any { it == '\r' || it == '\n' || it == '\u0000' }) {
        throw IllegalArgumentException("URL contains illegal control characters")
    }
    val uri = try {
        URI(trimmed)
    } catch (e: Exception) {
        throw IllegalArgumentException("Malformed URL: '$rawUrl'", e)
    }
    val scheme = uri.scheme?.lowercase()
        ?: throw IllegalArgumentException("URL is missing a scheme: '$rawUrl'")
    val rawHost = uri.host?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("URL is missing a host: '$rawUrl'")
    val port = when {
        uri.port != -1 -> uri.port
        scheme == "https" -> 443
        scheme == "http" -> 80
        else -> -1
    }
    return ParsedHttpUrl(scheme = scheme, host = rawHost, port = port)
}

internal actual fun resolveRedirectUrl(baseUrl: String, location: String): String {
    val trimmedLocation = location.trim()
    if (trimmedLocation.isEmpty()) {
        throw IllegalArgumentException("Redirect Location header is blank")
    }
    if (trimmedLocation.any { it == '\r' || it == '\n' || it == '\u0000' }) {
        throw IllegalArgumentException("Redirect Location header contains illegal control characters")
    }
    return URI(baseUrl.trim()).resolve(trimmedLocation).toString()
}

internal actual fun parseIpLiteral(host: String): String? {
    val trimmed = host.trim()
    if (trimmed.isEmpty()) return null

    // Handle bracketed or unbracketed IPv6 literals without performing DNS lookups.
    val unbracketed = if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
        trimmed.substring(1, trimmed.length - 1)
    } else {
        trimmed
    }
    val withoutZone = unbracketed.substringBefore('%')
    if (withoutZone.contains(':')) {
        return runCatching {
            val addr = InetAddress.getByName(withoutZone)
            addr.hostAddress
        }.getOrNull()
    }

    // Handle standard and obfuscated POSIX inet_aton IPv4 literals (decimal/octal/hex/shorthand),
    // allowing at most one optional trailing DNS root dot while rejecting malformed double-dots.
    if (withoutZone.contains("..")) return null
    val ipv4Candidate = withoutZone.removeSuffix(".")
    if (ipv4Candidate.isEmpty()) return null
    val ipv4Bytes = parsePosixIpv4Literal(ipv4Candidate) ?: return null
    return "${ipv4Bytes[0].toInt() and 0xFF}.${ipv4Bytes[1].toInt() and 0xFF}." +
        "${ipv4Bytes[2].toInt() and 0xFF}.${ipv4Bytes[3].toInt() and 0xFF}"
}

private fun parsePosixIpv4Literal(host: String): ByteArray? {
    val parts = host.split('.')
    if (parts.isEmpty() || parts.size > 4) return null
    val values = LongArray(parts.size)
    for (i in parts.indices) {
        val part = parts[i]
        if (part.isEmpty()) return null
        val parsed = parsePosixIntPart(part) ?: return null
        if (parsed < 0L) return null
        values[i] = parsed
    }
    val ipInt: Long = when (values.size) {
        1 -> {
            if (values[0] > 0xFFFFFFFFL) return null
            values[0]
        }
        2 -> {
            if (values[0] > 0xFFL || values[1] > 0xFFFFFFL) return null
            (values[0] shl 24) or values[1]
        }
        3 -> {
            if (values[0] > 0xFFL || values[1] > 0xFFL || values[2] > 0xFFFFL) return null
            (values[0] shl 24) or (values[1] shl 16) or values[2]
        }
        4 -> {
            if (values.any { it > 0xFFL }) return null
            (values[0] shl 24) or (values[1] shl 16) or (values[2] shl 8) or values[3]
        }
        else -> return null
    }
    return byteArrayOf(
        ((ipInt ushr 24) and 0xFF).toByte(),
        ((ipInt ushr 16) and 0xFF).toByte(),
        ((ipInt ushr 8) and 0xFF).toByte(),
        (ipInt and 0xFF).toByte()
    )
}

private fun parsePosixIntPart(part: String): Long? {
    return when {
        part.startsWith("0x", ignoreCase = true) -> {
            val hex = part.substring(2)
            if (hex.isEmpty() || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
            hex.toLongOrNull(16)
        }
        part.length > 1 && part.startsWith("0") -> {
            if (!part.all { it in '0'..'7' }) return null
            part.toLongOrNull(8)
        }
        else -> {
            if (!part.all { it in '0'..'9' }) return null
            part.toLongOrNull(10)
        }
    }
}

internal actual fun isBlockedNetworkAddress(ipAddress: String): Boolean {
    val clean = ipAddress.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
    if (clean.isEmpty() || clean.contains("..")) return true

    val ipv4Candidate = clean.removeSuffix(".")
    if (ipv4Candidate.isEmpty()) return true

    val ipv4Literal = parsePosixIpv4Literal(ipv4Candidate)
    if (ipv4Literal != null) {
        return isBlockedIpv4Bytes(ipv4Literal)
    }

    val addr = try {
        InetAddress.getByName(clean)
    } catch (_: Exception) {
        return true
    }

    if (addr.isAnyLocalAddress ||
        addr.isLoopbackAddress ||
        addr.isLinkLocalAddress ||
        addr.isSiteLocalAddress ||
        addr.isMulticastAddress
    ) {
        return true
    }

    return when (addr) {
        is Inet4Address -> isBlockedIpv4Bytes(addr.address)
        is Inet6Address -> isBlockedIpv6Bytes(addr.address)
        else -> true
    }
}

private fun isBlockedIpv4Bytes(bytes: ByteArray): Boolean {
    if (bytes.size != 4) return true
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    val b2 = bytes[2].toInt() and 0xFF

    return when {
        b0 == 0 -> true // 0.0.0.0/8 (unspecified / this-host)
        b0 == 10 -> true // 10.0.0.0/8 (RFC 1918)
        b0 == 100 && (b1 and 0xC0) == 64 -> true // 100.64.0.0/10 (RFC 6598 CGNAT)
        b0 == 127 -> true // 127.0.0.0/8 (loopback)
        b0 == 169 && b1 == 254 -> true // 169.254.0.0/16 (link-local + cloud metadata)
        b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12 (RFC 1918)
        b0 == 192 && b1 == 0 && b2 == 0 -> true // 192.0.0.0/24 (IETF protocol)
        b0 == 192 && b1 == 0 && b2 == 2 -> true // 192.0.2.0/24 (TEST-NET-1)
        b0 == 192 && b1 == 168 -> true // 192.168.0.0/16 (RFC 1918)
        b0 == 198 && (b1 == 18 || b1 == 19) -> true // 198.18.0.0/15 (benchmarking)
        b0 == 198 && b1 == 51 && b2 == 100 -> true // 198.51.100.0/24 (TEST-NET-2)
        b0 == 203 && b1 == 0 && b2 == 113 -> true // 203.0.113.0/24 (TEST-NET-3)
        b0 >= 224 -> true // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved/broadcast
        else -> false
    }
}

private fun isBlockedIpv6Bytes(bytes: ByteArray): Boolean {
    if (bytes.size != 16) return true
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF

    // :: (unspecified) or ::1 (loopback)
    val prefix15Zero = (0..14).all { bytes[it].toInt() == 0 }
    if (prefix15Zero && (bytes[15].toInt() == 0 || bytes[15].toInt() == 1)) return true

    // fc00::/7 (Unique Local Addresses)
    if ((b0 and 0xFE) == 0xFC) return true
    // fe80::/10 (Link-local) and fec0::/10 (deprecated site-local)
    if (b0 == 0xFE && ((b1 and 0xC0) == 0x80 || (b1 and 0xC0) == 0xC0)) return true
    // ff00::/8 (Multicast)
    if (b0 == 0xFF) return true
    // 100::/64 (Discard-Only RFC 6666)
    if (b0 == 0x01 && b1 == 0x00 && (2..7).all { bytes[it].toInt() == 0 }) return true

    // ::ffff:0:0/96 (IPv4-mapped IPv6)
    val isIpv4Mapped = (0..9).all { bytes[it].toInt() == 0 } &&
        (bytes[10].toInt() and 0xFF) == 0xFF &&
        (bytes[11].toInt() and 0xFF) == 0xFF
    if (isIpv4Mapped) {
        return isBlockedIpv4Bytes(bytes.copyOfRange(12, 16))
    }

    // ::ffff:0:0:0/96 (IPv4-translated / SIIT RFC 2765)
    val isIpv4Translated = (0..7).all { bytes[it].toInt() == 0 } &&
        (bytes[8].toInt() and 0xFF) == 0xFF &&
        (bytes[9].toInt() and 0xFF) == 0xFF &&
        bytes[10].toInt() == 0 &&
        bytes[11].toInt() == 0
    if (isIpv4Translated) {
        return isBlockedIpv4Bytes(bytes.copyOfRange(12, 16))
    }

    // ::/96 (deprecated IPv4-compatible)
    val isIpv4Compatible = (0..11).all { bytes[it].toInt() == 0 }
    if (isIpv4Compatible) {
        return isBlockedIpv4Bytes(bytes.copyOfRange(12, 16))
    }

    // 64:ff9b::/96 (Well-known NAT64 RFC 6052)
    val isNat64 = b0 == 0x00 && b1 == 0x64 &&
        (bytes[2].toInt() and 0xFF) == 0xFF &&
        (bytes[3].toInt() and 0xFF) == 0x9B &&
        (4..11).all { bytes[it].toInt() == 0 }
    if (isNat64) {
        return isBlockedIpv4Bytes(bytes.copyOfRange(12, 16))
    }

    // 64:ff9b:1::/48 (Local-use NAT64 RFC 8215)
    val isLocalNat64 = b0 == 0x00 && b1 == 0x64 &&
        (bytes[2].toInt() and 0xFF) == 0xFF &&
        (bytes[3].toInt() and 0xFF) == 0x9B &&
        bytes[4].toInt() == 0x00 &&
        (bytes[5].toInt() and 0xFF) == 0x01
    if (isLocalNat64) {
        return true
    }

    // 2001::/32 (Teredo tunneling RFC 4380), 2001:2::/48 (benchmarking), 2001:db8::/32 (documentation)
    if (b0 == 0x20 && b1 == 0x01) {
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        if (b2 == 0x00 && b3 == 0x00) return true // Teredo
        if (b2 == 0x00 && b3 == 0x02 && bytes[4].toInt() == 0 && bytes[5].toInt() == 0) return true // Benchmarking
        if (b2 == 0x0D && b3 == 0xB8) return true // Documentation
    }

    // 2002::/16 (6to4 embedding IPv4 in bytes 2..5)
    if (b0 == 0x20 && b1 == 0x02) {
        return isBlockedIpv4Bytes(bytes.copyOfRange(2, 6))
    }

    return false
}

internal actual fun resolveHostIpAddresses(host: String): List<String> {
    val clean = host.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
    return InetAddress.getAllByName(clean).map { it.hostAddress }
}

private val noRedirectClientLock = Any()
private val noRedirectClientCache = WeakHashMap<HttpClient, HttpClient>()

internal actual fun getOrCreateNoRedirectHttpClient(baseClient: HttpClient): HttpClient {
    synchronized(noRedirectClientLock) {
        val baseJob = baseClient.coroutineContext[Job]
        if (baseJob != null && !baseJob.isActive) {
            noRedirectClientCache.remove(baseClient)
            return HttpClient(baseClient.engine) {
                followRedirects = false
                expectSuccess = false
                install(HttpTimeout)
            }.also { runCatching { it.close() } }
        }
        noRedirectClientCache[baseClient]?.let { cached ->
            if (cached.coroutineContext[Job]?.isActive == true) {
                return cached
            }
            noRedirectClientCache.remove(baseClient)
        }
        // Build directly from baseClient.engine so any HttpRedirect plugin explicitly installed on
        // baseClient is NOT inherited, and reuse one derived client per baseClient without leaking Jobs.
        val derived = HttpClient(baseClient.engine) {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout)
        }
        // Insert into cache BEFORE registering invokeOnCompletion so immediate completion removes it cleanly.
        noRedirectClientCache[baseClient] = derived
        baseJob?.invokeOnCompletion {
            synchronized(noRedirectClientLock) {
                if (noRedirectClientCache[baseClient] === derived) {
                    noRedirectClientCache.remove(baseClient)
                }
            }
            runCatching { derived.close() }
        }
        return derived
    }
}

internal fun isNoRedirectClientCached(baseClient: HttpClient): Boolean =
    synchronized(noRedirectClientLock) { noRedirectClientCache.containsKey(baseClient) }
