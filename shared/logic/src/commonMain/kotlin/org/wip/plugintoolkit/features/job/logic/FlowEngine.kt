package org.wip.plugintoolkit.features.job.logic

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.JobHandle
import org.wip.plugintoolkit.api.ParameterRole
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginRequest
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.ProgressDisplayMode
import org.wip.plugintoolkit.core.utils.DefaultSemanticRegistry
import org.wip.plugintoolkit.core.utils.SemanticRegistry
import org.wip.plugintoolkit.features.flows.logic.PathPatternResolver
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.model.TimingSample
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleCoordinator
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.utils.CapabilityLockStatus
import org.wip.plugintoolkit.features.plugin.utils.CapabilityLockUtils
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.TimeSource

internal val FlowJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal suspend fun loadFlowDefinition(
    appDataDir: String,
    flowName: String,
    missingErrorPrefix: String = "Flow definition file not found",
    useFileNameInError: Boolean = false
): Flow = withContext(Dispatchers.IO) {
    val safeName = flowName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
    val file = Path("$appDataDir/flows/$safeName.json")
    if (!SystemFileSystem.exists(file)) {
        val label = if (useFileNameInError) file.name else flowName
        throw Exception("$missingErrorPrefix: $label")
    }
    val content = SystemFileSystem.source(file).buffered().use { it.readString() }
    FlowJson.decodeFromString(Flow.serializer(), content)
}

