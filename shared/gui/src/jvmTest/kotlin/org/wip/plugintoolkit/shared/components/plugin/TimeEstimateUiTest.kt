package org.wip.plugintoolkit.shared.components.plugin

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.jetbrains.compose.resources.getString
import org.koin.compose.KoinApplication
import org.koin.dsl.module
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.action_toggle_details
import plugintoolkit.composeapp.generated.resources.job_eta_paused
import org.wip.plugintoolkit.core.model.LocalizedString
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.theme.AppTheme
import org.wip.plugintoolkit.core.ui.DialogService
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.EstimateSource
import org.wip.plugintoolkit.features.job.model.JobExecutionMetrics
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.model.TimeEstimate
import org.wip.plugintoolkit.features.settings.definitions.CLEAR_ESTIMATION_HISTORY_ACTION_ID
import org.wip.plugintoolkit.features.settings.definitions.jobDefinitions
import org.wip.plugintoolkit.features.settings.model.AppearanceSettings
import org.wip.plugintoolkit.features.settings.model.SettingDefinition
import org.wip.plugintoolkit.features.settings.utils.SettingsRegistry
import org.wip.plugintoolkit.features.settings.utils.build

@OptIn(ExperimentalTestApi::class)
class TimeEstimateUiTest {

    @Test
    fun preRunEstimateBannerShowsOnlyWhenEstimateIsPresent() = runComposeUiTest {
        var estimateState by mutableStateOf<TimeEstimate?>(null)

        setContent {
            AppTheme(appearance = AppearanceSettings()) {
                Box(modifier = Modifier.size(640.dp, 200.dp)) {
                    PreRunEstimateBanner(estimate = estimateState)
                }
            }
        }

        waitForIdle()
        onNodeWithTag(PRE_RUN_ESTIMATE_BANNER_TAG).assertDoesNotExist()

        estimateState = TimeEstimate.none()
        waitForIdle()
        onNodeWithTag(PRE_RUN_ESTIMATE_BANNER_TAG).assertDoesNotExist()

        estimateState = TimeEstimate(
            expectedMs = 4_500L,
            lowerBoundMs = 3_000L,
            upperBoundMs = 6_000L,
            confidence = EstimateConfidence.HIGH,
            source = EstimateSource.EXACT_REGRESSION,
            sampleCount = 12
        )
        waitForIdle()
        onNodeWithTag(PRE_RUN_ESTIMATE_BANNER_TAG).assertIsDisplayed()
        onNodeWithText("~4.5s", substring = true).assertIsDisplayed()
    }

    @Test
    fun baselinePillShowsOnlyWhenEstimateIsPresent() = runComposeUiTest {
        var estimateState by mutableStateOf<TimeEstimate?>(null)

        setContent {
            AppTheme(appearance = AppearanceSettings()) {
                Box(modifier = Modifier.size(400.dp, 120.dp)) {
                    TimeEstimateBaselinePill(estimate = estimateState)
                }
            }
        }

        waitForIdle()
        onNodeWithTag(ESTIMATE_BASELINE_PILL_TAG).assertDoesNotExist()

        estimateState = TimeEstimate(
            expectedMs = 12_000L,
            confidence = EstimateConfidence.MEDIUM,
            source = EstimateSource.FLOW_COMPOSITE,
            sampleCount = 5
        )
        waitForIdle()
        onNodeWithTag(ESTIMATE_BASELINE_PILL_TAG).assertIsDisplayed()
        onNodeWithText("~12.0s", substring = true).assertIsDisplayed()
    }

