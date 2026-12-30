package org.wip.plugintoolkit.features.job.logic

import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.CapabilityExecutionMetric
import org.wip.plugintoolkit.features.job.model.JobExecutionMetrics
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.model.ResourceUsageSample
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

class JobReportFormatterTest {

    @Test
    fun testFormatDurationAndTimestamp() {
        assertEquals("450ms", JobReportFormatter.formatDuration(450L))
        assertEquals("2.5s", JobReportFormatter.formatDuration(2500L))
        assertEquals("1m 15s", JobReportFormatter.formatDuration(75000L))
        assertEquals("—", JobReportFormatter.formatTimestamp(null))
    }

    @Test
    fun testBuildJobExportReportIncludesAllSections() {
        val started = Instant.fromEpochMilliseconds(1_700_000_000_000L)
        val ended = Instant.fromEpochMilliseconds(1_700_000_005_000L)
        val job = BackgroundJob(
            id = "job-123",
            name = "Demo Job",
            type = JobType.Flow,
            status = JobStatus.Completed,
            pluginId = "system",
            capabilityName = "DemoFlow",
            parameters = emptyMap(),
            startedAt = started,
            completedAt = ended,
            result = "OK_OUTPUT",
            errorMessage = null,
            executionMetrics = JobExecutionMetrics(
                startedAt = started,
                completedAt = ended,
                totalDurationMs = 5000L,
                memoryUsageBytes = 1024L * 1024L * 128L,
                avgProcessCpuPercent = 25.5,
                peakProcessCpuPercent = 60.0,
                availableCores = 8,
                capabilityMetrics = listOf(
                    CapabilityExecutionMetric(capabilityName = "stepA", durationMs = 2000L, memoryUsageBytes = 64L * 1024L * 1024L)
                ),
                resourceTimeline = listOf(
                    ResourceUsageSample(
                        timestamp = started,
                        elapsedMs = 1000L,
                        ramUsageBytes = 64L * 1024L * 1024L,
                        activeCapability = "stepA",
                        processCpuPercent = 30.0
                    )
                )
            )
        )

        val report = JobReportFormatter.buildJobExportReport(
            job = job,
            logs = listOf("[12:00:00] [INFO] Running stepA")
        )

        assertTrue(report.contains("JOB EXECUTION REPORT"))
        assertTrue(report.contains("job-123"))
        assertTrue(report.contains("CAPABILITY BREAKDOWN"))
        assertTrue(report.contains("stepA"))
        assertTrue(report.contains("RESOURCE USAGE TIMELINE (1 samples)"))
        assertTrue(report.contains("OK_OUTPUT"))
        assertTrue(report.contains("CONSOLE LOGS (1 lines)"))
    }
}
