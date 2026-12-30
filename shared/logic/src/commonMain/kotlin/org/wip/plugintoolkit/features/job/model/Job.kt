package org.wip.plugintoolkit.features.job.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlin.time.Clock
import kotlin.time.Instant

@Serializable
enum class JobStatus {
    Queued,
    Running,
    PauseRequested,
    Paused,
    Completed,
    Failed,
    Cancelled
}

@Serializable
enum class JobType {
    Capability,
    Flow,
    Setup,
    Update,
    Validation,
    PluginAction,
    PluginInstallation
}

@Serializable
data class BackgroundJob(
    val id: String,
    val name: String,
    val type: JobType,
    val status: JobStatus = JobStatus.Queued,
    val enqueuedAt: Instant = Clock.System.now(),
    val startedAt: Instant? = null,
    val completedAt: Instant? = null,
    val errorMessage: String? = null,
    val pluginId: String,
    val capabilityName: String,
    // Using a map of strings for parameters for now to simplify serialization
    // In a real app, we might use JsonObject
    val parameters: Map<String, JsonElement> = emptyMap(),
    val result: String? = null, // Serialized result
    val resumeState: JsonElement? = null,
    val keepResult: Boolean = true,
    val isPausable: Boolean = false,
    val isCancellable: Boolean = true,
    val executionMetrics: JobExecutionMetrics? = null,
    val maxConcurrentExecutions: Int? = null,
    val scratchDir: String? = null,
    val accumulatedActiveMs: Long = 0L,
    val currentSegmentStartedAt: Instant? = null,
    val flowRunId: String? = null
)

@Serializable
data class ResourceUsageSample(
    val timestamp: Instant,
    val elapsedMs: Long,
    val ramUsageBytes: Long,
    val totalRamBytes: Long? = null,
    val processVramBytes: Long? = null,
    val systemVramUsedBytes: Long? = null,
    val systemVramTotalBytes: Long? = null,
    val processCpuPercent: Double? = null,
    val systemCpuPercent: Double? = null,
    val availableCores: Int? = null,
    val activeCapability: String? = null,
    val activeNodeId: String? = null
)

@Serializable
data class CapabilityExecutionMetric(
    val capabilityName: String,
    val durationMs: Long,
    val memoryUsageBytes: Long? = null,
    val totalMemoryBytes: Long? = null,
    val bytesRead: Long? = null,
    val bytesWritten: Long? = null,
    val networkBytesRead: Long? = null,
    val networkBytesWritten: Long? = null,
    val throughputBytesPerSec: Long? = null,
    val peakVramBytes: Long? = null,
    val avgProcessCpuPercent: Double? = null,
    val peakProcessCpuPercent: Double? = null,
    val avgSystemCpuPercent: Double? = null,
    val pluginId: String? = null,
    val nodeId: String? = null
)

@Serializable
data class JobExecutionMetrics(
    val startedAt: Instant? = null,
    val completedAt: Instant? = null,
    val totalDurationMs: Long = 0L,
    val memoryUsageBytes: Long? = null,
    val totalMemoryUsageBytes: Long? = null,
    val capabilityMetrics: List<CapabilityExecutionMetric> = emptyList(),
    val peakProcessVramBytes: Long? = null,
    val maxSystemVramBytes: Long? = null,
    val avgProcessCpuPercent: Double? = null,
    val peakProcessCpuPercent: Double? = null,
    val avgSystemCpuPercent: Double? = null,
    val availableCores: Int? = null,
    val resourceTimeline: List<ResourceUsageSample> = emptyList()
) {
    val totalDurationPerCapability: Map<String, Long>
        get() = capabilityMetrics
            .groupBy { it.capabilityName }
            .mapValues { (_, metrics) -> metrics.sumOf { it.durationMs } }

    val executionCountPerCapability: Map<String, Int>
        get() = capabilityMetrics
            .groupBy { it.capabilityName }
            .mapValues { (_, metrics) -> metrics.size }

    val metricsPerCapability: Map<String, List<CapabilityExecutionMetric>>
        get() = capabilityMetrics.groupBy { it.capabilityName }

    val peakMemoryPerCapability: Map<String, Long?>
        get() = capabilityMetrics
            .groupBy { it.capabilityName }
            .mapValues { (_, metrics) -> metrics.mapNotNull { it.memoryUsageBytes }.maxOrNull() }

    val peakVramPerCapability: Map<String, Long?>
        get() = capabilityMetrics
            .groupBy { it.capabilityName }
            .mapValues { (_, metrics) -> metrics.mapNotNull { it.peakVramBytes }.maxOrNull() }

    val totalMemoryPerCapability: Map<String, Long?>
        get() = capabilityMetrics
            .groupBy { it.capabilityName }
            .mapValues { (_, metrics) ->
                metrics.mapNotNull { it.totalMemoryBytes ?: it.memoryUsageBytes }.sum().takeIf { it > 0L }
            }

    val totalBytesReadPerCapability: Map<String, Long>
        get() = capabilityMetrics
            .groupBy { it.capabilityName }
            .mapValues { (_, metrics) -> metrics.sumOf { it.bytesRead ?: 0L } }

    val totalBytesWrittenPerCapability: Map<String, Long>
        get() = capabilityMetrics
            .groupBy { it.capabilityName }
            .mapValues { (_, metrics) -> metrics.sumOf { it.bytesWritten ?: 0L } }

    val averageThroughputPerCapability: Map<String, Long?>
        get() = capabilityMetrics
            .groupBy { it.capabilityName }
            .mapValues { (_, metrics) ->
                val throughputs = metrics.mapNotNull { it.throughputBytesPerSec }.filter { it > 0L }
                if (throughputs.isEmpty()) null else throughputs.sum() / throughputs.size
            }

    val effectiveTotalMemoryUsageBytes: Long?
        get() = totalMemoryUsageBytes
            ?: capabilityMetrics.mapNotNull { it.totalMemoryBytes ?: it.memoryUsageBytes }.sum().takeIf { it > 0L }
            ?: memoryUsageBytes
}


@Serializable
data class JobHistoryEntry(
    val jobId: String,
    val jobName: String,
    val timestamp: Instant = Clock.System.now(),
    val event: String, // "Started", "Stopped", "Failed", etc.
    val details: String? = null
)
