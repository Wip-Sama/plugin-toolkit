package org.wip.plugintoolkit.control.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Shared JSON serializer configuration for the NDJSON JSON-RPC 2.0 control plane.
 */
@OptIn(ExperimentalSerializationApi::class)
val ControlJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

/**
 * Standard JSON-RPC 2.0 request frame.
 */
@Serializable
data class JsonRpcRequest(
    val jsonrpc: String = JSON_RPC_VERSION,
    val id: Long,
    val method: String,
    val params: JsonElement? = null
)

/**
 * Standard JSON-RPC 2.0 error object with optional [ToolkitErrorCode] metadata in [data].
 */
@Serializable
data class JsonRpcError(
    val code: Int,
    val message: String,
    val data: JsonElement? = null
) {
    fun toToolkitException(): ToolkitException {
        val obj = runCatching { data?.jsonObject }.getOrNull()
        val errorCodeStr = obj?.get("errorCode")?.jsonPrimitive?.contentOrNull
        val details = obj?.get("details")?.jsonPrimitive?.contentOrNull
        val toolkitCode = errorCodeStr
            ?.let { raw -> ToolkitErrorCode.entries.firstOrNull { it.name == raw } }
            ?: defaultToolkitErrorCode(code)
        return ToolkitException(code = toolkitCode, message = message, details = details)
    }

    companion object {
        const val PARSE_ERROR = -32700
        const val INVALID_REQUEST = -32600
        const val METHOD_NOT_FOUND = -32601
        const val INVALID_PARAMS = -32602
        const val INTERNAL_ERROR = -32603
        const val UNAUTHORIZED_ERROR = -32001
        const val DOMAIN_ERROR_BASE = -32000

        fun fromToolkitException(ex: ToolkitException): JsonRpcError {
            val rpcCode = when (ex.code) {
                ToolkitErrorCode.INVALID_PARAMS -> INVALID_PARAMS
                ToolkitErrorCode.UNAUTHORIZED -> UNAUTHORIZED_ERROR
                ToolkitErrorCode.INTERNAL_ERROR -> INTERNAL_ERROR
                else -> DOMAIN_ERROR_BASE
            }
            val payload = buildJsonObject {
                put("errorCode", ex.code.name)
                ex.details?.let { put("details", it) }
            }
            return JsonRpcError(code = rpcCode, message = ex.message, data = payload)
        }

        private fun defaultToolkitErrorCode(rpcCode: Int): ToolkitErrorCode = when (rpcCode) {
            INVALID_PARAMS -> ToolkitErrorCode.INVALID_PARAMS
            UNAUTHORIZED_ERROR -> ToolkitErrorCode.UNAUTHORIZED
            METHOD_NOT_FOUND -> ToolkitErrorCode.UNSUPPORTED
            else -> ToolkitErrorCode.INTERNAL_ERROR
        }
    }
}

/**
 * Standard JSON-RPC 2.0 response frame.
 */
@Serializable
data class JsonRpcResponse(
    val jsonrpc: String = JSON_RPC_VERSION,
    val id: Long? = null,
    val result: JsonElement? = null,
    val error: JsonRpcError? = null
)

/**
 * Standard JSON-RPC 2.0 server-pushed notification frame (no `id`).
 */
@Serializable
data class JsonRpcNotification(
    val jsonrpc: String = JSON_RPC_VERSION,
    val method: String,
    val params: JsonElement? = null
)

const val JSON_RPC_VERSION: String = "2.0"

/**
 * Canonical `domain.action` method identifiers for the Local JSON-RPC 2.0 control plane.
 */
object RpcMethods {
    // RPC lifecycle & auth
    const val RPC_AUTHENTICATE = "rpc.authenticate"
    const val RPC_PING = "rpc.ping"

    // Notifications
    const val EVENT_JOB = "event.job"

