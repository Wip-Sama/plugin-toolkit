package org.wip.plugintoolkit.features.job.logic

import co.touchlab.kermit.Logger
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.features.flows.logic.FlowTopologyUtils
import org.wip.plugintoolkit.features.flows.logic.LoopTopology
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.InputPort
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.job.model.LoopCheckpointState

private const val SYNTHETIC_LOOP_INPUT_NODE_ID: Long = -9999L
private const val SYNTHETIC_LOOP_OUTPUT_BASE_ID: Long = -8888L
private const val DEFAULT_WHILE_MAX_ITERATIONS: Int = 100

/**
 * Serializes a [LoopCheckpointState] into a [JsonObject] suitable for [PauseFlowException.resumeState]
 * and durable checkpoint storage.
 */
fun encodeLoopCheckpoint(state: LoopCheckpointState): JsonObject =
    FlowJson.encodeToJsonElement(LoopCheckpointState.serializer(), state).jsonObject

/**
 * Attempts to decode a [LoopCheckpointState] from [resumeState], returning `null` when absent
 * or incompatible.
 */
fun decodeLoopCheckpoint(resumeState: JsonElement?): LoopCheckpointState? {
    if (resumeState !is JsonObject) return null
    return runCatching {
        FlowJson.decodeFromJsonElement(LoopCheckpointState.serializer(), resumeState)
    }.onFailure { err ->
        Logger.w(err) { "ControlFlowNodeExecutors: Ignoring unreadable LoopCheckpointState payload" }
    }.getOrNull()
}

private fun evaluateConditionBoolean(conditionVal: Any?): Boolean = when (conditionVal) {
    is Boolean -> conditionVal
    is String -> conditionVal.toBoolean()
    is Number -> conditionVal.toInt() != 0
    is JsonPrimitive -> conditionVal.booleanOrNull ?: conditionVal.content.toBoolean()
    else -> false
}

private fun resolveRestoredAccumulator(
    checkpoint: LoopCheckpointState?,
    context: NodeExecutionContext
): Any? = if (checkpoint != null) {
    if (checkpoint.hasCurrentAccumulator || checkpoint.currentAccumulator != null) {
        checkpoint.currentAccumulator?.let { fromJsonElement(it) }
    } else {
        checkpoint.accumulatedOutputs.lastOrNull()?.let { fromJsonElement(it) }
    }
} else {
    context.getInputValue("input_data", null)
}

private fun buildDynamicLoopSubflow(
    flowName: String,
    currentFlow: Flow,
    topology: LoopTopology,
    syntheticInputNode: Node.FlowInputNode
): Flow {
    val loopBodyNodes = currentFlow.nodes.filter { it.id in topology.loopBodyNodeIds }
    val mappedInputConnections = topology.loopStartConnections.map {
        it.copy(
            sourceNodeId = syntheticInputNode.id,
            sourceJunctionId = null,
            targetJunctionId = null,
            junctionIds = emptyList()
        )
    }
    val internalConnections = topology.internalLoopConnections.map {
        it.copy(
            sourceJunctionId = null,
            targetJunctionId = null,
            junctionIds = emptyList()
        )
    }

    val nodesWithDownstreamInLoop = internalConnections.map { it.sourceNodeId }.toSet()
    val terminalNodes = loopBodyNodes.filter {
        it.id !in nodesWithDownstreamInLoop && it !is Node.FlowOutputNode
    }
    val syntheticOutputNodes = terminalNodes.mapIndexed { idx, _ ->
        Node.FlowOutputNode(
            id = SYNTHETIC_LOOP_OUTPUT_BASE_ID - idx,
            position = Offset.Zero,
            inputs = listOf(InputPort("data", "data", DataType.Primitive(PrimitiveType.ANY)))
        )
    }
    val mappedOutputConnections = terminalNodes.mapIndexed { idx, term ->
        val outPort = term.outputs.firstOrNull()?.id ?: "output"
        Connection(
            sourceNodeId = term.id,
            sourcePortId = outPort,
            targetNodeId = syntheticOutputNodes[idx].id,
            targetPortId = "data"
        )
    }

    val loopBodyDefaultValues = currentFlow.defaultValues.filterKeys { key ->
        val nodeIdPrefix = key.substringBefore('_').toLongOrNull()
        nodeIdPrefix != null && nodeIdPrefix in topology.loopBodyNodeIds
    }

    return Flow(
        name = flowName,
        nodes = listOf(syntheticInputNode) + loopBodyNodes + syntheticOutputNodes,
        connections = internalConnections + mappedInputConnections + mappedOutputConnections,
        defaultValues = loopBodyDefaultValues
    )
}

