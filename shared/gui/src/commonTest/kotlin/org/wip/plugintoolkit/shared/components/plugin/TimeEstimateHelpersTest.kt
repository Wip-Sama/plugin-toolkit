package org.wip.plugintoolkit.shared.components.plugin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ParameterMetadata
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.features.flows.ui.FlowParameter
import org.wip.plugintoolkit.features.flows.ui.ParameterType
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.EstimateSource
import org.wip.plugintoolkit.features.job.model.JobExecutionMetrics
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.model.TimeEstimate
import org.wip.plugintoolkit.features.job.viewmodel.JobPredictedDurationTracker
import org.wip.plugintoolkit.features.job.viewmodel.extractCapturablePredictedTotalMs
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

class TimeEstimateHelpersTest {

    @Test
    fun buildEstimateDisplayPartsReturnsNullForMissingOrNoneConfidence() {
        assertNull(buildEstimateDisplayParts(null))
        assertNull(buildEstimateDisplayParts(TimeEstimate.none()))
        assertNull(
            buildEstimateDisplayParts(
                TimeEstimate(expectedMs = 2000L, confidence = EstimateConfidence.NONE)
            )
        )
        assertNull(
            buildEstimateDisplayParts(
                TimeEstimate(expectedMs = null, confidence = EstimateConfidence.HIGH)
            )
        )
    }

    @Test
    fun buildEstimateDisplayPartsDetectsDistinctAndEqualRanges() {
        val ranged = buildEstimateDisplayParts(
            TimeEstimate(
                expectedMs = 5_000L,
                lowerBoundMs = 3_500L,
                upperBoundMs = 6_500L,
                confidence = EstimateConfidence.MEDIUM,
                source = EstimateSource.EXACT_REGRESSION,
                sampleCount = 8
            )
        )
        assertNotNull(ranged)
        assertEquals("5.0s", ranged.expected)
        assertEquals("3.5s", ranged.lower)
        assertEquals("6.5s", ranged.upper)
        assertTrue(ranged.hasDistinctRange)
        assertEquals(8, ranged.sampleCount)

        val exact = buildEstimateDisplayParts(
            TimeEstimate(
                expectedMs = 2_000L,
                lowerBoundMs = 2_000L,
                upperBoundMs = 2_000L,
                confidence = EstimateConfidence.HIGH,
                source = EstimateSource.DETERMINISTIC,
                sampleCount = 0
            )
        )
        assertNotNull(exact)
        assertEquals("2.0s", exact.expected)
        assertFalse(exact.hasDistinctRange)
    }

    @Test
    fun shouldTickLiveTimingIsTrueOnlyWhileRunning() {
        assertTrue(shouldTickLiveTiming(JobStatus.Running))
        assertFalse(shouldTickLiveTiming(JobStatus.Queued))
        assertFalse(shouldTickLiveTiming(JobStatus.PauseRequested))
        assertFalse(shouldTickLiveTiming(JobStatus.Paused))
        assertFalse(shouldTickLiveTiming(JobStatus.Completed))
        assertFalse(shouldTickLiveTiming(JobStatus.Failed))
        assertFalse(shouldTickLiveTiming(JobStatus.Cancelled))
    }

    @Test
    fun resolveDisplayedRemainingEtaTicksWhileRunningAndFreezesWhenPaused() {
        assertNull(resolveDisplayedRemainingEtaMs(null, JobStatus.Running, 2_000L))
        assertEquals(7_000L, resolveDisplayedRemainingEtaMs(10_000L, JobStatus.Running, 3_000L))
        assertEquals(0L, resolveDisplayedRemainingEtaMs(2_000L, JobStatus.Running, 5_000L))

        // Strictly frozen when Paused or PauseRequested
        assertEquals(10_000L, resolveDisplayedRemainingEtaMs(10_000L, JobStatus.Paused, 8_000L))
        assertEquals(10_000L, resolveDisplayedRemainingEtaMs(10_000L, JobStatus.PauseRequested, 8_000L))
        assertEquals(10_000L, resolveDisplayedRemainingEtaMs(10_000L, JobStatus.Queued, 4_000L))
    }