    // System
    const val SYSTEM_STATUS = "system.status"
    const val SYSTEM_PATHS = "system.paths"
    const val SYSTEM_LOGS_LIST = "system.logsList"
    const val SYSTEM_LOGS_TAIL = "system.logsTail"
    const val SYSTEM_CACHE_STATUS = "system.cacheStatus"
    const val SYSTEM_CACHE_CLEAN = "system.cacheClean"
    const val SYSTEM_DOCTOR = "system.doctor"

    // Updates
    const val UPDATE_CHECK = "update.check"
    const val UPDATE_INSTALL = "update.install"

    // Plugins
    const val PLUGIN_LIST = "plugin.list"
    const val PLUGIN_INFO = "plugin.info"
    const val PLUGIN_MANIFEST = "plugin.manifest"
    const val PLUGIN_INSTALL_LOCAL = "plugin.installLocal"
    const val PLUGIN_INSTALL_REMOTE = "plugin.installRemote"
    const val PLUGIN_UNINSTALL = "plugin.uninstall"
    const val PLUGIN_UPDATE = "plugin.update"
    const val PLUGIN_SET_ENABLED = "plugin.setEnabled"
    const val PLUGIN_LOAD = "plugin.load"
    const val PLUGIN_UNLOAD = "plugin.unload"
    const val PLUGIN_RELOAD = "plugin.reload"
    const val PLUGIN_RELOAD_ALL = "plugin.reloadAll"
    const val PLUGIN_VALIDATE = "plugin.validate"
    const val PLUGIN_SETUP = "plugin.setup"
    const val PLUGIN_RESCAN = "plugin.rescan"
    const val PLUGIN_LOCKS = "plugin.locks"
    const val PLUGIN_REFRESH_LOCKS = "plugin.refreshLocks"
    const val PLUGIN_CHANGELOG = "plugin.changelog"
    const val PLUGIN_ACTIONS = "plugin.actions"
    const val PLUGIN_RUN_ACTION = "plugin.runAction"
    const val PLUGIN_FOLDERS_LIST = "plugin.foldersList"
    const val PLUGIN_FOLDERS_ADD = "plugin.foldersAdd"
    const val PLUGIN_FOLDERS_REMOVE = "plugin.foldersRemove"
    const val PLUGIN_SETTINGS_GET = "plugin.settingsGet"
    const val PLUGIN_SETTINGS_SET = "plugin.settingsSet"
    const val PLUGIN_SETTINGS_CLEAR = "plugin.settingsClear"

    // Capabilities
    const val CAPABILITY_LIST = "capability.list"
    const val CAPABILITY_INFO = "capability.info"
    const val CAPABILITY_SCHEMA = "capability.schema"
    const val CAPABILITY_ESTIMATE = "capability.estimate"
    const val CAPABILITY_RUN = "capability.run"
    const val CAPABILITY_DEFAULTS_GET = "capability.defaultsGet"
    const val CAPABILITY_DEFAULTS_SET = "capability.defaultsSet"
    const val CAPABILITY_DEFAULTS_SET_GLOBAL = "capability.defaultsSetGlobal"
    const val CAPABILITY_DEFAULTS_CLEAR = "capability.defaultsClear"
    const val CAPABILITY_SET_MAX_CONCURRENCY = "capability.setMaxConcurrency"

    // Flows
    const val FLOW_LIST = "flow.list"
    const val FLOW_INFO = "flow.info"
    const val FLOW_SCHEMA = "flow.schema"
    const val FLOW_ESTIMATE = "flow.estimate"
    const val FLOW_RUN = "flow.run"
    const val FLOW_RESTART = "flow.restart"
    const val FLOW_CREATE = "flow.create"
    const val FLOW_RENAME = "flow.rename"
    const val FLOW_DELETE = "flow.delete"
    const val FLOW_UPDATE_METADATA = "flow.updateMetadata"
    const val FLOW_SET_MAX_CONCURRENCY = "flow.setMaxConcurrency"
    const val FLOW_VALIDATE = "flow.validate"
    const val FLOW_HEAL = "flow.heal"
    const val FLOW_MIGRATE = "flow.migrate"
    const val FLOW_EXPORT = "flow.export"
    const val FLOW_IMPORT = "flow.import"
    const val FLOW_DEFAULTS_GET = "flow.defaultsGet"
    const val FLOW_DEFAULTS_SET = "flow.defaultsSet"
    const val FLOW_DEFAULTS_CLEAR = "flow.defaultsClear"

