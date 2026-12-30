package org.wip.plugintoolkit.features.plugin.logic

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.encodeURLPathPart
import io.ktor.utils.io.readAvailable
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.core.utils.FileSystem
import org.wip.plugintoolkit.core.utils.RealFileSystem
import org.wip.plugintoolkit.core.utils.VersionUtils
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.plugin.model.PluginLifecycleStatus
import org.wip.plugintoolkit.features.plugin.utils.PluginCompatibilityUtils
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.repository.model.ExtensionPlugin
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import kotlin.time.Clock

/**
 * Rich result returned by additive ID-returning installation methods so callers can identify
 * the installed plugin directly without racing on `StateFlow` queries.
 */
data class InstalledPluginResult(
    val pkg: String,
    val plugin: InstalledPlugin,
    val manifest: PluginManifest?
)

/**
 * Handles the installation and removal of plugin files.
 * Coordinates with [PluginRegistry] for state updates and [PluginLifecycleManager] for unloading.
 */
class PluginInstaller(
    private val registry: PluginRegistry,
    private val repoManager: RepoManager,
    private val lifecycleManager: PluginLifecycleManager,
    private val settingsRepository: SettingsRepository,
    private val jobManager: JobManager,
    private val client: HttpClient,
    private val fileSystem: FileSystem,
    private val maxPluginDownloadBytes: Long = DEFAULT_MAX_PLUGIN_DOWNLOAD_BYTES,
    private val maxAssetDownloadBytes: Long = DEFAULT_MAX_ASSET_DOWNLOAD_BYTES
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val noRedirectClient: HttpClient = getOrCreateNoRedirectHttpClient(client)

    init {
        require(maxPluginDownloadBytes >= 0L) { "maxPluginDownloadBytes must be non-negative" }
        require(maxAssetDownloadBytes >= 0L) { "maxAssetDownloadBytes must be non-negative" }
    }

    /**
     * Installs a plugin from a local JAR file.
     */
    suspend fun installLocal(filePath: String, targetFolderPath: String): Result<PluginManifest?> {
        return installLocalWithResult(filePath, targetFolderPath).map { it.manifest }
    }

    /**
     * Installs a plugin from a local JAR file and returns the installed package ID, record, and manifest.
     */
    suspend fun installLocalWithResult(
        filePath: String,
        targetFolderPath: String
    ): Result<InstalledPluginResult> {
        Logger.i { "Installing local plugin from: $filePath into $targetFolderPath" }
        return try {
            val normalizedTarget = normalizePath(targetFolderPath)
            val jarFileName = filePath.replace('\\', '/').substringAfterLast("/")
            PluginPathValidation.requireValidPlainFileName(jarFileName)

            if (!fileSystem.exists(filePath)) {
                return Result.failure(IllegalArgumentException("Source plugin file not found: $filePath"))
            }

            val manifest = getManifestFromJar(filePath)
            val candidatePkg = manifest?.plugin?.id ?: jarFileName.substringBeforeLast(".")
            val pkg = PluginPathValidation.requireValidPackageId(candidatePkg)

            val name = manifest?.plugin?.name ?: pkg
            val version = manifest?.plugin?.version ?: "1.0.0"
            val description = manifest?.plugin?.description
            val pluginDir = "$normalizedTarget/$pkg"
            val dest = "$pluginDir/$jarFileName"

            assertPathContainedIn(normalizedTarget, pluginDir, allowEqual = false)
            assertPathContainedIn(pluginDir, dest, allowEqual = false)

            fileSystem.mkdirs(normalizedTarget)
            fileSystem.mkdirs(pluginDir)

            // Unload existing plugin if present to release file locks and in-memory caches
            unloadExistingPluginBestEffort(pkg)

            // Remove previous JAR if filename changed
            removePreviousJarIfChanged(pkg, pluginDir, jarFileName)

            fileSystem.copyFile(filePath, dest)

            val (isCompatible, compError) = manifest?.let { checkCompatibility(it) } ?: (true to null)
            val jarSha256 = PluginSecurity.computeFileSha256(dest)
            val jarSize = getLocalFileSize(dest)

            PluginTrustStore.write(
                pluginDir = pluginDir,
                metadata = PluginTrustMetadata(
                    pkg = pkg,
                    repoUrl = null,
                    pinnedPublicKey = null,
                    pinnedKeyFingerprint = null,
                    jarFileName = jarFileName,
                    jarSha256 = jarSha256,
                    jarSizeBytes = jarSize
                ),
                fileSystem = fileSystem
            )

            val newPlugin = InstalledPlugin(
                pkg = pkg,
                name = name,
                version = version,
                installPath = pluginDir,
                jarFileName = jarFileName,
                description = description,
                isValidated = false,
                isCompatible = isCompatible,
                compatibilityError = compError,
                supportedOs = manifest?.plugin?.supportedOs ?: emptyList(),
                targetAppVersion = manifest?.requirements?.targetAppVersion
            )

            registry.addOrUpdatePlugin(newPlugin)
            Logger.i { "Successfully installed local plugin: $pkg" }
            Result.success(InstalledPluginResult(pkg = pkg, plugin = newPlugin, manifest = manifest))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Logger.e(t) { "Failed local installation: $filePath" }
            Result.failure(t)
        }
    }

    fun getManifestFromJar(jarPath: String): PluginManifest? {
        val manifestContent = fileSystem.readFileFromZip(jarPath, "manifest.json")
            ?: fileSystem.readFileFromZip(jarPath, "META-INF/manifest.json")

        return manifestContent?.let {
            try {
                json.decodeFromString<PluginManifest>(it)
            } catch (e: Exception) {
                Logger.w { "Failed to parse manifest from jar $jarPath: ${e.message}" }
                null
            }
        }
    }

    /**
     * Installs a plugin from a remote (or local-directory) repository.
     *
     * Returns `Result.success(null)` when signature verification fails in non-strict mode so
     * downstream post-install setup/validation hooks are skipped while preserving the quarantined
     * `CONFIRM_SIGNATURE` state.
     */
    suspend fun installRemote(
        plugin: ExtensionPlugin,
        targetFolderPath: String,
        onDownloadProgress: ((bytesRead: Long, totalBytes: Long?, fraction: Float) -> Unit)? = null,
        onProgress: ((Float) -> Unit)? = null
    ): Result<PluginManifest?> {
        return installRemoteWithResult(
            plugin = plugin,
            targetFolderPath = targetFolderPath,
            onDownloadProgress = onDownloadProgress,
            onProgress = onProgress
        ).map { installed ->
            if (installed.plugin.isEnabled && installed.plugin.requiredAction != REQUIRED_ACTION_CONFIRM_SIGNATURE) {
                installed.manifest
            } else {
                null
            }
        }
    }

    /**
     * Stages, cryptographically verifies, and installs a plugin from a repository, returning
     * the created [InstalledPluginResult] directly.
     */
    suspend fun installRemoteWithResult(
        plugin: ExtensionPlugin,
        targetFolderPath: String,
        onDownloadProgress: ((bytesRead: Long, totalBytes: Long?, fraction: Float) -> Unit)? = null,
        onProgress: ((Float) -> Unit)? = null
    ): Result<InstalledPluginResult> {
        Logger.i { "Installing remote plugin: ${plugin.pkg} from ${plugin.repoUrl}" }
        var stagingDirToCleanup: String? = null
        val isRealFs = fileSystem is RealFileSystem

        return try {
            val pkg = PluginPathValidation.requireValidPackageId(plugin.pkg)
            val fileName = PluginPathValidation.requireValidPlainFileName(plugin.fileName)
            val normalizedTarget = normalizePath(targetFolderPath)
            val pluginDir = "$normalizedTarget/$pkg"
            val destFile = "$pluginDir/$fileName"

            assertPathContainedIn(normalizedTarget, pluginDir, allowEqual = false)
            assertPathContainedIn(pluginDir, destFile, allowEqual = false)

            val rawRepoUrl = plugin.repoUrl ?: return Result.failure(IllegalArgumentException("Missing repo URL"))
            val repoUrl = RepoManager.cleanUrl(rawRepoUrl)
            val repo = repoManager.repositories.value.find { RepoManager.cleanUrl(it.url) == repoUrl }
            val isLocal = RepoManager.isLocalUrl(repoUrl)
            val pluginsFolder = repo?.pluginsFolder ?: "plugins"
            PluginPathValidation.requireValidRelativeFolder(pluginsFolder)

            val baseLocation = repo?.getBaseLocation() ?: RepoManager.getBaseLocation(repoUrl)
            if (!isLocal) {
                repoManager.validateRemoteUrl(repoUrl)
            }

            // 1. Download or copy into a private temporary staging file BEFORE touching destFile/pluginDir.
            val stagingDir = if (isRealFs) {
                normalizePath(createPrivateStagingDirectory("ptk-plugin-stage-"))
            } else {
                "$normalizedTarget/.staging/${pkg}_${stagingCounter.incrementAndGet()}"
            }
            stagingDirToCleanup = stagingDir
            val stagedJarPath = "$stagingDir/$fileName"
            assertPathContainedIn(stagingDir, stagedJarPath, allowEqual = false)

            val downloadMetrics: DownloadMetrics = if (isLocal) {
                val localBase = RepoManager.normalizeLocalPath(baseLocation)
                val sourceJar = "$localBase/$pluginsFolder/$pkg/$fileName"
                assertPathContainedIn(localBase, sourceJar, allowEqual = false)
                if (!fileSystem.exists(sourceJar)) {
                    return Result.failure(Exception("Source plugin file not found: $sourceJar"))
                }
                if (isRealFs) {
                    val sourceSize = getLocalFileSize(sourceJar)
                        ?: return Result.failure(Exception("Source plugin is not a regular file: $sourceJar"))
                    if (sourceSize > maxPluginDownloadBytes) {
                        return Result.failure(
                            IllegalStateException(
                                "Local plugin size ($sourceSize bytes) exceeds maximum allowed limit ($maxPluginDownloadBytes bytes)"
                            )
                        )
                    }
                }
                if (!isRealFs) {
                    fileSystem.mkdirs(stagingDir)
                }
                fileSystem.copyFile(sourceJar, stagedJarPath)
                onProgress?.invoke(0.85f)
                DownloadMetrics(
                    bytesRead = getLocalFileSize(stagedJarPath) ?: 0L,
                    sha256Hex = PluginSecurity.computeFileSha256(stagedJarPath)
                )
            } else {
                val encodedPluginsFolder = encodeRelativePathSegments(pluginsFolder)
                val remoteBaseUrl = "$baseLocation/$encodedPluginsFolder/${pkg.encodeURLPathPart()}"
                val pluginFileUrl = "$remoteBaseUrl/${fileName.encodeURLPathPart()}"
                repoManager.validateRemoteUrl(pluginFileUrl)
                if (!isRealFs) {
                    fileSystem.mkdirs(stagingDir)
                }
                val scaledProgress: ((Float) -> Unit)? = onProgress?.let { cb ->
                    { fraction -> cb((fraction.coerceIn(0f, 1f)) * 0.85f) }
                }
                downloadFile(
                    url = pluginFileUrl,
                    dest = stagedJarPath,
                    maxBytes = maxPluginDownloadBytes,
                    onProgress = scaledProgress,
                    onDownloadProgress = onDownloadProgress
                ).getOrElse { return Result.failure(it) }
            }

            onProgress?.invoke(0.90f)

            // 2. Verify actual downloaded JAR SHA-256 against claimed hash (if provided).
            val expectedHash = plugin.hash?.trim()?.takeIf { it.isNotEmpty() }
            if (expectedHash != null) {
                val normalizedExpected = PluginPathValidation.normalizeHexDigest(expectedHash)
                val actualSha256 = downloadMetrics.sha256Hex
                if (actualSha256 == null || !actualSha256.equals(normalizedExpected, ignoreCase = true)) {
                    return Result.failure(
                        SecurityException(
                            "Plugin hash verification failed for $pkg: expected '$normalizedExpected', actual '$actualSha256'"
                        )
                    )
                }
            }

            // 3. Verify manifest.plugin.id == plugin.pkg on the staged JAR BEFORE committing to pluginDir.
            val stagedManifest = getManifestFromJar(stagedJarPath)
            if (stagedManifest != null) {
                PluginPathValidation.requireValidPackageId(stagedManifest.plugin.id)
                if (stagedManifest.plugin.id != pkg) {
                    return Result.failure(
                        SecurityException(
                            "Plugin manifest ID '${stagedManifest.plugin.id}' does not match expected package '$pkg'"
                        )
                    )
                }
            } else if (isRealFs) {
                return Result.failure(
                    SecurityException("Plugin archive for '$pkg' does not contain a valid manifest.json")
                )
            }

            // 4. Verify signature and pinned key consistency BEFORE committing to pluginDir.
            val publicKey = repo?.signPublicKey?.trim()?.takeIf { it.isNotEmpty() }
            val strictChecking = settingsRepository.settings.value.extensions.strictSignatureChecking

            val existingTrust = PluginTrustStore.read(pluginDir, fileSystem)
            val incomingFingerprint = publicKey?.let { PluginSecurity.publicKeyFingerprint(it) }
            val existingPinnedFp = existingTrust?.pinnedKeyFingerprint?.takeIf { it.isNotBlank() }
                ?: existingTrust?.pinnedPublicKey?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { PluginSecurity.publicKeyFingerprint(it) }
            if (existingTrust?.repoUrl?.let { RepoManager.cleanUrl(it) } == repoUrl && existingPinnedFp != null) {
                if (incomingFingerprint == null) {
                    return Result.failure(
                        SecurityException(
                            "Pinned signing key was removed for plugin '$pkg' from '$repoUrl'"
                        )
                    )
                }
                if (existingPinnedFp != incomingFingerprint) {
                    return Result.failure(
                        SecurityException(
                            "Pinned signing key mismatch for plugin '$pkg' from '$repoUrl'"
                        )
                    )
                }
            }

            val isSignatureValid: Boolean
            val signatureFailureReason: String?
            if (plugin.isSignatureValid == false) {
                isSignatureValid = false
                signatureFailureReason = "Invalid Signature"
            } else if (publicKey != null) {
                val jarValid = PluginSecurity.verify(stagedJarPath, publicKey)
                val detachedValid = if (!plugin.signature.isNullOrBlank()) {
                    val dataToVerify = expectedHash ?: downloadMetrics.sha256Hex
                    dataToVerify != null && PluginSecurity.verifyDetached(dataToVerify, plugin.signature!!, publicKey)
                } else {
                    true
                }
                isSignatureValid = jarValid && detachedValid
                signatureFailureReason = if (isSignatureValid) null else "Invalid Signature"
            } else {
                Logger.w { "No trusted public key found for repo $repoUrl while installing $pkg" }
                isSignatureValid = false
                signatureFailureReason = "Missing repository signing key"
            }

            if (!isSignatureValid) {
                Logger.w { "Signature verification failed for $pkg ($signatureFailureReason)" }
                if (strictChecking) {
                    val message = if (publicKey != null) {
                        "Plugin signature verification failed (strict checking enabled)"
                    } else {
                        "Plugin signature verification failed: repository has no trusted public key (strict checking enabled)"
                    }
                    return Result.failure(SecurityException(message))
                }
            }

            onProgress?.invoke(0.95f)

            // 5. Commit staged JAR to pluginDir ONLY after verification passed (or non-strict quarantine).
            assertPathContainedIn(normalizedTarget, pluginDir, allowEqual = false)
            assertPathContainedIn(pluginDir, destFile, allowEqual = false)

            val existedBeforeCommit = fileSystem.exists(pluginDir)
            unloadExistingPluginBestEffort(pkg)
            fileSystem.mkdirs(normalizedTarget)
            fileSystem.mkdirs(pluginDir)
            removePreviousJarIfChanged(pkg, pluginDir, fileName)

            if (isRealFs) {
                moveOrCopyStagingFile(stagedJarPath, destFile)
            } else {
                fileSystem.copyFile(stagedJarPath, destFile)
            }

            // Re-check manifest if using a non-RealFileSystem fake keyed by destination path.
            val finalManifest = stagedManifest ?: getManifestFromJar(destFile)
            if (stagedManifest == null && finalManifest != null) {
                val manifestIdValid = PluginPathValidation.isValidPackageId(finalManifest.plugin.id) &&
                    finalManifest.plugin.id == pkg
                if (!manifestIdValid) {
                    rollbackUncommittedDest(destFile, pluginDir, existedBeforeCommit, normalizedTarget)
                    return Result.failure(
                        SecurityException(
                            "Plugin manifest ID '${finalManifest.plugin.id}' does not match expected package '$pkg'"
                        )
                    )
                }
            }

            // 6. Copy/download optional icon and changelog assets after JAR is safely verified & committed.
            installOptionalAssets(
                isLocal = isLocal,
                baseLocation = baseLocation,
                pluginsFolder = pluginsFolder,
                pkg = pkg,
                pluginDir = pluginDir
            )

            // 7. Persist trust metadata sidecar (pinned public key + fingerprint + JAR digest/size).
            val committedSha256 = downloadMetrics.sha256Hex ?: PluginSecurity.computeFileSha256(destFile)
            val committedSize = getLocalFileSize(destFile) ?: downloadMetrics.bytesRead.takeIf { it > 0L }
            PluginTrustStore.write(
                pluginDir = pluginDir,
                metadata = PluginTrustMetadata(
                    pkg = pkg,
                    repoUrl = repoUrl,
                    pinnedPublicKey = publicKey,
                    pinnedKeyFingerprint = incomingFingerprint,
                    jarFileName = fileName,
                    jarSha256 = committedSha256,
                    jarSizeBytes = committedSize
                ),
                fileSystem = fileSystem
            )

            val (isCompatible, compError) = finalManifest?.let { checkCompatibility(it) } ?: (true to null)
            val newPlugin = InstalledPlugin(
                pkg = pkg,
                name = plugin.name,
                version = plugin.version,
                installPath = pluginDir,
                repoUrl = repoUrl,
                jarFileName = fileName,
                description = plugin.description,
                isEnabled = isSignatureValid,
                isValidated = false,
                status = if (isSignatureValid) PluginLifecycleStatus.PENDING_SETUP else PluginLifecycleStatus.DISABLED,
                isCompatible = isCompatible,
                compatibilityError = compError,
                requiredAction = if (!isSignatureValid) REQUIRED_ACTION_CONFIRM_SIGNATURE else null,
                loadError = if (!isSignatureValid) signatureFailureReason else null,
                supportedOs = finalManifest?.plugin?.supportedOs ?: emptyList(),
                targetAppVersion = finalManifest?.requirements?.targetAppVersion ?: plugin.minAppVersion
            )
            registry.addOrUpdatePlugin(newPlugin)
            Logger.i { "Successfully installed remote plugin: $pkg (signatureValid=$isSignatureValid)" }
            onProgress?.invoke(1.0f)
            Result.success(InstalledPluginResult(pkg = pkg, plugin = newPlugin, manifest = finalManifest))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Logger.e(t) { "Failed remote installation: ${plugin.pkg}" }
            Result.failure(t)
        } finally {
            stagingDirToCleanup?.let { dir ->
                if (isRealFs) {
                    deleteFileOrDirectoryQuietly(dir)
                } else {
                    runCatching { fileSystem.deleteDirectory(dir) }
                }
            }
        }
    }

    suspend fun enqueueRemoteInstall(plugin: ExtensionPlugin, targetFolderPath: String) {
        enqueueRemoteInstallReturningJobId(plugin, targetFolderPath)
    }

    /**
     * Enqueues a remote installation job and returns its job ID directly (or the existing active
     * installation job ID if one is already queued/running for this plugin).
     */
    suspend fun enqueueRemoteInstallReturningJobId(
        plugin: ExtensionPlugin,
        targetFolderPath: String
    ): String {
        val pkg = PluginPathValidation.requireValidPackageId(plugin.pkg)
        PluginPathValidation.requireValidPlainFileName(plugin.fileName)

        val activeJob = jobManager.jobs.value.firstOrNull {
            it.pluginId == pkg &&
                (it.type == JobType.PluginInstallation ||
                    it.type == JobType.Setup ||
                    it.type == JobType.Update ||
                    it.type == JobType.Validation) &&
                (it.status == JobStatus.Running || it.status == JobStatus.Queued)
        }
        if (activeJob != null) {
            Logger.w { "Installation for $pkg is already queued or running (jobId=${activeJob.id}). Skipping duplicate enqueue." }
            return activeJob.id
        }

        val jobId = "install_${pkg}_${Clock.System.now().toEpochMilliseconds()}_${jobSequence.incrementAndGet()}"
        Logger.i { "Enqueuing remote installation for: $pkg (jobId=$jobId)" }
        val job = BackgroundJob(
            id = jobId,
            name = "Installing: ${plugin.name}",
            type = JobType.PluginInstallation,
            pluginId = pkg,
            capabilityName = "install",
            parameters = mapOf(
                "pluginJson" to Json.encodeToJsonElement(
                    ExtensionPlugin.serializer(),
                    plugin
                ),
                "targetFolderPath" to JsonPrimitive(targetFolderPath)
            ),
            isCancellable = true,
            isPausable = false
        )
        jobManager.enqueueJob(job)
        return jobId
    }

    /**
     * Uninstalls a plugin and removes its directory after verifying canonical containment inside
     * a managed plugin folder.
     */
    suspend fun uninstall(pkg: String): Result<Unit> {
        Logger.i { "Uninstalling plugin: $pkg" }
        try {
            PluginPathValidation.requireValidPackageId(pkg)
        } catch (e: IllegalArgumentException) {
            return Result.failure(e)
        }

        val plugin = registry.getPlugin(pkg) ?: return Result.failure(Exception("Plugin $pkg not found"))

        val normalizedInstallPath = normalizePath(plugin.installPath)
        val leafName = normalizedInstallPath.substringAfterLast("/")
        if (leafName != pkg) {
            return Result.failure(
                SecurityException(
                    "Refusing to uninstall '$pkg': install path '${plugin.installPath}' does not match package ID"
                )
            )
        }

        val managedFolders = registry.getManagedFolders().filter { it.isNotBlank() }
        val containedInManagedFolder = managedFolders.any { folder ->
            runCatching { assertPathContainedIn(folder, plugin.installPath, allowEqual = false) }.isSuccess
        }
        if (!containedInManagedFolder) {
            return Result.failure(
                SecurityException(
                    "Refusing to uninstall '$pkg': install path '${plugin.installPath}' is outside managed plugin folders"
                )
            )
        }

        // Unload safely (includes job check)
        try {
            lifecycleManager.unloadPlugin(pkg)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        }

        try {
            if (fileSystem is RealFileSystem) {
                deleteFileOrDirectoryQuietly(plugin.installPath)
            } else {
                fileSystem.deleteDirectory(plugin.installPath)
            }
        } catch (e: Exception) {
            Logger.w(e) { "Failed to fully delete plugin directory for $pkg (it may be locked by the OS), but it will be removed from registry." }
        }

        registry.removePlugin(pkg)
        Logger.i { "Successfully uninstalled plugin: $pkg" }
        return Result.success(Unit)
    }

    /**
     * Updates a local plugin by installing a new JAR over the existing path after verifying
     * package ID consistency and install path containment.
     */
    suspend fun updateLocal(pkg: String, newJarPath: String): Result<PluginManifest?> {
        try {
            PluginPathValidation.requireValidPackageId(pkg)
        } catch (e: IllegalArgumentException) {
            return Result.failure(e)
        }
        val plugin = registry.getPlugin(pkg) ?: return Result.failure(Exception("Plugin $pkg not found"))
        val targetFolder = resolveValidatedUpdateTargetFolder(pkg, plugin).getOrElse {
            return Result.failure(it)
        }

        val jarFileName = newJarPath.replace('\\', '/').substringAfterLast("/")
        try {
            PluginPathValidation.requireValidPlainFileName(jarFileName)
        } catch (e: IllegalArgumentException) {
            return Result.failure(e)
        }
        if (!fileSystem.exists(newJarPath)) {
            return Result.failure(IllegalArgumentException("Source plugin file not found: $newJarPath"))
        }
        val incomingManifest = getManifestFromJar(newJarPath)
        val incomingPkg = incomingManifest?.plugin?.id ?: jarFileName.substringBeforeLast(".")
        if (incomingPkg != pkg) {
            return Result.failure(
                SecurityException(
                    "Refusing local update for '$pkg': incoming JAR package ID '$incomingPkg' does not match"
                )
            )
        }

        try {
            lifecycleManager.unloadPlugin(pkg)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        }
        return installLocal(newJarPath, targetFolder)
    }

    /**
     * Updates a remote plugin after verifying package ID and install path containment.
     */
    suspend fun updateRemote(pkg: String): Result<PluginManifest?> {
        try {
            PluginPathValidation.requireValidPackageId(pkg)
        } catch (e: IllegalArgumentException) {
            return Result.failure(e)
        }
        val update = getUpdate(pkg) ?: return Result.failure(Exception("No update available for $pkg"))
        val plugin = registry.getPlugin(pkg) ?: return Result.failure(Exception("Plugin $pkg not found"))
        val targetFolder = resolveValidatedUpdateTargetFolder(pkg, plugin).getOrElse {
            return Result.failure(it)
        }
        try {
            lifecycleManager.unloadPlugin(pkg)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        }
        return installRemote(update, targetFolder)
    }

    private fun resolveValidatedUpdateTargetFolder(pkg: String, plugin: InstalledPlugin): Result<String> {
        val normalizedInstallPath = normalizePath(plugin.installPath)
        val leafName = normalizedInstallPath.substringAfterLast("/")
        if (leafName != pkg) {
            return Result.failure(
                SecurityException(
                    "Refusing to update '$pkg': install path '${plugin.installPath}' does not match package ID"
                )
            )
        }
        val parentDir = normalizedInstallPath.substringBeforeLast("/", missingDelimiterValue = "")
        if (parentDir.isBlank()) {
            return Result.failure(
                SecurityException("Refusing to update '$pkg': invalid parent directory for '${plugin.installPath}'")
            )
        }
        try {
            assertPathContainedIn(parentDir, plugin.installPath, allowEqual = false)
        } catch (e: Exception) {
            return Result.failure(SecurityException("Refusing to update '$pkg': ${e.message}", e))
        }
        if (fileSystem is RealFileSystem) {
            val managedFolders = registry.getManagedFolders().filter { it.isNotBlank() }
            val containedInManagedFolder = managedFolders.any { folder ->
                runCatching { assertPathContainedIn(folder, plugin.installPath, allowEqual = false) }.isSuccess
            }
            if (!containedInManagedFolder) {
                return Result.failure(
                    SecurityException(
                        "Refusing to update '$pkg': install path '${plugin.installPath}' is outside managed plugin folders"
                    )
                )
            }
        }
        return Result.success(parentDir)
    }

    /**
     * Clears the plugin's file directory.
     */
    fun clearFiles(pkg: String): Result<Unit> {
        try {
            PluginPathValidation.requireValidPackageId(pkg)
        } catch (e: IllegalArgumentException) {
            return Result.failure(e)
        }
        val plugin = registry.getPlugin(pkg) ?: return Result.failure(Exception("Plugin $pkg not found"))
        val filesPath = "${normalizePath(plugin.installPath)}/files"
        return try {
            assertPathContainedIn(plugin.installPath, filesPath, allowEqual = false)
            if (fileSystem.exists(filesPath)) {
                fileSystem.listFiles(filesPath).forEach { entry ->
                    val childName = entry.replace('\\', '/').substringAfterLast("/")
                    PluginPathValidation.requireValidPlainFileName(childName)
                    val path = "$filesPath/$childName"
                    assertPathContainedIn(filesPath, path, allowEqual = false)
                    fileSystem.deleteDirectory(path)
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Checks if an update is available for the given plugin.
     */
    fun getUpdate(pkg: String): ExtensionPlugin? {
        val installed = registry.getPlugin(pkg) ?: return null
        val overrideUrl = repoManager.getPackageSourceOverride(pkg)
        val targetRepoUrl = overrideUrl ?: installed.repoUrl

        val candidate = if (targetRepoUrl != null) {
            repoManager.plugins.value[targetRepoUrl]?.find { it.pkg == pkg }
        } else {
            null
        }

        val remote = candidate ?: if (overrideUrl == null) {
            repoManager.plugins.value.values.flatten().find { it.pkg == pkg }
        } else {
            null
        }

        return if (remote != null && VersionUtils.compare(remote.version, installed.version) > 0) {
            remote
        } else {
            null
        }
    }

    private suspend fun unloadExistingPluginBestEffort(pkg: String) {
        try {
            lifecycleManager.unloadPlugin(pkg)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Logger.w { "Could not unload plugin $pkg before install/reinstall: ${t.message}" }
        }
        PluginLoader.unloadPluginById(pkg)
    }

    private fun removePreviousJarIfChanged(pkg: String, pluginDir: String, newJarFileName: String) {
        val existingPlugin = registry.getPlugin(pkg)
        val oldFileName = existingPlugin?.jarFileName
        if (oldFileName != null && oldFileName != newJarFileName) {
            if (!PluginPathValidation.isValidPlainFileName(oldFileName)) {
                Logger.w { "Skipping deletion of invalid previous JAR filename '$oldFileName' for $pkg" }
                return
            }
            val oldJarPath = "$pluginDir/$oldFileName"
            try {
                assertPathContainedIn(pluginDir, oldJarPath, allowEqual = false)
                fileSystem.deleteDirectory(oldJarPath)
            } catch (t: Throwable) {
                Logger.w { "Could not delete old JAR $oldJarPath: ${t.message}" }
            }
        }
    }

    private fun rollbackUncommittedDest(
        destFile: String,
        pluginDir: String,
        existedBeforeCommit: Boolean,
        normalizedTarget: String
    ) {
        runCatching {
            assertPathContainedIn(pluginDir, destFile, allowEqual = false)
            fileSystem.deleteDirectory(destFile)
            if (!existedBeforeCommit) {
                assertPathContainedIn(normalizedTarget, pluginDir, allowEqual = false)
                fileSystem.deleteDirectory(pluginDir)
            }
        }
    }

    private suspend fun installOptionalAssets(
        isLocal: Boolean,
        baseLocation: String,
        pluginsFolder: String,
        pkg: String,
        pluginDir: String
    ) {
        if (isLocal) {
            val localBase = RepoManager.normalizeLocalPath(baseLocation)
            val assetDir = "$localBase/$pluginsFolder/$pkg"
            OPTIONAL_ASSET_NAMES.forEach { assetName ->
                val src = "$assetDir/$assetName"
                val dst = "$pluginDir/$assetName"
                try {
                    assertPathContainedIn(localBase, src, allowEqual = false)
                    assertPathContainedIn(pluginDir, dst, allowEqual = false)
                    if (fileSystem.exists(src)) {
                        fileSystem.copyFile(src, dst)
                    }
                } catch (e: Exception) {
                    Logger.w { "Skipping optional local asset '$assetName' for $pkg: ${e.message}" }
                }
            }
        } else {
            val encodedPluginsFolder = encodeRelativePathSegments(pluginsFolder)
            val remoteBaseUrl = "$baseLocation/$encodedPluginsFolder/${pkg.encodeURLPathPart()}"
            OPTIONAL_ASSET_NAMES.forEach { assetName ->
                val dst = "$pluginDir/$assetName"
                try {
                    assertPathContainedIn(pluginDir, dst, allowEqual = false)
                    downloadFile(
                        url = "$remoteBaseUrl/$assetName",
                        dest = dst,
                        maxBytes = maxAssetDownloadBytes
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Optional assets are best-effort.
                }
            }
        }
    }

    private fun checkCompatibility(manifest: PluginManifest): Pair<Boolean, String?> {
        return PluginCompatibilityUtils.checkCompatibility(manifest)
    }

    private fun normalizePath(path: String): String {
        return path.replace('\\', '/').removeSuffix("/")
    }

    private fun encodeRelativePathSegments(folder: String): String {
        return folder.split('/').joinToString("/") { it.encodeURLPathPart() }
    }

    private suspend fun downloadFile(
        url: String,
        dest: String,
        maxBytes: Long,
        onProgress: ((Float) -> Unit)? = null,
        onDownloadProgress: ((bytesRead: Long, totalBytes: Long?, fraction: Float) -> Unit)? = null
    ): Result<DownloadMetrics> {
        val isRealFs = fileSystem is RealFileSystem
        try {
            var currentUrl = url
            var redirects = 0
            while (true) {
                repoManager.validateRemoteUrl(currentUrl)
                val hopResult: DownloadHopResult = noRedirectClient.prepareGet(currentUrl) {
                    timeout {
                        requestTimeoutMillis = DOWNLOAD_REQUEST_TIMEOUT_MS
                        socketTimeoutMillis = DOWNLOAD_SOCKET_TIMEOUT_MS
                        connectTimeoutMillis = DOWNLOAD_CONNECT_TIMEOUT_MS
                    }
                }.execute { response ->
                    val finalUrl = response.call.request.url.toString()
                    repoManager.validateRemoteRedirectUrl(currentUrl, finalUrl)

                    val statusCode = response.status.value
                    val location = response.headers[HttpHeaders.Location]?.takeIf { it.isNotBlank() }
                    if (statusCode in REDIRECT_STATUS_CODES && location != null) {
                        if (redirects >= MAX_DOWNLOAD_REDIRECTS) {
                            return@execute DownloadHopResult.Failure(
                                SecurityException("Exceeded maximum HTTP redirects ($MAX_DOWNLOAD_REDIRECTS) for $url")
                            )
                        }
                        return@execute DownloadHopResult.Redirect(location)
                    }

                    if (statusCode !in HTTP_OK_MIN..HTTP_OK_MAX) {
                        return@execute DownloadHopResult.Failure(Exception("Failed to download: ${response.status}"))
                    }

                    val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                    if (contentLength != null && contentLength > maxBytes) {
                        return@execute DownloadHopResult.Failure(
                            IllegalStateException(
                                "Download Content-Length ($contentLength bytes) exceeds maximum allowed limit ($maxBytes bytes)"
                            )
                        )
                    }

                    val channel = response.bodyAsChannel()
                    val tempBuffer = ByteArray(STREAM_BUFFER_SIZE)
                    val hasher = createStreamingSha256Hasher()
                    var totalRead = 0L
                    var lastReportedFraction = -1f

                    if (isRealFs) {
                        try {
                            openStreamingFileWriter(dest).use { writer ->
                                while (!channel.isClosedForRead) {
                                    val read = channel.readAvailable(tempBuffer)
                                    if (read == -1) break
                                    if (read > 0) {
                                        totalRead += read
                                        if (totalRead > maxBytes) {
                                            throw IllegalStateException(
                                                "Downloaded file exceeded maximum allowed limit ($maxBytes bytes)"
                                            )
                                        }
                                        writer.write(tempBuffer, 0, read)
                                        hasher.update(tempBuffer, 0, read)
                                        lastReportedFraction = reportDownloadProgress(
                                            totalRead = totalRead,
                                            contentLength = contentLength,
                                            lastReportedFraction = lastReportedFraction,
                                            onProgress = onProgress,
                                            onDownloadProgress = onDownloadProgress
                                        )
                                    }
                                }
                                writer.flush()
                            }
                        } catch (t: Throwable) {
                            deleteFileOrDirectoryQuietly(dest)
                            throw t
                        }
                    } else {
                        val packet = Buffer()
                        while (!channel.isClosedForRead) {
                            val read = channel.readAvailable(tempBuffer)
                            if (read == -1) break
                            if (read > 0) {
                                totalRead += read
                                if (totalRead > maxBytes) {
                                    throw IllegalStateException(
                                        "Downloaded file exceeded maximum allowed limit ($maxBytes bytes)"
                                    )
                                }
                                packet.write(tempBuffer, 0, read)
                                hasher.update(tempBuffer, 0, read)
                                lastReportedFraction = reportDownloadProgress(
                                    totalRead = totalRead,
                                    contentLength = contentLength,
                                    lastReportedFraction = lastReportedFraction,
                                    onProgress = onProgress,
                                    onDownloadProgress = onDownloadProgress
                                )
                            }
                        }
                        fileSystem.saveFile(dest, packet.readByteArray())
                    }

                    if (onDownloadProgress != null) {
                        onDownloadProgress(totalRead, contentLength, 1.0f)
                    } else {
                        onProgress?.invoke(1.0f)
                    }
                    DownloadHopResult.Completed(
                        DownloadMetrics(bytesRead = totalRead, sha256Hex = hasher.digestHex())
                    )
                }

                when (hopResult) {
                    is DownloadHopResult.Completed -> return Result.success(hopResult.metrics)
                    is DownloadHopResult.Failure -> return Result.failure(hopResult.error)
                    is DownloadHopResult.Redirect -> {
                        redirects++
                        val nextUrl = try {
                            resolveRedirectUrl(currentUrl, hopResult.location)
                        } catch (e: IllegalArgumentException) {
                            return Result.failure(SecurityException(e.message ?: "Invalid redirect Location header", e))
                        }
                        repoManager.validateRemoteRedirectUrl(currentUrl, nextUrl)
                        currentUrl = nextUrl
                    }
                }
            }
        } catch (e: CancellationException) {
            if (isRealFs) {
                deleteFileOrDirectoryQuietly(dest)
            }
            throw e
        } catch (e: Exception) {
            if (isRealFs) {
                deleteFileOrDirectoryQuietly(dest)
            }
            return Result.failure(e)
        }
    }

    private fun reportDownloadProgress(
        totalRead: Long,
        contentLength: Long?,
        lastReportedFraction: Float,
        onProgress: ((Float) -> Unit)?,
        onDownloadProgress: ((bytesRead: Long, totalBytes: Long?, fraction: Float) -> Unit)?
    ): Float {
        val fraction = if (contentLength != null && contentLength > 0L) {
            (totalRead.toFloat() / contentLength).coerceIn(0f, 1f)
        } else {
            0f
        }
        return if (fraction - lastReportedFraction >= 0.01f || fraction >= 1.0f || contentLength == null) {
            if (onDownloadProgress != null) {
                onDownloadProgress(totalRead, contentLength, fraction)
            } else {
                onProgress?.invoke(fraction)
            }
            fraction
        } else {
            lastReportedFraction
        }
    }

    private data class DownloadMetrics(
        val bytesRead: Long,
        val sha256Hex: String?
    )

    private sealed interface DownloadHopResult {
        data class Completed(val metrics: DownloadMetrics) : DownloadHopResult
        data class Redirect(val location: String) : DownloadHopResult
        data class Failure(val error: Throwable) : DownloadHopResult
    }

    companion object {
        const val DEFAULT_MAX_PLUGIN_DOWNLOAD_BYTES: Long = 512L * 1024L * 1024L
        const val DEFAULT_MAX_ASSET_DOWNLOAD_BYTES: Long = 10L * 1024L * 1024L
        private const val REQUIRED_ACTION_CONFIRM_SIGNATURE = "CONFIRM_SIGNATURE"
        private const val STREAM_BUFFER_SIZE = 16_384
        private const val DOWNLOAD_REQUEST_TIMEOUT_MS = 60L * 60L * 1000L
        private const val DOWNLOAD_SOCKET_TIMEOUT_MS = 30_000L
        private const val DOWNLOAD_CONNECT_TIMEOUT_MS = 15_000L
        private const val MAX_DOWNLOAD_REDIRECTS = 5
        private const val HTTP_OK_MIN = 200
        private const val HTTP_OK_MAX = 299
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private val OPTIONAL_ASSET_NAMES = listOf("icon.png", "icon.webp", "icon.svg", "icon.jpg", "changelog.md")
        private val stagingCounter = atomic(0L)
        private val jobSequence = atomic(0L)
    }
}
