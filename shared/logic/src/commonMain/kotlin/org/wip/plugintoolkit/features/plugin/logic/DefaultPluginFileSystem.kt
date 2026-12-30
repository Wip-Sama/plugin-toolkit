package org.wip.plugintoolkit.features.plugin.logic

import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.io.readString
import kotlinx.io.writeString
import org.wip.plugintoolkit.api.PluginFileSystem
import org.wip.plugintoolkit.api.RelativePath
import org.wip.plugintoolkit.core.loomDispatcher
import org.wip.plugintoolkit.core.utils.FileUtils

/**
 * Isolated [PluginFileSystem] implementation strictly rooted at either a plugin's `files/` or
 * `cache/` directory. Every operation validates canonical containment (case-insensitive on
 * Windows) and rejects symlink/junction/`..`/ADS escapes.
 */
class DefaultPluginFileSystem private constructor(
    rootDirectory: String,
    private val jarPath: String?,
    private val directoryLabel: String
) : PluginFileSystem {

    private val basePath: String = rootDirectory
    private val baseCanonicalPath: String

    /**
     * Creates a [PluginFileSystem] rooted at `<pluginInstallPath>/files`.
     */
    constructor(
        pluginInstallPath: String,
        jarPath: String? = null
    ) : this(
        rootDirectory = Path(pluginInstallPath, FILES_SUBDIR).toString(),
        jarPath = jarPath,
        directoryLabel = "plugin files directory"
    )

    init {
        SystemFileSystem.createDirectories(Path(basePath))
        baseCanonicalPath = resolveCanonicalPath(basePath)
    }

    private fun resolvePath(relativePath: RelativePath): Path {
        // Re-validate raw string as defense-in-depth against erased @JvmInline value class bypasses.
        val validated = RelativePath.from(relativePath.value).getOrElse { err ->
            throw SecurityException(
                "Access to path '${relativePath.value}' is denied: ${err.message}",
                err
            )
        }

        val resolved = if (validated.value.isEmpty()) {
            Path(basePath)
        } else {
            Path(basePath, validated.value)
        }
        val resolvedString = resolved.toString()
        val resolvedCanonical = resolveCanonicalPath(resolvedString)

        val baseNorm = baseCanonicalPath.replace('\\', '/').trimEnd('/')
        val resolvedNorm = resolvedCanonical.replace('\\', '/').trimEnd('/')
        val ignoreCase = FileUtils.isWindows
        val allowedPrefix = if (baseNorm.isEmpty()) "/" else "$baseNorm/"
        if (!resolvedNorm.equals(baseNorm, ignoreCase = ignoreCase) &&
            !resolvedNorm.startsWith(allowedPrefix, ignoreCase = ignoreCase)
        ) {
            throw SecurityException(
                "Access to path '${relativePath.value}' is denied. It is outside the $directoryLabel."
            )
        }

        // Reject symlink/junction escapes and illegal colon/ADS path segments.
        assertPathContainedIn(baseCanonicalPath, resolvedString, allowEqual = true)
        return Path(resolvedCanonical)
    }

    override suspend fun readFile(relativePath: RelativePath): ByteArray? {
        val path = resolvePath(relativePath)
        if (!SystemFileSystem.exists(path)) return null
        return SystemFileSystem.source(path).buffered().use { it.readByteArray() }
    }

    override suspend fun readTextFile(relativePath: RelativePath): String? {
        val path = resolvePath(relativePath)
        if (!SystemFileSystem.exists(path)) return null
        return SystemFileSystem.source(path).buffered().use { it.readString() }
    }

    override suspend fun writeFile(relativePath: RelativePath, data: ByteArray): Result<Unit> {
        return try {
            val path = resolvePath(relativePath)
            path.parent?.let { SystemFileSystem.createDirectories(it) }
            SystemFileSystem.sink(path).buffered().use { it.write(data) }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun writeTextFile(relativePath: RelativePath, text: String): Result<Unit> {
        return try {
            val path = resolvePath(relativePath)
            path.parent?.let { SystemFileSystem.createDirectories(it) }
            SystemFileSystem.sink(path).buffered().use { it.writeString(text) }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun exists(relativePath: RelativePath): Boolean {
        return SystemFileSystem.exists(resolvePath(relativePath))
    }

    override suspend fun listFiles(relativePath: RelativePath): List<String> {
        val path = resolvePath(relativePath)
        if (!SystemFileSystem.exists(path)) return emptyList()
        val metadata = SystemFileSystem.metadataOrNull(path)
        if (metadata?.isDirectory != true) return emptyList()

        return SystemFileSystem.list(path).map { it.name }
    }

    override suspend fun deleteFile(relativePath: RelativePath): Result<Unit> {
        return try {
            val path = resolvePath(relativePath)
            if (SystemFileSystem.exists(path)) {
                SystemFileSystem.delete(path)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun extractResource(resourcePath: String, targetRelativePath: RelativePath): Result<Unit> {
        if (resourcePath.contains("..") ||
            resourcePath.startsWith("/") ||
            resourcePath.startsWith("\\") ||
            resourcePath.contains("\u0000")
        ) {
            return Result.failure(SecurityException("Invalid resource path: $resourcePath"))
        }

        return try {
            withContext(loomDispatcher) {
                val jar = jarPath
                    ?: return@withContext Result.failure(Exception("No JAR path configured for resource extraction"))

                val data = FileUtils.readBytesFromZip(jar, resourcePath)
                    ?: return@withContext Result.failure(Exception("Resource not found in JAR: $resourcePath"))

                writeFile(targetRelativePath, data)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override fun getBasePath(): String = basePath

    companion object {
        private const val FILES_SUBDIR = "files"
        private const val CACHE_SUBDIR = "cache"

        /**
         * Creates a true cache-rooted [PluginFileSystem] instance so every operation (including
         * `listFiles`, `extractResource`, `readStream`, `writeStream`, `copyFile`, and `moveFile`)
         * is strictly confined to `<pluginInstallPath>/cache`.
         */
        fun createCacheOnly(pluginInstallPath: String, jarPath: String? = null): PluginFileSystem {
            return DefaultPluginFileSystem(
                rootDirectory = Path(pluginInstallPath, CACHE_SUBDIR).toString(),
                jarPath = jarPath,
                directoryLabel = "plugin cache directory"
            )
        }
    }
}
