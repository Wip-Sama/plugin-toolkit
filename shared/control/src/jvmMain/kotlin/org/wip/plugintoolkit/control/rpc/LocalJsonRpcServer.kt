package org.wip.plugintoolkit.control.rpc

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.wip.plugintoolkit.AppConfig
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.control.ToolkitClient
import org.wip.plugintoolkit.control.model.CapabilityRunRequest
import org.wip.plugintoolkit.control.model.FileAccessConfigDto
import org.wip.plugintoolkit.control.model.FlowImportRequest
import org.wip.plugintoolkit.control.model.FlowRunRequest
import org.wip.plugintoolkit.control.model.GuiNavigationTarget
import org.wip.plugintoolkit.control.model.JobStreamEvent
import org.wip.plugintoolkit.control.model.JobStreamNotificationPayload
import org.wip.plugintoolkit.control.model.ScratchDiskMutationRequest
import org.wip.plugintoolkit.control.protocol.AuthRequest
import org.wip.plugintoolkit.control.protocol.AuthResponse
import org.wip.plugintoolkit.control.protocol.ControlJson
import org.wip.plugintoolkit.control.protocol.JsonRpcError
import org.wip.plugintoolkit.control.protocol.JsonRpcNotification
import org.wip.plugintoolkit.control.protocol.JsonRpcRequest
import org.wip.plugintoolkit.control.protocol.JsonRpcResponse
import org.wip.plugintoolkit.control.protocol.RpcMethods
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.core.utils.AppLockManager
import org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy
import java.io.BufferedReader
import java.io.BufferedWriter
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Authenticated NDJSON JSON-RPC 2.0 server plugged into [AppLockManager]'s loopback IPC socket.
 *
 * Enforces `rpc.authenticate` as the very first frame on every connection, synchronizes
 * outbound socket writes with a per-connection [Mutex], dispatches RPC calls concurrently,
 * and pushes live `event.job` notifications for `job.watch` subscriptions.
 */