    @Test
    fun liveEtaTextTicksWhileRunningAndFreezesWhenPaused() = runComposeUiTest {
        mainClock.autoAdvance = false
        val start = Instant.fromEpochMilliseconds(1_000_000L)
        var jobState by mutableStateOf(
            BackgroundJob(
                id = "eta-job",
                name = "ETA Job",
                type = JobType.Capability,
                status = JobStatus.Running,
                enqueuedAt = start,
                startedAt = start,
                pluginId = "org.test",
                capabilityName = "run"
            )
        )
        val progress = JobProgress(
            mainProgress = 0.5f,
            estimatedRemainingMs = 10_000L,
            estimatedTotalMs = 20_000L,
            estimateConfidence = EstimateConfidence.MEDIUM
        )

        setContent {
            AppTheme(appearance = AppearanceSettings()) {
                Box(modifier = Modifier.size(400.dp, 100.dp)) {
                    LiveEtaText(job = jobState, progress = progress)
                }
            }
        }

        mainClock.advanceTimeByFrame()
        onNodeWithTag(LIVE_ETA_TEXT_TAG).assertIsDisplayed()
        onNodeWithText("10.0s", substring = true).assertIsDisplayed()

        // Running job decrements after 2 ticks (2 seconds)
        mainClock.advanceTimeBy(2_100L)
        mainClock.advanceTimeByFrame()
        onNodeWithText("8.0s", substring = true).assertIsDisplayed()

        // Transition to Paused: snaps to snapshot value and strictly freezes
        val expectedPausedText = getString(Res.string.job_eta_paused, "10.0s")
        jobState = jobState.copy(status = JobStatus.Paused)
        mainClock.advanceTimeByFrame()
        onNodeWithText(expectedPausedText).assertIsDisplayed()
        mainClock.advanceTimeBy(5_000L)
        mainClock.advanceTimeByFrame()
        onNodeWithText(expectedPausedText).assertIsDisplayed()

        // Transition to PauseRequested: also remains frozen without ticking down
        jobState = jobState.copy(status = JobStatus.PauseRequested)
        mainClock.advanceTimeBy(4_000L)
        mainClock.advanceTimeByFrame()
        onNodeWithText(expectedPausedText).assertIsDisplayed()
    }

