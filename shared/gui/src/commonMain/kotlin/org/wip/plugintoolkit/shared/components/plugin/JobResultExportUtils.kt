package org.wip.plugintoolkit.shared.components.plugin

import org.wip.plugintoolkit.features.job.logic.JobReportFormatter
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import kotlin.time.Instant

internal fun formatDuration(ms: Long): String = JobReportFormatter.formatDuration(ms)

internal fun formatTimestamp(instant: Instant?): String = JobReportFormatter.formatTimestamp(instant)

internal fun buildJobExportReport(
    job: BackgroundJob,
    logs: List<String>,
    startedAtLabel: String,
    completedAtLabel: String,
    durationLabel: String,
    memoryLabel: String,
    capabilityBreakdownLabel: String,
    totalMemoryLabel: String? = null,
    overheadLabel: String = "Application Overhead"
): String = JobReportFormatter.buildJobExportReport(
    job = job,
    logs = logs,
    startedAtLabel = startedAtLabel,
    completedAtLabel = completedAtLabel,
    durationLabel = durationLabel,
    memoryLabel = memoryLabel,
    capabilityBreakdownLabel = capabilityBreakdownLabel,
    totalMemoryLabel = totalMemoryLabel,
    overheadLabel = overheadLabel
)
