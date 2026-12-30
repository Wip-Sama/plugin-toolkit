package org.wip.plugintoolkit.control.local

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.control.model.CapabilityDefaultsDto
import org.wip.plugintoolkit.control.model.CapabilityDetailDto
import org.wip.plugintoolkit.control.model.CapabilityRunRequest
import org.wip.plugintoolkit.control.model.CapabilitySummaryDto
import org.wip.plugintoolkit.control.model.JobDetailDto
import org.wip.plugintoolkit.control.model.PluginActionDto
import org.wip.plugintoolkit.control.model.PluginDetailDto
import org.wip.plugintoolkit.control.model.PluginLocksDto
import org.wip.plugintoolkit.control.model.PluginSettingsMutationResultDto
import org.wip.plugintoolkit.control.model.PluginSummaryDto
import org.wip.plugintoolkit.control.model.TimeEstimateDto
import org.wip.plugintoolkit.control.model.toDto
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.TimeEstimationService
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.plugin.logic.CapabilityExecutionService
import org.wip.plugintoolkit.features.plugin.logic.PluginInstaller
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleCoordinator
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsService
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsSnapshot
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.plugin.utils.ManifestJsonSchemaConverter
import org.wip.plugintoolkit.features.repository.logic.RepoInstallService
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository

/**
 * Internal controller handler owning plugin lifecycle, settings, managed folders, actions,
 * and capability inspection/execution operations.
 */
