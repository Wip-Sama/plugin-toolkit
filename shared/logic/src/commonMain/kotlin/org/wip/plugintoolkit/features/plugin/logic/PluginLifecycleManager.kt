package org.wip.plugintoolkit.features.plugin.logic

import co.touchlab.kermit.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import org.wip.plugintoolkit.api.ExecutionFileSystem
import org.wip.plugintoolkit.api.HostFileSystem
import org.wip.plugintoolkit.api.PluginContext
import org.wip.plugintoolkit.api.PluginFileSystem
import org.wip.plugintoolkit.api.PluginLogger
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginMigration
import org.wip.plugintoolkit.api.PluginNotificationType
import org.wip.plugintoolkit.api.PluginSecretStorage
import org.wip.plugintoolkit.api.NoOpPluginSecretStorage
import org.wip.plugintoolkit.api.NoOpPluginNetworkClient
import org.wip.plugintoolkit.api.PluginNetworkClient
import org.wip.plugintoolkit.api.PluginSignal
import org.wip.plugintoolkit.api.PluginSignalManager
import org.wip.plugintoolkit.api.PluginStorage
import org.wip.plugintoolkit.api.ProgressReporter
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.notification.NotificationType
import org.wip.plugintoolkit.core.utils.FileSystem
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.core.utils.RealFileSystem
import org.wip.plugintoolkit.core.utils.SecureStorage
import org.wip.plugintoolkit.core.utils.writeOwnerOnlyFileAtomically
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.getAllReferencedPluginIds
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.PluginUnplugBehavior
import org.wip.plugintoolkit.features.plugin.utils.PluginCompatibilityUtils
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentListOf
import org.wip.plugintoolkit.api.ProcessWatcher
import org.wip.plugintoolkit.features.job.utils.LiveProcessWatcher

import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.ReentrantLock

/**
 * Shared re-entrant per-plugin settings lock serializing read-modify-write persistence across
 * [PluginLifecycleManager] and [CapabilityExecutionService] without deadlocking when a plugin
 * updates settings from inside its own lifecycle hook.
 */
internal object PluginSettingsLocks {
    private val locks = ConcurrentHashMap<String, ReentrantLock>()

    inline fun <T> withLock(pkg: String, block: () -> T): T {
        val lock = locks.computeIfAbsent(pkg) { ReentrantLock() }
        lock.lock()
        return try {
            block()
        } finally {
            lock.unlock()
        }
    }
}

/**
 * Manages the runtime lifecycle of plugins (loading, unloading, context creation).
 * Ensures sequential operations per plugin to avoid race conditions during rapid reloads.
 */
