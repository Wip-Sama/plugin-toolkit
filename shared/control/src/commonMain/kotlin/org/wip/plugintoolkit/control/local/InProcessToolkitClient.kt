package org.wip.plugintoolkit.control.local

import co.touchlab.kermit.Logger
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.wip.plugintoolkit.AppConfig
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.control.GuiBridge
import org.wip.plugintoolkit.control.NoOpGuiBridge
import org.wip.plugintoolkit.control.ToolkitClient
import org.wip.plugintoolkit.control.model.CacheStatusDto
import org.wip.plugintoolkit.control.model.CapabilityDefaultsDto
import org.wip.plugintoolkit.control.model.CapabilityDetailDto
import org.wip.plugintoolkit.control.model.CapabilityRunRequest
import org.wip.plugintoolkit.control.model.CapabilitySummaryDto
import org.wip.plugintoolkit.control.model.DoctorCheckDto
import org.wip.plugintoolkit.control.model.DoctorReportDto
import org.wip.plugintoolkit.control.model.FileAccessConfigDto
import org.wip.plugintoolkit.control.model.FlowDetailDto
import org.wip.plugintoolkit.control.model.FlowExportDto
import org.wip.plugintoolkit.control.model.FlowImportRequest
import org.wip.plugintoolkit.control.model.FlowImportResultDto
import org.wip.plugintoolkit.control.model.FlowRunRequest
import org.wip.plugintoolkit.control.model.FlowSummaryDto
import org.wip.plugintoolkit.control.model.FlowValidationDto
import org.wip.plugintoolkit.control.model.GuiNavigationTarget
import org.wip.plugintoolkit.control.model.InteractiveToolDto
import org.wip.plugintoolkit.control.model.JarVerifyResultDto
import org.wip.plugintoolkit.control.model.JobDetailDto
import org.wip.plugintoolkit.control.model.JobHistoryDto
import org.wip.plugintoolkit.control.model.JobLogsDto
import org.wip.plugintoolkit.control.model.JobMetricsDto
import org.wip.plugintoolkit.control.model.JobStreamEvent
import org.wip.plugintoolkit.control.model.JobSummaryDto
import org.wip.plugintoolkit.control.model.KeyPairDto
import org.wip.plugintoolkit.control.model.LogFileEntryDto
import org.wip.plugintoolkit.control.model.LogTailDto
import org.wip.plugintoolkit.control.model.PackageConflictDto
import org.wip.plugintoolkit.control.model.PluginActionDto
import org.wip.plugintoolkit.control.model.PluginDetailDto
import org.wip.plugintoolkit.control.model.PluginLocksDto
import org.wip.plugintoolkit.control.model.PluginSettingsMutationResultDto
import org.wip.plugintoolkit.control.model.PluginSummaryDto
import org.wip.plugintoolkit.control.model.RemoteFlowDto
import org.wip.plugintoolkit.control.model.RemotePluginDto
import org.wip.plugintoolkit.control.model.RepoSummaryDto
import org.wip.plugintoolkit.control.model.RepoValidationDto
import org.wip.plugintoolkit.control.model.ScratchDiskStatusDto
import org.wip.plugintoolkit.control.model.StartupConfigDto
import org.wip.plugintoolkit.control.model.SystemPathsDto
import org.wip.plugintoolkit.control.model.SystemStatusDto
import org.wip.plugintoolkit.control.model.UpdateCheckDto
import org.wip.plugintoolkit.control.model.UpdateInstallDto
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.update.AppUpdateOrchestrator
import org.wip.plugintoolkit.core.update.UpdateDownloadOutcome
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.core.utils.MemoryUtils
import org.wip.plugintoolkit.core.utils.StartupManager
import org.wip.plugintoolkit.core.utils.VersionUtils
import org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy
import org.wip.plugintoolkit.features.flows.logic.FlowExecutionService
import org.wip.plugintoolkit.features.flows.logic.FlowReadOnlyViolationException
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.FlowTransferService
import org.wip.plugintoolkit.features.flows.logic.getAllReferencedPluginIds
import org.wip.plugintoolkit.features.flows.model.Flow as FlowModel
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.JobReportFormatter
import org.wip.plugintoolkit.features.job.logic.SandboxCleanupManager
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.plugin.logic.CapabilityExecutionService
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.plugin.logic.PluginSecurity
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsService
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsSnapshot
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.plugin.utils.KeyGenerator
import org.wip.plugintoolkit.features.plugin.utils.ManifestJsonSchemaConverter
import org.wip.plugintoolkit.features.plugin.utils.PluginCompatibilityUtils
import org.wip.plugintoolkit.features.repository.logic.AddRepoResult
import org.wip.plugintoolkit.features.repository.logic.RepoInstallService
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.repository.model.ExtensionRepo
import org.wip.plugintoolkit.features.repository.model.RepoValidationResult
import org.wip.plugintoolkit.features.settings.logic.SettingDescriptor
import org.wip.plugintoolkit.features.settings.logic.SettingsPathAccessor
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.CacheManagementMode
import org.wip.plugintoolkit.features.settings.model.ScratchDiskConfig
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * In-process implementation of [ToolkitClient] delegating directly to `shared/logic`
 * managers and services. Used by both the Desktop App's embedded JSON-RPC server and
 * standalone CLI/MCP executions.
 */
