package org.wip.plugintoolkit.control.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.JobExecutionMetrics
import org.wip.plugintoolkit.features.job.model.JobHistoryEntry
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType

@Serializable
data class JobSummaryDto(
    val id: String,
    val name: String,
    val type: JobType,
    val status: JobStatus,
    val pluginId: String,
    val capabilityName: String,
    val enqueuedAt: String,
    val startedAt: String? = null,
    val completedAt: String? = null,
    val progress: Float = 0f,
    val progressMessage: String? = null,
    val isPausable: Boolean = false,
    val isCancellable: Boolean = true,
    val hasResumeState: Boolean = false,
    val errorMessage: String? = null,
    val estimatedRemainingMs: Long? = null,
    val estimatedTotalMs: Long? = null,
    val estimateConfidence: EstimateConfidence? = null
)

@Serializable
data class JobDetailDto(
    val summary: JobSummaryDto,
    val parameters: Map<String, JsonElement> = emptyMap(),
    val result: String? = null,
    val progress: JobProgress? = null,
    val executionMetrics: JobExecutionMetrics? = null
)

@Serializable
data class JobLogsDto(
    val jobId: String,
    val lines: List<String>
)

@Serializable
data class JobMetricsDto(
    val jobId: String,
    val metrics: JobExecutionMetrics? = null
)

@Serializable
data class JobHistoryDto(
    val entries: List<JobHistoryEntry>
)

/**
 * Real-time events pushed while observing a background job via `ToolkitClient.watchJob`.
 */
@Serializable
sealed interface JobStreamEvent {
    val jobId: String

    @Serializable
    data class StatusChanged(
        override val jobId: String,
        val status: JobStatus,
        val message: String? = null
    ) : JobStreamEvent

    @Serializable
    data class ProgressUpdated(
        override val jobId: String,
        val progress: JobProgress
    ) : JobStreamEvent

    @Serializable
    data class LogAppended(
        override val jobId: String,
        val line: String
    ) : JobStreamEvent

    @Serializable
    data class Finished(
        override val jobId: String,
        val job: JobDetailDto
    ) : JobStreamEvent
}

/**
 * Envelope used by `LocalJsonRpcServer` when pushing `event.job` notifications.
 */
@Serializable
data class JobStreamNotificationPayload(
    val subscriptionId: String,
    val event: JobStreamEvent
)
