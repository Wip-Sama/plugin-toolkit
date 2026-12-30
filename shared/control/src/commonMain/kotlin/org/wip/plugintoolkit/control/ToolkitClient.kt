package org.wip.plugintoolkit.control

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.api.PluginManifest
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
import org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsSnapshot
import org.wip.plugintoolkit.features.settings.logic.SettingDescriptor
import org.wip.plugintoolkit.features.settings.model.ScratchDiskConfig

/**
 * Unified, transport-agnostic controller API for PluginToolkit.
 *
 * Implemented both in-process ([org.wip.plugintoolkit.control.local.InProcessToolkitClient])
 * and over authenticated loopback JSON-RPC 2.0 ([org.wip.plugintoolkit.control.rpc.RemoteJsonRpcToolkitClient]).
 * Consumed by the CLI, future interactive TUI, and future MCP server.
 */
interface ToolkitClient : AutoCloseable {
    // ── System & Updates ─────────────────────────────────────────────
    suspend fun getSystemStatus(): SystemStatusDto
    suspend fun getSystemPaths(): SystemPathsDto
    suspend fun listLogFiles(): List<LogFileEntryDto>
    suspend fun tailLogs(lines: Int = 100, fileName: String? = null): LogTailDto
    suspend fun getCacheStatus(): CacheStatusDto
    suspend fun cleanCache(): CacheStatusDto
    suspend fun runDoctor(): DoctorReportDto
    suspend fun checkForUpdates(): UpdateCheckDto
    suspend fun installUpdate(forceStopJobs: Boolean = false): UpdateInstallDto

    // ── Plugins ──────────────────────────────────────────────────────
    suspend fun listPlugins(
        enabledOnly: Boolean? = null,
        loadedOnly: Boolean = false,
        brokenOnly: Boolean = false,
        updatesOnly: Boolean = false,
        search: String? = null
    ): List<PluginSummaryDto>

    suspend fun getPluginInfo(pkg: String, includeManifest: Boolean = false): PluginDetailDto
    suspend fun getPluginManifest(pkg: String): PluginManifest
    suspend fun installLocalPlugin(filePath: String, targetFolder: String? = null): PluginSummaryDto
    suspend fun installRemotePlugin(pkg: String, repoUrl: String? = null, targetFolder: String? = null): JobDetailDto
    suspend fun uninstallPlugin(pkg: String)
    suspend fun updatePlugin(pkg: String, localJarPath: String? = null, switchRepoUrl: String? = null): PluginSummaryDto
    suspend fun setPluginEnabled(pkg: String, enabled: Boolean): PluginSummaryDto
    suspend fun loadPlugin(pkg: String): PluginSummaryDto
    suspend fun unloadPlugin(pkg: String): PluginSummaryDto
    suspend fun reloadPlugin(pkg: String): PluginSummaryDto
    suspend fun reloadAllPlugins(): List<PluginSummaryDto>
    suspend fun validatePlugin(pkg: String): PluginSummaryDto
    suspend fun setupPlugin(pkg: String, rerun: Boolean = false): JobDetailDto?
    suspend fun rescanPlugins(): List<PluginSummaryDto>
    suspend fun getPluginLocks(pkg: String? = null, refresh: Boolean = false): List<PluginLocksDto>
    suspend fun getPluginChangelog(pkg: String): String?
    suspend fun listPluginActions(pkg: String): List<PluginActionDto>
    suspend fun runPluginAction(pkg: String, actionName: String, parameters: Map<String, JsonElement> = emptyMap())
    suspend fun listPluginFolders(): List<String>
    suspend fun addPluginFolder(folderPath: String): List<String>
    suspend fun removePluginFolder(folderPath: String): List<String>
    suspend fun getPluginSettings(pkg: String, revealSecrets: Boolean = false): PluginSettingsSnapshot
    suspend fun setPluginSetting(pkg: String, key: String, rawValue: String, resumeSetup: Boolean = true): PluginSettingsMutationResultDto
    suspend fun clearPluginSetting(pkg: String, key: String): PluginSettingsMutationResultDto

    // ── Capabilities ─────────────────────────────────────────────────
    suspend fun listCapabilities(
        pluginId: String? = null,
        context: CapabilityContext? = null,
        search: String? = null
    ): List<CapabilitySummaryDto>

    suspend fun getCapabilityInfo(pkg: String, capabilityName: String): CapabilityDetailDto
    suspend fun getCapabilitySchema(pkg: String, capabilityName: String): JsonObject
    suspend fun estimateCapability(
        pkg: String,
        capabilityName: String,
        parameters: Map<String, String> = emptyMap()
    ): TimeEstimateDto
    suspend fun runCapability(request: CapabilityRunRequest): JobDetailDto
    suspend fun getCapabilityDefaults(pkg: String, capabilityName: String? = null): CapabilityDefaultsDto
    suspend fun setCapabilityDefaults(pkg: String, capabilityName: String, parameters: Map<String, String>): CapabilityDefaultsDto
    suspend fun setGlobalCapabilityDefaults(pkg: String, defaults: Map<String, JsonElement>): CapabilityDefaultsDto
    suspend fun clearCapabilityDefaults(pkg: String, capabilityName: String, key: String? = null): CapabilityDefaultsDto
    suspend fun setCapabilityMaxConcurrency(pkg: String, capabilityName: String, maxConcurrent: Int?): CapabilityDefaultsDto

    // ── Flows ────────────────────────────────────────────────────────
    suspend fun listFlows(
        brokenOnly: Boolean = false,
        runningOnly: Boolean = false,
        pausedOnly: Boolean = false,
        search: String? = null
    ): List<FlowSummaryDto>