    @Test
    fun executionInfoSectionShowsPredictedVsActualOnlyWhenAvailableOnConcludedJob() = runComposeUiTest {
        val start = Instant.fromEpochMilliseconds(1_000_000L)
        val end = Instant.fromEpochMilliseconds(1_012_000L)
        val completedJob = BackgroundJob(
            id = "done-1",
            name = "Done",
            type = JobType.Capability,
            status = JobStatus.Completed,
            enqueuedAt = start,
            startedAt = start,
            completedAt = end,
            pluginId = "org.test",
            capabilityName = "cap",
            executionMetrics = JobExecutionMetrics(
                startedAt = start,
                completedAt = end,
                totalDurationMs = 12_000L
            )
        )
        var predictedMs by mutableStateOf<Long?>(null)

        setContent {
            AppTheme(appearance = AppearanceSettings()) {
                Box(modifier = Modifier.size(800.dp, 400.dp)) {
                    ExecutionInfoSection(job = completedJob, estimatedTotalMs = predictedMs)
                }
            }
        }

        waitForIdle()
        onNodeWithTag(PREDICTED_VS_ACTUAL_TILE_TAG).assertDoesNotExist()

        predictedMs = 10_000L
        waitForIdle()
        onNodeWithTag(PREDICTED_VS_ACTUAL_TILE_TAG).assertIsDisplayed()
        onNodeWithText("+20%", substring = true).assertIsDisplayed()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun clearEstimationHistorySettingUsesConfirmationAndClearsWithToast() = runTest {
        val dialogService = mockk<DialogService>(relaxed = true)
        val notificationService = mockk<NotificationService>(relaxed = true)
        val timingHistoryRepository = mockk<TimingHistoryRepository>(relaxed = true)
        val confirmSlot = slot<() -> Unit>()

        val registry = SettingsRegistry.build {
            jobDefinitions(
                dialogService = dialogService,
                notificationService = notificationService,
                timingHistoryRepository = timingHistoryRepository,
                scope = this@runTest
            )
        }

        val action = registry.definitions.value
            .filterIsInstance<SettingDefinition.ActionSetting>()
            .find { it.id == CLEAR_ESTIMATION_HISTORY_ACTION_ID }
        assertNotNull(action, "Expected Clear Estimation History action in jobDefinitions")

        action.onClick()
        verify(exactly = 1) {
            dialogService.showConfirmation(
                title = any<LocalizedString>(),
                message = any<LocalizedString>(),
                onConfirm = capture(confirmSlot)
            )
        }
        // Must not clear before user confirms
        coVerify(exactly = 0) { timingHistoryRepository.clearAll() }

        confirmSlot.captured.invoke()
        advanceUntilIdle()
        // Dispatchers.IO runs asynchronously; wait briefly for mock invocation to settle
        var attempts = 0
        while (attempts < 50) {
            val cleared = runCatching {
                coVerify(exactly = 1) { timingHistoryRepository.clearAll() }
            }.isSuccess
            if (cleared) break
            Thread.sleep(20L)
            attempts++
        }
        coVerify(exactly = 1) { timingHistoryRepository.clearAll() }
        verify(exactly = 1) { notificationService.toast(any<LocalizedString>(), any()) }

        // Verify numeric range matches 10..500
        val samplesSetting = registry.definitions.value
            .filterIsInstance<SettingDefinition.NumericSetting>()
            .find { it.id == "jobs.maxTimeEstimationSamplesPerTarget" }
        assertNotNull(samplesSetting)
        assertEquals(10..500, samplesSetting.valueRange)

        val enableSetting = registry.definitions.value
            .filterIsInstance<SettingDefinition.SwitchSetting>()
            .find { it.id == "jobs.enableTimeEstimation" }
        assertNotNull(enableSetting)
        assertTrue(registry.definitions.value.any { it.id == "jobs.enableTimeEstimation" })
    }

    @Test
    fun jobResultCardColdStartCompletionOverwriteHidesPredictedVsActualTile() = runComposeUiTest {
        val start = Instant.fromEpochMilliseconds(1_000_000L)
        val end = Instant.fromEpochMilliseconds(1_012_000L)
        var jobState by mutableStateOf(
            BackgroundJob(
                id = "cold-card-1",
                name = "Cold Card",
                type = JobType.Capability,
                status = JobStatus.Running,
                enqueuedAt = start,
                startedAt = start,
                pluginId = "org.test",
                capabilityName = "cap"
            )
        )
        var progressState by mutableStateOf(JobProgress(mainProgress = 0.5f))
        val notificationService = mockk<NotificationService>(relaxed = true)

        setContent {
            KoinApplication(application = {
                modules(module { single<NotificationService> { notificationService } })
            }) {
                AppTheme(appearance = AppearanceSettings()) {
                    Box(modifier = Modifier.size(900.dp, 600.dp)) {
                        JobResultCard(job = jobState, progress = progressState, logs = emptyList())
                    }
                }
            }
        }

        waitForIdle()
        // Terminal completion overwrite while still Running, then Completed
        progressState = JobProgress(
            mainProgress = 1.0f,
            estimatedRemainingMs = 0L,
            estimatedTotalMs = 12_000L,
            estimateConfidence = EstimateConfidence.HIGH
        )
        waitForIdle()
        jobState = jobState.copy(
            status = JobStatus.Completed,
            completedAt = end,
            executionMetrics = JobExecutionMetrics(startedAt = start, completedAt = end, totalDurationMs = 12_000L)
        )
        waitForIdle()

        val toggleDesc = getString(Res.string.action_toggle_details)
        onNodeWithContentDescription(toggleDesc).performClick()
        waitForIdle()
        onNodeWithTag(PREDICTED_VS_ACTUAL_TILE_TAG).assertDoesNotExist()
    }

    @Test
    fun jobResultCardWarmStartRetainsInitialPredictionAfterCompletionOverwrite() = runComposeUiTest {
        val start = Instant.fromEpochMilliseconds(1_000_000L)
        val end = Instant.fromEpochMilliseconds(1_012_000L)
        var jobState by mutableStateOf(
            BackgroundJob(
                id = "warm-card-1",
                name = "Warm Card",
                type = JobType.Capability,
                status = JobStatus.Running,
                enqueuedAt = start,
                startedAt = start,
                pluginId = "org.test",
                capabilityName = "cap"
            )
        )
        var progressState by mutableStateOf(
            JobProgress(
                mainProgress = 0.5f,
                estimatedRemainingMs = 4_000L,
                estimatedTotalMs = 8_000L,
                estimateConfidence = EstimateConfidence.MEDIUM
            )
        )
        val notificationService = mockk<NotificationService>(relaxed = true)

        setContent {
            KoinApplication(application = {
                modules(module { single<NotificationService> { notificationService } })
            }) {
                AppTheme(appearance = AppearanceSettings()) {
                    Box(modifier = Modifier.size(900.dp, 600.dp)) {
                        JobResultCard(job = jobState, progress = progressState, logs = emptyList())
                    }
                }
            }
        }

        waitForIdle()
        // Terminal completion overwrite (8_000L -> 12_000L)
        progressState = JobProgress(
            mainProgress = 1.0f,
            estimatedRemainingMs = 0L,
            estimatedTotalMs = 12_000L,
            estimateConfidence = EstimateConfidence.HIGH
        )
        waitForIdle()
        jobState = jobState.copy(
            status = JobStatus.Completed,
            completedAt = end,
            executionMetrics = JobExecutionMetrics(startedAt = start, completedAt = end, totalDurationMs = 12_000L)
        )
        waitForIdle()

        val toggleDesc = getString(Res.string.action_toggle_details)
        onNodeWithContentDescription(toggleDesc).performClick()
        waitForIdle()
        onNodeWithTag(PREDICTED_VS_ACTUAL_TILE_TAG).assertIsDisplayed()
        onNodeWithText("+50%", substring = true).assertIsDisplayed()
        onNodeWithText("~8.0s", substring = true).assertIsDisplayed()
    }
}
