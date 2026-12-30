package org.wip.plugintoolkit.control.local

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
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
import org.wip.plugintoolkit.control.model.TimeEstimateDto
import org.wip.plugintoolkit.control.model.UpdateCheckDto
import org.wip.plugintoolkit.control.model.UpdateInstallDto
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.core.update.AppUpdateOrchestrator
import org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy
import org.wip.plugintoolkit.features.flows.logic.FlowExecutionService
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.FlowTransferService
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.SandboxCleanupManager
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import org.wip.plugintoolkit.features.job.logic.TimeEstimationService
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.plugin.logic.CapabilityExecutionService
import org.wip.plugintoolkit.features.plugin.logic.PluginInstaller
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleCoordinator
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsService
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsSnapshot
import org.wip.plugintoolkit.features.repository.logic.RepoInstallService
import org.wip.plugintoolkit.features.repository.logic.RepoManager
import org.wip.plugintoolkit.features.settings.logic.SettingDescriptor
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.ScratchDiskConfig

/**
 * In-process implementation of [ToolkitClient] delegating to focused internal domain control
 * handlers (`Plugin`, `Flow`, `Job`, `Repo`, `System`). Used by both the Desktop App's embedded
 * JSON-RPC server and standalone CLI/MCP executions.
 */
class InProcessToolkitClient(
    systemConfig: SystemConfig,
    settingsRepository: SettingsRepository,
    pluginManager: PluginManager,
    pluginRegistry: PluginRegistry,
    jobManager: JobManager,
    flowRepository: FlowRepository,
    repoManager: RepoManager,
    sandboxCleanupManager: SandboxCleanupManager,
    scratchDiskManager: ScratchDiskManager,
    capabilityExecutionService: CapabilityExecutionService,
    flowExecutionService: FlowExecutionService,
    flowTransferService: FlowTransferService,
    pluginSettingsService: PluginSettingsService,
    repoInstallService: RepoInstallService,
    updateOrchestrator: AppUpdateOrchestrator,
    guiBridge: GuiBridge = NoOpGuiBridge,
    ownerTypeProvider: () -> String = { "CLI" },
    pidProvider: () -> Long? = { null },
    pluginInstaller: PluginInstaller? = null,
    pluginLifecycleCoordinator: PluginLifecycleCoordinator? = null,
    timeEstimationService: TimeEstimationService? = null,
    timingHistoryRepository: TimingHistoryRepository? = null
) : ToolkitClient {

    private val jobHandler = JobControlHandler(
        jobManager = jobManager,
        sandboxCleanupManager = sandboxCleanupManager,
        scratchDiskManager = scratchDiskManager,
        timingHistoryRepository = timingHistoryRepository
    )

    private val pluginHandler = PluginControlHandler(
        settingsRepository = settingsRepository,
        pluginManager = pluginManager,
        pluginRegistry = pluginRegistry,
        jobManager = jobManager,
        flowRepository = flowRepository,
        repoManager = repoManager,
        capabilityExecutionService = capabilityExecutionService,
        pluginSettingsService = pluginSettingsService,
        repoInstallService = repoInstallService,
        jobHandler = jobHandler,
        pluginInstaller = pluginInstaller,
        pluginLifecycleCoordinator = pluginLifecycleCoordinator,
        timeEstimationService = timeEstimationService
    )

    private val flowHandler = FlowControlHandler(
        flowRepository = flowRepository,
        flowExecutionService = flowExecutionService,
        flowTransferService = flowTransferService,
        jobHandler = jobHandler,
        timeEstimationService = timeEstimationService
    )

    private val repoHandler = RepoControlHandler(
        settingsRepository = settingsRepository,
        pluginManager = pluginManager,
        flowRepository = flowRepository,
        repoManager = repoManager,
        repoInstallService = repoInstallService
    )

    private val systemHandler = SystemControlHandler(
        systemConfig = systemConfig,
        settingsRepository = settingsRepository,
        pluginManager = pluginManager,
        jobManager = jobManager,
        flowRepository = flowRepository,
        repoManager = repoManager,
        scratchDiskManager = scratchDiskManager,
        repoInstallService = repoInstallService,
        updateOrchestrator = updateOrchestrator,
        guiBridge = guiBridge,
        ownerTypeProvider = ownerTypeProvider,
        pidProvider = pidProvider,
        activeCapabilitiesProvider = flowHandler::getActiveNonInteractiveCapabilities
    )

    // ── System & Updates ─────────────────────────────────────────────

    override suspend fun getSystemStatus(): SystemStatusDto = systemHandler.getSystemStatus()

    override suspend fun getSystemPaths(): SystemPathsDto = systemHandler.getSystemPaths()

    override suspend fun listLogFiles(): List<LogFileEntryDto> = systemHandler.listLogFiles()

    override suspend fun tailLogs(lines: Int, fileName: String?): LogTailDto =
        systemHandler.tailLogs(lines = lines, fileName = fileName)

    override suspend fun getCacheStatus(): CacheStatusDto = systemHandler.getCacheStatus()

    override suspend fun cleanCache(): CacheStatusDto = systemHandler.cleanCache()

    override suspend fun runDoctor(): DoctorReportDto = systemHandler.runDoctor()

    override suspend fun checkForUpdates(): UpdateCheckDto = systemHandler.checkForUpdates()

    override suspend fun installUpdate(forceStopJobs: Boolean): UpdateInstallDto =
        systemHandler.installUpdate(forceStopJobs = forceStopJobs)

    // ── Plugins ──────────────────────────────────────────────────────

    override suspend fun listPlugins(
        enabledOnly: Boolean?,
        loadedOnly: Boolean,
        brokenOnly: Boolean,
        updatesOnly: Boolean,
        search: String?
    ): List<PluginSummaryDto> = pluginHandler.listPlugins(
        enabledOnly = enabledOnly,
        loadedOnly = loadedOnly,
        brokenOnly = brokenOnly,
        updatesOnly = updatesOnly,
        search = search
    )

    override suspend fun getPluginInfo(pkg: String, includeManifest: Boolean): PluginDetailDto =
        pluginHandler.getPluginInfo(pkg = pkg, includeManifest = includeManifest)

    override suspend fun getPluginManifest(pkg: String): PluginManifest =
        pluginHandler.getPluginManifest(pkg = pkg)

    override suspend fun installLocalPlugin(filePath: String, targetFolder: String?): PluginSummaryDto =
        pluginHandler.installLocalPlugin(filePath = filePath, targetFolder = targetFolder)

    override suspend fun installRemotePlugin(pkg: String, repoUrl: String?, targetFolder: String?): JobDetailDto =
        pluginHandler.installRemotePlugin(pkg = pkg, repoUrl = repoUrl, targetFolder = targetFolder)

    override suspend fun uninstallPlugin(pkg: String) = pluginHandler.uninstallPlugin(pkg = pkg)

    override suspend fun updatePlugin(pkg: String, localJarPath: String?, switchRepoUrl: String?): PluginSummaryDto =
        pluginHandler.updatePlugin(pkg = pkg, localJarPath = localJarPath, switchRepoUrl = switchRepoUrl)

    override suspend fun setPluginEnabled(pkg: String, enabled: Boolean): PluginSummaryDto =
        pluginHandler.setPluginEnabled(pkg = pkg, enabled = enabled)

    override suspend fun loadPlugin(pkg: String): PluginSummaryDto = pluginHandler.loadPlugin(pkg = pkg)

    override suspend fun unloadPlugin(pkg: String): PluginSummaryDto = pluginHandler.unloadPlugin(pkg = pkg)

    override suspend fun reloadPlugin(pkg: String): PluginSummaryDto = pluginHandler.reloadPlugin(pkg = pkg)

    override suspend fun reloadAllPlugins(): List<PluginSummaryDto> = pluginHandler.reloadAllPlugins()

    override suspend fun validatePlugin(pkg: String): PluginSummaryDto = pluginHandler.validatePlugin(pkg = pkg)

    override suspend fun setupPlugin(pkg: String, rerun: Boolean): JobDetailDto? =
        pluginHandler.setupPlugin(pkg = pkg, rerun = rerun)

    override suspend fun rescanPlugins(): List<PluginSummaryDto> = pluginHandler.rescanPlugins()

    override suspend fun getPluginLocks(pkg: String?, refresh: Boolean): List<PluginLocksDto> =
        pluginHandler.getPluginLocks(pkg = pkg, refresh = refresh)

    override suspend fun getPluginChangelog(pkg: String): String? = pluginHandler.getPluginChangelog(pkg = pkg)

    override suspend fun listPluginActions(pkg: String): List<PluginActionDto> =
        pluginHandler.listPluginActions(pkg = pkg)

    override suspend fun runPluginAction(pkg: String, actionName: String, parameters: Map<String, JsonElement>) =
        pluginHandler.runPluginAction(pkg = pkg, actionName = actionName, parameters = parameters)

    override suspend fun listPluginFolders(): List<String> = pluginHandler.listPluginFolders()

    override suspend fun addPluginFolder(folderPath: String): List<String> =
        pluginHandler.addPluginFolder(folderPath = folderPath)

    override suspend fun removePluginFolder(folderPath: String): List<String> =
        pluginHandler.removePluginFolder(folderPath = folderPath)

    override suspend fun getPluginSettings(pkg: String, revealSecrets: Boolean): PluginSettingsSnapshot =
        pluginHandler.getPluginSettings(pkg = pkg, revealSecrets = revealSecrets)

    override suspend fun setPluginSetting(
        pkg: String,
        key: String,
        rawValue: String,
        resumeSetup: Boolean
    ): PluginSettingsMutationResultDto = pluginHandler.setPluginSetting(
        pkg = pkg,
        key = key,
        rawValue = rawValue,
        resumeSetup = resumeSetup
    )

    override suspend fun clearPluginSetting(pkg: String, key: String): PluginSettingsMutationResultDto =
        pluginHandler.clearPluginSetting(pkg = pkg, key = key)

    // ── Capabilities ─────────────────────────────────────────────────

    override suspend fun listCapabilities(
        pluginId: String?,
        context: CapabilityContext?,
        search: String?
    ): List<CapabilitySummaryDto> = pluginHandler.listCapabilities(
        pluginId = pluginId,
        context = context,
        search = search
    )

    override suspend fun getCapabilityInfo(pkg: String, capabilityName: String): CapabilityDetailDto =
        pluginHandler.getCapabilityInfo(pkg = pkg, capabilityName = capabilityName)

    override suspend fun getCapabilitySchema(pkg: String, capabilityName: String): JsonObject =
        pluginHandler.getCapabilitySchema(pkg = pkg, capabilityName = capabilityName)

    override suspend fun estimateCapability(
        pkg: String,
        capabilityName: String,
        parameters: Map<String, String>
    ): TimeEstimateDto = pluginHandler.estimateCapability(
        pkg = pkg,
        capabilityName = capabilityName,
        parameters = parameters
    )

    override suspend fun runCapability(request: CapabilityRunRequest): JobDetailDto =
        pluginHandler.runCapability(request = request)

    override suspend fun getCapabilityDefaults(pkg: String, capabilityName: String?): CapabilityDefaultsDto =
        pluginHandler.getCapabilityDefaults(pkg = pkg, capabilityName = capabilityName)

    override suspend fun setCapabilityDefaults(
        pkg: String,
        capabilityName: String,
        parameters: Map<String, String>
    ): CapabilityDefaultsDto = pluginHandler.setCapabilityDefaults(
        pkg = pkg,
        capabilityName = capabilityName,
        parameters = parameters
    )

    override suspend fun setGlobalCapabilityDefaults(pkg: String, defaults: Map<String, JsonElement>): CapabilityDefaultsDto =
        pluginHandler.setGlobalCapabilityDefaults(pkg = pkg, defaults = defaults)

    override suspend fun clearCapabilityDefaults(pkg: String, capabilityName: String, key: String?): CapabilityDefaultsDto =
        pluginHandler.clearCapabilityDefaults(pkg = pkg, capabilityName = capabilityName, key = key)

    override suspend fun setCapabilityMaxConcurrency(
        pkg: String,
        capabilityName: String,
        maxConcurrent: Int?
    ): CapabilityDefaultsDto = pluginHandler.setCapabilityMaxConcurrency(
        pkg = pkg,
        capabilityName = capabilityName,
        maxConcurrent = maxConcurrent
    )

    // ── Flows ────────────────────────────────────────────────────────

    override suspend fun listFlows(
        brokenOnly: Boolean,
        runningOnly: Boolean,
        pausedOnly: Boolean,
        search: String?
    ): List<FlowSummaryDto> = flowHandler.listFlows(
        brokenOnly = brokenOnly,
        runningOnly = runningOnly,
        pausedOnly = pausedOnly,
        search = search
    )

    override suspend fun getFlowInfo(flowName: String): FlowDetailDto = flowHandler.getFlowInfo(flowName = flowName)

    override suspend fun getFlowSchema(flowName: String): JsonObject = flowHandler.getFlowSchema(flowName = flowName)

    override suspend fun estimateFlow(flowName: String, parameters: Map<String, String>): TimeEstimateDto =
        flowHandler.estimateFlow(flowName = flowName, parameters = parameters)

    override suspend fun runFlow(request: FlowRunRequest): JobDetailDto = flowHandler.runFlow(request = request)

    override suspend fun restartFlow(request: FlowRunRequest): JobDetailDto = flowHandler.restartFlow(request = request)

    override suspend fun createFlow(name: String, version: String, description: String?): FlowSummaryDto =
        flowHandler.createFlow(name = name, version = version, description = description)

    override suspend fun renameFlow(oldName: String, newName: String): FlowSummaryDto =
        flowHandler.renameFlow(oldName = oldName, newName = newName)

    override suspend fun deleteFlow(flowName: String) = flowHandler.deleteFlow(flowName = flowName)

    override suspend fun updateFlowMetadata(flowName: String, version: String, description: String?): FlowSummaryDto =
        flowHandler.updateFlowMetadata(flowName = flowName, version = version, description = description)

    override suspend fun setFlowMaxConcurrency(flowName: String, maxConcurrent: Int?): FlowSummaryDto =
        flowHandler.setFlowMaxConcurrency(flowName = flowName, maxConcurrent = maxConcurrent)

    override suspend fun validateFlow(flowName: String?): List<FlowValidationDto> =
        flowHandler.validateFlow(flowName = flowName)

    override suspend fun healBrokenNodes(flowName: String): Int = flowHandler.healBrokenNodes(flowName = flowName)

    override suspend fun migrateFlowsForPlugin(pluginId: String) =
        flowHandler.migrateFlowsForPlugin(pluginId = pluginId)

    override suspend fun exportFlow(flowName: String, asZipBase64: Boolean, includeSubflows: Boolean): FlowExportDto =
        flowHandler.exportFlow(flowName = flowName, asZipBase64 = asZipBase64, includeSubflows = includeSubflows)

    override suspend fun importFlow(request: FlowImportRequest): FlowImportResultDto =
        flowHandler.importFlow(request = request)

    override suspend fun getFlowDefaults(flowName: String): Map<String, JsonElement> =
        flowHandler.getFlowDefaults(flowName = flowName)

    override suspend fun setFlowDefaults(flowName: String, parameters: Map<String, String>): Map<String, JsonElement> =
        flowHandler.setFlowDefaults(flowName = flowName, parameters = parameters)

    override suspend fun clearFlowDefaults(flowName: String) = flowHandler.clearFlowDefaults(flowName = flowName)

    // ── Jobs ─────────────────────────────────────────────────────────

    override suspend fun listJobs(statusFilter: String?, typeFilter: String?): List<JobSummaryDto> =
        jobHandler.listJobs(statusFilter = statusFilter, typeFilter = typeFilter)

    override suspend fun getJob(jobId: String): JobDetailDto = jobHandler.getJob(jobId = jobId)

    override suspend fun getJobLogs(jobId: String, tail: Int?, level: String?): JobLogsDto =
        jobHandler.getJobLogs(jobId = jobId, tail = tail, level = level)

    override suspend fun getJobMetrics(jobId: String): JobMetricsDto = jobHandler.getJobMetrics(jobId = jobId)

    override suspend fun getJobReport(jobId: String): String = jobHandler.getJobReport(jobId = jobId)

    override fun watchJob(jobId: String, includeExistingLogs: Boolean): Flow<JobStreamEvent> =
        jobHandler.watchJob(jobId = jobId, includeExistingLogs = includeExistingLogs)

    override suspend fun cancelJob(jobId: String, force: Boolean) =
        jobHandler.cancelJob(jobId = jobId, force = force)

    override suspend fun pauseJob(jobId: String) = jobHandler.pauseJob(jobId = jobId)

    override suspend fun resumeJob(jobId: String) = jobHandler.resumeJob(jobId = jobId)

    override suspend fun restartJob(jobId: String): JobDetailDto = jobHandler.restartJob(jobId = jobId)

    override suspend fun reorderJob(jobId: String, targetIndex: Int) =
        jobHandler.reorderJob(jobId = jobId, targetIndex = targetIndex)

    override suspend fun clearEndedJob(jobId: String) = jobHandler.clearEndedJob(jobId = jobId)

    override suspend fun clearAllEndedJobs() = jobHandler.clearAllEndedJobs()

    override suspend fun getJobHistory(limit: Int?): JobHistoryDto = jobHandler.getJobHistory(limit = limit)

    override suspend fun cleanOrphanSandboxes(): Int = jobHandler.cleanOrphanSandboxes()

    override suspend fun clearTimeEstimates() = jobHandler.clearTimeEstimates()

    // ── Repositories ─────────────────────────────────────────────────

    override suspend fun listRepos(typeFilter: String?): List<RepoSummaryDto> =
        repoHandler.listRepos(typeFilter = typeFilter)

    override suspend fun addRepo(urlOrPath: String): RepoSummaryDto = repoHandler.addRepo(urlOrPath = urlOrPath)

    override suspend fun removeRepo(urlOrName: String) = repoHandler.removeRepo(urlOrName = urlOrName)

    override suspend fun validateRepo(urlOrPath: String): RepoValidationDto =
        repoHandler.validateRepo(urlOrPath = urlOrPath)

    override suspend fun refreshRepo(urlOrName: String) = repoHandler.refreshRepo(urlOrName = urlOrName)

    override suspend fun refreshAllRepos() = repoHandler.refreshAllRepos()

    override suspend fun listRemotePlugins(repoUrl: String?, search: String?, filter: String?): List<RemotePluginDto> =
        repoHandler.listRemotePlugins(repoUrl = repoUrl, search = search, filter = filter)

    override suspend fun listRemoteFlows(repoUrl: String?, search: String?, filter: String?): List<RemoteFlowDto> =
        repoHandler.listRemoteFlows(repoUrl = repoUrl, search = search, filter = filter)

    override suspend fun listRepoConflicts(): List<PackageConflictDto> = repoHandler.listRepoConflicts()

    override suspend fun setPackageSourceOverride(pkg: String, repoUrl: String) =
        repoHandler.setPackageSourceOverride(pkg = pkg, repoUrl = repoUrl)

    override suspend fun installRemoteFlow(
        flowName: String,
        repoUrl: String?,
        conflictPolicy: FlowConflictPolicy
    ): FlowImportResultDto = repoHandler.installRemoteFlow(
        flowName = flowName,
        repoUrl = repoUrl,
        conflictPolicy = conflictPolicy
    )

    // ── Interactive & GUI Bridge ─────────────────────────────────────

    override suspend fun listInteractiveTools(pluginId: String?): List<InteractiveToolDto> =
        systemHandler.listInteractiveTools(pluginId = pluginId)

    override suspend fun launchInteractiveTool(
        pluginId: String,
        capabilityName: String?,
        initialParameters: Map<String, JsonElement>
    ): Boolean = systemHandler.launchInteractiveTool(
        pluginId = pluginId,
        capabilityName = capabilityName,
        initialParameters = initialParameters
    )

    override suspend fun focusGui(): Boolean = systemHandler.focusGui()

    override suspend fun navigateGui(target: GuiNavigationTarget): Boolean = systemHandler.navigateGui(target = target)

    // ── Settings / Config ────────────────────────────────────────────

    override suspend fun listSettings(section: String?): List<SettingDescriptor> =
        systemHandler.listSettings(section = section)

    override suspend fun getSetting(path: String): SettingDescriptor = systemHandler.getSetting(path = path)

    override suspend fun setSetting(path: String, rawValue: String): SettingDescriptor =
        systemHandler.setSetting(path = path, rawValue = rawValue)

    override suspend fun resetSettings(path: String?): List<SettingDescriptor> =
        systemHandler.resetSettings(path = path)

    override suspend fun getFileAccessConfig(): FileAccessConfigDto = systemHandler.getFileAccessConfig()

    override suspend fun setFileAccessConfig(config: FileAccessConfigDto): FileAccessConfigDto =
        systemHandler.setFileAccessConfig(config = config)

    override suspend fun listScratchDisks(): List<ScratchDiskStatusDto> = systemHandler.listScratchDisks()

    override suspend fun setScratchDisks(disks: List<ScratchDiskConfig>): List<ScratchDiskStatusDto> =
        systemHandler.setScratchDisks(disks = disks)

    override suspend fun testScratchDisks(): List<ScratchDiskStatusDto> = systemHandler.testScratchDisks()

    override suspend fun getStartupConfig(): StartupConfigDto = systemHandler.getStartupConfig()

    override suspend fun setStartupConfig(enabled: Boolean, minimized: Boolean): StartupConfigDto =
        systemHandler.setStartupConfig(enabled = enabled, minimized = minimized)

    // ── Dev Utilities ────────────────────────────────────────────────

    override suspend fun generateKeyPair(): KeyPairDto = systemHandler.generateKeyPair()

    override suspend fun verifyJar(jarPath: String, publicKeyBase64: String): JarVerifyResultDto =
        systemHandler.verifyJar(jarPath = jarPath, publicKeyBase64 = publicKeyBase64)
}