/**
 * Executor for the "conditional" system node.
 * Routes input data to either 'if_true' or 'if_false' output depending on condition.
 * If expected_value is provided, matches condition against expected_value instead of pure boolean evaluation.
 */
class ConditionalNodeExecutor : NodeExecutor {
    override suspend fun execute(context: NodeExecutionContext) {
        val conditionVal = context.getInputValue("condition", false)
        val expectedVal = context.getInputValue("expected_value", null)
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
            evaluateConditionBoolean(conditionVal)
        }
        val inputData = context.getInputValue("input_data", null)
        if (condition) {
            context.setOutputValue("if_true", inputData)
            context.setOutputValue("if_false", null)
        } else {
            context.setOutputValue("if_true", null)
            context.setOutputValue("if_false", inputData)
        }
    }
}

/**
 * Executor for the "for" system node.
 * Executes connected downstream nodes or an external subflow repeatedly across an enum,
 * list/collection, or numeric range, using [FlowTopologyUtils.resolveLoopTopology] for
 * junction-aware loop discovery and [LoopCheckpointState] for pausable iteration checkpoints.
 */
class ForNodeExecutor : NodeExecutor {
    override suspend fun execute(context: NodeExecutionContext) {
        val checkpoint = decodeLoopCheckpoint(context.resumeState)
        val subflowName = (context.getInputValue("subflow_name", "") as? String)?.trim().orEmpty()
        if (subflowName.isNotEmpty()) {
            executeExternalSubflowLoop(context, subflowName, checkpoint)
            return
        }

        val itemsToIterate = resolveForLoopItems(context)
        val currentFlow = context.currentFlow
        if (currentFlow != null) {
            val topology = FlowTopologyUtils.resolveLoopTopology(currentFlow, context.node.id)
            if (topology.loopBodyNodeIds.isNotEmpty()) {
                executeInlineDynamicLoop(context, currentFlow, topology, itemsToIterate, checkpoint)
                return
            }
        }

        context.setOutputValue("item", itemsToIterate.lastOrNull())
        context.setOutputValue("index", (itemsToIterate.size - 1).coerceAtLeast(0))
        context.setOutputValue("output_data", itemsToIterate)
    }

    private suspend fun executeExternalSubflowLoop(
        context: NodeExecutionContext,
        subflowName: String,
        checkpoint: LoopCheckpointState?
    ) {
        val subFlow = loadFlowDefinition(
            appDataDir = context.appDataDir,
            flowName = subflowName,
            missingErrorPrefix = "Subflow file not found"
        )

        val start = (context.getInputValue("start", 0) as? Number)?.toInt() ?: 0
        val end = (context.getInputValue("end", 10) as? Number)?.toInt() ?: 10
        val step = (context.getInputValue("step", 1) as? Number)?.toInt() ?: 1
        val indices: List<Int> = when {
            step > 0 -> (start until end step step).toList()
            step < 0 -> (start downTo end + 1 step (-step)).toList()
            else -> emptyList()
        }

        val startIteration = (checkpoint?.currentIteration ?: 0).coerceAtLeast(0)
        val accumulatedOutputs = checkpoint?.accumulatedOutputs?.toMutableList() ?: mutableListOf()
        var accumulator: Any? = resolveRestoredAccumulator(checkpoint, context)

        for (iterIndex in startIteration until indices.size) {
            yield()
            val i = indices[iterIndex]
            val subParameters = mutableMapOf<String, JsonElement>()
            subFlow.nodes.filterIsInstance<Node.FlowInputNode>()
                .forEach { inputNode ->
                    val portName = inputNode.outputs.firstOrNull()?.name?.lowercase() ?: ""
                    val portId = inputNode.outputs.firstOrNull()?.id ?: ""
                    when {
                        portName == "index" || portName == "idx" || portId == "index" || portId == "idx" -> {
                            subParameters["${inputNode.id}"] = toJsonElement(i)
                        }

                        portName == "input_data" || portName == "input" || portName == "data" ||
                            portId == "input_data" || portId == "input" || portId == "data" -> {
                            subParameters["${inputNode.id}"] = toJsonElement(accumulator)
                        }
                    }
                }

            context.addLog("Executing for loop iteration index = $i")
            val subOutputs = try {
                context.executeSubFlow(subflowName, subParameters)
            } catch (e: PauseFlowException) {
                val loopState = LoopCheckpointState(
                    loopNodeId = context.node.id,
                    currentIteration = iterIndex,
                    totalIterations = indices.size,
                    accumulatedOutputs = accumulatedOutputs.toList(),
                    nestedCheckpoint = e.resumeState,
                    currentAccumulator = toJsonElement(accumulator),
                    hasCurrentAccumulator = true
                )
                throw PauseFlowException(encodeLoopCheckpoint(loopState))
            }

            val outVal = subOutputs["output_data"] ?: subOutputs["output"] ?: subOutputs["data"]
                ?: subOutputs.values.firstOrNull()
            accumulator = outVal
            accumulatedOutputs.add(toJsonElement(outVal))
        }

        context.setOutputValue("output_data", accumulator)
    }

