package org.wip.plugintoolkit.shared.components.plugin

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import org.junit.Rule
import org.wip.plugintoolkit.core.theme.AppTheme
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.CapabilityExecutionMetric
import org.wip.plugintoolkit.features.job.model.JobExecutionMetrics
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.settings.model.AppearanceSettings
import org.wip.plugintoolkit.shared.components.ToolkitLinearProgressIndicator
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class JobProgressIndicatorStyleTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun isJobProgressAnimatingMatchesActiveStatusesOnly() {
        assertTrue(isJobProgressAnimating(JobStatus.Queued))
        assertTrue(isJobProgressAnimating(JobStatus.Running))
        assertTrue(isJobProgressAnimating(JobStatus.PauseRequested))

        assertFalse(isJobProgressAnimating(JobStatus.Paused))
        assertFalse(isJobProgressAnimating(JobStatus.Completed))
        assertFalse(isJobProgressAnimating(JobStatus.Failed))
        assertFalse(isJobProgressAnimating(JobStatus.Cancelled))
    }

    @Test
    fun failedJobCapabilityBreakdownUsesStaticProgressIndicator() {
        val capabilityName = "Detect and Segment Chapter"
        val failedJob = createSampleJob(status = JobStatus.Failed, capabilityName = capabilityName)

        composeTestRule.setContent {
            AppTheme(appearance = AppearanceSettings()) {
                Box(modifier = Modifier.size(720.dp, 600.dp)) {
                    Column {
                        ToolkitLinearProgressIndicator(
                            progress = 0.33f,
                            wavy = false,
                            modifier = jobProgressBarModifier(isAnimating = false).testTag("ref_static")
                        )
                        ExecutionInfoSection(job = failedJob)
                    }
                }
            }
        }
        composeTestRule.waitForIdle()

        val expectedStaticHeight = composeTestRule
            .onNodeWithTag("ref_static")
            .getUnclippedBoundsInRoot()
            .height

        composeTestRule.onNodeWithText(capabilityName).assertIsDisplayed()
        composeTestRule
            .onNodeWithTag("$CAPABILITY_BREAKDOWN_PROGRESS_TAG_PREFIX$capabilityName")
            .assertIsDisplayed()
            .assertHeightIsEqualTo(expectedStaticHeight)
    }

    @Test
    fun capabilityBreakdownSwitchesFromWavyToStaticWhenJobConcludes() {
        val capabilityName = "Detect and Segment Chapter"
        var jobState by mutableStateOf(createSampleJob(status = JobStatus.Running, capabilityName = capabilityName))

        composeTestRule.setContent {
            AppTheme(appearance = AppearanceSettings()) {
                Box(modifier = Modifier.size(720.dp, 600.dp)) {
                    Column {
                        ToolkitLinearProgressIndicator(
                            progress = 0.33f,
                            wavy = false,
                            modifier = jobProgressBarModifier(isAnimating = false).testTag("ref_static")
                        )
                        ToolkitLinearProgressIndicator(
                            progress = 0.33f,
                            wavy = true,
                            modifier = jobProgressBarModifier(isAnimating = true).testTag("ref_wavy")
                        )
                        ExecutionInfoSection(job = jobState)
                    }
                }
            }
        }
        composeTestRule.waitForIdle()

        val refStaticHeight = composeTestRule
            .onNodeWithTag("ref_static")
            .getUnclippedBoundsInRoot()
            .height
        val refWavyHeight = composeTestRule
            .onNodeWithTag("ref_wavy")
            .getUnclippedBoundsInRoot()
            .height
        assertTrue(
            refWavyHeight > refStaticHeight,
            "Expected wavy reference height ($refWavyHeight) to exceed static reference height ($refStaticHeight)"
        )

        val progressTag = "$CAPABILITY_BREAKDOWN_PROGRESS_TAG_PREFIX$capabilityName"
        composeTestRule
            .onNodeWithTag(progressTag)
            .assertHeightIsEqualTo(refWavyHeight)

        composeTestRule.runOnUiThread {
            jobState = jobState.copy(status = JobStatus.Failed)
        }
        composeTestRule.waitForIdle()

        composeTestRule
            .onNodeWithTag(progressTag)
            .assertHeightIsEqualTo(refStaticHeight)

        composeTestRule.runOnUiThread {
            jobState = jobState.copy(status = JobStatus.Completed)
        }
        composeTestRule.waitForIdle()

        composeTestRule
            .onNodeWithTag(progressTag)
            .assertHeightIsEqualTo(refStaticHeight)

        composeTestRule.runOnUiThread {
            jobState = jobState.copy(status = JobStatus.Cancelled)
        }
        composeTestRule.waitForIdle()

        composeTestRule
            .onNodeWithTag(progressTag)
            .assertHeightIsEqualTo(refStaticHeight)
    }

    private fun createSampleJob(
        status: JobStatus,
        capabilityName: String
    ): BackgroundJob {
        val startedAt = Instant.fromEpochMilliseconds(1_700_000_000_000L)
        val completedAt = Instant.fromEpochMilliseconds(1_700_000_003_300L)
        return BackgroundJob(
            id = "run-797027116242",
            name = "pip5",
            type = JobType.Flow,
            status = status,
            startedAt = startedAt,
            completedAt = if (isJobProgressAnimating(status)) null else completedAt,
            pluginId = "wom-vision",
            capabilityName = capabilityName,
            executionMetrics = JobExecutionMetrics(
                startedAt = startedAt,
                completedAt = if (isJobProgressAnimating(status)) null else completedAt,
                totalDurationMs = 3_300L,
                capabilityMetrics = listOf(
                    CapabilityExecutionMetric(
                        capabilityName = capabilityName,
                        durationMs = 1_100L
                    )
                )
            )
        )
    }
}
