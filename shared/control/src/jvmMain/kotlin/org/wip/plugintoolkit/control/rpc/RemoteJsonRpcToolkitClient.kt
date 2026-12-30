package org.wip.plugintoolkit.control.rpc

import co.touchlab.kermit.Logger
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.wip.plugintoolkit.AppConfig
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.api.PluginManifest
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
import org.wip.plugintoolkit.control.model.JobStreamNotificationPayload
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
import org.wip.plugintoolkit.control.model.ScratchDiskMutationRequest
import org.wip.plugintoolkit.control.model.ScratchDiskStatusDto
import org.wip.plugintoolkit.control.model.StartupConfigDto
import org.wip.plugintoolkit.control.model.SystemPathsDto
import org.wip.plugintoolkit.control.model.SystemStatusDto
import org.wip.plugintoolkit.control.model.TimeEstimateDto
import org.wip.plugintoolkit.control.model.UpdateCheckDto
import org.wip.plugintoolkit.control.model.UpdateInstallDto
import org.wip.plugintoolkit.control.protocol.AuthRequest
import org.wip.plugintoolkit.control.protocol.AuthResponse
import org.wip.plugintoolkit.control.protocol.ControlJson
import org.wip.plugintoolkit.control.protocol.JsonRpcNotification
import org.wip.plugintoolkit.control.protocol.JsonRpcRequest
import org.wip.plugintoolkit.control.protocol.JsonRpcResponse
import org.wip.plugintoolkit.control.protocol.RpcMethods
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.core.utils.AppLockManager
import org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsSnapshot
import org.wip.plugintoolkit.features.settings.logic.SettingDescriptor
import org.wip.plugintoolkit.features.settings.model.ScratchDiskConfig
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Remote loopback NDJSON JSON-RPC 2.0 client implementing [ToolkitClient].
 *
 * Thread-safe for concurrent RPC invocations and multiplexed `job.watch` event streams.
 */