internal class PluginControlHandler(
    private val settingsRepository: SettingsRepository,
    private val pluginManager: PluginManager,
    private val pluginRegistry: PluginRegistry,
    private val jobManager: JobManager,
    private val flowRepository: FlowRepository,
    private val repoManager: RepoManager,
    private val capabilityExecutionService: CapabilityExecutionService,
    private val pluginSettingsService: PluginSettingsService,
    private val repoInstallService: RepoInstallService,
    private val jobHandler: JobControlHandler,
    private val pluginInstaller: PluginInstaller? = null,
    private val pluginLifecycleCoordinator: PluginLifecycleCoordinator? = null,
    private val timeEstimationService: TimeEstimationService? = null
) {
    // ── Plugins ──────────────────────────────────────────────────────

    fun listPlugins(
        enabledOnly: Boolean?,
        loadedOnly: Boolean,
        brokenOnly: Boolean,
        updatesOnly: Boolean,
        search: String?
    ): List<PluginSummaryDto> {
        val lockedIds = repoInstallService.computeLockedPlugins(jobManager.jobs.value, flowRepository.flows.value)
        val loadedIds = pluginManager.loadedPlugins.value
        val loadingIds = pluginManager.loadingPlugins.value
        val query = search?.trim()?.takeIf { it.isNotEmpty() }

        return pluginManager.installedPlugins.value
            .map { toPluginSummary(it, loadedIds, loadingIds, lockedIds) }
            .filter { summary ->
                val matchesEnabled = enabledOnly == null || summary.isEnabled == enabledOnly
                val matchesLoaded = !loadedOnly || summary.isLoaded
                val matchesBroken = !brokenOnly ||
                    summary.loadError != null ||
                    !summary.isCompatible ||
                    summary.requiredAction != null
                val matchesUpdate = !updatesOnly || summary.availableUpdateVersion != null
                val matchesSearch = query == null ||
                    summary.pkg.contains(query, ignoreCase = true) ||
                    summary.name.contains(query, ignoreCase = true) ||
                    (summary.description?.contains(query, ignoreCase = true) == true)
                matchesEnabled && matchesLoaded && matchesBroken && matchesUpdate && matchesSearch
            }
    }

    fun getPluginInfo(pkg: String, includeManifest: Boolean): PluginDetailDto {
        val plugin = requireInstalledPlugin(pkg)
        val lockedIds = repoInstallService.computeLockedPlugins(jobManager.jobs.value, flowRepository.flows.value)
        val summary = toPluginSummary(
            plugin = plugin,
            loadedIds = pluginManager.loadedPlugins.value,
            loadingIds = pluginManager.loadingPlugins.value,
            lockedIds = lockedIds
        )
        val manifest = pluginManager.getManifest(pkg)
        return PluginDetailDto(
            summary = summary,
            compatibilityError = plugin.compatibilityError,
            capabilitiesCount = manifest?.capabilities?.size ?: 0,
            actionsCount = manifest?.actions?.size ?: 0,
            settingsCount = manifest?.settings?.size ?: 0,
            hasSetupHandler = manifest?.hasSetupHandler ?: false,
            hasUpdateHandler = manifest?.hasUpdateHandler ?: false,
            hasMigrations = manifest?.hasMigrations ?: false,
            locks = pluginManager.pluginLocksState.value[pkg] ?: emptyMap(),
            manifest = if (includeManifest) manifest else null
        )
    }

    fun getPluginManifest(pkg: String): PluginManifest =
        pluginManager.getManifest(pkg)
            ?: throw ToolkitException(
                ToolkitErrorCode.NOT_FOUND,
                "Manifest for plugin '$pkg' not found (is the plugin loaded?)."
            )

    suspend fun installLocalPlugin(filePath: String, targetFolder: String?): PluginSummaryDto {
        val folder = targetFolder?.takeIf { it.isNotBlank() } ?: pluginRegistry.getDefaultPluginFolder()
        val installer = pluginInstaller
        val coordinator = pluginLifecycleCoordinator

        if (installer != null && coordinator != null) {
            val result = installer.installLocalWithResult(filePath, folder).getOrElse {
                throw ToolkitException.fromThrowable(it)
            }
            val manifest = result.manifest
            if (manifest != null) {
                coordinator.handlePostInstall(manifest.plugin.id, manifest)
            }
            val installed = pluginManager.installedPlugins.value.find { it.pkg == result.pkg } ?: result.plugin
            return toPluginSummary(installed)
        }

        // Fallback when direct-ID services are not injected: avoid substring or .lastOrNull() guesses.
        val beforePkgs = pluginManager.installedPlugins.value.mapTo(HashSet()) { it.pkg }
        val manifestPkg = installer?.getManifestFromJar(filePath)?.plugin?.id
            ?: readManifestPluginIdFromJar(filePath)
        val jarFileName = filePath.replace('\\', '/').substringAfterLast("/")
        val jarBaseName = jarFileName.substringBeforeLast(".")

        pluginManager.installLocal(filePath, folder).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }

        val currentPlugins = pluginManager.installedPlugins.value
        val resolved = manifestPkg?.let { id -> currentPlugins.find { it.pkg == id } }
            ?: currentPlugins.filter { it.pkg !in beforePkgs }.singleOrNull()
            ?: currentPlugins.find { it.pkg == jarBaseName }
            ?: currentPlugins.filter { it.jarFileName == jarFileName }.singleOrNull()
            ?: throw ToolkitException(
                ToolkitErrorCode.INTERNAL_ERROR,
                "Plugin from '$filePath' installed, but its package ID could not be uniquely determined."
            )
        return toPluginSummary(resolved)
    }

    suspend fun installRemotePlugin(pkg: String, repoUrl: String?, targetFolder: String?): JobDetailDto {
        val candidates = if (!repoUrl.isNullOrBlank()) {
            repoManager.plugins.value[repoUrl].orEmpty()
        } else {
            repoManager.plugins.value.values.flatten()
        }
        val remote = candidates.find { it.pkg == pkg }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Remote plugin '$pkg' not found in configured repositories.")
        val folder = targetFolder?.takeIf { it.isNotBlank() } ?: pluginRegistry.getDefaultPluginFolder()

        val installer = pluginInstaller
        if (installer != null) {
            val jobId = installer.enqueueRemoteInstallReturningJobId(remote, folder)
            val job = jobHandler.findJob(jobId)
                ?: throw ToolkitException(
                    ToolkitErrorCode.INTERNAL_ERROR,
                    "Installation job '$jobId' for '$pkg' was not found."
                )
            return jobHandler.toJobDetail(job)
        }

        val existingJobIds = jobManager.jobs.value.mapTo(HashSet()) { it.id }
        pluginManager.enqueueRemoteInstall(remote, folder)
        val currentJobs = jobManager.jobs.value
        val job = currentJobs.firstOrNull {
            it.id !in existingJobIds && it.pluginId == pkg && it.type == JobType.PluginInstallation
        } ?: currentJobs.firstOrNull {
            it.pluginId == pkg &&
                it.type == JobType.PluginInstallation &&
                (it.status == JobStatus.Running || it.status == JobStatus.Queued)
        } ?: throw ToolkitException(
            ToolkitErrorCode.INTERNAL_ERROR,
            "Installation job for '$pkg' was not enqueued."
        )
        return jobHandler.toJobDetail(job)
    }

    suspend fun uninstallPlugin(pkg: String) {
        requireInstalledPlugin(pkg)
        pluginManager.uninstall(pkg).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
    }

    suspend fun updatePlugin(pkg: String, localJarPath: String?, switchRepoUrl: String?): PluginSummaryDto {
        requireInstalledPlugin(pkg)
        if (!switchRepoUrl.isNullOrBlank()) {
            repoManager.setPackageSourceOverride(pkg, switchRepoUrl)
            settingsRepository.flush()
        }
        val result = if (!localJarPath.isNullOrBlank()) {
            pluginManager.updateLocal(pkg, localJarPath)
        } else {
            pluginManager.updateRemote(pkg)
        }
        result.getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        flowRepository.triggerMigrationsForUpdatedPlugin(pkg)
        return toPluginSummary(requireInstalledPlugin(pkg))
    }

    suspend fun setPluginEnabled(pkg: String, enabled: Boolean): PluginSummaryDto {
        requireInstalledPlugin(pkg)
        pluginManager.setEnabled(pkg, enabled).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return toPluginSummary(requireInstalledPlugin(pkg))
    }

    suspend fun loadPlugin(pkg: String): PluginSummaryDto {
        requireInstalledPlugin(pkg)
        pluginManager.loadPlugin(pkg).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return toPluginSummary(requireInstalledPlugin(pkg))
    }

    suspend fun unloadPlugin(pkg: String): PluginSummaryDto {
        requireInstalledPlugin(pkg)
        try {
            pluginManager.unloadPlugin(pkg)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            throw ToolkitException.fromThrowable(t)
        }
        return toPluginSummary(requireInstalledPlugin(pkg))
    }

    suspend fun reloadPlugin(pkg: String): PluginSummaryDto {
        requireInstalledPlugin(pkg)
        try {
            pluginManager.reloadPluginAwait(pkg)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            throw ToolkitException.fromThrowable(t)
        }
        return toPluginSummary(requireInstalledPlugin(pkg))
    }

    suspend fun reloadAllPlugins(): List<PluginSummaryDto> {
        pluginManager.reloadAllAwait()
        return listPlugins(enabledOnly = null, loadedOnly = false, brokenOnly = false, updatesOnly = false, search = null)
    }

    suspend fun validatePlugin(pkg: String): PluginSummaryDto {
        requireInstalledPlugin(pkg)
        pluginManager.validatePlugin(pkg).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return toPluginSummary(requireInstalledPlugin(pkg))
    }

    suspend fun setupPlugin(pkg: String, rerun: Boolean): JobDetailDto? {
        requireInstalledPlugin(pkg)
        val expectedJobId = "$SETUP_JOB_ID_PREFIX$pkg"
        val prevEnded = jobManager.endedJobs.value.find { it.id == expectedJobId }
        if (rerun) {
            pluginManager.rerunSetup(pkg)
        } else {
            pluginManager.enqueueSetupJob(pkg)
        }
        val activeJob = jobManager.jobs.value.find { it.id == expectedJobId }
        val job = activeJob ?: jobManager.endedJobs.value.find { it.id == expectedJobId }?.takeIf { it != prevEnded }
        return job?.let { jobHandler.toJobDetail(it) }
    }

    suspend fun rescanPlugins(): List<PluginSummaryDto> {
        pluginManager.refreshInstalledPlugins()
        pluginManager.rescanManagedFoldersAwait()
        return listPlugins(enabledOnly = null, loadedOnly = false, brokenOnly = false, updatesOnly = false, search = null)
    }

    suspend fun getPluginLocks(pkg: String?, refresh: Boolean): List<PluginLocksDto> {
        return if (pkg != null) {
            requireInstalledPlugin(pkg)
            val locks = if (refresh) {
                pluginManager.refreshLocks(pkg)
            } else {
                pluginManager.pluginLocksState.value[pkg] ?: emptyMap()
            }
            listOf(PluginLocksDto(pkg = pkg, locks = locks))
        } else {
            val allLocks = if (refresh) {
                pluginManager.refreshAllLocks()
            } else {
                pluginManager.pluginLocksState.value
            }
            allLocks.map { (id, map) -> PluginLocksDto(pkg = id, locks = map) }
        }
    }

    suspend fun getPluginChangelog(pkg: String): String? = repoInstallService.readPluginChangelog(pkg)

    fun listPluginActions(pkg: String): List<PluginActionDto> {
        val manifest = getPluginManifest(pkg)
        return manifest.actions.map {
            PluginActionDto(
                name = it.name,
                functionName = it.functionName,
                description = it.description,
                action = it
            )
        }
    }

    suspend fun runPluginAction(pkg: String, actionName: String, parameters: Map<String, JsonElement>) {
        val manifest = getPluginManifest(pkg)
        val action = manifest.actions.find { it.name == actionName || it.functionName == actionName }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Action '$actionName' not found for plugin '$pkg'.")
        pluginManager.runAction(pkg, action, parameters)
    }

    fun listPluginFolders(): List<String> {
        val defaultFolder = pluginRegistry.getDefaultPluginFolder()
        val configured = settingsRepository.settings.value.extensions.pluginFolders
        return (listOf(defaultFolder) + configured).distinct()
    }

    suspend fun addPluginFolder(folderPath: String): List<String> {
        val trimmed = folderPath.trim()
        if (trimmed.isEmpty()) {
            throw ToolkitException(ToolkitErrorCode.INVALID_PARAMS, "Plugin folder path cannot be blank.")
        }
        val defaultFolder = pluginRegistry.getDefaultPluginFolder()
        if (trimmed != defaultFolder) {
            settingsRepository.updateSettings { current ->
                if (trimmed in current.extensions.pluginFolders) {
                    current
                } else {
                    current.copy(
                        extensions = current.extensions.copy(
                            pluginFolders = current.extensions.pluginFolders + trimmed
                        )
                    )
                }
            }
            settingsRepository.flush()
        }
        return listPluginFolders()
    }

    suspend fun removePluginFolder(folderPath: String): List<String> {
        pluginManager.removeManagedFolder(folderPath).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        settingsRepository.flush()
        return listPluginFolders()
    }

    fun getPluginSettings(pkg: String, revealSecrets: Boolean): PluginSettingsSnapshot {
        requireInstalledPlugin(pkg)
        return pluginSettingsService.getSettingsSnapshot(pkg, revealSecrets = revealSecrets)
    }

    suspend fun setPluginSetting(
        pkg: String,
        key: String,
        rawValue: String,
        resumeSetup: Boolean
    ): PluginSettingsMutationResultDto {
        requireInstalledPlugin(pkg)
        pluginSettingsService.setSetting(pkg, key, rawValue, resumeSetup = resumeSetup).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return PluginSettingsMutationResultDto(
            pkg = pkg,
            key = key,
            success = true,
            message = "Updated setting '$key' for '$pkg'."
        )
    }

    suspend fun clearPluginSetting(pkg: String, key: String): PluginSettingsMutationResultDto {
        requireInstalledPlugin(pkg)
        pluginSettingsService.clearSetting(pkg, key).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return PluginSettingsMutationResultDto(
            pkg = pkg,
            key = key,
            success = true,
            message = "Cleared setting '$key' for '$pkg'."
        )
    }

    // ── Capabilities ─────────────────────────────────────────────────

    fun listCapabilities(
        pluginId: String?,
        context: CapabilityContext?,
        search: String?
    ): List<CapabilitySummaryDto> {
        val query = search?.trim()?.takeIf { it.isNotEmpty() }
        return pluginManager.installedPlugins.value
            .filter { pluginId == null || it.pkg == pluginId }
            .flatMap { installed ->
                val manifest = pluginManager.getManifest(installed.pkg) ?: return@flatMap emptyList()
                manifest.capabilities
                    .filter { context == null || it.context == context }
                    .filter {
                        query == null ||
                            it.name.contains(query, ignoreCase = true) ||
                            it.description.contains(query, ignoreCase = true)
                    }
                    .map { cap -> toCapabilitySummary(installed.pkg, manifest.plugin.name, cap) }
            }
    }

    suspend fun getCapabilityInfo(pkg: String, capabilityName: String): CapabilityDetailDto {
        val manifest = getPluginManifest(pkg)
        val cap = manifest.capabilities.find { it.name == capabilityName }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Capability '$capabilityName' not found in plugin '$pkg'.")
        val store = pluginManager.loadPluginSettings(pkg)
        val baselineEstimate = timeEstimationService?.let { estimator ->
            try {
                estimator.estimateCapabilityFromKey(pluginId = pkg, capabilityName = cap.name).toDto()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Logger.w(t) { "PluginControlHandler: Failed to compute baseline estimate for '$pkg:${cap.name}'" }
                null
            }
        }
        return CapabilityDetailDto(
            summary = toCapabilitySummary(pkg, manifest.plugin.name, cap),
            capability = cap,
            resolvedDefaults = capabilityExecutionService.resolveInitialParameters(pkg, cap),
            effectiveMaxConcurrent = store.getEffectiveMaxConcurrent(cap.name, cap.maxConcurrentExecutions),
            schema = ManifestJsonSchemaConverter.capabilityParametersToSchema(cap),
            baselineEstimate = baselineEstimate
        )
    }

    suspend fun estimateCapability(
        pkg: String,
        capabilityName: String,
        parameters: Map<String, String> = emptyMap()
    ): TimeEstimateDto {
        val estimator = timeEstimationService
            ?: throw ToolkitException(
                ToolkitErrorCode.UNSUPPORTED,
                "Time estimation service is not configured."
            )
        val manifest = getPluginManifest(pkg)
        val cap = manifest.capabilities.find { it.name == capabilityName }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Capability '$capabilityName' not found in plugin '$pkg'.")
        val initial = capabilityExecutionService.resolveInitialParameters(pkg, cap).toMutableMap()
        parameters.forEach { (k, v) -> initial[k] = v }
        val resolved = capabilityExecutionService.recomputeAutogeneratedParameters(
            capability = cap,
            currentValues = initial,
            manuallyModified = parameters.keys
        )
        val coerced = capabilityExecutionService.coerceParameters(cap, resolved)
        return estimator.estimateCapability(
            pluginId = pkg,
            capability = cap,
            parameters = coerced,
            manifest = manifest
        ).toDto()
    }

    fun getCapabilitySchema(pkg: String, capabilityName: String): JsonObject {
        val manifest = getPluginManifest(pkg)
        val cap = manifest.capabilities.find { it.name == capabilityName }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Capability '$capabilityName' not found in plugin '$pkg'.")
        return ManifestJsonSchemaConverter.capabilityParametersToSchema(cap)
    }

    suspend fun runCapability(request: CapabilityRunRequest): JobDetailDto {
        val manifest = getPluginManifest(request.pkg)
        val cap = manifest.capabilities.find { it.name == request.capabilityName }
            ?: throw ToolkitException(
                ToolkitErrorCode.NOT_FOUND,
                "Capability '${request.capabilityName}' not found in plugin '${request.pkg}'."
            )
        val initial = capabilityExecutionService.resolveInitialParameters(request.pkg, cap).toMutableMap()
        request.parameters.forEach { (k, v) -> initial[k] = v }
        val resolved = capabilityExecutionService.recomputeAutogeneratedParameters(
            capability = cap,
            currentValues = initial,
            manuallyModified = request.parameters.keys
        )
        val job = capabilityExecutionService.enqueueCapability(
            pkg = request.pkg,
            capability = cap,
            parameterValues = resolved,
            saveResults = request.saveResults,
            pluginName = manifest.plugin.name,
            validate = request.validate
        ).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return jobHandler.toJobDetail(job)
    }

    fun getCapabilityDefaults(pkg: String, capabilityName: String?): CapabilityDefaultsDto {
        val store = pluginManager.loadPluginSettings(pkg)
        val filteredCapDefaults = if (capabilityName != null) {
            store.capabilityParams.filterKeys { it == capabilityName }
        } else {
            store.capabilityParams
        }
        return CapabilityDefaultsDto(
            pkg = pkg,
            capabilityName = capabilityName,
            globalDefaults = store.globalParams,
            capabilityDefaults = filteredCapDefaults,
            maxConcurrency = capabilityName?.let { store.capabilityMaxConcurrency[it] }
        )
    }

    suspend fun setCapabilityDefaults(
        pkg: String,
        capabilityName: String,
        parameters: Map<String, String>
    ): CapabilityDefaultsDto {
        val manifest = getPluginManifest(pkg)
        val cap = manifest.capabilities.find { it.name == capabilityName }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Capability '$capabilityName' not found in plugin '$pkg'.")
        val merged = capabilityExecutionService.resolveInitialParameters(pkg, cap) + parameters
        capabilityExecutionService.saveCapabilityDefaults(pkg, cap, merged)
        return getCapabilityDefaults(pkg, capabilityName)
    }

    suspend fun setGlobalCapabilityDefaults(pkg: String, defaults: Map<String, JsonElement>): CapabilityDefaultsDto {
        requireInstalledPlugin(pkg)
        capabilityExecutionService.saveGlobalDefaults(pkg, defaults)
        return getCapabilityDefaults(pkg, null)
    }

    suspend fun clearCapabilityDefaults(pkg: String, capabilityName: String, key: String?): CapabilityDefaultsDto {
        requireInstalledPlugin(pkg)
        capabilityExecutionService.clearCapabilityDefaults(pkg, capabilityName, key)
        return getCapabilityDefaults(pkg, capabilityName)
    }

    suspend fun setCapabilityMaxConcurrency(
        pkg: String,
        capabilityName: String,
        maxConcurrent: Int?
    ): CapabilityDefaultsDto {
        requireInstalledPlugin(pkg)
        capabilityExecutionService.setCapabilityMaxConcurrency(pkg, capabilityName, maxConcurrent)
        return getCapabilityDefaults(pkg, capabilityName)
    }

    private fun requireInstalledPlugin(pkg: String): InstalledPlugin =
        pluginManager.installedPlugins.value.find { it.pkg == pkg }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Plugin '$pkg' is not installed.")

    private fun toPluginSummary(
        plugin: InstalledPlugin,
        loadedIds: Set<String> = pluginManager.loadedPlugins.value,
        loadingIds: Set<String> = pluginManager.loadingPlugins.value,
        lockedIds: Set<String> = repoInstallService.computeLockedPlugins(jobManager.jobs.value, flowRepository.flows.value)
    ): PluginSummaryDto {
        val update = pluginManager.getUpdate(plugin.pkg)
        return PluginSummaryDto(
            pkg = plugin.pkg,
            name = plugin.name,
            version = plugin.version,
            isEnabled = plugin.isEnabled,
            isLoaded = plugin.pkg in loadedIds,
            isLoading = plugin.pkg in loadingIds,
            isValidated = plugin.isValidated,
            isLockedInUse = plugin.pkg in lockedIds,
            isCompatible = plugin.isCompatible,
            status = plugin.status.name,
            requiredAction = plugin.requiredAction,
            loadError = plugin.loadError,
            availableUpdateVersion = update?.version,
            installPath = plugin.installPath,
            repoUrl = plugin.repoUrl,
            description = plugin.description
        )
    }

    private fun toCapabilitySummary(pluginId: String, pluginName: String, cap: Capability): CapabilitySummaryDto =
        CapabilitySummaryDto(
            pluginId = pluginId,
            pluginName = pluginName,
            name = cap.name,
            description = cap.description,
            context = cap.context,
            isInteractive = cap.isInteractive,
            isPausable = cap.isPausable,
            isCancellable = cap.isCancellable,
            requiredLocks = cap.requiredLocks,
            requiresSettings = cap.requiresSettings,
            parameterCount = cap.parameters?.size ?: 0
        )

    private companion object {
        const val SETUP_JOB_ID_PREFIX = "setup_"
    }
}