class FlowEngine(
    private val manager: JobManager,
    private val executorRegistry: SystemNodeExecutorRegistry,
    private val pluginManager: PluginManager,
    private val lifecycleCoordinator: PluginLifecycleCoordinator?,
    private val workerScope: CoroutineScope,
    private val settingsRepository: SettingsRepository = manager.settingsRepository,
    private val settingsPersistence: SettingsPersistence = settingsRepository.persistence,
    private val scratchDiskManager: ScratchDiskManager = manager.scratchDiskManager,
    private val timingHistoryRepository: TimingHistoryRepository? = null,
    private val timeEstimationService: TimeEstimationService? = null,
    private val semanticRegistry: SemanticRegistry = DefaultSemanticRegistry()
) {

    private class GraphExecutionControl(initialPaused: Boolean) {
        @Volatile
        var pauseRequested: Boolean = initialPaused

        @Volatile
        var activeCapabilityHandle: JobHandle? = null
    }

    suspend fun executeFlowJob(job: BackgroundJob) {
        val jobExecution = currentCoroutineContext()[kotlinx.coroutines.Job]!!
        val initialControl = GraphExecutionControl(initialPaused = false)
        manager.registerJobHandle(job.id, object : JobHandle {
            override suspend fun awaitResult(): ExecutionResult =
                ExecutionResult.Success(org.wip.plugintoolkit.api.PluginResponse(kotlinx.serialization.json.JsonPrimitive("Flow Completed")))
            override fun pause() {
                initialControl.pauseRequested = true
            }
            override fun cancel(force: Boolean) {
                jobExecution.cancel()
            }
        })
        manager.addJobLog(job.id, "Starting flow execution for '${job.capabilityName}'...")
        manager.updateJobProgress(job.id, 0.0f)

        val appDataDir = settingsPersistence.getSettingsDir()
        val flow = loadFlowDefinition(
            appDataDir = appDataDir,
            flowName = job.capabilityName,
            missingErrorPrefix = "Flow definition file not found",
            useFileNameInError = true
        )

        manager.addJobLog(
            job.id,
            "Loaded flow '${flow.name}' with ${flow.nodes.size} nodes and ${flow.connections.size} connections."
        )

        val isPauseRequested = {
            initialControl.pauseRequested || manager.jobs.value.find { it.id == job.id }?.status == JobStatus.PauseRequested
        }
        val outputFileStr = job.parameters["-1_flow_output_file"]?.let { param ->
            try {
                val primitive = param as? JsonPrimitive
                if (primitive != null && primitive.isString) primitive.content else null
            } catch (e: Exception) {
                null
            }
        }
        try {
            if (!outputFileStr.isNullOrBlank() && job.keepResult) {
                val extSettings = runCatching { settingsRepository.settings.value.extensions }.getOrNull()
                val jobSandboxDir = runCatching {
                    scratchDiskManager.getJobSandboxDir(job.id, job.scratchDir)
                }.getOrNull()
                try {
                    withContext(Dispatchers.IO) {
                        FlowFilePathSecurity.resolveAndValidatePath(
                            rawPath = outputFileStr,
                            appDataDir = appDataDir,
                            workspaceDir = FlowFilePathSecurity.resolveWorkspaceDir(appDataDir),
                            extensionSettings = extSettings,
                            jobSandboxDir = jobSandboxDir,
                            operation = "flow output file (-1_flow_output_file)"
                        )
                    }
                } catch (e: SecurityException) {
                    manager.addJobLog(
                        job.id,
                        "Security error: denied flow output path '$outputFileStr': ${e.message}",
                        "ERROR"
                    )
                    throw e
                }
            }

            val jsonOutputs = executeGraph(
                flow = flow,
                job = job,
                appDataDir = appDataDir,
                initialParameters = job.parameters,
                isRoot = true,
                resumeStateOverride = job.resumeState as? JsonObject,
                depth = 0,
                initialPauseRequested = initialControl.pauseRequested,
                isPauseRequested = isPauseRequested,
                rootJobId = job.id
            )
            val finalJson = toJsonElement(jsonOutputs).toString()
            if (!outputFileStr.isNullOrBlank() && job.keepResult) {
                val extSettings = runCatching { settingsRepository.settings.value.extensions }.getOrNull()
                val jobSandboxDir = runCatching {
                    scratchDiskManager.getJobSandboxDir(job.id, job.scratchDir)
                }.getOrNull()
                try {
                    val savedPath = withContext(Dispatchers.IO) {
                        FlowFilePathSecurity.writeValidatedOutputFile(
                            outputFilePath = outputFileStr,
                            content = finalJson,
                            appDataDir = appDataDir,
                            extensionSettings = extSettings,
                            jobSandboxDir = jobSandboxDir,
                            operation = "flow output file (-1_flow_output_file)"
                        )
                    }
                    manager.addJobLog(job.id, "Flow result saved to: $savedPath")
                } catch (e: SecurityException) {
                    manager.addJobLog(
                        job.id,
                        "Security error: denied flow output path '$outputFileStr': ${e.message}",
                        "ERROR"
                    )
                    throw e
                } catch (e: Exception) {
                    manager.addJobLog(job.id, "Warning: Failed to save flow result to $outputFileStr: ${e.message}")
                }
            }

            val outputSummary = formatFlowOutputSummary(jsonOutputs, finalJson)
            manager.addJobLog(job.id, "Flow executed successfully. $outputSummary", "INFO")
            Logger.d {
                val debugPayloadCap = resolveDebugPayloadCap()
                val cappedPayload = if (finalJson.length > debugPayloadCap) {
                    finalJson.take(debugPayloadCap) + "... [truncated, ${finalJson.length} chars total]"
                } else {
                    finalJson
                }
                "[${job.id}] Flow final output payload: $cappedPayload"
            }
            val executionCompletedAt = Clock.System.now()
            val preparedFlowTiming = prepareVerifiedFlowTiming(job, flow, appDataDir)
            manager.tryCompleteJob(
                jobId = job.id,
                result = finalJson,
                completedAt = executionCompletedAt,
                onBeforePublishCompleted = { finishedJob ->
                    preparedFlowTiming?.let { (inputSize, fingerprint) ->
                        recordPreparedFlowTimingSample(
                            finishedJob = finishedJob,
                            flowName = flow.name,
                            inputSize = inputSize,
                            fingerprint = fingerprint
                        )
                    }
                }
            )
            lifecycleCoordinator?.onLifecycleJobCompleted(job)
        } catch (e: PauseFlowException) {
            manager.addJobLog(job.id, "Flow requested pause mid-work.")
            manager.tryPauseJob(job.id, e.resumeState as JsonObject)
        } catch (e: FlowExecutionFailureException) {
            manager.addJobLog(job.id, "Flow failed at node '${e.nodeTitle}': ${e.message}")
            manager.tryFailJob(job.id, e.message, resumeState = e.resumeState)
            lifecycleCoordinator?.onLifecycleJobFailed(job, e.message)
            throw e
        } catch (e: CancellationException) {
            throw e
        } finally {
            withContext(NonCancellable) {
                manager.unregisterJobHandle(job.id)
            }
        }
    }

    internal suspend fun executeSubFlowRecursively(
        flow: org.wip.plugintoolkit.features.flows.model.Flow,
        job: BackgroundJob,
        appDataDir: String,
        resumeStateOverride: JsonObject? = null,
        depth: Int = 0,
        isPauseRequested: () -> Boolean = { false },
        rootJobId: String = job.id
    ): Map<String, Any?> {
        if (depth > 50) throw Exception("StackOverflow prevention: Subflow recursion depth exceeded 50.")
        return executeGraph(
            flow = flow,
            job = job,
            appDataDir = appDataDir,
            initialParameters = job.parameters,
            isRoot = false,
            resumeStateOverride = resumeStateOverride,
            depth = depth,
            initialPauseRequested = false,
            isPauseRequested = isPauseRequested,
            rootJobId = rootJobId
        )
    }

    private suspend fun executeGraph(
        flow: org.wip.plugintoolkit.features.flows.model.Flow,
        job: BackgroundJob,
        appDataDir: String,
        initialParameters: Map<String, JsonElement>,
        isRoot: Boolean,
        resumeStateOverride: JsonObject?,
        depth: Int,
        initialPauseRequested: Boolean = false,
        isPauseRequested: () -> Boolean = { false },
        rootJobId: String = job.id
    ): Map<String, Any?> {
        val runtimeInferred = FlowTypeInferenceCache.getOrCreate(flow) { runRuntimeTypeInference(flow) }
        val nodesById = flow.nodes.associateBy { it.id }
        val effectiveConnections = flow.getEffectiveConnections()
        val sourcelessConnections = flow.getSourcelessInputConnections()
        if (sourcelessConnections.isNotEmpty()) {
            throw IllegalStateException(
                "Cannot execute flow '${flow.name}': One or more input ports are connected to open wires without a source output port."
            )
        }
        val connectionsByTarget = effectiveConnections.groupBy { Pair(it.targetNodeId, it.targetPortId) }
        val connectionsBySource = effectiveConnections.groupBy { Pair(it.sourceNodeId, it.sourcePortId) }

        val computedValues = mutableMapOf<Pair<Long, String>, Any?>()
        val flowOutputs = mutableMapOf<String, Any?>()

        fun getInputValue(nodeId: Long, portId: String, defaultValue: Any?): Any? {
            val conns = connectionsByTarget[Pair(nodeId, portId)]
            if (!conns.isNullOrEmpty()) {
                val sortedConns = conns.sortedBy { it.orderIndex ?: 0 }
                val targetNode = nodesById[nodeId]
                val targetPort = targetNode?.inputs?.find { it.id == portId }

                if (targetPort?.dataType is DataType.Array) {
                    val results = sortedConns.map { conn ->
                        val raw = computedValues[Pair(conn.sourceNodeId, conn.sourcePortId)]
                        if (raw is JsonElement) fromJsonElement(raw) else raw
                    }
                    return results.flatMap {
                        it as? List<*> ?: listOf(it)
                    }
                } else {
                    val conn = sortedConns.first()
                    val raw = computedValues[Pair(conn.sourceNodeId, conn.sourcePortId)]
                    return if (raw is JsonElement) fromJsonElement(raw) else raw
                }
            } else {
                val hasPhysicalConn = flow.connections.any { it.targetNodeId == nodeId && it.targetPortId == portId }
                if (hasPhysicalConn) {
                    throw IllegalStateException(
                        "Cannot resolve input value for node $nodeId port '$portId': Port is wired to a connection but no source output port provides data."
                    )
                }
                val overrideKey = "${nodeId}_${portId}"
                val overrideVal = initialParameters[overrideKey] ?: flow.defaultValues[overrideKey]
                if (overrideVal != null) {
                    return fromJsonElement(overrideVal)
                }

                val node = nodesById[nodeId] ?: return defaultValue
                val port = node.inputs.find { it.id == portId }
                val rawValue = port?.value
                val rawDefault = port?.defaultValue

                val isStringPort =
                    port?.dataType is DataType.Primitive && port.dataType.primitiveType == PrimitiveType.STRING
                val isRawValueEmptyString =
                    (rawValue is JsonPrimitive && rawValue.isString && rawValue.content.isEmpty()) || (rawValue is String && rawValue.isEmpty())
                val isRawDefaultEmptyString =
                    (rawDefault is JsonPrimitive && rawDefault.isString && rawDefault.content.isEmpty()) || (rawDefault is String && rawDefault.isEmpty())

                val raw = if (rawValue != null && rawValue !is JsonNull && (isStringPort || !isRawValueEmptyString)) {
                    rawValue
                } else if (rawDefault != null && rawDefault !is JsonNull && (isStringPort || !isRawDefaultEmptyString)) {
                    rawDefault
                } else {
                    defaultValue
                }

                return if (raw is JsonElement) fromJsonElement(raw) else raw
            }
        }

        val inDegree = mutableMapOf<Long, Int>()
        val adj = mutableMapOf<Long, MutableList<Long>>()
        flow.nodes.forEach { node ->
            inDegree[node.id] = 0
            adj[node.id] = mutableListOf()
        }
        effectiveConnections.forEach { conn ->
            if (inDegree.containsKey(conn.targetNodeId) && inDegree.containsKey(conn.sourceNodeId)) {
                adj[conn.sourceNodeId]?.add(conn.targetNodeId)
                inDegree[conn.targetNodeId] = (inDegree[conn.targetNodeId] ?: 0) + 1
            }
        }
        val queue = ArrayDeque<Long>()
        flow.nodes.forEach { node ->
            if (inDegree[node.id] == 0) {
                queue.addLast(node.id)
            }
        }
        val executionOrder = mutableListOf<Long>()
        while (queue.isNotEmpty()) {
            kotlinx.coroutines.yield()
            val nodeId = queue.removeFirst()
            executionOrder.add(nodeId)
            adj[nodeId]?.forEach { neighbor ->
                inDegree[neighbor] = (inDegree[neighbor] ?: 1) - 1
                if (inDegree[neighbor] == 0) queue.addLast(neighbor)
            }
        }
        if (executionOrder.size < flow.nodes.size) {
            throw Exception("Cycle or invalid connection structure detected in flow graph.")
        }

        val activeNodes = mutableSetOf<Long>()
        val executedNodeIds = mutableSetOf<Long>()
        val capabilityResumeStates = mutableMapOf<Long, JsonElement>()

        val jobExecution = currentCoroutineContext()[kotlinx.coroutines.Job]!!
        val executionControl = GraphExecutionControl(initialPaused = initialPauseRequested)
        val shouldPause = {
            executionControl.pauseRequested ||
                isPauseRequested() ||
                manager.jobs.value.find { it.id == rootJobId }?.status == JobStatus.PauseRequested
        }

        if (isRoot) {
            val flowHandle = object : JobHandle {
                override suspend fun awaitResult(): ExecutionResult =
                    ExecutionResult.Success(org.wip.plugintoolkit.api.PluginResponse(kotlinx.serialization.json.JsonPrimitive("Flow Completed")))
                override fun pause() {
                    executionControl.pauseRequested = true
                    executionControl.activeCapabilityHandle?.pause()
                }

                override fun cancel(force: Boolean) {
                    executionControl.activeCapabilityHandle?.cancel(force)
                    jobExecution.cancel()
                }
            }
            manager.registerJobHandle(job.id, flowHandle)
        }

        val restoredNodeActiveElapsedMs = mutableMapOf<Long, Long>()

        if (resumeStateOverride != null) {
            resumeStateOverride["executedNodeIds"]?.jsonArray?.map { it.jsonPrimitive.long }
                ?.let { executedNodeIds.addAll(it) }
            resumeStateOverride["activeNodes"]?.jsonArray?.map { it.jsonPrimitive.long }?.let { activeNodes.addAll(it) }
            resumeStateOverride["computedValues"]?.jsonArray?.forEach { entry ->
                val obj = entry.jsonObject
                val nodeId = obj["nodeId"]?.jsonPrimitive?.long
                val portId = obj["portId"]?.jsonPrimitive?.content
                val valueJson = obj["value"]
                if (nodeId != null && portId != null && valueJson != null) {
                    computedValues[Pair(nodeId, portId)] = fromJsonElement(valueJson)
                }
            }
            resumeStateOverride["capabilityResumeStates"]?.jsonObject?.forEach { (nodeIdStr, resumeStateJson) ->
                nodeIdStr.toLongOrNull()?.let { nodeId ->
                    capabilityResumeStates[nodeId] = resumeStateJson
                }
            }
            resumeStateOverride["nodeActiveElapsedMs"]?.jsonObject?.forEach { (nodeIdStr, elapsedJson) ->
                val nodeId = nodeIdStr.toLongOrNull()
                val elapsedMs = elapsedJson.jsonPrimitive.longOrNull
                if (nodeId != null && elapsedMs != null && elapsedMs > 0L) {
                    restoredNodeActiveElapsedMs[nodeId] = elapsedMs
                }
            }
            if (isRoot) manager.addJobLog(
                job.id,
                "Resuming flow execution from saved state. Executed nodes: ${executedNodeIds.size}"
            )
        } else {
            val nodesWithIncoming = effectiveConnections.map { it.targetNodeId }.toSet()
            flow.nodes.forEach { n ->
                if (!nodesWithIncoming.contains(n.id)) activeNodes.add(n.id)
            }
        }

        var completedNodesCount = executedNodeIds.size
        val totalNodes = flow.nodes.size

        val estimator = timeEstimationService
        val flowEtaTracker: FlowLiveEtaTracker? = if (
            isRoot &&
            estimator != null &&
            settingsRepository.settings.value.jobs.enableTimeEstimation
        ) {
            runCatching {
                val preloadedSubFlows = preloadSubFlows(flow, appDataDir, initialParameters)
                val plan = estimator.analyzeFlowForLiveEta(
                    flow = flow,
                    parameters = initialParameters,
                    subFlowResolverOverride = { preloadedSubFlows[it] }
                )
                plan?.let { etaPlan ->
                    FlowLiveEtaTracker(etaPlan).also { tracker ->
                        val initialEta = tracker.initialize(
                            alreadyExecutedNodeIds = executedNodeIds,
                            activeNodeIds = activeNodes,
                            currentJobActiveElapsedMs = manager.getActiveDurationMs(job.id),
                            restoredNodeActiveElapsedMs = restoredNodeActiveElapsedMs
                        )
                        val initialProg = if (totalNodes > 0) completedNodesCount.toFloat() / totalNodes.toFloat() else 0f
                        manager.updateJobProgressWithEta(job.id, initialProg, etaSnapshot = initialEta)
                    }
                }
            }.onFailure { t ->
                Logger.w(t) { "FlowEngine: Failed to initialize live ETA tracker for flow '${flow.name}'" }
            }.getOrNull()
        } else {
            null
        }

        fun buildCurrentState(): JsonObject {
            val nodeElapsedSnapshot = flowEtaTracker
                ?.snapshotNodeActiveElapsedMs(manager.getActiveDurationMs(job.id))
                .orEmpty()
            val fields = mutableMapOf<String, JsonElement>(
                "executedNodeIds" to JsonArray(executedNodeIds.map { JsonPrimitive(it) }),
                "activeNodes" to JsonArray(activeNodes.map { JsonPrimitive(it) }),
                "computedValues" to JsonArray(computedValues.map { (key, value) ->
                    JsonObject(
                        mapOf(
                            "nodeId" to JsonPrimitive(key.first),
                            "portId" to JsonPrimitive(key.second),
                            "value" to toJsonElement(value)
                        )
                    )
                }),
                "capabilityResumeStates" to JsonObject(capabilityResumeStates.mapKeys { it.key.toString() })
            )
            if (nodeElapsedSnapshot.isNotEmpty()) {
                fields["nodeActiveElapsedMs"] = JsonObject(
                    nodeElapsedSnapshot.entries.associate { (nid, ms) -> nid.toString() to JsonPrimitive(ms) }
                )
            }
            return JsonObject(fields)
        }

        executionOrder.forEachIndexed { index, nodeId ->
            kotlinx.coroutines.yield()
            val node = nodesById[nodeId] ?: return@forEachIndexed
            if (executedNodeIds.contains(node.id)) return@forEachIndexed
            if (!activeNodes.contains(node.id)) return@forEachIndexed

            if (shouldPause()) {
                if (isRoot) {
                    manager.addJobLog(job.id, "Flow execution paused before node: ${node.title}")
                }
                throw PauseFlowException(buildCurrentState())
            }

            if (isRoot && flowEtaTracker != null) {
                val startEta = flowEtaTracker.onNodeStarted(
                    nodeId = node.id,
                    currentJobActiveElapsedMs = manager.getActiveDurationMs(job.id)
                )
                val curProg = if (totalNodes > 0) completedNodesCount.toFloat() / totalNodes.toFloat() else 0f
                manager.updateJobProgressWithEta(job.id, curProg, etaSnapshot = startEta)
            }

            try {
            when (node) {
                is org.wip.plugintoolkit.features.flows.model.Node.FlowInputNode -> {
                    val outputPort = node.outputs.firstOrNull()
                    if (outputPort != null) {
                        val key = "${node.id}"
                        val portKey = "${node.id}_${outputPort.id}"
                        val valueJson =
                            initialParameters[portKey] ?: initialParameters[key] ?: initialParameters[outputPort.id]
                                ?: flow.defaultValues[portKey] ?: flow.defaultValues[key] ?: flow.defaultValues[outputPort.id]
                        val rawValue = valueJson?.let { je -> fromJsonElement(je) }
                            ?: node.defaultValue
                            ?: ""
                        computedValues[Pair(node.id, outputPort.id)] = rawValue
                    }
                }

                is org.wip.plugintoolkit.features.flows.model.Node.SystemNode -> {
                    val executor = executorRegistry.getExecutor(node.systemAction)
                    val sysResumeState = capabilityResumeStates[node.id]
                    val executedLoopBodyIds = mutableSetOf<Long>()
                    val flowWorkspace = Path(appDataDir, FLOW_WORKSPACE_SUBDIR).toString()
                    val currentJobSandboxDir = runCatching {
                        scratchDiskManager.getJobSandboxDir(job.id, job.scratchDir)
                    }.getOrNull()
                    val currentExtSettings = runCatching { settingsRepository.settings.value.extensions }.getOrNull()
                    val context = object : NodeExecutionContext {
                        override val node: org.wip.plugintoolkit.features.flows.model.Node.SystemNode = node
                        override val job = job
                        override val appDataDir = appDataDir
                        override val flowWorkspaceDir = flowWorkspace
                        override val jobSandboxDir = currentJobSandboxDir
                        override val extensionSettings = currentExtSettings
                        override val runtimeInferredTypes = runtimeInferred
                        override val resumeState = sysResumeState
                        override val currentFlow = flow
                        override val pluginEnums: Map<String, List<String>>
                            get() {
                                val result = mutableMapOf<String, List<String>>()
                                for (p in PluginLoader.getPlugins()) {
                                    val m = p.getManifest().getOrNull() ?: continue
                                    for (cap in m.capabilities) {
                                        for ((_, param) in cap.parameters.orEmpty()) {
                                            val enumType = when (val dt = param.type) {
                                                is DataType.Enum -> dt
                                                is DataType.Array -> dt.items as? DataType.Enum
                                                else -> null
                                            }
                                            if (enumType != null) {
                                                result[enumType.className] = enumType.options
                                                result[enumType.className.substringAfterLast('.')] = enumType.options
                                            }
                                        }
                                    }
                                    for ((_, setting) in m.settings.orEmpty()) {
                                        val enumType = when (val dt = setting.type) {
                                            is DataType.Enum -> dt
                                            is DataType.Array -> dt.items as? DataType.Enum
                                            else -> null
                                        }
                                        if (enumType != null) {
                                            result[enumType.className] = enumType.options
                                            result[enumType.className.substringAfterLast('.')] = enumType.options
                                        }
                                    }
                                }
                                return result
                            }

                        override fun markNodesExecuted(nodeIds: Set<Long>) {
                            executedLoopBodyIds.addAll(nodeIds)
                        }

                        override fun getInputValue(portId: String, defaultValue: Any?) =
                            getInputValue(node.id, portId, defaultValue)

                        override fun setOutputValue(portId: String, value: Any?) {
                            computedValues[Pair(node.id, portId)] = value
                        }

                        override fun addLog(message: String, level: String) {
                            manager.addJobLog(rootJobId, message, level)
                        }

                        override suspend fun executeDynamicSubFlow(
                            flow: Flow,
                            parameters: Map<String, JsonElement>
                        ): Map<String, Any?> {
                            val subJob = BackgroundJob(
                                id = "${job.id}-dyn-${node.id}",
                                name = "Dynamic Subflow: ${flow.name}",
                                type = JobType.Flow,
                                pluginId = "system",
                                capabilityName = flow.name,
                                parameters = parameters
                            )
                            val nestedResumeState =
                                (sysResumeState as? JsonObject)?.get("subflowResumeState") as? JsonObject
                            return executeSubFlowRecursively(
                                flow = flow,
                                job = subJob,
                                appDataDir = appDataDir,
                                resumeStateOverride = nestedResumeState,
                                depth = depth + 1,
                                isPauseRequested = shouldPause,
                                rootJobId = rootJobId
                            )
                        }

                        override suspend fun executeSubFlow(
                            flowName: String,
                            parameters: Map<String, JsonElement>
                        ): Map<String, Any?> {
                            val subFlow = loadFlowDefinition(
                                appDataDir = appDataDir,
                                flowName = flowName,
                                missingErrorPrefix = "Subflow file not found"
                            )
                            val subJob = BackgroundJob(
                                id = "${job.id}-sub-${node.id}",
                                name = "Subflow: $flowName",
                                type = JobType.Flow,
                                pluginId = "system",
                                capabilityName = flowName,
                                parameters = parameters
                            )

                            val nestedResumeState =
                                (sysResumeState as? JsonObject)?.get("subflowResumeState") as? JsonObject
                            return executeSubFlowRecursively(
                                flow = subFlow,
                                job = subJob,
                                appDataDir = appDataDir,
                                resumeStateOverride = nestedResumeState,
                                depth = depth + 1,
                                isPauseRequested = shouldPause,
                                rootJobId = rootJobId
                            )
                        }
                    }
                    try {
                        val actionLower = node.systemAction.lowercase()
                        val fileIoStartMark = if (actionLower in FILE_IO_TIMED_SYSTEM_ACTIONS) {
                            TimeSource.Monotonic.markNow()
                        } else {
                            null
                        }
                        executor.execute(context)
                        if (fileIoStartMark != null) {
                            recordSystemFileIoTimingSample(
                                action = actionLower,
                                nodeId = node.id,
                                durationMs = fileIoStartMark.elapsedNow().inWholeMilliseconds
                            )
                        }
                        capabilityResumeStates.remove(node.id)
                        executedNodeIds.addAll(executedLoopBodyIds)
                    } catch (e: PauseFlowException) {
                        capabilityResumeStates[node.id] = e.resumeState
                        throw PauseFlowException(buildCurrentState())
                    }
                }

                is org.wip.plugintoolkit.features.flows.model.Node.CapabilityNode -> {
                    val capabilityParameters = mutableMapOf<String, JsonElement>()
                    node.inputs.forEach { port ->
                        val resolvedVal = getInputValue(node.id, port.id, null)
                        val jsonVal = toJsonElement(resolvedVal)
                        if (jsonVal !is JsonNull) capabilityParameters[port.id] = jsonVal
                    }

                    val nodeSandbox = scratchDiskManager.getJobNodeSandboxDir(job.id, "node_${node.id}", job.scratchDir)

                    node.capability.parameters?.forEach { (key, meta) ->
                        val isOutputLocation = meta.role == ParameterRole.OUTPUT_LOCATION
                        val currentValue =
                            capabilityParameters[key]?.let { if (it is JsonPrimitive && it.isString) it.content else null }

                        if (isOutputLocation && currentValue.isNullOrBlank()) {
                            if (!meta.autogeneratedPattern.isNullOrBlank()) {
                                val stringValues = capabilityParameters.mapValues {
                                    val e = it.value
                                    if (e is JsonPrimitive && e.isString) e.content else e.toString()
                                }.toMutableMap()
                                stringValues["output_folder"] = nodeSandbox
                                try {
                                    val resolvedPath =
                                        PathPatternResolver.resolve(meta.autogeneratedPattern!!, stringValues)
                                    val pathObj = kotlinx.io.files.Path(resolvedPath)
                                    val safeFileName = FlowFilePathSecurity.validateSingleSegmentName(
                                        pathObj.name,
                                        "autogenerated output file name"
                                    )
                                    val finalPath = Path(nodeSandbox, safeFileName).toString()
                                    capabilityParameters[key] = JsonPrimitive(finalPath)
                                } catch (e: IllegalArgumentException) {
                                    if (e.message?.startsWith("Missing required parameter") != true) {
                                        throw Exception(
                                            "Failed to autogenerate output path for capability '${node.capability.name}': ${e.message}",
                                            e
                                        )
                                    }
                                } catch (e: Exception) {
                                    throw Exception(
                                        "Failed to autogenerate output path for capability '${node.capability.name}': ${e.message}",
                                        e
                                    )
                                }
                            } else {
                                val generatedPath = Path(
                                    nodeSandbox,
                                    "${node.capability.name}_${key}_${kotlin.random.Random.nextInt(10000)}.tmp"
                                ).toString()
                                capabilityParameters[key] = JsonPrimitive(generatedPath)
                            }
                        }
                    }

                    val plugin = PluginLoader.getPluginById(node.pluginInfo.id)
                        ?: throw Exception("Plugin ${node.pluginInfo.id} not found")
                    val manifest = plugin.getManifest().getOrThrow()
                    if (node.capability.isInteractive || node.capability.context == org.wip.plugintoolkit.api.CapabilityContext.INTERACTIVE_ONLY) {
                        throw IllegalStateException("Capability '${node.capability.name}' is an interactive UI tool and cannot be executed inside an automated flow.")
                    }
                    val extSettings = try { settingsRepository.settings.value.extensions } catch (_: Exception) { null }
                    val (allowedPaths, isDestructive) = resolveFileAccess(
                        manifest = manifest,
                        capabilityName = node.capability.name,
                        parameters = capabilityParameters,
                        sandboxPath = nodeSandbox,
                        extensionSettings = extSettings,
                        appDataDir = appDataDir
                    )
                    validateCapabilityParameters(manifest, node.capability.name, capabilityParameters)

                    val pluginLocksStateMap = try {
                        pluginManager.pluginLocksState.value
                    } catch (e: Exception) {
                        emptyMap<String, Map<String, Boolean>>()
                    }
                    val pluginLocks = pluginLocksStateMap[node.pluginInfo.id] ?: emptyMap()
                    val pluginSettings = try {
                        pluginManager.loadPluginSettings(node.pluginInfo.id).settings
                    } catch (e: Exception) {
                        emptyMap<String, kotlinx.serialization.json.JsonElement>()
                    }
                    val lockStatus = CapabilityLockUtils.checkCapabilityLockStatus(
                        capability = node.capability,
                        providedLocks = pluginLocks,
                        providedSettings = pluginSettings
                    )
                    if (lockStatus is CapabilityLockStatus.Locked) {
                        throw Exception(
                            "Capability '${node.capability.name}' is locked. Missing locks: ${lockStatus.missingLocks}, Missing settings: ${lockStatus.missingSettings}"
                        )
                    }
                    val isReady = try {
                        node.isReady(
                            connections = flow.connections,
                            settings = pluginSettings,
                            locks = pluginLocks,
                            effectiveConnections = effectiveConnections
                        )
                    } catch (e: Exception) {
                        false
                    }
                    if (!isReady) {
                        throw Exception("Capability node '${node.title}' parameters or option locks are not satisfied.")
                    }

                    val processor = plugin.getProcessor().getOrThrow()
                    val execFs = org.wip.plugintoolkit.features.plugin.logic.DefaultExecutionFileSystem(nodeSandbox)
                    val context = pluginManager.createPluginContext(
                        node.pluginInfo.id,
                        job.id,
                        capabilityName = node.capability.name,
                        allowedPaths = allowedPaths,
                        isDestructiveAllowed = isDestructive,
                        executionFileSystem = execFs
                    )
                    val savedCapResumeState = capabilityResumeStates[node.id]
                    val request = PluginRequest(node.capability.name, capabilityParameters, savedCapResumeState)

                    manager.addJobLog(
                        job.id,
                        "Invoking plugin capability: ${node.pluginInfo.name} -> ${node.capability.name}..."
                    )

                    val paramLogStr = capabilityParameters.entries.joinToString("\n") { (k, v) ->
                        val vStr = if (v is JsonPrimitive && v.isString) v.content else v.toString()
                        "  $k: $vStr"
                    }
                    if (paramLogStr.isNotEmpty()) {
                        manager.addJobLog(job.id, "With parameters:\n$paramLogStr", "VERBOSE")
                    }

                    val lastAttemptDurationMs = AtomicLong(-1L)
                    val deferredResult = workerScope.async {
                        val settings = settingsRepository.settings.value.jobs
                        val timeout = settings.pluginTimeoutMs
                        val retries = if (settings.enableTransientRetries) settings.maxRetries else 0
                        var attempt = 0
                        var lastError: Throwable? = null
                        while (attempt <= retries) {
                            try {
                                val startMark = kotlin.time.TimeSource.Monotonic.markNow()
                                val sampler = JobResourceSampler(
                                    jobId = rootJobId,
                                    samplingIntervalMs = settings.resourceSamplingIntervalMs,
                                    getActivePids = { context.getActiveProcessWatchers().map { it.pid } },
                                    manager = manager
                                )
                                val samplingJob = sampler.start(workerScope)

                                val processResult = try {
                                    if (timeout == -1L) {
                                        withContext(Dispatchers.IO) {
                                            processor.process(request, context)
                                        }
                                    } else {
                                        kotlinx.coroutines.withTimeout(timeout) {
                                            withContext(Dispatchers.IO) {
                                                processor.process(request, context)
                                            }
                                        }
                                    }
                                } finally {
                                    samplingJob.cancel()
                                }

                                val durationMs = startMark.elapsedNow().inWholeMilliseconds
                                lastAttemptDurationMs.set(durationMs)
                                val resourceMetrics = sampler.finish(
                                    activeCapability = node.capability.name,
                                    activeNodeId = node.id.toString()
                                )
                                val finalMemory = resourceMetrics.peakMemoryBytes

                                val tracker = (context as? org.wip.plugintoolkit.features.plugin.logic.DefaultPluginContext)?.tracker
                                val bytesRead = tracker?.bytesRead
                                val bytesWritten = tracker?.bytesWritten
                                val networkBytesRead = tracker?.networkBytesRead
                                val networkBytesWritten = tracker?.networkBytesWritten
                                val throughput = tracker?.averageThroughputBytesPerSec

                                manager.recordCapabilityMetric(
                                    jobId = rootJobId,
                                    capabilityName = node.capability.name,
                                    durationMs = durationMs,
                                    memoryBytes = finalMemory,
                                    totalMemoryBytes = finalMemory,
                                    bytesRead = bytesRead,
                                    bytesWritten = bytesWritten,
                                    networkBytesRead = networkBytesRead,
                                    networkBytesWritten = networkBytesWritten,
                                    throughputBytesPerSec = throughput,
                                    peakVramBytes = resourceMetrics.peakVramBytes,
                                    avgProcessCpuPercent = resourceMetrics.avgProcessCpuPercent,
                                    peakProcessCpuPercent = resourceMetrics.peakProcessCpuPercent,
                                    avgSystemCpuPercent = resourceMetrics.avgSystemCpuPercent,
                                    pluginId = node.pluginInfo.id,
                                    nodeId = node.id.toString()
                                )
                                return@async processResult
                            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                                lastError = e
                                attempt++
                                if (attempt <= retries) {
                                    val delayMs = 2000L * (1L shl (attempt - 1))
                                    manager.addJobLog(
                                        job.id,
                                        "Timeout executing node ${node.capability.name}, retrying ($attempt/$retries) in ${delayMs}ms...",
                                        "WARN"
                                    )
                                    kotlinx.coroutines.delay(delayMs)
                                }
                            } catch (e: kotlinx.io.IOException) {
                                lastError = e
                                attempt++
                                if (attempt <= retries) {
                                    val delayMs = 2000L * (1L shl (attempt - 1))
                                    manager.addJobLog(
                                        job.id,
                                        "IO error executing node ${node.capability.name}, retrying ($attempt/$retries) in ${delayMs}ms...",
                                        "WARN"
                                    )
                                    kotlinx.coroutines.delay(delayMs)
                                }
                            } catch (e: Exception) {
                                // If it's a PauseFlowException or CancellationException, let it bubble up immediately
                                if (e is PauseFlowException || e is CancellationException) {
                                    throw e
                                }
                                throw e // Non-transient errors bubble up immediately
                            }
                        }
                        if (lastError is TimeoutCancellationException) {
                            throw lastError
                        }
                        throw Exception(lastError?.message ?: "Execution failed", lastError)
                    }

                    val handle = object : JobHandle {
                        override suspend fun awaitResult(): ExecutionResult = deferredResult.await()
                        override fun pause() {
                            workerScope.launch { context.signals.sendSignal(org.wip.plugintoolkit.api.PluginSignal.PAUSE) }
                        }

                        override fun cancel(force: Boolean) {
                            workerScope.launch { context.signals.sendSignal(org.wip.plugintoolkit.api.PluginSignal.CANCEL) }; deferredResult.cancel()
                        }
                    }
                    executionControl.activeCapabilityHandle = handle

                    val monitorJob = if (isRoot) {
                        workerScope.launch {
                            var lastCapProg = -1f
                            manager.jobProgress.collect { progressMap ->
                                val p = progressMap[job.id] ?: return@collect
                                val capProg = p.capabilitiesProgress[node.capability.name] ?: 0f
                                if (capProg != lastCapProg) {
                                    lastCapProg = capProg
                                    val flowProgress = (completedNodesCount + capProg) / totalNodes.toFloat()
                                    if (flowEtaTracker != null) {
                                        val detailed = p.capabilitiesDetailedProgress[node.capability.name]
                                        val capProgArg = if (detailed?.displayMode == ProgressDisplayMode.INDETERMINATE) {
                                            null
                                        } else {
                                            capProg
                                        }
                                        val liveEta = flowEtaTracker.computeCurrentEta(
                                            activeNodeProgress = capProgArg,
                                            currentJobActiveElapsedMs = manager.getActiveDurationMs(job.id)
                                        )
                                        manager.updateJobProgressWithEta(job.id, flowProgress, etaSnapshot = liveEta)
                                    } else {
                                        manager.updateJobProgress(job.id, flowProgress)
                                    }
                                }
                            }
                        }
                    } else null

                    val result = try {
                        handle.awaitResult()
                    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                        ExecutionResult.Error(e)
                    } catch (e: CancellationException) {
                        if (shouldPause()) ExecutionResult.Paused(JsonNull) else throw e
                    } catch (e: Exception) {
                        throw Exception(
                            "Capability invocation failed for node '${node.title.ifEmpty { node.id.toString() }}' (Plugin: '${node.pluginInfo.name}', Capability: '${node.capability.name}'): ${e.message}",
                            e
                        )
                    } finally {
                        executionControl.activeCapabilityHandle = null
                        if (isRoot) {
                            monitorJob?.cancel()
                            manager.removeCapabilityProgress(job.id, node.capability.name)
                        }
                    }

                    when (result) {
                        is ExecutionResult.Success -> {
                            capabilityResumeStates.remove(node.id)
                            val attemptDurationMs = lastAttemptDurationMs.get()
                            if (savedCapResumeState == null && attemptDurationMs >= 0L) {
                                recordVerifiedNodeCapabilityTimingSample(
                                    node = node,
                                    manifest = manifest,
                                    capabilityParameters = capabilityParameters,
                                    pluginSettings = pluginSettings,
                                    durationMs = attemptDurationMs
                                )
                            }
                            val outputVal = result.response.result
                            computedValues[Pair(node.id, "result")] = outputVal
                            if (outputVal is JsonObject) {
                                for ((key, value) in outputVal) computedValues[Pair(node.id, key)] = value
                            }
                            node.capability.parameters?.forEach { (key, meta) ->
                                if (meta.role == ParameterRole.OUTPUT_LOCATION) {
                                    capabilityParameters[key]?.let {
                                        computedValues[Pair(node.id, key)] = fromJsonElement(it)
                                    }
                                }
                            }
                        }

                        is ExecutionResult.Error -> {
                            if (shouldPause()) {
                                if (isRoot) manager.addJobLog(job.id, "Capability was interrupted by pause request.")
                                throw PauseFlowException(buildCurrentState())
                            }
                            capabilityResumeStates.remove(node.id)
                            val failureState = buildCurrentState()
                            throw FlowExecutionFailureException(
                                node.id,
                                node.title.ifEmpty { node.id.toString() },
                                failureState,
                                "Capability invocation failed for node '${node.title.ifEmpty { node.id.toString() }}' (Plugin: '${node.pluginInfo.name}', Capability: '${node.capability.name}'): ${result.message}"
                            )
                        }

                        is ExecutionResult.Paused -> {
                            capabilityResumeStates[node.id] = result.resumeState
                            manager.addJobLog(job.id, "Capability requested pause mid-work.")
                            throw PauseFlowException(buildCurrentState())
                        }
                    }
                }

                is org.wip.plugintoolkit.features.flows.model.Node.FlowOutputNode -> {
                    val inputPort = node.inputs.firstOrNull()
                    if (inputPort != null) {
                        val finalVal = getInputValue(node.id, inputPort.id, null)
                        flowOutputs[inputPort.name] = finalVal
                        computedValues[Pair(node.id, inputPort.id)] = finalVal
                    }
                }

                is org.wip.plugintoolkit.features.flows.model.Node.SubFlowNode -> {
                    val subFlow = loadFlowDefinition(
                        appDataDir = appDataDir,
                        flowName = node.flowName,
                        missingErrorPrefix = "Subflow file not found"
                    )

                    val subParameters = mutableMapOf<String, JsonElement>()
                    node.inputs.forEach { port ->
                        val mapping = node.inputMappings.find { it.portId == port.id }
                        if (mapping != null) {
                            val resolvedVal = getInputValue(node.id, port.id, null)
                            subParameters["${mapping.boundaryNodeId}"] = toJsonElement(resolvedVal)
                        }
                    }
                    val subJob = BackgroundJob(
                        id = "${job.id}-sub-${node.id}",
                        name = "Subflow: ${node.flowName}",
                        type = JobType.Flow,
                        pluginId = "system",
                        capabilityName = node.flowName,
                        parameters = subParameters
                    )

                    val subResumeState = capabilityResumeStates[node.id] as? JsonObject
                    val subOutputs = try {
                        executeSubFlowRecursively(
                            flow = subFlow,
                            job = subJob,
                            appDataDir = appDataDir,
                            resumeStateOverride = subResumeState,
                            depth = depth + 1,
                            isPauseRequested = shouldPause,
                            rootJobId = rootJobId
                        )
                    } catch (e: PauseFlowException) {
                        capabilityResumeStates[node.id] = e.resumeState
                        throw PauseFlowException(buildCurrentState())
                    }

                    capabilityResumeStates.remove(node.id)

                    val subNodesById = subFlow.nodes.associateBy { it.id }
                    node.outputs.forEach { port ->
                        val mapping = node.outputMappings.find { it.portId == port.id }
                        if (mapping != null) {
                            val boundaryOutputNode =
                                subNodesById[mapping.boundaryNodeId] as? org.wip.plugintoolkit.features.flows.model.Node.FlowOutputNode
                            val boundaryPortName = boundaryOutputNode?.inputs?.firstOrNull()?.name ?: "output_data"
                            computedValues[Pair(node.id, port.id)] = subOutputs[boundaryPortName]
                        }
                    }
                }
            }
            } catch (e: PauseFlowException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: FlowExecutionFailureException) {
                throw e
            } catch (e: Throwable) {
                if (shouldPause()) {
                    if (isRoot) manager.addJobLog(job.id, "Execution paused before/during node '${node.title.ifEmpty { node.id.toString() }}'")
                    throw PauseFlowException(buildCurrentState())
                }
                val failureState = buildCurrentState()
                throw FlowExecutionFailureException(
                    node.id,
                    node.title.ifEmpty { node.id.toString() },
                    failureState,
                    e.message ?: "Execution failed for node '${node.title.ifEmpty { node.id.toString() }}'",
                    e
                )
            }

            val activeOutputs = mutableSetOf<String>()
            when (node) {
                is org.wip.plugintoolkit.features.flows.model.Node.FlowInputNode -> activeOutputs.addAll(node.outputs.map { it.id })
                is org.wip.plugintoolkit.features.flows.model.Node.FlowOutputNode -> activeOutputs.addAll(node.outputs.map { it.id })
                is org.wip.plugintoolkit.features.flows.model.Node.CapabilityNode -> activeOutputs.addAll(node.outputs.map { it.id })
                is org.wip.plugintoolkit.features.flows.model.Node.SubFlowNode -> activeOutputs.addAll(node.outputs.map { it.id })
                is org.wip.plugintoolkit.features.flows.model.Node.SystemNode -> {
                    if (node.systemAction.lowercase() == "conditional") {
                        val conditionVal = getInputValue(node.id, "condition", false)
                        val expectedVal = getInputValue(node.id, "expected_value", null)
                        val condition = if (expectedVal != null) {
                            val condStr = when (conditionVal) {
                                is JsonPrimitive -> conditionVal.content
                                else -> conditionVal?.toString()
                            }
                            val expStr = when (expectedVal) {
                                is JsonPrimitive -> expectedVal.content
                                else -> expectedVal.toString()
                            }
                            condStr == expStr
                        } else {
                            when (conditionVal) {
                                is Boolean -> conditionVal
                                is String -> conditionVal.toBoolean()
                                is Number -> conditionVal.toInt() != 0
                                is JsonPrimitive -> conditionVal.content.toBoolean()
                                else -> false
                            }
                        }
                        if (condition) activeOutputs.add("if_true") else activeOutputs.add("if_false")
                        flowEtaTracker?.onConditionalEvaluated(node.id, condition)
                    } else {
                        activeOutputs.addAll(node.outputs.map { it.id })
                    }
                }
            }

            activeOutputs.forEach { portId ->
                connectionsBySource[Pair(node.id, portId)]?.forEach { conn ->
                    activeNodes.add(conn.targetNodeId)
                }
            }

            executedNodeIds.add(node.id)
            if (isRoot) {
                completedNodesCount++
                val nextProgress = completedNodesCount.toFloat() / totalNodes.toFloat()
                if (flowEtaTracker != null) {
                    val postNodeEta = flowEtaTracker.onNodeCompleted(
                        nodeId = node.id,
                        allExecutedNodeIds = executedNodeIds,
                        currentJobActiveElapsedMs = manager.getActiveDurationMs(job.id)
                    )
                    manager.updateJobProgressWithEta(job.id, nextProgress, etaSnapshot = postNodeEta)
                } else {
                    manager.updateJobProgress(job.id, nextProgress)
                }
            }
        }

        return flowOutputs
    }

    private fun formatFlowOutputSummary(outputs: Map<String, Any?>, finalJson: String): String {
        val byteSize = utf8ByteLength(finalJson)
        val preview = if (finalJson.length > MAX_INFO_OUTPUT_PREVIEW_CHARS) {
            finalJson.take(MAX_INFO_OUTPUT_PREVIEW_CHARS) + "... [truncated]"
        } else {
            finalJson
        }
        return "Output keys: ${outputs.size}, payload: $byteSize bytes, preview: $preview"
    }

    private fun utf8ByteLength(text: String): Long {
        var bytes = 0L
        var i = 0
        val len = text.length
        while (i < len) {
            val code = text[i].code
            when {
                code < 0x80 -> {
                    bytes += 1L
                    i += 1
                }
                code < 0x800 -> {
                    bytes += 2L
                    i += 1
                }
                code in 0xD800..0xDBFF && i + 1 < len && text[i + 1].code in 0xDC00..0xDFFF -> {
                    bytes += 4L
                    i += 2
                }
                else -> {
                    bytes += 3L
                    i += 1
                }
            }
        }
        return bytes
    }

    private fun resolveDebugPayloadCap(): Int {
        val configured = runCatching { settingsRepository.settings.value.jobs.maxLogLineLength }.getOrDefault(-1)
        return if (configured > 0) {
            minOf(configured, MAX_DEBUG_OUTPUT_LOG_CHARS)
        } else {
            MAX_DEBUG_OUTPUT_LOG_CHARS
        }
    }

    private suspend fun recordVerifiedNodeCapabilityTimingSample(
        node: Node.CapabilityNode,
        manifest: PluginManifest,
        capabilityParameters: Map<String, JsonElement>,
        pluginSettings: Map<String, JsonElement>,
        durationMs: Long
    ) {
        val repo = timingHistoryRepository ?: return
        if (!settingsRepository.settings.value.jobs.enableTimeEstimation) return
        try {
            val inputSize = InputSizeInspector.inspectCapability(
                capability = node.capability,
                parameters = capabilityParameters,
                semanticRegistry = semanticRegistry
            )
            val fingerprint = OptionFingerprintBuilder.buildForCapability(
                capability = node.capability,
                parameters = capabilityParameters,
                manifestSettings = manifest.settings,
                effectivePluginSettings = pluginSettings,
                semanticRegistry = semanticRegistry
            )
            repo.recordCapabilitySample(
                pluginId = node.pluginInfo.id,
                capabilityName = node.capability.name,
                sample = TimingSample(
                    timestampEpochMs = Clock.System.now().toEpochMilliseconds(),
                    durationMs = durationMs.coerceAtLeast(0L),
                    inputBytesTotal = inputSize.inputBytesTotal,
                    inputItemCount = inputSize.inputItemCount,
                    inputSizeTruncated = inputSize.truncated,
                    optionFingerprint = fingerprint,
                    pluginVersion = manifest.plugin.version
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Logger.w(t) {
                "FlowEngine: Failed to record capability timing sample for '${node.pluginInfo.id}:${node.capability.name}'"
            }
        }
    }

    private fun recordSystemFileIoTimingSample(
        action: String,
        nodeId: Long,
        durationMs: Long
    ) {
        val repo = timingHistoryRepository ?: return
        if (!settingsRepository.settings.value.jobs.enableTimeEstimation) return
        runCatching {
            repo.recordCapabilitySample(
                pluginId = SYSTEM_PLUGIN_ID,
                capabilityName = action,
                sample = TimingSample(
                    timestampEpochMs = Clock.System.now().toEpochMilliseconds(),
                    durationMs = durationMs.coerceAtLeast(0L),
                    nodeDurationsMs = mapOf(nodeId.toString() to durationMs.coerceAtLeast(0L))
                )
            )
        }.onFailure { t ->
            Logger.w(t) { "FlowEngine: Failed to record file I/O system node timing sample for 'system:$action'" }
        }
    }

    private suspend fun preloadSubFlows(
        rootFlow: Flow,
        appDataDir: String,
        parameters: Map<String, JsonElement> = emptyMap()
    ): Map<String, Flow> {
        val subFlowCache = mutableMapOf<String, Flow>()
        val pendingSubFlows = ArrayDeque<Flow>()
        val visitedFlowNames = mutableSetOf(rootFlow.name)
        pendingSubFlows.addLast(rootFlow)
        while (pendingSubFlows.isNotEmpty()) {
            val current = pendingSubFlows.removeFirst()
            val isRootFlow = current.name == rootFlow.name
            val referencedNames = buildList {
                current.nodes.filterIsInstance<Node.SubFlowNode>().forEach { add(it.flowName) }
                current.nodes.filterIsInstance<Node.SystemNode>().forEach { sysNode ->
                    val action = sysNode.systemAction.lowercase()
                    if (action == "for" || action == "while") {
                        val overrideKey = "${sysNode.id}_subflow_name"
                        val port = sysNode.inputs.find { it.id == "subflow_name" }
                        val raw: Any? = (if (isRootFlow) parameters[overrideKey] else null)
                            ?: current.defaultValues[overrideKey]
                            ?: port?.value
                            ?: port?.defaultValue
                        val name = when (raw) {
                            is String -> raw.trim()
                            is JsonPrimitive -> if (raw.isString) raw.content.trim() else ""
                            else -> ""
                        }
                        if (name.isNotEmpty()) add(name)
                    }
                }
            }
            for (subFlowName in referencedNames) {
                if (visitedFlowNames.add(subFlowName)) {
                    val loadedSub = runCatching {
                        loadFlowDefinition(appDataDir, subFlowName)
                    }.getOrNull()
                    if (loadedSub != null) {
                        subFlowCache[subFlowName] = loadedSub
                        pendingSubFlows.addLast(loadedSub)
                    }
                }
            }
        }
        return subFlowCache
    }

    private suspend fun prepareVerifiedFlowTiming(
        job: BackgroundJob,
        flow: Flow,
        appDataDir: String
    ): Pair<InputSizeSummary, String>? {
        if (timingHistoryRepository == null) return null
        if (!settingsRepository.settings.value.jobs.enableTimeEstimation) return null
        return try {
            val subFlowCache = preloadSubFlows(flow, appDataDir, job.parameters)
            val subFlowResolver: (String) -> Flow? = { subFlowCache[it] }
            val inputSize = InputSizeInspector.inspectFlow(
                flow = flow,
                parameters = job.parameters,
                semanticRegistry = semanticRegistry,
                subFlowResolver = subFlowResolver
            )

            val manifestsByPluginId = mutableMapOf<String, PluginManifest>()
            val settingsByPluginId = mutableMapOf<String, Map<String, JsonElement>>()
            flow.nodes.filterIsInstance<Node.CapabilityNode>()
                .map { it.pluginInfo.id }
                .distinct()
                .forEach { pluginId ->
                    PluginLoader.getPluginById(pluginId)?.getManifest()?.getOrNull()?.let { manifest ->
                        manifestsByPluginId[pluginId] = manifest
                    }
                    runCatching { pluginManager.loadPluginSettings(pluginId).settings }.getOrNull()?.let { s ->
                        settingsByPluginId[pluginId] = s
                    }
                }

            val fingerprint = OptionFingerprintBuilder.buildForFlow(
                flow = flow,
                parameters = job.parameters,
                manifestsByPluginId = manifestsByPluginId,
                pluginSettingsByPluginId = settingsByPluginId,
                semanticRegistry = semanticRegistry,
                subFlowResolver = subFlowResolver
            )
            inputSize to fingerprint
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Logger.w(t) { "FlowEngine: Failed to prepare flow timing metadata for '${flow.name}'" }
            null
        }
    }

    private fun recordPreparedFlowTimingSample(
        finishedJob: BackgroundJob,
        flowName: String,
        inputSize: InputSizeSummary,
        fingerprint: String
    ) {
        val repo = timingHistoryRepository ?: return
        val metrics = finishedJob.executionMetrics ?: return
        val nodeDurations = metrics.capabilityMetrics
            .mapNotNull { metric ->
                val nid = metric.nodeId ?: return@mapNotNull null
                nid to metric.durationMs.coerceAtLeast(0L)
            }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, durations) -> durations.sum() }

        repo.recordFlowSample(
            flowName = flowName,
            sample = TimingSample(
                timestampEpochMs = Clock.System.now().toEpochMilliseconds(),
                durationMs = metrics.totalDurationMs.coerceAtLeast(0L),
                inputBytesTotal = inputSize.inputBytesTotal,
                inputItemCount = inputSize.inputItemCount,
                inputSizeTruncated = inputSize.truncated,
                optionFingerprint = fingerprint,
                nodeDurationsMs = nodeDurations
            )
        )
    }

    companion object {
        private const val SYSTEM_PLUGIN_ID = "system"
        private const val MAX_INFO_OUTPUT_PREVIEW_CHARS = 200
        private const val MAX_DEBUG_OUTPUT_LOG_CHARS = 4_096
        private val FILE_IO_TIMED_SYSTEM_ACTIONS: Set<String> = setOf(
            "load",
            "save",
            "save_file",
            "save_folder"
        )
    }
}
