package org.wip.plugintoolkit.features.plugin.logic

import io.ktor.client.HttpClient
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.core.utils.FileSystem
import org.wip.plugintoolkit.core.utils.FileUtils

/**
 * Cryptographic verification, path-containment validation, and trust-metadata utilities
 * for plugin and repository security.
 */
expect object PluginSecurity {
    fun verify(jarPath: String, publicKeyBase64: String): Boolean
    fun verifyDetached(data: String, signatureBase64: String, publicKeyBase64: String): Boolean
    fun publicKeyFingerprint(publicKeyBase64: String): String?
    fun computeSha256Hex(bytes: ByteArray): String
    fun computeFileSha256(path: String): String?
    fun stageVerifiedReadOnlyJar(jarPath: String, publicKeyBase64: String): StagedVerifiedJar?
}

/**
 * Represents a verified, read-only private copy of a plugin JAR staged for classloading
 * without verify-to-load TOCTOU exposure.
 */
data class StagedVerifiedJar(
    val stagedJarPath: String,
    val sha256: String
)

/**
 * Persisted trust and integrity metadata stored alongside an installed plugin so runtime
 * signature verification and rescan tamper detection remain enforced even if the source
 * repository is later removed from settings.
 */
@Serializable
internal data class PluginTrustMetadata(
    val pkg: String,
    val repoUrl: String? = null,
    val pinnedPublicKey: String? = null,
    val pinnedKeyFingerprint: String? = null,
    val jarFileName: String? = null,
    val jarSha256: String? = null,
    val jarSizeBytes: Long? = null
)

internal object PluginTrustStore {
    const val TRUST_METADATA_FILE_NAME = ".plugin_trust.json"

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun read(pluginDir: String, fileSystem: FileSystem): PluginTrustMetadata? {
        val path = "${pluginDir.replace('\\', '/').removeSuffix("/")}/$TRUST_METADATA_FILE_NAME"
        val raw = runCatching { fileSystem.readFile(path) }.getOrNull() ?: return null
        return runCatching { json.decodeFromString<PluginTrustMetadata>(raw) }.getOrNull()
    }

    fun write(pluginDir: String, metadata: PluginTrustMetadata, fileSystem: FileSystem) {
        val normalizedDir = pluginDir.replace('\\', '/').removeSuffix("/")
        val path = "$normalizedDir/$TRUST_METADATA_FILE_NAME"
        assertPathContainedIn(normalizedDir, path, allowEqual = false)
        fileSystem.writeFile(path, json.encodeToString(PluginTrustMetadata.serializer(), metadata))
    }
}

/**
 * Strict identifier and path validation helpers shared by plugin installation,
 * scanning, lifecycle loading, and repository management.
 */