    @Test
    fun computeDisplayedElapsedMsFreezesWhenPausedAndPrefersMetricsWhenConcluded() {
        val base = Instant.fromEpochMilliseconds(1_000_000L)
        val runningJob = BackgroundJob(
            id = "run-1",
            name = "Running",
            type = JobType.Capability,
            status = JobStatus.Running,
            enqueuedAt = base,
            startedAt = base,
            pluginId = "org.test",
            capabilityName = "cap",
            accumulatedActiveMs = 4_000L,
            currentSegmentStartedAt = Instant.fromEpochMilliseconds(1_010_000L)
        )
        assertEquals(9_000L, computeDisplayedElapsedMs(runningJob, Instant.fromEpochMilliseconds(1_015_000L)))

        val pausedJob = runningJob.copy(
            status = JobStatus.Paused,
            currentSegmentStartedAt = Instant.fromEpochMilliseconds(1_010_000L)
        )
        assertEquals(4_000L, computeDisplayedElapsedMs(pausedJob, Instant.fromEpochMilliseconds(1_050_000L)))

        val pauseRequestedJob = runningJob.copy(
            status = JobStatus.PauseRequested,
            currentSegmentStartedAt = Instant.fromEpochMilliseconds(1_010_000L)
        )
        assertEquals(4_000L, computeDisplayedElapsedMs(pauseRequestedJob, Instant.fromEpochMilliseconds(1_050_000L)))

        val completedJob = runningJob.copy(
            status = JobStatus.Completed,
            completedAt = Instant.fromEpochMilliseconds(1_030_000L),
            executionMetrics = JobExecutionMetrics(totalDurationMs = 12_500L)
        )
        assertEquals(12_500L, computeDisplayedElapsedMs(completedJob, Instant.fromEpochMilliseconds(1_090_000L)))
    }

    @Test
    fun computePredictedVsActualHandlesPositiveNegativeZeroAndInvalidInputs() {
        assertNull(computePredictedVsActual(null, 5_000L))
        assertNull(computePredictedVsActual(0L, 5_000L))
        assertNull(computePredictedVsActual(-100L, 5_000L))
        assertNull(computePredictedVsActual(5_000L, null))
        assertNull(computePredictedVsActual(5_000L, -1L))

        val slower = computePredictedVsActual(10_000L, 12_500L)
        assertNotNull(slower)
        assertEquals("10.0s", slower.predicted)
        assertEquals("12.5s", slower.actual)
        assertEquals(25, slower.deltaPercent)
        assertEquals("+25%", slower.signedDeltaText)

        val faster = computePredictedVsActual(10_000L, 8_000L)
        assertNotNull(faster)
        assertEquals(-20, faster.deltaPercent)
        assertEquals("-20%", faster.signedDeltaText)

        val exact = computePredictedVsActual(10_000L, 10_000L)
        assertNotNull(exact)
        assertEquals(0, exact.deltaPercent)
        assertEquals("0%", exact.signedDeltaText)
    }

    @Test
    fun convertParametersToJsonConvertsTypedValuesAndExcludesOutputsAndBlanks() {
        val capParams = mapOf(
            "count" to ParameterMetadata(
                description = "Count",
                type = DataType.Primitive(PrimitiveType.INT),
                required = true
            ),
            "enabled" to ParameterMetadata(
                description = "Enabled",
                type = DataType.Primitive(PrimitiveType.BOOLEAN),
                required = false
            ),
            "blank" to ParameterMetadata(
                description = "Blank",
                type = DataType.Primitive(PrimitiveType.STRING),
                required = false
            )
        )
        val capJson = convertCapabilityParametersToJson(
            parameters = capParams,
            values = mapOf("count" to "42", "enabled" to "true", "blank" to "   ")
        )
        assertEquals(JsonPrimitive(42), capJson["count"])
        assertEquals(JsonPrimitive(true), capJson["enabled"])
        assertNull(capJson["blank"])

        val flowParams = listOf(
            FlowParameter(
                nodeId = 1L,
                type = ParameterType.INPUT,
                label = "Threshold",
                portId = "threshold",
                dataType = DataType.Primitive(PrimitiveType.DOUBLE),
                defaultValue = "0.5"
            ),
            FlowParameter(
                nodeId = 2L,
                type = ParameterType.OUTPUT,
                label = "Result",
                portId = "out",
                dataType = DataType.Primitive(PrimitiveType.STRING),
                defaultValue = ""
            )
        )
        val flowJson = convertFlowParametersToJson(flowParams, mapOf("1_threshold" to "1.5"))
        assertEquals(JsonPrimitive(1.5), flowJson["1_threshold"])
        assertNull(flowJson["2_out"])
    }

