package org.wip.plugintoolkit.features.plugin.logic

import co.touchlab.kermit.Logger
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.utils.FileSystem
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.core.utils.RealFileSystem
import org.wip.plugintoolkit.core.utils.VersionUtils
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.plugin.model.PluginLifecycleStatus
import org.wip.plugintoolkit.features.plugin.utils.PluginCompatibilityUtils

/**
 * Handles discovery of plugins by scanning managed folders on the filesystem.
 */
class PluginScanner(
    private val registry: PluginRegistry,
    private val appConfig: SystemConfig,
    private val fileSystem: FileSystem = RealFileSystem()
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun normalizePath(path: String): String {
        return path.replace('\\', '/').removeSuffix("/")
    }

    private fun checkCompatibility(manifest: PluginManifest): Pair<Boolean, String?> {
        return PluginCompatibilityUtils.checkCompatibility(manifest)
    }

    private data class ScannedJarCandidate(
        val plugin: InstalledPlugin,
        val trustMetadataToWrite: PluginTrustMetadata?,
        val changed: Boolean
    )

    /**
     * Rescans all managed folders for JAR files and updates the registry state.
     * This is a "deep" scan that inspects JAR manifests and verifies JAR integrity metadata,
     * resetting `isValidated = false` whenever a JAR's filename, size, or SHA-256 hash changed.
     */
    suspend fun rescanManagedFolders() {
        val folders = registry.getManagedFolders()
        val allUpdatedPlugins = mutableListOf<InstalledPlugin>()
        var globalChanged = false

        folders.forEach { folderPath ->
            val normalizedFolder = normalizePath(folderPath)
            val trackingFile = "$normalizedFolder/${appConfig.INSTALLED_PLUGINS_FILE_NAME}"

            val existingContent = FileUtils.readFile(trackingFile)
            val existingPlugins = try {
                if (existingContent != null) json.decodeFromString<List<InstalledPlugin>>(existingContent) else emptyList()
            } catch (_: Exception) {
                emptyList()
            }.associateBy { it.pkg }

            val folderPlugins = mutableListOf<InstalledPlugin>()
            var folderChanged = false

            Logger.i { "Rescanning managed folder: $normalizedFolder" }
            FileUtils.listDirectories(normalizedFolder).forEach { dirPath ->
                val normalizedDir = normalizePath(dirPath)
                val folderName = normalizedDir.substringAfterLast("/")
                if (!PluginPathValidation.isValidPackageId(folderName)) {
                    Logger.w { "Skipping directory with invalid package folder name: $normalizedDir" }
                    return@forEach
                }
                val dirContained = runCatching {
                    assertPathContainedIn(normalizedFolder, normalizedDir, allowEqual = false)
                }.isSuccess
                if (!dirContained) {
                    Logger.w { "Skipping directory escaping managed folder '$normalizedFolder': $normalizedDir" }
                    return@forEach
                }

                val existingTrust = PluginTrustStore.read(normalizedDir, fileSystem)
                val jarFiles = FileUtils.listFiles(normalizedDir).filter { it.endsWith(".jar", ignoreCase = true) }
                val dirCandidates = mutableListOf<ScannedJarCandidate>()

                jarFiles.forEach { jarPath ->
                    val normalizedJarPath = normalizePath(jarPath)
                    val jarFileName = normalizedJarPath.substringAfterLast("/")
                    if (!PluginPathValidation.isValidPlainFileName(jarFileName)) {
                        Logger.w { "Skipping JAR with invalid filename: $normalizedJarPath" }
                        return@forEach
                    }
                    val jarContained = runCatching {
                        assertPathContainedIn(normalizedDir, normalizedJarPath, allowEqual = false)
                    }.isSuccess
                    if (!jarContained) {
                        Logger.w { "Skipping JAR escaping plugin directory '$normalizedDir': $normalizedJarPath" }
                        return@forEach
                    }

                    val manifestContent = FileUtils.readFileFromZip(normalizedJarPath, "manifest.json")
                        ?: FileUtils.readFileFromZip(normalizedJarPath, "META-INF/manifest.json")

                    if (manifestContent != null) {
                        try {
                            val manifest = json.decodeFromString<PluginManifest>(manifestContent)
                            val pkg = manifest.plugin.id

                            if (!PluginPathValidation.isValidPackageId(pkg)) {
                                Logger.w { "Skipping JAR in $normalizedDir: Invalid plugin ID '$pkg'" }
                                return@forEach
                            }

                            // We only accept the plugin if the folder name matches the package ID
                            if (folderName == pkg) {
                                val (isCompatible, compError) = checkCompatibility(manifest)
                                val currentSha256 = FileUtils.calculateFileChecksum(normalizedJarPath)
                                val currentSize = getLocalFileSize(normalizedJarPath)
                                val existing = existingPlugins[pkg]

                                if (existing != null) {
                                    val fileNameChanged = existing.jarFileName != null && existing.jarFileName != jarFileName
                                    val versionChanged = existing.version != manifest.plugin.version
                                    val trustMissing = existingTrust == null
                                    val trustPkgMismatch = existingTrust != null && existingTrust.pkg != pkg
                                    val trustFileNameChanged =
                                        existingTrust?.jarFileName != null && existingTrust.jarFileName != jarFileName
                                    val hashChanged = existingTrust?.jarSha256 != null &&
                                        (currentSha256 == null ||
                                            !existingTrust.jarSha256.equals(currentSha256, ignoreCase = true))
                                    val sizeChanged = existingTrust?.jarSizeBytes != null &&
                                        (currentSize == null || existingTrust.jarSizeBytes != currentSize)
                                    val hashMissing = existingTrust != null &&
                                        existingTrust.jarSha256 == null &&
                                        currentSha256 != null
                                    val sizeMissing = existingTrust != null &&
                                        existingTrust.jarSizeBytes == null &&
                                        currentSize != null

                                    val jarIntegrityChanged = fileNameChanged ||
                                        versionChanged ||
                                        trustMissing ||
                                        trustPkgMismatch ||
                                        trustFileNameChanged ||
                                        hashChanged ||
                                        sizeChanged ||
                                        hashMissing ||
                                        sizeMissing

                                    if (jarIntegrityChanged && existing.isValidated) {
                                        Logger.w {
                                            "Detected JAR integrity/metadata change for plugin '$pkg' " +
                                                "(hashChanged=$hashChanged, sizeChanged=$sizeChanged, " +
                                                "fileNameChanged=$fileNameChanged, trustMissing=$trustMissing); " +
                                                "resetting isValidated = false"
                                        }
                                    }

                                    val nextIsValidated = if (jarIntegrityChanged) false else existing.isValidated
                                    val nextStatus = if (jarIntegrityChanged) {
                                        if (!existing.isEnabled) {
                                            PluginLifecycleStatus.DISABLED
                                        } else {
                                            PluginLifecycleStatus.PENDING_SETUP
                                        }
                                    } else {
                                        existing.status
                                    }

                                    val updatedPlugin = existing.copy(
                                        name = manifest.plugin.name,
                                        version = manifest.plugin.version,
                                        installPath = normalizedDir,
                                        jarFileName = jarFileName,
                                        description = manifest.plugin.description,
                                        isValidated = nextIsValidated,
                                        status = nextStatus,
                                        isCompatible = isCompatible,
                                        compatibilityError = compError,
                                        supportedOs = manifest.plugin.supportedOs,
                                        targetAppVersion = manifest.requirements.targetAppVersion
                                    )

                                    val isRepoOrPinned = existing.repoUrl != null ||
                                        existingTrust?.repoUrl != null ||
                                        !existingTrust?.pinnedPublicKey.isNullOrBlank() ||
                                        !existingTrust?.pinnedKeyFingerprint.isNullOrBlank()

                                    // Never overwrite a repo-backed or pinned plugin's trusted JAR hash/size
                                    // during a filesystem rescan; only verified installs/loads may establish
                                    // trusted digests. For unpinned local plugins, update the local baseline
                                    // after resetting isValidated = false so re-validation can baseline the swap.
                                    val updatedTrust = if (jarIntegrityChanged && !isRepoOrPinned) {
                                        PluginTrustMetadata(
                                            pkg = pkg,
                                            repoUrl = null,
                                            pinnedPublicKey = null,
                                            pinnedKeyFingerprint = null,
                                            jarFileName = jarFileName,
                                            jarSha256 = currentSha256,
                                            jarSizeBytes = currentSize
                                        )
                                    } else {
                                        null
                                    }

                                    dirCandidates.add(
                                        ScannedJarCandidate(
                                            plugin = updatedPlugin,
                                            trustMetadataToWrite = updatedTrust,
                                            changed = jarIntegrityChanged || updatedPlugin != existing
                                        )
                                    )
                                } else {
                                    val matchingTrust = existingTrust?.takeIf { it.pkg == pkg }
                                    val isExistingPinnedTrust = matchingTrust?.repoUrl != null ||
                                        !matchingTrust?.pinnedPublicKey.isNullOrBlank() ||
                                        !matchingTrust?.pinnedKeyFingerprint.isNullOrBlank()
                                    val newPlugin = InstalledPlugin(
                                        pkg = pkg,
                                        name = manifest.plugin.name,
                                        version = manifest.plugin.version,
                                        installPath = normalizedDir,
                                        repoUrl = matchingTrust?.repoUrl,
                                        jarFileName = jarFileName,
                                        description = manifest.plugin.description,
                                        isValidated = false,
                                        isCompatible = isCompatible,
                                        compatibilityError = compError,
                                        supportedOs = manifest.plugin.supportedOs,
                                        targetAppVersion = manifest.requirements.targetAppVersion
                                    )
                                    val newTrust = if (isExistingPinnedTrust) {
                                        null
                                    } else {
                                        PluginTrustMetadata(
                                            pkg = pkg,
                                            repoUrl = null,
                                            pinnedPublicKey = null,
                                            pinnedKeyFingerprint = null,
                                            jarFileName = jarFileName,
                                            jarSha256 = currentSha256,
                                            jarSizeBytes = currentSize
                                        )
                                    }
                                    dirCandidates.add(
                                        ScannedJarCandidate(
                                            plugin = newPlugin,
                                            trustMetadataToWrite = newTrust,
                                            changed = true
                                        )
                                    )
                                }
                            } else {
                                Logger.w { "Skipping JAR in $normalizedDir: Folder name '$folderName' does not match plugin ID '$pkg'" }
                            }
                        } catch (t: Throwable) {
                            Logger.e(t) { "Failed to parse manifest from $normalizedJarPath" }
                        }
                    }
                }

                val bestCandidate = if (dirCandidates.size > 1) {
                    dirCandidates.maxWithOrNull { a, b -> VersionUtils.compare(a.plugin.version, b.plugin.version) }
                        ?: dirCandidates.first()
                } else {
                    dirCandidates.firstOrNull()
                }

                if (bestCandidate != null) {
                    bestCandidate.trustMetadataToWrite?.let { trust ->
                        runCatching { PluginTrustStore.write(normalizedDir, trust, fileSystem) }
                            .onFailure { Logger.w(it) { "Failed to persist trust metadata in $normalizedDir" } }
                    }
                    if (bestCandidate.changed) {
                        folderChanged = true
                    }
                    folderPlugins.add(bestCandidate.plugin)
                }
            }

            // Detect deletions
            if (folderPlugins.size != existingPlugins.size) {
                folderChanged = true
            }

            // Sync with disk if changed
            if (folderChanged || !FileUtils.exists(trackingFile)) {
                Logger.i { "Updating tracking file: $trackingFile with ${folderPlugins.size} plugins" }
                FileUtils.writeFile(trackingFile, json.encodeToString(folderPlugins))
                globalChanged = true
            }
            allUpdatedPlugins.addAll(folderPlugins)
        }

        val uniqueUpdatedPlugins = allUpdatedPlugins
            .groupBy { it.pkg }
            .values
            .map { list ->
                if (list.size == 1) {
                    list.first()
                } else {
                    list.maxWithOrNull { a, b -> VersionUtils.compare(a.version, b.version) } ?: list.first()
                }
            }

        // Sync with registry if anything changed globally
        if (globalChanged || uniqueUpdatedPlugins.size != registry.installedPlugins.value.size) {
            registry.updatePlugins { uniqueUpdatedPlugins }
        }
    }

    /**
     * Quickly refreshes the registry from the installed_plugins.json files without scanning JARs.
     */
    suspend fun refreshInstalledPlugins() {
        registry.loadFromManagedFolders()
    }
}
