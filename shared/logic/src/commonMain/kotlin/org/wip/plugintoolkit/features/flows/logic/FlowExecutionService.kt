package org.wip.plugintoolkit.features.flows.logic

import co.touchlab.kermit.Logger
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.SemanticType
import org.wip.plugintoolkit.api.parseSemanticTypes
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.NodeSerializationUtils
import org.wip.plugintoolkit.features.flows.model.PortConstraints
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.utils.SettingsUtils
import kotlin.time.Clock

/**
 * Describes an externally supplied input parameter for a [Flow] (boundary input node or unconnected load/save node).
 */
@Serializable
data class FlowInputDescriptor(
    val key: String,
    val nodeId: Long,
    val portId: String,
    val portName: String,
    val dataType: DataType,
    val semanticTypes: List<SemanticType> = emptyList(),
    val constraints: PortConstraints? = null,
    val isRequired: Boolean = true,
    val defaultValue: JsonElement? = null
)

/**
 * Headless orchestration service for discovering flow inputs, resolving parameter keys,
 * validating/enqueueing/restarting flows, and persisting flow defaults.
 *
 * Shared by the Desktop GUI (`FlowViewModel`), CLI, and future TUI/MCP frontends.
 */
class FlowExecutionService(
    private val flowRepository: FlowRepository,
    private val jobManager: JobManager,
    private val lockTracker: ReactiveCapabilityLockTracker? = null
) {
    /**
     * Discovers all external inputs for [flow], matching the exact convention used by `FlowRunnerView`:
     * - [Node.FlowInputNode] boundary inputs (with inferred type & semantic types)
     * - Unconnected `load` (`file_path`), `save` (`file_path`), and `save_file`/`save_folder` (`destination_folder`) system nodes.
     */
    fun discoverFlowInputs(flow: Flow): List<FlowInputDescriptor> {
        return flow.nodes.flatMap { node ->
            when (node) {
                is Node.FlowInputNode -> {
                    val outPort = node.outputs.firstOrNull() ?: return@flatMap emptyList()
                    val inferredType = flow.getInferredDataTypeForOutput(node.id, outPort.id, outPort.dataType)
                    val connection = flow.connections.find {
                        it.sourceNodeId == node.id && it.sourcePortId == outPort.id
                    }
                    val targetNode = flow.nodes.find { it.id == connection?.targetNodeId }
                    val inferredSemanticTypes = outPort.semanticTypes.ifEmpty {
                        targetNode?.inputs?.find { it.id == connection?.targetPortId }?.semanticTypes ?: emptyList()
                    }
                    val key = "${node.id}_${outPort.id}"
                    val defaultElement = flow.defaultValues[key]
                        ?: flow.defaultValues["${node.id}"]
                        ?: node.defaultValue?.let { NodeSerializationUtils.anyToJsonElement(it) }

                    listOf(
                        FlowInputDescriptor(
                            key = key,
                            nodeId = node.id,
                            portId = outPort.id,
                            portName = outPort.name,
                            dataType = inferredType,
                            semanticTypes = inferredSemanticTypes,
                            constraints = node.constraints,
                            isRequired = node.isRequired,
                            defaultValue = defaultElement
                        )
                    )
                }

                is Node.SystemNode -> when (node.systemAction.lowercase()) {
                    "load" -> {
                        val filePort = node.inputs.find { it.id == "file_path" } ?: return@flatMap emptyList()
                        val isConnected = flow.connections.any {
                            it.targetNodeId == node.id && it.targetPortId == filePort.id
                        }
                        if (isConnected) emptyList() else {
                            val key = "${node.id}_${filePort.id}"
                            val defaultVal = flow.defaultValues[key]
                                ?: filePort.value?.let { NodeSerializationUtils.anyToJsonElement(it) }
                                ?: filePort.defaultValue?.let { NodeSerializationUtils.anyToJsonElement(it) }
                            listOf(
                                FlowInputDescriptor(
                                    key = key,
                                    nodeId = node.id,
                                    portId = filePort.id,
                                    portName = "${node.title} -> File Path",
                                    dataType = filePort.dataType,
                                    semanticTypes = filePort.semanticTypes.ifEmpty { parseSemanticTypes("path/file") },
                                    constraints = filePort.constraints,
                                    isRequired = true,
                                    defaultValue = defaultVal
                                )
                            )
                        }
                    }

                    "save" -> {
                        val filePort = node.inputs.find { it.id == "file_path" } ?: return@flatMap emptyList()
                        val isConnected = flow.connections.any {
                            it.targetNodeId == node.id && it.targetPortId == filePort.id
                        }
                        if (isConnected) emptyList() else {
                            val key = "${node.id}_${filePort.id}"
                            val defaultVal = flow.defaultValues[key]
                                ?: filePort.value?.let { NodeSerializationUtils.anyToJsonElement(it) }
                                ?: filePort.defaultValue?.let { NodeSerializationUtils.anyToJsonElement(it) }
                            listOf(
                                FlowInputDescriptor(
                                    key = key,
                                    nodeId = node.id,
                                    portId = filePort.id,
                                    portName = "${node.title} -> File Path",
                                    dataType = filePort.dataType,
                                    semanticTypes = filePort.semanticTypes.ifEmpty { parseSemanticTypes("file") },
                                    constraints = filePort.constraints,
                                    isRequired = true,
                                    defaultValue = defaultVal
                                )
                            )
                        }
                    }

                    "save_file", "save_folder" -> {
                        val destPort = node.inputs.find { it.id == "destination_folder" } ?: return@flatMap emptyList()
                        val isConnected = flow.connections.any {
                            it.targetNodeId == node.id && it.targetPortId == destPort.id
                        }
                        if (isConnected) emptyList() else {
                            val key = "${node.id}_${destPort.id}"
                            val defaultVal = flow.defaultValues[key]
                                ?: destPort.value?.let { NodeSerializationUtils.anyToJsonElement(it) }
                                ?: destPort.defaultValue?.let { NodeSerializationUtils.anyToJsonElement(it) }
                            listOf(
                                FlowInputDescriptor(
                                    key = key,
                                    nodeId = node.id,
                                    portId = destPort.id,
                                    portName = "${node.title} -> Destination Folder",
                                    dataType = destPort.dataType,
                                    semanticTypes = destPort.semanticTypes.ifEmpty { parseSemanticTypes("path") },
                                    constraints = destPort.constraints,
                                    isRequired = true,
                                    defaultValue = defaultVal
                                )
                            )
                        }
                    }

                    else -> emptyList()
                }

                else -> emptyList()
            }
        }
    }

    /**
     * Resolves parameter keys passed by callers:
     * - Exact `nodeId_portId` keys pass through directly.
     * - Human-readable `portName` keys (case-sensitive first, then case-insensitive) map to the matching `nodeId_portId`
     *   if unambiguous; otherwise returns a failure listing the ambiguous keys.
     */
    fun resolveParameterKeys(flow: Flow, rawParams: Map<String, String>): Result<Map<String, String>> {
        val inputs = discoverFlowInputs(flow)
        val byKey = inputs.associateBy { it.key }
        val resolved = linkedMapOf<String, String>()

        for ((rawKey, value) in rawParams) {
            if (rawKey in byKey || rawKey.contains("_") && rawKey.substringBefore("_").toLongOrNull() != null) {
                resolved[rawKey] = value
                continue
            }

            val exactMatches = inputs.filter { it.portName == rawKey }
            val matches = exactMatches.ifEmpty {
                inputs.filter { it.portName.equals(rawKey, ignoreCase = true) }
            }

            when (matches.size) {
                0 -> {
                    val available = inputs.joinToString(", ") { "${it.portName} (${it.key})" }
                    return Result.failure(
                        IllegalArgumentException(
                            "Unknown flow parameter '$rawKey' for flow '${flow.name}'. Available inputs: $available"
                        )
                    )
                }
                1 -> resolved[matches.first().key] = value
                else -> {
                    val candidates = matches.joinToString(", ") { it.key }
                    return Result.failure(
                        IllegalArgumentException(
                            "Ambiguous flow parameter name '$rawKey' in flow '${flow.name}'. " +
                                "Please use one of the explicit keys: $candidates"
                        )
                    )
                }
            }
        }
        return Result.success(resolved)
    }

    /**
     * Coerces raw string flow parameters keyed by `nodeId_portId` into typed [JsonElement] values.
     */
    fun coerceFlowParameters(flow: Flow, parameterValues: Map<String, String>): Map<String, JsonElement> =
        Companion.coerceFlowParameters(flow, parameterValues)

    /**
     * Validates readiness and locks for [flow], coerces [parameterValues], and enqueues a flow [BackgroundJob].
     */
    fun enqueueFlow(
        flow: Flow,
        parameterValues: Map<String, String>,
        saveResults: Boolean = true,
        activeCapabilities: Set<String>? = null
    ): Result<BackgroundJob> {
        val capabilities = activeCapabilities ?: PluginLoader.getPlugins()
            .mapNotNull { it.getManifest().getOrNull() }
            .flatMap { it.capabilities }
            .filter { !it.isInteractive && it.context != CapabilityContext.INTERACTIVE_ONLY }
            .map { it.name }
            .toSet()

        if (flow.isBroken(capabilities)) {
            val message = "Cannot execute flow '${flow.name}': Flow contains broken or unready nodes."
            Logger.e { message }
            return Result.failure(IllegalStateException(message))
        }

        val lockValidation = lockTracker?.validateFlowForExecution(flow)
        if (lockValidation != null && lockValidation.isFailure) {
            val error = lockValidation.exceptionOrNull()
                ?: IllegalStateException("Flow '${flow.name}' contains locked capabilities.")
            Logger.e { "Failed to execute flow '${flow.name}': ${error.message}" }
            return Result.failure(error)
        }

        val jobId = "flow-${flow.name.replace(" ", "_")}-${Clock.System.now().toEpochMilliseconds()}"
        val params = coerceFlowParameters(flow, parameterValues)

        val job = BackgroundJob(
            id = jobId,
            name = "Flow: ${flow.name}",
            type = JobType.Flow,
            status = JobStatus.Queued,
            pluginId = "system",
            capabilityName = flow.name,
            parameters = params,
            keepResult = saveResults,
            isPausable = true,
            maxConcurrentExecutions = flow.maxConcurrentExecutions
        )

        Logger.i { "FlowExecutionService: Enqueueing flow '${flow.name}' as job '$jobId'" }
        jobManager.enqueueJob(job)
        return Result.success(job)
    }

    /**
     * Cancels any paused jobs for [flow] and enqueues a fresh execution.
     */
    suspend fun restartFlow(
        flow: Flow,
        parameterValues: Map<String, String>,
        saveResults: Boolean = true
    ): Result<BackgroundJob> {
        val existingPaused = jobManager.jobs.value.filter {
            it.type == JobType.Flow && it.capabilityName == flow.name && it.status == JobStatus.Paused
        }
        existingPaused.forEach { jobManager.cancelJob(it.id, force = true) }
        return enqueueFlow(flow, parameterValues, saveResults)
    }

    /**
     * Saves default input values onto [flow] and persists it through [flowRepository].
     */
    fun saveFlowDefaults(flow: Flow, parameterValues: Map<String, String>): Result<Flow> =
        Companion.saveFlowDefaults(flowRepository, flow, parameterValues)

    /**
     * Clears persisted default values from [flow].
     */
    fun clearFlowDefaults(flow: Flow): Result<Flow> =
        Companion.clearFlowDefaults(flowRepository, flow)

    /**
     * Cancels any active jobs associated with [flowName] and deletes the flow if not locked.
     */
    suspend fun deleteFlowAndCancelJobs(flowName: String): Result<Unit> {
        if (flowRepository.isFlowLocked(flowName)) {
            return Result.failure(
                FlowReadOnlyViolationException(
                    flowName,
                    "Flow is currently executing or utilized by an active job."
                )
            )
        }
        return try {
            val relatedJobs = jobManager.jobs.value.filter {
                it.type == JobType.Flow && it.capabilityName == flowName
            }
            relatedJobs.forEach { jobManager.cancelJob(it.id, force = true) }
            flowRepository.deleteFlow(flowName)
            Logger.i { "FlowExecutionService: Deleted flow '$flowName'" }
            Result.success(Unit)
        } catch (e: FlowReadOnlyViolationException) {
            Result.failure(e)
        }
    }

    companion object {
        /**
         * Coerces raw string flow parameters keyed by `nodeId_portId` into typed [JsonElement] values.
         */
        fun coerceFlowParameters(flow: Flow, parameterValues: Map<String, String>): Map<String, JsonElement> {
            val params = mutableMapOf<String, JsonElement>()
            parameterValues.forEach { (key, value) ->
                val parts = key.split("_", limit = 2)
                val nodeId = parts[0].toLongOrNull()
                val portId = parts.getOrNull(1)
                val node = flow.nodes.find { it.id == nodeId }

                val dataType = when (node) {
                    is Node.FlowInputNode -> {
                        val outPort = node.outputs.firstOrNull()
                        if (outPort != null) {
                            flow.getInferredDataTypeForOutput(node.id, outPort.id, outPort.dataType)
                        } else {
                            DataType.Primitive(PrimitiveType.ANY)
                        }
                    }

                    is Node.SystemNode -> {
                        val targetPort = if (portId != null) node.inputs.find { it.id == portId } else node.inputs.firstOrNull()
                        targetPort?.dataType ?: DataType.Primitive(PrimitiveType.ANY)
                    }

                    else -> DataType.Primitive(PrimitiveType.ANY)
                }

                params[key] = SettingsUtils.stringToJson(value, dataType)
            }
            return params
        }

        /**
         * Saves default input values onto [flow] and persists it through [flowRepository].
         */
        fun saveFlowDefaults(
            flowRepository: FlowRepository,
            flow: Flow,
            parameterValues: Map<String, String>
        ): Result<Flow> {
            if (flowRepository.isFlowLocked(flow.name)) {
                return Result.failure(
                    FlowReadOnlyViolationException(flow.name, "Flow is currently executing or locked.")
                )
            }

            val updatedDefaults = coerceFlowParameters(flow, parameterValues)
            val updatedNodes = flow.nodes.map { node ->
                when (node) {
                    is Node.FlowInputNode -> {
                        val outPort = node.outputs.firstOrNull()
                        val portKey = "${node.id}_${outPort?.id}"
                        val newVal = updatedDefaults[portKey] ?: updatedDefaults["${node.id}"]
                        if (newVal != null) {
                            node.copy(defaultValue = NodeSerializationUtils.anyToJsonElement(newVal))
                        } else {
                            node
                        }
                    }

                    is Node.SystemNode -> {
                        val updatedInputs = node.inputs.map { input ->
                            val portKey = "${node.id}_${input.id}"
                            val newVal = updatedDefaults[portKey]
                            if (newVal != null) {
                                input.copy(defaultValue = NodeSerializationUtils.anyToJsonElement(newVal))
                            } else {
                                input
                            }
                        }
                        node.copy(inputs = updatedInputs)
                    }

                    else -> node
                }
            }

            val updatedFlow = flow.copy(defaultValues = updatedDefaults, nodes = updatedNodes)
            return try {
                flowRepository.saveFlow(updatedFlow)
                Logger.i { "FlowExecutionService: Saved ${updatedDefaults.size} default(s) for flow '${flow.name}'" }
                Result.success(updatedFlow)
            } catch (e: FlowReadOnlyViolationException) {
                Result.failure(e)
            }
        }

        /**
         * Clears persisted default values from [flow].
         */
        fun clearFlowDefaults(flowRepository: FlowRepository, flow: Flow): Result<Flow> {
            if (flowRepository.isFlowLocked(flow.name)) {
                return Result.failure(
                    FlowReadOnlyViolationException(flow.name, "Flow is currently executing or locked.")
                )
            }
            val updatedFlow = flow.copy(defaultValues = emptyMap())
            return try {
                flowRepository.saveFlow(updatedFlow)
                Logger.i { "FlowExecutionService: Cleared default values for flow '${flow.name}'" }
                Result.success(updatedFlow)
            } catch (e: FlowReadOnlyViolationException) {
                Result.failure(e)
            }
        }
    }
}
