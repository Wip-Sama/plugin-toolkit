package org.wip.plugintoolkit.features.job.logic

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.PluginContext
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginRequest
import org.wip.plugintoolkit.api.PluginResponse
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.ProgressData
import org.wip.plugintoolkit.api.ProgressDisplayMode
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.core.PortableSystemConfig
import org.wip.plugintoolkit.core.utils.DefaultSemanticRegistry
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.InputPort
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.EstimateSource
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.model.NodeTimeEstimate
import org.wip.plugintoolkit.features.job.model.TimeEstimate
import org.wip.plugintoolkit.features.job.model.TimingSample
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import org.wip.plugintoolkit.features.settings.logic.JvmSettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class LiveEtaCalculatorAndIntegrationTest {

    private lateinit var tempDir: File
    private lateinit var testScope: CoroutineScope

    private val flowJson = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("live_eta_test").toFile()
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @AfterTest
    fun tearDown() {
        runBlocking { testScope.cancel() }
        PluginLoader.unloadAll()
        unmockkAll()
        tempDir.deleteRecursively()
    }

    @Test
    fun testBlendedEtaSmoothnessAndMonotonicityOnMatchingAndDivergingPace() {
        val priorMs = 10_000L
        val steps = listOf(0.01f, 0.05f, 0.1f, 0.25f, 0.5f, 0.75f, 0.9f, 1.0f)
        var previousRemaining = priorMs + 1L

        // Exact matching pace: t = p * T_prior => T_rem == (1 - p) * T_prior, strictly decreasing!
        for (p in steps) {
            val elapsed = (p * priorMs).toLong()
            val eta = assertNotNull(
                LiveEtaCalculator.computeSingleStepEta(
                    priorTotalMs = priorMs,
                    priorConfidence = EstimateConfidence.HIGH,
                    activeElapsedMs = elapsed,
                    progress = p
                )
            )
            val expectedExact = ((1.0 - p) * priorMs).toLong()
            assertTrue(
                abs(eta.estimatedRemainingMs - expectedExact) <= 2L,
                "At p=$p matching prior pace, expected ~$expectedExact ms, got ${eta.estimatedRemainingMs}"
            )
            assertTrue(
                eta.estimatedRemainingMs <= previousRemaining,
                "ETA must decrease monotonically: prev=$previousRemaining, cur=${eta.estimatedRemainingMs} at p=$p"
            )
            previousRemaining = eta.estimatedRemainingMs
        }
        assertEquals(0L, previousRemaining)

        // Slower-than-prior pace at p=0.5, elapsed=8000ms (prior=10_000ms):
        // (1 - 0.25) * max(0, 10000 - 8000) + 0.25 * (8000 * 0.5 / 0.5) = 1500 + 2000 = 3500ms
        val slower = assertNotNull(
            LiveEtaCalculator.computeSingleStepEta(
                priorTotalMs = 10_000L,
                priorConfidence = EstimateConfidence.MEDIUM,
                activeElapsedMs = 8_000L,
                progress = 0.5f
            )
        )
        assertEquals(3_500L, slower.estimatedRemainingMs)
        assertEquals(11_500L, slower.estimatedTotalMs)

        // Near-zero p=0.0001 with large elapsed: must stay finite and dominated by prior, zero blowup
        val nearZero = assertNotNull(
            LiveEtaCalculator.computeSingleStepEta(
                priorTotalMs = 10_000L,
                priorConfidence = EstimateConfidence.MEDIUM,
                activeElapsedMs = 1_000L,
                progress = 0.0001f
            )
        )
        assertTrue(abs(nearZero.estimatedRemainingMs - 9_000L) <= 5L)

        // Indeterminate progress with prior uses max(0, prior - elapsed); without prior returns null
        val indetWithPrior = assertNotNull(
            LiveEtaCalculator.computeSingleStepEta(
                priorTotalMs = 10_000L,
                priorConfidence = EstimateConfidence.MEDIUM,
                activeElapsedMs = 4_000L,
                progress = null
            )
        )
        assertEquals(6_000L, indetWithPrior.estimatedRemainingMs)
        assertNull(
            LiveEtaCalculator.computeSingleStepEta(
                priorTotalMs = null,
                activeElapsedMs = 4_000L,
                progress = null
            )
        )
    }

    @Test
    fun testColdStartVelocityEtaGatesOnProgressAndElapsedAndAppliesEmaSmoothing() {
        // Below 0.05 progress (even with plenty of elapsed time) -> null
        assertNull(
            LiveEtaCalculator.computeSingleStepEta(
                priorTotalMs = null,
                activeElapsedMs = 3_000L,
                progress = 0.04f
            )
        )
        // Below 500ms elapsed (even with 50% progress) -> null
        assertNull(
            LiveEtaCalculator.computeSingleStepEta(
                priorTotalMs = null,
                activeElapsedMs = 499L,
                progress = 0.50f
            )
        )

        // Meets thresholds: p = 0.10, elapsed = 1000ms => raw velocity rem = 1000 * 0.9 / 0.1 = 9000ms
        val first = assertNotNull(
            LiveEtaCalculator.computeSingleStepEta(
                priorTotalMs = null,
                activeElapsedMs = 1_000L,
                progress = 0.10f
            )
        )
        assertEquals(9_000L, first.estimatedRemainingMs)
        assertEquals(10_000L, first.estimatedTotalMs)
        assertEquals(EstimateConfidence.LOW, first.confidence)

        // Second sample with sudden slowdown: p = 0.20, elapsed = 4000ms => raw rem = 16_000ms
        // EMA(alpha=0.35): 0.35 * 16000 + 0.65 * 9000 = 5600 + 5850 = 11450ms
        val smoothed = assertNotNull(
            LiveEtaCalculator.computeSingleStepEta(
                priorTotalMs = null,
                activeElapsedMs = 4_000L,
                progress = 0.20f,
                previousSmoothedRemainingMs = first.estimatedRemainingMs
            )
        )
        assertEquals(11_450L, smoothed.estimatedRemainingMs)
    }

    @Test
    fun testFlowLiveEtaTrackerSumsActiveBlendedPlusRemainingNodesNotNaiveElapsedOverProgress() {
        // 3 unequal sequential nodes: Node 1 (1s) -> Node 2 (10s) -> Node 3 (2s)
        val n1 = NodeTimeEstimate(1L, "Fast", "capability", 1_000L, 900L, 1_100L, EstimateConfidence.HIGH, EstimateSource.EXACT_MEDIAN)
        val n2 = NodeTimeEstimate(2L, "Heavy", "capability", 10_000L, 9_000L, 11_000L, EstimateConfidence.HIGH, EstimateSource.EXACT_MEDIAN)
        val n3 = NodeTimeEstimate(3L, "Delay", "system:delay", 2_000L, 2_000L, 2_000L, EstimateConfidence.HIGH, EstimateSource.DETERMINISTIC)

        val plan = TimeEstimationService.FlowEtaPlan(
            overallEstimate = TimeEstimate(
                expectedMs = 13_000L,
                lowerBoundMs = 11_900L,
                upperBoundMs = 14_100L,
                confidence = EstimateConfidence.HIGH,
                source = EstimateSource.FLOW_COMPOSITE,
                nodeEstimates = listOf(n1, n2, n3)
            ),
            executionOrder = listOf(1L, 2L, 3L),
            topLevelNodeEstimates = mapOf(1L to n1, 2L to n2, 3L to n3),
            allIndividualNodeEstimates = mapOf(1L to n1, 2L to n2, 3L to n3),
            ownedSubgraphByController = emptyMap(),
            conditionalBranchesByNode = emptyMap()
        )
        val tracker = FlowLiveEtaTracker(plan)

        val initial = assertNotNull(tracker.initialize(emptySet(), emptySet(), 0L))
        assertEquals(13_000L, initial.estimatedRemainingMs)

        // Start Node 1 (Fast, 1s), progress 0.5 at t=500ms:
        // Active remaining = 500ms + Remaining nodes (10s + 2s = 12s) = 12_500ms
        // (Naive elapsed / mainProgress would give 500 * (1 - 0.167) / 0.167 = 2_500ms!)
        tracker.onNodeStarted(1L, currentJobActiveElapsedMs = 0L)
        val midN1 = assertNotNull(tracker.computeCurrentEta(activeNodeProgress = 0.5f, currentJobActiveElapsedMs = 500L))
        assertEquals(12_500L, midN1.estimatedRemainingMs)
        assertEquals(13_000L, midN1.estimatedTotalMs)

        // Finish Node 1 at t=1000ms -> remaining = 12_000ms
        val afterN1 = assertNotNull(tracker.onNodeCompleted(1L, setOf(1L), currentJobActiveElapsedMs = 1_000L))
        assertEquals(12_000L, afterN1.estimatedRemainingMs)

        // Start Node 2 (Heavy, 10s) at t=1000ms; at t_job=7000ms (t_node=6000ms), p=0.5:
        // Active Node 2 blended rem = 0.75 * max(0, 10000 - 6000) + 0.25 * 6000 = 3000 + 1500 = 4500ms
        // Plus remaining Node 3 (2000ms) = 6500ms!
        tracker.onNodeStarted(2L, currentJobActiveElapsedMs = 1_000L)
        val midN2 = assertNotNull(tracker.computeCurrentEta(activeNodeProgress = 0.5f, currentJobActiveElapsedMs = 7_000L))
        assertEquals(6_500L, midN2.estimatedRemainingMs)
        assertEquals(13_500L, midN2.estimatedTotalMs)

        // Finish Node 2 at t=12_000ms -> remaining = Node 3 (2000ms)
        val afterN2 = assertNotNull(tracker.onNodeCompleted(2L, setOf(1L, 2L), currentJobActiveElapsedMs = 12_000L))
        assertEquals(2_000L, afterN2.estimatedRemainingMs)

        // Finish Node 3 at t=14_000ms -> remaining = 0ms
        val afterN3 = assertNotNull(tracker.onNodeCompleted(3L, setOf(1L, 2L, 3L), currentJobActiveElapsedMs = 14_000L))
        assertEquals(0L, afterN3.estimatedRemainingMs)
        assertEquals(14_000L, afterN3.estimatedTotalMs)
    }

    @Test
    fun testFlowLiveEtaTrackerPrunesUntakenConditionalBranchAfterEvaluation() {
        val condEst = NodeTimeEstimate(1L, "Cond", "system:conditional", 3_000L, 1_000L, 5_000L, EstimateConfidence.MEDIUM, EstimateSource.FLOW_COMPOSITE)
        val trueEst = NodeTimeEstimate(2L, "TrueBranch", "system:delay", 1_000L, 1_000L, 1_000L, EstimateConfidence.HIGH, EstimateSource.DETERMINISTIC)
        val falseEst = NodeTimeEstimate(3L, "FalseBranch", "system:delay", 5_000L, 5_000L, 5_000L, EstimateConfidence.HIGH, EstimateSource.DETERMINISTIC)
        val mergeEst = NodeTimeEstimate(4L, "Merge", "system:delay", 500L, 500L, 500L, EstimateConfidence.HIGH, EstimateSource.DETERMINISTIC)

        val plan = TimeEstimationService.FlowEtaPlan(
            overallEstimate = TimeEstimate(3_500L, 1_500L, 5_500L, EstimateConfidence.MEDIUM, EstimateSource.FLOW_COMPOSITE),
            executionOrder = listOf(1L, 2L, 3L, 4L),
            topLevelNodeEstimates = mapOf(1L to condEst, 4L to mergeEst),
            allIndividualNodeEstimates = mapOf(1L to condEst, 2L to trueEst, 3L to falseEst, 4L to mergeEst),
            ownedSubgraphByController = mapOf(1L to setOf(2L, 3L)),
            conditionalBranchesByNode = mapOf(1L to TimeEstimationService.ConditionalBranchInfo(setOf(2L), setOf(3L)))
        )

        val tracker = FlowLiveEtaTracker(plan)
        val beforeCond = assertNotNull(tracker.initialize(emptySet(), emptySet(), 0L))
        assertEquals(3_500L, beforeCond.estimatedRemainingMs)

        // Conditional picks true branch -> remaining drops immediately to TrueBranch(1000) + Merge(500) = 1500ms
        tracker.onConditionalEvaluated(1L, tookTrueBranch = true)
        val afterCond = assertNotNull(tracker.onNodeCompleted(1L, setOf(1L), currentJobActiveElapsedMs = 10L))
        assertEquals(1_500L, afterCond.estimatedRemainingMs)

        // Resume scenario: conditional already executed and activeNodes contains node 3 (false branch)
        val resumedTracker = FlowLiveEtaTracker(plan)
        val resumedEta = assertNotNull(resumedTracker.initialize(alreadyExecutedNodeIds = setOf(1L), activeNodeIds = setOf(3L), currentJobActiveElapsedMs = 20L))
        assertEquals(5_500L, resumedEta.estimatedRemainingMs)
    }

    @Test
    fun testJobManagerFreezesLiveEtaDuringPauseRequestedAndPausedAndResumesWithoutIdleDrift() = runBlocking {
        val fakeEpochMs = AtomicLong(1_000_000L)
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, testScope)
        val manager = JobManager.createForTest(
            scope = testScope,
            settingsRepository = settingsRepo,
            saveDebounceMs = 0L,
            clock = { Instant.fromEpochMilliseconds(fakeEpochMs.get()) }
        )
        manager.stopAll()

        val job = BackgroundJob(
            id = "cap-pause-eta",
            name = "Pausable Cap",
            type = JobType.Capability,
            pluginId = "org.test",
            capabilityName = "encode"
        )
        manager.enqueueJob(job)
        manager.waitForNextJob()

        // Register prior estimate of 10_000ms
        manager.setJobTimeEstimate(
            job.id,
            TimeEstimate(
                expectedMs = 10_000L,
                lowerBoundMs = 9_000L,
                upperBoundMs = 11_000L,
                confidence = EstimateConfidence.HIGH,
                source = EstimateSource.EXACT_MEDIAN,
                sampleCount = 12
            )
        )
        val pInit = assertNotNull(manager.jobProgress.value[job.id])
        assertEquals(10_000L, pInit.estimatedRemainingMs)
        assertEquals(10_000L, pInit.estimatedTotalMs)
        assertEquals(EstimateConfidence.HIGH, pInit.estimateConfidence)

        // Advance active time by 3_000ms, report progress 0.30 -> exact pace => remaining = 7_000ms
        fakeEpochMs.addAndGet(3_000L)
        manager.updateJobProgress(job.id, 0.30f)
        val pRunning = assertNotNull(manager.jobProgress.value[job.id])
        assertEquals(7_000L, pRunning.estimatedRemainingMs)
        assertEquals(10_000L, pRunning.estimatedTotalMs)

        // Transition to PauseRequested -> ETA must freeze immediately
        manager.pauseJob(job.id)
        assertEquals(JobStatus.PauseRequested, manager.jobs.value.find { it.id == job.id }?.status)

        // Advance wall clock by 60 seconds while PauseRequested; refresh & progress update must NOT tick ETA down!
        fakeEpochMs.addAndGet(60_000L)
        manager.refreshLiveEta(job.id)
        manager.updateJobProgress(job.id, 0.30f)
        val pPauseReq = assertNotNull(manager.jobProgress.value[job.id])
        assertEquals(7_000L, pPauseReq.estimatedRemainingMs)
        assertEquals(10_000L, pPauseReq.estimatedTotalMs)

        // Transition to Paused (note: keep active segment accurate by resetting wall clock before tryPauseJob so segment was 3s)
        fakeEpochMs.addAndGet(-60_000L)
        assertTrue(manager.tryPauseJob(job.id, JsonPrimitive("ckpt-30")))
        assertEquals(JobStatus.Paused, manager.jobs.value.find { it.id == job.id }?.status)

        // Idle for 2 full minutes while Paused -> ETA remains frozen at 7_000ms
        fakeEpochMs.addAndGet(120_000L)
        manager.refreshLiveEta(job.id)
        val pPaused = assertNotNull(manager.jobProgress.value[job.id])
        assertEquals(7_000L, pPaused.estimatedRemainingMs)
        assertEquals(10_000L, pPaused.estimatedTotalMs)

        // Resume -> claim -> advance 2_000ms active work -> total active elapsed is 3s + 2s = 5s (NOT 125s!)
        manager.resumeJob(job.id)
        manager.waitForNextJob()
        fakeEpochMs.addAndGet(2_000L)
        manager.updateJobProgress(job.id, 0.50f)
        val pResumed = assertNotNull(manager.jobProgress.value[job.id])
        assertEquals(5_000L, pResumed.estimatedRemainingMs)
        assertEquals(10_000L, pResumed.estimatedTotalMs)

        // Complete job -> remaining = 0ms, estimatedTotal = activeDurationMs
        fakeEpochMs.addAndGet(5_000L)
        assertTrue(manager.tryCompleteJob(job.id, "ok"))
        val pDone = assertNotNull(manager.jobProgress.value[job.id])
        assertEquals(0L, pDone.estimatedRemainingMs)
        assertEquals(10_000L, pDone.estimatedTotalMs)
        assertEquals(EstimateConfidence.HIGH, pDone.estimateConfidence)
    }

    @Test
    fun testJobManagerOmitsEtaWhenTimeEstimationSettingDisabled() = runBlocking {
        val fakeEpochMs = AtomicLong(1_000_000L)
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, testScope)
        settingsRepo.updateSettings { it.copy(jobs = it.jobs.copy(enableTimeEstimation = false)) }

        val manager = JobManager.createForTest(
            scope = testScope,
            settingsRepository = settingsRepo,
            saveDebounceMs = 0L,
            clock = { Instant.fromEpochMilliseconds(fakeEpochMs.get()) }
        )
        manager.stopAll()

        val job = BackgroundJob(
            id = "cap-disabled-eta",
            name = "Disabled ETA Cap",
            type = JobType.Capability,
            pluginId = "org.test",
            capabilityName = "op"
        )
        manager.enqueueJob(job)
        manager.waitForNextJob()
        manager.setJobTimeEstimate(
            job.id,
            TimeEstimate(expectedMs = 5_000L, lowerBoundMs = 4_000L, upperBoundMs = 6_000L, confidence = EstimateConfidence.HIGH, source = EstimateSource.EXACT_MEDIAN)
        )
        fakeEpochMs.addAndGet(2_500L)
        manager.updateJobProgress(job.id, 0.50f)

        val progress = assertNotNull(manager.jobProgress.value[job.id])
        assertNull(progress.estimatedRemainingMs)
        assertNull(progress.estimatedTotalMs)
        assertNull(progress.estimateConfidence)
    }

    @Test
    fun testFlowEnginePublishesLiveRemainingNodesEtaIntoJobProgress() = runBlocking {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, testScope)
        val historyRepo = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = testScope,
            saveDebounceMs = 0L
        )
        historyRepo.awaitLoaded()

        // Seed history: capFast (~1000ms), capHeavy (~8000ms)
        repeat(6) { idx ->
            historyRepo.recordCapabilitySample(
                "org.test.eta",
                "capFast",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 1_000L)
            )
            historyRepo.recordCapabilitySample(
                "org.test.eta",
                "capHeavy",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 8_000L)
            )
        }

        val capFast = Capability(
            name = "capFast",
            description = "Fast step",
            returnType = DataType.Primitive(PrimitiveType.STRING)
        )
        val capHeavy = Capability(
            name = "capHeavy",
            description = "Heavy step",
            returnType = DataType.Primitive(PrimitiveType.STRING)
        )
        val pluginInfo = PluginInfo(
            id = "org.test.eta",
            name = "ETA Test Plugin",
            version = "1.0.0",
            description = "Test"
        )
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = pluginInfo,
            requirements = Requirements(64, 10),
            capabilities = listOf(capFast, capHeavy)
        )

        val midHeavyObserved = CompletableDeferred<Long>()
        val releaseHeavy = CompletableDeferred<Unit>()
        val activeFlowJobId = "flow-live-eta-1"
        lateinit var manager: JobManager

        val processor = object : DataProcessor {
            override suspend fun process(request: PluginRequest, context: PluginContext): ExecutionResult {
                when (request.method) {
                    "capFast" -> {
                        manager.updateCapabilityProgress(activeFlowJobId, "capFast", ProgressData.percentage(0.5f))
                        delay(30L)
                    }
                    "capHeavy" -> {
                        manager.updateCapabilityProgress(activeFlowJobId, "capHeavy", ProgressData.percentage(0.5f))
                        delay(50L)
                        releaseHeavy.await()
                    }
                }
                return ExecutionResult.Success(PluginResponse(JsonPrimitive("ok")))
            }
        }

        val pluginEntry = mockk<PluginEntry>(relaxed = true)
        every { pluginEntry.getManifest() } returns Result.success(manifest)
        every { pluginEntry.getProcessor() } returns Result.success(processor)

        mockkObject(PluginLoader)
        every { PluginLoader.getPluginById("org.test.eta") } returns pluginEntry
        every { PluginLoader.getPlugins() } returns listOf(pluginEntry)

        val pluginManager = mockk<PluginManager>(relaxed = true)
        every { pluginManager.pluginLocksState } returns MutableStateFlow(emptyMap())
        coEvery { pluginManager.loadPluginSettings(any()) } returns PluginSettingsStore()

        val timeEstimationService = TimeEstimationService(
            timingHistoryRepository = historyRepo,
            settingsRepository = settingsRepo,
            semanticRegistry = DefaultSemanticRegistry(),
            pluginManagerProvider = { pluginManager }
        )

        manager = JobManager.createForTest(
            scope = testScope,
            settingsRepository = settingsRepo,
            saveDebounceMs = 0L,
            workerDependencies = JobWorkerDependencies(
                settingsRepository = settingsRepo,
                settingsPersistence = persistence,
                timingHistoryRepository = historyRepo,
                timeEstimationService = timeEstimationService,
                pluginManagerProvider = { pluginManager }
            )
        )
        manager.stopAll()

        every {
            pluginManager.createPluginContext(
                any(), any(), any(), any(), any(), any()
            )
        } answers {
            val ctx = mockk<PluginContext>(relaxed = true)
            every { ctx.getActiveProcessWatchers() } returns emptyList()
            ctx
        }

        val flow = Flow(
            name = "LiveEtaTestFlow",
            nodes = listOf(
                Node.CapabilityNode(
                    id = 1L,
                    position = Offset.Zero,
                    pluginInfo = pluginInfo,
                    capability = capFast,
                    inputs = emptyList(),
                    outputs = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.STRING)))
                ),
                Node.CapabilityNode(
                    id = 2L,
                    position = Offset.Zero,
                    pluginInfo = pluginInfo,
                    capability = capHeavy,
                    inputs = emptyList(),
                    outputs = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.STRING)))
                ),
                Node.SystemNode(
                    id = 3L,
                    position = Offset.Zero,
                    title = "TailDelay",
                    systemAction = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 120)),
                    outputs = emptyList()
                )
            ),
            connections = listOf(
                Connection(1L, "result", 2L, "in"),
                Connection(2L, "result", 3L, "input_data")
            )
        )

        val flowsDir = File(persistence.getSettingsDir(), "flows").apply { mkdirs() }
        val flowFile = File(flowsDir, "LiveEtaTestFlow.json")
        Files.writeString(flowFile.toPath(), flowJson.encodeToString(Flow.serializer(), flow), StandardCharsets.UTF_8)

        val job = BackgroundJob(
            id = "flow-live-eta-1",
            name = "Live ETA Flow",
            type = JobType.Flow,
            pluginId = "system",
            capabilityName = "LiveEtaTestFlow"
        )
        manager.enqueueJob(job)
        val claimed = manager.waitForNextJob()

        val observedEtas = CopyOnWriteArrayList<Long>()
        val observer = testScope.launch {
            manager.jobProgress.collect { map ->
                val p = map[job.id] ?: return@collect
                val rem = p.estimatedRemainingMs
                if (rem != null) {
                    observedEtas.add(rem)
                    if (p.mainProgress >= 0.45f && p.mainProgress < 0.9f && !midHeavyObserved.isCompleted) {
                        midHeavyObserved.complete(rem)
                    }
                }
            }
        }

        val engine = FlowEngine(
            manager = manager,
            executorRegistry = DefaultSystemNodeExecutorRegistry(DefaultSemanticRegistry()),
            pluginManager = pluginManager,
            lifecycleCoordinator = null,
            workerScope = testScope,
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            scratchDiskManager = manager.scratchDiskManager,
            timingHistoryRepository = historyRepo,
            timeEstimationService = timeEstimationService
        )

        val runJob = testScope.launch { engine.executeFlowJob(claimed) }

        val midHeavyRem = withTimeout(5_000L) { midHeavyObserved.await() }
        // While capHeavy (prior 8000ms) is at p=0.5 with tiny real elapsed (~50ms),
        // blended rem ≈ 0.75 * 7950 + 0.25 * 50 ≈ 5975ms, plus TailDelay(120ms) ≈ 6095ms!
        assertTrue(
            midHeavyRem in 4_000L..8_500L,
            "Expected mid-heavy flow ETA in 4000..8500ms (active blended + TailDelay), got $midHeavyRem"
        )

        releaseHeavy.complete(Unit)
        withTimeout(5_000L) { runJob.join() }
        observer.cancel()

        // Initial ETA before FastStep should have been ~9120ms (1000 + 8000 + 120)
        assertTrue(observedEtas.any { it >= 8_500L }, "Expected initial flow ETA ~9120ms in $observedEtas")
        val finalProgress = assertNotNull(manager.jobProgress.value[job.id])
        assertEquals(0L, finalProgress.estimatedRemainingMs)
        assertEquals(EstimateConfidence.HIGH, finalProgress.estimateConfidence)
    }

    @Test
    fun testJobWorkerSingleCapabilityAutomaticallyPublishesLiveBlendedEta() = runBlocking {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, testScope)
        val historyRepo = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = testScope,
            saveDebounceMs = 0L
        )
        historyRepo.awaitLoaded()

        val cap = Capability(
            name = "transcode",
            description = "Transcode media",
            returnType = DataType.Primitive(PrimitiveType.STRING)
        )
        val fp = OptionFingerprintBuilder.buildForCapability(cap, emptyMap())
        repeat(6) { idx ->
            historyRepo.recordCapabilitySample(
                "org.test.workereta",
                "transcode",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 6_000L, optionFingerprint = fp)
            )
        }

        val pluginInfo = PluginInfo("org.test.workereta", "Worker ETA Plugin", "1.0.0", "Test")
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = pluginInfo,
            requirements = Requirements(64, 10),
            capabilities = listOf(cap)
        )

        val progressFlow = MutableStateFlow(0f)
        val midEtaCaptured = CompletableDeferred<Long>()
        val releaseWorker = CompletableDeferred<Unit>()

        val processor = object : DataProcessor {
            override fun observeProgress() = progressFlow
            override suspend fun process(request: PluginRequest, context: PluginContext): ExecutionResult {
                progressFlow.value = 0.5f
                delay(40L)
                releaseWorker.await()
                return ExecutionResult.Success(PluginResponse(JsonPrimitive("done")))
            }
        }

        val pluginEntry = mockk<PluginEntry>(relaxed = true)
        every { pluginEntry.getManifest() } returns Result.success(manifest)
        every { pluginEntry.getProcessor() } returns Result.success(processor)

        mockkObject(PluginLoader)
        every { PluginLoader.getPluginById("org.test.workereta") } returns pluginEntry

        val pluginManager = mockk<PluginManager>(relaxed = true)
        coEvery { pluginManager.loadPluginSettings(any()) } returns PluginSettingsStore()
        every {
            pluginManager.createPluginContext(any(), any(), any(), any(), any(), any())
        } answers {
            val ctx = mockk<PluginContext>(relaxed = true)
            every { ctx.getActiveProcessWatchers() } returns emptyList()
            ctx
        }

        val estimationService = TimeEstimationService(
            timingHistoryRepository = historyRepo,
            settingsRepository = settingsRepo,
            semanticRegistry = DefaultSemanticRegistry(),
            pluginManagerProvider = { pluginManager }
        )

        val manager = JobManager(
            scope = testScope,
            settingsRepository = settingsRepo,
            workerDependencies = JobWorkerDependencies(
                settingsRepository = settingsRepo,
                settingsPersistence = persistence,
                timingHistoryRepository = historyRepo,
                timeEstimationService = estimationService,
                pluginManagerProvider = { pluginManager }
            )
        )

        try {
            val job = BackgroundJob(
                id = "worker-cap-eta-1",
                name = "Worker Cap ETA",
                type = JobType.Capability,
                pluginId = "org.test.workereta",
                capabilityName = "transcode"
            )
            val observer = testScope.launch {
                manager.jobProgress.collect { map ->
                    val p = map[job.id] ?: return@collect
                    val rem = p.estimatedRemainingMs
                    if (rem != null && p.mainProgress >= 0.45f && p.mainProgress < 1.0f && !midEtaCaptured.isCompleted) {
                        midEtaCaptured.complete(rem)
                    }
                }
            }

            manager.enqueueJob(job)
            val midRem = withTimeout(5_000L) { midEtaCaptured.await() }
            // Prior 6000ms at p=0.5 with ~40ms elapsed => ~0.75 * 5960 + 0.25 * 40 ≈ 4480ms
            assertTrue(midRem in 3_000L..6_000L, "Expected blended capability ETA in 3000..6000ms, got $midRem")

            releaseWorker.complete(Unit)
            withTimeout(5_000L) {
                while (manager.endedJobs.value.none { it.id == job.id }) {
                    delay(20L)
                }
            }
            observer.cancel()

            val doneProgress = assertNotNull(manager.jobProgress.value[job.id])
            assertEquals(0L, doneProgress.estimatedRemainingMs)
            assertEquals(EstimateConfidence.HIGH, doneProgress.estimateConfidence)
        } finally {
            manager.stopAll()
        }
    }

    @Test
    fun testNonFiniteProgressNeverThrowsAndTreatsAsIndeterminate() = runBlocking {
        for (badProgress in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val withPrior = assertNotNull(
                LiveEtaCalculator.computeSingleStepEta(
                    priorTotalMs = 10_000L,
                    priorConfidence = EstimateConfidence.MEDIUM,
                    activeElapsedMs = 3_000L,
                    progress = badProgress
                )
            )
            assertEquals(7_000L, withPrior.estimatedRemainingMs)
            assertNull(
                LiveEtaCalculator.computeSingleStepEta(
                    priorTotalMs = null,
                    activeElapsedMs = 3_000L,
                    progress = badProgress
                )
            )
        }

        val fakeEpochMs = AtomicLong(1_000_000L)
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, testScope)
        val manager = JobManager.createForTest(
            scope = testScope,
            settingsRepository = settingsRepo,
            saveDebounceMs = 0L,
            clock = { Instant.fromEpochMilliseconds(fakeEpochMs.get()) }
        )
        manager.stopAll()

        val job = BackgroundJob(
            id = "nan-prog-job",
            name = "NaN Cap",
            type = JobType.Capability,
            pluginId = "org.test",
            capabilityName = "op"
        )
        manager.enqueueJob(job)
        manager.waitForNextJob()
        manager.setJobTimeEstimate(
            job.id,
            TimeEstimate(10_000L, 9_000L, 11_000L, EstimateConfidence.HIGH, EstimateSource.EXACT_MEDIAN)
        )
        fakeEpochMs.addAndGet(2_000L)
        manager.updateJobProgress(job.id, Float.NaN)
        val progress = assertNotNull(manager.jobProgress.value[job.id])
        assertEquals(0f, progress.mainProgress)
        assertEquals(8_000L, progress.estimatedRemainingMs)
    }

    @Test
    fun testFlowLiveEtaTrackerNestedConditionalAndForLoopInsideConditionalNeverDoubleCounts() = runBlocking {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, testScope)
        val historyRepo = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = testScope,
            saveDebounceMs = 0L
        )
        historyRepo.awaitLoaded()
        val service = TimeEstimationService(historyRepo, settingsRepo, DefaultSemanticRegistry())

        // Outer Conditional (1):
        //   if_true  -> Inner Conditional (2):
        //                 if_true  -> Delay(1000) (3)
        //                 if_false -> Delay(5000) (4)   [midpoint = 3000]
        //   if_false -> Inline For(5 iterations) (5) -> Body Delay(400) (6)  [5 * 400 = 2000]
        // Overall midpoint = (3000 + 2000) / 2 = 2500
        val flow = Flow(
            name = "NestedLiveEtaFlow",
            nodes = listOf(
                Node.SystemNode(
                    id = 1L,
                    position = Offset.Zero,
                    title = "OuterCond",
                    systemAction = "conditional",
                    inputs = emptyList(),
                    outputs = listOf(
                        OutputPort("if_true", "if_true", DataType.Primitive(PrimitiveType.ANY)),
                        OutputPort("if_false", "if_false", DataType.Primitive(PrimitiveType.ANY))
                    )
                ),
                Node.SystemNode(
                    id = 2L,
                    position = Offset.Zero,
                    title = "InnerCond",
                    systemAction = "conditional",
                    inputs = emptyList(),
                    outputs = listOf(
                        OutputPort("if_true", "if_true", DataType.Primitive(PrimitiveType.ANY)),
                        OutputPort("if_false", "if_false", DataType.Primitive(PrimitiveType.ANY))
                    )
                ),
                Node.SystemNode(
                    id = 3L,
                    position = Offset.Zero,
                    title = "InnerTrue",
                    systemAction = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 1_000)),
                    outputs = emptyList()
                ),
                Node.SystemNode(
                    id = 4L,
                    position = Offset.Zero,
                    title = "InnerFalse",
                    systemAction = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 5_000)),
                    outputs = emptyList()
                ),
                Node.SystemNode(
                    id = 5L,
                    position = Offset.Zero,
                    title = "BranchFor",
                    systemAction = "for",
                    inputs = listOf(
                        InputPort("start", "start", DataType.Primitive(PrimitiveType.INT), value = 0),
                        InputPort("end", "end", DataType.Primitive(PrimitiveType.INT), value = 5),
                        InputPort("step", "step", DataType.Primitive(PrimitiveType.INT), value = 1)
                    ),
                    outputs = listOf(OutputPort("item", "item", DataType.Primitive(PrimitiveType.INT)))
                ),
                Node.SystemNode(
                    id = 6L,
                    position = Offset.Zero,
                    title = "ForBody",
                    systemAction = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 400)),
                    outputs = emptyList()
                )
            ),
            connections = listOf(
                Connection(1L, "if_true", 2L, "input_data"),
                Connection(2L, "if_true", 3L, "input_data"),
                Connection(2L, "if_false", 4L, "input_data"),
                Connection(1L, "if_false", 5L, "input_data"),
                Connection(5L, "item", 6L, "input_data")
            )
        )

        val plan = assertNotNull(service.analyzeFlowForLiveEta(flow))

        // Path 1: Outer=true -> remaining must be InnerCond midpoint (3000ms), NOT 3000+1000+5000=9000ms!
        val trackerTrue = FlowLiveEtaTracker(plan)
        assertEquals(2_500L, assertNotNull(trackerTrue.initialize(emptySet(), emptySet(), 0L)).estimatedRemainingMs)
        trackerTrue.onConditionalEvaluated(1L, tookTrueBranch = true)
        val afterOuterTrue = assertNotNull(trackerTrue.onNodeCompleted(1L, setOf(1L), 10L))
        assertEquals(3_000L, afterOuterTrue.estimatedRemainingMs)

        // Inner=true -> InnerFalse(5000ms) pruned, remaining = InnerTrue(1000ms)
        trackerTrue.onConditionalEvaluated(2L, tookTrueBranch = true)
        val afterInnerTrue = assertNotNull(trackerTrue.onNodeCompleted(2L, setOf(1L, 2L), 20L))
        assertEquals(1_000L, afterInnerTrue.estimatedRemainingMs)

        // Path 2: Outer=false -> remaining must be BranchFor (2000ms), NOT BranchFor(2000)+ForBody(400)=2400ms!
        val trackerFalse = FlowLiveEtaTracker(plan)
        trackerFalse.initialize(emptySet(), emptySet(), 0L)
        trackerFalse.onConditionalEvaluated(1L, tookTrueBranch = false)
        val afterOuterFalse = assertNotNull(trackerFalse.onNodeCompleted(1L, setOf(1L), 10L))
        assertEquals(2_000L, afterOuterFalse.estimatedRemainingMs)
    }

    @Test
    fun testFlowLiveEtaTrackerNeverFabricatesZeroForUnknownNodeWithoutFlowHistory() = runBlocking {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, testScope)
        val historyRepo = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = testScope,
            saveDebounceMs = 0L
        )
        historyRepo.awaitLoaded()
        val service = TimeEstimationService(historyRepo, settingsRepo, DefaultSemanticRegistry())

        val unseenCap = Capability(
            name = "unseenCap",
            description = "No history",
            returnType = DataType.Primitive(PrimitiveType.STRING)
        )
        val flow = Flow(
            name = "DelayThenUnseenFlow",
            nodes = listOf(
                Node.SystemNode(
                    id = 1L,
                    position = Offset.Zero,
                    title = "Wait",
                    systemAction = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 2_000)),
                    outputs = emptyList()
                ),
                Node.CapabilityNode(
                    id = 2L,
                    position = Offset.Zero,
                    pluginInfo = PluginInfo("org.test", "Test", "1.0.0", "Test"),
                    capability = unseenCap,
                    inputs = emptyList(),
                    outputs = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.STRING)))
                )
            ),
            connections = listOf(Connection(1L, "output_data", 2L, "in"))
        )

        val plan = assertNotNull(service.analyzeFlowForLiveEta(flow))
        val tracker = FlowLiveEtaTracker(plan)
        tracker.initialize(emptySet(), emptySet(), 0L)

        // Delay completes at t=2000ms, now unseenCap starts at p=0.0 -> MUST return null, never 0ms!
        assertNull(tracker.onNodeCompleted(1L, setOf(1L), currentJobActiveElapsedMs = 2_000L))
        assertNull(tracker.onNodeStarted(2L, currentJobActiveElapsedMs = 2_000L))
        assertNull(tracker.computeCurrentEta(activeNodeProgress = 0.02f, currentJobActiveElapsedMs = 2_600L))

        // Once unseenCap passes cold-start threshold (p=0.25, node elapsed=1000ms), emits velocity ETA = 3000ms!
        val coldEta = assertNotNull(
            tracker.computeCurrentEta(activeNodeProgress = 0.25f, currentJobActiveElapsedMs = 3_000L)
        )
        assertEquals(3_000L, coldEta.estimatedRemainingMs)
        assertEquals(EstimateConfidence.LOW, coldEta.confidence)
    }

    @Test
    fun testJobProgressJsonBackwardsCompatibilityWithoutEtaFields() {
        val legacyJson = """{"mainProgress":0.42,"mainMessage":"Running","capabilitiesProgress":{"op":0.42}}"""
        val decodedLegacy = flowJson.decodeFromString(JobProgress.serializer(), legacyJson)
        assertEquals(0.42f, decodedLegacy.mainProgress)
        assertEquals("Running", decodedLegacy.mainMessage)
        assertNull(decodedLegacy.estimatedRemainingMs)
        assertNull(decodedLegacy.estimatedTotalMs)
        assertNull(decodedLegacy.estimateConfidence)

        val withEta = decodedLegacy.copy(
            estimatedRemainingMs = 4_200L,
            estimatedTotalMs = 9_500L,
            estimateConfidence = EstimateConfidence.MEDIUM
        )
        val roundTripped = flowJson.decodeFromString(
            JobProgress.serializer(),
            flowJson.encodeToString(JobProgress.serializer(), withEta)
        )
        assertEquals(withEta, roundTripped)
    }

    @Test
    fun testEndToEndFlowEnginePauseIdleResumeFreezesEtaAndPreservesNodeActiveElapsed() = runBlocking {
        val fakeEpochMs = AtomicLong(1_000_000L)
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, testScope)
        val historyRepo = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = testScope,
            saveDebounceMs = 0L
        )
        historyRepo.awaitLoaded()

        // Seed history: capFast (~1000ms), capHeavy (~10000ms)
        repeat(6) { idx ->
            historyRepo.recordCapabilitySample(
                "org.test.pauseflow",
                "capFast",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 1_000L)
            )
            historyRepo.recordCapabilitySample(
                "org.test.pauseflow",
                "capHeavy",
                TimingSample(timestampEpochMs = 1_000L + idx, durationMs = 10_000L)
            )
        }

        val capFast = Capability("capFast", "Fast", returnType = DataType.Primitive(PrimitiveType.STRING))
        val capHeavy = Capability("capHeavy", "Heavy", returnType = DataType.Primitive(PrimitiveType.STRING))
        val pluginInfo = PluginInfo("org.test.pauseflow", "PauseFlow Plugin", "1.0.0", "Test")
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = pluginInfo,
            requirements = Requirements(64, 10),
            capabilities = listOf(capFast, capHeavy)
        )

        val jobId = "flow-pause-resume-eta"
        lateinit var manager: JobManager
        val capHeavyPausedAt30 = CompletableDeferred<Unit>()
        val releasePauseReturn = CompletableDeferred<Unit>()
        val resumedAt50Observed = CompletableDeferred<Long>()
        val releaseResumedHeavy = CompletableDeferred<Unit>()

        val processor = object : DataProcessor {
            override suspend fun process(request: PluginRequest, context: PluginContext): ExecutionResult {
                return when (request.method) {
                    "capFast" -> {
                        fakeEpochMs.addAndGet(1_000L)
                        ExecutionResult.Success(PluginResponse(JsonPrimitive("fast-ok")))
                    }

                    "capHeavy" -> {
                        if (request.resumeState == null) {
                            // First segment: advance 3s active work, emit p=0.30, pause mid-node!
                            fakeEpochMs.addAndGet(3_000L)
                            manager.updateCapabilityProgress(jobId, "capHeavy", ProgressData.percentage(0.30f))
                            delay(50L)
                            capHeavyPausedAt30.complete(Unit)
                            releasePauseReturn.await()
                            ExecutionResult.Paused(JsonPrimitive("ckpt-30"))
                        } else {
                            // Resumed segment: advance 2s active work -> total node active = 3s + 2s = 5s at p=0.50!
                            fakeEpochMs.addAndGet(2_000L)
                            manager.updateCapabilityProgress(jobId, "capHeavy", ProgressData.percentage(0.50f))
                            delay(50L)
                            releaseResumedHeavy.await()
                            fakeEpochMs.addAndGet(5_000L)
                            ExecutionResult.Success(PluginResponse(JsonPrimitive("heavy-ok")))
                        }
                    }

                    else -> ExecutionResult.Success(PluginResponse(JsonPrimitive("ok")))
                }
            }
        }

        val pluginEntry = mockk<PluginEntry>(relaxed = true)
        every { pluginEntry.getManifest() } returns Result.success(manifest)
        every { pluginEntry.getProcessor() } returns Result.success(processor)

        mockkObject(PluginLoader)
        every { PluginLoader.getPluginById("org.test.pauseflow") } returns pluginEntry
        every { PluginLoader.getPlugins() } returns listOf(pluginEntry)

        val pluginManager = mockk<PluginManager>(relaxed = true)
        every { pluginManager.pluginLocksState } returns MutableStateFlow(emptyMap())
        coEvery { pluginManager.loadPluginSettings(any()) } returns PluginSettingsStore()
        every {
            pluginManager.createPluginContext(any(), any(), any(), any(), any(), any())
        } answers {
            val ctx = mockk<PluginContext>(relaxed = true)
            every { ctx.getActiveProcessWatchers() } returns emptyList()
            ctx
        }

        val estimationService = TimeEstimationService(
            timingHistoryRepository = historyRepo,
            settingsRepository = settingsRepo,
            semanticRegistry = DefaultSemanticRegistry(),
            pluginManagerProvider = { pluginManager }
        )

        manager = JobManager.createForTest(
            scope = testScope,
            settingsRepository = settingsRepo,
            saveDebounceMs = 0L,
            clock = { Instant.fromEpochMilliseconds(fakeEpochMs.get()) },
            workerDependencies = JobWorkerDependencies(
                settingsRepository = settingsRepo,
                settingsPersistence = persistence,
                timingHistoryRepository = historyRepo,
                timeEstimationService = estimationService,
                pluginManagerProvider = { pluginManager }
            )
        )
        manager.stopAll()

        val flow = Flow(
            name = "PauseResumeEtaFlow",
            nodes = listOf(
                Node.CapabilityNode(
                    id = 1L,
                    position = Offset.Zero,
                    pluginInfo = pluginInfo,
                    capability = capFast,
                    inputs = emptyList(),
                    outputs = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.STRING)))
                ),
                Node.CapabilityNode(
                    id = 2L,
                    position = Offset.Zero,
                    pluginInfo = pluginInfo,
                    capability = capHeavy,
                    inputs = emptyList(),
                    outputs = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.STRING)))
                ),
                Node.SystemNode(
                    id = 3L,
                    position = Offset.Zero,
                    title = "TailDelay",
                    systemAction = "delay",
                    inputs = listOf(InputPort("duration", "duration", DataType.Primitive(PrimitiveType.INT), value = 50)),
                    outputs = emptyList()
                )
            ),
            connections = listOf(
                Connection(1L, "result", 2L, "in"),
                Connection(2L, "result", 3L, "input_data")
            )
        )

        val flowsDir = File(persistence.getSettingsDir(), "flows").apply { mkdirs() }
        val flowFile = File(flowsDir, "PauseResumeEtaFlow.json")
        Files.writeString(flowFile.toPath(), flowJson.encodeToString(Flow.serializer(), flow), StandardCharsets.UTF_8)

        val job = BackgroundJob(
            id = jobId,
            name = "Pause Resume Flow",
            type = JobType.Flow,
            pluginId = "system",
            capabilityName = "PauseResumeEtaFlow"
        )
        manager.enqueueJob(job)
        val claimed1 = manager.waitForNextJob()

        val engine = FlowEngine(
            manager = manager,
            executorRegistry = DefaultSystemNodeExecutorRegistry(DefaultSemanticRegistry()),
            pluginManager = pluginManager,
            lifecycleCoordinator = null,
            workerScope = testScope,
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            scratchDiskManager = manager.scratchDiskManager,
            timingHistoryRepository = historyRepo,
            timeEstimationService = estimationService
        )

        val run1 = testScope.launch { engine.executeFlowJob(claimed1) }

        // Wait until capHeavy reached p=0.30 at 3s active time (rem ≈ 7000 + 50 = 7050ms)
        withTimeout(5_000L) { capHeavyPausedAt30.await() }
        val etaBeforePause = assertNotNull(manager.jobProgress.value[jobId]?.estimatedRemainingMs)
        assertTrue(
            abs(etaBeforePause - 7_050L) <= 200L,
            "Expected ~7050ms remaining at p=0.30 (3s active), got $etaBeforePause"
        )

        // Request pause -> freeze ETA -> let capHeavy yield ExecutionResult.Paused
        manager.pauseJob(jobId)
        releasePauseReturn.complete(Unit)
        withTimeout(5_000L) { run1.join() }

        val pausedJob = assertNotNull(manager.jobs.value.find { it.id == jobId })
        assertEquals(JobStatus.Paused, pausedJob.status)
        assertNotNull(pausedJob.resumeState)

        // Idle for 2 full minutes while Paused -> ETA must stay completely frozen!
        val frozenEtaAtPause = assertNotNull(manager.jobProgress.value[jobId]?.estimatedRemainingMs)
        fakeEpochMs.addAndGet(120_000L)
        val etaAfter2MinIdle = assertNotNull(manager.jobProgress.value[jobId]?.estimatedRemainingMs)
        assertEquals(frozenEtaAtPause, etaAfter2MinIdle, "ETA must stay frozen across 2-minute pause gap")

        // Resume flow and verify resumed p=0.50 uses total 5s node active time (rem = 5000 + 50 = 5050ms)!
        manager.resumeJob(jobId)
        val claimed2 = manager.waitForNextJob()

        val resumeObserver = testScope.launch {
            manager.jobProgress.collect { map ->
                val p = map[jobId] ?: return@collect
                // After capFast(1) + capHeavy(0.5), mainProgress = 1.5 / 3 = 0.50
                if (p.mainProgress >= 0.49f && p.mainProgress < 0.65f && p.estimatedRemainingMs != null) {
                    if (!resumedAt50Observed.isCompleted) {
                        resumedAt50Observed.complete(p.estimatedRemainingMs)
                    }
                }
            }
        }

        val run2 = testScope.launch { engine.executeFlowJob(claimed2) }
        val resumedEtaAt50 = withTimeout(5_000L) { resumedAt50Observed.await() }
        // With preserved 3s prior + 2s resumed = 5s node active at p=0.50:
        // blended rem = 0.75*(10000-5000) + 0.25*5000 = 5000ms + 50ms tail = 5050ms!
        // (Without nodeActiveElapsedMs persistence, it would have been ~6550ms!)
        assertTrue(
            abs(resumedEtaAt50 - 5_050L) <= 200L,
            "Expected ~5050ms remaining on resume at p=0.50 (5s total active), got $resumedEtaAt50"
        )

        releaseResumedHeavy.complete(Unit)
        withTimeout(5_000L) { run2.join() }
        resumeObserver.cancel()

        val finalProgress = assertNotNull(manager.jobProgress.value[jobId])
        assertEquals(0L, finalProgress.estimatedRemainingMs)
        assertEquals(EstimateConfidence.HIGH, finalProgress.estimateConfidence)
    }
}
