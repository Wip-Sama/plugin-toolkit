package org.wip.plugintoolkit.cli

import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.cli.core.CliExitCodes
import org.wip.plugintoolkit.cli.core.CliGlobalConfig
import org.wip.plugintoolkit.cli.core.CliOutputRenderer
import org.wip.plugintoolkit.cli.core.CliRuntimeContext
import org.wip.plugintoolkit.cli.core.JobStreamRenderer
import org.wip.plugintoolkit.cli.core.OutputMode
import org.wip.plugintoolkit.cli.core.TimeEstimateFormatter
import org.wip.plugintoolkit.control.ConnectedToolkitSession
import org.wip.plugintoolkit.control.ToolkitClient
import org.wip.plugintoolkit.control.model.CapabilityDetailDto
import org.wip.plugintoolkit.control.model.CapabilitySummaryDto
import org.wip.plugintoolkit.control.model.FlowDetailDto
import org.wip.plugintoolkit.control.model.FlowSummaryDto
import org.wip.plugintoolkit.control.model.JobDetailDto
import org.wip.plugintoolkit.control.model.JobStreamEvent
import org.wip.plugintoolkit.control.model.JobSummaryDto
import org.wip.plugintoolkit.control.model.NodeTimeEstimateDto
import org.wip.plugintoolkit.control.model.TimeEstimateDto
import org.wip.plugintoolkit.core.utils.LockOwnerType
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.EstimateSource
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TimeEstimationCliContractTest {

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

    private fun assertStrictlyAscii(text: String, context: String) {
        val offending = text.firstOrNull { it.code > 127 }
        assertTrue(
            offending == null,
            "$context must be strictly ASCII-safe, but found char U+${offending?.code?.toString(16)}: '$text'"
        )
    }

    private fun sampleCapabilityDetail(baseline: TimeEstimateDto?): CapabilityDetailDto = CapabilityDetailDto(
        summary = CapabilitySummaryDto(
            pluginId = "org.wip.demo",
            pluginName = "Demo",
            name = "convert",
            description = "Converts input",
            context = CapabilityContext.ANY,
            isInteractive = false,
            isPausable = false,
            isCancellable = true
        ),
        capability = Capability(
            name = "convert",
            description = "Converts input",
            returnType = DataType.Primitive(PrimitiveType.STRING)
        ),
        schema = buildJsonObject { put("type", "object") },
        baselineEstimate = baseline
    )

    private fun sampleFlowDetail(baseline: TimeEstimateDto?): FlowDetailDto = FlowDetailDto(
        summary = FlowSummaryDto(
            name = "batch",
            version = "1.0.0",
            description = "Batch pipeline",
            nodeCount = 2,
            connectionCount = 1,
            isBroken = false,
            isLocked = false,
            isRunning = false,
            isPaused = false
        ),
        inputs = emptyList(),
        referencedPlugins = listOf("org.wip.demo"),
        subflowDependencies = emptyList(),
        defaultValues = emptyMap(),
        schema = buildJsonObject { put("type", "object") },
        baselineEstimate = baseline
    )

    @Test
    fun testCliOutputRendererExplicitNullsEnabledForPrettyAndCompactJson() {
        val prettyOut = mutableListOf<String>()
        val prettyRenderer = CliOutputRenderer(
            config = CliGlobalConfig(outputMode = OutputMode.JSON, stdoutWriter = { prettyOut.add(it) }),
            terminal = Terminal(ansiLevel = AnsiLevel.NONE)
        )
        val compactOut = mutableListOf<String>()
        val compactRenderer = CliOutputRenderer(
            config = CliGlobalConfig(outputMode = OutputMode.NDJSON, stdoutWriter = { compactOut.add(it) }),
            terminal = Terminal(ansiLevel = AnsiLevel.NONE)
        )

        val emptyEstimate = TimeEstimateDto()
        prettyRenderer.emitJson(emptyEstimate)
        compactRenderer.emitJson(emptyEstimate)

        for (raw in listOf(prettyOut.joinToString("\n"), compactOut.joinToString("\n"))) {
            val obj = Json.parseToJsonElement(raw).jsonObject
            assertTrue(obj.containsKey("expectedMs") && obj["expectedMs"] == JsonNull)
            assertTrue(obj.containsKey("lowerBoundMs") && obj["lowerBoundMs"] == JsonNull)
            assertTrue(obj.containsKey("upperBoundMs") && obj["upperBoundMs"] == JsonNull)
            assertTrue(obj.containsKey("inputBytesTotal") && obj["inputBytesTotal"] == JsonNull)
            assertTrue(obj.containsKey("inputItemCount") && obj["inputItemCount"] == JsonNull)
        }

        val jobOut = mutableListOf<String>()
        val jobRenderer = CliOutputRenderer(
            config = CliGlobalConfig(outputMode = OutputMode.JSON, stdoutWriter = { jobOut.add(it) }),
            terminal = Terminal(ansiLevel = AnsiLevel.NONE)
        )
        jobRenderer.emitJson(
            JobSummaryDto(
                id = "j-null",
                name = "Null ETA",
                type = JobType.Capability,
                status = JobStatus.Queued,
                pluginId = "org.wip.demo",
                capabilityName = "convert",
                enqueuedAt = "2026-12-30T00:00:00Z"
            )
        )
        val jobJson = Json.parseToJsonElement(jobOut.joinToString("\n")).jsonObject
        assertTrue(jobJson.containsKey("estimatedRemainingMs") && jobJson["estimatedRemainingMs"] == JsonNull)
        assertTrue(jobJson.containsKey("estimatedTotalMs") && jobJson["estimatedTotalMs"] == JsonNull)
        assertTrue(jobJson.containsKey("estimateConfidence") && jobJson["estimateConfidence"] == JsonNull)
    }

    @Test
    fun testAsciiSafeFormattingSanitizesNonAsciiSymbols() {
        val raw = "Approx \u2248 5s \u00B1 1s \u2014 range 4\u20136s\u2026 ok"
        val safe = TimeEstimateFormatter.toAsciiSafe(raw)
        assertStrictlyAscii(safe, "toAsciiSafe")
        assertTrue(safe.contains("+/-"))
        assertTrue(safe.contains("~"))
        assertTrue(safe.contains("-"))
        assertTrue(safe.contains("..."))

        val est = TimeEstimateDto(
            expectedMs = 4_500L,
            lowerBoundMs = 3_000L,
            upperBoundMs = 6_000L,
            confidence = EstimateConfidence.MEDIUM,
            source = EstimateSource.EXACT_MEDIAN,
            sampleCount = 7,
            warnings = listOf("High variance \u00B1 1.5s \u2014 noisy")
        )
        assertStrictlyAscii(TimeEstimateFormatter.formatEstimateSummary(est), "formatEstimateSummary")
        assertStrictlyAscii(TimeEstimateFormatter.formatInputSize(est), "formatInputSize")
        assertStrictlyAscii(
            TimeEstimateFormatter.formatEtaCompact(1_500L, 4_500L, EstimateConfidence.HIGH) ?: "",
            "formatEtaCompact"
        )
    }

    @Test
    fun testCapEstimateFlowEstimateAndJobClearEstimatesCommands() {
        val client = mockk<ToolkitClient>(relaxed = true)
        val capEst = TimeEstimateDto(
            expectedMs = 2_500L,
            lowerBoundMs = 2_000L,
            upperBoundMs = 3_000L,
            confidence = EstimateConfidence.HIGH,
            source = EstimateSource.EXACT_REGRESSION,
            sampleCount = 11,
            inputBytesTotal = 1_024L,
            inputItemCount = 1
        )
        val flowEst = TimeEstimateDto(
            expectedMs = 7_000L,
            lowerBoundMs = 6_000L,
            upperBoundMs = 8_500L,
            confidence = EstimateConfidence.MEDIUM,
            source = EstimateSource.FLOW_COMPOSITE,
            sampleCount = 5,
            nodeEstimates = listOf(
                NodeTimeEstimateDto(
                    nodeId = 1L,
                    nodeTitle = "Step \u2014 One",
                    nodeKind = "capability",
                    expectedMs = 7_000L,
                    lowerBoundMs = 6_000L,
                    upperBoundMs = 8_500L,
                    confidence = EstimateConfidence.MEDIUM,
                    source = EstimateSource.TARGET_MEDIAN,
                    sampleCount = 5
                )
            ),
            warnings = listOf("Variance \u00B1 1s")
        )
        coEvery { client.estimateCapability("org.wip.demo", "convert", mapOf("quality" to "high")) } returns capEst
        coEvery { client.estimateFlow("batch", mapOf("in" to "a.png")) } returns flowEst
        coEvery { client.clearTimeEstimates() } returns Unit

        val (capHumanCode, capHumanOut, _) = runCli(client, "cap", "estimate", "org.wip.demo", "convert", "-p", "quality=high")
        assertEquals(0, capHumanCode)
        val capHumanText = capHumanOut.joinToString("\n")
        assertStrictlyAscii(capHumanText, "cap estimate HUMAN")
        assertTrue(capHumanText.contains("~2.5s"))
        assertTrue(capHumanText.contains("HIGH"))
        assertTrue(capHumanText.contains("EXACT_REGRESSION"))

        val (capJsonCode, capJsonOut, _) = runCli(
            client, "--json", "cap", "estimate", "org.wip.demo", "convert", "--params-json", "{\"quality\":\"high\"}"
        )
        assertEquals(0, capJsonCode)
        val capJson = Json.parseToJsonElement(capJsonOut.joinToString("\n")).jsonObject
        assertEquals("2500", capJson["expectedMs"]?.jsonPrimitive?.content)
        assertTrue(capJson.containsKey("inputBytesTotal"))

        val (capNdCode, capNdOut, _) = runCli(
            client, "--ndjson", "cap", "estimate", "org.wip.demo", "convert", "-p", "quality=high"
        )
        assertEquals(0, capNdCode)
        assertEquals(1, capNdOut.size)

        val (capQuietCode, capQuietOut, _) = runCli(
            client, "--quiet", "cap", "estimate", "org.wip.demo", "convert", "-p", "quality=high"
        )
        assertEquals(0, capQuietCode)
        assertEquals("2500", capQuietOut.single())

        val (flowHumanCode, flowHumanOut, _) = runCli(client, "flow", "estimate", "batch", "-p", "in=a.png")
        assertEquals(0, flowHumanCode)
        val flowHumanText = flowHumanOut.joinToString("\n")
        assertStrictlyAscii(flowHumanText, "flow estimate HUMAN")
        assertTrue(flowHumanText.contains("~7.0s"))
        assertTrue(flowHumanText.contains("Step - One"))
        assertTrue(flowHumanText.contains("+/-"))

        val (flowJsonCode, flowJsonOut, _) = runCli(client, "--json", "flow", "estimate", "batch", "-p", "in=a.png")
        assertEquals(0, flowJsonCode)
        val flowJson = Json.parseToJsonElement(flowJsonOut.joinToString("\n")).jsonObject
        assertEquals(1, flowJson["nodeEstimates"]?.jsonArray?.size)

        val (clearHumanCode, _, clearHumanErr) = runCli(client, "job", "clear-estimates")
        assertEquals(0, clearHumanCode)
        assertTrue(clearHumanErr.joinToString("\n").contains("Cleared"))

        val (clearJsonCode, clearJsonOut, _) = runCli(client, "--json", "job", "clear-estimates")
        assertEquals(0, clearJsonCode)
        assertEquals("true", Json.parseToJsonElement(clearJsonOut.joinToString("\n")).jsonObject["clearedTimeEstimates"]?.jsonPrimitive?.content)

        coVerify(exactly = 2) { client.clearTimeEstimates() }
    }

    @Test
    fun testHumanModeEstimateAndEtaInInfoListAndStatus() {
        val client = mockk<ToolkitClient>(relaxed = true)
        val baseline = TimeEstimateDto(
            expectedMs = 3_000L,
            lowerBoundMs = 2_500L,
            upperBoundMs = 3_500L,
            confidence = EstimateConfidence.HIGH,
            source = EstimateSource.EXACT_MEDIAN,
            sampleCount = 9
        )
        val runningJob = JobSummaryDto(
            id = "j-eta",
            name = "Running ETA",
            type = JobType.Flow,
            status = JobStatus.Running,
            pluginId = "system",
            capabilityName = "batch",
            enqueuedAt = "2026-12-30T00:00:00Z",
            progress = 0.5f,
            estimatedRemainingMs = 4_000L,
            estimatedTotalMs = 8_000L,
            estimateConfidence = EstimateConfidence.MEDIUM
        )
        coEvery { client.getCapabilityInfo("org.wip.demo", "convert") } returns sampleCapabilityDetail(baseline)
        coEvery { client.getFlowInfo("batch") } returns sampleFlowDetail(baseline)
        coEvery { client.listJobs(null, null) } returns listOf(runningJob)
        coEvery { client.getJob("j-eta") } returns JobDetailDto(summary = runningJob)

        val (capCode, capOut, _) = runCli(client, "cap", "info", "org.wip.demo", "convert")
        assertEquals(0, capCode)
        val capText = capOut.joinToString("\n")
        assertTrue(capText.contains("Baseline Estimate"))
        assertTrue(capText.contains("~3.0s"))
        assertStrictlyAscii(capText, "cap info HUMAN")

        val (flowCode, flowOut, _) = runCli(client, "flow", "info", "batch")
        assertEquals(0, flowCode)
        val flowText = flowOut.joinToString("\n")
        assertTrue(flowText.contains("Baseline Estimate"))
        assertTrue(flowText.contains("~3.0s"))
        assertStrictlyAscii(flowText, "flow info HUMAN")

        val (listCode, listOut, _) = runCli(client, "job", "list")
        assertEquals(0, listCode)
        val listText = listOut.joinToString("\n")
        assertTrue(listText.contains("ETA"))
        assertTrue(listText.contains("~4.0s / ~8.0s, MEDIUM"))
        assertStrictlyAscii(listText, "job list HUMAN")

        val (statusCode, statusOut, _) = runCli(client, "job", "status", "j-eta")
        assertEquals(0, statusCode)
        val statusText = statusOut.joinToString("\n")
        assertTrue(statusText.contains("ETA"))
        assertTrue(statusText.contains("~4.0s / ~8.0s, MEDIUM"))
        assertTrue(statusText.contains("Est. Total"))
        assertTrue(statusText.contains("~8.0s"))
        assertTrue(statusText.contains("MEDIUM"))
        assertStrictlyAscii(statusText, "job status HUMAN")
    }

    @Test
    fun testWatchAndRenderEmitsEtaToStderrOnlyAndPreservesFourEventNdjsonContract() = runTest {
        val finishedJob = JobDetailDto(
            summary = JobSummaryDto(
                id = "j-stream",
                name = "Stream",
                type = JobType.Capability,
                status = JobStatus.Completed,
                pluginId = "org.wip.demo",
                capabilityName = "convert",
                enqueuedAt = "2026-12-30T00:00:00Z",
                progress = 1f
            ),
            result = "STREAM_RESULT"
        )
        val client = mockk<ToolkitClient>(relaxed = true)
        every { client.watchJob("j-stream", true) } returns flowOf(
            JobStreamEvent.StatusChanged("j-stream", JobStatus.Running, "Starting \u2014 now"),
            JobStreamEvent.ProgressUpdated(
                "j-stream",
                JobProgress(
                    mainProgress = 0.5f,
                    mainMessage = "Working \u00B1 step",
                    estimatedRemainingMs = 2_500L,
                    estimatedTotalMs = 5_000L,
                    estimateConfidence = EstimateConfidence.HIGH
                )
            ),
            JobStreamEvent.LogAppended("j-stream", "[INFO] line 1"),
            JobStreamEvent.Finished("j-stream", finishedJob)
        )

        // 1. HUMAN mode: ETA goes strictly to stderr, stdout contains only final result.
        val humanOut = mutableListOf<String>()
        val humanErr = mutableListOf<String>()
        val humanCtx = CliRuntimeContext(
            config = CliGlobalConfig(
                outputMode = OutputMode.HUMAN,
                noColor = true,
                stdoutWriter = { humanOut.add(it) },
                stderrWriter = { humanErr.add(it) }
            )
        )
        val humanCode = JobStreamRenderer.watchAndRender(humanCtx, client, "j-stream", cancelOnInterrupt = false)
        assertEquals(CliExitCodes.SUCCESS, humanCode)
        assertEquals(listOf("STREAM_RESULT"), humanOut)
        val errText = humanErr.joinToString("\n")
        assertTrue(errText.contains("ETA: ~2.5s / ~5.0s, HIGH"), "Expected ETA on stderr, got: $errText")
        assertFalse(humanOut.joinToString("\n").contains("ETA"), "ETA must never pollute stdout")
        assertStrictlyAscii(errText, "watchAndRender HUMAN stderr")

        // 2. NDJSON mode: strictly 4 canonical events on stdout, zero ETA leakage on stderr.
        val ndOut = mutableListOf<String>()
        val ndErr = mutableListOf<String>()
        val ndCtx = CliRuntimeContext(
            config = CliGlobalConfig(
                outputMode = OutputMode.NDJSON,
                noColor = true,
                stdoutWriter = { ndOut.add(it) },
                stderrWriter = { ndErr.add(it) }
            )
        )
        val ndCode = JobStreamRenderer.watchAndRender(ndCtx, client, "j-stream", cancelOnInterrupt = false)
        assertEquals(CliExitCodes.SUCCESS, ndCode)
        assertEquals(4, ndOut.size, "NDJSON stream must emit strictly 4 events")
        assertTrue(ndErr.isEmpty(), "NDJSON mode must not emit ETA chatter to stderr")
        val eventObjects = ndOut.map { line -> Json.parseToJsonElement(line).jsonObject }
        assertEquals(4, eventObjects.size)
        assertEquals("Running", eventObjects[0]["status"]?.jsonPrimitive?.content)
        val progressObj = eventObjects[1]["progress"]!!.jsonObject
        assertEquals("2500", progressObj["estimatedRemainingMs"]?.jsonPrimitive?.content)
        assertEquals("5000", progressObj["estimatedTotalMs"]?.jsonPrimitive?.content)
        assertEquals("HIGH", progressObj["estimateConfidence"]?.jsonPrimitive?.content)
        assertEquals("[INFO] line 1", eventObjects[2]["line"]?.jsonPrimitive?.content)
        assertEquals("STREAM_RESULT", eventObjects[3]["job"]?.jsonObject?.get("result")?.jsonPrimitive?.content)

        // 3. JSON mode: single terminal JobDetailDto on stdout with explicitNulls = true, clean stderr.
        val jsonOut = mutableListOf<String>()
        val jsonErr = mutableListOf<String>()
        val jsonCtx = CliRuntimeContext(
            config = CliGlobalConfig(
                outputMode = OutputMode.JSON,
                noColor = true,
                stdoutWriter = { jsonOut.add(it) },
                stderrWriter = { jsonErr.add(it) }
            )
        )
        val jsonCode = JobStreamRenderer.watchAndRender(jsonCtx, client, "j-stream", cancelOnInterrupt = false)
        assertEquals(CliExitCodes.SUCCESS, jsonCode)
        assertTrue(jsonErr.isEmpty(), "JSON mode must not emit ETA chatter to stderr")
        val finishedObj = Json.parseToJsonElement(jsonOut.joinToString("\n")).jsonObject
        val summaryObj = finishedObj["summary"]!!.jsonObject
        assertTrue(summaryObj.containsKey("estimatedRemainingMs") && summaryObj["estimatedRemainingMs"] == JsonNull)
        assertTrue(summaryObj.containsKey("estimatedTotalMs") && summaryObj["estimatedTotalMs"] == JsonNull)
        assertTrue(summaryObj.containsKey("estimateConfidence") && summaryObj["estimateConfidence"] == JsonNull)
    }

    @Test
    fun testBackwardsCompatibilityDecodingDtosWithoutEstimateFields() {
        val legacyJobSummaryJson = """
            {
              "id": "legacy-1",
              "name": "Legacy",
              "type": "Capability",
              "status": "Completed",
              "pluginId": "org.wip.demo",
              "capabilityName": "old",
              "enqueuedAt": "2026-01-01T00:00:00Z"
            }
        """.trimIndent()
        val decoded = LENIENT_JSON.decodeFromString(JobSummaryDto.serializer(), legacyJobSummaryJson)
        assertEquals("legacy-1", decoded.id)
        assertEquals(null, decoded.estimatedRemainingMs)
        assertEquals(null, decoded.estimatedTotalMs)
        assertEquals(null, decoded.estimateConfidence)
    }

    private companion object {
        val LENIENT_JSON = Json { ignoreUnknownKeys = true }
    }
}
