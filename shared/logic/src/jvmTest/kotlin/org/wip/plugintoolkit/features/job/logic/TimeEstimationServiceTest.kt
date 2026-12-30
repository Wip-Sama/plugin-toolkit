package org.wip.plugintoolkit.features.job.logic

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ParameterMetadata
import org.wip.plugintoolkit.api.ParameterRole
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.core.PortableSystemConfig
import org.wip.plugintoolkit.core.utils.DefaultSemanticRegistry
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.InputPort
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.flows.model.SubflowPortMapping
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.EstimateSource
import org.wip.plugintoolkit.features.job.model.TimingSample
import org.wip.plugintoolkit.features.settings.logic.JvmSettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.system.measureTimeMillis
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TimeEstimationServiceTest {

    private lateinit var tempDir: File
    private lateinit var testScope: CoroutineScope
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var historyRepository: TimingHistoryRepository

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("time_estimation_service_test").toFile()
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config)
        settingsRepository = SettingsRepository(persistence, testScope)
        historyRepository = TimingHistoryRepository(
            settingsRepository = settingsRepository,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = testScope,
            saveDebounceMs = 0L
        )
        runBlocking { historyRepository.awaitLoaded() }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { testScope.cancel() }
        tempDir.deleteRecursively()
    }

    private fun createService(
        flowResolver: (String) -> Flow? = { null },
        pluginEnums: Map<String, List<String>> = emptyMap()
    ): TimeEstimationService = TimeEstimationService(
        timingHistoryRepository = historyRepository,
        settingsRepository = settingsRepository,
        semanticRegistry = DefaultSemanticRegistry(),
        flowResolver = flowResolver,
        pluginManagerProvider = { null },
        pluginManifestProvider = { null },
        pluginEnumsProvider = { pluginEnums }
    )

    private fun pluginInfo(id: String = "org.test.plugin"): PluginInfo = PluginInfo(
        id = id,
        name = "Test Plugin",
        version = "1.0.0",
        description = "Test"
    )

    private fun simpleCapabilityNode(
        id: Long,
        pluginId: String = "org.test.plugin",
        capName: String,
        inputs: List<InputPort> = emptyList(),
        outputs: List<OutputPort> = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.STRING)))
    ): Node.CapabilityNode = Node.CapabilityNode(
        id = id,
        position = Offset.Zero,
        pluginInfo = pluginInfo(pluginId),
        capability = Capability(
            name = capName,
            description = capName,
            returnType = DataType.Primitive(PrimitiveType.STRING),
            parameters = inputs.associate { port ->
                port.id to ParameterMetadata(
                    description = port.name,
                    type = port.dataType,
                    required = port.isRequired,
                    role = if (port.id == "input_file") ParameterRole.INPUT_LOCATION else ParameterRole.STANDARD
                )
            }
        ),
        inputs = inputs,
        outputs = outputs
    )

    private fun systemNode(
        id: Long,
        action: String,
        title: String = action,
        inputs: List<InputPort> = emptyList(),
        outputs: List<OutputPort> = emptyList()
    ): Node.SystemNode = Node.SystemNode(
        id = id,
        position = Offset.Zero,
        title = title,
        systemAction = action,
        inputs = inputs,
        outputs = outputs
    )

    private fun subFlowNode(
        id: Long,
        flowName: String,
        inputs: List<InputPort> = emptyList(),
        outputs: List<OutputPort> = emptyList(),
        inputMappings: List<SubflowPortMapping> = emptyList(),
        outputMappings: List<SubflowPortMapping> = emptyList()
    ): Node.SubFlowNode = Node.SubFlowNode(
        id = id,
        position = Offset.Zero,
        flowName = flowName,
        inputs = inputs,
        outputs = outputs,
        inputMappings = inputMappings,
        outputMappings = outputMappings
    )

    @Test
    fun testColdStartReturnsNoneNeverFabricatesEstimate() = runBlocking {
        val service = createService()
        val est = service.estimateCapabilityFromKey("org.test", "unseen_cap", optionFingerprint = "fp1")

        assertFalse(est.hasEstimate)
        assertNull(est.expectedMs)
        assertNull(est.lowerBoundMs)
        assertNull(est.upperBoundMs)
        assertEquals(EstimateConfidence.NONE, est.confidence)
        assertEquals(EstimateSource.NONE, est.source)
        assertEquals(0, est.sampleCount)
    }

    @Test
    fun testDisabledSettingReturnsNoneForCapabilityAndDeterministicFlow() = runBlocking {
        repeat(6) { idx ->
            historyRepository.recordCapabilitySample(
                "org.test",
                "cap",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 2_000L, optionFingerprint = "fpA")
            )
        }
        settingsRepository.updateSettings { it.copy(jobs = it.jobs.copy(enableTimeEstimation = false)) }

        val service = createService()
        val capEst = service.estimateCapabilityFromKey("org.test", "cap", optionFingerprint = "fpA")
        assertEquals(EstimateConfidence.NONE, capEst.confidence)
        assertNull(capEst.expectedMs)

        val delayFlow = Flow(
            name = "DelayOnly",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "delay",
                    title = "Wait",
                    inputs = listOf(
                        InputPort("duration", "Duration", DataType.Primitive(PrimitiveType.INT), value = 2500)
                    )
                )
            )
        )
        val flowEst = service.estimateFlow(delayFlow)
        assertEquals(EstimateConfidence.NONE, flowEst.confidence)
        assertNull(flowEst.expectedMs)
    }

    @Test
    fun testSmallSampleSingleAndTwoSamplesHaveLowConfidenceAndWideBounds() {
        val service = createService()
        historyRepository.recordCapabilitySample(
            "org.test",
            "small_cap",
            TimingSample(timestampEpochMs = 1_000L, durationMs = 2_000L, optionFingerprint = "fp1")
        )

        val est1 = service.estimateCapabilityFromKey("org.test", "small_cap", optionFingerprint = "fp1")
        assertTrue(est1.hasEstimate)
        assertEquals(2_000L, est1.expectedMs)
        assertEquals(1_000L, est1.lowerBoundMs)
        assertEquals(4_000L, est1.upperBoundMs)
        assertEquals(EstimateConfidence.LOW, est1.confidence)
        assertEquals(EstimateSource.TARGET_MEDIAN, est1.source)

        // Add newer faster sample: recency weighting should pull median smoothly toward newer sample
        historyRepository.recordCapabilitySample(
            "org.test",
            "small_cap",
            TimingSample(timestampEpochMs = 2_000L, durationMs = 1_000L, optionFingerprint = "fp1")
        )
        val est2 = service.estimateCapabilityFromKey("org.test", "small_cap", optionFingerprint = "fp1")
        assertEquals(EstimateConfidence.LOW, est2.confidence)
        val expected2 = assertNotNull(est2.expectedMs)
        assertTrue(expected2 in 1_000L until 1_500L, "Recency-weighted median should lean toward newer 1000ms sample, got $expected2")
        assertTrue((est2.lowerBoundMs ?: Long.MAX_VALUE) <= expected2)
        assertTrue((est2.upperBoundMs ?: 0L) >= expected2)
    }

    @Test
    fun testSmallSampleOutlierImmunityDropsGreaterThanThreeMadOutliers() {
        val service = createService()
        // 3 normal samples around ~1000ms + 1 massive 50_000ms GC/pause outlier
        val durations = listOf(950L, 1_000L, 1_050L, 50_000L)
        durations.forEachIndexed { idx, ms ->
            historyRepository.recordCapabilitySample(
                "org.test",
                "outlier_cap",
                TimingSample(timestampEpochMs = 1_000L + idx * 100L, durationMs = ms, optionFingerprint = "fp1")
            )
        }

        val est = service.estimateCapabilityFromKey("org.test", "outlier_cap", optionFingerprint = "fp1")
        assertTrue(est.hasEstimate)
        val expected = assertNotNull(est.expectedMs)
        assertTrue(expected in 950L..1_100L, "Outlier 50_000ms must be trimmed; got $expected")
        assertEquals(EstimateConfidence.LOW, est.confidence)
        assertEquals(EstimateSource.EXACT_MEDIAN, est.source)

        // Zero-MAD edge case: [1000, 1000, 100_000] must still drop 100_000
        listOf(1_000L, 1_000L, 100_000L).forEachIndexed { idx, ms ->
            historyRepository.recordCapabilitySample(
                "org.test",
                "zero_mad_cap",
                TimingSample(timestampEpochMs = 1_000L + idx * 100L, durationMs = ms, optionFingerprint = "fpZ")
            )
        }
        val zeroMadEst = service.estimateCapabilityFromKey("org.test", "zero_mad_cap", optionFingerprint = "fpZ")
        assertEquals(1_000L, zeroMadEst.expectedMs)
    }

    @Test
    fun testOptionFingerprintFallbackAndConfidenceCap() {
        val service = createService()
        // 12 tight samples under fpA (~5000ms) and only 2 samples under fpB (~1000ms)
        repeat(12) { idx ->
            historyRepository.recordCapabilitySample(
                "org.test",
                "fp_cap",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 5_000L + (idx % 3) * 20L, optionFingerprint = "fpA")
            )
        }
        repeat(2) { idx ->
            historyRepository.recordCapabilitySample(
                "org.test",
                "fp_cap",
                TimingSample(timestampEpochMs = 2_000L + idx, durationMs = 1_000L, optionFingerprint = "fpB")
            )
        }

        // Exact query for fpA (>= 3 exact samples, 12 tight samples) -> EXACT_MEDIAN, HIGH confidence
        val exactEst = service.estimateCapabilityFromKey("org.test", "fp_cap", optionFingerprint = "fpA")
        assertEquals(EstimateSource.EXACT_MEDIAN, exactEst.source)
        assertEquals(EstimateConfidence.HIGH, exactEst.confidence)
        assertEquals(12, exactEst.sampleCount)
        assertTrue(abs((exactEst.expectedMs ?: 0L) - 5_020L) <= 50L)

        // Query for fpB (< 3 exact samples) -> falls back to (targetKey, *), TARGET_MEDIAN, confidence capped <= MEDIUM
        val fallbackEst = service.estimateCapabilityFromKey("org.test", "fp_cap", optionFingerprint = "fpB")
        assertEquals(EstimateSource.TARGET_MEDIAN, fallbackEst.source)
        assertTrue(
            fallbackEst.confidence == EstimateConfidence.MEDIUM || fallbackEst.confidence == EstimateConfidence.LOW,
            "Fallback confidence must be capped at MEDIUM, got ${fallbackEst.confidence}"
        )
        assertEquals(14, fallbackEst.sampleCount)

        // Add 3rd sample for fpB -> now hits exact bucket!
        historyRepository.recordCapabilitySample(
            "org.test",
            "fp_cap",
            TimingSample(timestampEpochMs = 3_000L, durationMs = 1_020L, optionFingerprint = "fpB")
        )
        val exactB = service.estimateCapabilityFromKey("org.test", "fp_cap", optionFingerprint = "fpB")
        assertEquals(EstimateSource.EXACT_MEDIAN, exactB.source)
        assertEquals(3, exactB.sampleCount)
        assertTrue(abs((exactB.expectedMs ?: 0L) - 1_010L) <= 30L)
    }

    @Test
    fun testLinearByteSizeScalingRegressionAndOutlierImmunity() {
        val service = createService()
        // True law: t = 500 + 2 * bytes (with 10 clean points + 1 massive outlier)
        val sizes = listOf(100L, 200L, 300L, 400L, 500L, 600L, 700L, 800L, 900L, 1_000L)
        sizes.forEachIndexed { idx, bytes ->
            historyRepository.recordCapabilitySample(
                "org.test",
                "scale_cap",
                TimingSample(
                    timestampEpochMs = 1_000L + idx * 100L,
                    durationMs = 500L + 2L * bytes,
                    inputBytesTotal = bytes,
                    optionFingerprint = "fpScale"
                )
            )
        }
        // Inject 1 huge outlier at bytes=550
        historyRepository.recordCapabilitySample(
            "org.test",
            "scale_cap",
            TimingSample(
                timestampEpochMs = 5_000L,
                durationMs = 95_000L,
                inputBytesTotal = 550L,
                optionFingerprint = "fpScale"
            )
        )

        // Predict at 1500 bytes -> expect 500 + 2 * 1500 = 3500ms
        val est = service.estimateCapabilityFromKey(
            pluginId = "org.test",
            capabilityName = "scale_cap",
            optionFingerprint = "fpScale",
            inputSize = InputSizeSummary(inputBytesTotal = 1_500L)
        )
        assertEquals(EstimateSource.EXACT_REGRESSION, est.source)
        assertEquals(EstimateConfidence.HIGH, est.confidence)
        val expected = assertNotNull(est.expectedMs)
        assertTrue(abs(expected - 3_500L) <= 100L, "Expected ~3500ms from linear fit, got $expected")
        assertTrue((est.lowerBoundMs ?: Long.MAX_VALUE) <= expected)
        assertTrue((est.upperBoundMs ?: 0L) >= expected)

        // Unknown input size -> falls back to trimmed median
        val unknownSizeEst = service.estimateCapabilityFromKey(
            pluginId = "org.test",
            capabilityName = "scale_cap",
            optionFingerprint = "fpScale",
            inputSize = InputSizeSummary(inputBytesTotal = null, inputItemCount = null)
        )
        assertEquals(EstimateSource.EXACT_MEDIAN, unknownSizeEst.source)

        // Truncated input size -> falls back to trimmed median with warning and confidence <= MEDIUM
        val truncatedEst = service.estimateCapabilityFromKey(
            pluginId = "org.test",
            capabilityName = "scale_cap",
            optionFingerprint = "fpScale",
            inputSize = InputSizeSummary(inputBytesTotal = 1_500L, truncated = true)
        )
        assertEquals(EstimateSource.EXACT_MEDIAN, truncatedEst.source)
        assertTrue(truncatedEst.confidence != EstimateConfidence.HIGH)
        assertTrue(truncatedEst.warnings.any { it.contains("truncated", ignoreCase = true) })
    }

    @Test
    fun testLowR2AndNegativeSlopeAutomaticallyFallbackToMedian() {
        val service = createService()
        // Uncorrelated noisy pairs (R^2 << 0.3)
        val noisyPairs = listOf(
            100L to 4_000L,
            200L to 1_000L,
            300L to 4_200L,
            400L to 900L,
            500L to 3_800L,
            600L to 1_200L
        )
        noisyPairs.forEachIndexed { idx, (bytes, ms) ->
            historyRepository.recordCapabilitySample(
                "org.test",
                "noisy_cap",
                TimingSample(
                    timestampEpochMs = 1_000L + idx * 100L,
                    durationMs = ms,
                    inputBytesTotal = bytes,
                    optionFingerprint = "fpNoisy"
                )
            )
        }

        val noisyEst = service.estimateCapabilityFromKey(
            pluginId = "org.test",
            capabilityName = "noisy_cap",
            optionFingerprint = "fpNoisy",
            inputSize = InputSizeSummary(inputBytesTotal = 1_000L)
        )
        assertEquals(EstimateSource.EXACT_MEDIAN, noisyEst.source)

        // Strictly decreasing duration vs size (negative slope clamped to b >= 0 -> R^2 <= 0 -> median fallback)
        val negPairs = listOf(
            100L to 5_000L,
            200L to 4_000L,
            300L to 3_000L,
            400L to 2_000L,
            500L to 1_000L
        )
        negPairs.forEachIndexed { idx, (bytes, ms) ->
            historyRepository.recordCapabilitySample(
                "org.test",
                "neg_cap",
                TimingSample(
                    timestampEpochMs = 1_000L + idx * 100L,
                    durationMs = ms,
                    inputBytesTotal = bytes,
                    optionFingerprint = "fpNeg"
                )
            )
        }
        val negEst = service.estimateCapabilityFromKey(
            pluginId = "org.test",
            capabilityName = "neg_cap",
            optionFingerprint = "fpNeg",
            inputSize = InputSizeSummary(inputBytesTotal = 700L)
        )
        assertEquals(EstimateSource.EXACT_MEDIAN, negEst.source)
        assertTrue((negEst.expectedMs ?: -1L) >= 0L)
    }

    @Test
    fun testItemCountRegressionScalingWhenBytesAreNull() {
        val service = createService()
        val counts = listOf(2, 4, 6, 8, 10, 12)
        counts.forEachIndexed { idx, items ->
            historyRepository.recordCapabilitySample(
                "org.test",
                "batch_cap",
                TimingSample(
                    timestampEpochMs = 1_000L + idx * 100L,
                    durationMs = 200L + items * 150L,
                    inputBytesTotal = null,
                    inputItemCount = items,
                    optionFingerprint = "fpBatch"
                )
            )
        }

        val est = service.estimateCapabilityFromKey(
            pluginId = "org.test",
            capabilityName = "batch_cap",
            optionFingerprint = "fpBatch",
            inputSize = InputSizeSummary(inputBytesTotal = null, inputItemCount = 20)
        )
        assertEquals(EstimateSource.EXACT_REGRESSION, est.source)
        val expected = assertNotNull(est.expectedMs)
        assertTrue(abs(expected - 3_200L) <= 50L, "Expected 200 + 20*150 = 3200ms, got $expected")
    }

    @Test
    fun testSequentialFlowSummationDelayFileIoAndNegligibleNodes() = runBlocking {
        // Record history for capA (~2000ms), capB (~3000ms), and system:load (~400ms)
        repeat(6) { idx ->
            historyRepository.recordCapabilitySample(
                "org.test.plugin",
                "capA",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 2_000L)
            )
            historyRepository.recordCapabilitySample(
                "org.test.plugin",
                "capB",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 3_000L)
            )
            historyRepository.recordCapabilitySample(
                "system",
                "load",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 400L)
            )
        }

        // Diamond-shaped graph: FlowInput -> (capA AND capB in parallel visually) -> Delay(1500) -> Load -> Save(no history=0) -> Log(0) -> FlowOutput(0)
        // Because FlowEngine executes strictly sequentially, total MUST sum capA + capB + delay + load = 6900ms (NOT max(capA, capB))!
        val flow = Flow(
            name = "SequentialPipeline",
            nodes = listOf(
                Node.FlowInputNode(
                    id = 1L,
                    position = Offset.Zero,
                    outputs = listOf(OutputPort("out", "out", DataType.Primitive(PrimitiveType.STRING)))
                ),
                simpleCapabilityNode(id = 2L, capName = "capA"),
                simpleCapabilityNode(id = 3L, capName = "capB"),
                systemNode(
                    id = 4L,
                    action = "delay",
                    title = "Wait",
                    inputs = listOf(InputPort("duration", "Duration", DataType.Primitive(PrimitiveType.INT), value = 1500)),
                    outputs = listOf(OutputPort("output_data", "output_data", DataType.Primitive(PrimitiveType.ANY)))
                ),
                systemNode(
                    id = 5L,
                    action = "load",
                    title = "Load",
                    outputs = listOf(OutputPort("content", "content", DataType.Primitive(PrimitiveType.STRING)))
                ),
                systemNode(
                    id = 6L,
                    action = "save_file",
                    title = "SaveFile",
                    outputs = listOf(OutputPort("path", "path", DataType.Primitive(PrimitiveType.STRING)))
                ),
                systemNode(
                    id = 7L,
                    action = "log",
                    title = "Log"
                ),
                Node.FlowOutputNode(
                    id = 8L,
                    position = Offset.Zero,
                    inputs = listOf(InputPort("in", "in", DataType.Primitive(PrimitiveType.STRING)))
                )
            ),
            connections = listOf(
                Connection(1L, "out", 2L, "in"),
                Connection(1L, "out", 3L, "in"),
                Connection(2L, "result", 4L, "input_data"),
                Connection(3L, "result", 4L, "input_data"),
                Connection(4L, "output_data", 5L, "file_path"),
                Connection(5L, "content", 6L, "data"),
                Connection(6L, "path", 7L, "message"),
                Connection(7L, "output", 8L, "in")
            )
        )

        val service = createService()
        val est = service.estimateFlow(flow)
        assertTrue(est.hasEstimate)
        assertEquals(6_900L, est.expectedMs)
        assertEquals(EstimateSource.FLOW_COMPOSITE, est.source)

        val delayNodeEst = assertNotNull(est.nodeEstimates.find { it.nodeId == 4L })
        assertEquals(1_500L, delayNodeEst.expectedMs)
        assertEquals(EstimateSource.DETERMINISTIC, delayNodeEst.source)
        assertEquals(EstimateConfidence.HIGH, delayNodeEst.confidence)

        val saveNodeEst = assertNotNull(est.nodeEstimates.find { it.nodeId == 6L })
        assertEquals(0L, saveNodeEst.expectedMs)
        val logNodeEst = assertNotNull(est.nodeEstimates.find { it.nodeId == 7L })
        assertEquals(0L, logNodeEst.expectedMs)
    }

    @Test
    fun testDelayDefaultDurationIs1000MsWithoutHistory() = runBlocking {
        val flow = Flow(
            name = "DefaultDelayFlow",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "delay",
                    title = "DefaultDelay"
                )
            )
        )
        val est = createService().estimateFlow(flow)
        assertEquals(1_000L, est.expectedMs)
        assertEquals(1_000L, est.lowerBoundMs)
        assertEquals(1_000L, est.upperBoundMs)
        assertEquals(EstimateConfidence.HIGH, est.confidence)
        assertEquals(EstimateSource.DETERMINISTIC, est.source)
    }

    @Test
    fun testSubFlowExpansionCycleGuardAndDepthCap() = runBlocking {
        val leafFlow = Flow(
            name = "LeafFlow",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "delay",
                    title = "LeafDelay",
                    inputs = listOf(InputPort("duration", "Duration", DataType.Primitive(PrimitiveType.INT), value = 750))
                )
            )
        )
        val parentFlow = Flow(
            name = "ParentFlow",
            nodes = listOf(
                subFlowNode(id = 1L, flowName = "LeafFlow"),
                systemNode(
                    id = 2L,
                    action = "delay",
                    title = "AfterDelay",
                    inputs = listOf(InputPort("duration", "Duration", DataType.Primitive(PrimitiveType.INT), value = 250))
                )
            ),
            connections = listOf(Connection(1L, "out", 2L, "input_data"))
        )

        val estNormal = createService(flowResolver = { name ->
            when (name) {
                "LeafFlow" -> leafFlow
                else -> null
            }
        }).estimateFlow(parentFlow)
        assertEquals(1_000L, estNormal.expectedMs)
        assertEquals(EstimateConfidence.HIGH, estNormal.confidence)

        // Mutual cycle: CycleA -> CycleB -> CycleA
        val cycleA = Flow(
            name = "CycleA",
            nodes = listOf(subFlowNode(id = 1L, flowName = "CycleB"))
        )
        val cycleB = Flow(
            name = "CycleB",
            nodes = listOf(subFlowNode(id = 1L, flowName = "CycleA"))
        )
        val cycleEst = createService(flowResolver = { name ->
            when (name) {
                "CycleA" -> cycleA
                "CycleB" -> cycleB
                else -> null
            }
        }).estimateFlow(cycleA)
        assertFalse(cycleEst.hasEstimate)
        assertTrue(cycleEst.warnings.any { it.contains("Cycle", ignoreCase = true) })

        // Depth cap (50): chain of 55 subflows -> stops cleanly at depth 50 with warning
        val chainFlows = (0..55).associate { i ->
            val name = "Chain_$i"
            val flow = if (i < 55) {
                Flow(
                    name = name,
                    nodes = listOf(
                        subFlowNode(id = 1L, flowName = "Chain_${i + 1}")
                    )
                )
            } else {
                leafFlow.copy(name = name)
            }
            name to flow
        }
        val depthEst = createService(flowResolver = { chainFlows[it] }).estimateFlow(chainFlows["Chain_0"]!!)
        assertTrue(depthEst.warnings.any { it.contains("depth", ignoreCase = true) })
    }

    @Test
    fun testForLoopsStaticRangeEnumLiteralListAndDynamicFallback() = runBlocking {
        // 1. Static numeric range (0 until 5 step 1 = 5 iterations * 300ms delay = 1500ms)
        val rangeFlow = Flow(
            name = "StaticRangeFor",
            nodes = listOf(
                Node.SystemNode(
                    id = 1L,
                    position = Offset.Zero,
                    systemAction = "for",
                    inputs = listOf(
                        InputPort("start", "start", DataType.Primitive(PrimitiveType.INT), value = 0),
                        InputPort("end", "end", DataType.Primitive(PrimitiveType.INT), value = 5),
                        InputPort("step", "step", DataType.Primitive(PrimitiveType.INT), value = 1)
                    ),
                    outputs = listOf(
                        OutputPort("item", "item", DataType.Primitive(PrimitiveType.ANY)),
                        OutputPort("output_data", "output_data", DataType.Primitive(PrimitiveType.ANY))
                    ),
                    title = "ForRange"
                ),
                Node.SystemNode(
                    id = 2L,
                    position = Offset.Zero,
                    systemAction = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 300)),
                    outputs = listOf(OutputPort("output_data", "output_data", DataType.Primitive(PrimitiveType.ANY))),
                    title = "BodyDelay"
                ),
                systemNode(
                    id = 3L,
                    action = "delay",
                    title = "PostLoopDelay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 500))
                )
            ),
            connections = listOf(
                Connection(1L, "item", 2L, "input_data"),
                Connection(1L, "output_data", 3L, "input_data")
            )
        )
        val rangeEst = createService().estimateFlow(rangeFlow)
        // Body (5 * 300 = 1500) + post-loop (500) = 2000ms (body MUST NOT be double-counted!)
        assertEquals(2_000L, rangeEst.expectedMs)

        // 2. Static enum loop (3 options * 400ms = 1200ms)
        val enumFlow = Flow(
            name = "EnumFor",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "for",
                    title = "ForEnum",
                    inputs = listOf(
                        InputPort("enum_name", "enum_name", DataType.Primitive(PrimitiveType.STRING), value = "QualityMode")
                    ),
                    outputs = listOf(OutputPort("item", "item", DataType.Primitive(PrimitiveType.STRING)))
                ),
                systemNode(
                    id = 2L,
                    action = "delay",
                    title = "BodyDelay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 400))
                )
            ),
            connections = listOf(Connection(1L, "item", 2L, "input_data"))
        )
        val enumEst = createService(
            pluginEnums = mapOf("QualityMode" to listOf("LOW", "MED", "HIGH"))
        ).estimateFlow(enumFlow)
        assertEquals(1_200L, enumEst.expectedMs)

        // 3. Wired static FlowInputNode list (4 items * 250ms = 1000ms)
        val literalListFlow = Flow(
            name = "LiteralListFor",
            nodes = listOf(
                Node.FlowInputNode(
                    id = 10L,
                    position = Offset.Zero,
                    isList = true,
                    outputs = listOf(OutputPort("items_out", "items_out", DataType.Array(DataType.Primitive(PrimitiveType.STRING))))
                ),
                systemNode(
                    id = 1L,
                    action = "for",
                    title = "ForItems",
                    inputs = listOf(InputPort("items", "items", DataType.Array(DataType.Primitive(PrimitiveType.STRING)))),
                    outputs = listOf(OutputPort("item", "item", DataType.Primitive(PrimitiveType.STRING)))
                ),
                systemNode(
                    id = 2L,
                    action = "delay",
                    title = "BodyDelay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 250))
                )
            ),
            connections = listOf(
                Connection(10L, "items_out", 1L, "items"),
                Connection(1L, "item", 2L, "input_data")
            )
        )
        val listEst = createService().estimateFlow(
            flow = literalListFlow,
            parameters = mapOf("10_items_out" to JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"), JsonPrimitive("c"), JsonPrimitive("d"))))
        )
        assertEquals(1_000L, listEst.expectedMs)

        // 4. Dynamic wired list (from CapabilityNode output): marks LOW + warning without flow history,
        //    and switches to FLOW_HISTORY when whole-flow history exists!
        repeat(5) { idx ->
            historyRepository.recordCapabilitySample(
                "org.test.plugin",
                "listProducer",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 200L)
            )
        }
        val dynamicForFlow = Flow(
            name = "DynamicForFlow",
            nodes = listOf(
                simpleCapabilityNode(id = 10L, capName = "listProducer"),
                systemNode(
                    id = 1L,
                    action = "for",
                    title = "DynamicFor",
                    inputs = listOf(InputPort("items", "items", DataType.Array(DataType.Primitive(PrimitiveType.STRING)))),
                    outputs = listOf(OutputPort("item", "item", DataType.Primitive(PrimitiveType.STRING)))
                ),
                systemNode(
                    id = 2L,
                    action = "delay",
                    title = "BodyDelay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 300))
                )
            ),
            connections = listOf(
                Connection(10L, "result", 1L, "items"),
                Connection(1L, "item", 2L, "input_data")
            )
        )
        val dynNoHistory = createService().estimateFlow(dynamicForFlow)
        assertEquals(EstimateConfidence.LOW, dynNoHistory.confidence)
        assertTrue(dynNoHistory.warnings.any { it.contains("dynamic", ignoreCase = true) })

        // Now record whole-flow history (~4500ms) -> uses FLOW_HISTORY!
        repeat(5) { idx ->
            historyRepository.recordFlowSample(
                "DynamicForFlow",
                TimingSample(timestampEpochMs = 2_000L + idx, durationMs = 4_500L)
            )
        }
        val dynWithHistory = createService().estimateFlow(dynamicForFlow)
        assertEquals(EstimateSource.FLOW_HISTORY, dynWithHistory.source)
        assertEquals(4_500L, dynWithHistory.expectedMs)
    }

    @Test
    fun testWhileLoopReliesOnFlowHistoryOrMarksLowConfidenceWithWarning() = runBlocking {
        val whileFlow = Flow(
            name = "WhileLoopFlow",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "while",
                    title = "PollLoop",
                    inputs = listOf(InputPort("condition", "condition", DataType.Primitive(PrimitiveType.BOOLEAN), value = true)),
                    outputs = listOf(OutputPort("item", "item", DataType.Primitive(PrimitiveType.ANY)))
                ),
                systemNode(
                    id = 2L,
                    action = "delay",
                    title = "PollWait",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 500))
                )
            ),
            connections = listOf(Connection(1L, "item", 2L, "input_data"))
        )

        val withoutHistory = createService().estimateFlow(whileFlow)
        assertEquals(EstimateConfidence.LOW, withoutHistory.confidence)
        assertTrue(withoutHistory.warnings.any { it.contains("while", ignoreCase = true) })

        repeat(6) { idx ->
            historyRepository.recordFlowSample(
                "WhileLoopFlow",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 6_000L)
            )
        }
        val withHistory = createService().estimateFlow(whileFlow)
        assertEquals(EstimateSource.FLOW_HISTORY, withHistory.source)
        assertEquals(6_000L, withHistory.expectedMs)

        // Statically false while loop -> 0ms deterministic
        val falseWhileFlow = whileFlow.copy(
            name = "StaticFalseWhile",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "while",
                    title = "NeverRun",
                    inputs = listOf(InputPort("condition", "condition", DataType.Primitive(PrimitiveType.BOOLEAN), value = false)),
                    outputs = listOf(OutputPort("item", "item", DataType.Primitive(PrimitiveType.ANY)))
                ),
                whileFlow.nodes[1]
            )
        )
        val falseEst = createService().estimateFlow(falseWhileFlow)
        assertEquals(0L, falseEst.expectedMs)
        assertEquals(EstimateSource.DETERMINISTIC, falseEst.source)
    }

    @Test
    fun testConditionalPropagatesMinMaxBoundsMidpointAndCountsMergeOnce() = runBlocking {
        // Conditional splits into:
        //   if_true  -> Delay(1000ms) -> MergeDelay(500ms)
        //   if_false -> Delay(5000ms) -> MergeDelay(500ms)
        // Conditional bounds = [1000, 5000], midpoint = 3000; plus MergeDelay(500) counted ONCE ->
        // Total: expected = 3500, lower = 1500, upper = 5500!
        val condFlow = Flow(
            name = "ConditionalBranchFlow",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "conditional",
                    title = "Branch",
                    outputs = listOf(
                        OutputPort("if_true", "if_true", DataType.Primitive(PrimitiveType.ANY)),
                        OutputPort("if_false", "if_false", DataType.Primitive(PrimitiveType.ANY))
                    )
                ),
                systemNode(
                    id = 2L,
                    action = "delay",
                    title = "FastBranch",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 1000)),
                    outputs = listOf(OutputPort("output_data", "output_data", DataType.Primitive(PrimitiveType.ANY)))
                ),
                systemNode(
                    id = 3L,
                    action = "delay",
                    title = "SlowBranch",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 5000)),
                    outputs = listOf(OutputPort("output_data", "output_data", DataType.Primitive(PrimitiveType.ANY)))
                ),
                systemNode(
                    id = 4L,
                    action = "delay",
                    title = "SharedMerge",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 500))
                )
            ),
            connections = listOf(
                Connection(1L, "if_true", 2L, "input_data"),
                Connection(1L, "if_false", 3L, "input_data"),
                Connection(2L, "output_data", 4L, "input_data"),
                Connection(3L, "output_data", 4L, "input_data")
            )
        )

        val est = createService().estimateFlow(condFlow)
        assertEquals(3_500L, est.expectedMs)
        assertEquals(1_500L, est.lowerBoundMs)
        assertEquals(5_500L, est.upperBoundMs)
        assertEquals(EstimateSource.FLOW_COMPOSITE, est.source)

        // When whole-flow history consistently observes the fast branch (~1500ms),
        // combined estimate shifts toward historical observations.
        repeat(8) { idx ->
            historyRepository.recordFlowSample(
                "ConditionalBranchFlow",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 1_520L)
            )
        }
        val blended = createService().estimateFlow(condFlow)
        assertEquals(EstimateSource.FLOW_HISTORY, blended.source)
        val blendedExp = assertNotNull(blended.expectedMs)
        assertTrue(blendedExp < 2_500L, "Whole-flow history should pull conditional estimate toward ~1520ms, got $blendedExp")
    }

    @Test
    fun testEstimateCapabilityWithRealFileInputScaling() = runBlocking {
        val sampleFile = File(tempDir, "payload.bin").apply {
            writeBytes(ByteArray(2_000))
        }
        val cap = Capability(
            name = "compress",
            description = "Compress file",
            returnType = DataType.Primitive(PrimitiveType.STRING),
            parameters = mapOf(
                "input_file" to ParameterMetadata(
                    description = "Input file",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    required = true,
                    role = ParameterRole.INPUT_LOCATION
                ),
                "level" to ParameterMetadata(
                    description = "Compression level",
                    type = DataType.Primitive(PrimitiveType.INT),
                    required = false,
                    defaultValue = JsonPrimitive(5)
                )
            )
        )
        val params = mapOf<String, JsonElement>(
            "input_file" to JsonPrimitive(sampleFile.absolutePath),
            "level" to JsonPrimitive(5)
        )
        val fp = OptionFingerprintBuilder.buildForCapability(cap, params)

        listOf(500L, 1_000L, 1_500L, 2_500L, 3_000L, 4_000L).forEachIndexed { idx, bytes ->
            historyRepository.recordCapabilitySample(
                "org.test.compress",
                "compress",
                TimingSample(
                    timestampEpochMs = 1_000L + idx,
                    durationMs = 100L + bytes,
                    inputBytesTotal = bytes,
                    optionFingerprint = fp
                )
            )
        }

        val est = createService().estimateCapability(
            pluginId = "org.test.compress",
            capability = cap,
            parameters = params
        )
        assertEquals(EstimateSource.EXACT_REGRESSION, est.source)
        assertEquals(2_000L, est.inputBytesTotal)
        val expected = assertNotNull(est.expectedMs)
        assertTrue(abs(expected - 2_100L) <= 50L, "Expected 100 + 2000 = 2100ms, got $expected")
    }

    @Test
    fun testForLoopNegativeStepZeroStepCommaEnumAndReferencedSubflow() = runBlocking {
        // 1. Negative step: 10 downTo 1 step 2 -> 5 iterations * 200ms = 1000ms
        val negStepFlow = Flow(
            name = "NegStepFor",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "for",
                    inputs = listOf(
                        InputPort("start", "start", DataType.Primitive(PrimitiveType.INT), value = 10),
                        InputPort("end", "end", DataType.Primitive(PrimitiveType.INT), value = 0),
                        InputPort("step", "step", DataType.Primitive(PrimitiveType.INT), value = -2)
                    ),
                    outputs = listOf(OutputPort("item", "item", DataType.Primitive(PrimitiveType.INT)))
                ),
                systemNode(
                    id = 2L,
                    action = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 200))
                )
            ),
            connections = listOf(Connection(1L, "item", 2L, "input_data"))
        )
        assertEquals(1_000L, createService().estimateFlow(negStepFlow).expectedMs)

        // 2. Zero step -> 0 iterations = 0ms
        val zeroStepFlow = negStepFlow.copy(
            name = "ZeroStepFor",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "for",
                    inputs = listOf(
                        InputPort("start", "start", DataType.Primitive(PrimitiveType.INT), value = 0),
                        InputPort("end", "end", DataType.Primitive(PrimitiveType.INT), value = 10),
                        InputPort("step", "step", DataType.Primitive(PrimitiveType.INT), value = 0)
                    ),
                    outputs = listOf(OutputPort("item", "item", DataType.Primitive(PrimitiveType.INT)))
                ),
                negStepFlow.nodes[1]
            )
        )
        assertEquals(0L, createService().estimateFlow(zeroStepFlow).expectedMs)

        // 3. Comma-separated enum literal ("a, b, c" -> 3 * 150ms = 450ms)
        val commaEnumFlow = Flow(
            name = "CommaEnumFor",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "for",
                    inputs = listOf(
                        InputPort("enum_name", "enum_name", DataType.Primitive(PrimitiveType.STRING), value = "a, b, c")
                    ),
                    outputs = listOf(OutputPort("item", "item", DataType.Primitive(PrimitiveType.STRING)))
                ),
                systemNode(
                    id = 2L,
                    action = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 150))
                )
            ),
            connections = listOf(Connection(1L, "item", 2L, "input_data"))
        )
        assertEquals(450L, createService().estimateFlow(commaEnumFlow).expectedMs)

        // 4. Referenced subflow_name with static range (3 iterations * 600ms subflow = 1800ms)
        val childSubflow = Flow(
            name = "LoopChildSubflow",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 600))
                )
            )
        )
        val subflowFor = Flow(
            name = "SubflowNameFor",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "for",
                    inputs = listOf(
                        InputPort("subflow_name", "subflow_name", DataType.Primitive(PrimitiveType.STRING), value = "LoopChildSubflow"),
                        InputPort("start", "start", DataType.Primitive(PrimitiveType.INT), value = 0),
                        InputPort("end", "end", DataType.Primitive(PrimitiveType.INT), value = 3),
                        InputPort("step", "step", DataType.Primitive(PrimitiveType.INT), value = 1)
                    )
                )
            )
        )
        val subEst = createService(flowResolver = { if (it == "LoopChildSubflow") childSubflow else null })
            .estimateFlow(subflowFor)
        assertEquals(1_800L, subEst.expectedMs)
    }

    @Test
    fun testTheilSenRegressionNegativeInterceptRefitsThroughOriginWithoutUpwardBias() {
        val service = createService()
        // Data following y = -900 + 1.0 * x -> raw intercept is negative (-900);
        // clamping a = 0 must refit slope through origin (median(y/x) = 0.70) instead of biasing upward by +900ms.
        val points = listOf(
            1_000.0 to 100.0,
            2_000.0 to 1_100.0,
            3_000.0 to 2_100.0,
            4_000.0 to 3_100.0,
            5_000.0 to 4_100.0
        )
        val fit = assertNotNull(service.fitTheilSenLinearRegression(points, xQuery = 3_000.0))
        assertEquals(0.0, fit.intercept)
        assertTrue(abs(fit.slope - 0.70) <= 0.01, "Expected refit origin slope ~0.70, got ${fit.slope}")
        assertTrue(abs(fit.predictedMs - 2_100.0) <= 50.0, "Expected unbiased prediction ~2100ms, got ${fit.predictedMs}")
        assertTrue(fit.r2 >= 0.85, "Expected high R^2 after origin refit, got ${fit.r2}")
    }

    @Test
    fun testTheilSenRegressionN5WithSingleOutlierStillFitsLinearModel() {
        val service = createService()
        // 4 clean points on t = 100 + 2 * x + 1 massive outlier (total N = 5)
        val samples = listOf(
            100L to 300L,
            200L to 500L,
            300L to 700L,
            400L to 900L,
            250L to 100_000L
        )
        samples.forEachIndexed { idx, (bytes, ms) ->
            historyRepository.recordCapabilitySample(
                "org.test",
                "n5_outlier_cap",
                TimingSample(
                    timestampEpochMs = 1_000L + idx * 100L,
                    durationMs = ms,
                    inputBytesTotal = bytes,
                    optionFingerprint = "fpN5"
                )
            )
        }

        val est = service.estimateCapabilityFromKey(
            pluginId = "org.test",
            capabilityName = "n5_outlier_cap",
            optionFingerprint = "fpN5",
            inputSize = InputSizeSummary(inputBytesTotal = 500L)
        )
        assertEquals(EstimateSource.EXACT_REGRESSION, est.source)
        val expected = assertNotNull(est.expectedMs)
        assertTrue(abs(expected - 1_100L) <= 100L, "Expected ~1100ms despite 1 outlier in N=5, got $expected")
    }

    @Test
    fun testTheilSenRegressionAtMax500SamplesCapIsFastAndAccurate() {
        settingsRepository.updateSettings {
            it.copy(jobs = it.jobs.copy(maxTimeEstimationSamplesPerTarget = 500))
        }
        val service = createService()
        repeat(500) { idx ->
            val bytes = (idx + 1) * 100L
            val isOutlier = idx % 25 == 0
            val duration = if (isOutlier) 500_000L else (200L + 3L * bytes)
            historyRepository.recordCapabilitySample(
                "org.test",
                "cap_500",
                TimingSample(
                    timestampEpochMs = 1_000L + idx,
                    durationMs = duration,
                    inputBytesTotal = bytes,
                    optionFingerprint = "fp500"
                )
            )
        }

        var est = service.estimateCapabilityFromKey(
            pluginId = "org.test",
            capabilityName = "cap_500",
            optionFingerprint = "fp500",
            inputSize = InputSizeSummary(inputBytesTotal = 10_000L)
        )
        val elapsedMs = measureTimeMillis {
            est = service.estimateCapabilityFromKey(
                pluginId = "org.test",
                capabilityName = "cap_500",
                optionFingerprint = "fp500",
                inputSize = InputSizeSummary(inputBytesTotal = 10_000L)
            )
        }

        assertEquals(EstimateSource.EXACT_REGRESSION, est.source)
        assertEquals(EstimateConfidence.HIGH, est.confidence)
        val expected = assertNotNull(est.expectedMs)
        assertTrue(abs(expected - 30_200L) <= 300L, "Expected ~30200ms at 10000 bytes, got $expected")
        assertTrue(elapsedMs < 500L, "500-sample regression should finish well under 500ms, took ${elapsedMs}ms")
    }

    @Test
    fun testDynamicWiredCapabilityOptionFallsBackToTargetBucketInsteadOfDefaultValue() = runBlocking {
        val consumerCap = Capability(
            name = "encode",
            description = "Encode",
            returnType = DataType.Primitive(PrimitiveType.STRING),
            parameters = mapOf(
                "quality" to ParameterMetadata(
                    description = "Quality preset",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    required = false,
                    defaultValue = JsonPrimitive("low")
                )
            )
        )
        val fpLow = OptionFingerprintBuilder.buildForCapability(consumerCap, mapOf("quality" to JsonPrimitive("low")))
        val fpHigh = OptionFingerprintBuilder.buildForCapability(consumerCap, mapOf("quality" to JsonPrimitive("high")))

        // 10 tight samples for quality=low (1000ms) and 10 tight samples for quality=high (5000ms)
        repeat(10) { idx ->
            historyRepository.recordCapabilitySample(
                "org.test.plugin",
                "encode",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 1_000L, optionFingerprint = fpLow)
            )
            historyRepository.recordCapabilitySample(
                "org.test.plugin",
                "encode",
                TimingSample(timestampEpochMs = 2_000L + idx, durationMs = 5_000L, optionFingerprint = fpHigh)
            )
        }
        repeat(6) { idx ->
            historyRepository.recordCapabilitySample(
                "org.test.plugin",
                "pickQuality",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 100L)
            )
        }

        val consumerNode = Node.CapabilityNode(
            id = 2L,
            position = Offset.Zero,
            pluginInfo = pluginInfo(),
            capability = consumerCap,
            inputs = listOf(InputPort("quality", "quality", DataType.Primitive(PrimitiveType.STRING))),
            outputs = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.STRING)))
        )
        val flow = Flow(
            name = "DynamicOptionFlow",
            nodes = listOf(
                simpleCapabilityNode(id = 1L, capName = "pickQuality"),
                consumerNode
            ),
            connections = listOf(Connection(1L, "result", 2L, "quality"))
        )

        val est = createService().estimateFlow(flow)
        val encodeNodeEst = assertNotNull(est.nodeEstimates.find { it.nodeId == 2L })
        assertEquals(
            EstimateSource.TARGET_MEDIAN,
            encodeNodeEst.source,
            "Dynamic option parameter must fall back to target-wide TARGET_MEDIAN, not defaultValue EXACT_MEDIAN"
        )
        assertTrue(
            encodeNodeEst.confidence != EstimateConfidence.HIGH,
            "Dynamic option fallback must cap confidence <= MEDIUM, got ${encodeNodeEst.confidence}"
        )
    }

    @Test
    fun testStaticRangeOverflowResilienceAndDeepNestedLoopSaturation() = runBlocking {
        // Extreme step = Int.MIN_VALUE must never overflow Int negation
        val extremeRangeFlow = Flow(
            name = "ExtremeRangeFor",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "for",
                    inputs = listOf(
                        InputPort("start", "start", DataType.Primitive(PrimitiveType.INT), value = Int.MAX_VALUE),
                        InputPort("end", "end", DataType.Primitive(PrimitiveType.INT), value = Int.MIN_VALUE),
                        InputPort("step", "step", DataType.Primitive(PrimitiveType.INT), value = Int.MIN_VALUE)
                    ),
                    outputs = listOf(OutputPort("item", "item", DataType.Primitive(PrimitiveType.INT)))
                ),
                systemNode(
                    id = 2L,
                    action = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 100))
                )
            ),
            connections = listOf(Connection(1L, "item", 2L, "input_data"))
        )
        val extremeEst = createService().estimateFlow(extremeRangeFlow)
        // (Int.MAX_VALUE - Int.MIN_VALUE - 1) / 2^31 + 1 = (2^32 - 2) / 2^31 + 1 = 2 iterations -> 200ms
        assertEquals(200L, extremeEst.expectedMs)

        // Deeply nested huge static loops saturate cleanly at Long.MAX_VALUE instead of wrapping negative
        val hugeLoopFlow = Flow(
            name = "HugeLoopSaturation",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "for",
                    inputs = listOf(
                        InputPort("start", "start", DataType.Primitive(PrimitiveType.INT), value = 0),
                        InputPort("end", "end", DataType.Primitive(PrimitiveType.INT), value = 1_000_000),
                        InputPort("step", "step", DataType.Primitive(PrimitiveType.INT), value = 1)
                    ),
                    outputs = listOf(OutputPort("item", "item", DataType.Primitive(PrimitiveType.INT)))
                ),
                systemNode(
                    id = 2L,
                    action = "for",
                    inputs = listOf(
                        InputPort("start", "start", DataType.Primitive(PrimitiveType.INT), value = 0),
                        InputPort("end", "end", DataType.Primitive(PrimitiveType.INT), value = 1_000_000),
                        InputPort("step", "step", DataType.Primitive(PrimitiveType.INT), value = 1)
                    ),
                    outputs = listOf(OutputPort("item", "item", DataType.Primitive(PrimitiveType.INT)))
                ),
                systemNode(
                    id = 3L,
                    action = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 10_000_000))
                )
            ),
            connections = listOf(
                Connection(1L, "item", 2L, "input_data"),
                Connection(2L, "item", 3L, "input_data")
            )
        )
        val hugeEst = createService().estimateFlow(hugeLoopFlow)
        assertEquals(Long.MAX_VALUE, hugeEst.expectedMs)
        assertTrue((hugeEst.lowerBoundMs ?: -1L) >= 0L)
        assertTrue((hugeEst.upperBoundMs ?: -1L) >= 0L)
    }

    @Test
    fun testPartialHistoryFlowAddsWarningAndDeterministicFlowIgnoresStaleHistory() = runBlocking {
        val partialFlow = Flow(
            name = "PartialHistoryFlow",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 1_000))
                ),
                simpleCapabilityNode(id = 2L, capName = "neverSeenCap")
            ),
            connections = listOf(Connection(1L, "output_data", 2L, "in"))
        )
        val partialEst = createService().estimateFlow(partialFlow)
        assertEquals(EstimateConfidence.LOW, partialEst.confidence)
        assertTrue(partialEst.warnings.any { it.contains("lack timing history", ignoreCase = true) })

        // Purely deterministic delay flow ignores stale whole-flow history from before an edit
        repeat(6) { idx ->
            historyRepository.recordFlowSample(
                "DeterministicDelayFlow",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 9_000L)
            )
        }
        val detFlow = Flow(
            name = "DeterministicDelayFlow",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 2_000))
                )
            )
        )
        val detEst = createService().estimateFlow(detFlow)
        assertEquals(2_000L, detEst.expectedMs)
        assertEquals(EstimateSource.DETERMINISTIC, detEst.source)
        assertEquals(EstimateConfidence.HIGH, detEst.confidence)
    }

    @Test
    fun testNestedControllersAndSubflowForInsideConditionalArePreservedInFlowEtaPlan() = runBlocking {
        val childSubflow = Flow(
            name = "InnerChild",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 200))
                )
            )
        )
        // Outer conditional (1):
        //   if_true  -> For(subflow_name="InnerChild", 3*200=600) (2) -> TrailingDelay(400) (3)  [Total true = 1000]
        //   if_false -> InnerConditional (4):
        //                  if_true  -> Delay(1000) (5)
        //                  if_false -> Delay(3000) (6)  [Midpoint false = 2000]
        // Overall midpoint = (1000 + 2000) / 2 = 1500, bounds = [1000, 3000]!
        val nestedFlow = Flow(
            name = "NestedControlFlow",
            nodes = listOf(
                systemNode(
                    id = 1L,
                    action = "conditional",
                    outputs = listOf(
                        OutputPort("if_true", "if_true", DataType.Primitive(PrimitiveType.ANY)),
                        OutputPort("if_false", "if_false", DataType.Primitive(PrimitiveType.ANY))
                    )
                ),
                systemNode(
                    id = 2L,
                    action = "for",
                    inputs = listOf(
                        InputPort("subflow_name", "subflow_name", DataType.Primitive(PrimitiveType.STRING), value = "InnerChild"),
                        InputPort("start", "start", DataType.Primitive(PrimitiveType.INT), value = 0),
                        InputPort("end", "end", DataType.Primitive(PrimitiveType.INT), value = 3),
                        InputPort("step", "step", DataType.Primitive(PrimitiveType.INT), value = 1)
                    ),
                    outputs = listOf(OutputPort("next", "next", DataType.Primitive(PrimitiveType.ANY)))
                ),
                systemNode(
                    id = 3L,
                    action = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 400))
                ),
                systemNode(
                    id = 4L,
                    action = "conditional",
                    outputs = listOf(
                        OutputPort("if_true", "if_true", DataType.Primitive(PrimitiveType.ANY)),
                        OutputPort("if_false", "if_false", DataType.Primitive(PrimitiveType.ANY))
                    )
                ),
                systemNode(
                    id = 5L,
                    action = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 1_000))
                ),
                systemNode(
                    id = 6L,
                    action = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 3_000))
                )
            ),
            connections = listOf(
                Connection(1L, "if_true", 2L, "input_data"),
                Connection(2L, "next", 3L, "input_data"),
                Connection(1L, "if_false", 4L, "input_data"),
                Connection(4L, "if_true", 5L, "input_data"),
                Connection(4L, "if_false", 6L, "input_data")
            )
        )

        val plan = assertNotNull(
            createService(flowResolver = { if (it == "InnerChild") childSubflow else null })
                .analyzeFlowForLiveEta(nestedFlow)
        )
        // True branch must include BOTH subflow-for (600) AND trailing delay (400) = 1000!
        assertEquals(1_500L, plan.overallEstimate.expectedMs)
        assertEquals(1_000L, plan.overallEstimate.lowerBoundMs)
        assertEquals(3_000L, plan.overallEstimate.upperBoundMs)
        // Inner conditional (4) MUST be registered in plan for live runtime pruning!
        assertTrue(4L in plan.conditionalBranchesByNode)
        assertEquals(setOf(5L), plan.conditionalBranchesByNode[4L]?.trueOnlyNodes)
        assertEquals(setOf(6L), plan.conditionalBranchesByNode[4L]?.falseOnlyNodes)
        assertEquals(setOf(5L, 6L), plan.ownedSubgraphByController[4L])
        // Subflow-based for loop (2) MUST NOT swallow trailing node (3)!
        assertFalse(2L in plan.ownedSubgraphByController)
    }
}