class RemoteJsonRpcToolkitClient private constructor(
    private val socket: Socket,
    private val reader: BufferedReader,
    private val writer: BufferedWriter,
    val authResponse: AuthResponse,
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS
) : ToolkitClient {

    private val requestId = AtomicLong(0L)
    private val writeMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonRpcResponse>>()
    private val subscriptions = ConcurrentHashMap<String, Channel<JobStreamEvent>>()
    private val closed = AtomicBoolean(false)

    init {
        scope.launch {
            readLoop()
        }
    }

    private fun readLoop() {
        try {
            while (!closed.get()) {
                val line = reader.readLine()?.trim() ?: break
                if (line.isEmpty()) continue

                val element = runCatching { ControlJson.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                if (element.containsKey("id") && element["id"] != JsonNull) {
                    val response = runCatching { ControlJson.decodeFromJsonElement<JsonRpcResponse>(element) }.getOrNull()
                        ?: continue
                    val id = response.id ?: continue
                    pending.remove(id)?.complete(response)
                } else if (element.containsKey("method")) {
                    val notif = runCatching { ControlJson.decodeFromJsonElement<JsonRpcNotification>(element) }.getOrNull()
                        ?: continue
                    if (notif.method == RpcMethods.EVENT_JOB && notif.params != null) {
                        val payload = runCatching {
                            ControlJson.decodeFromJsonElement<JobStreamNotificationPayload>(notif.params)
                        }.getOrNull() ?: continue
                        val channel = subscriptions[payload.subscriptionId] ?: continue
                        channel.trySend(payload.event)
                        if (payload.event is JobStreamEvent.Finished) {
                            subscriptions.remove(payload.subscriptionId, channel)
                            channel.close()
                        }
                    } else if (notif.method == LocalJsonRpcServer.EVENT_JOB_CLOSED && notif.params != null) {
                        val payload = runCatching {
                            ControlJson.decodeFromJsonElement<JobStreamClosedPayload>(notif.params)
                        }.getOrNull() ?: continue
                        val channel = subscriptions.remove(payload.subscriptionId) ?: continue
                        if (payload.errorCode != null) {
                            val errorCode = ToolkitErrorCode.entries.firstOrNull { it.name == payload.errorCode }
                                ?: ToolkitErrorCode.INTERNAL_ERROR
                            channel.close(
                                ToolkitException(
                                    code = errorCode,
                                    message = payload.message ?: payload.errorCode,
                                    details = payload.details
                                )
                            )
                        } else {
                            channel.close()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (!closed.get()) {
                Logger.v { "RemoteJsonRpcToolkitClient: Read loop ended (${t.message})" }
            }
        } finally {
            val unexpectedDisconnect = closed.compareAndSet(false, true)
            scope.cancel()
            runCatching { socket.close() }
            val error = ToolkitException(ToolkitErrorCode.IPC_ERROR, "IPC connection closed.")
            failAllPendingAndCloseSubscriptions(
                pendingError = error,
                subscriptionError = if (unexpectedDisconnect) error else null
            )
        }
    }

    private fun failAllPendingAndCloseSubscriptions(
        pendingError: ToolkitException,
        subscriptionError: Throwable?
    ) {
        pending.values.forEach { it.completeExceptionally(pendingError) }
        pending.clear()
        subscriptions.values.forEach { channel ->
            if (subscriptionError != null) {
                channel.close(subscriptionError)
            } else {
                channel.close()
            }
        }
        subscriptions.clear()
    }

    private suspend fun callRaw(
        method: String,
        params: JsonElement? = null,
        timeoutMs: Long = requestTimeoutMs
    ): JsonElement {
        if (closed.get()) {
            throw ToolkitException(ToolkitErrorCode.IPC_ERROR, "IPC client is closed.")
        }
        val id = requestId.incrementAndGet()
        val deferred = CompletableDeferred<JsonRpcResponse>()
        pending[id] = deferred
        if (closed.get()) {
            pending.remove(id)
            throw ToolkitException(ToolkitErrorCode.IPC_ERROR, "IPC client is closed.")
        }

        val encoded = ControlJson.encodeToString(JsonRpcRequest(id = id, method = method, params = params))
        try {
            writeMutex.withLock {
                writer.write(encoded)
                writer.write("\n")
                writer.flush()
            }
        } catch (ce: CancellationException) {
            pending.remove(id)
            throw ce
        } catch (t: Throwable) {
            pending.remove(id)
            throw ToolkitException(ToolkitErrorCode.IPC_ERROR, "Failed to send RPC request '$method': ${t.message}", cause = t)
        }

        val response = try {
            if (timeoutMs > 0L) {
                withContext(Dispatchers.IO) {
                    withTimeoutOrNull(timeoutMs) {
                        deferred.await()
                    }
                } ?: run {
                    pending.remove(id)
                    throw ToolkitException(
                        ToolkitErrorCode.IPC_ERROR,
                        "RPC request '$method' timed out after ${timeoutMs}ms."
                    )
                }
            } else {
                deferred.await()
            }
        } catch (ce: CancellationException) {
            pending.remove(id)
            throw ce
        } catch (t: Throwable) {
            pending.remove(id)
            throw t
        }
        response.error?.let { throw it.toToolkitException() }
        return response.result ?: JsonNull
    }

    private suspend inline fun <reified T> call(method: String, params: JsonElement? = null): T {
        val result = callRaw(method, params)
        return ControlJson.decodeFromJsonElement(result)
    }

    // ── System & Updates ─────────────────────────────────────────────

    override suspend fun getSystemStatus(): SystemStatusDto = call(RpcMethods.SYSTEM_STATUS)
    override suspend fun getSystemPaths(): SystemPathsDto = call(RpcMethods.SYSTEM_PATHS)
    override suspend fun listLogFiles(): List<LogFileEntryDto> = call(RpcMethods.SYSTEM_LOGS_LIST)
    override suspend fun tailLogs(lines: Int, fileName: String?): LogTailDto = call(
        RpcMethods.SYSTEM_LOGS_TAIL,
        buildJsonObject {
            put("lines", lines)
            fileName?.let { put("fileName", it) }
        }
    )

    override suspend fun getCacheStatus(): CacheStatusDto = call(RpcMethods.SYSTEM_CACHE_STATUS)
    override suspend fun cleanCache(): CacheStatusDto = call(RpcMethods.SYSTEM_CACHE_CLEAN)
    override suspend fun runDoctor(): DoctorReportDto = call(RpcMethods.SYSTEM_DOCTOR)
    override suspend fun checkForUpdates(): UpdateCheckDto = call(RpcMethods.UPDATE_CHECK)
    override suspend fun installUpdate(forceStopJobs: Boolean): UpdateInstallDto = call(
        RpcMethods.UPDATE_INSTALL,
        buildJsonObject { put("forceStopJobs", forceStopJobs) }
    )

    // ── Plugins ──────────────────────────────────────────────────────

    override suspend fun listPlugins(
        enabledOnly: Boolean?,
        loadedOnly: Boolean,
        brokenOnly: Boolean,
        updatesOnly: Boolean,
        search: String?
    ): List<PluginSummaryDto> = call(
        RpcMethods.PLUGIN_LIST,
        buildJsonObject {
            enabledOnly?.let { put("enabledOnly", it) }
            put("loadedOnly", loadedOnly)
            put("brokenOnly", brokenOnly)
            put("updatesOnly", updatesOnly)
            search?.let { put("search", it) }
        }
    )

    override suspend fun getPluginInfo(pkg: String, includeManifest: Boolean): PluginDetailDto = call(
        RpcMethods.PLUGIN_INFO,
        buildJsonObject {
            put("pkg", pkg)
            put("includeManifest", includeManifest)
        }
    )

    override suspend fun getPluginManifest(pkg: String): PluginManifest = call(
        RpcMethods.PLUGIN_MANIFEST,
        buildJsonObject { put("pkg", pkg) }
    )

    override suspend fun installLocalPlugin(filePath: String, targetFolder: String?): PluginSummaryDto = call(
        RpcMethods.PLUGIN_INSTALL_LOCAL,
        buildJsonObject {
            put("filePath", filePath)
            targetFolder?.let { put("targetFolder", it) }
        }
    )

    override suspend fun installRemotePlugin(pkg: String, repoUrl: String?, targetFolder: String?): JobDetailDto = call(
        RpcMethods.PLUGIN_INSTALL_REMOTE,
        buildJsonObject {
            put("pkg", pkg)
            repoUrl?.let { put("repoUrl", it) }
            targetFolder?.let { put("targetFolder", it) }
        }
    )

    override suspend fun uninstallPlugin(pkg: String) {
        callRaw(RpcMethods.PLUGIN_UNINSTALL, buildJsonObject { put("pkg", pkg) })
    }

    override suspend fun updatePlugin(pkg: String, localJarPath: String?, switchRepoUrl: String?): PluginSummaryDto = call(
        RpcMethods.PLUGIN_UPDATE,
        buildJsonObject {
            put("pkg", pkg)
            localJarPath?.let { put("localJarPath", it) }
            switchRepoUrl?.let { put("switchRepoUrl", it) }
        }
    )

    override suspend fun setPluginEnabled(pkg: String, enabled: Boolean): PluginSummaryDto = call(
        RpcMethods.PLUGIN_SET_ENABLED,
        buildJsonObject {
            put("pkg", pkg)
            put("enabled", enabled)
        }
    )

    override suspend fun loadPlugin(pkg: String): PluginSummaryDto =
        call(RpcMethods.PLUGIN_LOAD, buildJsonObject { put("pkg", pkg) })

    override suspend fun unloadPlugin(pkg: String): PluginSummaryDto =
        call(RpcMethods.PLUGIN_UNLOAD, buildJsonObject { put("pkg", pkg) })

    override suspend fun reloadPlugin(pkg: String): PluginSummaryDto =
        call(RpcMethods.PLUGIN_RELOAD, buildJsonObject { put("pkg", pkg) })

    override suspend fun reloadAllPlugins(): List<PluginSummaryDto> = call(RpcMethods.PLUGIN_RELOAD_ALL)

    override suspend fun validatePlugin(pkg: String): PluginSummaryDto =
        call(RpcMethods.PLUGIN_VALIDATE, buildJsonObject { put("pkg", pkg) })

    override suspend fun setupPlugin(pkg: String, rerun: Boolean): JobDetailDto? {
        val raw = callRaw(
            RpcMethods.PLUGIN_SETUP,
            buildJsonObject {
                put("pkg", pkg)
                put("rerun", rerun)
            }
        )
        return if (raw == JsonNull) null else ControlJson.decodeFromJsonElement<JobDetailDto>(raw)
    }

    override suspend fun rescanPlugins(): List<PluginSummaryDto> = call(RpcMethods.PLUGIN_RESCAN)

    override suspend fun getPluginLocks(pkg: String?, refresh: Boolean): List<PluginLocksDto> = call(
        RpcMethods.PLUGIN_LOCKS,
        buildJsonObject {
            pkg?.let { put("pkg", it) }
            put("refresh", refresh)
        }
    )

    override suspend fun getPluginChangelog(pkg: String): String? {
        val raw = callRaw(RpcMethods.PLUGIN_CHANGELOG, buildJsonObject { put("pkg", pkg) })
        return if (raw == JsonNull) null else raw.jsonPrimitive.contentOrNull
    }

    override suspend fun listPluginActions(pkg: String): List<PluginActionDto> =
        call(RpcMethods.PLUGIN_ACTIONS, buildJsonObject { put("pkg", pkg) })

    override suspend fun runPluginAction(pkg: String, actionName: String, parameters: Map<String, JsonElement>) {
        callRaw(
            RpcMethods.PLUGIN_RUN_ACTION,
            buildJsonObject {
                put("pkg", pkg)
                put("actionName", actionName)
                put("parameters", JsonObject(parameters))
            }
        )
    }

    override suspend fun listPluginFolders(): List<String> = call(RpcMethods.PLUGIN_FOLDERS_LIST)
    override suspend fun addPluginFolder(folderPath: String): List<String> =
        call(RpcMethods.PLUGIN_FOLDERS_ADD, buildJsonObject { put("folderPath", folderPath) })

    override suspend fun removePluginFolder(folderPath: String): List<String> =
        call(RpcMethods.PLUGIN_FOLDERS_REMOVE, buildJsonObject { put("folderPath", folderPath) })

    override suspend fun getPluginSettings(pkg: String, revealSecrets: Boolean): PluginSettingsSnapshot = call(
        RpcMethods.PLUGIN_SETTINGS_GET,
        buildJsonObject {
            put("pkg", pkg)
            put("revealSecrets", revealSecrets)
        }
    )

    override suspend fun setPluginSetting(
        pkg: String,
        key: String,
        rawValue: String,
        resumeSetup: Boolean
    ): PluginSettingsMutationResultDto = call(
        RpcMethods.PLUGIN_SETTINGS_SET,
        buildJsonObject {
            put("pkg", pkg)
            put("key", key)
            put("rawValue", rawValue)
            put("resumeSetup", resumeSetup)
        }
    )

    override suspend fun clearPluginSetting(pkg: String, key: String): PluginSettingsMutationResultDto = call(
        RpcMethods.PLUGIN_SETTINGS_CLEAR,
        buildJsonObject {
            put("pkg", pkg)
            put("key", key)
        }
    )

    // ── Capabilities ─────────────────────────────────────────────────

    override suspend fun listCapabilities(
        pluginId: String?,
        context: CapabilityContext?,
        search: String?
    ): List<CapabilitySummaryDto> = call(
        RpcMethods.CAPABILITY_LIST,
        buildJsonObject {
            pluginId?.let { put("pluginId", it) }
            context?.let { put("context", it.name) }
            search?.let { put("search", it) }
        }
    )

    override suspend fun getCapabilityInfo(pkg: String, capabilityName: String): CapabilityDetailDto = call(
        RpcMethods.CAPABILITY_INFO,
        buildJsonObject {
            put("pkg", pkg)
            put("capabilityName", capabilityName)
        }
    )

    override suspend fun getCapabilitySchema(pkg: String, capabilityName: String): JsonObject = call(
        RpcMethods.CAPABILITY_SCHEMA,
        buildJsonObject {
            put("pkg", pkg)
            put("capabilityName", capabilityName)
        }
    )

    override suspend fun estimateCapability(
        pkg: String,
        capabilityName: String,
        parameters: Map<String, String>
    ): TimeEstimateDto = call(
        RpcMethods.CAPABILITY_ESTIMATE,
        buildJsonObject {
            put("pkg", pkg)
            put("capabilityName", capabilityName)
            put("parameters", ControlJson.encodeToJsonElement(parameters))
        }
    )

    override suspend fun runCapability(request: CapabilityRunRequest): JobDetailDto = call(
        RpcMethods.CAPABILITY_RUN,
        ControlJson.encodeToJsonElement(request)
    )

    override suspend fun getCapabilityDefaults(pkg: String, capabilityName: String?): CapabilityDefaultsDto = call(
        RpcMethods.CAPABILITY_DEFAULTS_GET,
        buildJsonObject {
            put("pkg", pkg)
            capabilityName?.let { put("capabilityName", it) }
        }
    )

    override suspend fun setCapabilityDefaults(
        pkg: String,
        capabilityName: String,
        parameters: Map<String, String>
    ): CapabilityDefaultsDto = call(
        RpcMethods.CAPABILITY_DEFAULTS_SET,
        buildJsonObject {
            put("pkg", pkg)
            put("capabilityName", capabilityName)
            put("parameters", ControlJson.encodeToJsonElement(parameters))
        }
    )

    override suspend fun setGlobalCapabilityDefaults(
        pkg: String,
        defaults: Map<String, JsonElement>
    ): CapabilityDefaultsDto = call(
        RpcMethods.CAPABILITY_DEFAULTS_SET_GLOBAL,
        buildJsonObject {
            put("pkg", pkg)
            put("defaults", JsonObject(defaults))
        }
    )

    override suspend fun clearCapabilityDefaults(
        pkg: String,
        capabilityName: String,
        key: String?
    ): CapabilityDefaultsDto = call(
        RpcMethods.CAPABILITY_DEFAULTS_CLEAR,
        buildJsonObject {
            put("pkg", pkg)
            put("capabilityName", capabilityName)
            key?.let { put("key", it) }
        }
    )

    override suspend fun setCapabilityMaxConcurrency(
        pkg: String,
        capabilityName: String,
        maxConcurrent: Int?
    ): CapabilityDefaultsDto = call(
        RpcMethods.CAPABILITY_SET_MAX_CONCURRENCY,
        buildJsonObject {
            put("pkg", pkg)
            put("capabilityName", capabilityName)
            maxConcurrent?.let { put("maxConcurrent", it) }
        }
    )

    // ── Flows ────────────────────────────────────────────────────────

    override suspend fun listFlows(
        brokenOnly: Boolean,
        runningOnly: Boolean,
        pausedOnly: Boolean,
        search: String?
    ): List<FlowSummaryDto> = call(
        RpcMethods.FLOW_LIST,
        buildJsonObject {
            put("brokenOnly", brokenOnly)
            put("runningOnly", runningOnly)
            put("pausedOnly", pausedOnly)
            search?.let { put("search", it) }
        }
    )

    override suspend fun getFlowInfo(flowName: String): FlowDetailDto =
        call(RpcMethods.FLOW_INFO, buildJsonObject { put("flowName", flowName) })

    override suspend fun getFlowSchema(flowName: String): JsonObject =
        call(RpcMethods.FLOW_SCHEMA, buildJsonObject { put("flowName", flowName) })

    override suspend fun estimateFlow(flowName: String, parameters: Map<String, String>): TimeEstimateDto = call(
        RpcMethods.FLOW_ESTIMATE,
        buildJsonObject {
            put("flowName", flowName)
            put("parameters", ControlJson.encodeToJsonElement(parameters))
        }
    )

    override suspend fun runFlow(request: FlowRunRequest): JobDetailDto =
        call(RpcMethods.FLOW_RUN, ControlJson.encodeToJsonElement(request))

    override suspend fun restartFlow(request: FlowRunRequest): JobDetailDto =
        call(RpcMethods.FLOW_RESTART, ControlJson.encodeToJsonElement(request))

    override suspend fun createFlow(name: String, version: String, description: String?): FlowSummaryDto = call(
        RpcMethods.FLOW_CREATE,
        buildJsonObject {
            put("name", name)
            put("version", version)
            description?.let { put("description", it) }
        }
    )

    override suspend fun renameFlow(oldName: String, newName: String): FlowSummaryDto = call(
        RpcMethods.FLOW_RENAME,
        buildJsonObject {
            put("oldName", oldName)
            put("newName", newName)
        }
    )

    override suspend fun deleteFlow(flowName: String) {
        callRaw(RpcMethods.FLOW_DELETE, buildJsonObject { put("flowName", flowName) })
    }

    override suspend fun updateFlowMetadata(flowName: String, version: String, description: String?): FlowSummaryDto = call(
        RpcMethods.FLOW_UPDATE_METADATA,
        buildJsonObject {
            put("flowName", flowName)
            put("version", version)
            description?.let { put("description", it) }
        }
    )

    override suspend fun setFlowMaxConcurrency(flowName: String, maxConcurrent: Int?): FlowSummaryDto = call(
        RpcMethods.FLOW_SET_MAX_CONCURRENCY,
        buildJsonObject {
            put("flowName", flowName)
            maxConcurrent?.let { put("maxConcurrent", it) }
        }
    )

    override suspend fun validateFlow(flowName: String?): List<FlowValidationDto> = call(
        RpcMethods.FLOW_VALIDATE,
        buildJsonObject { flowName?.let { put("flowName", it) } }
    )

    override suspend fun healBrokenNodes(flowName: String): Int =
        call(RpcMethods.FLOW_HEAL, buildJsonObject { put("flowName", flowName) })

    override suspend fun migrateFlowsForPlugin(pluginId: String) {
        callRaw(RpcMethods.FLOW_MIGRATE, buildJsonObject { put("pluginId", pluginId) })
    }

    override suspend fun exportFlow(flowName: String, asZipBase64: Boolean, includeSubflows: Boolean): FlowExportDto = call(
        RpcMethods.FLOW_EXPORT,
        buildJsonObject {
            put("flowName", flowName)
            put("asZipBase64", asZipBase64)
            put("includeSubflows", includeSubflows)
        }
    )

    override suspend fun importFlow(request: FlowImportRequest): FlowImportResultDto =
        call(RpcMethods.FLOW_IMPORT, ControlJson.encodeToJsonElement(request))

    override suspend fun getFlowDefaults(flowName: String): Map<String, JsonElement> =
        call(RpcMethods.FLOW_DEFAULTS_GET, buildJsonObject { put("flowName", flowName) })

    override suspend fun setFlowDefaults(flowName: String, parameters: Map<String, String>): Map<String, JsonElement> = call(
        RpcMethods.FLOW_DEFAULTS_SET,
        buildJsonObject {
            put("flowName", flowName)
            put("parameters", ControlJson.encodeToJsonElement(parameters))
        }
    )

    override suspend fun clearFlowDefaults(flowName: String) {
        callRaw(RpcMethods.FLOW_DEFAULTS_CLEAR, buildJsonObject { put("flowName", flowName) })
    }

    // ── Jobs ─────────────────────────────────────────────────────────

    override suspend fun listJobs(statusFilter: String?, typeFilter: String?): List<JobSummaryDto> = call(
        RpcMethods.JOB_LIST,
        buildJsonObject {
            statusFilter?.let { put("statusFilter", it) }
            typeFilter?.let { put("typeFilter", it) }
        }
    )

    override suspend fun getJob(jobId: String): JobDetailDto =
        call(RpcMethods.JOB_GET, buildJsonObject { put("jobId", jobId) })

    override suspend fun getJobLogs(jobId: String, tail: Int?, level: String?): JobLogsDto = call(
        RpcMethods.JOB_LOGS,
        buildJsonObject {
            put("jobId", jobId)
            tail?.let { put("tail", it) }
            level?.let { put("level", it) }
        }
    )

    override suspend fun getJobMetrics(jobId: String): JobMetricsDto =
        call(RpcMethods.JOB_METRICS, buildJsonObject { put("jobId", jobId) })

    override suspend fun getJobReport(jobId: String): String =
        call(RpcMethods.JOB_REPORT, buildJsonObject { put("jobId", jobId) })

    override fun watchJob(jobId: String, includeExistingLogs: Boolean): Flow<JobStreamEvent> = channelFlow {
        val clientSubId = UUID.randomUUID().toString()
        val channel = Channel<JobStreamEvent>(Channel.UNLIMITED)
        subscriptions[clientSubId] = channel

        val activeSubId = try {
            val responseObj = callRaw(
                RpcMethods.JOB_WATCH,
                buildJsonObject {
                    put("jobId", jobId)
                    put("includeExistingLogs", includeExistingLogs)
                    put("subscriptionId", clientSubId)
                }
            ).jsonObject
            val returnedSubId = responseObj["subscriptionId"]?.jsonPrimitive?.contentOrNull
                ?: throw ToolkitException(
                    ToolkitErrorCode.IPC_ERROR,
                    "Missing subscriptionId in job.watch response."
                )
            if (returnedSubId != clientSubId) {
                subscriptions.remove(clientSubId, channel)
                subscriptions[returnedSubId] = channel
                if (closed.get()) {
                    subscriptions.remove(returnedSubId, channel)
                    channel.close(ToolkitException(ToolkitErrorCode.IPC_ERROR, "IPC client is closed."))
                }
            }
            returnedSubId
        } catch (t: Throwable) {
            subscriptions.remove(clientSubId, channel)
            channel.close()
            throw t
        }

        val forwarder = launch {
            try {
                for (event in channel) {
                    send(event)
                    if (event is JobStreamEvent.Finished) {
                        close()
                        return@launch
                    }
                }
                close()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                close(t)
            }
        }

        awaitClose {
            forwarder.cancel()
            val wasStillActive = subscriptions.remove(activeSubId, channel)
            channel.close()
            if (wasStillActive && !closed.get()) {
                scope.launch {
                    runCatching {
                        callRaw(RpcMethods.JOB_UNWATCH, buildJsonObject { put("subscriptionId", activeSubId) })
                    }
                }
            }
        }
    }

    override suspend fun cancelJob(jobId: String, force: Boolean) {
        callRaw(
            RpcMethods.JOB_CANCEL,
            buildJsonObject {
                put("jobId", jobId)
                put("force", force)
            }
        )
    }

    override suspend fun pauseJob(jobId: String) {
        callRaw(RpcMethods.JOB_PAUSE, buildJsonObject { put("jobId", jobId) })
    }

    override suspend fun resumeJob(jobId: String) {
        callRaw(RpcMethods.JOB_RESUME, buildJsonObject { put("jobId", jobId) })
    }

    override suspend fun restartJob(jobId: String): JobDetailDto =
        call(RpcMethods.JOB_RESTART, buildJsonObject { put("jobId", jobId) })

    override suspend fun reorderJob(jobId: String, targetIndex: Int) {
        callRaw(
            RpcMethods.JOB_REORDER,
            buildJsonObject {
                put("jobId", jobId)
                put("targetIndex", targetIndex)
            }
        )
    }

    override suspend fun clearEndedJob(jobId: String) {
        callRaw(RpcMethods.JOB_CLEAR_ENDED, buildJsonObject { put("jobId", jobId) })
    }

    override suspend fun clearAllEndedJobs() {
        callRaw(RpcMethods.JOB_CLEAR_ALL_ENDED)
    }

    override suspend fun getJobHistory(limit: Int?): JobHistoryDto = call(
        RpcMethods.JOB_HISTORY,
        buildJsonObject { limit?.let { put("limit", it) } }
    )

    override suspend fun cleanOrphanSandboxes(): Int = call(RpcMethods.JOB_CLEAN_SANDBOXES)

    override suspend fun clearTimeEstimates() {
        callRaw(RpcMethods.JOB_CLEAR_TIME_ESTIMATES)
    }

    // ── Repositories ─────────────────────────────────────────────────

    override suspend fun listRepos(typeFilter: String?): List<RepoSummaryDto> = call(
        RpcMethods.REPO_LIST,
        buildJsonObject { typeFilter?.let { put("typeFilter", it) } }
    )

    override suspend fun addRepo(urlOrPath: String): RepoSummaryDto =
        call(RpcMethods.REPO_ADD, buildJsonObject { put("urlOrPath", urlOrPath) })

    override suspend fun removeRepo(urlOrName: String) {
        callRaw(RpcMethods.REPO_REMOVE, buildJsonObject { put("urlOrName", urlOrName) })
    }

    override suspend fun validateRepo(urlOrPath: String): RepoValidationDto =
        call(RpcMethods.REPO_VALIDATE, buildJsonObject { put("urlOrPath", urlOrPath) })

    override suspend fun refreshRepo(urlOrName: String) {
        callRaw(RpcMethods.REPO_REFRESH, buildJsonObject { put("urlOrName", urlOrName) })
    }

    override suspend fun refreshAllRepos() {
        callRaw(RpcMethods.REPO_REFRESH_ALL)
    }

    override suspend fun listRemotePlugins(repoUrl: String?, search: String?, filter: String?): List<RemotePluginDto> = call(
        RpcMethods.REPO_PLUGINS,
        buildJsonObject {
            repoUrl?.let { put("repoUrl", it) }
            search?.let { put("search", it) }
            filter?.let { put("filter", it) }
        }
    )

    override suspend fun listRemoteFlows(repoUrl: String?, search: String?, filter: String?): List<RemoteFlowDto> = call(
        RpcMethods.REPO_FLOWS,
        buildJsonObject {
            repoUrl?.let { put("repoUrl", it) }
            search?.let { put("search", it) }
            filter?.let { put("filter", it) }
        }
    )

    override suspend fun listRepoConflicts(): List<PackageConflictDto> = call(RpcMethods.REPO_CONFLICTS)

    override suspend fun setPackageSourceOverride(pkg: String, repoUrl: String) {
        callRaw(
            RpcMethods.REPO_SET_OVERRIDE,
            buildJsonObject {
                put("pkg", pkg)
                put("repoUrl", repoUrl)
            }
        )
    }

    override suspend fun installRemoteFlow(
        flowName: String,
        repoUrl: String?,
        conflictPolicy: FlowConflictPolicy
    ): FlowImportResultDto = call(
        RpcMethods.REPO_INSTALL_FLOW,
        buildJsonObject {
            put("flowName", flowName)
            repoUrl?.let { put("repoUrl", it) }
            put("conflictPolicy", conflictPolicy.name)
        }
    )

    // ── Interactive & GUI Bridge ─────────────────────────────────────

    override suspend fun listInteractiveTools(pluginId: String?): List<InteractiveToolDto> = call(
        RpcMethods.INTERACTIVE_LIST,
        buildJsonObject { pluginId?.let { put("pluginId", it) } }
    )

    override suspend fun launchInteractiveTool(
        pluginId: String,
        capabilityName: String?,
        initialParameters: Map<String, JsonElement>
    ): Boolean = call(
        RpcMethods.INTERACTIVE_LAUNCH,
        buildJsonObject {
            put("pluginId", pluginId)
            capabilityName?.let { put("capabilityName", it) }
            put("initialParameters", JsonObject(initialParameters))
        }
    )

    override suspend fun focusGui(): Boolean = call(RpcMethods.GUI_FOCUS)

    override suspend fun navigateGui(target: GuiNavigationTarget): Boolean = call(
        RpcMethods.GUI_NAVIGATE,
        buildJsonObject { put("target", ControlJson.encodeToJsonElement(target)) }
    )

    // ── Settings / Config ────────────────────────────────────────────

    override suspend fun listSettings(section: String?): List<SettingDescriptor> = call(
        RpcMethods.SETTINGS_LIST,
        buildJsonObject { section?.let { put("section", it) } }
    )

    override suspend fun getSetting(path: String): SettingDescriptor =
        call(RpcMethods.SETTINGS_GET, buildJsonObject { put("path", path) })

    override suspend fun setSetting(path: String, rawValue: String): SettingDescriptor = call(
        RpcMethods.SETTINGS_SET,
        buildJsonObject {
            put("path", path)
            put("rawValue", rawValue)
        }
    )

    override suspend fun resetSettings(path: String?): List<SettingDescriptor> = call(
        RpcMethods.SETTINGS_RESET,
        buildJsonObject { path?.let { put("path", it) } }
    )

    override suspend fun getFileAccessConfig(): FileAccessConfigDto = call(RpcMethods.SETTINGS_FILE_ACCESS_GET)

    override suspend fun setFileAccessConfig(config: FileAccessConfigDto): FileAccessConfigDto =
        call(RpcMethods.SETTINGS_FILE_ACCESS_SET, ControlJson.encodeToJsonElement(config))

    override suspend fun listScratchDisks(): List<ScratchDiskStatusDto> = call(RpcMethods.SETTINGS_SCRATCH_DISKS_LIST)

    override suspend fun setScratchDisks(disks: List<ScratchDiskConfig>): List<ScratchDiskStatusDto> =
        call(RpcMethods.SETTINGS_SCRATCH_DISKS_SET, ControlJson.encodeToJsonElement(ScratchDiskMutationRequest(disks)))

    override suspend fun testScratchDisks(): List<ScratchDiskStatusDto> = call(RpcMethods.SETTINGS_SCRATCH_DISKS_TEST)

    override suspend fun getStartupConfig(): StartupConfigDto = call(RpcMethods.SETTINGS_STARTUP_GET)

    override suspend fun setStartupConfig(enabled: Boolean, minimized: Boolean): StartupConfigDto = call(
        RpcMethods.SETTINGS_STARTUP_SET,
        buildJsonObject {
            put("enabled", enabled)
            put("minimized", minimized)
        }
    )

    // ── Dev Utilities ────────────────────────────────────────────────

    override suspend fun generateKeyPair(): KeyPairDto = call(RpcMethods.DEV_KEYGEN)

    override suspend fun verifyJar(jarPath: String, publicKeyBase64: String): JarVerifyResultDto = call(
        RpcMethods.DEV_VERIFY,
        buildJsonObject {
            put("jarPath", jarPath)
            put("publicKeyBase64", publicKeyBase64)
        }
    )

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        scope.cancel()
        runCatching { socket.close() }
        failAllPendingAndCloseSubscriptions(
            pendingError = ToolkitException(ToolkitErrorCode.IPC_ERROR, "IPC client closed."),
            subscriptionError = null
        )
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 1500
        const val DEFAULT_AUTH_TIMEOUT_MS: Int = 2000
        const val DEFAULT_REQUEST_TIMEOUT_MS: Long = 30_000L

        /**
         * Opens a loopback TCP connection to `127.0.0.1:[port]` and completes `rpc.authenticate`.
         *
         * @param requestTimeoutMs Per-request timeout in milliseconds (`<= 0` disables per-request timeouts).
         */
        fun connect(
            port: Int,
            token: String,
            clientName: String = "ptk-cli",
            clientVersion: String = AppConfig.VERSION,
            connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
            authTimeoutMs: Int = DEFAULT_AUTH_TIMEOUT_MS,
            requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS
        ): RemoteJsonRpcToolkitClient {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), connectTimeoutMs)
                socket.soTimeout = authTimeoutMs
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

                val authReq = JsonRpcRequest(
                    id = 0L,
                    method = RpcMethods.RPC_AUTHENTICATE,
                    params = ControlJson.encodeToJsonElement(
                        AuthRequest(
                            token = token,
                            clientName = clientName,
                            clientVersion = clientVersion,
                            protocolVersion = AppLockManager.PROTOCOL_VERSION_V2
                        )
                    )
                )
                writer.write(ControlJson.encodeToString(authReq))
                writer.write("\n")
                writer.flush()

                val line = reader.readLine()?.trim()
                    ?: throw ToolkitException(ToolkitErrorCode.IPC_ERROR, "Empty auth response from IPC server on port $port.")
                val response = ControlJson.decodeFromString<JsonRpcResponse>(line)
                response.error?.let { throw it.toToolkitException() }
                val authResp = response.result?.let { ControlJson.decodeFromJsonElement<AuthResponse>(it) }
                    ?: throw ToolkitException(ToolkitErrorCode.IPC_ERROR, "Missing auth payload from IPC server.")
                if (!authResp.authenticated) {
                    throw ToolkitException(ToolkitErrorCode.UNAUTHORIZED, "IPC authentication rejected.")
                }

                socket.soTimeout = 0
                return RemoteJsonRpcToolkitClient(socket, reader, writer, authResp, requestTimeoutMs)
            } catch (ex: ToolkitException) {
                runCatching { socket.close() }
                throw ex
            } catch (t: Throwable) {
                runCatching { socket.close() }
                throw ToolkitException(
                    ToolkitErrorCode.IPC_ERROR,
                    "Failed to connect to IPC server on port $port: ${t.message}",
                    cause = t
                )
            }
        }
    }
}