class PluginLifecycleManager(
    private val registry: PluginRegistry,
    private val jobManager: JobManager,
    private val settingsRepository: SettingsRepository,
    private val fileSystem: FileSystem
) : KoinComponent {
    private val notificationService: NotificationService by inject()
    private val httpClient: io.ktor.client.HttpClient?
        get() = try {
            getKoin().getOrNull()
        } catch (_: Exception) {
            null
        }
    private val _loadedPlugins = MutableStateFlow<Set<String>>(emptySet())
    val loadedPlugins: StateFlow<Set<String>> = _loadedPlugins.asStateFlow()

    private val _loadingPlugins = MutableStateFlow<Set<String>>(emptySet())
    val loadingPlugins: StateFlow<Set<String>> = _loadingPlugins.asStateFlow()

    private val _pluginLoadingSteps = MutableStateFlow<Map<String, String>>(emptyMap())
    val pluginLoadingSteps: StateFlow<Map<String, String>> = _pluginLoadingSteps.asStateFlow()

    private val _pluginLocksState = MutableStateFlow<Map<String, Map<String, Boolean>>>(emptyMap())
    val pluginLocksState: StateFlow<Map<String, Map<String, Boolean>>> = _pluginLocksState.asStateFlow()

    // Cache for decrypted plugin settings to avoid redundant IO and decryption
    private val _pluginSettingsState = MutableStateFlow<Map<String, PluginSettingsStore>>(emptyMap())
    val pluginSettingsState: StateFlow<Map<String, PluginSettingsStore>> = _pluginSettingsState.asStateFlow()

    private val json = kotlinx.serialization.json.Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val pluginLocks = atomic(persistentMapOf<String, Mutex>())
    private val stagedVerifiedJars = atomic(persistentMapOf<String, StagedVerifiedJar>())

    private fun getPluginLock(pkg: String): Mutex {
        pluginLocks.value[pkg]?.let { return it }
        val newMutex = Mutex()
        pluginLocks.update { map ->
            if (map.containsKey(pkg)) map else map.putting(pkg, newMutex)
        }
        return pluginLocks.value.getValue(pkg)
    }

    /**
     * Loads a plugin into the JVM and initializes it.
     */
    suspend fun loadPlugin(pkg: String, forceReload: Boolean = false): Result<Unit> = getPluginLock(pkg).withLock {
        loadPluginInternal(pkg, forceReload)
    }

    private suspend fun loadPluginInternal(pkg: String, forceReload: Boolean = false): Result<Unit> {
        Logger.i { "Loading plugin: $pkg (forceReload=$forceReload)" }
        val plugin = registry.getPlugin(pkg) ?: return Result.failure(Exception("Plugin $pkg not found in registry"))

        if (!plugin.isEnabled) {
            if (plugin.requiredAction == REQUIRED_ACTION_CONFIRM_SIGNATURE) {
                val msg = plugin.loadError ?: "Plugin $pkg requires signature confirmation before loading"
                Logger.w { "Refusing to load quarantined plugin $pkg: $msg" }
                return Result.failure(SecurityException(msg))
            }
            Logger.d { "Plugin $pkg is disabled, skipping runtime load" }
            return Result.success(Unit)
        }

        _loadingPlugins.update { it + pkg }
        _pluginLoadingSteps.update { it + (pkg to "Starting load...") }
        var newlyStagedJar: StagedVerifiedJar? = null
        try {
            val jarFileName = plugin.jarFileName ?: (plugin.pkg.substringAfterLast(".") + ".jar")
            if (!PluginPathValidation.isValidPlainFileName(jarFileName)) {
                val msg = "Invalid plugin JAR filename '$jarFileName' for ${plugin.pkg}"
                Logger.w { msg }
                updateLoadError(pkg, msg)
                return Result.failure(SecurityException(msg))
            }
            val jarFile = "${plugin.installPath}/$jarFileName"
            try {
                assertPathContainedIn(plugin.installPath, jarFile, allowEqual = false)
            } catch (e: Exception) {
                val msg = "Plugin JAR path escapes install directory for ${plugin.pkg}: ${e.message}"
                Logger.w { msg }
                updateLoadError(pkg, msg)
                return Result.failure(SecurityException(msg, e))
            }

            val (isComp, compError) = PluginCompatibilityUtils.checkCompatibility(plugin, getManifest(pkg))
            if (!isComp || !plugin.isCompatible) {
                val errorMsg = compError ?: plugin.compatibilityError ?: "Plugin is incompatible with the current app version"
                Logger.w { "Cannot load plugin $pkg: $errorMsg" }
                registry.updatePlugin(pkg) { it.copy(isCompatible = false, compatibilityError = compError ?: it.compatibilityError) }
                return Result.failure(Exception(errorMsg))
            }

            val directPlugin = PluginLoader.getPluginById(pkg)
            val result = if (directPlugin != null && !forceReload) {
                Logger.d { "Plugin $pkg is already loaded in PluginLoader (direct/standalone); reusing instance." }
                Result.success(directPlugin)
            } else if (directPlugin != null && forceReload) {
                Logger.d { "Force reloading direct plugin $pkg." }
                Result.success(directPlugin)
            } else {
                var jarToLoad = jarFile
                val trustMetadata = PluginTrustStore.read(plugin.installPath, fileSystem)
                val isRepoPlugin = plugin.repoUrl != null ||
                    trustMetadata?.repoUrl != null ||
                    !trustMetadata?.pinnedPublicKey.isNullOrBlank() ||
                    !trustMetadata?.pinnedKeyFingerprint.isNullOrBlank()

                // Runtime signature verification & TOCTOU-free read-only staging for repo-backed plugins
                if (isRepoPlugin) {
                    _pluginLoadingSteps.update { it + (pkg to "Verifying signature...") }
                    val extSettings = settingsRepository.settings.value.extensions
                    val strictChecking = extSettings.strictSignatureChecking
                    val effectiveRepoUrl = plugin.repoUrl ?: trustMetadata?.repoUrl
                    val repo = effectiveRepoUrl?.let { url -> extSettings.repositories.find { it.url == url } }
                    val repoKey = repo?.signPublicKey?.trim()?.takeIf { it.isNotEmpty() }
                    val pinnedKey = trustMetadata?.pinnedPublicKey?.trim()?.takeIf { it.isNotEmpty() }
                    val pinnedFingerprint = trustMetadata?.pinnedKeyFingerprint?.trim()?.takeIf { it.isNotEmpty() }

                    if (pinnedFingerprint != null && pinnedKey != null) {
                        val computedPinnedFp = PluginSecurity.publicKeyFingerprint(pinnedKey)
                        if (computedPinnedFp == null || computedPinnedFp != pinnedFingerprint) {
                            val msg = "Corrupted plugin trust metadata for ${plugin.pkg}: pinned key does not match pinned fingerprint"
                            Logger.w { msg }
                            updateLoadError(pkg, msg)
                            return Result.failure(SecurityException(msg))
                        }
                    }

                    if (pinnedFingerprint != null && repoKey != null) {
                        val repoFingerprint = PluginSecurity.publicKeyFingerprint(repoKey)
                        if (repoFingerprint == null || repoFingerprint != pinnedFingerprint) {
                            val msg = "Pinned signing key mismatch for ${plugin.pkg}: repository key changed since installation"
                            Logger.w { msg }
                            updateLoadError(pkg, msg)
                            return Result.failure(SecurityException(msg))
                        }
                    }

                    // Pinned key survives repository deletion so runtime verification cannot be bypassed.
                    val verificationKey = pinnedKey ?: repoKey
                    val expectedJarDigest = trustMetadata?.jarSha256?.takeIf { it.isNotBlank() }

                    if (verificationKey == null) {
                        val msg = "Cannot verify signature for ${plugin.pkg}: no trusted public key available"
                        Logger.w { msg }
                        if (strictChecking || plugin.requiredAction == REQUIRED_ACTION_CONFIRM_SIGNATURE) {
                            updateLoadError(pkg, msg)
                            return Result.failure(SecurityException(msg))
                        }
                        if (expectedJarDigest != null && FileUtils.exists(jarFile)) {
                            val actualDigest = PluginSecurity.computeFileSha256(jarFile)
                            if (actualDigest == null || !actualDigest.equals(expectedJarDigest, ignoreCase = true)) {
                                val digestMsg = "Plugin JAR digest mismatch for ${plugin.pkg}: archive changed on disk"
                                Logger.w { digestMsg }
                                updateLoadError(pkg, digestMsg)
                                return Result.failure(SecurityException(digestMsg))
                            }
                        }
                    } else if (FileUtils.exists(jarFile)) {
                        val staged = PluginSecurity.stageVerifiedReadOnlyJar(jarFile, verificationKey)
                        if (staged == null) {
                            if (expectedJarDigest != null) {
                                val actualDigest = PluginSecurity.computeFileSha256(jarFile)
                                if (actualDigest == null || !actualDigest.equals(expectedJarDigest, ignoreCase = true)) {
                                    val digestMsg = "Plugin JAR digest mismatch for ${plugin.pkg}: archive changed on disk"
                                    Logger.w { digestMsg }
                                    updateLoadError(pkg, digestMsg)
                                    return Result.failure(SecurityException(digestMsg))
                                }
                            }
                            val msg = "Plugin signature verification failed for ${plugin.pkg}"
                            Logger.w { msg }
                            if (strictChecking || plugin.requiredAction == REQUIRED_ACTION_CONFIRM_SIGNATURE) {
                                updateLoadError(pkg, msg)
                                return Result.failure(SecurityException(msg))
                            }
                        } else {
                            if (expectedJarDigest != null && !staged.sha256.equals(expectedJarDigest, ignoreCase = true)) {
                                cleanupStagedVerifiedJarPath(staged.stagedJarPath)
                                val msg = "Plugin JAR digest mismatch for ${plugin.pkg}: archive changed on disk"
                                Logger.w { msg }
                                updateLoadError(pkg, msg)
                                return Result.failure(SecurityException(msg))
                            }
                            if (expectedJarDigest == null || pinnedFingerprint == null) {
                                runCatching {
                                    PluginTrustStore.write(
                                        pluginDir = plugin.installPath,
                                        metadata = PluginTrustMetadata(
                                            pkg = pkg,
                                            repoUrl = effectiveRepoUrl,
                                            pinnedPublicKey = verificationKey,
                                            pinnedKeyFingerprint = pinnedFingerprint
                                                ?: PluginSecurity.publicKeyFingerprint(verificationKey),
                                            jarFileName = jarFileName,
                                            jarSha256 = staged.sha256,
                                            jarSizeBytes = getLocalFileSize(staged.stagedJarPath)
                                        ),
                                        fileSystem = fileSystem
                                    )
                                }.onFailure {
                                    Logger.w(it) { "Failed to persist verified trust metadata for $pkg" }
                                }
                            }
                            newlyStagedJar = staged
                            jarToLoad = staged.stagedJarPath
                        }
                    } else {
                        val isSignatureValid = PluginSecurity.verify(jarFile, verificationKey)
                        if (!isSignatureValid) {
                            val msg = "Plugin signature verification failed for ${plugin.pkg}"
                            Logger.w { msg }
                            if (strictChecking || plugin.requiredAction == REQUIRED_ACTION_CONFIRM_SIGNATURE) {
                                updateLoadError(pkg, msg)
                                return Result.failure(SecurityException(msg))
                            }
                        }
                    }
                }

                Logger.d { "Requesting PluginLoader to load JAR: $jarToLoad" }
                _pluginLoadingSteps.update { it + (pkg to "Loading classes...") }
                val settings = loadPluginSettings(pkg)
                val loadAttempt = try {
                    PluginLoader.loadPlugin(
                        jarPath = jarToLoad,
                        settings = settings.settings,
                        forceReload = forceReload,
                        installPath = plugin.installPath
                    )
                } catch (t: Throwable) {
                    Result.failure(Exception("Fatal error loading plugin classes", t))
                }

                // Verify staged read-only JAR digest remained consistent after classloading.
                val stagedCopy = newlyStagedJar
                if (loadAttempt.isSuccess && stagedCopy != null) {
                    val postLoadDigest = PluginSecurity.computeFileSha256(stagedCopy.stagedJarPath)
                    if (postLoadDigest == null || !postLoadDigest.equals(stagedCopy.sha256, ignoreCase = true)) {
                        PluginLoader.unloadPlugin(stagedCopy.stagedJarPath)
                        PluginLoader.unloadPluginById(pkg)
                        cleanupStagedVerifiedJarPath(stagedCopy.stagedJarPath)
                        newlyStagedJar = null
                        val msg = "Plugin JAR digest changed during classloading for ${plugin.pkg}"
                        Logger.e { msg }
                        updateLoadError(pkg, msg)
                        return Result.failure(SecurityException(msg))
                    }
                    val previousStaged = stagedVerifiedJars.value[pkg]
                    stagedVerifiedJars.update { it.putting(pkg, stagedCopy) }
                    if (previousStaged != null && previousStaged.stagedJarPath != stagedCopy.stagedJarPath) {
                        cleanupStagedVerifiedJarPath(previousStaged.stagedJarPath)
                    }
                    newlyStagedJar = null
                } else if (loadAttempt.isFailure && stagedCopy != null) {
                    cleanupStagedVerifiedJarPath(stagedCopy.stagedJarPath)
                    newlyStagedJar = null
                }

                loadAttempt
            }

            return if (result.isSuccess) {
                val entry = result.getOrThrow()
                try {
                    // Initialize with context
                    _pluginLoadingSteps.update { it + (pkg to "Initializing context...") }
                    val manifest = entry.getManifest().getOrThrow()
                    if (manifest.plugin.id.isNotBlank() && manifest.plugin.id != pkg) {
                        val mismatchMsg = "Loaded plugin manifest ID '${manifest.plugin.id}' does not match registered package '$pkg'"
                        Logger.e { mismatchMsg }
                        val stagedToUnload = stagedVerifiedJars.value[pkg]
                        if (stagedToUnload != null) {
                            PluginLoader.unloadPlugin(stagedToUnload.stagedJarPath)
                            stagedVerifiedJars.update { it.removing(pkg) }
                            cleanupStagedVerifiedJarPath(stagedToUnload.stagedJarPath)
                        }
                        PluginLoader.unloadPluginById(pkg)
                        updateLoadError(pkg, mismatchMsg)
                        return Result.failure(SecurityException(mismatchMsg))
                    }
                    val initResult = entry.initialize(createPluginContext(pkg, manifest = manifest))
                    if (initResult.isFailure) {
                        val error = initResult.exceptionOrNull() ?: Exception("Initialization failed")
                        Logger.e(error) { "Initialization failed for $pkg" }
                        updateLoadError(pkg, error.message)
                        return Result.failure(error)
                    }

                    // Perform load step only if already validated.
                    // For new installations/updates, this is handled by the JobWorker after setup/update.
                    if (plugin.isValidated) {
                        _pluginLoadingSteps.update { it + (pkg to "Running load hook...") }
                        val loadResult = entry.performLoad(createPluginContext(pkg, manifest = manifest))
                        if (loadResult.isFailure) {
                            val error = loadResult.exceptionOrNull() ?: Exception("Load failed")
                            Logger.e(error) { "Load failed for $pkg" }
                            updateLoadError(pkg, error.message)
                            return Result.failure(error)
                        }
                    }

                    if (plugin.isValidated) {
                        _loadedPlugins.update { it + pkg }
                        updateLoadError(pkg, null) // Clear errors on success
                        registry.updatePlugin(pkg) { it.copy(status = org.wip.plugintoolkit.features.plugin.model.PluginLifecycleStatus.VALIDATED) }
                        Logger.i { "Plugin $pkg successfully loaded and activated" }
                    } else {
                        Logger.i { "Plugin $pkg loaded but waiting for validation/activation" }
                    }

                    _pluginLoadingSteps.update { it + (pkg to "Checking model locks...") }
                    refreshLocks(pkg)
                    Result.success(Unit)
                } catch (t: Throwable) {
                    val msg = "Fatal error during initialization of $pkg: ${t.message}"
                    Logger.e(t) { msg }
                    updateLoadError(pkg, msg)
                    Result.failure(Exception(msg, t))
                }
            } else {
                val error = result.exceptionOrNull() ?: Exception("Unknown error loading JAR")
                Logger.e(error) { "PluginLoader failed to load $jarFile: ${error.message}" }
                updateLoadError(pkg, error.message)
                Result.failure(error)
            }
        } finally {
            newlyStagedJar?.let { cleanupStagedVerifiedJarPath(it.stagedJarPath) }
            _loadingPlugins.update { it - pkg }
            _pluginLoadingSteps.update { it - pkg }
        }
    }

    /**
     * Unloads a plugin from the runtime.
     */
    suspend fun unloadPlugin(pkg: String) = getPluginLock(pkg).withLock {
        unloadPluginInternal(pkg)
    }

    private suspend fun unloadPluginInternal(pkg: String) {
        Logger.i { "Unloading plugin: $pkg" }

        // Safety check for running jobs
        ensureSafeToUnload(listOf(pkg)).onFailure { throw it }

        val staged = stagedVerifiedJars.value[pkg]
        val plugin = registry.getPlugin(pkg)
        if (plugin == null) {
            Logger.w { "Cannot unload $pkg: not found in registry" }
            if (staged != null) {
                PluginLoader.unloadPlugin(staged.stagedJarPath)
            }
            PluginLoader.unloadPluginById(pkg)
            if (staged != null) {
                stagedVerifiedJars.update { it.removing(pkg) }
                cleanupStagedVerifiedJarPath(staged.stagedJarPath)
            }
            _loadedPlugins.update { it - pkg }
            return
        }

        val jarFile = resolveContainedInstallJarPath(plugin)

        if (staged != null) {
            PluginLoader.unloadPlugin(staged.stagedJarPath)
        }
        if (jarFile != null && FileUtils.exists(jarFile)) {
            PluginLoader.unloadPlugin(jarFile)
        }
        PluginLoader.unloadPluginById(pkg)
        if (staged != null) {
            stagedVerifiedJars.update { it.removing(pkg) }
            cleanupStagedVerifiedJarPath(staged.stagedJarPath)
        }
        _loadedPlugins.update { it - pkg }
        Logger.d { "Plugin $pkg unloaded and removed from active set" }
    }

    private fun cleanupStagedVerifiedJarPath(stagedJarPath: String) {
        val parentDir = stagedJarPath.replace('\\', '/').substringBeforeLast("/", missingDelimiterValue = "")
        if (parentDir.isNotBlank()) {
            deleteFileOrDirectoryQuietly(parentDir)
        } else {
            deleteFileOrDirectoryQuietly(stagedJarPath)
        }
    }

    /**
     * Sequential unload and load with force reload.
     */
    suspend fun reloadPlugin(pkg: String) = getPluginLock(pkg).withLock {
        unloadPluginInternal(pkg)
        loadPluginInternal(pkg, forceReload = true)
    }

    /**
     * Executes the setup phase for a plugin.
     */
    suspend fun performSetup(pkg: String): Result<Unit> {
        val entry = PluginLoader.getPluginById(pkg) ?: return Result.failure(Exception("Plugin $pkg not loaded"))
        return entry.performSetup(createPluginContext(pkg))
    }

    /**
     * Executes the update phase for a plugin.
     */
    suspend fun performUpdate(pkg: String): Result<Unit> {
        val entry = PluginLoader.getPluginById(pkg) ?: return Result.failure(Exception("Plugin $pkg not loaded"))
        return entry.performUpdate(createPluginContext(pkg))
    }

    /**
     * Ensures that no jobs are running for the specified plugins before unloading.
     * This includes:
     *  - Direct capability/flow jobs whose [pluginId] belongs to one of [pkgs].
     *  - Any running flow jobs that use one of [pkgs] as a capability node (plugin used inside a flow).
     * Blocks or cancels jobs based on user settings.
     */
    suspend fun ensureSafeToUnload(pkgs: List<String>): Result<Unit> {
        val pkgSet = pkgs.toSet()
        val allRunningJobs = jobManager.jobs.value.filter {
            it.status == JobStatus.Running && it.type != JobType.PluginInstallation
        }
        val directJobs = allRunningJobs.filter { it.pluginId in pkgSet }
        val indirectJobs = allRunningJobs.filter { job ->
            if (job.type == JobType.Capability && job.pluginId in pkgSet) return@filter true
            if (job.type == JobType.Flow) {
                val flowRepository: FlowRepository? = try {
                    getKoin().getOrNull()
                } catch (_: Exception) {
                    null
                }
                if (flowRepository != null) {
                    val allFlows = flowRepository.flows.value
                    val rootFlow = allFlows.find { it.name == job.capabilityName }
                    if (rootFlow != null) {
                        val usedPlugins = rootFlow.getAllReferencedPluginIds(allFlows)
                        return@filter usedPlugins.any { it in pkgSet }
                    }
                }
            }
            false
        }
        val blockedJobs = (directJobs + indirectJobs).distinctBy { it.id }
        if (blockedJobs.isNotEmpty()) {
            val settings = settingsRepository.settings.value
            if (settings.extensions.pluginUnplugBehavior == PluginUnplugBehavior.Block) {
                val msg =
                    "Cannot proceed: ${blockedJobs.size} jobs are still running for plugins: ${pkgs.joinToString()}"
                Logger.w { msg }
                return Result.failure(Exception(msg))
            } else {
                Logger.i { "Stopping ${blockedJobs.size} jobs before unloading plugins: ${pkgs.joinToString()}" }
                blockedJobs.forEach { jobManager.cancelJob(it.id) }
            }
        }
        return Result.success(Unit)
    }

    private suspend fun updateLoadError(pkg: String, error: String?) {
        registry.updatePlugin(pkg) {
            it.copy(
                loadError = error,
                // Fatal load errors invalidate the plugin state
                isValidated = if (error != null) false else it.isValidated,
                status = if (error != null) {
                    org.wip.plugintoolkit.features.plugin.model.PluginLifecycleStatus.VALIDATION_FAILED
                } else if (it.isValidated) {
                    org.wip.plugintoolkit.features.plugin.model.PluginLifecycleStatus.VALIDATED
                } else {
                    it.status
                }
            )
        }
    }

    private fun settingAad(pkg: String, key: String): String = "plugin-setting:$pkg:$key"

    fun loadPluginSettings(pkg: String): PluginSettingsStore {
        // Fast path for already-cached decrypted settings.
        _pluginSettingsState.value[pkg]?.let { return it }

        return PluginSettingsLocks.withLock(pkg) {
            loadPluginSettingsLocked(pkg)
        }
    }

    private fun loadPluginSettingsLocked(pkg: String): PluginSettingsStore {
        _pluginSettingsState.value[pkg]?.let { return it }

        val plugin = registry.getPlugin(pkg) ?: return PluginSettingsStore()
        val settingsFile = "${plugin.installPath}/settings.json"
        val content = fileSystem.readFile(settingsFile)
        val store = if (content != null) {
            try {
                json.decodeFromString<PluginSettingsStore>(content)
            } catch (e: Exception) {
                Logger.e(e) { "Failed to parse settings for $pkg" }
                PluginSettingsStore()
            }
        } else {
            PluginSettingsStore()
        }

        val manifest = getManifest(pkg)
        val decryptedSettings = LinkedHashMap<String, JsonElement>(store.settings.size)

        for ((key, value) in store.settings) {
            val isSecret = manifest?.settings?.get(key)?.secret == true
            if (isSecret && value is JsonPrimitive && value.isString) {
                val raw = value.content
                when {
                    raw.startsWith(ENC_JSON_PREFIX) && raw.endsWith(ENC_SUFFIX) -> {
                        val encryptedPart = raw.substring(ENC_JSON_PREFIX.length, raw.length - ENC_SUFFIX.length)
                        try {
                            val decryptedJson = SecureStorage.decrypt(encryptedPart, aad = settingAad(pkg, key))
                            decryptedSettings[key] = json.parseToJsonElement(decryptedJson)
                        } catch (e: Exception) {
                            Logger.e(e) { "Failed to decrypt JSON secret setting '$key' for plugin '$pkg'; omitting entry" }
                        }
                    }
                    raw.startsWith(ENC_PREFIX) && raw.endsWith(ENC_SUFFIX) -> {
                        val encryptedPart = raw.substring(ENC_PREFIX.length, raw.length - ENC_SUFFIX.length)
                        try {
                            val decrypted = SecureStorage.decrypt(encryptedPart, aad = settingAad(pkg, key))
                            decryptedSettings[key] = JsonPrimitive(decrypted)
                        } catch (e: Exception) {
                            Logger.e(e) { "Failed to decrypt secret setting '$key' for plugin '$pkg'; omitting entry" }
                        }
                    }
                    else -> {
                        decryptedSettings[key] = value
                    }
                }
            } else {
                decryptedSettings[key] = value
            }
        }

        val decryptedStore = store.copy(settings = decryptedSettings)
        _pluginSettingsState.update { it + (pkg to decryptedStore) }
        return decryptedStore
    }

    fun savePluginSettings(pkg: String, store: PluginSettingsStore) {
        PluginSettingsLocks.withLock(pkg) {
            savePluginSettingsLocked(pkg, store)
        }
    }

    private fun savePluginSettingsLocked(pkg: String, store: PluginSettingsStore) {
        val plugin = registry.getPlugin(pkg) ?: return
        val settingsFile = "${plugin.installPath}/settings.json"

        val manifest = getManifest(pkg)
        val encryptedSettings = store.settings.mapValues { (key, value) ->
            val isSecret = manifest?.settings?.get(key)?.secret == true
            if (!isSecret || value is JsonNull) {
                value
            } else if (value is JsonPrimitive && value.isString) {
                val encrypted = SecureStorage.encrypt(value.content, aad = settingAad(pkg, key))
                JsonPrimitive("$ENC_PREFIX$encrypted$ENC_SUFFIX")
            } else {
                val serializedValue = json.encodeToString(JsonElement.serializer(), value)
                val encrypted = SecureStorage.encrypt(serializedValue, aad = settingAad(pkg, key))
                JsonPrimitive("$ENC_JSON_PREFIX$encrypted$ENC_SUFFIX")
            }
        }
        val storeToSave = store.copy(settings = encryptedSettings)
        val serializedStore = json.encodeToString(storeToSave)

        try {
            if (fileSystem is RealFileSystem) {
                writeOwnerOnlyFileAtomically(settingsFile, serializedStore)
            } else {
                fileSystem.writeFile(settingsFile, serializedStore)
            }
            // Update cache only after persistence succeeds.
            _pluginSettingsState.update { it + (pkg to store) }
        } catch (t: Throwable) {
            Logger.e(t) { "Failed to save settings for $pkg at $settingsFile" }
            throw t
        }
    }

    fun resolveEffectiveSettings(
        pkg: String,
        store: PluginSettingsStore? = null
    ): Map<String, JsonElement> {
        val storedSettings = store ?: loadPluginSettings(pkg)
        val actualManifest = getManifest(pkg)
        val mergedSettings = mutableMapOf<String, JsonElement>()
        actualManifest?.settings?.forEach { (key, meta) ->
            meta.defaultValue?.let { mergedSettings[key] = it }
        }
        mergedSettings.putAll(storedSettings.settings)
        return mergedSettings
    }

    suspend fun updatePluginSettingsPatch(
        pkg: String,
        newSettings: Map<String, JsonElement> = emptyMap(),
        keysToClear: Set<String> = emptySet()
    ) {
        val updatedStore = PluginSettingsLocks.withLock(pkg) {
            val currentStore = loadPluginSettingsLocked(pkg)
            val patchedSettings = currentStore.settings.toMutableMap().apply {
                keysToClear.forEach { remove(it) }
                putAll(newSettings)
            }
            val nextStore = currentStore.copy(settings = patchedSettings)
            savePluginSettingsLocked(pkg, nextStore)
            nextStore
        }
        refreshLocks(pkg, updatedStore)
    }

    fun createPluginContext(
        pkg: String,
        jobId: String? = null,
        capabilityName: String? = null,
        manifest: PluginManifest? = null,
        allowedPaths: List<String> = emptyList(),
        isDestructiveAllowed: Boolean = false,
        executionFileSystem: org.wip.plugintoolkit.api.ExecutionFileSystem? = null,
        overriddenSettings: PluginSettingsStore? = null
    ): PluginContext {
        val plugin = registry.getPlugin(pkg)
        val installPath = plugin?.installPath ?: ""
        val jarFullPath = stagedVerifiedJars.value[pkg]?.stagedJarPath
            ?: plugin?.let { resolveContainedInstallJarPath(it) }

        val storedSettings = overriddenSettings ?: loadPluginSettings(pkg)
        val actualManifest = manifest ?: getManifest(pkg)
        val defaultSettings = mutableMapOf<String, JsonElement>()
        actualManifest?.settings?.forEach { (key, meta) ->
            meta.defaultValue?.let { defaultSettings[key] = it }
        }
        val mergedSettings = mutableMapOf<String, JsonElement>().apply {
            putAll(defaultSettings)
            putAll(storedSettings.settings)
        }

        val tracker = ResourceUsageTracker()
        val trackedFs = TrackingPluginFileSystem(DefaultPluginFileSystem(installPath, jarFullPath), tracker)
        val trackedCacheFs = TrackingPluginFileSystem(DefaultPluginFileSystem.createCacheOnly(installPath, jarFullPath), tracker)
        val rawExecFs = executionFileSystem ?: DefaultExecutionFileSystem("${installPath}/temp_execution")
        val trackedExecFs = TrackingExecutionFileSystem(rawExecFs, tracker)
        val trackedHostFs = TrackingHostFileSystem(HostFileSystemImpl(allowedPaths, isDestructiveAllowed), tracker)
        // Expose only a non-delegating HostFileSystem facade to plugins so they cannot cast or invoke grantAccess().
        val restrictedHostFs = RestrictedHostFileSystem(trackedHostFs)
        val trackedNet = TrackedPluginNetworkClient(httpClient, tracker)

        val pluginLogger = jobManager.getPluginLogger(pkg, jobId)
        val progressReporter = object : ProgressReporter {
            override fun report(progress: Float) {
                report(org.wip.plugintoolkit.api.ProgressData.percentage(progress))
            }

            override fun report(progress: Float, message: String?) {
                report(org.wip.plugintoolkit.api.ProgressData.percentage(progress, message))
            }

            override fun report(data: org.wip.plugintoolkit.api.ProgressData) {
                if (jobId != null) {
                    if (capabilityName != null) {
                        jobManager.updateCapabilityProgress(jobId, capabilityName, data)
                    } else {
                        jobManager.updateJobProgress(jobId, data)
                    }
                }
            }

            override fun reportSecondary(progress: Float) {
                reportSecondary(org.wip.plugintoolkit.api.ProgressData.percentage(progress))
            }

            override fun reportSecondary(progress: Float, message: String?) {
                reportSecondary(org.wip.plugintoolkit.api.ProgressData.percentage(progress, message))
            }

            override fun reportSecondary(data: org.wip.plugintoolkit.api.ProgressData) {
                if (jobId != null) {
                    if (capabilityName != null) {
                        jobManager.updateCapabilitySecondaryProgress(jobId, capabilityName, data)
                    } else {
                        jobManager.updateJobSecondaryProgress(jobId, data)
                    }
                }
            }

            override fun clearSecondary() {
                if (jobId != null) {
                    if (capabilityName != null) {
                        jobManager.clearCapabilitySecondaryProgress(jobId, capabilityName)
                    } else {
                        jobManager.clearJobSecondaryProgress(jobId)
                    }
                }
            }

            override fun reportSubProgress(name: String, data: org.wip.plugintoolkit.api.ProgressData) {
                if (jobId != null) {
                    jobManager.updateCapabilityProgress(jobId, name, data)
                }
            }

            override fun reportSubProgress(name: String, progress: Float, message: String?) {
                reportSubProgress(name, org.wip.plugintoolkit.api.ProgressData.percentage(progress, message))
            }

            override fun clearSubProgress(name: String) {
                if (jobId != null) {
                    jobManager.removeCapabilityProgress(jobId, name)
                }
            }
        }

        return DefaultPluginContext(
            logger = pluginLogger,
            progress = progressReporter,
            fileSystem = trackedFs,
            cacheFileSystem = trackedCacheFs,
            executionFileSystem = trackedExecFs,
            hostFileSystem = restrictedHostFs,
            settings = mergedSettings,
            storage = DefaultPluginStorage(installPath, fileSystem),
            secrets = DefaultPluginSecretStorage(installPath, fileSystem),
            tracker = tracker,
            networkClient = trackedNet,
            onRequiredActionChange = { actionName ->
                registry.scope.launch {
                    registry.updatePlugin(pkg) { it.copy(requiredAction = actionName) }
                }
            },
            onUpdateSettings = { newSettings ->
                updatePluginSettingsPatch(pkg, newSettings = newSettings)
            },
            onClearSetting = { key ->
                updatePluginSettingsPatch(pkg, keysToClear = setOf(key))
            },
            defaultSettings = defaultSettings,
            onShowToast = { message ->
                notificationService.toast(message)
            },
            onShowNotification = { title, message, type ->
                val mappedType = when (type) {
                    PluginNotificationType.WARNING -> NotificationType.Warning
                    PluginNotificationType.ERROR -> NotificationType.Error
                    PluginNotificationType.INFO, PluginNotificationType.SUCCESS -> NotificationType.Info
                }
                notificationService.notify(title, message, mappedType)
            }
        ).apply {
            dynamicHostFileSystem = trackedHostFs
        }
    }

    fun getManifest(pkg: String): PluginManifest? {
        val directPlugin = PluginLoader.getPluginById(pkg)
        if (directPlugin != null) {
            val directManifest = runCatching { directPlugin.getManifest().getOrNull() }.getOrNull()
            if (directManifest != null) return directManifest
        }

        val plugin = registry.getPlugin(pkg) ?: return null
        val jarFile = stagedVerifiedJars.value[pkg]?.stagedJarPath
            ?: resolveContainedInstallJarPath(plugin)
            ?: return null

        val manifestContent = fileSystem.readFileFromZip(jarFile, "manifest.json")
            ?: fileSystem.readFileFromZip(jarFile, "META-INF/manifest.json")

        return manifestContent?.let {
            try {
                json.decodeFromString<PluginManifest>(it)
            } catch (e: Exception) {
                Logger.w { "Failed to parse manifest for $pkg: ${e.message}" }
                null
            }
        }
    }

    fun getMigrations(pkg: String): List<PluginMigration> {
        val plugin = registry.getPlugin(pkg) ?: return emptyList()
        val jarFile = stagedVerifiedJars.value[pkg]?.stagedJarPath
            ?: resolveContainedInstallJarPath(plugin)
            ?: return emptyList()

        val content = fileSystem.readFileFromZip(jarFile, "migrations.json")
            ?: fileSystem.readFileFromZip(jarFile, "META-INF/migrations.json")

        return content?.let {
            try {
                parsePluginMigrationsJson(it, json)
            } catch (e: Exception) {
                Logger.w { "Failed to parse migrations for $pkg: ${e.message}" }
                emptyList()
            }
        } ?: emptyList()
    }

    private fun resolveContainedInstallJarPath(plugin: InstalledPlugin): String? {
        if (plugin.installPath.isBlank()) return null
        val jarFileName = plugin.jarFileName ?: (plugin.pkg.substringAfterLast(".") + ".jar")
        if (!PluginPathValidation.isValidPlainFileName(jarFileName)) {
            Logger.w { "Refusing invalid plugin JAR filename '$jarFileName' for ${plugin.pkg}" }
            return null
        }
        val jarFile = "${plugin.installPath}/$jarFileName"
        return try {
            assertPathContainedIn(plugin.installPath, jarFile, allowEqual = false)
            jarFile
        } catch (e: Exception) {
            Logger.w { "Refusing plugin JAR path escaping install directory for ${plugin.pkg}: ${e.message}" }
            null
        }
    }

    internal companion object {
        private const val REQUIRED_ACTION_CONFIRM_SIGNATURE = "CONFIRM_SIGNATURE"
        private const val ENC_PREFIX = "ENC["
        private const val ENC_JSON_PREFIX = "ENC_JSON["
        private const val ENC_SUFFIX = "]"

        internal fun parsePluginMigrationsJson(content: String, json: Json): List<PluginMigration> {
            val element = json.parseToJsonElement(content)
            return when (element) {
                is JsonArray -> json.decodeFromJsonElement<List<PluginMigration>>(element)
                is JsonObject -> {
                    val nested = element["migrations"]
                    if (nested is JsonArray) {
                        json.decodeFromJsonElement<List<PluginMigration>>(nested)
                    } else {
                        listOf(json.decodeFromJsonElement<PluginMigration>(element))
                    }
                }
                else -> emptyList()
            }
        }
    }

    suspend fun refreshLocks(
        pkg: String,
        overriddenSettings: PluginSettingsStore? = null
    ): Map<String, Boolean> {
        val entry = PluginLoader.getPluginById(pkg) ?: run {
            Logger.d { "refreshLocks: Plugin $pkg not loaded in PluginLoader, skipping locks refresh" }
            return emptyMap()
        }
        return try {
            val processor = entry.getProcessor().getOrNull() ?: run {
                Logger.d { "refreshLocks: Plugin $pkg has no processor, skipping locks refresh" }
                return emptyMap()
            }
            val context = createPluginContext(pkg, overriddenSettings = overriddenSettings)
            Logger.d { "refreshLocks: Refreshing locks for plugin $pkg..." }
            val locks = processor.refreshLocks(context)
            Logger.d { "refreshLocks: Refreshed locks for $pkg: $locks" }
            _pluginLocksState.update { current ->
                current + (pkg to locks)
            }
            locks
        } catch (t: Throwable) {
            Logger.e(t) { "Failed to evaluate checkLocks for $pkg" }
            emptyMap()
        }
    }

    suspend fun refreshAllLocks(): Map<String, Map<String, Boolean>> {
        val targets = _loadedPlugins.value.ifEmpty {
            registry.installedPlugins.value.filter { it.isEnabled }.map { it.pkg }.toSet()
        }
        val results = mutableMapOf<String, Map<String, Boolean>>()
        for (pkg in targets) {
            results[pkg] = refreshLocks(pkg)
        }
        return results
    }

}