internal object PluginPathValidation {
    private const val MAX_IDENTIFIER_LENGTH = 255
    private val PACKAGE_ID_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]*$")
    private val ILLEGAL_FILENAME_CHARS = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
    private val WINDOWS_RESERVED_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    )

    private fun isWindowsReservedName(name: String): Boolean {
        val base = name.substringBefore('.').uppercase()
        return base in WINDOWS_RESERVED_NAMES
    }

    fun isValidPackageId(pkg: String): Boolean {
        if (pkg.isEmpty() || pkg.length > MAX_IDENTIFIER_LENGTH) return false
        if (!PACKAGE_ID_REGEX.matches(pkg)) return false
        if (pkg.contains("..")) return false
        if (pkg.endsWith('.')) return false
        if (isWindowsReservedName(pkg)) return false
        return true
    }

    fun requireValidPackageId(pkg: String): String {
        if (!isValidPackageId(pkg)) {
            throw IllegalArgumentException("Invalid plugin package ID: '$pkg'")
        }
        return pkg
    }

    fun isValidPlainFileName(fileName: String): Boolean {
        if (fileName.isEmpty() || fileName.length > MAX_IDENTIFIER_LENGTH) return false
        if (fileName != fileName.trim()) return false
        if (fileName == "." || fileName == "..") return false
        if (fileName.contains("..")) return false
        if (fileName.any { it in ILLEGAL_FILENAME_CHARS || it.code < 0x20 || it.code == 0x7F }) return false
        if (fileName.endsWith('.')) return false
        if (isWindowsReservedName(fileName)) return false
        return true
    }

    fun requireValidPlainFileName(fileName: String): String {
        if (!isValidPlainFileName(fileName)) {
            throw IllegalArgumentException("Invalid file name: '$fileName'")
        }
        return fileName
    }

    fun isValidRelativeFolder(folder: String): Boolean {
        if (folder.isEmpty() || folder.length > MAX_IDENTIFIER_LENGTH) return false
        if (folder != folder.trim()) return false
        if (folder.contains('\\') || folder.contains(':') || folder.contains('\u0000')) return false
        if (folder.startsWith('/') || folder.endsWith('/')) return false
        if (folder.any { it.code < 0x20 || it.code == 0x7F }) return false
        val segments = folder.split('/')
        if (segments.isEmpty()) return false
        return segments.all { segment ->
            segment.isNotEmpty() &&
                segment == segment.trim() &&
                segment != "." &&
                segment != ".." &&
                !segment.contains("..") &&
                !segment.endsWith('.') &&
                segment.none { it in ILLEGAL_FILENAME_CHARS } &&
                !isWindowsReservedName(segment)
        }
    }

    fun requireValidRelativeFolder(folder: String): String {
        if (!isValidRelativeFolder(folder)) {
            throw IllegalArgumentException("Invalid repository folder path: '$folder'")
        }
        return folder
    }

    fun normalizeHexDigest(hash: String): String {
        val trimmed = hash.trim()
        val stripped = when {
            trimmed.startsWith("sha256:", ignoreCase = true) -> trimmed.substring(7)
            trimmed.startsWith("sha-256:", ignoreCase = true) -> trimmed.substring(8)
            else -> trimmed
        }
        return stripped.trim().lowercase()
    }

    /**
     * Normalizes path separators and trims trailing slashes (preserving a lone root `/`).
     */
    fun normalizeManagedFolderPath(path: String): String {
        val replaced = path.replace('\\', '/')
        return if (replaced.length > 1) replaced.trimEnd('/') else replaced
    }

    /**
     * Returns `true` strictly when [installPath] equals [folderPath] or lies beneath it on a `/`
     * path segment boundary (case-insensitive on Windows), preventing sibling prefix collisions
     * such as `/data/plugins` matching `/data/plugins_custom`.
     */
    fun isPathWithinManagedFolder(installPath: String, folderPath: String): Boolean {
        val normalizedInstall = normalizeManagedFolderPath(installPath)
        val normalizedFolder = normalizeManagedFolderPath(folderPath)
        if (normalizedInstall.isEmpty() || normalizedFolder.isEmpty()) return false
        val ignoreCase = FileUtils.isWindows
        val prefix = if (normalizedFolder.endsWith("/")) normalizedFolder else "$normalizedFolder/"
        return normalizedInstall.equals(normalizedFolder, ignoreCase = ignoreCase) ||
            normalizedInstall.startsWith(prefix, ignoreCase = ignoreCase)
    }
}

internal interface StreamingSha256Hasher {
    fun update(bytes: ByteArray, offset: Int, length: Int)
    fun digestHex(): String
}

internal interface StreamingFileWriter : AutoCloseable {
    fun write(bytes: ByteArray, offset: Int, length: Int)
    fun flush()
}

internal data class ParsedHttpUrl(
    val scheme: String,
    val host: String,
    val port: Int
)

internal expect fun resolveCanonicalPath(path: String): String

internal expect fun assertPathContainedIn(
    baseDir: String,
    candidatePath: String,
    allowEqual: Boolean = false
)

internal expect fun createPrivateStagingDirectory(prefix: String): String

internal expect fun deleteFileOrDirectoryQuietly(path: String)

internal expect fun getLocalFileSize(path: String): Long?

internal expect fun readLocalFileBytesCapped(path: String, maxBytes: Long): ByteArray?

internal expect fun createStreamingSha256Hasher(): StreamingSha256Hasher

internal expect fun openStreamingFileWriter(path: String): StreamingFileWriter

internal expect fun moveOrCopyStagingFile(sourcePath: String, destinationPath: String)

internal expect fun parseHttpUrl(rawUrl: String): ParsedHttpUrl

internal expect fun resolveRedirectUrl(baseUrl: String, location: String): String

internal expect fun parseIpLiteral(host: String): String?

internal expect fun isBlockedNetworkAddress(ipAddress: String): Boolean

internal expect fun resolveHostIpAddresses(host: String): List<String>

internal expect fun getOrCreateNoRedirectHttpClient(baseClient: HttpClient): HttpClient