    private suspend fun executeInlineDynamicLoop(
        context: NodeExecutionContext,
        currentFlow: Flow,
        topology: LoopTopology,
        itemsToIterate: List<Any?>,
        checkpoint: LoopCheckpointState?
    ) {
        val syntheticInputNode = Node.FlowInputNode(
            id = SYNTHETIC_LOOP_INPUT_NODE_ID,
            position = Offset.Zero,
            outputs = listOf(
                OutputPort("item", "item", DataType.Primitive(PrimitiveType.ANY)),
                OutputPort("index", "index", DataType.Primitive(PrimitiveType.INT))
            )
        )
        val dynamicSubflow = buildDynamicLoopSubflow(
            flowName = "DynamicLoop_${context.node.id}",
            currentFlow = currentFlow,
            topology = topology,
            syntheticInputNode = syntheticInputNode
        )

        val startIteration = (checkpoint?.currentIteration ?: 0).coerceAtLeast(0)
        val collectedResults = checkpoint?.accumulatedOutputs
            ?.map { fromJsonElement(it) }
            ?.toMutableList()
            ?: mutableListOf()

        for (idx in startIteration until itemsToIterate.size) {
            yield()
            val item = itemsToIterate[idx]
            val params = mapOf(
                "${syntheticInputNode.id}_item" to toJsonElement(item),
                "${syntheticInputNode.id}_index" to toJsonElement(idx)
            )
            context.addLog("Executing for loop variant [$idx]: $item")
            val subOutputs = try {
                context.executeDynamicSubFlow(dynamicSubflow, params)
            } catch (e: PauseFlowException) {
                val loopState = LoopCheckpointState(
                    loopNodeId = context.node.id,
                    currentIteration = idx,
                    totalIterations = itemsToIterate.size,
                    accumulatedOutputs = collectedResults.map { toJsonElement(it) },
                    nestedCheckpoint = e.resumeState
                )
                throw PauseFlowException(encodeLoopCheckpoint(loopState))
            }
            val outVal = subOutputs["output_data"] ?: subOutputs["output"] ?: subOutputs["data"]
                ?: subOutputs.values.firstOrNull() ?: item
            collectedResults.add(outVal)
        }

        context.markNodesExecuted(topology.loopBodyNodeIds)
        context.setOutputValue("item", itemsToIterate.lastOrNull())
        context.setOutputValue("index", (itemsToIterate.size - 1).coerceAtLeast(0))
        context.setOutputValue("output_data", collectedResults)
    }

    private fun resolveForLoopItems(context: NodeExecutionContext): List<Any?> = when {
        context.getInputValue("items", null) != null -> {
            when (val itVal = context.getInputValue("items", null)) {
                is Iterable<*> -> itVal.toList()
                is JsonArray -> itVal.map { fromJsonElement(it) }
                else -> listOf(itVal)
            }
        }

        (context.getInputValue("enum_name", "") as? String)?.isNotBlank() == true -> {
            val enumName = (context.getInputValue("enum_name", "") as String).trim()
            val options = context.pluginEnums[enumName]
                ?: context.pluginEnums[enumName.substringAfterLast('.')]
                ?: if (enumName.contains(",")) {
                    enumName.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                } else {
                    null
                }
            options ?: emptyList()
        }

        context.getInputValue("input_data", null) is Iterable<*> -> {
            (context.getInputValue("input_data", null) as Iterable<*>).toList()
        }

        context.getInputValue("input_data", null) is JsonArray -> {
            (context.getInputValue("input_data", null) as JsonArray).map { fromJsonElement(it) }
        }

        else -> {
            val start = (context.getInputValue("start", 0) as? Number)?.toInt() ?: 0
            val end = (context.getInputValue("end", 10) as? Number)?.toInt() ?: 10
            val step = (context.getInputValue("step", 1) as? Number)?.toInt() ?: 1
            if (step != 0) {
                if (step > 0) (start until end step step).toList()
                else (start downTo end + 1 step (-step)).toList()
            } else {
                emptyList()
            }
        }
    }
}