/**
 * Thread-safe concrete implementation of [PluginSignalManager].
 */
class DefaultPluginSignalManager : PluginSignalManager {
    private val signalHandlers = CopyOnWriteArrayList<suspend (PluginSignal) -> Unit>()

    override fun onSignal(handler: suspend (PluginSignal) -> Unit) {
        signalHandlers.add(handler)
    }

    override suspend fun sendSignal(signal: PluginSignal) {
        signalHandlers.forEach { it(signal) }
    }
}

/**
 * Concrete implementation of [PluginContext].
 */
class DefaultPluginContext(
    override val logger: PluginLogger,
    override val progress: ProgressReporter,
    override val fileSystem: PluginFileSystem,
    override val cacheFileSystem: PluginFileSystem,
    override val executionFileSystem: ExecutionFileSystem,
    override val hostFileSystem: HostFileSystem,
    settings: Map<String, JsonElement>,
    override val storage: PluginStorage,
    override val secrets: PluginSecretStorage = NoOpPluginSecretStorage,
    override val signals: PluginSignalManager = DefaultPluginSignalManager(),
    val tracker: ResourceUsageTracker = ResourceUsageTracker(),
    override val networkClient: PluginNetworkClient = NoOpPluginNetworkClient,
    private val onRequiredActionChange: (String?) -> Unit = {},
    private val onUpdateSettings: (suspend (Map<String, JsonElement>) -> Unit)? = null,
    private val onClearSetting: (suspend (String) -> Unit)? = null,
    private val defaultSettings: Map<String, JsonElement> = emptyMap(),
    private val onShowToast: ((String) -> Unit)? = null,
    private val onShowNotification: ((String, String, PluginNotificationType) -> Unit)? = null
) : PluginContext {
    internal var dynamicHostFileSystem: DynamicHostFileSystem? = null

    private val _settings = ConcurrentHashMap<String, JsonElement>().apply { putAll(settings) }
    override val settings: Map<String, JsonElement>
        get() = _settings.toMap()

    override fun setRequiredAction(actionName: String?) {
        onRequiredActionChange(actionName)
    }

    override fun showToast(message: String) {
        onShowToast?.invoke(message)
    }

    override fun showNotification(title: String, message: String, type: PluginNotificationType) {
        val handler = onShowNotification
        if (handler != null) {
            handler(title, message, type)
        } else {
            super.showNotification(title, message, type)
        }
    }

    override suspend fun updateSetting(key: String, value: JsonElement) {
        updateSettings(mapOf(key to value))
    }

    override suspend fun updateSettings(newSettings: Map<String, JsonElement>) {
        _settings.putAll(newSettings)
        onUpdateSettings?.invoke(newSettings)
    }

    override suspend fun clearSetting(key: String) {
        val defaultVal = defaultSettings[key]
        if (defaultVal != null) {
            _settings[key] = defaultVal
        } else {
            _settings.remove(key)
        }
        onClearSetting?.invoke(key)
    }

    override fun recordNetworkUsage(bytesRead: Long, bytesWritten: Long, throughputBytesPerSec: Long?) {
        tracker.recordNetworkUsage(bytesRead, bytesWritten, throughputBytesPerSec)
    }

    private val activeWatchers = atomic(persistentListOf<ProcessWatcher>())

    override fun watchProcess(pid: Long): ProcessWatcher {
        val watcher = LiveProcessWatcher(pid) { w ->
            activeWatchers.update { list -> list.removing(w) }
        }
        activeWatchers.update { list -> list.adding(watcher) }
        return watcher
    }

    override fun getActiveProcessWatchers(): List<ProcessWatcher> {
        return activeWatchers.value.filter { it.isAlive }
    }
}