    @Test
    fun extractCapturablePredictedTotalMsIgnoresTerminalSnapshotsAndInvalidEntries() {
        val valid = JobProgress(
            mainProgress = 0.25f,
            estimatedRemainingMs = 6_000L,
            estimatedTotalMs = 8_000L,
            estimateConfidence = EstimateConfidence.MEDIUM
        )
        assertEquals(8_000L, extractCapturablePredictedTotalMs(JobStatus.Running, valid))
        assertEquals(8_000L, extractCapturablePredictedTotalMs(JobStatus.Queued, valid))
        assertEquals(8_000L, extractCapturablePredictedTotalMs(JobStatus.Paused, valid))
        assertEquals(8_000L, extractCapturablePredictedTotalMs(JobStatus.PauseRequested, valid))

        assertNull(extractCapturablePredictedTotalMs(JobStatus.Completed, valid))
        assertNull(extractCapturablePredictedTotalMs(JobStatus.Failed, valid))
        assertNull(extractCapturablePredictedTotalMs(JobStatus.Cancelled, valid))

        val terminalOverwrite = JobProgress(
            mainProgress = 1.0f,
            estimatedRemainingMs = 0L,
            estimatedTotalMs = 12_000L,
            estimateConfidence = EstimateConfidence.HIGH
        )
        assertNull(extractCapturablePredictedTotalMs(JobStatus.Running, terminalOverwrite))

        val noneConfidence = valid.copy(estimateConfidence = EstimateConfidence.NONE)
        assertNull(extractCapturablePredictedTotalMs(JobStatus.Running, noneConfidence))

        val zeroTotal = valid.copy(estimatedTotalMs = 0L)
        assertNull(extractCapturablePredictedTotalMs(JobStatus.Running, zeroTotal))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun jobPredictedDurationTrackerRetainsInitialPredictionIgnoresCompletionOverwriteAndPrunes() = runTest {
        val jobsFlow = MutableStateFlow<List<BackgroundJob>>(emptyList())
        val endedFlow = MutableStateFlow<List<BackgroundJob>>(emptyList())
        val progressFlow = MutableStateFlow<Map<String, JobProgress>>(emptyMap())
        val jobManager = mockk<JobManager>(relaxed = true).also {
            every { it.jobs } returns jobsFlow
            every { it.endedJobs } returns endedFlow
            every { it.jobProgress } returns progressFlow
        }
        val trackerScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val tracker = JobPredictedDurationTracker(jobManager = jobManager, scope = trackerScope)
        try {
            val coldJob = BackgroundJob(
                id = "cold-1",
                name = "Cold",
                type = JobType.Capability,
                status = JobStatus.Running,
                pluginId = "org.test",
                capabilityName = "cold"
            )
            val warmJob = BackgroundJob(
                id = "warm-1",
                name = "Warm",
                type = JobType.Capability,
                status = JobStatus.Running,
                pluginId = "org.test",
                capabilityName = "warm"
            )

            // Initial running snapshot: cold has no estimate, warm has 8_000L
            jobsFlow.value = listOf(coldJob, warmJob)
            progressFlow.value = mapOf(
                "cold-1" to JobProgress(mainProgress = 0.5f),
                "warm-1" to JobProgress(
                    mainProgress = 0.25f,
                    estimatedRemainingMs = 6_000L,
                    estimatedTotalMs = 8_000L,
                    estimateConfidence = EstimateConfidence.MEDIUM
                )
            )
            advanceUntilIdle()
            assertNull(tracker.getPredictedTotalMs("cold-1"))
            assertEquals(8_000L, tracker.getPredictedTotalMs("warm-1"))

            // Synthetic terminal overwrite emitted while both are briefly still Running
            progressFlow.value = mapOf(
                "cold-1" to JobProgress(
                    mainProgress = 1.0f,
                    estimatedRemainingMs = 0L,
                    estimatedTotalMs = 5_000L,
                    estimateConfidence = EstimateConfidence.HIGH
                ),
                "warm-1" to JobProgress(
                    mainProgress = 1.0f,
                    estimatedRemainingMs = 0L,
                    estimatedTotalMs = 12_000L,
                    estimateConfidence = EstimateConfidence.HIGH
                )
            )
            advanceUntilIdle()
            assertNull(tracker.getPredictedTotalMs("cold-1"))
            assertEquals(8_000L, tracker.getPredictedTotalMs("warm-1"))

            // Publish to endedJobs before removing from jobs (matching JobManager invariant)
            endedFlow.value = listOf(
                coldJob.copy(status = JobStatus.Completed),
                warmJob.copy(status = JobStatus.Completed)
            )
            jobsFlow.value = emptyList()
            advanceUntilIdle()
            assertNull(tracker.getPredictedTotalMs("cold-1"))
            assertEquals(8_000L, tracker.getPredictedTotalMs("warm-1"))

            // Prune once cleared from endedJobs
            endedFlow.value = emptyList()
            advanceUntilIdle()
            assertNull(tracker.getPredictedTotalMs("warm-1"))
        } finally {
            trackerScope.cancel()
        }
    }
}