    // Jobs
    const val JOB_LIST = "job.list"
    const val JOB_GET = "job.get"
    const val JOB_LOGS = "job.logs"
    const val JOB_METRICS = "job.metrics"
    const val JOB_REPORT = "job.report"
    const val JOB_WATCH = "job.watch"
    const val JOB_UNWATCH = "job.unwatch"
    const val JOB_CANCEL = "job.cancel"
    const val JOB_PAUSE = "job.pause"
    const val JOB_RESUME = "job.resume"
    const val JOB_RESTART = "job.restart"
    const val JOB_REORDER = "job.reorder"
    const val JOB_CLEAR_ENDED = "job.clearEnded"
    const val JOB_CLEAR_ALL_ENDED = "job.clearAllEnded"
    const val JOB_HISTORY = "job.history"
    const val JOB_CLEAN_SANDBOXES = "job.cleanSandboxes"
    const val JOB_CLEAR_TIME_ESTIMATES = "job.clearTimeEstimates"

    // Repositories
    const val REPO_LIST = "repo.list"
    const val REPO_ADD = "repo.add"
    const val REPO_REMOVE = "repo.remove"
    const val REPO_VALIDATE = "repo.validate"
    const val REPO_REFRESH = "repo.refresh"
    const val REPO_REFRESH_ALL = "repo.refreshAll"
    const val REPO_PLUGINS = "repo.plugins"
    const val REPO_FLOWS = "repo.flows"
    const val REPO_CONFLICTS = "repo.conflicts"
    const val REPO_SET_OVERRIDE = "repo.setOverride"
    const val REPO_INSTALL_FLOW = "repo.installFlow"

    // Interactive & GUI
    const val INTERACTIVE_LIST = "interactive.list"
    const val INTERACTIVE_LAUNCH = "interactive.launch"
    const val GUI_FOCUS = "gui.focus"
    const val GUI_NAVIGATE = "gui.navigate"

    // Settings
    const val SETTINGS_LIST = "settings.list"
    const val SETTINGS_GET = "settings.get"
    const val SETTINGS_SET = "settings.set"
    const val SETTINGS_RESET = "settings.reset"
    const val SETTINGS_FILE_ACCESS_GET = "settings.fileAccessGet"
    const val SETTINGS_FILE_ACCESS_SET = "settings.fileAccessSet"
    const val SETTINGS_SCRATCH_DISKS_LIST = "settings.scratchDisksList"
    const val SETTINGS_SCRATCH_DISKS_SET = "settings.scratchDisksSet"
    const val SETTINGS_SCRATCH_DISKS_TEST = "settings.scratchDisksTest"
    const val SETTINGS_STARTUP_GET = "settings.startupGet"
    const val SETTINGS_STARTUP_SET = "settings.startupSet"

    // Dev utilities
    const val DEV_KEYGEN = "dev.keygen"
    const val DEV_VERIFY = "dev.verify"
}

/**
 * Payload sent for [RpcMethods.RPC_AUTHENTICATE].
 */
@Serializable
data class AuthRequest(
    val token: String,
    val clientName: String = "ptk-cli",
    val clientVersion: String = "",
    val protocolVersion: Int = 2
)

/**
 * Response payload returned by [RpcMethods.RPC_AUTHENTICATE].
 */
@Serializable
data class AuthResponse(
    val authenticated: Boolean,
    val protocolVersion: Int = 2,
    val appVersion: String = "",
    val ownerType: String = "DESKTOP"
)
