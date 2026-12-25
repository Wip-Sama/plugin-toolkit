package org.wip.plugintoolkit.cli

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.parse
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.control.ConnectedToolkitSession
import org.wip.plugintoolkit.control.ToolkitClient
import org.wip.plugintoolkit.control.model.FlowSummaryDto
import org.wip.plugintoolkit.control.model.JobDetailDto
import org.wip.plugintoolkit.control.model.JobHistoryDto
import org.wip.plugintoolkit.control.model.JobLogsDto
import org.wip.plugintoolkit.control.model.JobMetricsDto
import org.wip.plugintoolkit.control.model.JobStreamEvent
import org.wip.plugintoolkit.control.model.JobSummaryDto
import org.wip.plugintoolkit.core.utils.LockOwnerType
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExecutionAndJobCommandsTest {

    private fun runCli(client: ToolkitClient, vararg args: String): Triple<Int, List<String>, List<String>> {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val cli = PluginToolkitCli(
            sessionFactory = {
                ConnectedToolkitSession(client, true, 100L, LockOwnerType.DESKTOP, cleanup = {})
            },
            stdoutWriter = { out.add(it) },
            stderrWriter = { err.add(it) },
            stdinInteractiveProvider = { false }
        )
        val code = try {
            cli.parse(args.toList())
            0
        } catch (pr: ProgramResult) {
            pr.statusCode
        }
        return Triple(code, out, err)
    }

    private fun sampleJob(id: String, status: JobStatus, result: String? = null, error: String? = null): JobDetailDto =
        JobDetailDto(
            summary = JobSummaryDto(
                id = id,
                name = "Test Job",
                type = JobType.Capability,
                status = status,
                pluginId = "org.wip.demo",
                capabilityName = "echo",
                enqueuedAt = "2026-12-25T00:00:00Z",
                progress = if (status == JobStatus.Completed) 1f else 0.5f,
                errorMessage = error
            ),
            result = result
        )

    @Test
    fun testCapRunStreamingCompletedFailedAsyncAndNdjson() {
        val client = mockk<ToolkitClient>(relaxed = true)
        val okJob = sampleJob("j-ok", JobStatus.Completed, result = "HELLO_OK")
        val failJob = sampleJob("j-fail", JobStatus.Failed, error = "boom")

        coEvery { client.getCapabilitySchema("org.wip.demo", "echo") } returns buildJsonObject { put("type", "object") }
        coEvery { client.runCapability(match { it.parameters["msg"] == "hi" }) } returns okJob
        coEvery { client.runCapability(match { it.parameters["msg"] == "bad" }) } returns failJob

        every { client.watchJob("j-ok", true) } returns flowOf(
            JobStreamEvent.StatusChanged("j-ok", JobStatus.Running),
            JobStreamEvent.ProgressUpdated("j-ok", JobProgress(0.5f, "half")),
            JobStreamEvent.LogAppended("j-ok", "[INFO] echoing"),
            JobStreamEvent.Finished("j-ok", okJob)
        )
        every { client.watchJob("j-fail", true) } returns flowOf(
            JobStreamEvent.Finished("j-fail", failJob)
        )

        val (schemaCode, schemaOut, _) = runCli(client, "capability", "info", "org.wip.demo", "echo", "--schema")
        assertEquals(0, schemaCode)
        assertEquals("object", Json.parseToJsonElement(schemaOut.joinToString("\n")).jsonObject["type"]?.jsonPrimitive?.content)

        val (okCode, okOut, _) = runCli(client, "--json", "cap", "run", "org.wip.demo", "echo", "-p", "msg=hi")
        assertEquals(CliExitCodes.SUCCESS, okCode)
        assertEquals("HELLO_OK", Json.parseToJsonElement(okOut.joinToString("\n")).jsonObject["result"]?.jsonPrimitive?.content)

        val (ndCode, ndOut, _) = runCli(client, "--ndjson", "cap", "run", "org.wip.demo", "echo", "-p", "msg=hi")
        assertEquals(CliExitCodes.SUCCESS, ndCode)
        assertEquals(4, ndOut.size)

        val (failCode, _, _) = runCli(client, "cap", "run", "org.wip.demo", "echo", "-p", "msg=bad")
        assertEquals(CliExitCodes.JOB_FAILED, failCode)

        val (asyncCode, asyncOut, _) = runCli(client, "--quiet", "cap", "run", "org.wip.demo", "echo", "-p", "msg=hi", "--async")
        assertEquals(0, asyncCode)
        assertEquals("j-ok", asyncOut.single())
    }

    @Test
    fun testFlowAndJobManagementCommands() {
        val client = mockk<ToolkitClient>(relaxed = true)
        val flowSummary = FlowSummaryDto("MyFlow", "1.0.0", "desc", 2, 1, false, false, false, false)
        val jobDetail = sampleJob("j-1", JobStatus.Completed, result = "RES")

        coEvery { client.listFlows(false, false, false, null) } returns listOf(flowSummary)
        coEvery { client.createFlow("NewFlow", "1.0.0", null) } returns flowSummary.copy(name = "NewFlow")
        coEvery { client.listJobs(null, null) } returns listOf(jobDetail.summary)
        coEvery { client.getJob("j-1") } returns jobDetail
        coEvery { client.getJobLogs("j-1", null, null) } returns JobLogsDto("j-1", listOf("line1"))
        coEvery { client.getJobMetrics("j-1") } returns JobMetricsDto("j-1", null)
        coEvery { client.getJobReport("j-1") } returns "REPORT_TEXT"
        coEvery { client.getJobHistory(null) } returns JobHistoryDto(emptyList())
        coEvery { client.cleanOrphanSandboxes() } returns 2

        assertEquals(0, runCli(client, "--json", "flow", "list").first)
        assertEquals(0, runCli(client, "flow", "create", "NewFlow").first)
        assertEquals(0, runCli(client, "flow", "edit", "MyFlow").first)
        assertEquals(0, runCli(client, "--json", "job", "list").first)
        assertEquals(0, runCli(client, "--json", "job", "status", "j-1").first)
        assertEquals(0, runCli(client, "job", "logs", "j-1").first)
        assertEquals(0, runCli(client, "--json", "job", "metrics", "j-1").first)
        val (repCode, repOut, _) = runCli(client, "job", "report", "j-1")
        assertEquals(0, repCode)
        assertTrue(repOut.joinToString("\n").contains("REPORT_TEXT"))
        assertEquals(0, runCli(client, "job", "cancel", "j-1").first)
        assertEquals(0, runCli(client, "job", "pause", "j-1").first)
        assertEquals(0, runCli(client, "job", "resume", "j-1").first)
        assertEquals(0, runCli(client, "job", "clear", "--all").first)
        assertEquals(0, runCli(client, "--json", "job", "history").first)
        assertEquals(0, runCli(client, "--json", "job", "clean-sandboxes").first)
    }
}
