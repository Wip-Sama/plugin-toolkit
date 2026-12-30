package org.wip.plugintoolkit.features.job.logic

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.FileAccess
import org.wip.plugintoolkit.api.ParameterMetadata
import org.wip.plugintoolkit.api.ParameterRole
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.ConnectionPoint
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.InputPort
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.flows.model.SubflowPortMapping
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.ComputedPortValue
import org.wip.plugintoolkit.features.job.model.ComputedValuePayload
import org.wip.plugintoolkit.features.job.model.DurableFlowRun
import org.wip.plugintoolkit.features.job.model.FlowNodeRunState
import org.wip.plugintoolkit.features.job.model.FlowNodeStatus
import org.wip.plugintoolkit.features.job.model.FlowRunCheckpoint
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.model.LoopCheckpointState
import org.wip.plugintoolkit.features.job.model.nodeTypeIdentifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class FlowInvalidationEngineTest {

    private val fixedNow = Instant.fromEpochMilliseconds(1_750_000_000_000L)
    private val engine = FlowInvalidationEngine(clockNow = { fixedNow })
    private val testScratchRoot = "/tmp/ptk_invalidation_test"

    private fun sysNode(
        id: Long,
        action: String,
        title: String = action,
        inputs: List<InputPort> = emptyList(),
        outputs: List<OutputPort> = listOf(OutputPort("output", "output", DataType.Primitive(PrimitiveType.ANY)))
    ): Node.SystemNode = Node.SystemNode(
        id = id,
        position = Offset.Zero,
        title = title,
        systemAction = action,
        inputs = inputs,
        outputs = outputs
    )

    private fun capNode(
        id: Long,
        capName: String,
        fileAccess: FileAccess? = null,
        parameters: Map<String, ParameterMetadata>? = null,
        inputs: List<InputPort> = emptyList()
    ): Node.CapabilityNode = Node.CapabilityNode(
        id = id,
        position = Offset.Zero,
        pluginInfo = PluginInfo("org.test.plugin", "Test Plugin", "1.0.0", "Test"),
        capability = Capability(
            name = capName,
            description = capName,
            parameters = parameters,
            returnType = DataType.Primitive(PrimitiveType.STRING),
            fileAccess = fileAccess
        ),
        inputs = inputs,
        outputs = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.STRING)))
    )

    private fun completedState(node: Node, attempt: Int = 1, artifacts: List<String> = emptyList()): FlowNodeRunState =
        FlowNodeRunState(
            nodeId = node.id,
            title = node.title,
            nodeType = nodeTypeIdentifier(node),
            status = FlowNodeStatus.COMPLETED,
            attempt = attempt,
            durationMs = 42L,
            outputSummary = "ok",
            artifactPaths = artifacts
        )

    @Test
    fun testForwardBfsInvalidationPreservesUpstreamAndSiblingBranches() {
        // Graph: Input(1) -> A(2) -> B(3)
        //                 \-> SibX(4) -> SibY(5)
        val n1 = Node.FlowInputNode(1L, Offset.Zero, listOf(OutputPort("out", "out", DataType.Primitive(PrimitiveType.STRING))))
        val n2 = capNode(2L, "stepA")
        val n3 = capNode(3L, "stepB")
        val n4 = capNode(4L, "sibX")
        val n5 = capNode(5L, "sibY")
        val flow = Flow(
            name = "BranchingFlow",
            nodes = listOf(n1, n2, n3, n4, n5),
            connections = listOf(
                Connection(1L, "out", 2L, "in"),
                Connection(2L, "result", 3L, "in"),
                Connection(1L, "out", 4L, "in"),
                Connection(4L, "result", 5L, "in")
            )
        )
        val run = DurableFlowRun(
            runId = "run-1",
            jobId = "job-1",
            flowName = flow.name,
            flowSnapshot = flow,
            scratchRoot = testScratchRoot,
            nodeStates = mapOf(
                1L to completedState(n1, attempt = 1),
                2L to completedState(n2, attempt = 2, artifacts = listOf("artifacts/node_2_a2/out.bin")),
                3L to completedState(n3, attempt = 1, artifacts = listOf("artifacts/node_3_a1/out.bin")),
                4L to completedState(n4, attempt = 1),
                5L to FlowNodeRunState(5L, n5.title, nodeTypeIdentifier(n5), FlowNodeStatus.PENDING)
            ),
            checkpoint = FlowRunCheckpoint(
                executedNodeIds = setOf(1L, 2L, 3L, 4L),
                activeNodes = setOf(1L, 2L, 3L, 4L, 5L),
                computedValues = listOf(
                    ComputedPortValue(1L, "out", ComputedValuePayload.Inline(JsonPrimitive("hello"))),
                    ComputedPortValue(2L, "result", ComputedValuePayload.SpillRef("artifacts/node_2_a2/output_result.json", 70_000L)),
                    ComputedPortValue(3L, "result", ComputedValuePayload.Inline(JsonPrimitive("b_out"))),
                    ComputedPortValue(4L, "result", ComputedValuePayload.Inline(JsonPrimitive("sib_out")))
                ),
                capabilityResumeStates = mapOf(2L to JsonPrimitive("cap2"), 4L to JsonPrimitive("cap4")),
                nodeActiveElapsedMs = mapOf(1L to 10L, 2L to 20L, 3L to 30L, 4L to 40L)
            )
        )

        val plan = engine.planInvalidation(run, fromNodeId = 2L)
        assertFalse(plan.promotedFromLoopBody)
        assertEquals(2L, plan.effectiveRootNodeId)
        assertEquals(listOf(2L, 3L), plan.invalidatedNodeIds)
        assertEquals(listOf(1L, 4L), plan.preservedNodeIds)
        assertEquals(listOf(5L), plan.pendingNodeIds)
        assertFalse(plan.requiresConfirmation)
        assertNull(plan.reason)

        val result = engine.applyInvalidation(run, plan)
        assertTrue(result.mutated)
        assertEquals(listOf("artifacts/node_2_a2/out.bin", "artifacts/node_3_a1/out.bin"), result.invalidatedArtifactPaths)
        assertEquals(listOf("artifacts/node_2_a2/output_result.json"), result.spilledFilesToDelete)

        val updated = result.updatedRun
        assertEquals(fixedNow, updated.updatedAt)
        assertEquals(FlowNodeStatus.COMPLETED, updated.nodeStates[1L]?.status)
        assertEquals(FlowNodeStatus.INVALIDATED, updated.nodeStates[2L]?.status)
        assertEquals(2, updated.nodeStates[2L]?.attempt, "Attempt counter must be preserved so re-runs bump to attempt+1")
        assertEquals(FlowNodeStatus.INVALIDATED, updated.nodeStates[3L]?.status)
        assertEquals(FlowNodeStatus.COMPLETED, updated.nodeStates[4L]?.status)
        assertEquals(FlowNodeStatus.PENDING, updated.nodeStates[5L]?.status)

        val cp = assertNotNull(updated.checkpoint)
        assertEquals(setOf(1L, 4L), cp.executedNodeIds)
        // Sibling active node (5) preserved; root (2) re-seeded because upstream (1) completed; downstream (3) cleared!
        assertTrue(2L in cp.activeNodes)
        assertTrue(5L in cp.activeNodes)
        assertFalse(3L in cp.activeNodes)
        assertEquals(setOf(1L, 4L), cp.computedValues.map { it.nodeId }.toSet())
        assertEquals(mapOf(4L to JsonPrimitive("cap4")), cp.capabilityResumeStates)
        assertEquals(mapOf(1L to 10L, 4L to 40L), cp.nodeActiveElapsedMs)
    }

    @Test
    fun testConditionalDualBranchClearingAndInactiveBranchGuard() {
        // Input(1) -> Cond(2) --if_true--> TrueNode(3) -> Join(5)
        //                     \-if_false-> FalseNode(4) -> Join(5)
        val n1 = Node.FlowInputNode(1L, Offset.Zero, listOf(OutputPort("out", "out", DataType.Primitive(PrimitiveType.BOOLEAN))))
        val cond = sysNode(
            2L,
            "conditional",
            "Branch",
            outputs = listOf(
                OutputPort("if_true", "If True", DataType.Primitive(PrimitiveType.ANY)),
                OutputPort("if_false", "If False", DataType.Primitive(PrimitiveType.ANY))
            )
        )
        val trueNode = capNode(3L, "trueBranch")
        val falseNode = capNode(4L, "falseBranch")
        val joinNode = capNode(5L, "joinNode")

        val flow = Flow(
            name = "ConditionalFlow",
            nodes = listOf(n1, cond, trueNode, falseNode, joinNode),
            connections = listOf(
                Connection(1L, "out", 2L, "condition"),
                Connection(2L, "if_true", 3L, "in"),
                Connection(2L, "if_false", 4L, "in"),
                Connection(3L, "result", 5L, "in"),
                Connection(4L, "result", 5L, "in")
            )
        )
        val run = DurableFlowRun(
            runId = "run-cond",
            jobId = "job-cond",
            flowName = flow.name,
            flowSnapshot = flow,
            scratchRoot = testScratchRoot,
            nodeStates = mapOf(
                1L to completedState(n1),
                2L to completedState(cond),
                3L to completedState(trueNode),
                4L to FlowNodeRunState(4L, falseNode.title, nodeTypeIdentifier(falseNode), FlowNodeStatus.SKIPPED),
                5L to completedState(joinNode)
            ),
            checkpoint = FlowRunCheckpoint(
                executedNodeIds = setOf(1L, 2L, 3L, 5L),
                activeNodes = setOf(1L, 2L, 3L, 5L),
                computedValues = listOf(
                    ComputedPortValue(2L, "if_true", ComputedValuePayload.Inline(JsonPrimitive("payload"))),
                    ComputedPortValue(2L, "if_false", ComputedValuePayload.Inline(JsonNull)),
                    ComputedPortValue(3L, "result", ComputedValuePayload.Inline(JsonPrimitive("true_res"))),
                    ComputedPortValue(5L, "result", ComputedValuePayload.Inline(JsonPrimitive("join_res")))
                )
            )
        )

        // 1. Targeting inactive/skipped branch node (4) must return 0 invalidated work with explicit reason.
        val skippedPlan = engine.planInvalidation(run, fromNodeId = 4L)
        assertTrue(skippedPlan.invalidatedNodeIds.isEmpty())
        assertFalse(skippedPlan.requiresConfirmation)
        val reason = assertNotNull(skippedPlan.reason)
        assertTrue(reason.contains("2"), "Reason should instruct caller to invalidate conditional node 2: $reason")
        assertTrue(reason.contains("conditional", ignoreCase = true))
        val skippedMutation = engine.applyInvalidation(run, skippedPlan)
        assertFalse(skippedMutation.mutated)
        assertEquals(run, skippedMutation.updatedRun)

        // 2. Targeting join node (5) must succeed and re-seed 5 (ignoring skipped branch 4).
        val joinPlan = engine.planInvalidation(run, fromNodeId = 5L)
        assertEquals(listOf(5L), joinPlan.invalidatedNodeIds)
        val joinResult = engine.applyInvalidation(run, joinPlan)
        val joinCp = assertNotNull(joinResult.updatedRun.checkpoint)
        assertTrue(5L in joinCp.activeNodes)
        assertEquals(setOf(1L, 2L, 3L), joinCp.executedNodeIds)

        // 3. Targeting conditional (2) must traverse BOTH if_true (3) and if_false (4) + join (5) and clear downstream activeNodes.
        val condPlan = engine.planInvalidation(run, fromNodeId = 2L)
        assertEquals(setOf(2L, 3L, 4L, 5L), condPlan.invalidatedNodeIds.toSet())
        assertEquals(listOf(1L), condPlan.preservedNodeIds)
        val condResult = engine.applyInvalidation(run, condPlan)
        val condCp = assertNotNull(condResult.updatedRun.checkpoint)
        assertEquals(setOf(1L), condCp.executedNodeIds)
        assertTrue(2L in condCp.activeNodes)
        assertFalse(3L in condCp.activeNodes)
        assertFalse(4L in condCp.activeNodes)
        assertFalse(5L in condCp.activeNodes)
    }

    @Test
    fun testForLoopBodyPromotionThroughJunctionsAndPostLoopPreservation() {
        // Input(1) -> For(2) --item--> [J100] -> BodyA(3) -> BodyB(4)
        //                   \-output_data-> [J101] -> PostA(5) -> PostB(6)
        val n1 = Node.FlowInputNode(1L, Offset.Zero, listOf(OutputPort("out", "out", DataType.Primitive(PrimitiveType.ANY))))
        val forNode = sysNode(
            2L,
            "for",
            "Loop Items",
            outputs = listOf(
                OutputPort("item", "item", DataType.Primitive(PrimitiveType.ANY)),
                OutputPort("output_data", "output_data", DataType.Primitive(PrimitiveType.ANY))
            )
        )
        val bodyA = capNode(3L, "bodyA")
        val bodyB = capNode(4L, "bodyB")
        val postA = capNode(5L, "postA")
        val postB = capNode(6L, "postB")

        val flow = Flow(
            name = "LoopAtomicFlow",
            nodes = listOf(n1, forNode, bodyA, bodyB, postA, postB),
            junctions = listOf(ConnectionPoint(100L, Offset.Zero), ConnectionPoint(101L, Offset.Zero)),
            connections = listOf(
                Connection(1L, "out", 2L, "items"),
                Connection(2L, "item", -1L, "", targetJunctionId = 100L),
                Connection(-1L, "", 3L, "in", sourceJunctionId = 100L),
                Connection(3L, "result", 4L, "in"),
                Connection(2L, "output_data", -1L, "", targetJunctionId = 101L),
                Connection(-1L, "", 5L, "in", sourceJunctionId = 101L),
                Connection(5L, "result", 6L, "in")
            )
        )
        val run = DurableFlowRun(
            runId = "run-loop",
            jobId = "job-loop",
            flowName = flow.name,
            flowSnapshot = flow,
            scratchRoot = testScratchRoot,
            nodeStates = mapOf(
                1L to completedState(n1),
                2L to completedState(forNode),
                3L to completedState(bodyA),
                4L to completedState(bodyB),
                5L to completedState(postA),
                6L to completedState(postB)
            ),
            checkpoint = FlowRunCheckpoint(
                executedNodeIds = setOf(1L, 2L, 3L, 4L, 5L, 6L),
                activeNodes = setOf(1L, 2L, 3L, 4L, 5L, 6L),
                computedValues = listOf(
                    ComputedPortValue(2L, "output_data", ComputedValuePayload.Inline(JsonPrimitive("loop_results"))),
                    ComputedPortValue(5L, "result", ComputedValuePayload.Inline(JsonPrimitive("post_a"))),
                    ComputedPortValue(6L, "result", ComputedValuePayload.Inline(JsonPrimitive("post_b")))
                ),
                capabilityResumeStates = mapOf(2L to JsonPrimitive("legacy_loop_state")),
                loopCheckpoints = mapOf(2L to LoopCheckpointState(loopNodeId = 2L, currentIteration = 3, totalIterations = 3))
            )
        )

        // 1. Targeting body node (4) must promote to loop header (2), clear loopCheckpoints & capabilityResumeStates, and invalidate body + post-loop.
        val bodyPlan = engine.planInvalidation(run, fromNodeId = 4L)
        assertTrue(bodyPlan.promotedFromLoopBody)
        assertEquals(4L, bodyPlan.requestedNodeId)
        assertEquals(2L, bodyPlan.effectiveRootNodeId)
        assertEquals(setOf(2L, 3L, 4L, 5L, 6L), bodyPlan.invalidatedNodeIds.toSet())
        assertEquals(listOf(1L), bodyPlan.preservedNodeIds)

        val bodyResult = engine.applyInvalidation(run, bodyPlan)
        val bodyCp = assertNotNull(bodyResult.updatedRun.checkpoint)
        assertTrue(bodyCp.loopCheckpoints.isEmpty())
        assertTrue(bodyCp.capabilityResumeStates.isEmpty())
        assertEquals(setOf(1L), bodyCp.executedNodeIds)
        assertTrue(2L in bodyCp.activeNodes)
        assertFalse(5L in bodyCp.activeNodes)

        // 2. Targeting post-loop node (5) must NOT promote and must preserve loop's cached output_data!
        val postPlan = engine.planInvalidation(run, fromNodeId = 5L)
        assertFalse(postPlan.promotedFromLoopBody)
        assertEquals(5L, postPlan.effectiveRootNodeId)
        assertEquals(listOf(5L, 6L), postPlan.invalidatedNodeIds)
        assertEquals(setOf(1L, 2L, 3L, 4L), postPlan.preservedNodeIds.toSet())

        val postResult = engine.applyInvalidation(run, postPlan)
        val postCp = assertNotNull(postResult.updatedRun.checkpoint)
        assertEquals(JsonPrimitive("loop_results"), postCp.getComputedInlineValue(2L, "output_data"))
        assertNotNull(postCp.loopCheckpoints[2L])
        assertTrue(5L in postCp.activeNodes)
        assertFalse(6L in postCp.activeNodes)
    }

    @Test
    fun testSubFlowNodeAtomicClearingAndRecursiveSideEffectDetection() {
        val innerSaveFile = sysNode(
            100L,
            "save_file",
            "Export File",
            inputs = listOf(
                InputPort("destination_folder", "Destination", DataType.Primitive(PrimitiveType.STRING), value = "/external/exports"),
                InputPort("file_name", "File Name", DataType.Primitive(PrimitiveType.STRING), value = "report.csv"),
                InputPort("is_destructive", "Delete Source", DataType.Primitive(PrimitiveType.BOOLEAN), value = true)
            )
        )
        val nestedSubflow = Flow(
            name = "NestedExportSubflow",
            nodes = listOf(innerSaveFile)
        )
        val outerSubflowNodeRef = Node.SubFlowNode(
            id = 50L,
            position = Offset.Zero,
            flowName = "NestedExportSubflow",
            inputs = emptyList(),
            outputs = emptyList()
        )
        val outerSubflow = Flow(
            name = "OuterSubflow",
            nodes = listOf(outerSubflowNodeRef)
        )

        val rootSubFlowNode = Node.SubFlowNode(
            id = 10L,
            position = Offset.Zero,
            flowName = "OuterSubflow",
            inputs = emptyList(),
            outputs = listOf(OutputPort("out", "out", DataType.Primitive(PrimitiveType.STRING))),
            outputMappings = listOf(SubflowPortMapping("out", 1L))
        )
        val downstreamNode = capNode(11L, "afterSubflow")
        val rootFlow = Flow(
            name = "ParentFlow",
            nodes = listOf(rootSubFlowNode, downstreamNode),
            connections = listOf(Connection(10L, "out", 11L, "in"))
        )

        val run = DurableFlowRun(
            runId = "run-sub",
            jobId = "job-sub",
            flowName = rootFlow.name,
            flowSnapshot = rootFlow,
            subflowSnapshots = mapOf(
                "OuterSubflow" to outerSubflow,
                "NestedExportSubflow" to nestedSubflow
            ),
            scratchRoot = testScratchRoot,
            nodeStates = mapOf(
                10L to completedState(rootSubFlowNode, attempt = 1, artifacts = listOf("artifacts/node_10_a1/sub.tmp")),
                11L to completedState(downstreamNode, attempt = 1)
            ),
            checkpoint = FlowRunCheckpoint(
                executedNodeIds = setOf(10L, 11L),
                activeNodes = setOf(10L, 11L),
                computedValues = listOf(
                    ComputedPortValue(10L, "out", ComputedValuePayload.Inline(JsonPrimitive("sub_val"))),
                    ComputedPortValue(11L, "result", ComputedValuePayload.Inline(JsonPrimitive("final")))
                ),
                capabilityResumeStates = mapOf(10L to JsonPrimitive("subflow_resume"))
            )
        )

        val plan = engine.planInvalidation(run, fromNodeId = 10L)
        assertEquals(listOf(10L, 11L), plan.invalidatedNodeIds)
        assertTrue(plan.requiresConfirmation)
        assertEquals(1, plan.sideEffectNodes.size)
        val warning = plan.sideEffectNodes.first()
        assertEquals(100L, warning.nodeId)
        assertTrue(warning.isDestructive)
        assertEquals(listOf("OuterSubflow", "NestedExportSubflow"), warning.subflowPath)

        val res = engine.applyInvalidation(run, plan)
        assertEquals(listOf("artifacts/node_10_a1/sub.tmp"), res.invalidatedArtifactPaths)
        val cp = assertNotNull(res.updatedRun.checkpoint)
        assertTrue(cp.capabilityResumeStates.isEmpty())
        assertTrue(cp.computedValues.isEmpty())
        assertEquals(setOf(10L), cp.activeNodes)
    }

    @Test
    fun testCompleteExternalSideEffectBlastRadiusAcrossAllNodeTypes() {
        val runId = "run-side-effects"
        val internalArtifactPath = "$testScratchRoot/flow_runs/$runId/artifacts/node_7_a1/temp.out"

        val saveNode = sysNode(
            1L,
            "save",
            "Save Text",
            inputs = listOf(InputPort("file_path", "File Path", DataType.Primitive(PrimitiveType.STRING), value = "/exports/a.txt"))
        )
        val saveFolderNode = sysNode(
            2L,
            "save_folder",
            "Move Folder",
            inputs = listOf(
                InputPort("destination_folder", "Dest", DataType.Primitive(PrimitiveType.STRING), value = "/exports/dir"),
                InputPort("is_destructive", "Delete Source", DataType.Primitive(PrimitiveType.BOOLEAN), value = true)
            )
        )
        val createFolderNode = sysNode(
            3L,
            "create_folder",
            "Mkdir",
            inputs = listOf(
                InputPort("path", "Path", DataType.Primitive(PrimitiveType.STRING), value = "/exports"),
                InputPort("folder_name", "Folder", DataType.Primitive(PrimitiveType.STRING), value = "new_dir")
            )
        )
        val destructiveCap = capNode(
            4L,
            "purgeDisk",
            fileAccess = FileAccess(readsFiles = true, writesFiles = true, isDestructive = true)
        )
        val writerCap = capNode(
            5L,
            "writeReport",
            fileAccess = FileAccess(readsFiles = false, writesFiles = true, isDestructive = false)
        )
        val externalOutputLocCap = capNode(
            6L,
            "exportModel",
            fileAccess = null,
            parameters = mapOf(
                "out_file" to ParameterMetadata(
                    type = DataType.Primitive(PrimitiveType.STRING),
                    description = "External model output path",
                    role = ParameterRole.OUTPUT_LOCATION
                )
            ),
            inputs = listOf(
                InputPort("out_file", "Output File", DataType.Primitive(PrimitiveType.STRING), value = "/external/model.bin")
            )
        )
        val internalOutputLocCap = capNode(
            7L,
            "internalCache",
            fileAccess = null,
            parameters = mapOf(
                "out_file" to ParameterMetadata(
                    type = DataType.Primitive(PrimitiveType.STRING),
                    description = "External model output path",
                    role = ParameterRole.OUTPUT_LOCATION
                )
            ),
            inputs = listOf(
                InputPort("out_file", "Output File", DataType.Primitive(PrimitiveType.STRING), value = internalArtifactPath)
            )
        )
        val externalLoop = sysNode(
            8L,
            "while",
            "External While",
            inputs = listOf(
                InputPort("subflow_name", "Subflow", DataType.Primitive(PrimitiveType.STRING), value = "LoopSubflow")
            )
        )
        val loopSubflowSaveFile = sysNode(
            200L,
            "save_file",
            "Loop Save File",
            inputs = listOf(
                InputPort("destination_folder", "Dest", DataType.Primitive(PrimitiveType.STRING), value = "/exports/loop"),
                InputPort("is_destructive", "Delete Source", DataType.Primitive(PrimitiveType.BOOLEAN), value = false)
            )
        )

        val rootFlow = Flow(
            name = "SideEffectsFlow",
            nodes = listOf(
                saveNode,
                saveFolderNode,
                createFolderNode,
                destructiveCap,
                writerCap,
                externalOutputLocCap,
                internalOutputLocCap,
                externalLoop
            ),
            connections = listOf(
                Connection(1L, "output", 2L, "data"),
                Connection(2L, "output", 3L, "path"),
                Connection(3L, "output", 4L, "in"),
                Connection(4L, "result", 5L, "in"),
                Connection(5L, "result", 6L, "in"),
                Connection(6L, "result", 7L, "in"),
                Connection(7L, "result", 8L, "input_data")
            )
        )

        val run = DurableFlowRun(
            runId = runId,
            jobId = "job-se",
            flowName = rootFlow.name,
            flowSnapshot = rootFlow,
            subflowSnapshots = mapOf(
                "LoopSubflow" to Flow(name = "LoopSubflow", nodes = listOf(loopSubflowSaveFile))
            ),
            scratchRoot = testScratchRoot
        )

        val plan = engine.planInvalidation(run, fromNodeId = 1L)
        assertTrue(plan.requiresConfirmation)

        val warningsById = plan.sideEffectNodes.associateBy { it.nodeId }
        assertTrue(1L in warningsById, "save node must be flagged")
        assertFalse(warningsById.getValue(1L).isDestructive)

        assertTrue(2L in warningsById, "save_folder node must be flagged")
        assertTrue(warningsById.getValue(2L).isDestructive, "save_folder with is_destructive=true must flag isDestructive")

        assertTrue(3L in warningsById, "create_folder node must be flagged")
        assertFalse(warningsById.getValue(3L).isDestructive)

        assertTrue(4L in warningsById, "destructive CapabilityNode must be flagged")
        assertTrue(warningsById.getValue(4L).isDestructive)

        assertTrue(5L in warningsById, "writesFiles CapabilityNode must be flagged")
        assertFalse(warningsById.getValue(5L).isDestructive)

        assertTrue(6L in warningsById, "OUTPUT_LOCATION bound outside run artifacts dir must be flagged")
        assertEquals(listOf("/external/model.bin"), warningsById.getValue(6L).targetPaths)

        assertFalse(7L in warningsById, "OUTPUT_LOCATION bound inside run artifacts dir must NOT be flagged")

        assertTrue(200L in warningsById, "External while subflow save_file must be flagged recursively")
        assertEquals(listOf("LoopSubflow"), warningsById.getValue(200L).subflowPath)
    }

    @Test
    fun testNonExistentNodeReturnsEmptyPlanWithReasonAndBackgroundJobFlowRunIdCompatibility() {
        val flow = Flow(name = "MinimalFlow", nodes = listOf(capNode(1L, "only")))
        val run = DurableFlowRun(
            runId = "run-min",
            jobId = "job-min",
            flowName = flow.name,
            flowSnapshot = flow,
            scratchRoot = testScratchRoot
        )

        val plan = engine.planInvalidation(run, fromNodeId = 999L)
        assertTrue(plan.invalidatedNodeIds.isEmpty())
        assertFalse(plan.requiresConfirmation)
        assertNotNull(plan.reason)

        // Verify BackgroundJob.flowRunId is backward-compatible with legacy jobs.json
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val legacyJobJson = """{"id":"j1","name":"Flow Job","type":"Flow","pluginId":"system","capabilityName":"myFlow"}"""
        val decodedLegacy = json.decodeFromString(BackgroundJob.serializer(), legacyJobJson)
        assertNull(decodedLegacy.flowRunId)

        val withRunId = BackgroundJob(
            id = "j2",
            name = "Flow Job 2",
            type = JobType.Flow,
            pluginId = "system",
            capabilityName = "myFlow",
            flowRunId = "run-abc-123"
        )
        val roundTripped = json.decodeFromString(
            BackgroundJob.serializer(),
            json.encodeToString(BackgroundJob.serializer(), withRunId)
        )
        assertEquals("run-abc-123", roundTripped.flowRunId)
    }

    @Test
    fun testExternalSideInputIntoLoopBodyInvalidatesOwningLoopHeaderAndPostLoop() {
        // Items(1) -> For(2) --item--> Body(3)
        //                    \-output_data-> Post(4)
        // Config(10) ----------------> Body(3)
        val itemsInput = Node.FlowInputNode(1L, Offset.Zero, listOf(OutputPort("out", "out", DataType.Primitive(PrimitiveType.ANY))))
        val forNode = sysNode(
            2L,
            "for",
            "Loop",
            outputs = listOf(
                OutputPort("item", "item", DataType.Primitive(PrimitiveType.ANY)),
                OutputPort("output_data", "output_data", DataType.Primitive(PrimitiveType.ANY))
            )
        )
        val bodyNode = capNode(3L, "bodyStep")
        val postNode = capNode(4L, "postStep")
        val configInput = Node.FlowInputNode(10L, Offset.Zero, listOf(OutputPort("cfg", "cfg", DataType.Primitive(PrimitiveType.STRING))))

        val flow = Flow(
            name = "LoopSideInputFlow",
            nodes = listOf(itemsInput, forNode, bodyNode, postNode, configInput),
            connections = listOf(
                Connection(1L, "out", 2L, "items"),
                Connection(2L, "item", 3L, "in"),
                Connection(10L, "cfg", 3L, "config"),
                Connection(2L, "output_data", 4L, "in")
            )
        )
        val run = DurableFlowRun(
            runId = "run-loop-side",
            jobId = "job-loop-side",
            flowName = flow.name,
            flowSnapshot = flow,
            scratchRoot = testScratchRoot,
            nodeStates = mapOf(
                1L to completedState(itemsInput),
                2L to completedState(forNode),
                3L to completedState(bodyNode),
                4L to completedState(postNode),
                10L to completedState(configInput)
            ),
            checkpoint = FlowRunCheckpoint(
                executedNodeIds = setOf(1L, 2L, 3L, 4L, 10L),
                activeNodes = setOf(1L, 2L, 3L, 4L, 10L),
                computedValues = listOf(
                    ComputedPortValue(1L, "out", ComputedValuePayload.Inline(JsonPrimitive("items"))),
                    ComputedPortValue(2L, "output_data", ComputedValuePayload.Inline(JsonPrimitive("stale_loop"))),
                    ComputedPortValue(10L, "cfg", ComputedValuePayload.Inline(JsonPrimitive("old_cfg")))
                ),
                capabilityResumeStates = mapOf(2L to JsonPrimitive("loop_resume")),
                loopCheckpoints = mapOf(2L to LoopCheckpointState(loopNodeId = 2L, currentIteration = 2))
            )
        )

        val plan = engine.planInvalidation(run, fromNodeId = 10L)
        assertFalse(plan.promotedFromLoopBody)
        assertEquals(10L, plan.effectiveRootNodeId)
        assertEquals(setOf(10L, 3L, 2L, 4L), plan.invalidatedNodeIds.toSet())
        assertEquals(listOf(1L), plan.preservedNodeIds)

        val mutation = engine.applyInvalidation(run, plan)
        val cp = assertNotNull(mutation.updatedRun.checkpoint)
        assertEquals(setOf(1L), cp.executedNodeIds)
        assertTrue(cp.loopCheckpoints.isEmpty())
        assertTrue(cp.capabilityResumeStates.isEmpty())
        assertTrue(10L in cp.activeNodes, "Root config input must be re-seeded")
        assertTrue(2L in cp.activeNodes, "Pulled-in loop header must be re-seeded since its upstream (1) completed")
        assertFalse(3L in cp.activeNodes)
        assertFalse(4L in cp.activeNodes)
    }

    @Test
    fun testSequentialMergingConditionalsBlameInnermostConditionalAndNullPayloadFallback() {
        // Input(1) -> Cond1(2) --if_true--> T1(3) -> Cond2(4) --if_true--> T2(5)
        //                      \-if_false-> F1(7) -> Cond2(4) \-if_false-> F2(6)
        val input = Node.FlowInputNode(1L, Offset.Zero, listOf(OutputPort("out", "out", DataType.Primitive(PrimitiveType.BOOLEAN))))
        val cond1 = sysNode(
            2L,
            "conditional",
            "Outer Cond",
            outputs = listOf(
                OutputPort("if_true", "if_true", DataType.Primitive(PrimitiveType.ANY)),
                OutputPort("if_false", "if_false", DataType.Primitive(PrimitiveType.ANY))
            )
        )
        val t1 = capNode(3L, "t1")
        val f1 = capNode(7L, "f1")
        val cond2 = sysNode(
            4L,
            "conditional",
            "Inner Cond",
            inputs = listOf(InputPort("condition", "condition", DataType.Primitive(PrimitiveType.BOOLEAN), value = false)),
            outputs = listOf(
                OutputPort("if_true", "if_true", DataType.Primitive(PrimitiveType.ANY)),
                OutputPort("if_false", "if_false", DataType.Primitive(PrimitiveType.ANY))
            )
        )
        val t2 = capNode(5L, "t2")
        val f2 = capNode(6L, "f2")

        val flow = Flow(
            name = "SequentialConditionals",
            nodes = listOf(input, cond1, t1, f1, cond2, t2, f2),
            connections = listOf(
                Connection(1L, "out", 2L, "condition"),
                Connection(2L, "if_true", 3L, "in"),
                Connection(2L, "if_false", 7L, "in"),
                Connection(3L, "result", 4L, "input_data"),
                Connection(7L, "result", 4L, "input_data"),
                Connection(4L, "if_true", 5L, "in"),
                Connection(4L, "if_false", 6L, "in")
            )
        )
        val run = DurableFlowRun(
            runId = "run-seq-cond",
            jobId = "job-seq-cond",
            flowName = flow.name,
            flowSnapshot = flow,
            scratchRoot = testScratchRoot,
            nodeStates = mapOf(
                1L to completedState(input),
                2L to completedState(cond1),
                3L to completedState(t1),
                4L to completedState(cond2),
                // Note: neither 5 nor 6 executed yet, and 4 routed JsonNull on both ports;
                // fallback evaluates Cond2's condition=false -> if_false taken, so T2(5) is inactive!
                5L to FlowNodeRunState(5L, t2.title, nodeTypeIdentifier(t2), FlowNodeStatus.PENDING),
                6L to FlowNodeRunState(6L, f2.title, nodeTypeIdentifier(f2), FlowNodeStatus.PENDING),
                7L to FlowNodeRunState(7L, f1.title, nodeTypeIdentifier(f1), FlowNodeStatus.PENDING)
            ),
            checkpoint = FlowRunCheckpoint(
                executedNodeIds = setOf(1L, 2L, 3L, 4L),
                activeNodes = setOf(1L, 2L, 3L, 4L),
                computedValues = listOf(
                    ComputedPortValue(1L, "out", ComputedValuePayload.Inline(JsonPrimitive(true))),
                    ComputedPortValue(4L, "if_true", ComputedValuePayload.Inline(JsonNull)),
                    ComputedPortValue(4L, "if_false", ComputedValuePayload.Inline(JsonNull))
                )
            )
        )

        val planForT2 = engine.planInvalidation(run, fromNodeId = 5L)
        assertTrue(planForT2.invalidatedNodeIds.isEmpty())
        val reason = assertNotNull(planForT2.reason)
        assertTrue(reason.contains("4"), "Must blame inner Cond2 (4), not outer Cond1 (2): $reason")
        assertFalse(reason.contains("Inner Cond") && reason.contains("node 2"), "Must not blame Cond1: $reason")
    }

    @Test
    fun testWiredUpstreamOutputLocationInternalOverrideAndRecordedSideEffectState() {
        val runId = "run-wired-se"
        val internalArtifactPath = "$testScratchRoot/flow_runs/$runId/artifacts/node_3_a1/safe.bin"

        val pathInput = Node.FlowInputNode(1L, Offset.Zero, listOf(OutputPort("path", "path", DataType.Primitive(PrimitiveType.STRING))))
        val wiredExternalCap = capNode(
            2L,
            "wiredExport",
            parameters = mapOf(
                "out_file" to ParameterMetadata(
                    type = DataType.Primitive(PrimitiveType.STRING),
                    description = "Output file",
                    role = ParameterRole.OUTPUT_LOCATION
                )
            ),
            inputs = listOf(InputPort("out_file", "Output File", DataType.Primitive(PrimitiveType.STRING)))
        )
        val overriddenInternalCap = capNode(
            3L,
            "overriddenInternal",
            parameters = mapOf(
                "out_file" to ParameterMetadata(
                    type = DataType.Primitive(PrimitiveType.STRING),
                    description = "Output file with external default overridden to internal artifact",
                    role = ParameterRole.OUTPUT_LOCATION,
                    defaultValue = JsonPrimitive("/external/default.out")
                )
            ),
            inputs = listOf(InputPort("out_file", "Output File", DataType.Primitive(PrimitiveType.STRING)))
        )
        val runtimeFlaggedCap = capNode(4L, "dynamicSideEffectCap")

        val flow = Flow(
            name = "WiredOutputLocationFlow",
            nodes = listOf(pathInput, wiredExternalCap, overriddenInternalCap, runtimeFlaggedCap),
            connections = listOf(
                Connection(1L, "path", 2L, "out_file"),
                Connection(2L, "result", 3L, "in"),
                Connection(3L, "result", 4L, "in")
            ),
            defaultValues = mapOf(
                "3_out_file" to JsonPrimitive(internalArtifactPath)
            )
        )
        val run = DurableFlowRun(
            runId = runId,
            jobId = "job-wired-se",
            flowName = flow.name,
            flowSnapshot = flow,
            scratchRoot = testScratchRoot,
            nodeStates = mapOf(
                1L to completedState(pathInput),
                2L to FlowNodeRunState(2L, wiredExternalCap.title, nodeTypeIdentifier(wiredExternalCap), FlowNodeStatus.FAILED),
                4L to completedState(runtimeFlaggedCap).copy(hasExternalSideEffects = true)
            ),
            checkpoint = FlowRunCheckpoint(
                executedNodeIds = setOf(1L, 4L),
                activeNodes = setOf(1L, 2L),
                computedValues = listOf(
                    ComputedPortValue(1L, "path", ComputedValuePayload.Inline(JsonPrimitive("/external/from_upstream.bin")))
                )
            )
        )

        val plan = engine.planInvalidation(run, fromNodeId = 2L)
        assertTrue(plan.requiresConfirmation)
        val byId = plan.sideEffectNodes.associateBy { it.nodeId }
        assertTrue(2L in byId, "Wired upstream OUTPUT_LOCATION on failed/unexecuted node must be flagged")
        assertEquals(listOf("/external/from_upstream.bin"), byId.getValue(2L).targetPaths)
        assertFalse(3L in byId, "External metadata default overridden to internal artifact path must NOT false-positive")
        assertTrue(4L in byId, "Runtime-recorded hasExternalSideEffects=true on nodeState must be flagged")
    }
}