/**
 * Executor for the "while" system node.
 * Executes connected downstream nodes or an external subflow repeatedly while condition evaluates
 * to true, using [FlowTopologyUtils.resolveLoopTopology] for junction-aware loop discovery and
 * [LoopCheckpointState] for pausable iteration checkpoints.
 */
class WhileNodeExecutor : NodeExecutor {
    override suspend fun execute(context: NodeExecutionContext) {
        val checkpoint = decodeLoopCheckpoint(context.resumeState)
        val subflowName = (context.getInputValue("subflow_name", "") as? String)?.trim().orEmpty()
        if (subflowName.isNotEmpty()) {
            executeExternalSubflowWhile(context, subflowName, checkpoint)
            return
        }

        var condition = checkpoint?.currentCondition
            ?: evaluateConditionBoolean(context.getInputValue("condition", true))
        var accumulator: Any? = resolveRestoredAccumulator(checkpoint, context)
        val maxIterations = (context.getInputValue("max_iterations", DEFAULT_WHILE_MAX_ITERATIONS) as? Number)
            ?.toInt() ?: DEFAULT_WHILE_MAX_ITERATIONS
        val currentFlow = context.currentFlow

        if (currentFlow != null) {
            val topology = FlowTopologyUtils.resolveLoopTopology(currentFlow, context.node.id)
            if (topology.loopBodyNodeIds.isNotEmpty()) {
                executeInlineDynamicWhile(
                    context = context,
                    currentFlow = currentFlow,
                    topology = topology,
                    initialCondition = condition,
                    initialAccumulator = accumulator,
                    maxIterations = maxIterations,
                    checkpoint = checkpoint
                )
                return
            }
        }

        context.setOutputValue("item", accumulator)
        context.setOutputValue("iteration", checkpoint?.currentIteration ?: 0)
        context.setOutputValue("output_data", accumulator)
    }

    private suspend fun executeExternalSubflowWhile(
        context: NodeExecutionContext,
        subflowName: String,
        checkpoint: LoopCheckpointState?
    ) {
        val subFlow = loadFlowDefinition(
            appDataDir = context.appDataDir,
            flowName = subflowName,
            missingErrorPrefix = "Subflow file not found"
        )

        var condition = checkpoint?.currentCondition
            ?: evaluateConditionBoolean(context.getInputValue("condition", true))
        var accumulator: Any? = resolveRestoredAccumulator(checkpoint, context)
        var iteration = (checkpoint?.currentIteration ?: 0).coerceAtLeast(0)
        val accumulatedOutputs = checkpoint?.accumulatedOutputs?.toMutableList() ?: mutableListOf()

        while (condition) {
            yield()
            val subParameters = mutableMapOf<String, JsonElement>()
            subFlow.nodes.filterIsInstance<Node.FlowInputNode>()
                .forEach { inputNode ->
                    val portName = inputNode.outputs.firstOrNull()?.name?.lowercase() ?: ""
                    val portId = inputNode.outputs.firstOrNull()?.id ?: ""
                    when {
                        portName == "condition" || portName == "cond" || portId == "condition" || portId == "cond" -> {
                            subParameters["${inputNode.id}"] = toJsonElement(condition)
                        }

                        portName == "input_data" || portName == "input" || portName == "data" ||
                            portId == "input_data" || portId == "input" || portId == "data" -> {
                            subParameters["${inputNode.id}"] = toJsonElement(accumulator)
                        }
                    }
                }

            context.addLog("Executing while loop iteration $iteration")
            val subOutputs = try {
                context.executeSubFlow(subflowName, subParameters)
            } catch (e: PauseFlowException) {
                val loopState = LoopCheckpointState(
                    loopNodeId = context.node.id,
                    currentIteration = iteration,
                    totalIterations = null,
                    accumulatedOutputs = accumulatedOutputs.toList(),
                    nestedCheckpoint = e.resumeState,
                    currentAccumulator = toJsonElement(accumulator),
                    hasCurrentAccumulator = true,
                    currentCondition = condition
                )
                throw PauseFlowException(encodeLoopCheckpoint(loopState))
            }

            val newAccumulator = subOutputs["output_data"] ?: subOutputs["output"] ?: subOutputs["data"]
            val newConditionVal = subOutputs["condition"] ?: subOutputs["cond"]

            if (newAccumulator != null ||
                subOutputs.containsKey("output_data") ||
                subOutputs.containsKey("output") ||
                subOutputs.containsKey("data")
            ) {
                accumulator = newAccumulator
            } else {
                val nonConditionOutput =
                    subOutputs.filterKeys { it != "condition" && it != "cond" }.values.firstOrNull()
                if (nonConditionOutput != null) {
                    accumulator = nonConditionOutput
                }
            }
            accumulatedOutputs.add(toJsonElement(accumulator))

            if (newConditionVal != null) {
                condition = evaluateConditionBoolean(newConditionVal)
            } else {
                context.addLog(
                    "Warning: while loop subflow did not return 'condition' or 'cond' output, exiting loop",
                    "WARN"
                )
                break
            }

            iteration++
        }

        context.setOutputValue("output_data", accumulator)
    }

