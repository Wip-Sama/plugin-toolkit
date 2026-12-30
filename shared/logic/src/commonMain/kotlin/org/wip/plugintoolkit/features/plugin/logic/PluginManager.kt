package org.wip.plugintoolkit.features.plugin.logic

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import org.wip.plugintoolkit.api.PluginAction
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginMigration
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.repository.model.ExtensionPlugin

class PluginManager(
    private val repoManager: RepoManager? = null,
    private val registry: PluginRegistry,
    private val installer: PluginInstaller? = null,
    private val lifecycleManager: PluginLifecycleManager,
    private val scanner: PluginScanner? = null,
    private val coordinator: PluginLifecycleCoordinator,
    private val folderManager: PluginFolderManager? = null,
    private val scope: CoroutineScope,
    private val entryResolver: (Set<String>) -> List<PluginEntry> = ::resolveEntriesFromLoader
) {
    val installedPlugins: StateFlow<List<InstalledPlugin>> = registry.installedPlugins
    val loadedPlugins: StateFlow<Set<String>> = lifecycleManager.loadedPlugins
    private val _loadedPluginEntries = MutableStateFlow(
        resolveLoadedEntries(runCatching { lifecycleManager.loadedPlugins.value }.getOrDefault(emptySet()))
    )
    /** Reactive list of currently loaded [PluginEntry] instances synchronized with [loadedPlugins]. */
    val loadedPluginEntries: StateFlow<List<PluginEntry>> = _loadedPluginEntries.asStateFlow()
    private val loadedEntriesSyncJob: Job
    val loadingPlugins: StateFlow<Set<String>> = lifecycleManager.loadingPlugins
    val pluginLoadingSteps: StateFlow<Map<String, String>> = lifecycleManager.pluginLoadingSteps
    val isRegistryReady: StateFlow<Boolean> = registry.isReady
    val pluginLocksState: StateFlow<Map<String, Map<String, Boolean>>> = lifecycleManager.pluginLocksState
    val pluginSettingsState: StateFlow<Map<String, PluginSettingsStore>> = lifecycleManager.pluginSettingsState

    init {
        Logger.i { "Initializing PluginManager facade" }
        loadedEntriesSyncJob = lifecycleManager.loadedPlugins
            .onEach { activeIds ->
                _loadedPluginEntries.value = resolveLoadedEntries(activeIds)
            }
            .launchIn(scope)
    }

    /** Returns the currently loaded [PluginEntry] for [pkg], or `null` if not loaded. */
    fun getLoadedPluginEntry(pkg: String): PluginEntry? =
        _loadedPluginEntries.value.firstOrNull { entry ->
            runCatching { entry.getManifest().getOrNull()?.plugin?.id }.getOrNull() == pkg
        }

    private fun resolveLoadedEntries(activeIds: Set<String>): List<PluginEntry> {
        if (activeIds.isEmpty()) return emptyList()
        return entryResolver(activeIds)
    }

    private fun refreshLoadedPluginEntries() {
        val activeIds = runCatching { lifecycleManager.loadedPlugins.value }.getOrDefault(emptySet())
        _loadedPluginEntries.value = resolveLoadedEntries(activeIds)
    }

    // --- Installation & Updates ---

    suspend fun installLocal(filePath: String, targetFolderPath: String): Result<Unit> {
        val inst = installer ?: return Result.failure(UnsupportedOperationException("Installer not configured in standalone mode"))
        return inst.installLocal(filePath, targetFolderPath).onSuccess { manifest ->
            if (manifest != null) {
                coordinator.handlePostInstall(manifest.plugin.id, manifest)
            }
            refreshLoadedPluginEntries()
        }.map { }
    }

    suspend fun enqueueRemoteInstall(plugin: ExtensionPlugin, targetFolderPath: String) {
        installer?.enqueueRemoteInstall(plugin, targetFolderPath)
    }

    suspend fun installRemote(
        plugin: ExtensionPlugin,
        targetFolderPath: String,
        onDownloadProgress: ((bytesRead: Long, totalBytes: Long?, fraction: Float) -> Unit)? = null,
        onProgress: ((Float) -> Unit)? = null
    ): Result<Unit> {
        val inst = installer ?: return Result.failure(UnsupportedOperationException("Installer not configured in standalone mode"))
        return inst.installRemote(plugin, targetFolderPath, onDownloadProgress, onProgress).onSuccess { manifest ->
            if (manifest != null) {
                coordinator.handlePostInstall(plugin.pkg, manifest)
            }
            refreshLoadedPluginEntries()
        }.map { }
    }

    suspend fun uninstall(pkg: String): Result<Unit> {
        val inst = installer ?: return Result.failure(UnsupportedOperationException("Installer not configured in standalone mode"))
        return inst.uninstall(pkg).onSuccess {
            coordinator.closeActor(pkg)
            refreshLoadedPluginEntries()
        }
    }

    suspend fun updateLocal(pkg: String, newJarPath: String): Result<Unit> {
        val inst = installer ?: return Result.failure(UnsupportedOperationException("Installer not configured in standalone mode"))
        return inst.updateLocal(pkg, newJarPath).onSuccess { manifest ->
            if (manifest != null) {
                coordinator.handlePostUpdate(pkg, manifest, inst)
            }
            refreshLoadedPluginEntries()
        }.map { }
    }

    suspend fun updateRemote(pkg: String): Result<Unit> {
        val inst = installer ?: return Result.failure(UnsupportedOperationException("Installer not configured in standalone mode"))
        return inst.updateRemote(pkg).onSuccess { manifest ->
            if (manifest != null) {
                coordinator.handlePostUpdate(pkg, manifest, inst)
            }
            refreshLoadedPluginEntries()
        }.map { }
    }

    fun getUpdate(pkg: String) = installer?.getUpdate(pkg)

    suspend fun fetchRemoteChangelog(pkg: String): String? =
        repoManager?.fetchRemoteChangelog(pkg)

    // --- Lifecycle Management ---

    suspend fun loadPlugin(pkg: String) = coordinator.loadPlugin(pkg).also {
        refreshLoadedPluginEntries()
    }

    suspend fun unloadPlugin(pkg: String) {
        coordinator.unloadPlugin(pkg)
        refreshLoadedPluginEntries()
    }

    suspend fun reloadPluginAwait(pkg: String) {
        coordinator.reloadPlugin(pkg)
        refreshLoadedPluginEntries()
    }

    fun reloadPlugin(pkg: String) {
        scope.launch {
            try {
                reloadPluginAwait(pkg)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Logger.e(t) { "Failed to reload plugin '$pkg'" }
            }
        }
    }

    suspend fun reloadAllAwait() = supervisorScope {
        val pkgs = installedPlugins.value.map { it.pkg }
        pkgs.map { pkg ->
            async {
                try {
                    reloadPluginAwait(pkg)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Logger.e(t) { "Failed to reload plugin '$pkg' during reloadAll" }
                }
            }
        }.awaitAll()
        Unit
    }

    fun reloadAll() {
        scope.launch {
            try {
                reloadAllAwait()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Logger.e(t) { "Failed to reload all plugins" }
            }
        }
    }

    fun shutdown() {
        loadedEntriesSyncJob.cancel()
        coordinator.shutdown()
        _loadedPluginEntries.value = emptyList()
    }

    // --- Scanning ---

    suspend fun refreshInstalledPlugins() = scanner?.refreshInstalledPlugins()

    suspend fun rescanManagedFoldersAwait() {
        val sc = scanner ?: return
        sc.rescanManagedFolders()
        val eligible = installedPlugins.value.filter {
            it.isEnabled && it.isValidated && it.requiredAction == null && !loadedPlugins.value.contains(it.pkg)
        }
        supervisorScope {
            eligible.map { plugin ->
                async {
                    try {
                        loadPlugin(plugin.pkg)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Logger.e(t) { "Failed to load plugin '${plugin.pkg}' after managed folder rescan" }
                    }
                }
            }.awaitAll()
        }
    }

    fun rescanManagedFolders() {
        if (scanner == null) return
        scope.launch {
            try {
                rescanManagedFoldersAwait()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Logger.e(t) { "Failed to rescan managed folders" }
            }
        }
    }

    // --- Folder Management ---

    fun getManagedFolders(): List<String> = folderManager?.getManagedFolders() ?: emptyList()

    suspend fun removeManagedFolder(folderPath: String): Result<Unit> {
        val fm = folderManager ?: return Result.failure(UnsupportedOperationException("FolderManager not configured in standalone mode"))
        return fm.removeManagedFolder(folderPath)
    }

    // --- Settings ---

    fun loadPluginSettings(pkg: String) = lifecycleManager.loadPluginSettings(pkg)

    fun resolveEffectiveSettings(pkg: String, store: PluginSettingsStore? = null) =
        lifecycleManager.resolveEffectiveSettings(pkg, store)

    suspend fun updatePluginSettings(pkg: String, newSettings: Map<String, kotlinx.serialization.json.JsonElement>) =
        lifecycleManager.updatePluginSettingsPatch(pkg, newSettings = newSettings)

    suspend fun clearPluginSetting(pkg: String, key: String) =
        lifecycleManager.updatePluginSettingsPatch(pkg, keysToClear = setOf(key))

    fun savePluginSettings(pkg: String, store: PluginSettingsStore) {
        lifecycleManager.savePluginSettings(pkg, store)
        scope.launch {
            try {
                lifecycleManager.refreshLocks(pkg)
            } catch (t: Throwable) {
                Logger.e(t) { "Failed to refresh locks after saving settings for $pkg" }
            }
        }
    }

    suspend fun refreshLocks(pkg: String, overriddenSettings: org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore? = null) =
        lifecycleManager.refreshLocks(pkg, overriddenSettings)

    suspend fun refreshAllLocks(): Map<String, Map<String, Boolean>> =
        lifecycleManager.refreshAllLocks()

    fun getManifest(pkg: String): PluginManifest? = lifecycleManager.getManifest(pkg)

    fun getMigrations(pkg: String): List<PluginMigration> = lifecycleManager.getMigrations(pkg)

    suspend fun setEnabled(pkg: String, enabled: Boolean) = coordinator.setEnabled(pkg, enabled)

    suspend fun updatePlugin(pkg: String, transform: (InstalledPlugin) -> InstalledPlugin) =
        registry.updatePlugin(pkg, transform)

    // --- Context & Jobs ---

    fun createPluginContext(
        pkg: String,
        jobId: String? = null,
        capabilityName: String? = null,
        manifest: org.wip.plugintoolkit.api.PluginManifest? = null,
        allowedPaths: List<String> = emptyList(),
        isDestructiveAllowed: Boolean = false,
        executionFileSystem: org.wip.plugintoolkit.api.ExecutionFileSystem? = null
    ) =
        lifecycleManager.createPluginContext(pkg, jobId, capabilityName, manifest, allowedPaths, isDestructiveAllowed, executionFileSystem)

    suspend fun validatePluginInJob(pkg: String) = coordinator.triggerValidation(pkg)

    suspend fun validatePlugin(pkg: String) = coordinator.validatePlugin(pkg)

    suspend fun enqueueSetupJob(pkg: String) = coordinator.enqueueSetupJob(pkg)

    suspend fun rerunSetup(pkg: String) {
        val inst = installer
        if (inst != null) {
            coordinator.rerunSetup(pkg, inst)
        } else {
            coordinator.enqueueSetupJob(pkg)
        }
    }

    suspend fun runAction(
        pkg: String,
        action: PluginAction,
        parameters: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap()
    ) = coordinator.runAction(pkg, action, parameters)

    suspend fun enqueueUpdateJob(pkg: String) = coordinator.enqueueUpdateJob(pkg)

    suspend fun checkAndResumeSetup(pkg: String) = coordinator.checkAndResumeSetup(pkg)
}

private fun resolveEntriesFromLoader(activeIds: Set<String>): List<PluginEntry> {
    if (activeIds.isEmpty()) return emptyList()
    val resolved = mutableListOf<PluginEntry>()
    val resolvedIds = mutableSetOf<String>()
    for (entry in PluginLoader.getPlugins()) {
        val id = try {
            entry.getManifest().getOrThrow().plugin.id
        } catch (t: Throwable) {
            Logger.e(t) { "Failed to read plugin manifest while resolving loadedPluginEntries" }
            continue
        }
        if (id in activeIds && resolvedIds.add(id)) {
            resolved.add(entry)
        }
    }
    for (id in activeIds) {
        if (id !in resolvedIds) {
            val fallback = PluginLoader.getPluginById(id)
            if (fallback != null && resolvedIds.add(id)) {
                resolved.add(fallback)
            }
        }
    }
    return resolved
}
