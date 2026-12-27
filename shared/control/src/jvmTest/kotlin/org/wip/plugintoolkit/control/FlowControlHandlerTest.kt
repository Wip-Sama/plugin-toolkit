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
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
}