    private suspend fun executeInlineDynamicWhile(
        context: NodeExecutionContext,
        currentFlow: Flow,
        topology: LoopTopology,
        initialCondition: Boolean,
        initialAccumulator: Any?,
        maxIterations: Int,
        checkpoint: LoopCheckpointState?
    ) {
        val syntheticInputNode = Node.FlowInputNode(
            id = SYNTHETIC_LOOP_INPUT_NODE_ID,
            position = Offset.Zero,
            outputs = listOf(
                OutputPort("item", "item", DataType.Primitive(PrimitiveType.ANY)),
                OutputPort("iteration", "iteration", DataType.Primitive(PrimitiveType.INT))
            )
        )
        val dynamicSubflow = buildDynamicLoopSubflow(
            flowName = "DynamicWhile_${context.node.id}",
            currentFlow = currentFlow,
            topology = topology,
            syntheticInputNode = syntheticInputNode
        )

        var condition = initialCondition
        var accumulator = initialAccumulator
        var iteration = (checkpoint?.currentIteration ?: 0).coerceAtLeast(0)
        val accumulatedOutputs = checkpoint?.accumulatedOutputs?.toMutableList() ?: mutableListOf()

        while (condition && iteration < maxIterations) {
            yield()
            val params = mapOf(
                "${syntheticInputNode.id}_item" to toJsonElement(accumulator),
                "${syntheticInputNode.id}_iteration" to toJsonElement(iteration)
            )
            context.addLog("Executing while loop iteration $iteration")
            val subOutputs = try {
                context.executeDynamicSubFlow(dynamicSubflow, params)
            } catch (e: PauseFlowException) {
                val loopState = LoopCheckpointState(
                    loopNodeId = context.node.id,
                    currentIteration = iteration,
                    totalIterations = maxIterations,
                    accumulatedOutputs = accumulatedOutputs.toList(),
                    nestedCheckpoint = e.resumeState,
                    currentAccumulator = toJsonElement(accumulator),
                    hasCurrentAccumulator = true,
                    currentCondition = condition
                )
                throw PauseFlowException(encodeLoopCheckpoint(loopState))
            }

            val newAccumulator = subOutputs["output_data"] ?: subOutputs["output"] ?: subOutputs["data"]
                ?: subOutputs.values.firstOrNull()
            if (newAccumulator != null) accumulator = newAccumulator
            accumulatedOutputs.add(toJsonElement(accumulator))

            val newCond = subOutputs["condition"] ?: subOutputs["cond"]
            if (newCond != null) {
                condition = evaluateConditionBoolean(newCond)
            }
            iteration++
        }

        context.markNodesExecuted(topology.loopBodyNodeIds)
        context.setOutputValue("item", accumulator)
        context.setOutputValue("iteration", iteration)
        context.setOutputValue("output_data", accumulator)
    }
}
