package org.wip.plugintoolkit.features.flows.logic

import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.InputPort
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FlowExecutionServiceTest {

    private fun buildSampleFlow(name: String = "DemoFlow"): Flow = Flow(
        name = name,
        nodes = listOf(
            Node.FlowInputNode(
                id = 1L,
                position = Offset(0f, 0f),
                outputs = listOf(OutputPort("out", "sourceFile", DataType.Primitive(PrimitiveType.STRING)))
            ),
            Node.SystemNode(
                id = 2L,
                position = Offset(100f, 0f),
                title = "Loader",
                systemAction = "load",
                inputs = listOf(InputPort("file_path", "File Path", DataType.Primitive(PrimitiveType.STRING))),
                outputs = emptyList()
            )
        )
    )

    @Test
    fun testDiscoverFlowInputsAndResolveParameterKeys() {
        val repo = mockk<FlowRepository>(relaxed = true)
        val jobManager = mockk<JobManager>(relaxed = true)
        val service = FlowExecutionService(repo, jobManager)
        val flow = buildSampleFlow()

        val inputs = service.discoverFlowInputs(flow)
        assertEquals(2, inputs.size)
        assertEquals("1_out", inputs[0].key)
        assertEquals("2_file_path", inputs[1].key)

        val resolved = service.resolveParameterKeys(
            flow,
            mapOf("sourceFile" to "/tmp/in.txt", "2_file_path" to "/tmp/other.txt")
        ).getOrThrow()
        assertEquals("/tmp/in.txt", resolved["1_out"])
        assertEquals("/tmp/other.txt", resolved["2_file_path"])

        // Ambiguous port names fail with descriptive error
        val ambiguousFlow = Flow(
            name = "Amb",
            nodes = listOf(
                Node.FlowInputNode(1L, Offset(0f, 0f), outputs = listOf(OutputPort("a", "input", DataType.Primitive(PrimitiveType.STRING)))),
                Node.FlowInputNode(2L, Offset(0f, 0f), outputs = listOf(OutputPort("b", "input", DataType.Primitive(PrimitiveType.STRING))))
            )
        )
        assertTrue(service.resolveParameterKeys(ambiguousFlow, mapOf("input" to "x")).isFailure)
    }

    @Test
    fun testEnqueueAndRestartFlow() = runTest {
        val repo = mockk<FlowRepository>(relaxed = true)
        val jobManager = mockk<JobManager>(relaxed = true)
        val pausedJob = BackgroundJob(
            id = "flow-DemoFlow-paused",
            name = "Flow: DemoFlow",
            type = JobType.Flow,
            status = JobStatus.Paused,
            pluginId = "system",
            capabilityName = "DemoFlow",
            parameters = emptyMap()
        )
        every { jobManager.jobs } returns MutableStateFlow(listOf(pausedJob))
        val slot = slot<BackgroundJob>()
        every { jobManager.enqueueJob(capture(slot)) } returns Unit

        val service = FlowExecutionService(repo, jobManager)
        val flow = buildSampleFlow()

        val restarted = service.restartFlow(flow, mapOf("1_out" to "hello"))
        assertTrue(restarted.isSuccess)
        coVerify { jobManager.cancelJob("flow-DemoFlow-paused", force = true) }
        assertEquals(JsonPrimitive("hello"), slot.captured.parameters["1_out"])
        assertEquals(JobType.Flow, slot.captured.type)
    }

    @Test
    fun testSaveAndClearFlowDefaultsRespectLock() {
        val repo = mockk<FlowRepository>(relaxed = true)
        every { repo.isFlowLocked("DemoFlow") } returns false
        val service = FlowExecutionService(repo, mockk(relaxed = true))
        val flow = buildSampleFlow()

        val saved = service.saveFlowDefaults(flow, mapOf("1_out" to "def")).getOrThrow()
        assertEquals(JsonPrimitive("def"), saved.defaultValues["1_out"])

        val cleared = service.clearFlowDefaults(saved).getOrThrow()
        assertTrue(cleared.defaultValues.isEmpty())

        every { repo.isFlowLocked("DemoFlow") } returns true
        assertTrue(service.saveFlowDefaults(flow, mapOf("1_out" to "x")).isFailure)
        assertTrue(service.clearFlowDefaults(saved).isFailure)
    }
}