    suspend fun getFlowInfo(flowName: String): FlowDetailDto
    suspend fun getFlowSchema(flowName: String): JsonObject
    suspend fun estimateFlow(
        flowName: String,
        parameters: Map<String, String> = emptyMap()
    ): TimeEstimateDto
    suspend fun runFlow(request: FlowRunRequest): JobDetailDto
    suspend fun restartFlow(request: FlowRunRequest): JobDetailDto
    suspend fun createFlow(name: String, version: String = "1.0.0", description: String? = null): FlowSummaryDto
    suspend fun renameFlow(oldName: String, newName: String): FlowSummaryDto
    suspend fun deleteFlow(flowName: String)
    suspend fun updateFlowMetadata(flowName: String, version: String, description: String?): FlowSummaryDto
    suspend fun setFlowMaxConcurrency(flowName: String, maxConcurrent: Int?): FlowSummaryDto
    suspend fun validateFlow(flowName: String? = null): List<FlowValidationDto>
    suspend fun healBrokenNodes(flowName: String): Int
    suspend fun migrateFlowsForPlugin(pluginId: String)
    suspend fun exportFlow(flowName: String, asZipBase64: Boolean = true, includeSubflows: Boolean = true): FlowExportDto
    suspend fun importFlow(request: FlowImportRequest): FlowImportResultDto
    suspend fun getFlowDefaults(flowName: String): Map<String, JsonElement>
    suspend fun setFlowDefaults(flowName: String, parameters: Map<String, String>): Map<String, JsonElement>
    suspend fun clearFlowDefaults(flowName: String)

    // ── Jobs ─────────────────────────────────────────────────────────
    suspend fun listJobs(statusFilter: String? = null, typeFilter: String? = null): List<JobSummaryDto>
    suspend fun getJob(jobId: String): JobDetailDto
    suspend fun getJobLogs(jobId: String, tail: Int? = null, level: String? = null): JobLogsDto
    suspend fun getJobMetrics(jobId: String): JobMetricsDto
    suspend fun getJobReport(jobId: String): String
    fun watchJob(jobId: String, includeExistingLogs: Boolean = true): Flow<JobStreamEvent>
    suspend fun cancelJob(jobId: String, force: Boolean = false)
    suspend fun pauseJob(jobId: String)
    suspend fun resumeJob(jobId: String)
    suspend fun restartJob(jobId: String): JobDetailDto
    suspend fun reorderJob(jobId: String, targetIndex: Int)
    suspend fun clearEndedJob(jobId: String)
    suspend fun clearAllEndedJobs()
    suspend fun getJobHistory(limit: Int? = null): JobHistoryDto
    suspend fun cleanOrphanSandboxes(): Int
    suspend fun clearTimeEstimates()

    // ── Repositories ─────────────────────────────────────────────────
    suspend fun listRepos(typeFilter: String? = null): List<RepoSummaryDto>
    suspend fun addRepo(urlOrPath: String): RepoSummaryDto
    suspend fun removeRepo(urlOrName: String)
    suspend fun validateRepo(urlOrPath: String): RepoValidationDto
    suspend fun refreshRepo(urlOrName: String)
    suspend fun refreshAllRepos()
    suspend fun listRemotePlugins(repoUrl: String? = null, search: String? = null, filter: String? = null): List<RemotePluginDto>
    suspend fun listRemoteFlows(repoUrl: String? = null, search: String? = null, filter: String? = null): List<RemoteFlowDto>
    suspend fun listRepoConflicts(): List<PackageConflictDto>
    suspend fun setPackageSourceOverride(pkg: String, repoUrl: String)
    suspend fun installRemoteFlow(flowName: String, repoUrl: String? = null, conflictPolicy: FlowConflictPolicy = FlowConflictPolicy.KEEP_IMPORTED): FlowImportResultDto

    // ── Interactive & GUI Bridge ─────────────────────────────────────
    suspend fun listInteractiveTools(pluginId: String? = null): List<InteractiveToolDto>
    suspend fun launchInteractiveTool(pluginId: String, capabilityName: String? = null, initialParameters: Map<String, JsonElement> = emptyMap()): Boolean
    suspend fun focusGui(): Boolean
    suspend fun navigateGui(target: GuiNavigationTarget): Boolean

    // ── Settings / Config ────────────────────────────────────────────
    suspend fun listSettings(section: String? = null): List<SettingDescriptor>
    suspend fun getSetting(path: String): SettingDescriptor
    suspend fun setSetting(path: String, rawValue: String): SettingDescriptor
    suspend fun resetSettings(path: String? = null): List<SettingDescriptor>
    suspend fun getFileAccessConfig(): FileAccessConfigDto
    suspend fun setFileAccessConfig(config: FileAccessConfigDto): FileAccessConfigDto
    suspend fun listScratchDisks(): List<ScratchDiskStatusDto>
    suspend fun setScratchDisks(disks: List<ScratchDiskConfig>): List<ScratchDiskStatusDto>
    suspend fun testScratchDisks(): List<ScratchDiskStatusDto>
    suspend fun getStartupConfig(): StartupConfigDto
    suspend fun setStartupConfig(enabled: Boolean, minimized: Boolean = true): StartupConfigDto

    // ── Dev Utilities ────────────────────────────────────────────────
    suspend fun generateKeyPair(): KeyPairDto
    suspend fun verifyJar(jarPath: String, publicKeyBase64: String): JarVerifyResultDto

    override fun close() {}
}
