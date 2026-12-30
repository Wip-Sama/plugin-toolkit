package org.wip.plugintoolkit.features.job.logic

import kotlinx.coroutines.test.runTest
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.features.job.model.LoopCheckpointState
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.ConnectionPoint
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobType
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class LoopNodeExecutorsTest {

    @BeforeTest
    fun setup() {
        val appDataDir = "build/tmp/test_loop_nodes"
        val flowsDir = Path("$appDataDir/flows")
        if (!SystemFileSystem.exists(flowsDir)) {
            SystemFileSystem.createDirectories(flowsDir)
        }
        val dummyJson = """{"name":"dummy","nodes":[],"connections":[]}"""
        SystemFileSystem.sink(Path("$appDataDir/flows/dummy.json")).buffered().use {
            it.writeString(dummyJson)
        }
    }

    private class MockNodeExecutionContext(
        private val inputValues: Map<String, Any?>,
        override val resumeState: JsonElement? = null,
        override val currentFlow: Flow? = null,
        override val pluginEnums: Map<String, List<String>> = emptyMap(),
        override val node: Node.SystemNode = Node.SystemNode(
            id = 1,
            position = Offset.Zero,
            title = "Mock Loop",
            systemAction = "mock",
            inputs = emptyList(),
            outputs = emptyList()
        )
    ) : NodeExecutionContext {

        override val job = BackgroundJob(
            "1",
            "job",
            JobType.Flow,
            pluginId = "system",
            capabilityName = "mock",
            parameters = emptyMap<String, JsonElement>()
        )
        override val appDataDir = "build/tmp/test_loop_nodes"
        override val runtimeInferredTypes = emptyMap<Pair<Long, String>, DataType>()

        val outputs = mutableMapOf<String, Any?>()
        val executedNodeIds = mutableSetOf<Long>()
        var subflowCallCount = 0
        var subflowOutputsToReturn: List<Map<String, Any?>> = emptyList()
        var throwPauseOnCallIndex: Int? = null

        var dynamicSubflowCallCount = 0
        var dynamicSubflowOutputsToReturn: List<Map<String, Any?>> = emptyList()
        var throwPauseOnDynamicCallIndex: Int? = null
        val capturedDynamicSubflows = mutableListOf<Flow>()
        val capturedDynamicParameters = mutableListOf<Map<String, JsonElement>>()

        override fun getInputValue(portId: String, defaultValue: Any?): Any? {
            return inputValues[portId] ?: defaultValue
        }

        override fun setOutputValue(portId: String, value: Any?) {
            outputs[portId] = value
        }

        override fun addLog(message: String, level: String) {}

        override fun markNodesExecuted(nodeIds: Set<Long>) {
            executedNodeIds.addAll(nodeIds)
        }

        override suspend fun executeDynamicSubFlow(flow: Flow, parameters: Map<String, JsonElement>): Map<String, Any?> {
            if (throwPauseOnDynamicCallIndex == dynamicSubflowCallCount) {
                throw PauseFlowException(JsonPrimitive("dyn-paused-at-$dynamicSubflowCallCount"))
            }
            capturedDynamicSubflows.add(flow)
            capturedDynamicParameters.add(parameters)
            val res = dynamicSubflowOutputsToReturn.getOrNull(dynamicSubflowCallCount) ?: emptyMap()
            dynamicSubflowCallCount++
            return res
        }

        override suspend fun executeSubFlow(flowName: String, parameters: Map<String, JsonElement>): Map<String, Any?> {
            if (throwPauseOnCallIndex == subflowCallCount) {
                throw PauseFlowException(JsonPrimitive("paused-at-$subflowCallCount"))
            }
            val res = subflowOutputsToReturn.getOrNull(subflowCallCount) ?: emptyMap()
            subflowCallCount++
            return res
        }
    }

    @Test
    fun testForNodeExecutionWithSubflow() = runTest {
        val context = MockNodeExecutionContext(
            inputValues = mapOf("start" to 0, "end" to 3, "step" to 1, "subflow_name" to "dummy", "input_data" to 0)
        )
        context.subflowOutputsToReturn = listOf(
            mapOf("output_data" to 1),
            mapOf("output_data" to 2),
            mapOf("output_data" to 3)
        )

        val executor = ForNodeExecutor()
        executor.execute(context)

        assertEquals(3, context.subflowCallCount)
        assertEquals(3, context.outputs["output_data"])
    }

    @Test
    fun testForNodePauseAndResume() = runTest {
        val context1 = MockNodeExecutionContext(
            inputValues = mapOf("start" to 0, "end" to 3, "step" to 1, "subflow_name" to "dummy", "input_data" to 0)
        )
        context1.throwPauseOnCallIndex = 1
        context1.subflowOutputsToReturn = listOf(mapOf("output_data" to 10))

        val executor = ForNodeExecutor()

        val pauseException = assertFailsWith<PauseFlowException> {
            executor.execute(context1)
        }

        val state = pauseException.resumeState
        val checkpoint = decodeLoopCheckpoint(state)
        assertNotNull(checkpoint)
        assertEquals(1L, checkpoint.loopNodeId)
        assertEquals(1, checkpoint.currentIteration)
        assertEquals(3, checkpoint.totalIterations)
        assertEquals(listOf(JsonPrimitive(10)), checkpoint.accumulatedOutputs)
        assertEquals(JsonPrimitive(10), checkpoint.currentAccumulator)
        assertEquals(JsonPrimitive("paused-at-1"), checkpoint.nestedCheckpoint)

        val context2 = MockNodeExecutionContext(
            inputValues = mapOf("start" to 0, "end" to 3, "step" to 1, "subflow_name" to "dummy", "input_data" to 0),
            resumeState = state
        )
        context2.subflowOutputsToReturn = listOf(
            mapOf("output_data" to 20),
            mapOf("output_data" to 30)
        )

        executor.execute(context2)

        assertEquals(2, context2.subflowCallCount)
        assertEquals(30, context2.outputs["output_data"])
    }

    @Test
    fun testForNodeInlineJunctionWiredDiscoveryAndPauseResume() = runTest {
        val forNode = Node.SystemNode(
            id = 10L,
            position = Offset.Zero,
            title = "For Loop",
            systemAction = "for",
            inputs = emptyList(),
            outputs = listOf(
                OutputPort("item", "item", DataType.Primitive(PrimitiveType.ANY)),
                OutputPort("output_data", "output_data", DataType.Primitive(PrimitiveType.ANY))
            )
        )
        val bodyNodeA = Node.SystemNode(
            id = 20L,
            position = Offset.Zero,
            title = "Body A",
            systemAction = "log",
            inputs = emptyList(),
            outputs = listOf(OutputPort("output", "output", DataType.Primitive(PrimitiveType.ANY)))
        )
        val bodyNodeB = Node.SystemNode(
            id = 21L,
            position = Offset.Zero,
            title = "Body B",
            systemAction = "log",
            inputs = emptyList(),
            outputs = listOf(OutputPort("output", "output", DataType.Primitive(PrimitiveType.ANY)))
        )
        val postLoopNode = Node.SystemNode(
            id = 30L,
            position = Offset.Zero,
            title = "Post Loop",
            systemAction = "log",
            inputs = emptyList(),
            outputs = emptyList()
        )
        val junctionToBody = ConnectionPoint(id = 100L, position = Offset(10f, 10f))
        val junctionInBody = ConnectionPoint(id = 101L, position = Offset(20f, 10f))
        val junctionToPost = ConnectionPoint(id = 102L, position = Offset(30f, 20f))

        val flow = Flow(
            name = "JunctionWiredLoopFlow",
            nodes = listOf(forNode, bodyNodeA, bodyNodeB, postLoopNode),
            junctions = listOf(junctionToBody, junctionInBody, junctionToPost),
            connections = listOf(
                // For.item -> J100 -> BodyA -> J101 -> BodyB
                Connection(sourceNodeId = 10L, sourcePortId = "item", targetNodeId = -1L, targetPortId = "", targetJunctionId = 100L),
                Connection(sourceNodeId = -1L, sourcePortId = "", sourceJunctionId = 100L, targetNodeId = 20L, targetPortId = "message"),
                Connection(sourceNodeId = 20L, sourcePortId = "output", targetNodeId = -1L, targetPortId = "", targetJunctionId = 101L),
                Connection(sourceNodeId = -1L, sourcePortId = "", sourceJunctionId = 101L, targetNodeId = 21L, targetPortId = "message"),
                // For.output_data -> J102 -> PostLoop
                Connection(sourceNodeId = 10L, sourcePortId = "output_data", targetNodeId = -1L, targetPortId = "", targetJunctionId = 102L),
                Connection(sourceNodeId = -1L, sourcePortId = "", sourceJunctionId = 102L, targetNodeId = 30L, targetPortId = "message")
            )
        )

        val ctx1 = MockNodeExecutionContext(
            inputValues = mapOf("items" to listOf("A", "B", "C"), "subflow_name" to ""),
            currentFlow = flow,
            node = forNode
        )
        ctx1.dynamicSubflowOutputsToReturn = listOf(mapOf("output" to "out_A"))
        ctx1.throwPauseOnDynamicCallIndex = 1

        val executor = ForNodeExecutor()
        val pauseEx = assertFailsWith<PauseFlowException> {
            executor.execute(ctx1)
        }
        val cp = decodeLoopCheckpoint(pauseEx.resumeState)
        assertNotNull(cp)
        assertEquals(10L, cp.loopNodeId)
        assertEquals(1, cp.currentIteration)
        assertEquals(3, cp.totalIterations)
        assertEquals(listOf(JsonPrimitive("out_A")), cp.accumulatedOutputs)
        assertEquals(JsonPrimitive("dyn-paused-at-1"), cp.nestedCheckpoint)

        // Verify dynamic subflow discovered both junction-wired body nodes and excluded postLoopNode
        assertEquals(1, ctx1.capturedDynamicSubflows.size)
        val bodyIds = ctx1.capturedDynamicSubflows.first().nodes.map { it.id }.toSet()
        assertEquals(true, 20L in bodyIds)
        assertEquals(true, 21L in bodyIds)
        assertEquals(false, 30L in bodyIds)

        val ctx2 = MockNodeExecutionContext(
            inputValues = mapOf("items" to listOf("A", "B", "C"), "subflow_name" to ""),
            resumeState = pauseEx.resumeState,
            currentFlow = flow,
            node = forNode
        )
        ctx2.dynamicSubflowOutputsToReturn = listOf(
            mapOf("output" to "out_B"),
            mapOf("output" to "out_C")
        )
        executor.execute(ctx2)

        assertEquals(2, ctx2.dynamicSubflowCallCount)
        assertEquals(setOf(20L, 21L), ctx2.executedNodeIds)
        assertEquals(listOf("out_A", "out_B", "out_C"), ctx2.outputs["output_data"])
    }

    @Test
    fun testWhileNodeInlineAndExternalPauseResume() = runTest {
        // 1. External subflow while pause & resume
        val extCtx1 = MockNodeExecutionContext(
            inputValues = mapOf("condition" to true, "subflow_name" to "dummy", "input_data" to 1)
        )
        extCtx1.subflowOutputsToReturn = listOf(mapOf("output_data" to 2, "condition" to true))
        extCtx1.throwPauseOnCallIndex = 1

        val whileExecutor = WhileNodeExecutor()
        val extPause = assertFailsWith<PauseFlowException> {
            whileExecutor.execute(extCtx1)
        }
        val extCp = decodeLoopCheckpoint(extPause.resumeState)
        assertNotNull(extCp)
        assertEquals(1, extCp.currentIteration)
        assertEquals(true, extCp.currentCondition)
        assertEquals(JsonPrimitive(2), extCp.currentAccumulator)

        val extCtx2 = MockNodeExecutionContext(
            inputValues = mapOf("condition" to true, "subflow_name" to "dummy", "input_data" to 1),
            resumeState = extPause.resumeState
        )
        extCtx2.subflowOutputsToReturn = listOf(mapOf("output_data" to 3, "condition" to false))
        whileExecutor.execute(extCtx2)
        assertEquals(1, extCtx2.subflowCallCount)
        assertEquals(3, extCtx2.outputs["output_data"])

        // 2. Inline dynamic while with junction-wired body pause & resume
        val whileNode = Node.SystemNode(
            id = 50L,
            position = Offset.Zero,
            title = "While Loop",
            systemAction = "while",
            inputs = emptyList(),
            outputs = listOf(
                OutputPort("item", "item", DataType.Primitive(PrimitiveType.ANY)),
                OutputPort("output_data", "output_data", DataType.Primitive(PrimitiveType.ANY))
            )
        )
        val stepNode = Node.SystemNode(
            id = 51L,
            position = Offset.Zero,
            title = "Step",
            systemAction = "log",
            inputs = emptyList(),
            outputs = listOf(OutputPort("output", "output", DataType.Primitive(PrimitiveType.ANY)))
        )
        val postNode = Node.SystemNode(
            id = 52L,
            position = Offset.Zero,
            title = "After While",
            systemAction = "log",
            inputs = emptyList(),
            outputs = emptyList()
        )
        val junc = ConnectionPoint(id = 200L, position = Offset.Zero)
        val inlineFlow = Flow(
            name = "WhileInlineFlow",
            nodes = listOf(whileNode, stepNode, postNode),
            junctions = listOf(junc),
            connections = listOf(
                Connection(sourceNodeId = 50L, sourcePortId = "item", targetNodeId = -1L, targetPortId = "", targetJunctionId = 200L),
                Connection(sourceNodeId = -1L, sourcePortId = "", sourceJunctionId = 200L, targetNodeId = 51L, targetPortId = "message"),
                Connection(sourceNodeId = 50L, sourcePortId = "output_data", targetNodeId = 52L, targetPortId = "message")
            )
        )
        val inCtx1 = MockNodeExecutionContext(
            inputValues = mapOf("condition" to true, "input_data" to "v0", "max_iterations" to 5, "subflow_name" to ""),
            currentFlow = inlineFlow,
            node = whileNode
        )
        inCtx1.dynamicSubflowOutputsToReturn = listOf(mapOf("output_data" to "v1", "condition" to true))
        inCtx1.throwPauseOnDynamicCallIndex = 1

        val inPause = assertFailsWith<PauseFlowException> {
            whileExecutor.execute(inCtx1)
        }
        val inCp = decodeLoopCheckpoint(inPause.resumeState)
        assertNotNull(inCp)
        assertEquals(50L, inCp.loopNodeId)
        assertEquals(1, inCp.currentIteration)
        assertEquals(5, inCp.totalIterations)
        assertEquals(JsonPrimitive("v1"), inCp.currentAccumulator)
        assertEquals(true, inCp.currentCondition)

        val inCtx2 = MockNodeExecutionContext(
            inputValues = mapOf("condition" to true, "input_data" to "v0", "max_iterations" to 5, "subflow_name" to ""),
            resumeState = inPause.resumeState,
            currentFlow = inlineFlow,
            node = whileNode
        )
        inCtx2.dynamicSubflowOutputsToReturn = listOf(mapOf("output_data" to "v2", "condition" to false))
        whileExecutor.execute(inCtx2)

        assertEquals(1, inCtx2.dynamicSubflowCallCount)
        assertEquals(setOf(51L), inCtx2.executedNodeIds)
        assertEquals("v2", inCtx2.outputs["output_data"])
        assertEquals(2, inCtx2.outputs["iteration"])
    }

    @Test
    fun testForNodeIteratingEnumVariantsInFlow() = runTest {
        val forNode = Node.SystemNode(
            id = 1L,
            position = Offset.Zero,
            title = "For Node",
            systemAction = "for",
            inputs = emptyList(),
            outputs = listOf(
                OutputPort("item", "item", DataType.Primitive(org.wip.plugintoolkit.api.PrimitiveType.ANY)),
                OutputPort("output_data", "output_data", DataType.Primitive(org.wip.plugintoolkit.api.PrimitiveType.ANY))
            )
        )
        val downstreamNode = Node.SystemNode(
            id = 2L,
            position = Offset.Zero,
            title = "Process Variant",
            systemAction = "log",
            inputs = emptyList(),
            outputs = listOf(OutputPort("output", "output", DataType.Primitive(org.wip.plugintoolkit.api.PrimitiveType.ANY)))
        )
        val testFlow = Flow(
            name = "EnumIterationTestFlow",
            nodes = listOf(forNode, downstreamNode),
            connections = listOf(
                Connection(
                    sourceNodeId = 1L,
                    sourcePortId = "item",
                    targetNodeId = 2L,
                    targetPortId = "message"
                )
            )
        )

        val context = MockNodeExecutionContext(
            inputValues = mapOf(
                "enum_name" to "AIModelArchitecture",
                "subflow_name" to ""
            ),
            currentFlow = testFlow,
            pluginEnums = mapOf(
                "AIModelArchitecture" to listOf("FAST_INFERENCE", "HIGH_PRECISION", "CUSTOM_CHECKPOINT")
            )
        )
        context.dynamicSubflowOutputsToReturn = listOf(
            mapOf("output" to "Result for FAST_INFERENCE"),
            mapOf("output" to "Result for HIGH_PRECISION"),
            mapOf("output" to "Result for CUSTOM_CHECKPOINT")
        )

        val executor = ForNodeExecutor()
        executor.execute(context)

        assertEquals(3, context.dynamicSubflowCallCount)
        assertEquals(
            listOf("Result for FAST_INFERENCE", "Result for HIGH_PRECISION", "Result for CUSTOM_CHECKPOINT"),
            context.outputs["output_data"]
        )
        assertEquals(setOf(2L), context.executedNodeIds)
    }

    @Test
    fun testForNodeIteratingListItemsInFlow() = runTest {
        val forNode = Node.SystemNode(
            id = 10L,
            position = Offset.Zero,
            title = "For Node",
            systemAction = "for",
            inputs = emptyList(),
            outputs = listOf(OutputPort("item", "item", DataType.Primitive(org.wip.plugintoolkit.api.PrimitiveType.ANY)))
        )
        val targetNode = Node.SystemNode(
            id = 20L,
            position = Offset.Zero,
            title = "Process Item",
            systemAction = "log",
            inputs = emptyList(),
            outputs = emptyList()
        )
        val testFlow = Flow(
            name = "ListIterationTestFlow",
            nodes = listOf(forNode, targetNode),
            connections = listOf(
                Connection(sourceNodeId = 10L, sourcePortId = "item", targetNodeId = 20L, targetPortId = "data")
            )
        )

        val context = MockNodeExecutionContext(
            inputValues = mapOf(
                "items" to listOf("Item1", "Item2"),
                "subflow_name" to ""
            ),
            currentFlow = testFlow,
            node = forNode
        )
        context.dynamicSubflowOutputsToReturn = listOf(
            mapOf("output_data" to "Processed: Item1"),
            mapOf("output_data" to "Processed: Item2")
        )

        val executor = ForNodeExecutor()
        executor.execute(context)

        assertEquals(2, context.dynamicSubflowCallCount)
        assertEquals(listOf("Processed: Item1", "Processed: Item2"), context.outputs["output_data"])
        assertEquals("Item2", context.outputs["item"])
    }

    @Test
    fun testConditionalNodeWithExpectedValueMatch() = runTest {
        val context = MockNodeExecutionContext(
            inputValues = mapOf(
                "condition" to "FAST_INFERENCE",
                "expected_value" to "FAST_INFERENCE",
                "input_data" to "Payload"
            )
        )
        val executor = ConditionalNodeExecutor()
        executor.execute(context)

        assertEquals("Payload", context.outputs["if_true"])
        assertEquals(null, context.outputs["if_false"])
    }

    @Test
    fun testConditionalNodeWithExpectedValueMismatch() = runTest {
        val context = MockNodeExecutionContext(
            inputValues = mapOf(
                "condition" to "HIGH_PRECISION",
                "expected_value" to "FAST_INFERENCE",
                "input_data" to "Payload"
            )
        )
        val executor = ConditionalNodeExecutor()
        executor.execute(context)

        assertEquals(null, context.outputs["if_true"])
        assertEquals("Payload", context.outputs["if_false"])
    }

    @Test
    fun testWhileNodeInitiallyFalseStillMarksInlineLoopBodyExecuted() = runTest {
        val whileNode = Node.SystemNode(
            id = 60L,
            position = Offset.Zero,
            title = "While False",
            systemAction = "while",
            inputs = emptyList(),
            outputs = listOf(
                OutputPort("item", "item", DataType.Primitive(PrimitiveType.ANY)),
                OutputPort("output_data", "output_data", DataType.Primitive(PrimitiveType.ANY))
            )
        )
        val bodyNode = Node.SystemNode(
            id = 61L,
            position = Offset.Zero,
            title = "Body",
            systemAction = "log",
            inputs = emptyList(),
            outputs = listOf(OutputPort("output", "output", DataType.Primitive(PrimitiveType.ANY)))
        )
        val postNode = Node.SystemNode(
            id = 62L,
            position = Offset.Zero,
            title = "Post",
            systemAction = "log",
            inputs = emptyList(),
            outputs = emptyList()
        )
        val flow = Flow(
            name = "WhileFalseInline",
            nodes = listOf(whileNode, bodyNode, postNode),
            connections = listOf(
                Connection(60L, "item", 61L, "message"),
                Connection(60L, "output_data", 62L, "message")
            )
        )
        val ctx = MockNodeExecutionContext(
            inputValues = mapOf("condition" to false, "input_data" to "initial", "subflow_name" to ""),
            currentFlow = flow,
            node = whileNode
        )
        WhileNodeExecutor().execute(ctx)

        assertEquals(0, ctx.dynamicSubflowCallCount)
        assertEquals(setOf(61L), ctx.executedNodeIds)
        assertEquals("initial", ctx.outputs["output_data"])
        assertEquals(0, ctx.outputs["iteration"])
    }

    @Test
    fun testDynamicLoopSubflowPreservesBodyDefaultValuesAndNullAccumulatorResume() = runTest {
        val forNode = Node.SystemNode(
            id = 70L,
            position = Offset.Zero,
            title = "For",
            systemAction = "for",
            inputs = emptyList(),
            outputs = listOf(OutputPort("item", "item", DataType.Primitive(PrimitiveType.ANY)))
        )
        val bodyNode = Node.SystemNode(
            id = 71L,
            position = Offset.Zero,
            title = "Body",
            systemAction = "log",
            inputs = emptyList(),
            outputs = listOf(OutputPort("output", "output", DataType.Primitive(PrimitiveType.ANY)))
        )
        val outsideNode = Node.SystemNode(
            id = 72L,
            position = Offset.Zero,
            title = "Outside",
            systemAction = "log",
            inputs = emptyList(),
            outputs = emptyList()
        )
        val flow = Flow(
            name = "DefaultValuesLoopFlow",
            nodes = listOf(forNode, bodyNode, outsideNode),
            connections = listOf(Connection(70L, "item", 71L, "message")),
            defaultValues = mapOf(
                "71_prefix" to JsonPrimitive("keep-me"),
                "72_other" to JsonPrimitive("do-not-copy")
            )
        )
        val ctx = MockNodeExecutionContext(
            inputValues = mapOf("items" to listOf("x"), "subflow_name" to ""),
            currentFlow = flow,
            node = forNode
        )
        ctx.dynamicSubflowOutputsToReturn = listOf(mapOf("output" to "done"))
        ForNodeExecutor().execute(ctx)

        assertEquals(1, ctx.capturedDynamicSubflows.size)
        assertEquals(
            mapOf("71_prefix" to JsonPrimitive("keep-me")),
            ctx.capturedDynamicSubflows.first().defaultValues
        )

        // Explicit JsonNull currentAccumulator (with hasCurrentAccumulator=true) must restore null
        // across JSON round-trip rather than falling back to an earlier non-null accumulated output
        val nullAccCheckpoint = encodeLoopCheckpoint(
            LoopCheckpointState(
                loopNodeId = 1L,
                currentIteration = 2,
                totalIterations = 2,
                accumulatedOutputs = listOf(JsonPrimitive("prev-non-null")),
                currentAccumulator = JsonNull,
                hasCurrentAccumulator = true
            )
        )
        val resumeCtx = MockNodeExecutionContext(
            inputValues = mapOf("start" to 0, "end" to 2, "step" to 1, "subflow_name" to "dummy", "input_data" to "init"),
            resumeState = nullAccCheckpoint
        )
        ForNodeExecutor().execute(resumeCtx)
        assertEquals(null, resumeCtx.outputs["output_data"])
    }
}