class LocalJsonRpcServer(
    private val client: ToolkitClient,
    private val ownerType: String = "DESKTOP"
) : AppLockManager.JsonRpcConnectionHandler {

    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun handle(
        firstLine: String,
        reader: BufferedReader,
        writer: BufferedWriter,
        expectedToken: String
    ) {
        val writeMutex = Mutex()
        val subscriptions = ConcurrentHashMap<String, Job>()
        val connectionScope = CoroutineScope(SupervisorJob(serverScope.coroutineContext[Job]) + Dispatchers.IO)

        suspend fun sendResponse(response: JsonRpcResponse) {
            val encoded = ControlJson.encodeToString(response)
            writeMutex.withLock {
                writer.write(encoded)
                writer.write("\n")
                writer.flush()
            }
        }

        suspend fun sendNotification(notification: JsonRpcNotification) {
            val encoded = ControlJson.encodeToString(notification)
            writeMutex.withLock {
                writer.write(encoded)
                writer.write("\n")
                writer.flush()
            }
        }

        try {
            // Mandatory first frame: rpc.authenticate
            val authReq = try {
                ControlJson.decodeFromString<JsonRpcRequest>(firstLine)
            } catch (e: Exception) {
                runBlocking {
                    sendResponse(
                        JsonRpcResponse(
                            id = null,
                            error = JsonRpcError(JsonRpcError.PARSE_ERROR, "Malformed JSON-RPC request: ${e.message}")
                        )
                    )
                }
                return
            }

            if (authReq.method != RpcMethods.RPC_AUTHENTICATE) {
                Logger.w { "LocalJsonRpcServer: Rejected unauthenticated call '${authReq.method}'" }
                runBlocking {
                    sendResponse(
                        JsonRpcResponse(
                            id = authReq.id,
                            error = JsonRpcError.fromToolkitException(
                                ToolkitException(ToolkitErrorCode.UNAUTHORIZED, "First request must be rpc.authenticate.")
                            )
                        )
                    )
                }
                return
            }

            val authPayload = runCatching {
                authReq.params?.let { ControlJson.decodeFromJsonElement<AuthRequest>(it) }
            }.getOrNull()

            if (authPayload == null || !constantTimeEquals(authPayload.token, expectedToken)) {
                Logger.w { "LocalJsonRpcServer: Rejected invalid authentication token" }
                runBlocking {
                    sendResponse(
                        JsonRpcResponse(
                            id = authReq.id,
                            error = JsonRpcError.fromToolkitException(
                                ToolkitException(ToolkitErrorCode.UNAUTHORIZED, "Invalid authentication token.")
                            )
                        )
                    )
                }
                return
            }

            runBlocking {
                sendResponse(
                    JsonRpcResponse(
                        id = authReq.id,
                        result = ControlJson.encodeToJsonElement(
                            AuthResponse(
                                authenticated = true,
                                protocolVersion = AppLockManager.PROTOCOL_VERSION_V2,
                                appVersion = AppConfig.VERSION,
                                ownerType = ownerType
                            )
                        )
                    )
                )
            }

            Logger.d { "LocalJsonRpcServer: Authenticated client '${authPayload.clientName}' (v${authPayload.clientVersion})" }

            while (true) {
                val line = reader.readLine()?.trim() ?: break
                if (line.isEmpty()) continue

                val request = try {
                    ControlJson.decodeFromString<JsonRpcRequest>(line)
                } catch (e: Exception) {
                    runBlocking {
                        sendResponse(
                            JsonRpcResponse(
                                id = null,
                                error = JsonRpcError(JsonRpcError.PARSE_ERROR, "Malformed JSON-RPC request: ${e.message}")
                            )
                        )
                    }
                    continue
                }

                connectionScope.launch {
                    val response = try {
                        val result = dispatch(
                            request = request,
                            connectionScope = connectionScope,
                            subscriptions = subscriptions,
                            sendNotification = ::sendNotification
                        )
                        JsonRpcResponse(id = request.id, result = result)
                    } catch (ex: ToolkitException) {
                        JsonRpcResponse(id = request.id, error = JsonRpcError.fromToolkitException(ex))
                    } catch (t: Throwable) {
                        val wrapped = ToolkitException.fromThrowable(t)
                        JsonRpcResponse(id = request.id, error = JsonRpcError.fromToolkitException(wrapped))
                    }
                    runCatching { sendResponse(response) }
                }
            }
        } catch (t: Throwable) {
            Logger.v { "LocalJsonRpcServer: Client connection closed (${t.message})" }
        } finally {
            subscriptions.values.forEach { it.cancel() }
            subscriptions.clear()
            connectionScope.cancel()
        }
    }

    /**
     * Cancels all active client sessions and streaming subscriptions.
     */
    fun shutdown() {
        serverScope.cancel()
    }

    private suspend fun dispatch(
        request: JsonRpcRequest,
        connectionScope: CoroutineScope,
        subscriptions: ConcurrentHashMap<String, Job>,
        sendNotification: suspend (JsonRpcNotification) -> Unit
    ): JsonElement {
        val params = request.params?.jsonObject ?: buildJsonObject {}
        return when (request.method) {
            RpcMethods.RPC_PING -> buildJsonObject {
                put("ok", true)
                put("appVersion", AppConfig.VERSION)
                put("ownerType", ownerType)
            }

            // System & Updates
            RpcMethods.SYSTEM_STATUS -> ControlJson.encodeToJsonElement(client.getSystemStatus())
            RpcMethods.SYSTEM_PATHS -> ControlJson.encodeToJsonElement(client.getSystemPaths())
            RpcMethods.SYSTEM_LOGS_LIST -> ControlJson.encodeToJsonElement(client.listLogFiles())
            RpcMethods.SYSTEM_LOGS_TAIL -> ControlJson.encodeToJsonElement(
                client.tailLogs(
                    lines = params.optInt("lines") ?: 100,
                    fileName = params.optString("fileName")
                )
            )
            RpcMethods.SYSTEM_CACHE_STATUS -> ControlJson.encodeToJsonElement(client.getCacheStatus())
            RpcMethods.SYSTEM_CACHE_CLEAN -> ControlJson.encodeToJsonElement(client.cleanCache())
            RpcMethods.SYSTEM_DOCTOR -> ControlJson.encodeToJsonElement(client.runDoctor())
            RpcMethods.UPDATE_CHECK -> ControlJson.encodeToJsonElement(client.checkForUpdates())
            RpcMethods.UPDATE_INSTALL -> ControlJson.encodeToJsonElement(
                client.installUpdate(forceStopJobs = params.optBool("forceStopJobs") ?: false)
            )

            // Plugins
            RpcMethods.PLUGIN_LIST -> ControlJson.encodeToJsonElement(
                client.listPlugins(
                    enabledOnly = params.optBool("enabledOnly"),
                    loadedOnly = params.optBool("loadedOnly") ?: false,
                    brokenOnly = params.optBool("brokenOnly") ?: false,
                    updatesOnly = params.optBool("updatesOnly") ?: false,
                    search = params.optString("search")
                )
            )
            RpcMethods.PLUGIN_INFO -> ControlJson.encodeToJsonElement(
                client.getPluginInfo(params.reqString("pkg"), params.optBool("includeManifest") ?: false)
            )
            RpcMethods.PLUGIN_MANIFEST -> ControlJson.encodeToJsonElement(
                client.getPluginManifest(params.reqString("pkg"))
            )
            RpcMethods.PLUGIN_INSTALL_LOCAL -> ControlJson.encodeToJsonElement(
                client.installLocalPlugin(params.reqString("filePath"), params.optString("targetFolder"))
            )
            RpcMethods.PLUGIN_INSTALL_REMOTE -> ControlJson.encodeToJsonElement(
                client.installRemotePlugin(
                    params.reqString("pkg"),
                    params.optString("repoUrl"),
                    params.optString("targetFolder")
                )
            )
            RpcMethods.PLUGIN_UNINSTALL -> {
                client.uninstallPlugin(params.reqString("pkg"))
                JsonNull
            }
            RpcMethods.PLUGIN_UPDATE -> ControlJson.encodeToJsonElement(
                client.updatePlugin(
                    params.reqString("pkg"),
                    params.optString("localJarPath"),
                    params.optString("switchRepoUrl")
                )
            )
            RpcMethods.PLUGIN_SET_ENABLED -> ControlJson.encodeToJsonElement(
                client.setPluginEnabled(params.reqString("pkg"), params.reqBool("enabled"))
            )
            RpcMethods.PLUGIN_LOAD -> ControlJson.encodeToJsonElement(client.loadPlugin(params.reqString("pkg")))
            RpcMethods.PLUGIN_UNLOAD -> ControlJson.encodeToJsonElement(client.unloadPlugin(params.reqString("pkg")))
            RpcMethods.PLUGIN_RELOAD -> ControlJson.encodeToJsonElement(client.reloadPlugin(params.reqString("pkg")))
            RpcMethods.PLUGIN_RELOAD_ALL -> ControlJson.encodeToJsonElement(client.reloadAllPlugins())
            RpcMethods.PLUGIN_VALIDATE -> ControlJson.encodeToJsonElement(client.validatePlugin(params.reqString("pkg")))
            RpcMethods.PLUGIN_SETUP -> {
                val job = client.setupPlugin(params.reqString("pkg"), params.optBool("rerun") ?: false)
                job?.let { ControlJson.encodeToJsonElement(it) } ?: JsonNull
            }
            RpcMethods.PLUGIN_RESCAN -> ControlJson.encodeToJsonElement(client.rescanPlugins())
            RpcMethods.PLUGIN_LOCKS -> ControlJson.encodeToJsonElement(
                client.getPluginLocks(params.optString("pkg"), params.optBool("refresh") ?: false)
            )
            RpcMethods.PLUGIN_REFRESH_LOCKS -> ControlJson.encodeToJsonElement(
                client.getPluginLocks(params.optString("pkg"), refresh = true)
            )
            RpcMethods.PLUGIN_CHANGELOG -> {
                val text = client.getPluginChangelog(params.reqString("pkg"))
                if (text != null) JsonPrimitive(text) else JsonNull
            }
            RpcMethods.PLUGIN_ACTIONS -> ControlJson.encodeToJsonElement(client.listPluginActions(params.reqString("pkg")))
            RpcMethods.PLUGIN_RUN_ACTION -> {
                val actionParams = params["parameters"]?.jsonObject ?: emptyMap()
                client.runPluginAction(params.reqString("pkg"), params.reqString("actionName"), actionParams)
                JsonNull
            }
            RpcMethods.PLUGIN_FOLDERS_LIST -> ControlJson.encodeToJsonElement(client.listPluginFolders())
            RpcMethods.PLUGIN_FOLDERS_ADD -> ControlJson.encodeToJsonElement(client.addPluginFolder(params.reqString("folderPath")))
            RpcMethods.PLUGIN_FOLDERS_REMOVE -> ControlJson.encodeToJsonElement(client.removePluginFolder(params.reqString("folderPath")))
            RpcMethods.PLUGIN_SETTINGS_GET -> ControlJson.encodeToJsonElement(
                client.getPluginSettings(params.reqString("pkg"), params.optBool("revealSecrets") ?: false)
            )
            RpcMethods.PLUGIN_SETTINGS_SET -> ControlJson.encodeToJsonElement(
                client.setPluginSetting(
                    pkg = params.reqString("pkg"),
                    key = params.reqString("key"),
                    rawValue = params.reqString("rawValue"),
                    resumeSetup = params.optBool("resumeSetup") ?: true
                )
            )
            RpcMethods.PLUGIN_SETTINGS_CLEAR -> ControlJson.encodeToJsonElement(
                client.clearPluginSetting(params.reqString("pkg"), params.reqString("key"))
            )

            // Capabilities
            RpcMethods.CAPABILITY_LIST -> {
                val ctx = params.optString("context")?.let { raw ->
                    CapabilityContext.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                }
                ControlJson.encodeToJsonElement(
                    client.listCapabilities(params.optString("pluginId"), ctx, params.optString("search"))
                )
            }
            RpcMethods.CAPABILITY_INFO -> ControlJson.encodeToJsonElement(
                client.getCapabilityInfo(params.reqString("pkg"), params.reqString("capabilityName"))
            )
            RpcMethods.CAPABILITY_SCHEMA -> client.getCapabilitySchema(
                params.reqString("pkg"),
                params.reqString("capabilityName")
            )
            RpcMethods.CAPABILITY_RUN -> ControlJson.encodeToJsonElement(
                client.runCapability(ControlJson.decodeFromJsonElement<CapabilityRunRequest>(params))
            )
            RpcMethods.CAPABILITY_DEFAULTS_GET -> ControlJson.encodeToJsonElement(
                client.getCapabilityDefaults(params.reqString("pkg"), params.optString("capabilityName"))
            )
            RpcMethods.CAPABILITY_DEFAULTS_SET -> {
                val paramMap = params["parameters"]?.let {
                    ControlJson.decodeFromJsonElement<Map<String, String>>(it)
                } ?: emptyMap()
                ControlJson.encodeToJsonElement(
                    client.setCapabilityDefaults(params.reqString("pkg"), params.reqString("capabilityName"), paramMap)
                )
            }
            RpcMethods.CAPABILITY_DEFAULTS_SET_GLOBAL -> {
                val defaults = params["defaults"]?.jsonObject ?: emptyMap()
                ControlJson.encodeToJsonElement(
                    client.setGlobalCapabilityDefaults(params.reqString("pkg"), defaults)
                )
            }
            RpcMethods.CAPABILITY_DEFAULTS_CLEAR -> ControlJson.encodeToJsonElement(
                client.clearCapabilityDefaults(
                    params.reqString("pkg"),
                    params.reqString("capabilityName"),
                    params.optString("key")
                )
            )
            RpcMethods.CAPABILITY_SET_MAX_CONCURRENCY -> ControlJson.encodeToJsonElement(
                client.setCapabilityMaxConcurrency(
                    params.reqString("pkg"),
                    params.reqString("capabilityName"),
                    params.optInt("maxConcurrent")
                )
            )

            // Flows
            RpcMethods.FLOW_LIST -> ControlJson.encodeToJsonElement(
                client.listFlows(
                    brokenOnly = params.optBool("brokenOnly") ?: false,
                    runningOnly = params.optBool("runningOnly") ?: false,
                    pausedOnly = params.optBool("pausedOnly") ?: false,
                    search = params.optString("search")
                )
            )
            RpcMethods.FLOW_INFO -> ControlJson.encodeToJsonElement(client.getFlowInfo(params.reqString("flowName")))
            RpcMethods.FLOW_SCHEMA -> client.getFlowSchema(params.reqString("flowName"))
            RpcMethods.FLOW_RUN -> ControlJson.encodeToJsonElement(
                client.runFlow(ControlJson.decodeFromJsonElement<FlowRunRequest>(params))
            )
            RpcMethods.FLOW_RESTART -> ControlJson.encodeToJsonElement(
                client.restartFlow(ControlJson.decodeFromJsonElement<FlowRunRequest>(params))
            )
            RpcMethods.FLOW_CREATE -> ControlJson.encodeToJsonElement(
                client.createFlow(
                    params.reqString("name"),
                    params.optString("version") ?: "1.0.0",
                    params.optString("description")
                )
            )
            RpcMethods.FLOW_RENAME -> ControlJson.encodeToJsonElement(
                client.renameFlow(params.reqString("oldName"), params.reqString("newName"))
            )
            RpcMethods.FLOW_DELETE -> {
                client.deleteFlow(params.reqString("flowName"))
                JsonNull
            }
            RpcMethods.FLOW_UPDATE_METADATA -> ControlJson.encodeToJsonElement(
                client.updateFlowMetadata(
                    params.reqString("flowName"),
                    params.reqString("version"),
                    params.optString("description")
                )
            )
            RpcMethods.FLOW_SET_MAX_CONCURRENCY -> ControlJson.encodeToJsonElement(
                client.setFlowMaxConcurrency(params.reqString("flowName"), params.optInt("maxConcurrent"))
            )
            RpcMethods.FLOW_VALIDATE -> ControlJson.encodeToJsonElement(client.validateFlow(params.optString("flowName")))
            RpcMethods.FLOW_HEAL -> JsonPrimitive(client.healBrokenNodes(params.reqString("flowName")))
            RpcMethods.FLOW_MIGRATE -> {
                client.migrateFlowsForPlugin(params.reqString("pluginId"))
                JsonNull
            }
            RpcMethods.FLOW_EXPORT -> ControlJson.encodeToJsonElement(
                client.exportFlow(
                    params.reqString("flowName"),
                    params.optBool("asZipBase64") ?: true,
                    params.optBool("includeSubflows") ?: true
                )
            )
            RpcMethods.FLOW_IMPORT -> ControlJson.encodeToJsonElement(
                client.importFlow(ControlJson.decodeFromJsonElement<FlowImportRequest>(params))
            )
            RpcMethods.FLOW_DEFAULTS_GET -> ControlJson.encodeToJsonElement(client.getFlowDefaults(params.reqString("flowName")))
            RpcMethods.FLOW_DEFAULTS_SET -> {
                val paramMap = params["parameters"]?.let {
                    ControlJson.decodeFromJsonElement<Map<String, String>>(it)
                } ?: emptyMap()
                ControlJson.encodeToJsonElement(client.setFlowDefaults(params.reqString("flowName"), paramMap))
            }
            RpcMethods.FLOW_DEFAULTS_CLEAR -> {
                client.clearFlowDefaults(params.reqString("flowName"))
                JsonNull
            }

            // Jobs
            RpcMethods.JOB_LIST -> ControlJson.encodeToJsonElement(
                client.listJobs(params.optString("statusFilter"), params.optString("typeFilter"))
            )
            RpcMethods.JOB_GET -> ControlJson.encodeToJsonElement(client.getJob(params.reqString("jobId")))
            RpcMethods.JOB_LOGS -> ControlJson.encodeToJsonElement(
                client.getJobLogs(params.reqString("jobId"), params.optInt("tail"), params.optString("level"))
            )
            RpcMethods.JOB_METRICS -> ControlJson.encodeToJsonElement(client.getJobMetrics(params.reqString("jobId")))
            RpcMethods.JOB_REPORT -> JsonPrimitive(client.getJobReport(params.reqString("jobId")))
            RpcMethods.JOB_WATCH -> {
                val jobId = params.reqString("jobId")
                val includeExisting = params.optBool("includeExistingLogs") ?: true
                val subId = UUID.randomUUID().toString()
                val watchJob = connectionScope.launch {
                    try {
                        client.watchJob(jobId, includeExisting).collect { event ->
                            val payload = JobStreamNotificationPayload(subscriptionId = subId, event = event)
                            sendNotification(
                                JsonRpcNotification(
                                    method = RpcMethods.EVENT_JOB,
                                    params = ControlJson.encodeToJsonElement(payload)
                                )
                            )
                        }
                    } catch (ex: ToolkitException) {
                        val finishedErr = JobStreamEvent.StatusChanged(jobId, org.wip.plugintoolkit.features.job.model.JobStatus.Failed, ex.message)
                        val payload = JobStreamNotificationPayload(subscriptionId = subId, event = finishedErr)
                        runCatching {
                            sendNotification(
                                JsonRpcNotification(
                                    method = RpcMethods.EVENT_JOB,
                                    params = ControlJson.encodeToJsonElement(payload)
                                )
                            )
                        }
                    } finally {
                        subscriptions.remove(subId)
                    }
                }
                subscriptions[subId] = watchJob
                buildJsonObject { put("subscriptionId", subId) }
            }
            RpcMethods.JOB_UNWATCH -> {
                val subId = params.reqString("subscriptionId")
                subscriptions.remove(subId)?.cancel()
                JsonNull
            }
            RpcMethods.JOB_CANCEL -> {
                client.cancelJob(params.reqString("jobId"), params.optBool("force") ?: false)
                JsonNull
            }
            RpcMethods.JOB_PAUSE -> {
                client.pauseJob(params.reqString("jobId"))
                JsonNull
            }
            RpcMethods.JOB_RESUME -> {
                client.resumeJob(params.reqString("jobId"))
                JsonNull
            }
            RpcMethods.JOB_RESTART -> ControlJson.encodeToJsonElement(client.restartJob(params.reqString("jobId")))
            RpcMethods.JOB_REORDER -> {
                client.reorderJob(params.reqString("jobId"), params.reqInt("targetIndex"))
                JsonNull
            }
            RpcMethods.JOB_CLEAR_ENDED -> {
                client.clearEndedJob(params.reqString("jobId"))
                JsonNull
            }
            RpcMethods.JOB_CLEAR_ALL_ENDED -> {
                client.clearAllEndedJobs()
                JsonNull
            }
            RpcMethods.JOB_HISTORY -> ControlJson.encodeToJsonElement(client.getJobHistory(params.optInt("limit")))
            RpcMethods.JOB_CLEAN_SANDBOXES -> JsonPrimitive(client.cleanOrphanSandboxes())

            // Repositories
            RpcMethods.REPO_LIST -> ControlJson.encodeToJsonElement(client.listRepos(params.optString("typeFilter")))
            RpcMethods.REPO_ADD -> ControlJson.encodeToJsonElement(client.addRepo(params.reqString("urlOrPath")))
            RpcMethods.REPO_REMOVE -> {
                client.removeRepo(params.reqString("urlOrName"))
                JsonNull
            }
            RpcMethods.REPO_VALIDATE -> ControlJson.encodeToJsonElement(client.validateRepo(params.reqString("urlOrPath")))
            RpcMethods.REPO_REFRESH -> {
                client.refreshRepo(params.reqString("urlOrName"))
                JsonNull
            }
            RpcMethods.REPO_REFRESH_ALL -> {
                client.refreshAllRepos()
                JsonNull
            }
            RpcMethods.REPO_PLUGINS -> ControlJson.encodeToJsonElement(
                client.listRemotePlugins(params.optString("repoUrl"), params.optString("search"), params.optString("filter"))
            )
            RpcMethods.REPO_FLOWS -> ControlJson.encodeToJsonElement(
                client.listRemoteFlows(params.optString("repoUrl"), params.optString("search"), params.optString("filter"))
            )
            RpcMethods.REPO_CONFLICTS -> ControlJson.encodeToJsonElement(client.listRepoConflicts())
            RpcMethods.REPO_SET_OVERRIDE -> {
                client.setPackageSourceOverride(params.reqString("pkg"), params.reqString("repoUrl"))
                JsonNull
            }
            RpcMethods.REPO_INSTALL_FLOW -> {
                val policy = params.optString("conflictPolicy")?.let { raw ->
                    FlowConflictPolicy.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                } ?: FlowConflictPolicy.KEEP_IMPORTED
                ControlJson.encodeToJsonElement(
                    client.installRemoteFlow(params.reqString("flowName"), params.optString("repoUrl"), policy)
                )
            }

            // Interactive & GUI
            RpcMethods.INTERACTIVE_LIST -> ControlJson.encodeToJsonElement(client.listInteractiveTools(params.optString("pluginId")))
            RpcMethods.INTERACTIVE_LAUNCH -> {
                val initParams = params["initialParameters"]?.jsonObject ?: emptyMap()
                JsonPrimitive(
                    client.launchInteractiveTool(params.reqString("pluginId"), params.optString("capabilityName"), initParams)
                )
            }
            RpcMethods.GUI_FOCUS -> JsonPrimitive(client.focusGui())
            RpcMethods.GUI_NAVIGATE -> {
                val target = ControlJson.decodeFromJsonElement<GuiNavigationTarget>(
                    params["target"] ?: throw ToolkitException(ToolkitErrorCode.INVALID_PARAMS, "Missing 'target' parameter.")
                )
                JsonPrimitive(client.navigateGui(target))
            }

            // Settings
            RpcMethods.SETTINGS_LIST -> ControlJson.encodeToJsonElement(client.listSettings(params.optString("section")))
            RpcMethods.SETTINGS_GET -> ControlJson.encodeToJsonElement(client.getSetting(params.reqString("path")))
            RpcMethods.SETTINGS_SET -> ControlJson.encodeToJsonElement(
                client.setSetting(params.reqString("path"), params.reqString("rawValue"))
            )
            RpcMethods.SETTINGS_RESET -> ControlJson.encodeToJsonElement(client.resetSettings(params.optString("path")))
            RpcMethods.SETTINGS_FILE_ACCESS_GET -> ControlJson.encodeToJsonElement(client.getFileAccessConfig())
            RpcMethods.SETTINGS_FILE_ACCESS_SET -> ControlJson.encodeToJsonElement(
                client.setFileAccessConfig(ControlJson.decodeFromJsonElement<FileAccessConfigDto>(params))
            )
            RpcMethods.SETTINGS_SCRATCH_DISKS_LIST -> ControlJson.encodeToJsonElement(client.listScratchDisks())
            RpcMethods.SETTINGS_SCRATCH_DISKS_SET -> {
                val req = ControlJson.decodeFromJsonElement<ScratchDiskMutationRequest>(params)
                ControlJson.encodeToJsonElement(client.setScratchDisks(req.disks))
            }
            RpcMethods.SETTINGS_SCRATCH_DISKS_TEST -> ControlJson.encodeToJsonElement(client.testScratchDisks())
            RpcMethods.SETTINGS_STARTUP_GET -> ControlJson.encodeToJsonElement(client.getStartupConfig())
            RpcMethods.SETTINGS_STARTUP_SET -> ControlJson.encodeToJsonElement(
                client.setStartupConfig(params.reqBool("enabled"), params.optBool("minimized") ?: true)
            )

            // Dev
            RpcMethods.DEV_KEYGEN -> ControlJson.encodeToJsonElement(client.generateKeyPair())
            RpcMethods.DEV_VERIFY -> ControlJson.encodeToJsonElement(
                client.verifyJar(params.reqString("jarPath"), params.reqString("publicKeyBase64"))
            )

            else -> throw ToolkitException(ToolkitErrorCode.UNSUPPORTED, "Unknown RPC method: '${request.method}'.")
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    private fun JsonObject.optString(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.reqString(key: String): String =
        optString(key) ?: throw ToolkitException(ToolkitErrorCode.INVALID_PARAMS, "Missing required string parameter '$key'.")

    private fun JsonObject.optBool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.reqBool(key: String): Boolean =
        optBool(key) ?: throw ToolkitException(ToolkitErrorCode.INVALID_PARAMS, "Missing required boolean parameter '$key'.")

    private fun JsonObject.optInt(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.reqInt(key: String): Int =
        optInt(key) ?: throw ToolkitException(ToolkitErrorCode.INVALID_PARAMS, "Missing required integer parameter '$key'.")
}
