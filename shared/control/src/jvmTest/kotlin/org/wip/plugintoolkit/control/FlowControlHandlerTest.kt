package org.wip.plugintoolkit.control

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.control.local.FlowControlHandler
import org.wip.plugintoolkit.control.local.JobControlHandler
import org.wip.plugintoolkit.control.model.FlowImportRequest
import org.wip.plugintoolkit.control.model.FlowRunRequest
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.features.flows.logic.FlowConflictPolicy
import org.wip.plugintoolkit.features.flows.logic.FlowExecutionService
import org.wip.plugintoolkit.features.flows.logic.FlowImportResult
import org.wip.plugintoolkit.features.flows.logic.FlowReadOnlyViolationException
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.logic.FlowTransferService
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.TimeEstimationService
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.EstimateSource
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.model.NodeTimeEstimate
import org.wip.plugintoolkit.features.job.model.TimeEstimate
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlowControlHandlerTest {

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun testFlowCrudValidationExecutionTransferAndDefaults() = runTest {
        val sampleFlow = Flow(
            name = "demo",
            version = "1.0.0",
            description = "Demo flow",
            defaultValues = mapOf("k" to JsonPrimitive("v"))
        )
        val flowsFlow = MutableStateFlow(listOf(sampleFlow))
        val flowRepo = mockk<FlowRepository>(relaxed = true) {
            every { flows } returns flowsFlow
            every { isFlowLocked("demo") } returns false
            every { isFlowRunning("demo") } returns true
            every { isFlowPaused("demo") } returns false
        }
        val runJob = BackgroundJob("j-flow", "Run demo", JobType.Flow, JobStatus.Queued, pluginId = "flow", capabilityName = "demo")
        val flowExec = mockk<FlowExecutionService>(relaxed = true) {
            every { discoverFlowInputs(sampleFlow) } returns emptyList()
            every { resolveParameterKeys(sampleFlow, any()) } returns Result.success(emptyMap())
            coEvery { enqueueFlow(sampleFlow, any(), any()) } returns Result.success(runJob)
            coEvery { restartFlow(sampleFlow, any(), any()) } returns Result.success(runJob)
            coEvery { deleteFlowAndCancelJobs("demo") } returns Result.success(Unit)
            coEvery { saveFlowDefaults(sampleFlow, any()) } returns Result.success(sampleFlow)
            coEvery { clearFlowDefaults(sampleFlow) } returns Result.success(sampleFlow)
        }
        val flowTransfer = mockk<FlowTransferService>(relaxed = true) {
            every { getTransitiveSubflowDependencies(sampleFlow, any()) } returns emptyList()
            every { exportFlowToBase64("demo", true) } returns Result.success("UEsDBAo=")
            every { exportFlowToJson("demo") } returns Result.success("{\"name\":\"demo\"}")
            every { parseFlowsFromBytes(any(), any()) } returns listOf(sampleFlow)
            coEvery { importFlows(listOf(sampleFlow), FlowConflictPolicy.KEEP_IMPORTED) } returns
                Result.success(FlowImportResult(listOf("demo"), emptyList(), emptyMap()))
        }
        val jobManager = mockk<JobManager>(relaxed = true) {
            every { jobProgress } returns MutableStateFlow(emptyMap())
        }
        val jobHandler = JobControlHandler(jobManager, mockk(relaxed = true), mockk(relaxed = true))
        val handler = FlowControlHandler(flowRepo, flowExec, flowTransfer, jobHandler) { emptySet() }

        assertEquals(listOf("demo"), handler.listFlows(false, runningOnly = true, pausedOnly = false, search = "dem").map { it.name })
        assertEquals("demo", handler.getFlowInfo("demo").summary.name)
        assertEquals("object", handler.getFlowSchema("demo")["type"]?.toString()?.trim('"'))
        assertEquals("j-flow", handler.runFlow(FlowRunRequest("demo")).summary.id)
        assertEquals("j-flow", handler.restartFlow(FlowRunRequest("demo")).summary.id)

        assertEquals(ToolkitErrorCode.INVALID_PARAMS, assertFailsWith<ToolkitException> { handler.createFlow("  ", "1.0.0", null) }.code)
        assertEquals(ToolkitErrorCode.CONFLICT, assertFailsWith<ToolkitException> { handler.createFlow("demo", "1.0.0", null) }.code)
        assertEquals("fresh", handler.createFlow("fresh", "2.0.0", "new").name)

        coEvery { flowRepo.renameFlow("demo", "renamed") } throws FlowReadOnlyViolationException("demo", "locked")
        assertEquals(ToolkitErrorCode.LOCKED, assertFailsWith<ToolkitException> { handler.renameFlow("demo", "renamed") }.code)
        coEvery { flowRepo.renameFlow("demo", "demo2") } returns Unit
        assertEquals("demo2", handler.renameFlow("demo", "demo2").name)

        coEvery { flowRepo.updateFlowMetadata("demo", "1.1.0", "upd") } throws FlowReadOnlyViolationException("demo", "locked")
        assertEquals(ToolkitErrorCode.LOCKED, assertFailsWith<ToolkitException> { handler.updateFlowMetadata("demo", "1.1.0", "upd") }.code)
        coEvery { flowRepo.updateFlowMetadata("demo", "1.2.0", "upd") } returns Unit
        assertEquals("1.2.0", handler.updateFlowMetadata("demo", "1.2.0", "upd").version)

        assertEquals(3, handler.setFlowMaxConcurrency("demo", 3).maxConcurrentExecutions)
        assertTrue(handler.validateFlow("demo").single().isValid)

        coEvery { flowRepo.refreshBrokenNodes("demo") } throws FlowReadOnlyViolationException("demo", "locked")
        assertEquals(ToolkitErrorCode.LOCKED, assertFailsWith<ToolkitException> { handler.healBrokenNodes("demo") }.code)
        coEvery { flowRepo.refreshBrokenNodes("demo") } returns 2
        assertEquals(2, handler.healBrokenNodes("demo"))

        handler.migrateFlowsForPlugin("org.test")
        coVerify(exactly = 1) { flowRepo.triggerMigrationsForUpdatedPlugin("org.test") }

        assertEquals("zip-base64", handler.exportFlow("demo", asZipBase64 = true, includeSubflows = true).format)
        assertEquals("json", handler.exportFlow("demo", asZipBase64 = false, includeSubflows = false).format)

        assertEquals(
            ToolkitErrorCode.INVALID_PARAMS,
            assertFailsWith<ToolkitException> { handler.importFlow(FlowImportRequest(fileName = "empty.json")) }.code
        )
        assertEquals(
            ToolkitErrorCode.INVALID_PARAMS,
            assertFailsWith<ToolkitException> {
                handler.importFlow(FlowImportRequest(fileName = "bad.zip", contentBase64 = "%%%not-base64%%%"))
            }.code
        )
        val validB64 = Base64.encode("{}".encodeToByteArray())
        assertEquals(
            listOf("demo"),
            handler.importFlow(
                FlowImportRequest(fileName = "demo.zip", contentBase64 = validB64, conflictPolicy = FlowConflictPolicy.KEEP_IMPORTED)
            ).importedNames
        )
        assertEquals(
            listOf("demo"),
            handler.importFlow(
                FlowImportRequest(fileName = "demo.json", jsonContent = "{}", conflictPolicy = FlowConflictPolicy.KEEP_IMPORTED)
            ).importedNames
        )

        assertEquals(JsonPrimitive("v"), handler.getFlowDefaults("demo")["k"])
        assertEquals(JsonPrimitive("v"), handler.setFlowDefaults("demo", mapOf("k" to "v"))["k"])
        handler.clearFlowDefaults("demo")
        handler.deleteFlow("demo")
    }

    @Test
    fun testFlowInfoBaselineEstimateAndEstimateFlow() = runTest {
        val sampleFlow = Flow(
            name = "est-flow",
            version = "1.0.0",
            defaultValues = mapOf("1_out" to JsonPrimitive("default-a"))
        )
        val flowRepo = mockk<FlowRepository>(relaxed = true) {
            every { flows } returns MutableStateFlow(listOf(sampleFlow))
        }
        val flowExec = mockk<FlowExecutionService>(relaxed = true) {
            every { discoverFlowInputs(sampleFlow) } returns emptyList()
            every { resolveParameterKeys(sampleFlow, mapOf("input" to "override-b")) } returns
                Result.success(mapOf("2_in" to "override-b"))
            every { coerceFlowParameters(sampleFlow, mapOf("2_in" to "override-b")) } returns
                mapOf("2_in" to JsonPrimitive("override-b"))
        }
        val flowTransfer = mockk<FlowTransferService>(relaxed = true) {
            every { getTransitiveSubflowDependencies(sampleFlow, any()) } returns emptyList()
        }
        val estimator = mockk<TimeEstimationService>()
        coEvery { estimator.estimateFlow(sampleFlow, sampleFlow.defaultValues) } returns TimeEstimate(
            expectedMs = 4_000L,
            lowerBoundMs = 3_000L,
            upperBoundMs = 5_000L,
            confidence = EstimateConfidence.MEDIUM,
            source = EstimateSource.FLOW_COMPOSITE,
            sampleCount = 4
        )
        coEvery {
            estimator.estimateFlow(
                sampleFlow,
                mapOf(
                    "1_out" to JsonPrimitive("default-a"),
                    "2_in" to JsonPrimitive("override-b")
                )
            )
        } returns TimeEstimate(
            expectedMs = 8_500L,
            lowerBoundMs = 7_000L,
            upperBoundMs = 10_000L,
            confidence = EstimateConfidence.HIGH,
            source = EstimateSource.FLOW_HISTORY,
            sampleCount = 15,
            nodeEstimates = listOf(
                NodeTimeEstimate(
                    nodeId = 2L,
                    nodeTitle = "Step 1",
                    nodeKind = "capability",
                    expectedMs = 8_500L,
                    lowerBoundMs = 7_000L,
                    upperBoundMs = 10_000L,
                    confidence = EstimateConfidence.HIGH,
                    source = EstimateSource.EXACT_REGRESSION,
                    sampleCount = 15
                )
            )
        )

        val jobManager = mockk<JobManager>(relaxed = true) {
            every { jobProgress } returns MutableStateFlow(emptyMap())
        }
        val jobHandler = JobControlHandler(jobManager, mockk(relaxed = true), mockk(relaxed = true))
        val handler = FlowControlHandler(flowRepo, flowExec, flowTransfer, jobHandler, estimator) { emptySet() }

        val info = handler.getFlowInfo("est-flow")
        assertEquals(4_000L, info.baselineEstimate?.expectedMs)
        assertEquals(EstimateSource.FLOW_COMPOSITE, info.baselineEstimate?.source)

        val estimate = handler.estimateFlow("est-flow", mapOf("input" to "override-b"))
        assertEquals(8_500L, estimate.expectedMs)
        assertEquals(EstimateConfidence.HIGH, estimate.confidence)
        assertEquals(1, estimate.nodeEstimates.size)
        assertEquals("Step 1", estimate.nodeEstimates.single().nodeTitle)

        // Without estimator, info returns null baselineEstimate and estimateFlow throws UNSUPPORTED.
        val noEstHandler = FlowControlHandler(flowRepo, flowExec, flowTransfer, jobHandler) { emptySet() }
        assertNull(noEstHandler.getFlowInfo("est-flow").baselineEstimate)
        val unsupported = assertFailsWith<ToolkitException> { noEstHandler.estimateFlow("est-flow") }
        assertEquals(ToolkitErrorCode.UNSUPPORTED, unsupported.code)
    }
}