class InProcessToolkitClient(
    private val systemConfig: SystemConfig,
    private val settingsRepository: SettingsRepository,
    private val pluginManager: PluginManager,
    private val pluginRegistry: PluginRegistry,
    private val jobManager: JobManager,
    private val flowRepository: FlowRepository,
    private val repoManager: RepoManager,
    private val sandboxCleanupManager: SandboxCleanupManager,
    private val scratchDiskManager: ScratchDiskManager,
    private val capabilityExecutionService: CapabilityExecutionService,
    private val flowExecutionService: FlowExecutionService,
    private val flowTransferService: FlowTransferService,
    private val pluginSettingsService: PluginSettingsService,
    private val repoInstallService: RepoInstallService,
    private val updateOrchestrator: AppUpdateOrchestrator,
    private val guiBridge: GuiBridge = NoOpGuiBridge,
    private val ownerTypeProvider: () -> String = { "CLI" },
    private val pidProvider: () -> Long? = { null }
) : ToolkitClient {

    // ── System & Updates ─────────────────────────────────────────────

    override suspend fun getSystemStatus(): SystemStatusDto {
        val jobs = jobManager.jobs.value
        return SystemStatusDto(
            appVersion = AppConfig.VERSION,
            ownerType = ownerTypeProvider(),
            isPortable = systemConfig.isPortable,
            guiAvailable = guiBridge.isGuiAvailable,
            pid = pidProvider(),
            installedPluginsCount = pluginManager.installedPlugins.value.size,
            loadedPluginsCount = pluginManager.loadedPlugins.value.size,
            flowsCount = flowRepository.flows.value.size,
            activeJobsCount = jobs.count { it.status == JobStatus.Running || it.status == JobStatus.PauseRequested },
            queuedJobsCount = jobs.count { it.status == JobStatus.Queued },
            pausedJobsCount = jobs.count { it.status == JobStatus.Paused },
            reposCount = repoManager.repositories.value.size,
            usedMemoryBytes = MemoryUtils.getCurrentMemoryUsageBytes(),
            maxMemoryBytes = settingsRepository.settings.value.general.effectiveMaxMemoryMb().toLong() * 1024L * 1024L
        )
    }

    override suspend fun getSystemPaths(): SystemPathsDto {
        val dataDir = settingsRepository.getSettingsDir().replace('\\', '/')
        val sysManaged = settingsRepository.settings.value.general.cacheManagement == CacheManagementMode.SystemManaged
        return SystemPathsDto(
            appDataDir = dataDir,
            settingsFile = "$dataDir/${systemConfig.SETTINGS_FILE_NAME}",
            pluginsDir = "$dataDir/${systemConfig.PLUGINS_DIR_NAME}",
            flowsDir = "$dataDir/flows",
            jobsDir = settingsRepository.getJobsDir().replace('\\', '/'),
            logsDir = "$dataDir/${systemConfig.LOGS_DIR_NAME}",
            cacheDir = systemConfig.getCacheDir(systemManaged = sysManaged).replace('\\', '/'),
            scratchDisks = settingsRepository.settings.value.general.scratchDisks.map { it.path }
        )
    }

    override suspend fun listLogFiles(): List<LogFileEntryDto> {
        val logsDir = Path("${settingsRepository.getSettingsDir()}/${systemConfig.LOGS_DIR_NAME}")
        if (!SystemFileSystem.exists(logsDir)) return emptyList()
        return SystemFileSystem.list(logsDir)
            .filter { SystemFileSystem.metadataOrNull(it)?.isRegularFile == true }
            .sortedByDescending { it.name }
            .map { file ->
                LogFileEntryDto(
                    name = file.name,
                    path = file.toString().replace('\\', '/'),
                    sizeBytes = SystemFileSystem.metadataOrNull(file)?.size ?: 0L
                )
            }
    }

    override suspend fun tailLogs(lines: Int, fileName: String?): LogTailDto {
        val files = listLogFiles()
        val target = if (!fileName.isNullOrBlank()) {
            files.find { it.name == fileName }
                ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Log file '$fileName' not found.")
        } else {
            files.firstOrNull { it.name.endsWith(".log", ignoreCase = true) }
                ?: files.firstOrNull()
                ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "No log files found.")
        }
        val content = runCatching {
            SystemFileSystem.source(Path(target.path)).buffered().use { it.readString() }
        }.getOrElse {
            throw ToolkitException(ToolkitErrorCode.INTERNAL_ERROR, "Failed to read log file '${target.name}': ${it.message}")
        }
        val count = lines.coerceAtLeast(1)
        val tailLines = content.lines().filter { it.isNotEmpty() }.takeLast(count)
        return LogTailDto(filePath = target.path, lines = tailLines)
    }

    override suspend fun getCacheStatus(): CacheStatusDto {
        val sysManaged = settingsRepository.settings.value.general.cacheManagement == CacheManagementMode.SystemManaged
        val cacheDir = systemConfig.getCacheDir(systemManaged = sysManaged).replace('\\', '/')
        val (count, totalBytes) = measureDirectory(Path(cacheDir))
        return CacheStatusDto(cacheDir = cacheDir, fileCount = count, totalSizeBytes = totalBytes)
    }

    override suspend fun cleanCache(): CacheStatusDto {
        val status = getCacheStatus()
        val path = Path(status.cacheDir)
        if (SystemFileSystem.exists(path)) {
            FileUtils.deleteDirectory(status.cacheDir)
            FileUtils.mkdirs(status.cacheDir)
        }
        Logger.i { "InProcessToolkitClient: Cleaned cache directory '${status.cacheDir}' (${status.fileCount} files)" }
        return getCacheStatus()
    }

    override suspend fun runDoctor(): DoctorReportDto {
        val checks = mutableListOf<DoctorCheckDto>()
        val paths = getSystemPaths()

        // Data dir writable check
        val dataDirOk = scratchDiskManager.isDiskUsable(paths.appDataDir)
        checks.add(
            DoctorCheckDto(
                id = "data-dir",
                label = "Application Data Directory",
                ok = dataDirOk,
                message = if (dataDirOk) "Writable: ${paths.appDataDir}" else "Not writable or low disk space: ${paths.appDataDir}",
                severity = if (dataDirOk) "OK" else "ERROR"
            )
        )

        // Scratch disks check
        val scratchDisks = settingsRepository.settings.value.general.scratchDisks
        scratchDisks.forEach { disk ->
            val ok = !disk.enabled || scratchDiskManager.isDiskUsable(disk.path)
            checks.add(
                DoctorCheckDto(
                    id = "scratch-${disk.id.ifBlank { disk.path }}",
                    label = "Scratch Disk (${disk.path})",
                    ok = ok,
                    message = when {
                        !disk.enabled -> "Disabled"
                        ok -> "Usable (priority ${disk.priority})"
                        else -> "Inaccessible or insufficient free space"
                    }
                )
            )
        }

        // Plugins check
        val plugins = pluginManager.installedPlugins.value
        val brokenPlugins = plugins.filter { it.loadError != null || !it.isCompatible }
        checks.add(
            DoctorCheckDto(
                id = "plugins-health",
                label = "Installed Plugins",
                ok = brokenPlugins.isEmpty(),
                message = if (brokenPlugins.isEmpty()) {
                    "${plugins.size} installed, all compatible with no load errors"
                } else {
                    "${brokenPlugins.size} plugin(s) have errors or compatibility issues: ${brokenPlugins.joinToString { it.pkg }}"
                }
            )
        )

        // Flows check
        val activeCaps = getActiveNonInteractiveCapabilities()
        val brokenFlows = flowRepository.flows.value.filter { it.isBroken(activeCaps) }
        checks.add(
            DoctorCheckDto(
                id = "flows-health",
                label = "Flows",
                ok = brokenFlows.isEmpty(),
                message = if (brokenFlows.isEmpty()) {
                    "${flowRepository.flows.value.size} flow(s), all ready"
                } else {
                    "${brokenFlows.size} broken flow(s): ${brokenFlows.joinToString { it.name }}"
                }
            )
        )

        // Repositories check
        val repos = repoManager.repositories.value
        checks.add(
            DoctorCheckDto(
                id = "repositories",
                label = "Repositories",
                ok = true,
                message = "${repos.size} repository(ies) configured"
            )
        )

        return DoctorReportDto(
            healthy = checks.all { it.ok },
            checks = checks
        )
    }

    override suspend fun checkForUpdates(): UpdateCheckDto {
        val info = updateOrchestrator.checkForUpdates()
        return if (info == null) {
            UpdateCheckDto(updateAvailable = false, currentVersion = AppConfig.VERSION)
        } else {
            UpdateCheckDto(
                updateAvailable = true,
                currentVersion = AppConfig.VERSION,
                latestVersion = info.version,
                changelog = info.changelog,
                fileName = info.fileName,
                sizeBytes = info.size,
                downloadUrl = info.downloadUrl,
                checksum = info.checksum
            )
        }
    }

    override suspend fun installUpdate(forceStopJobs: Boolean): UpdateInstallDto {
        val info = updateOrchestrator.checkForUpdates()
            ?: return UpdateInstallDto(
                status = "UP_TO_DATE",
                message = "PluginToolkit ${AppConfig.VERSION} is already up to date."
            )
        return when (val outcome = updateOrchestrator.prepareAndDownload(info, forceStopJobs = forceStopJobs)) {
            is UpdateDownloadOutcome.NeedsConfirmation -> UpdateInstallDto(
                status = "NEEDS_CONFIRMATION",
                runningJobCount = outcome.runningJobCount,
                message = "${outcome.runningJobCount} active job(s) are running. Re-run with forceStopJobs=true to stop them."
            )
            is UpdateDownloadOutcome.ReadyToInstall -> UpdateInstallDto(
                status = "READY",
                filePath = outcome.filePath,
                cached = outcome.cached,
                message = "Update ${info.version} downloaded to ${outcome.filePath}."
            )
            is UpdateDownloadOutcome.Failed -> UpdateInstallDto(
                status = "FAILED",
                message = outcome.reason
            )
        }
    }

    // ── Plugins ──────────────────────────────────────────────────────

    override suspend fun listPlugins(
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
                val matchesBroken = !brokenOnly || summary.loadError != null || !summary.isCompatible || summary.requiredAction != null
                val matchesUpdate = !updatesOnly || summary.availableUpdateVersion != null
                val matchesSearch = query == null ||
                    summary.pkg.contains(query, ignoreCase = true) ||
                    summary.name.contains(query, ignoreCase = true) ||
                    (summary.description?.contains(query, ignoreCase = true) == true)
                matchesEnabled && matchesLoaded && matchesBroken && matchesUpdate && matchesSearch
            }
    }

    override suspend fun getPluginInfo(pkg: String, includeManifest: Boolean): PluginDetailDto {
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

    override suspend fun getPluginManifest(pkg: String): PluginManifest {
        return pluginManager.getManifest(pkg)
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Manifest for plugin '$pkg' not found (is the plugin loaded?).")
    }

    override suspend fun installLocalPlugin(filePath: String, targetFolder: String?): PluginSummaryDto {
        val folder = targetFolder?.takeIf { it.isNotBlank() } ?: pluginRegistry.getDefaultPluginFolder()
        pluginManager.installLocal(filePath, folder).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        val installed = pluginManager.installedPlugins.value.find {
            val jarName = it.jarFileName
            filePath.replace('\\', '/').contains(it.pkg, ignoreCase = true) ||
                (jarName != null && filePath.replace('\\', '/').endsWith(jarName))
        } ?: pluginManager.installedPlugins.value.lastOrNull()
            ?: throw ToolkitException(ToolkitErrorCode.INTERNAL_ERROR, "Plugin installed but not found in registry.")
        return toPluginSummary(installed)
    }

    override suspend fun installRemotePlugin(pkg: String, repoUrl: String?, targetFolder: String?): JobDetailDto {
        val candidates = if (!repoUrl.isNullOrBlank()) {
            repoManager.plugins.value[repoUrl].orEmpty()
        } else {
            repoManager.plugins.value.values.flatten()
        }
        val remote = candidates.find { it.pkg == pkg }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Remote plugin '$pkg' not found in configured repositories.")
        val folder = targetFolder?.takeIf { it.isNotBlank() } ?: pluginRegistry.getDefaultPluginFolder()
        pluginManager.enqueueRemoteInstall(remote, folder)
        val job = jobManager.jobs.value.lastOrNull {
            it.pluginId == pkg && it.type == JobType.PluginInstallation
        } ?: throw ToolkitException(ToolkitErrorCode.INTERNAL_ERROR, "Installation job for '$pkg' was not enqueued.")
        return toJobDetail(job)
    }

    override suspend fun uninstallPlugin(pkg: String) {
        requireInstalledPlugin(pkg)
        pluginManager.uninstall(pkg).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
    }

    override suspend fun updatePlugin(pkg: String, localJarPath: String?, switchRepoUrl: String?): PluginSummaryDto {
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

    override suspend fun setPluginEnabled(pkg: String, enabled: Boolean): PluginSummaryDto {
        requireInstalledPlugin(pkg)
        pluginManager.setEnabled(pkg, enabled).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return toPluginSummary(requireInstalledPlugin(pkg))
    }

    override suspend fun loadPlugin(pkg: String): PluginSummaryDto {
        requireInstalledPlugin(pkg)
        pluginManager.loadPlugin(pkg).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return toPluginSummary(requireInstalledPlugin(pkg))
    }

    override suspend fun unloadPlugin(pkg: String): PluginSummaryDto {
        requireInstalledPlugin(pkg)
        try {
            pluginManager.unloadPlugin(pkg)
        } catch (t: Throwable) {
            throw ToolkitException.fromThrowable(t)
        }
        return toPluginSummary(requireInstalledPlugin(pkg))
    }

    override suspend fun reloadPlugin(pkg: String): PluginSummaryDto {
        requireInstalledPlugin(pkg)
        pluginManager.unloadPlugin(pkg)
        pluginManager.loadPlugin(pkg).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return toPluginSummary(requireInstalledPlugin(pkg))
    }

    override suspend fun reloadAllPlugins(): List<PluginSummaryDto> {
        pluginManager.reloadAll()
        return listPlugins()
    }

    override suspend fun validatePlugin(pkg: String): PluginSummaryDto {
        requireInstalledPlugin(pkg)
        pluginManager.validatePlugin(pkg).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return toPluginSummary(requireInstalledPlugin(pkg))
    }

    override suspend fun setupPlugin(pkg: String, rerun: Boolean): JobDetailDto? {
        requireInstalledPlugin(pkg)
        if (rerun) {
            pluginManager.rerunSetup(pkg)
        } else {
            pluginManager.enqueueSetupJob(pkg)
        }
        val job = jobManager.jobs.value.lastOrNull { it.pluginId == pkg && it.type == JobType.Setup }
        return job?.let { toJobDetail(it) }
    }

    override suspend fun rescanPlugins(): List<PluginSummaryDto> {
        pluginManager.refreshInstalledPlugins()
        pluginManager.rescanManagedFolders()
        return listPlugins()
    }

    override suspend fun getPluginLocks(pkg: String?, refresh: Boolean): List<PluginLocksDto> {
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

    override suspend fun getPluginChangelog(pkg: String): String? = repoInstallService.readPluginChangelog(pkg)

    override suspend fun listPluginActions(pkg: String): List<PluginActionDto> {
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

    override suspend fun runPluginAction(pkg: String, actionName: String, parameters: Map<String, JsonElement>) {
        val manifest = getPluginManifest(pkg)
        val action = manifest.actions.find { it.name == actionName || it.functionName == actionName }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Action '$actionName' not found for plugin '$pkg'.")
        pluginManager.runAction(pkg, action, parameters)
    }

    override suspend fun listPluginFolders(): List<String> {
        val defaultFolder = pluginRegistry.getDefaultPluginFolder()
        val configured = settingsRepository.settings.value.extensions.pluginFolders
        return (listOf(defaultFolder) + configured).distinct()
    }

    override suspend fun addPluginFolder(folderPath: String): List<String> {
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
                    current.copy(extensions = current.extensions.copy(pluginFolders = current.extensions.pluginFolders + trimmed))
                }
            }
            settingsRepository.flush()
        }
        return listPluginFolders()
    }

    override suspend fun removePluginFolder(folderPath: String): List<String> {
        pluginManager.removeManagedFolder(folderPath).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        settingsRepository.flush()
        return listPluginFolders()
    }

    override suspend fun getPluginSettings(pkg: String, revealSecrets: Boolean): PluginSettingsSnapshot {
        requireInstalledPlugin(pkg)
        return pluginSettingsService.getSettingsSnapshot(pkg, revealSecrets = revealSecrets)
    }

    override suspend fun setPluginSetting(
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

    override suspend fun clearPluginSetting(pkg: String, key: String): PluginSettingsMutationResultDto {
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

    override suspend fun listCapabilities(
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

    override suspend fun getCapabilityInfo(pkg: String, capabilityName: String): CapabilityDetailDto {
        val manifest = getPluginManifest(pkg)
        val cap = manifest.capabilities.find { it.name == capabilityName }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Capability '$capabilityName' not found in plugin '$pkg'.")
        val store = pluginManager.loadPluginSettings(pkg)
        return CapabilityDetailDto(
            summary = toCapabilitySummary(pkg, manifest.plugin.name, cap),
            capability = cap,
            resolvedDefaults = capabilityExecutionService.resolveInitialParameters(pkg, cap),
            effectiveMaxConcurrent = store.getEffectiveMaxConcurrent(cap.name, cap.maxConcurrentExecutions),
            schema = ManifestJsonSchemaConverter.capabilityParametersToSchema(cap)
        )
    }

    override suspend fun getCapabilitySchema(pkg: String, capabilityName: String): JsonObject {
        val manifest = getPluginManifest(pkg)
        val cap = manifest.capabilities.find { it.name == capabilityName }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Capability '$capabilityName' not found in plugin '$pkg'.")
        return ManifestJsonSchemaConverter.capabilityParametersToSchema(cap)
    }

    override suspend fun runCapability(request: CapabilityRunRequest): JobDetailDto {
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
        return toJobDetail(job)
    }

    override suspend fun getCapabilityDefaults(pkg: String, capabilityName: String?): CapabilityDefaultsDto {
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

    override suspend fun setCapabilityDefaults(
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

    override suspend fun setGlobalCapabilityDefaults(pkg: String, defaults: Map<String, JsonElement>): CapabilityDefaultsDto {
        requireInstalledPlugin(pkg)
        capabilityExecutionService.saveGlobalDefaults(pkg, defaults)
        return getCapabilityDefaults(pkg, null)
    }

    override suspend fun clearCapabilityDefaults(pkg: String, capabilityName: String, key: String?): CapabilityDefaultsDto {
        requireInstalledPlugin(pkg)
        capabilityExecutionService.clearCapabilityDefaults(pkg, capabilityName, key)
        return getCapabilityDefaults(pkg, capabilityName)
    }

    override suspend fun setCapabilityMaxConcurrency(
        pkg: String,
        capabilityName: String,
        maxConcurrent: Int?
    ): CapabilityDefaultsDto {
        requireInstalledPlugin(pkg)
        capabilityExecutionService.setCapabilityMaxConcurrency(pkg, capabilityName, maxConcurrent)
        return getCapabilityDefaults(pkg, capabilityName)
    }

    // ── Flows ────────────────────────────────────────────────────────

    override suspend fun listFlows(
        brokenOnly: Boolean,
        runningOnly: Boolean,
        pausedOnly: Boolean,
        search: String?
    ): List<FlowSummaryDto> {
        val activeCaps = getActiveNonInteractiveCapabilities()
        val query = search?.trim()?.takeIf { it.isNotEmpty() }
        return flowRepository.flows.value
            .map { toFlowSummary(it, activeCaps) }
            .filter { summary ->
                val matchesBroken = !brokenOnly || summary.isBroken
                val matchesRunning = !runningOnly || summary.isRunning
                val matchesPaused = !pausedOnly || summary.isPaused
                val matchesSearch = query == null ||
                    summary.name.contains(query, ignoreCase = true) ||
                    (summary.description?.contains(query, ignoreCase = true) == true)
                matchesBroken && matchesRunning && matchesPaused && matchesSearch
            }
    }

    override suspend fun getFlowInfo(flowName: String): FlowDetailDto {
        val allFlows = flowRepository.flows.value
        val flow = requireFlow(flowName)
        val inputs = flowExecutionService.discoverFlowInputs(flow)
        return FlowDetailDto(
            summary = toFlowSummary(flow, getActiveNonInteractiveCapabilities()),
            inputs = inputs,
            referencedPlugins = flow.getAllReferencedPluginIds(allFlows).toList().sorted(),
            subflowDependencies = flowTransferService.getTransitiveSubflowDependencies(flow, allFlows).map { it.name },
            defaultValues = flow.defaultValues,
            schema = ManifestJsonSchemaConverter.flowInputsToSchema(flow, inputs)
        )
    }

    override suspend fun getFlowSchema(flowName: String): JsonObject {
        val flow = requireFlow(flowName)
        val inputs = flowExecutionService.discoverFlowInputs(flow)
        return ManifestJsonSchemaConverter.flowInputsToSchema(flow, inputs)
    }

    override suspend fun runFlow(request: FlowRunRequest): JobDetailDto {
        val flow = requireFlow(request.flowName)
        val resolvedParams = flowExecutionService.resolveParameterKeys(flow, request.parameters).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        val job = flowExecutionService.enqueueFlow(flow, resolvedParams, saveResults = request.saveResults).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return toJobDetail(job)
    }

    override suspend fun restartFlow(request: FlowRunRequest): JobDetailDto {
        val flow = requireFlow(request.flowName)
        val resolvedParams = flowExecutionService.resolveParameterKeys(flow, request.parameters).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        val job = flowExecutionService.restartFlow(flow, resolvedParams, saveResults = request.saveResults).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return toJobDetail(job)
    }

    override suspend fun createFlow(name: String, version: String, description: String?): FlowSummaryDto {
        if (name.isBlank()) {
            throw ToolkitException(ToolkitErrorCode.INVALID_PARAMS, "Flow name cannot be blank.")
        }
        if (flowRepository.flows.value.any { it.name == name }) {
            throw ToolkitException(ToolkitErrorCode.CONFLICT, "Flow '$name' already exists.")
        }
        val flow = FlowModel(name = name, version = version, description = description)
        flowRepository.saveFlow(flow)
        return toFlowSummary(flow, getActiveNonInteractiveCapabilities())
    }

    override suspend fun renameFlow(oldName: String, newName: String): FlowSummaryDto {
        val flow = requireFlow(oldName)
        try {
            flowRepository.renameFlow(oldName, newName)
        } catch (e: FlowReadOnlyViolationException) {
            throw ToolkitException(ToolkitErrorCode.LOCKED, e.message ?: "Flow '$oldName' is locked.", cause = e)
        }
        return toFlowSummary(flow.copy(name = newName), getActiveNonInteractiveCapabilities())
    }

    override suspend fun deleteFlow(flowName: String) {
        requireFlow(flowName)
        flowExecutionService.deleteFlowAndCancelJobs(flowName).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
    }

    override suspend fun updateFlowMetadata(flowName: String, version: String, description: String?): FlowSummaryDto {
        val flow = requireFlow(flowName)
        try {
            flowRepository.updateFlowMetadata(flowName, version, description)
        } catch (e: FlowReadOnlyViolationException) {
            throw ToolkitException(ToolkitErrorCode.LOCKED, e.message ?: "Flow '$flowName' is locked.", cause = e)
        }
        return toFlowSummary(flow.copy(version = version, description = description), getActiveNonInteractiveCapabilities())
    }

    override suspend fun setFlowMaxConcurrency(flowName: String, maxConcurrent: Int?): FlowSummaryDto {
        val flow = requireFlow(flowName)
        flowRepository.updateFlowMaxConcurrency(flowName, maxConcurrent)
        return toFlowSummary(
            flow.copy(maxConcurrentExecutions = maxConcurrent?.takeIf { it > 0 }),
            getActiveNonInteractiveCapabilities()
        )
    }

    override suspend fun validateFlow(flowName: String?): List<FlowValidationDto> {
        val activeCaps = getActiveNonInteractiveCapabilities()
        val targets = if (flowName != null) listOf(requireFlow(flowName)) else flowRepository.flows.value
        return targets.map { flow ->
            val broken = flow.isBroken(activeCaps)
            val issues = if (broken) listOf("Flow contains broken, missing, or unready nodes.") else emptyList()
            FlowValidationDto(
                flowName = flow.name,
                isValid = !broken,
                isBroken = broken,
                issues = issues
            )
        }
    }

    override suspend fun healBrokenNodes(flowName: String): Int {
        requireFlow(flowName)
        return try {
            flowRepository.refreshBrokenNodes(flowName)
        } catch (e: FlowReadOnlyViolationException) {
            throw ToolkitException(ToolkitErrorCode.LOCKED, e.message ?: "Flow '$flowName' is locked.", cause = e)
        }
    }

    override suspend fun migrateFlowsForPlugin(pluginId: String) {
        flowRepository.triggerMigrationsForUpdatedPlugin(pluginId)
    }

    override suspend fun exportFlow(flowName: String, asZipBase64: Boolean, includeSubflows: Boolean): FlowExportDto {
        return if (asZipBase64) {
            val b64 = flowTransferService.exportFlowToBase64(flowName, includeSubflows).getOrElse {
                throw ToolkitException.fromThrowable(it)
            }
            FlowExportDto(flowName = flowName, format = "zip-base64", contentBase64 = b64)
        } else {
            val rawJson = flowTransferService.exportFlowToJson(flowName).getOrElse {
                throw ToolkitException.fromThrowable(it)
            }
            FlowExportDto(flowName = flowName, format = "json", jsonContent = rawJson)
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    override suspend fun importFlow(request: FlowImportRequest): FlowImportResultDto {
        val flows = when {
            !request.contentBase64.isNullOrBlank() -> {
                val bytes = runCatching { Base64.decode(request.contentBase64.trim()) }.getOrElse {
                    throw ToolkitException(ToolkitErrorCode.INVALID_PARAMS, "Invalid Base64 content: ${it.message}", cause = it)
                }
                flowTransferService.parseFlowsFromBytes(bytes, request.fileName)
            }
            !request.jsonContent.isNullOrBlank() -> {
                flowTransferService.parseFlowsFromBytes(request.jsonContent.encodeToByteArray(), request.fileName)
            }
            else -> throw ToolkitException(ToolkitErrorCode.INVALID_PARAMS, "Either contentBase64 or jsonContent must be provided.")
        }
        val result = flowTransferService.importFlows(flows, request.conflictPolicy).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return FlowImportResultDto(
            importedNames = result.importedNames,
            skippedNames = result.skippedNames,
            renamedMap = result.renamedMap
        )
    }

    override suspend fun getFlowDefaults(flowName: String): Map<String, JsonElement> = requireFlow(flowName).defaultValues

    override suspend fun setFlowDefaults(flowName: String, parameters: Map<String, String>): Map<String, JsonElement> {
        val flow = requireFlow(flowName)
        val resolved = flowExecutionService.resolveParameterKeys(flow, parameters).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        val updated = flowExecutionService.saveFlowDefaults(flow, resolved).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return updated.defaultValues
    }

    override suspend fun clearFlowDefaults(flowName: String) {
        val flow = requireFlow(flowName)
        flowExecutionService.clearFlowDefaults(flow).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
    }

    // ── Jobs ─────────────────────────────────────────────────────────

    override suspend fun listJobs(statusFilter: String?, typeFilter: String?): List<JobSummaryDto> {
        val all = (jobManager.jobs.value + jobManager.endedJobs.value).distinctBy { it.id }
        val normalizedStatus = statusFilter?.trim()?.lowercase()
        val normalizedType = typeFilter?.trim()?.lowercase()

        return all
            .filter { job ->
                val matchesStatus = when (normalizedStatus) {
                    null, "", "all" -> true
                    "active" -> job.status == JobStatus.Running || job.status == JobStatus.Queued || job.status == JobStatus.PauseRequested || job.status == JobStatus.Paused
                    "running" -> job.status == JobStatus.Running || job.status == JobStatus.PauseRequested
                    "queued" -> job.status == JobStatus.Queued
                    "paused" -> job.status == JobStatus.Paused
                    "ended" -> job.status == JobStatus.Completed || job.status == JobStatus.Failed || job.status == JobStatus.Cancelled
                    else -> job.status.name.equals(normalizedStatus, ignoreCase = true)
                }
                val matchesType = when (normalizedType) {
                    null, "", "all" -> true
                    "install" -> job.type == JobType.PluginInstallation
                    else -> job.type.name.equals(normalizedType, ignoreCase = true)
                }
                matchesStatus && matchesType
            }
            .map { toJobSummary(it) }
    }

    override suspend fun getJob(jobId: String): JobDetailDto = toJobDetail(requireJob(jobId))

    override suspend fun getJobLogs(jobId: String, tail: Int?, level: String?): JobLogsDto {
        requireJob(jobId)
        val raw = jobManager.jobLogs.value[jobId] ?: emptyList()
        val levelFiltered = if (!level.isNullOrBlank()) {
            raw.filter { it.contains("[$level]", ignoreCase = true) }
        } else {
            raw
        }
        val finalLines = if (tail != null && tail > 0) levelFiltered.takeLast(tail) else levelFiltered
        return JobLogsDto(jobId = jobId, lines = finalLines)
    }

    override suspend fun getJobMetrics(jobId: String): JobMetricsDto {
        val job = requireJob(jobId)
        return JobMetricsDto(jobId = jobId, metrics = job.executionMetrics)
    }

    override suspend fun getJobReport(jobId: String): String {
        val job = requireJob(jobId)
        val logs = jobManager.jobLogs.value[jobId] ?: emptyList()
        return JobReportFormatter.buildJobExportReport(job = job, logs = logs)
    }

    override fun watchJob(jobId: String, includeExistingLogs: Boolean): Flow<JobStreamEvent> = channelFlow {
        val initialJob = findJob(jobId)
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Job '$jobId' not found.")

        var sentLogCount = if (includeExistingLogs) {
            0
        } else {
            jobManager.jobLogs.value[jobId]?.size ?: 0
        }
        var lastStatus: JobStatus? = null

        val isTerminal: (JobStatus) -> Boolean = {
            it == JobStatus.Completed || it == JobStatus.Failed || it == JobStatus.Cancelled
        }

        if (isTerminal(initialJob.status)) {
            if (includeExistingLogs) {
                (jobManager.jobLogs.value[jobId] ?: emptyList()).forEach { line ->
                    send(JobStreamEvent.LogAppended(jobId, line))
                }
            }
            send(JobStreamEvent.StatusChanged(jobId, initialJob.status, initialJob.errorMessage))
            send(JobStreamEvent.Finished(jobId, toJobDetail(initialJob)))
            return@channelFlow
        }

        val logJob = launch {
            jobManager.jobLogs.collect { map ->
                val lines = map[jobId] ?: return@collect
                if (lines.size > sentLogCount) {
                    val newLines = lines.subList(sentLogCount, lines.size)
                    sentLogCount = lines.size
                    newLines.forEach { line ->
                        send(JobStreamEvent.LogAppended(jobId, line))
                    }
                }
            }
        }

        val progressJob = launch {
            jobManager.jobProgress.collect { map ->
                val prog = map[jobId] ?: return@collect
                send(JobStreamEvent.ProgressUpdated(jobId, prog))
            }
        }

        val statusJob = launch {
            jobManager.jobs.collect { list ->
                val current = list.find { it.id == jobId }
                if (current != null && current.status != lastStatus) {
                    lastStatus = current.status
                    send(JobStreamEvent.StatusChanged(jobId, current.status, current.errorMessage))
                    if (isTerminal(current.status)) {
                        send(JobStreamEvent.Finished(jobId, toJobDetail(current)))
                        close()
                    }
                }
            }
        }

        val endedJob = launch {
            jobManager.endedJobs.collect { list ->
                val finished = list.find { it.id == jobId } ?: return@collect
                // Flush any remaining logs before emitting Finished
                val lines = jobManager.jobLogs.value[jobId] ?: emptyList()
                if (lines.size > sentLogCount) {
                    lines.subList(sentLogCount, lines.size).forEach { line ->
                        send(JobStreamEvent.LogAppended(jobId, line))
                    }
                    sentLogCount = lines.size
                }
                if (finished.status != lastStatus) {
                    lastStatus = finished.status
                    send(JobStreamEvent.StatusChanged(jobId, finished.status, finished.errorMessage))
                }
                send(JobStreamEvent.Finished(jobId, toJobDetail(finished)))
                close()
            }
        }

        awaitClose {
            logJob.cancel()
            progressJob.cancel()
            statusJob.cancel()
            endedJob.cancel()
        }
    }

    override suspend fun cancelJob(jobId: String, force: Boolean) {
        requireJob(jobId)
        jobManager.cancelJob(jobId, force = force)
    }

    override suspend fun pauseJob(jobId: String) {
        requireJob(jobId)
        jobManager.pauseJob(jobId)
    }

    override suspend fun resumeJob(jobId: String) {
        requireJob(jobId)
        jobManager.resumeJob(jobId)
    }

    override suspend fun restartJob(jobId: String): JobDetailDto {
        val newId = jobManager.restartJob(jobId)
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Job '$jobId' not found.")
        return getJob(newId)
    }

    override suspend fun reorderJob(jobId: String, targetIndex: Int) {
        val jobs = jobManager.jobs.value
        val fromIndex = jobs.indexOfFirst { it.id == jobId }
        if (fromIndex == -1) {
            throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Active job '$jobId' not found in queue.")
        }
        val clamped = targetIndex.coerceIn(0, (jobs.size - 1).coerceAtLeast(0))
        jobManager.reorderQueue(fromIndex, clamped)
    }

    override suspend fun clearEndedJob(jobId: String) {
        jobManager.clearEndedJob(jobId)
    }

    override suspend fun clearAllEndedJobs() {
        jobManager.clearAllEndedJobs()
    }

    override suspend fun getJobHistory(limit: Int?): JobHistoryDto {
        val entries = jobManager.history.value
        val sliced = if (limit != null && limit > 0) entries.take(limit) else entries
        return JobHistoryDto(entries = sliced)
    }

    override suspend fun cleanOrphanSandboxes(): Int {
        val activeIds = jobManager.activeJobIds.value
        val before = countOrphanSandboxes(activeIds)
        sandboxCleanupManager.cleanOrphanSandboxes(scratchDiskManager, activeIds)
        scratchDiskManager.cleanOrphanSandboxes(activeIds)
        val after = countOrphanSandboxes(activeIds)
        return (before - after).coerceAtLeast(0)
    }

    // ── Repositories ─────────────────────────────────────────────────

    override suspend fun listRepos(typeFilter: String?): List<RepoSummaryDto> {
        val filter = typeFilter?.trim()?.lowercase()
        return repoManager.repositories.value
            .filter { repo ->
                when (filter) {
                    null, "", "all" -> true
                    "remote" -> repo.isRemote
                    "local" -> repo.isLocal
                    else -> true
                }
            }
            .map { toRepoSummary(it) }
    }

    override suspend fun addRepo(urlOrPath: String): RepoSummaryDto {
        when (val result = repoManager.addRepository(urlOrPath)) {
            is AddRepoResult.Success -> {
                settingsRepository.flush()
                val added = repoManager.repositories.value.find { it.url == urlOrPath.trim() }
                    ?: repoManager.repositories.value.last()
                return toRepoSummary(added)
            }
            is AddRepoResult.AlreadyAdded -> throw ToolkitException(ToolkitErrorCode.CONFLICT, "Repository '$urlOrPath' is already added.")
            is AddRepoResult.Error -> throw ToolkitException(ToolkitErrorCode.INVALID_PARAMS, result.message)
        }
    }

    override suspend fun removeRepo(urlOrName: String) {
        val target = resolveRepo(urlOrName)
        repoManager.removeRepository(target.url)
        settingsRepository.flush()
    }

    override suspend fun validateRepo(urlOrPath: String): RepoValidationDto {
        return when (val result = repoManager.validateRepository(urlOrPath)) {
            is RepoValidationResult.Valid -> RepoValidationDto(
                valid = true,
                name = result.name,
                pluginCount = result.pluginCount,
                flowCount = result.flowCount,
                isLocal = result.isLocal
            )
            is RepoValidationResult.Invalid -> RepoValidationDto(
                valid = false,
                error = result.reason
            )
            else -> RepoValidationDto(valid = false, error = "Validation did not complete.")
        }
    }

    override suspend fun refreshRepo(urlOrName: String) {
        val target = resolveRepo(urlOrName)
        repoManager.refreshRepository(target.url)
    }

    override suspend fun refreshAllRepos() {
        repoManager.refreshAll()
    }

    override suspend fun listRemotePlugins(repoUrl: String?, search: String?, filter: String?): List<RemotePluginDto> {
        val installedByPkg = pluginManager.installedPlugins.value.associateBy { it.pkg }
        val query = search?.trim()?.takeIf { it.isNotEmpty() }
        val mode = filter?.trim()?.lowercase()
        val entries = if (!repoUrl.isNullOrBlank()) {
            repoManager.plugins.value[repoUrl].orEmpty()
        } else {
            repoManager.plugins.value.values.flatten()
        }
        return entries
            .map { plugin ->
                val installed = installedByPkg[plugin.pkg]
                val hasUpdate = installed != null && VersionUtils.compare(plugin.version, installed.version) > 0
                val (compatible, compError) = PluginCompatibilityUtils.checkCompatibility(plugin)
                RemotePluginDto(
                    pkg = plugin.pkg,
                    name = plugin.name,
                    version = plugin.version,
                    description = plugin.description,
                    repoUrl = plugin.repoUrl,
                    isInstalled = installed != null,
                    installedVersion = installed?.version,
                    hasUpdate = hasUpdate,
                    isCompatible = compatible,
                    compatibilityError = compError,
                    isSignatureValid = plugin.isSignatureValid
                )
            }
            .filter { dto ->
                val matchesSearch = query == null ||
                    dto.name.contains(query, ignoreCase = true) ||
                    dto.pkg.contains(query, ignoreCase = true) ||
                    (dto.description?.contains(query, ignoreCase = true) == true)
                val matchesFilter = when (mode) {
                    null, "", "all" -> true
                    "installed" -> dto.isInstalled
                    "updates" -> dto.hasUpdate
                    "not-installed" -> !dto.isInstalled
                    "incompatible" -> !dto.isCompatible
                    else -> true
                }
                matchesSearch && matchesFilter
            }
    }

    override suspend fun listRemoteFlows(repoUrl: String?, search: String?, filter: String?): List<RemoteFlowDto> {
        val installedByName = flowRepository.flows.value.associateBy { it.name }
        val query = search?.trim()?.takeIf { it.isNotEmpty() }
        val mode = filter?.trim()?.lowercase()
        val entries = if (!repoUrl.isNullOrBlank()) {
            repoManager.flows.value[repoUrl].orEmpty()
        } else {
            repoManager.flows.value.values.flatten()
        }
        return entries
            .map { flow ->
                val installed = installedByName[flow.name]
                val hasUpdate = installed != null && VersionUtils.compare(flow.version, installed.version) > 0
                val (compatible, compError) = PluginCompatibilityUtils.checkCompatibility(flow)
                RemoteFlowDto(
                    name = flow.name,
                    fileName = flow.fileName,
                    version = flow.version,
                    description = flow.description,
                    repoUrl = flow.repoUrl,
                    isInstalled = installed != null,
                    installedVersion = installed?.version,
                    hasUpdate = hasUpdate,
                    isCompatible = compatible,
                    compatibilityError = compError
                )
            }
            .filter { dto ->
                val matchesSearch = query == null ||
                    dto.name.contains(query, ignoreCase = true) ||
                    dto.fileName.contains(query, ignoreCase = true) ||
                    (dto.description?.contains(query, ignoreCase = true) == true)
                val matchesFilter = when (mode) {
                    null, "", "all" -> true
                    "installed" -> dto.isInstalled
                    "not-installed" -> !dto.isInstalled
                    "incompatible" -> !dto.isCompatible
                    else -> true
                }
                matchesSearch && matchesFilter
            }
    }

    override suspend fun listRepoConflicts(): List<PackageConflictDto> {
        val conflicts = repoInstallService.detectPackageConflicts(repoManager.plugins.value, repoManager.repositories.value)
        val overrides = settingsRepository.settings.value.extensions.packageSourceOverrides
        return conflicts.map { (pkg, repos) ->
            PackageConflictDto(
                pkg = pkg,
                selectedRepoUrl = overrides[pkg],
                repositories = repos.map { toRepoSummary(it) }
            )
        }
    }

    override suspend fun setPackageSourceOverride(pkg: String, repoUrl: String) {
        repoManager.setPackageSourceOverride(pkg, repoUrl)
        settingsRepository.flush()
    }

    override suspend fun installRemoteFlow(
        flowName: String,
        repoUrl: String?,
        conflictPolicy: FlowConflictPolicy
    ): FlowImportResultDto {
        val candidates = if (!repoUrl.isNullOrBlank()) {
            repoManager.flows.value[repoUrl].orEmpty()
        } else {
            repoManager.flows.value.values.flatten()
        }
        val target = candidates.find { it.name == flowName }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Remote flow '$flowName' not found in configured repositories.")
        val installed = repoInstallService.installRemoteFlow(target, conflictPolicy).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        return FlowImportResultDto(
            importedNames = installed.map { it.name },
            skippedNames = emptyList(),
            renamedMap = emptyMap()
        )
    }

    // ── Interactive & GUI Bridge ─────────────────────────────────────

    override suspend fun listInteractiveTools(pluginId: String?): List<InteractiveToolDto> {
        return repoInstallService.discoverInteractiveTools()
            .filter { pluginId == null || it.pluginId == pluginId }
            .map {
                InteractiveToolDto(
                    pluginId = it.pluginId,
                    pluginName = it.pluginName,
                    capabilityName = it.capability.name,
                    description = it.capability.description
                )
            }
    }

    override suspend fun launchInteractiveTool(
        pluginId: String,
        capabilityName: String?,
        initialParameters: Map<String, JsonElement>
    ): Boolean {
        if (!guiBridge.isGuiAvailable) {
            throw ToolkitException(
                ToolkitErrorCode.GUI_UNAVAILABLE,
                "Desktop GUI is not running. Start PluginToolkit Desktop App to open interactive tools."
            )
        }
        return guiBridge.launchInteractiveTool(pluginId, capabilityName, initialParameters)
    }

    override suspend fun focusGui(): Boolean {
        if (!guiBridge.isGuiAvailable) {
            throw ToolkitException(ToolkitErrorCode.GUI_UNAVAILABLE, "Desktop GUI is not running.")
        }
        return guiBridge.focusWindow()
    }

    override suspend fun navigateGui(target: GuiNavigationTarget): Boolean {
        if (!guiBridge.isGuiAvailable) {
            throw ToolkitException(ToolkitErrorCode.GUI_UNAVAILABLE, "Desktop GUI is not running.")
        }
        return guiBridge.navigate(target)
    }

    // ── Settings / Config ────────────────────────────────────────────

    override suspend fun listSettings(section: String?): List<SettingDescriptor> =
        SettingsPathAccessor.listAll(settingsRepository.settings.value, section)

    override suspend fun getSetting(path: String): SettingDescriptor =
        SettingsPathAccessor.get(settingsRepository.settings.value, path).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }

    override suspend fun setSetting(path: String, rawValue: String): SettingDescriptor {
        val next = SettingsPathAccessor.set(settingsRepository.settings.value, path, rawValue).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        settingsRepository.updateSettings { next }
        if (!systemConfig.isPortable &&
            (path.equals("general.launchAtStartup", ignoreCase = true) ||
                path.equals("general.launchMinimizedAtStartup", ignoreCase = true))
        ) {
            StartupManager.setLaunchAtStartup(next.general.launchAtStartup, next.general.launchMinimizedAtStartup)
        }
        settingsRepository.flush()
        return SettingsPathAccessor.get(next, path).getOrThrow()
    }

    override suspend fun resetSettings(path: String?): List<SettingDescriptor> {
        val next = SettingsPathAccessor.reset(settingsRepository.settings.value, path).getOrElse {
            throw ToolkitException.fromThrowable(it)
        }
        settingsRepository.updateSettings { next }
        settingsRepository.flush()
        return SettingsPathAccessor.listAll(next, section = null)
    }

    override suspend fun getFileAccessConfig(): FileAccessConfigDto {
        val ext = settingsRepository.settings.value.extensions
        return FileAccessConfigDto(
            mode = ext.fileAccessMode,
            blacklistedDirectories = ext.blacklistedDirectories,
            allowedDirectories = ext.allowedDirectories
        )
    }

    override suspend fun setFileAccessConfig(config: FileAccessConfigDto): FileAccessConfigDto {
        settingsRepository.updateSettings { current ->
            current.copy(
                extensions = current.extensions.copy(
                    fileAccessMode = config.mode,
                    blacklistedDirectories = config.blacklistedDirectories.distinct(),
                    allowedDirectories = config.allowedDirectories.distinct()
                )
            )
        }
        settingsRepository.flush()
        return getFileAccessConfig()
    }

    override suspend fun listScratchDisks(): List<ScratchDiskStatusDto> =
        settingsRepository.settings.value.general.sortedScratchDisks().map { toScratchDiskStatus(it) }

    override suspend fun setScratchDisks(disks: List<ScratchDiskConfig>): List<ScratchDiskStatusDto> {
        settingsRepository.updateSettings { current ->
            current.copy(general = current.general.copy(scratchDisks = disks))
        }
        settingsRepository.flush()
        return listScratchDisks()
    }

    override suspend fun testScratchDisks(): List<ScratchDiskStatusDto> = listScratchDisks()

    override suspend fun getStartupConfig(): StartupConfigDto {
        val gen = settingsRepository.settings.value.general
        return StartupConfigDto(
            enabled = if (systemConfig.isPortable) false else StartupManager.isLaunchAtStartupEnabled(),
            minimized = gen.launchMinimizedAtStartup,
            supported = !systemConfig.isPortable
        )
    }

    override suspend fun setStartupConfig(enabled: Boolean, minimized: Boolean): StartupConfigDto {
        if (systemConfig.isPortable) {
            throw ToolkitException(ToolkitErrorCode.UNSUPPORTED, "Launch-at-startup is disabled in portable mode.")
        }
        StartupManager.setLaunchAtStartup(enabled, minimized)
        settingsRepository.updateSettings { current ->
            current.copy(general = current.general.copy(launchAtStartup = enabled, launchMinimizedAtStartup = minimized))
        }
        settingsRepository.flush()
        return getStartupConfig()
    }

    // ── Dev Utilities ────────────────────────────────────────────────

    override suspend fun generateKeyPair(): KeyPairDto {
        val (priv, pub) = KeyGenerator.generateKeyPair()
        return KeyPairDto(privateKeyBase64 = priv, publicKeyBase64 = pub)
    }

    override suspend fun verifyJar(jarPath: String, publicKeyBase64: String): JarVerifyResultDto {
        if (!FileUtils.exists(jarPath)) {
            throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "JAR file '$jarPath' not found.")
        }
        val valid = PluginSecurity.verify(jarPath, publicKeyBase64.trim())
        return JarVerifyResultDto(jarPath = jarPath, valid = valid)
    }

    // ── Helpers ──────────────────────────────────────────────────────

    private fun requireInstalledPlugin(pkg: String): InstalledPlugin =
        pluginManager.installedPlugins.value.find { it.pkg == pkg }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Plugin '$pkg' is not installed.")

    private fun requireFlow(flowName: String): FlowModel =
        flowRepository.flows.value.find { it.name == flowName }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Flow '$flowName' not found.")

    private fun findJob(jobId: String): BackgroundJob? =
        jobManager.jobs.value.find { it.id == jobId } ?: jobManager.endedJobs.value.find { it.id == jobId }

    private fun requireJob(jobId: String): BackgroundJob =
        findJob(jobId) ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Job '$jobId' not found.")

    private fun resolveRepo(urlOrName: String): ExtensionRepo {
        val repos = repoManager.repositories.value
        return repos.find { it.url == urlOrName || it.name.equals(urlOrName, ignoreCase = true) }
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Repository '$urlOrName' not found.")
    }

    private fun getActiveNonInteractiveCapabilities(): Set<String> =
        PluginLoader.getPlugins()
            .mapNotNull { it.getManifest().getOrNull() }
            .flatMap { it.capabilities }
            .filter { !it.isInteractive && it.context != CapabilityContext.INTERACTIVE_ONLY }
            .map { it.name }
            .toSet()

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

    private fun toFlowSummary(flow: FlowModel, activeCapabilities: Set<String>): FlowSummaryDto =
        FlowSummaryDto(
            name = flow.name,
            version = flow.version,
            description = flow.description,
            nodeCount = flow.nodes.size,
            connectionCount = flow.connections.size,
            isBroken = flow.isBroken(activeCapabilities),
            isLocked = flowRepository.isFlowLocked(flow.name),
            isRunning = flowRepository.isFlowRunning(flow.name),
            isPaused = flowRepository.isFlowPaused(flow.name),
            maxConcurrentExecutions = flow.maxConcurrentExecutions
        )

    private fun toJobSummary(job: BackgroundJob): JobSummaryDto {
        val progress = jobManager.jobProgress.value[job.id]
        return JobSummaryDto(
            id = job.id,
            name = job.name,
            type = job.type,
            status = job.status,
            pluginId = job.pluginId,
            capabilityName = job.capabilityName,
            enqueuedAt = job.enqueuedAt.toString(),
            startedAt = job.startedAt?.toString(),
            completedAt = job.completedAt?.toString(),
            progress = progress?.mainProgress ?: if (job.status == JobStatus.Completed) 1f else 0f,
            progressMessage = progress?.mainMessage,
            isPausable = job.isPausable,
            isCancellable = job.isCancellable,
            hasResumeState = job.resumeState != null,
            errorMessage = job.errorMessage
        )
    }

    private fun toJobDetail(job: BackgroundJob): JobDetailDto = JobDetailDto(
        summary = toJobSummary(job),
        parameters = job.parameters,
        result = job.result,
        progress = jobManager.jobProgress.value[job.id],
        executionMetrics = job.executionMetrics
    )

    private fun toRepoSummary(repo: ExtensionRepo): RepoSummaryDto = RepoSummaryDto(
        name = repo.name,
        url = repo.url,
        isLocal = repo.isLocal,
        schemaVersion = repo.schemaVersion,
        pluginCount = repoManager.plugins.value[repo.url]?.size ?: 0,
        flowCount = repoManager.flows.value[repo.url]?.size ?: 0,
        signed = !repo.signPublicKey.isNullOrBlank()
    )

    private fun toScratchDiskStatus(disk: ScratchDiskConfig): ScratchDiskStatusDto {
        val usable = if (disk.enabled) scratchDiskManager.isDiskUsable(disk.path) else false
        return ScratchDiskStatusDto(
            id = disk.id,
            path = disk.path,
            priority = disk.priority,
            enabled = disk.enabled,
            usable = usable,
            freeSpaceBytes = null
        )
    }

    private fun measureDirectory(root: Path): Pair<Int, Long> {
        if (!SystemFileSystem.exists(root)) return 0 to 0L
        var count = 0
        var total = 0L
        val queue = ArrayDeque<Path>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val meta = SystemFileSystem.metadataOrNull(current) ?: continue
            if (meta.isDirectory) {
                runCatching { SystemFileSystem.list(current) }.getOrNull()?.forEach { queue.add(it) }
            } else {
                count++
                total += meta.size
            }
        }
        return count to total
    }

    private fun countOrphanSandboxes(activeIds: Set<String>): Int {
        var count = 0
        for (root in scratchDiskManager.getAllCandidateRoots()) {
            val jobsDir = Path("$root/${ScratchDiskManager.JOBS_SUBDIR}")
            if (!SystemFileSystem.exists(jobsDir)) continue
            runCatching { SystemFileSystem.list(jobsDir) }.getOrNull()?.forEach { entry ->
                val meta = SystemFileSystem.metadataOrNull(entry)
                if (meta?.isDirectory == true && entry.name !in activeIds) {
                    count++
                }
            }
        }
        return count
    }
}
