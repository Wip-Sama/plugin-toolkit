package org.wip.plugintoolkit.features.job.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus

private const val COMPLETE_PROGRESS_FRACTION: Float = 1.0f

/**
 * Returns whether [status] represents an active/non-terminal job lifecycle state.
 */
internal fun isNonTerminalJobStatus(status: JobStatus): Boolean =
    status == JobStatus.Queued ||
        status == JobStatus.Running ||
        status == JobStatus.Paused ||
        status == JobStatus.PauseRequested

/**
 * Returns whether [progress] is the synthetic completion snapshot emitted by `JobManager`
 * right before publishing a finished job (`mainProgress >= 1.0f && estimatedRemainingMs == 0L`).
 */
internal fun isTerminalCompletionSnapshot(progress: JobProgress): Boolean =
    progress.mainProgress >= COMPLETE_PROGRESS_FRACTION && progress.estimatedRemainingMs == 0L

/**
 * Extracts a job's pre-completion predicted total duration in milliseconds when valid.
 *
 * Returns `null` for terminal statuses, missing/non-positive totals, `null` or
 * [EstimateConfidence.NONE] confidence, or synthetic terminal completion snapshots.
 */
internal fun extractCapturablePredictedTotalMs(
    status: JobStatus,
    progress: JobProgress
): Long? {
    if (!isNonTerminalJobStatus(status)) return null
    val predictedMs = progress.estimatedTotalMs ?: return null
    if (predictedMs <= 0L) return null
    val confidence = progress.estimateConfidence ?: return null
    if (confidence == EstimateConfidence.NONE) return null
    if (isTerminalCompletionSnapshot(progress)) return null
    return predictedMs
}

/**
 * App-lived tracker that captures each job's initial pre-completion predicted total duration
 * before `JobManager` overwrites `_jobProgress[jobId]` with actual duration on completion.
 *
 * Retains entries for jobs present in `jobs` or `endedJobs` and prunes cleared job IDs.
 */
class JobPredictedDurationTracker(
    jobManager: JobManager,
    scope: CoroutineScope
) {
    private val _predictions = MutableStateFlow<Map<String, Long>>(emptyMap())

    /**
     * Captured initial predicted total durations (ms) keyed by job ID.
     */
    val predictions: StateFlow<Map<String, Long>> = _predictions.asStateFlow()

    init {
        scope.launch {
            combine(
                jobManager.jobs,
                jobManager.endedJobs,
                jobManager.jobProgress
            ) { jobs, endedJobs, progressMap ->
                Triple(jobs, endedJobs, progressMap)
            }.collect { (jobs, endedJobs, progressMap) ->
                recordSnapshot(jobs, endedJobs, progressMap)
            }
        }
    }

    /**
     * Returns the initially captured predicted total duration in milliseconds for [jobId], if any.
     */
    fun getPredictedTotalMs(jobId: String): Long? = _predictions.value[jobId]

    /**
     * Updates captured predictions from a combined lifecycle snapshot, retaining only live/ended
     * job IDs and never overwriting an already-captured pre-completion prediction.
     */
    internal fun recordSnapshot(
        jobs: List<BackgroundJob>,
        endedJobs: List<BackgroundJob>,
        progressMap: Map<String, JobProgress>
    ) {
        val current = _predictions.value
        val retainedIds = HashSet<String>(jobs.size + endedJobs.size)
        for (job in jobs) retainedIds.add(job.id)
        for (job in endedJobs) retainedIds.add(job.id)

        val next = LinkedHashMap<String, Long>()
        for ((id, value) in current) {
            if (id in retainedIds) {
                next[id] = value
            }
        }
        for (job in jobs) {
            if (job.id in next) continue
            val progress = progressMap[job.id] ?: continue
            val captured = extractCapturablePredictedTotalMs(job.status, progress) ?: continue
            next[job.id] = captured
        }
        if (next != current) {
            _predictions.value = next
        }
    }
}
