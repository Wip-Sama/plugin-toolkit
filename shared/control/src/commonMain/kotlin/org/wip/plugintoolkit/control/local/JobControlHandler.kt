package org.wip.plugintoolkit.control.local

import co.touchlab.kermit.Logger
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.wip.plugintoolkit.control.model.JobDetailDto
import org.wip.plugintoolkit.control.model.JobHistoryDto
import org.wip.plugintoolkit.control.model.JobLogsDto
import org.wip.plugintoolkit.control.model.JobMetricsDto
import org.wip.plugintoolkit.control.model.JobStreamEvent
import org.wip.plugintoolkit.control.model.JobSummaryDto
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.JobReportFormatter
import org.wip.plugintoolkit.features.job.logic.SandboxCleanupManager
import org.wip.plugintoolkit.features.job.logic.ScratchDiskManager
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType

/**
 * Internal controller handler owning job queries, lifecycle controls, synchronized job streaming,
 * and unified orphan sandbox cleanup.
 */
internal class JobControlHandler(
    private val jobManager: JobManager,
    private val sandboxCleanupManager: SandboxCleanupManager,
    private val scratchDiskManager: ScratchDiskManager,
    private val timingHistoryRepository: TimingHistoryRepository? = null
) {
    fun listJobs(statusFilter: String?, typeFilter: String?): List<JobSummaryDto> {
        val all = (jobManager.jobs.value + jobManager.endedJobs.value).distinctBy { it.id }
        val normalizedStatus = statusFilter?.trim()?.lowercase()
        val normalizedType = typeFilter?.trim()?.lowercase()

        return all
            .filter { job ->
                val matchesStatus = when (normalizedStatus) {
                    null, "", "all" -> true
                    "active" -> job.status == JobStatus.Running ||
                        job.status == JobStatus.Queued ||
                        job.status == JobStatus.PauseRequested ||
                        job.status == JobStatus.Paused
                    "running" -> job.status == JobStatus.Running || job.status == JobStatus.PauseRequested
                    "queued" -> job.status == JobStatus.Queued
                    "paused" -> job.status == JobStatus.Paused
                    "ended" -> job.status == JobStatus.Completed ||
                        job.status == JobStatus.Failed ||
                        job.status == JobStatus.Cancelled
                    else -> job.status.name.equals(normalizedStatus, ignoreCase = true)
                }
                val matchesType = when (normalizedType) {
                    null, "", "all" -> true
                    "install" -> job.type == JobType.PluginInstallation
                    else -> job.type.name.equals(normalizedType, ignoreCase = true)
                }
                matchesStatus && matchesType
            }
            .map { toJobSummary(it) }
    }

    fun getJob(jobId: String): JobDetailDto = toJobDetail(requireJob(jobId))

    fun getJobLogs(jobId: String, tail: Int?, level: String?): JobLogsDto {
        requireJob(jobId)
        val raw = jobManager.jobLogs.value[jobId] ?: emptyList()
        val levelFiltered = if (!level.isNullOrBlank()) {
            raw.filter { it.contains("[$level]", ignoreCase = true) }
        } else {
            raw
        }
        val finalLines = if (tail != null && tail > 0) levelFiltered.takeLast(tail) else levelFiltered
        return JobLogsDto(jobId = jobId, lines = finalLines)
    }

    fun getJobMetrics(jobId: String): JobMetricsDto {
        val job = requireJob(jobId)
        return JobMetricsDto(jobId = jobId, metrics = job.executionMetrics)
    }

    fun getJobReport(jobId: String): String {
        val job = requireJob(jobId)
        val logs = jobManager.jobLogs.value[jobId] ?: emptyList()
        return JobReportFormatter.buildJobExportReport(job = job, logs = logs)
    }

    fun watchJob(jobId: String, includeExistingLogs: Boolean): Flow<JobStreamEvent> = channelFlow {
        val initialJob = findJob(jobId)
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Job '$jobId' not found.")

        val stateMutex = Mutex()
        var sentLogCount = if (includeExistingLogs) {
            0
        } else {
            jobManager.jobLogs.value[jobId]?.size ?: 0
        }
        var lastStatus: JobStatus? = null
        var finishedEmitted = false

        suspend fun emitPendingLogsLocked(lines: List<String>) {
            if (lines.size > sentLogCount) {
                val newLines = lines.subList(sentLogCount, lines.size).toList()
                sentLogCount = lines.size
                newLines.forEach { line ->
                    send(JobStreamEvent.LogAppended(jobId, line))
                }
            }
        }

        suspend fun emitTerminalLocked(job: BackgroundJob) {
            if (finishedEmitted) return
            emitPendingLogsLocked(jobManager.jobLogs.value[jobId] ?: emptyList())
            if (job.status != lastStatus) {
                lastStatus = job.status
                send(JobStreamEvent.StatusChanged(jobId, job.status, job.errorMessage))
            }
            finishedEmitted = true
            send(JobStreamEvent.Finished(jobId, toJobDetail(job)))
            close()
        }

        if (isTerminalStatus(initialJob.status)) {
            stateMutex.withLock {
                emitTerminalLocked(initialJob)
            }
            return@channelFlow
        }

        val logJob = launch {
            jobManager.jobLogs.collect { map ->
                val lines = map[jobId] ?: return@collect
                stateMutex.withLock {
                    if (finishedEmitted) return@withLock
                    emitPendingLogsLocked(lines)
                }
            }
        }

        val progressJob = launch {
            jobManager.jobProgress.collect { map ->
                val prog = map[jobId] ?: return@collect
                stateMutex.withLock {
                    if (finishedEmitted) return@withLock
                    send(JobStreamEvent.ProgressUpdated(jobId, prog))
                }
            }
        }

        val statusJob = launch {
            jobManager.jobs.collect { list ->
                val current = list.find { it.id == jobId } ?: return@collect
                stateMutex.withLock {
                    if (finishedEmitted) return@withLock
                    if (isTerminalStatus(current.status)) {
                        emitTerminalLocked(current)
                    } else if (current.status != lastStatus) {
                        lastStatus = current.status
                        send(JobStreamEvent.StatusChanged(jobId, current.status, current.errorMessage))
                    }
                }
            }
        }

        val endedJob = launch {
            jobManager.endedJobs.collect { list ->
                val finished = list.find { it.id == jobId } ?: return@collect
                stateMutex.withLock {
                    emitTerminalLocked(finished)
                }
            }
        }

        awaitClose {
            logJob.cancel()
            progressJob.cancel()
            statusJob.cancel()
            endedJob.cancel()
        }
    }

    suspend fun cancelJob(jobId: String, force: Boolean) {
        requireJob(jobId)
        jobManager.cancelJob(jobId, force = force)
    }

    suspend fun pauseJob(jobId: String) {
        requireJob(jobId)
        jobManager.pauseJob(jobId)
    }

    suspend fun resumeJob(jobId: String) {
        requireJob(jobId)
        jobManager.resumeJob(jobId)
    }

    suspend fun restartJob(jobId: String): JobDetailDto {
        val newId = jobManager.restartJob(jobId)
            ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Job '$jobId' not found.")
        return getJob(newId)
    }

    fun reorderJob(jobId: String, targetIndex: Int) {
        val jobs = jobManager.jobs.value
        val fromIndex = jobs.indexOfFirst { it.id == jobId }
        if (fromIndex == -1) {
            throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Active job '$jobId' not found in queue.")
        }
        val clamped = targetIndex.coerceIn(0, (jobs.size - 1).coerceAtLeast(0))
        jobManager.reorderQueue(fromIndex, clamped)
    }

    fun clearEndedJob(jobId: String) {
        jobManager.clearEndedJob(jobId)
    }

    fun clearAllEndedJobs() {
        jobManager.clearAllEndedJobs()
    }

    fun getJobHistory(limit: Int?): JobHistoryDto {
        val entries = jobManager.history.value
        val sliced = if (limit != null && limit > 0) entries.take(limit) else entries
        return JobHistoryDto(entries = sliced)
    }

    /**
     * Runs the single unified orphan `sandbox/` cleanup pass via [SandboxCleanupManager] and
     * returns the number of removed orphan `sandbox/` directories.
     */
    suspend fun cleanOrphanSandboxes(): Int {
        val activeIds = jobManager.activeJobIds.value
        val before = countOrphanSandboxes(activeIds)
        sandboxCleanupManager.cleanOrphanSandboxes(scratchDiskManager, activeIds)
        val after = countOrphanSandboxes(activeIds)
        val removed = (before - after).coerceAtLeast(0)
        Logger.i { "JobControlHandler: Cleaned $removed orphan sandbox directory(ies) (before=$before, after=$after)" }
        return removed
    }

    /**
     * Clears all statistical execution timing history used for time estimation.
     */
    suspend fun clearTimeEstimates() {
        val repo = timingHistoryRepository
            ?: throw ToolkitException(
                ToolkitErrorCode.UNSUPPORTED,
                "Timing history repository is not configured."
            )
        repo.clearAll()
        Logger.i { "JobControlHandler: Cleared all timing estimation history" }
    }

    internal fun findJob(jobId: String): BackgroundJob? =
        jobManager.jobs.value.find { it.id == jobId } ?: jobManager.endedJobs.value.find { it.id == jobId }

    internal fun requireJob(jobId: String): BackgroundJob =
        findJob(jobId) ?: throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Job '$jobId' not found.")

    internal fun toJobSummary(job: BackgroundJob): JobSummaryDto {
        val progress = jobManager.jobProgress.value[job.id]
        return JobSummaryDto(
            id = job.id,
            name = job.name,
            type = job.type,
            status = job.status,
            pluginId = job.pluginId,
            capabilityName = job.capabilityName,
            enqueuedAt = job.enqueuedAt.toString(),
            startedAt = job.startedAt?.toString(),
            completedAt = job.completedAt?.toString(),
            progress = progress?.mainProgress ?: if (job.status == JobStatus.Completed) 1f else 0f,
            progressMessage = progress?.mainMessage,
            isPausable = job.isPausable,
            isCancellable = job.isCancellable,
            hasResumeState = job.resumeState != null,
            errorMessage = job.errorMessage,
            estimatedRemainingMs = progress?.estimatedRemainingMs,
            estimatedTotalMs = progress?.estimatedTotalMs,
            estimateConfidence = progress?.estimateConfidence
        )
    }

    internal fun toJobDetail(job: BackgroundJob): JobDetailDto = JobDetailDto(
        summary = toJobSummary(job),
        parameters = job.parameters,
        result = job.result,
        progress = jobManager.jobProgress.value[job.id],
        executionMetrics = job.executionMetrics
    )

    internal fun countOrphanSandboxes(activeIds: Set<String>): Int {
        var count = 0
        for (root in scratchDiskManager.getAllCandidateRoots()) {
            count += countOrphanSandboxesInRoot(root, activeIds)
        }
        return count
    }

    private companion object {
        fun isTerminalStatus(status: JobStatus): Boolean =
            status == JobStatus.Completed || status == JobStatus.Failed || status == JobStatus.Cancelled
    }
}
