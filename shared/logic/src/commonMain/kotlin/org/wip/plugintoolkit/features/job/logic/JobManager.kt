package org.wip.plugintoolkit.features.job.logic

import co.touchlab.kermit.Logger
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import org.wip.plugintoolkit.api.JobHandle
import org.wip.plugintoolkit.api.PluginLogger
import org.wip.plugintoolkit.api.ProgressData
import org.wip.plugintoolkit.api.ProgressDisplayMode
import org.wip.plugintoolkit.api.RelativePath
import org.wip.plugintoolkit.core.loomDispatcher
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.JobHistoryEntry
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.model.TimeEstimate
import org.wip.plugintoolkit.core.utils.FileUtils
import org.wip.plugintoolkit.features.plugin.logic.DefaultPluginFileSystem
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.core.utils.MemoryUtils
import org.wip.plugintoolkit.features.job.utils.ProcessMemoryUtils
import org.wip.plugintoolkit.features.job.utils.ProcessGpuUtils
import org.wip.plugintoolkit.features.job.utils.ProcessCpuUtils
import org.wip.plugintoolkit.features.job.model.CapabilityExecutionMetric
import org.wip.plugintoolkit.features.job.model.JobExecutionMetrics
import org.wip.plugintoolkit.features.job.model.ResourceUsageSample
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.Volatile
import kotlin.math.round
import kotlin.time.Clock
import kotlin.time.Instant

class JobManager private constructor(
    /** Injected [AppScope] for managing job lifecycles and worker coordination. */
    private val scope: CoroutineScope,
    internal val settingsRepository: SettingsRepository,
    scratchDiskManager: ScratchDiskManager?,
    workerDependencies: JobWorkerDependencies?,
    private val jobRepository: JobRepository,
    private val saveDebounceMs: Long,
    private val onSaveJobs: (suspend (List<BackgroundJob>) -> Unit)?,
    private val clock: () -> Instant
) {
    constructor(
        /** Injected [AppScope] for managing job lifecycles and worker coordination. */
        scope: CoroutineScope,
        settingsRepository: SettingsRepository,
        scratchDiskManager: ScratchDiskManager? = null,
        workerDependencies: JobWorkerDependencies? = null
    ) : this(
        scope = scope,
        settingsRepository = settingsRepository,
        scratchDiskManager = scratchDiskManager,
        workerDependencies = workerDependencies,
        jobRepository = JobRepository(settingsRepository.persistence),
        saveDebounceMs = DEFAULT_JOBS_SAVE_DEBOUNCE_MS,
        onSaveJobs = null,
        clock = { Clock.System.now() }
    )

    internal val scratchDiskManager: ScratchDiskManager =
        scratchDiskManager
            ?: workerDependencies?.scratchDiskManager
            ?: ScratchDiskManager(settingsRepository, settingsRepository.persistence)

    internal val workerDependencies: JobWorkerDependencies =
        workerDependencies ?: JobWorkerDependencies(
            settingsRepository = settingsRepository,
            settingsPersistence = settingsRepository.persistence,
            scratchDiskManager = this.scratchDiskManager
        )
    private val maxConcurrentJobs get() = maxOf(1, settingsRepository.settings.value.jobs.maxConcurrentJobs)
    private val maxEndedJobs get() = settingsRepository.settings.value.jobs.maxEndedJobs
    private val maxHistoryLength get() = settingsRepository.settings.value.jobs.maxHistoryLength

    private val _jobs = MutableStateFlow<List<BackgroundJob>>(emptyList())
    val jobs: StateFlow<List<BackgroundJob>> = _jobs.asStateFlow()

    val activeJobIds: StateFlow<Set<String>> = _jobs.map { list ->
        list.filter { it.status == JobStatus.Queued || it.status == JobStatus.Running || it.status == JobStatus.PauseRequested || it.status == JobStatus.Paused }.map { it.id }.toSet()
    }.stateIn(scope, SharingStarted.Eagerly, emptySet())

    fun isJobPendingOrRunning(jobId: String): Boolean {
        return _jobs.value.any { it.id == jobId && (it.status == JobStatus.Queued || it.status == JobStatus.Running || it.status == JobStatus.PauseRequested || it.status == JobStatus.Paused) }
    }

    private val _endedJobs = MutableStateFlow<List<BackgroundJob>>(emptyList())
    val endedJobs: StateFlow<List<BackgroundJob>> = _endedJobs.asStateFlow()

    private val _jobProgress = MutableStateFlow<Map<String, org.wip.plugintoolkit.features.job.model.JobProgress>>(emptyMap())
    val jobProgress: StateFlow<Map<String, org.wip.plugintoolkit.features.job.model.JobProgress>> = _jobProgress.asStateFlow()

    private val _history = MutableStateFlow<List<JobHistoryEntry>>(emptyList())
    val history: StateFlow<List<JobHistoryEntry>> = _history.asStateFlow()

    private val _jobLogs = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val jobLogs: StateFlow<Map<String, List<String>>> = _jobLogs.asStateFlow()

    private val workersMutex = Mutex()
    private val workers = mutableListOf<JobWorker>()
    private val retiringWorkers = mutableListOf<JobWorker>()
    private val isStopped = atomic(false)
    private val managerLifecycleJob: Job

    // Channel to signal workers that a new job is available.
    // CONFLATED means if multiple jobs are added rapidly, we wake up at least one worker.
    private val jobSignal = Channel<Unit>(Channel.CONFLATED)

    private class ActiveJobHandle(
        val handle: JobHandle,
        var pauseForwarded: Boolean = false
    )

    // Mutex strictly for managing the active handles map, avoiding global contention.
    private val handlesMutex = Mutex()
    private val activeJobHandles = mutableMapOf<String, ActiveJobHandle>()

    private val settingsPersistence: org.wip.plugintoolkit.features.settings.logic.SettingsPersistence =
        settingsRepository.persistence
    private val initialLoadCompleted = CompletableDeferred<Boolean>()
    private val jobsPersistMutex = Mutex()
    private val jobsSaveChannel = Channel<Unit>(Channel.CONFLATED)
    private var lastPersistedJobs: List<BackgroundJob>? = null

    private class JobLiveEtaState(
        @Volatile var priorEstimate: TimeEstimate? = null,
        @Volatile var lastColdStartSmoothedRemainingMs: Long? = null,
        @Volatile var frozenSnapshot: LiveEtaSnapshot? = null
    )

    private val lastLoggedProgress = ConcurrentHashMap<String, String>()
    private val activeJobEtaStates = ConcurrentHashMap<String, JobLiveEtaState>()
    private val activeJobCapabilityMetrics = ConcurrentHashMap<String, CopyOnWriteArrayList<CapabilityExecutionMetric>>()
    private val activeJobPeakMemory = ConcurrentHashMap<String, Long>()
    private val activeJobPeakVram = ConcurrentHashMap<String, Long>()
    private val activeJobPeakCpu = ConcurrentHashMap<String, Double>()
    private val activeJobResourceTimeline = ConcurrentHashMap<String, CopyOnWriteArrayList<ResourceUsageSample>>()
    private val finalizingJobIds = ConcurrentHashMap.newKeySet<String>()
    private val flowConcurrencyLimits = ConcurrentHashMap<String, Int>()
    private val capabilityConcurrencyLimits = ConcurrentHashMap<Pair<String, String>, Int>()

    internal fun isJobFinalizing(jobId: String): Boolean = jobId in finalizingJobIds

    fun setFlowMaxConcurrent(flowName: String, maxConcurrent: Int?) {
        if (maxConcurrent != null && maxConcurrent > 0) {
            flowConcurrencyLimits[flowName] = maxConcurrent
        } else {
            flowConcurrencyLimits.remove(flowName)
        }
        jobSignal.trySend(Unit)
    }

    fun getFlowMaxConcurrent(flowName: String): Int? = flowConcurrencyLimits[flowName]

    fun setCapabilityMaxConcurrent(pluginId: String, capabilityName: String, maxConcurrent: Int?) {
        val key = Pair(pluginId, capabilityName)
        if (maxConcurrent != null && maxConcurrent > 0) {
            capabilityConcurrencyLimits[key] = maxConcurrent
        } else {
            capabilityConcurrencyLimits.remove(key)
        }
        jobSignal.trySend(Unit)
    }

    fun getCapabilityMaxConcurrent(pluginId: String, capabilityName: String): Int? =
        capabilityConcurrencyLimits[Pair(pluginId, capabilityName)]

    fun recordCapabilityMetric(
        jobId: String,
        capabilityName: String,
        durationMs: Long,
        memoryBytes: Long? = null,
        totalMemoryBytes: Long? = null,
        bytesRead: Long? = null,
        bytesWritten: Long? = null,
        networkBytesRead: Long? = null,
        networkBytesWritten: Long? = null,
        throughputBytesPerSec: Long? = null,
        peakVramBytes: Long? = null,
        avgProcessCpuPercent: Double? = null,
        peakProcessCpuPercent: Double? = null,
        avgSystemCpuPercent: Double? = null,
        pluginId: String? = null,
        nodeId: String? = null
    ) {
        val list = activeJobCapabilityMetrics.computeIfAbsent(jobId) { CopyOnWriteArrayList() }
        list.add(
            CapabilityExecutionMetric(
                capabilityName = capabilityName,
                durationMs = durationMs,
                memoryUsageBytes = memoryBytes,
                totalMemoryBytes = totalMemoryBytes,
                bytesRead = bytesRead,
                bytesWritten = bytesWritten,
                networkBytesRead = networkBytesRead,
                networkBytesWritten = networkBytesWritten,
                throughputBytesPerSec = throughputBytesPerSec,
                peakVramBytes = peakVramBytes,
                avgProcessCpuPercent = avgProcessCpuPercent,
                peakProcessCpuPercent = peakProcessCpuPercent,
                avgSystemCpuPercent = avgSystemCpuPercent,
                pluginId = pluginId,
                nodeId = nodeId
            )
        )
        if (memoryBytes != null && memoryBytes > 0L) {
            activeJobPeakMemory.compute(jobId) { _, current ->
                kotlin.math.max(current ?: 0L, memoryBytes)
            }
        }
        if (peakVramBytes != null && peakVramBytes > 0L) {
            activeJobPeakVram.compute(jobId) { _, current ->
                kotlin.math.max(current ?: 0L, peakVramBytes)
            }
        }
        val effectiveCpu = peakProcessCpuPercent ?: avgProcessCpuPercent
        if (effectiveCpu != null && effectiveCpu > 0.0) {
            activeJobPeakCpu.compute(jobId) { _, current ->
                kotlin.math.max(current ?: 0.0, effectiveCpu)
            }
        }
    }

    fun recordLivePeakMemory(jobId: String, memoryBytes: Long) {
        if (memoryBytes <= 0L) return
        activeJobPeakMemory.compute(jobId) { _, current ->
            kotlin.math.max(current ?: 0L, memoryBytes)
        }
    }

    fun getLivePeakMemory(jobId: String): Long? = activeJobPeakMemory[jobId]

    fun recordLivePeakVram(jobId: String, vramBytes: Long) {
        if (vramBytes <= 0L) return
        activeJobPeakVram.compute(jobId) { _, current ->
            kotlin.math.max(current ?: 0L, vramBytes)
        }
    }

    fun getLivePeakVram(jobId: String): Long? = activeJobPeakVram[jobId]

    fun recordLivePeakCpu(jobId: String, cpuPercent: Double) {
        if (cpuPercent <= 0.0) return
        activeJobPeakCpu.compute(jobId) { _, current ->
            kotlin.math.max(current ?: 0.0, cpuPercent)
        }
    }

    fun getLivePeakCpu(jobId: String): Double? = activeJobPeakCpu[jobId]

    fun recordResourceSample(jobId: String, sample: ResourceUsageSample) {
        val list = activeJobResourceTimeline.computeIfAbsent(jobId) { CopyOnWriteArrayList() }
        list.add(sample)
    }

    fun getResourceTimeline(jobId: String): List<ResourceUsageSample> =
        activeJobResourceTimeline[jobId]?.toList() ?: emptyList()

    init {
        managerLifecycleJob = scope.launch {
            var loadReachedCompletion = false
            try {
                val savedJobs = jobRepository.loadJobs()
                val (activeSaved, endedSaved) = savedJobs.partition {
                    it.status == JobStatus.Queued || it.status == JobStatus.Running || it.status == JobStatus.Paused || it.status == JobStatus.PauseRequested
                }
                _jobs.update { currentJobs ->
                    val newJobIds = currentJobs.map { it.id }.toSet()
                    activeSaved.filterNot { it.id in newJobIds } + currentJobs
                }
                if (endedSaved.isNotEmpty()) {
                    _endedJobs.update { currentEnded ->
                        (endedSaved + currentEnded).distinctBy { it.id }.take(maxEndedJobs)
                    }
                }
                jobsPersistMutex.withLock {
                    if (savedJobs == _jobs.value) {
                        lastPersistedJobs = savedJobs
                    }
                }

                // Wake up workers in case we loaded queued jobs
                if (_jobs.value.any { it.status == JobStatus.Queued }) {
                    jobSignal.trySend(Unit)
                }
                loadReachedCompletion = true
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Logger.e(e) { "Error loading jobs from repository" }
                loadReachedCompletion = true
            } finally {
                initialLoadCompleted.complete(loadReachedCompletion)
            }

            // Start workers after initial load
            adjustWorkers(maxConcurrentJobs)

            // Coalesce rapid _jobs updates through a CONFLATED channel and debounced writer loop.
            launch {
                _jobs.collect {
                    jobsSaveChannel.trySend(Unit)
                }
            }
            launch {
                for (ignored in jobsSaveChannel) {
                    if (saveDebounceMs > 0L) {
                        delay(saveDebounceMs)
                    }
                    jobsSaveChannel.tryReceive()
                    persistJobsSnapshot()
                }
            }

            // Observe live changes to maxConcurrentJobs setting
            launch {
                settingsRepository.settings
                    .map { maxOf(1, it.jobs.maxConcurrentJobs) }
                    .distinctUntilChanged()
                    .collect { targetWorkers ->
                        adjustWorkers(targetWorkers)
                        jobSignal.trySend(Unit)
                    }
            }
        }
        managerLifecycleJob.invokeOnCompletion {
            initialLoadCompleted.complete(false)
        }
    }

    private suspend fun persistJobsSnapshot() {
        try {
            jobsPersistMutex.withLock {
                val snapshot = _jobs.value
                if (snapshot == lastPersistedJobs) return@withLock
                val customSaver = onSaveJobs
                if (customSaver != null) {
                    customSaver(snapshot)
                } else {
                    jobRepository.saveJobsOrThrow(snapshot)
                }
                lastPersistedJobs = snapshot
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Logger.e(e) { "JobManager: Error persisting jobs; debounced auto-save remains active" }
        }
    }

    /**
     * Immediately persists the current active job list to disk without waiting on the debounce timer.
     * Intended for graceful shutdown and short-lived CLI runs.
     */
    suspend fun flushJobs() {
        val loaded = initialLoadCompleted.await()
        if (!loaded && _jobs.value.isEmpty()) {
            return
        }
        persistJobsSnapshot()
    }

    private suspend fun adjustWorkers(targetCount: Int) {
        workersMutex.withLock {
            if (isStopped.value) return
            retiringWorkers.removeAll { it.lifecycleJob.isCompleted }
            if (targetCount > workers.size) {
                for (i in workers.size until targetCount) {
                    val worker = JobWorker(i, this, scope, workerDependencies)
                    workers.add(worker)
                    worker.start()
                }
            } else if (targetCount < workers.size) {
                val excessCount = workers.size - targetCount
                val excessWorkers = workers.takeLast(excessCount)
                repeat(excessCount) {
                    workers.removeAt(workers.lastIndex)
                }
                excessWorkers.forEach {
                    it.stopGracefully()
                    if (!it.lifecycleJob.isCompleted) {
                        retiringWorkers.add(it)
                    }
                }
            }
        }
    }

    fun enqueueJob(job: BackgroundJob) {
        // Remove previous ended jobs of the same ID or capability/flow that should not be saved in history
        var idsToRemove: Set<String> = emptySet()
        _endedJobs.update { currentList ->
            idsToRemove = emptySet()
            val jobsToRemove = currentList.filter {
                it.id == job.id || (
                    it.pluginId == job.pluginId &&
                    it.capabilityName == job.capabilityName &&
                    !it.keepResult
                )
            }
            if (jobsToRemove.isNotEmpty()) {
                val ids = jobsToRemove.map { it.id }.toSet()
                idsToRemove = ids
                currentList.filterNot { it.id in ids }
            } else {
                currentList
            }
        }
        if (idsToRemove.isNotEmpty()) {
            _jobLogs.update { currentLogs ->
                currentLogs.filterKeys { it !in idsToRemove }
            }
            idsToRemove.forEach { clearJobMetrics(it) }
        }
        clearJobMetrics(job.id)

        _jobs.update { currentList ->
            val filtered = currentList.filterNot {
                it.id == job.id || (
                    !job.keepResult &&
                    it.pluginId == job.pluginId &&
                    it.capabilityName == job.capabilityName &&
                    (it.status == JobStatus.Completed || it.status == JobStatus.Failed || it.status == JobStatus.Cancelled)
                )
            }
            filtered + job.copy(
                status = JobStatus.Queued,
                enqueuedAt = clock(),
                accumulatedActiveMs = job.accumulatedActiveMs.coerceAtLeast(0L),
                currentSegmentStartedAt = null
            )
        }
        addHistoryEntryInternal(job.id, job.name, "Enqueued")
        Logger.i { "Job ${job.id} (${job.name}) enqueued (type=${job.type}, plugin=${job.pluginId})" }
        jobSignal.trySend(Unit)
    }

    fun updateJob(jobId: String, update: (BackgroundJob) -> BackgroundJob) {
        _jobs.update { currentList ->
            currentList.map { if (it.id == jobId) update(it) else it }
        }
    }

    /**
     * Returns the current accumulated active execution duration in milliseconds for [jobId],
     * excluding queued and paused idle time.
     */
    internal fun getActiveDurationMs(
        jobId: String,
        now: Instant = clock()
    ): Long {
        val job = _jobs.value.find { it.id == jobId }
            ?: _endedJobs.value.find { it.id == jobId }
            ?: return 0L
        return computeActiveDurationMs(job, now)
    }

    /**
     * Registers a precomputed historical [TimeEstimate] for [jobId] and publishes its initial
     * live ETA snapshot into [jobProgress] when time estimation is enabled and the job is active.
     */
    fun setJobTimeEstimate(jobId: String, estimate: TimeEstimate?) {
        if (!settingsRepository.settings.value.jobs.enableTimeEstimation) {
            activeJobEtaStates.remove(jobId)
            return
        }
        val state = activeJobEtaStates.computeIfAbsent(jobId) { JobLiveEtaState() }
        state.priorEstimate = estimate
        state.lastColdStartSmoothedRemainingMs = null

        val job = _jobs.value.find { it.id == jobId } ?: return
        if (job.status == JobStatus.Paused || job.status == JobStatus.PauseRequested) {
            return
        }
        if (estimate != null && estimate.hasEstimate) {
            val activeElapsedMs = computeActiveDurationMs(job, clock())
            _jobProgress.update { curr ->
                val currentProgress = curr[jobId] ?: JobProgress()
                val progressArg = if (currentProgress.mainDisplayMode == ProgressDisplayMode.INDETERMINATE) {
                    null
                } else {
                    currentProgress.mainProgress.takeIf { it > 0f }
                }
                val snapshot = LiveEtaCalculator.computeSingleStepEta(
                    priorTotalMs = estimate.expectedMs,
                    priorConfidence = estimate.confidence,
                    activeElapsedMs = activeElapsedMs,
                    progress = progressArg
                ) ?: return@update curr
                curr + (jobId to currentProgress.copy(
                    estimatedRemainingMs = snapshot.estimatedRemainingMs,
                    estimatedTotalMs = snapshot.estimatedTotalMs,
                    estimateConfidence = snapshot.confidence
                ))
            }
        }
    }

    /**
     * Refreshes the live blended ETA snapshot for a running single-capability job at [now].
     * Preserves the frozen ETA snapshot when the job is [JobStatus.Paused] or [JobStatus.PauseRequested].
     */
    fun refreshLiveEta(jobId: String, now: Instant = clock()) {
        if (!settingsRepository.settings.value.jobs.enableTimeEstimation) return
        val job = _jobs.value.find { it.id == jobId } ?: return
        if (job.type != JobType.Capability) return
        if (job.status == JobStatus.Paused || job.status == JobStatus.PauseRequested) return
        if (job.status != JobStatus.Running) return

        val existing = _jobProgress.value[jobId] ?: JobProgress()
        val eta = computeCapabilityLiveEta(
            job = job,
            progress = existing.mainProgress,
            displayMode = existing.mainDisplayMode,
            now = now
        ) ?: return

        _jobProgress.update { curr ->
            val currentProgress = curr[jobId] ?: JobProgress()
            curr + (jobId to currentProgress.copy(
                estimatedRemainingMs = eta.estimatedRemainingMs,
                estimatedTotalMs = eta.estimatedTotalMs,
                estimateConfidence = eta.confidence
            ))
        }
    }

    private fun freezeJobEtaSnapshot(jobId: String) {
        val currentProgress = _jobProgress.value[jobId] ?: return
        val rem = currentProgress.estimatedRemainingMs ?: return
        val tot = currentProgress.estimatedTotalMs ?: return
        val conf = currentProgress.estimateConfidence ?: return
        val state = activeJobEtaStates.computeIfAbsent(jobId) { JobLiveEtaState() }
        if (state.frozenSnapshot == null) {
            state.frozenSnapshot = LiveEtaSnapshot(
                estimatedRemainingMs = rem,
                estimatedTotalMs = tot,
                confidence = conf
            )
        }
    }

    private fun unfreezeJobEtaSnapshot(jobId: String) {
        activeJobEtaStates[jobId]?.frozenSnapshot = null
    }

    private fun computeCapabilityLiveEta(
        job: BackgroundJob,
        progress: Float,
        displayMode: ProgressDisplayMode,
        now: Instant
    ): LiveEtaSnapshot? {
        val etaState = activeJobEtaStates.computeIfAbsent(job.id) { JobLiveEtaState() }
        val prior = etaState.priorEstimate?.takeIf { it.hasEstimate }
        val effectiveProgress = if (displayMode == ProgressDisplayMode.INDETERMINATE) null else progress
        val activeElapsedMs = computeActiveDurationMs(job, now)
        val snapshot = LiveEtaCalculator.computeSingleStepEta(
            priorTotalMs = prior?.expectedMs,
            priorConfidence = prior?.confidence ?: EstimateConfidence.NONE,
            activeElapsedMs = activeElapsedMs,
            progress = effectiveProgress,
            previousSmoothedRemainingMs = etaState.lastColdStartSmoothedRemainingMs
        )
        if (prior == null && snapshot != null) {
            etaState.lastColdStartSmoothedRemainingMs = snapshot.estimatedRemainingMs
        }
        return snapshot
    }

    /**
     * Computes total active execution duration for [job] as of [now], summing prior paused/completed
     * active segments with the currently running segment (if any) while excluding queued or paused idle time.
     */
    private fun computeActiveDurationMs(
        job: BackgroundJob,
        now: Instant
    ): Long {
        val accumulated = job.accumulatedActiveMs.coerceAtLeast(0L)
        val segmentStart = job.currentSegmentStartedAt
        return if (segmentStart != null) {
            accumulated + (now - segmentStart).inWholeMilliseconds.coerceAtLeast(0L)
        } else if (
            accumulated == 0L &&
            (job.status == JobStatus.Running || job.status == JobStatus.PauseRequested) &&
            job.startedAt != null
        ) {
            (now - job.startedAt).inWholeMilliseconds.coerceAtLeast(0L)
        } else {
            accumulated
        }
    }

    private fun createExecutionMetrics(
        jobId: String,
        startedAt: kotlin.time.Instant,
        completedAt: kotlin.time.Instant,
        currentMem: Long,
        totalDurationMs: Long = (completedAt - startedAt).inWholeMilliseconds.coerceAtLeast(0L)
    ): JobExecutionMetrics {
        val totalDuration = totalDurationMs.coerceAtLeast(0L)
        val recordedPeak = activeJobPeakMemory.remove(jobId) ?: 0L
        val peakMem = kotlin.math.max(recordedPeak, currentMem)
        val capMetrics = activeJobCapabilityMetrics.remove(jobId)?.toList() ?: emptyList()
        val totalCapMem = capMetrics.mapNotNull { it.memoryUsageBytes }.sum().takeIf { it > 0L }
        val totalMem = totalCapMem ?: if (peakMem > 0L) peakMem else null

        val timeline = activeJobResourceTimeline.remove(jobId)?.toList() ?: emptyList()
        val recordedPeakVram = activeJobPeakVram.remove(jobId)
        val timelinePeakVram = timeline.mapNotNull { it.processVramBytes }.maxOrNull()
        val peakVram = listOfNotNull(recordedPeakVram, timelinePeakVram).maxOrNull()
        val maxSysVram = ProcessGpuUtils.getSystemVramBytes()?.second
        val cores = ProcessCpuUtils.getAvailableProcessors()

        val recordedPeakCpu = activeJobPeakCpu.remove(jobId)
        val capPeakCpu = capMetrics.mapNotNull { it.peakProcessCpuPercent ?: it.avgProcessCpuPercent }.maxOrNull()
        val timelinePeakCpu = timeline.mapNotNull { it.processCpuPercent }.maxOrNull()
        val peakProcCpu = listOfNotNull(recordedPeakCpu, timelinePeakCpu, capPeakCpu).maxOrNull()

        val capAvgCpu = capMetrics.mapNotNull { it.avgProcessCpuPercent }.takeIf { it.isNotEmpty() }?.let {
            round(it.sum() / it.size * 10.0) / 10.0
        }
        val avgProcCpu = timeline.mapNotNull { it.processCpuPercent }.takeIf { it.isNotEmpty() }?.let {
            round(it.sum() / it.size * 10.0) / 10.0
        } ?: capAvgCpu
        val avgSysCpu = timeline.mapNotNull { it.systemCpuPercent }.takeIf { it.isNotEmpty() }?.let {
            round(it.sum() / it.size * 10.0) / 10.0
        }

        return JobExecutionMetrics(
            startedAt = startedAt,
            completedAt = completedAt,
            totalDurationMs = totalDuration,
            memoryUsageBytes = if (peakMem > 0L) peakMem else null,
            totalMemoryUsageBytes = totalMem,
            capabilityMetrics = capMetrics,
            peakProcessVramBytes = peakVram,
            maxSystemVramBytes = maxSysVram,
            avgProcessCpuPercent = avgProcCpu,
            peakProcessCpuPercent = peakProcCpu,
            avgSystemCpuPercent = avgSysCpu,
            availableCores = cores,
            resourceTimeline = timeline
        )
    }

    private fun appendEndedJob(finishedJob: BackgroundJob) {
        var evictedIds: List<String> = emptyList()
        _endedJobs.update { currentEnded ->
            evictedIds = emptyList()
            val combined = listOf(finishedJob) + currentEnded.filterNot { it.id == finishedJob.id }
            if (combined.size > maxEndedJobs) {
                evictedIds = combined.drop(maxEndedJobs).map { it.id }
                combined.take(maxEndedJobs)
            } else {
                combined
            }
        }
        evictedIds.forEach { clearJobMetrics(it) }
    }

    suspend fun cancelJob(jobId: String, force: Boolean = false) {
        if (!finalizingJobIds.add(jobId)) return
        var cancelledJob: BackgroundJob? = null
        try {
            val candidate = _jobs.value.find { it.id == jobId }
            if (candidate == null || (
                    candidate.status != JobStatus.Running &&
                    candidate.status != JobStatus.Queued &&
                    candidate.status != JobStatus.Paused &&
                    candidate.status != JobStatus.PauseRequested
                )
            ) {
                return
            }
            cancelledJob = candidate
            val completedAt = clock()
            val startedAt = candidate.startedAt ?: candidate.enqueuedAt
            val activeDurationMs = computeActiveDurationMs(candidate, completedAt)

            try {
                lastLoggedProgress.remove(jobId)
                activeJobEtaStates.remove(jobId)
                val currentMem = MemoryUtils.getCurrentMemoryUsageBytes() + ProcessMemoryUtils.getAllDescendantsMemoryBytes()
                val metrics = createExecutionMetrics(jobId, startedAt, completedAt, currentMem, activeDurationMs)
                val finishedJob = candidate.copy(
                    status = JobStatus.Cancelled,
                    completedAt = completedAt,
                    accumulatedActiveMs = activeDurationMs,
                    currentSegmentStartedAt = null,
                    executionMetrics = metrics
                )
                // Publish to _endedJobs before removing from _jobs so concurrent lookups never observe a null gap.
                appendEndedJob(finishedJob)
                _jobs.update { currentList -> currentList.filterNot { it.id == jobId } }
            } finally {
                withContext(NonCancellable) {
                    val handleToCancel = handlesMutex.withLock {
                        activeJobHandles.remove(jobId)?.handle
                    }
                    handleToCancel?.cancel(force = force)
                }
            }
        } finally {
            finalizingJobIds.remove(jobId)
        }

        addHistoryEntryInternal(jobId, cancelledJob.name, "Cancelled")
        Logger.i { "Job $jobId (${cancelledJob.name}) cancelled (force=$force)" }
        // Wake up any workers waiting for jobs in case this was the only job they were waiting for
        // or in case we want to re-evaluate the queue immediately.
        jobSignal.trySend(Unit)
    }

    suspend fun pauseJob(jobId: String) {
        var pausedQueuedJob: BackgroundJob? = null
        var pauseRequestedJob: BackgroundJob? = null
        _jobs.update { currentList ->
            pausedQueuedJob = null
            pauseRequestedJob = null
            if (jobId in finalizingJobIds) return@update currentList
            val job = currentList.find { it.id == jobId } ?: return@update currentList
            when (job.status) {
                JobStatus.Queued -> {
                    val updated = job.copy(status = JobStatus.Paused)
                    pausedQueuedJob = updated
                    currentList.map { if (it.id == jobId) updated else it }
                }
                JobStatus.Running -> {
                    val updated = job.copy(status = JobStatus.PauseRequested)
                    pauseRequestedJob = updated
                    currentList.map { if (it.id == jobId) updated else it }
                }
                else -> currentList
            }
        }

        val queued = pausedQueuedJob
        val running = pauseRequestedJob
        if (queued != null) {
            freezeJobEtaSnapshot(jobId)
            addHistoryEntryInternal(jobId, queued.name, "Paused")
            Logger.i { "Job $jobId (${queued.name}) paused directly from queued state" }
            saveResumeState(queued)
            jobSignal.trySend(Unit)
        } else if (running != null) {
            freezeJobEtaSnapshot(jobId)
            val handleToPause = handlesMutex.withLock {
                val entry = activeJobHandles[jobId]
                if (entry != null && !entry.pauseForwarded) {
                    entry.pauseForwarded = true
                    entry.handle
                } else {
                    null
                }
            }
            handleToPause?.pause()
            addHistoryEntryInternal(jobId, running.name, "Pause Requested")
            Logger.i { "Job $jobId (${running.name}) pause requested" }
            jobSignal.trySend(Unit)
        }
    }

    private fun isJobSchedulable(job: BackgroundJob, currentList: List<BackgroundJob>): Boolean {
        if (job.status != JobStatus.Queued) return false
        if (job.type == JobType.Flow) {
            val limit = job.maxConcurrentExecutions ?: getFlowMaxConcurrent(job.capabilityName)
            if (limit != null && limit > 0) {
                val runningFlows = currentList.count {
                    it.type == JobType.Flow && it.capabilityName == job.capabilityName &&
                            (it.status == JobStatus.Running || it.status == JobStatus.PauseRequested)
                }
                if (runningFlows >= limit) return false
            }
        } else if (job.type == JobType.Capability) {
            val limit = job.maxConcurrentExecutions ?: getCapabilityMaxConcurrent(job.pluginId, job.capabilityName)
            if (limit != null && limit > 0) {
                val runningCaps = currentList.count {
                    it.type == JobType.Capability && it.pluginId == job.pluginId && it.capabilityName == job.capabilityName &&
                            (it.status == JobStatus.Running || it.status == JobStatus.PauseRequested)
                }
                if (runningCaps >= limit) return false
            }
        }
        return true
    }

    suspend fun resumeJob(jobId: String) {
        if (!finalizingJobIds.add(jobId)) return
        var resumedJob: BackgroundJob? = null
        try {
            _jobs.update { currentList ->
                resumedJob = null
                val job = currentList.find { it.id == jobId }
                if (job != null && (job.status == JobStatus.Paused || (job.status == JobStatus.Failed && job.resumeState != null))) {
                    val updated = job.copy(
                        status = JobStatus.Queued,
                        errorMessage = null,
                        completedAt = null,
                        currentSegmentStartedAt = null
                    )
                    resumedJob = updated
                    currentList.map { if (it.id == jobId) updated else it }
                } else {
                    currentList
                }
            }

            if (resumedJob == null) {
                var claimedEnded: BackgroundJob? = null
                _endedJobs.update { currentEnded ->
                    claimedEnded = null
                    val ended = currentEnded.find { it.id == jobId }
                    if (ended != null && (ended.status == JobStatus.Paused || (ended.status == JobStatus.Failed && ended.resumeState != null))) {
                        claimedEnded = ended
                        currentEnded.filterNot { it.id == jobId }
                    } else {
                        currentEnded
                    }
                }
                val ended = claimedEnded
                if (ended != null) {
                    val queuedJob = ended.copy(
                        status = JobStatus.Queued,
                        errorMessage = null,
                        completedAt = null,
                        currentSegmentStartedAt = null
                    )
                    _jobs.update { it.filterNot { existing -> existing.id == jobId } + queuedJob }
                    resumedJob = queuedJob
                }
            }
        } finally {
            finalizingJobIds.remove(jobId)
        }

        val resumed = resumedJob
        if (resumed != null) {
            addHistoryEntryInternal(jobId, resumed.name, "Resumed")
            Logger.i { "Job $jobId (${resumed.name}) resumed" }
            jobSignal.trySend(Unit)
        }
    }

    suspend fun restartJob(jobId: String): String? {
        val existingJob = _jobs.value.find { it.id == jobId }
            ?: _endedJobs.value.find { it.id == jobId }
            ?: return null

        val prefix = if (existingJob.type == JobType.Flow) {
            "flow-${existingJob.capabilityName.replace(" ", "_")}"
        } else {
            existingJob.capabilityName
        }
        val newId = nextJobId(prefix)
        val newJob = existingJob.copy(
            id = newId,
            status = JobStatus.Queued,
            startedAt = null,
            resumeState = null,
            result = null,
            errorMessage = null,
            completedAt = null,
            enqueuedAt = clock(),
            executionMetrics = null,
            accumulatedActiveMs = 0L,
            currentSegmentStartedAt = null
        )
        enqueueJob(newJob)
        addHistoryEntryInternal(newId, newJob.name, "Restarted from job $jobId")
        Logger.i { "Job $jobId (${existingJob.name}) restarted as new job $newId" }
        return newId
    }

    internal fun requeueIfRunning(jobId: String): Boolean {
        var requeued = false
        _jobs.update { currentList ->
            requeued = false
            if (jobId in finalizingJobIds) return@update currentList
            val job = currentList.find { it.id == jobId }
            if (job != null && job.status == JobStatus.Running) {
                requeued = true
                val now = clock()
                val activeMs = computeActiveDurationMs(job, now)
                currentList.map {
                    if (it.id == jobId) {
                        it.copy(
                            status = JobStatus.Queued,
                            startedAt = if (activeMs == 0L) null else it.startedAt,
                            accumulatedActiveMs = activeMs,
                            currentSegmentStartedAt = null
                        )
                    } else {
                        it
                    }
                }
            } else {
                currentList
            }
        }
        if (requeued) {
            jobSignal.trySend(Unit)
        }
        return requeued
    }

    fun reorderQueue(fromIndex: Int, toIndex: Int) {
        _jobs.update { currentList ->
            val newList = currentList.toMutableList()
            if (fromIndex in newList.indices && toIndex in newList.indices) {
                val item = newList.removeAt(fromIndex)
                newList.add(toIndex, item)
            }
            newList
        }
    }

    /**
     * Workers call this to wait for a job.
     */
    suspend fun waitForNextJob(): BackgroundJob = waitForNextJob(shouldClaim = { true }, onClaimed = {})

    internal suspend fun waitForNextJob(
        shouldClaim: () -> Boolean,
        onClaimed: (BackgroundJob) -> Unit
    ): BackgroundJob {
        while (true) {
            var claimedJob: BackgroundJob? = null

            _jobs.update { currentList ->
                claimedJob = null
                if (!shouldClaim()) return@update currentList
                val runningCount = currentList.count {
                    it.status == JobStatus.Running || it.status == JobStatus.PauseRequested
                }
                if (runningCount < maxConcurrentJobs) {
                    val candidate = currentList.firstOrNull {
                        it.id !in finalizingJobIds && isJobSchedulable(it, currentList)
                    }
                    if (candidate != null) {
                        val now = clock()
                        val running = candidate.copy(
                            status = JobStatus.Running,
                            startedAt = candidate.startedAt ?: now,
                            currentSegmentStartedAt = now
                        )
                        claimedJob = running
                        currentList.map { if (it.id == candidate.id) running else it }
                    } else {
                        currentList
                    }
                } else {
                    currentList
                }
            }

            val claimed = claimedJob
            if (claimed != null) {
                unfreezeJobEtaSnapshot(claimed.id)
                // Notify caller immediately after winning CAS so cancellation during subsequent OS queries cannot strand the job.
                onClaimed(claimed)
                recordLivePeakMemory(
                    claimed.id,
                    MemoryUtils.getCurrentMemoryUsageBytes() + ProcessMemoryUtils.getAllDescendantsMemoryBytes()
                )
                val initialVram = ProcessGpuUtils.getTotalTrackedVramBytes()
                if (initialVram > 0L) {
                    recordLivePeakVram(claimed.id, initialVram)
                }
                val currentList = _jobs.value
                val runningCount = currentList.count {
                    it.status == JobStatus.Running || it.status == JobStatus.PauseRequested
                }
                if (runningCount < maxConcurrentJobs && currentList.any { it.id !in finalizingJobIds && isJobSchedulable(it, currentList) }) {
                    jobSignal.trySend(Unit)
                }
                return claimed
            }

            if (!shouldClaim()) {
                throw kotlinx.coroutines.CancellationException("Worker stopped while waiting for next job")
            }

            Logger.v { "No queued jobs or limit reached ($maxConcurrentJobs), worker waiting for signal..." }

            val currentRunning = _jobs.value.count {
                it.status == JobStatus.Running || it.status == JobStatus.PauseRequested
            }
            if (currentRunning < maxConcurrentJobs && _jobs.value.any { it.id !in finalizingJobIds && isJobSchedulable(it, _jobs.value) }) {
                continue
            }

            jobSignal.receive()
        }
    }

    fun updateJobProgress(
        jobId: String,
        progress: Float,
        message: String? = null,
        current: Double? = null,
        total: Double? = null,
        unit: String? = null,
        displayMode: ProgressDisplayMode = ProgressDisplayMode.PERCENTAGE
    ) {
        updateJobProgressInternal(
            jobId = jobId,
            progress = progress,
            message = message,
            current = current,
            total = total,
            unit = unit,
            displayMode = displayMode,
            etaOverride = null,
            useEtaOverride = false
        )
    }

    /**
     * Updates primary job progress together with an explicit pre-blended [etaSnapshot]
     * (used by [FlowEngine] to publish remaining topological flow ETA).
     *
     * Respects `jobs.enableTimeEstimation` and freezes ETA updates while the job is paused.
     */
    internal fun updateJobProgressWithEta(
        jobId: String,
        progress: Float,
        etaSnapshot: LiveEtaSnapshot?,
        message: String? = null,
        current: Double? = null,
        total: Double? = null,
        unit: String? = null,
        displayMode: ProgressDisplayMode = ProgressDisplayMode.PERCENTAGE,
        ignorePauseFreeze: Boolean = false
    ) {
        updateJobProgressInternal(
            jobId = jobId,
            progress = progress,
            message = message,
            current = current,
            total = total,
            unit = unit,
            displayMode = displayMode,
            etaOverride = etaSnapshot,
            useEtaOverride = true,
            ignorePauseFreeze = ignorePauseFreeze
        )
    }

    private fun updateJobProgressInternal(
        jobId: String,
        progress: Float,
        message: String?,
        current: Double?,
        total: Double?,
        unit: String?,
        displayMode: ProgressDisplayMode,
        etaOverride: LiveEtaSnapshot?,
        useEtaOverride: Boolean,
        ignorePauseFreeze: Boolean = false
    ) {
        val clampedProgress = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f
        val effectiveDisplayMode = if (progress.isFinite()) displayMode else ProgressDisplayMode.INDETERMINATE
        val estimationEnabled = settingsRepository.settings.value.jobs.enableTimeEstimation
        val job = _jobs.value.find { it.id == jobId }
        val isPaused = !ignorePauseFreeze &&
            job != null &&
            (job.status == JobStatus.Paused || job.status == JobStatus.PauseRequested)
        val now = clock()

        // Compute capability ETA once outside the StateFlow CAS loop so EMA smoothing state
        // is never mutated multiple times on concurrent update retries.
        val precomputedCapabilityEta = if (
            estimationEnabled &&
            !isPaused &&
            !useEtaOverride &&
            job != null &&
            job.type == JobType.Capability
        ) {
            computeCapabilityLiveEta(
                job = job,
                progress = clampedProgress,
                displayMode = effectiveDisplayMode,
                now = now
            )
        } else {
            null
        }

        _jobProgress.update { curr ->
            val currentProgress = curr[jobId] ?: JobProgress()
            val (nextRem, nextTotal, nextConf) = when {
                !estimationEnabled -> Triple(null, null, null)

                isPaused -> {
                    val frozen = activeJobEtaStates[jobId]?.frozenSnapshot
                    if (frozen != null) {
                        Triple(frozen.estimatedRemainingMs, frozen.estimatedTotalMs, frozen.confidence)
                    } else {
                        Triple(
                            currentProgress.estimatedRemainingMs,
                            currentProgress.estimatedTotalMs,
                            currentProgress.estimateConfidence
                        )
                    }
                }

                useEtaOverride -> Triple(
                    etaOverride?.estimatedRemainingMs,
                    etaOverride?.estimatedTotalMs,
                    etaOverride?.confidence
                )

                job != null && job.type == JobType.Capability -> Triple(
                    precomputedCapabilityEta?.estimatedRemainingMs,
                    precomputedCapabilityEta?.estimatedTotalMs,
                    precomputedCapabilityEta?.confidence
                )

                else -> Triple(
                    currentProgress.estimatedRemainingMs,
                    currentProgress.estimatedTotalMs,
                    currentProgress.estimateConfidence
                )
            }

            curr + (jobId to currentProgress.copy(
                mainProgress = clampedProgress,
                mainMessage = message,
                mainCurrent = current,
                mainTotal = total,
                mainUnit = unit,
                mainDisplayMode = displayMode,
                estimatedRemainingMs = nextRem,
                estimatedTotalMs = nextTotal,
                estimateConfidence = nextConf
            ))
        }
        val percent = clampedProgress * 100f
        val formattedPercent = formatProgressPercent(percent)
        val logDetails = if (!message.isNullOrBlank()) "$formattedPercent ($message)" else formattedPercent
        val previous = lastLoggedProgress[jobId]
        if (previous != logDetails) {
            lastLoggedProgress[jobId] = logDetails
            addJobLog(jobId, "Progress: $logDetails", "VERBOSE")
        }
    }

    fun updateJobProgress(jobId: String, data: ProgressData) {
        updateJobProgress(
            jobId = jobId,
            progress = data.fraction ?: 0f,
            message = data.message,
            current = data.current,
            total = data.total,
            unit = data.unit,
            displayMode = data.displayMode
        )
    }

    fun updateJobSecondaryProgress(
        jobId: String,
        progress: Float?,
        message: String? = null,
        current: Double? = null,
        total: Double? = null,
        unit: String? = null,
        displayMode: org.wip.plugintoolkit.api.ProgressDisplayMode = org.wip.plugintoolkit.api.ProgressDisplayMode.PERCENTAGE
    ) {
        val clamped = progress?.coerceIn(0f, 1f)
        _jobProgress.update { curr ->
            val currentProgress = curr[jobId] ?: org.wip.plugintoolkit.features.job.model.JobProgress()
            curr + (jobId to currentProgress.copy(
                secondaryProgress = clamped,
                secondaryMessage = message,
                secondaryCurrent = current,
                secondaryTotal = total,
                secondaryUnit = unit,
                secondaryDisplayMode = displayMode
            ))
        }
    }

    fun updateJobSecondaryProgress(jobId: String, data: org.wip.plugintoolkit.api.ProgressData) {
        updateJobSecondaryProgress(
            jobId = jobId,
            progress = data.fraction,
            message = data.message,
            current = data.current,
            total = data.total,
            unit = data.unit,
            displayMode = data.displayMode
        )
    }

    fun clearJobSecondaryProgress(jobId: String) {
        _jobProgress.update { curr ->
            val currentProgress = curr[jobId] ?: return@update curr
            curr + (jobId to currentProgress.copy(
                secondaryProgress = null,
                secondaryMessage = null,
                secondaryCurrent = null,
                secondaryTotal = null,
                secondaryUnit = null
            ))
        }
    }

    private fun formatProgressPercent(percent: Float): String {
        val intPercent = percent.toInt().coerceIn(0, 100)
        return "$intPercent%"
    }

    fun updateCapabilityProgress(jobId: String, capabilityName: String, progress: Float) {
        updateCapabilityProgress(jobId, capabilityName, org.wip.plugintoolkit.api.ProgressData.percentage(progress))
    }

    fun updateCapabilityProgress(
        jobId: String,
        capabilityName: String,
        data: org.wip.plugintoolkit.api.ProgressData
    ) {
        _jobProgress.update { curr ->
            val currentProgress = curr[jobId] ?: org.wip.plugintoolkit.features.job.model.JobProgress()
            val existingItem = currentProgress.capabilitiesDetailedProgress[capabilityName]
            val newItem = (existingItem ?: org.wip.plugintoolkit.features.job.model.CapabilityProgressItem()).copy(
                progress = data.fraction ?: 0f,
                message = data.message,
                current = data.current,
                total = data.total,
                unit = data.unit,
                displayMode = data.displayMode
            )
            val updatedCaps = currentProgress.capabilitiesProgress + (capabilityName to (data.fraction ?: 0f))
            val updatedDetailed = currentProgress.capabilitiesDetailedProgress + (capabilityName to newItem)
            curr + (jobId to currentProgress.copy(
                capabilitiesProgress = updatedCaps,
                capabilitiesDetailedProgress = updatedDetailed
            ))
        }
    }

    fun updateCapabilitySecondaryProgress(
        jobId: String,
        capabilityName: String,
        data: org.wip.plugintoolkit.api.ProgressData
    ) {
        _jobProgress.update { curr ->
            val currentProgress = curr[jobId] ?: org.wip.plugintoolkit.features.job.model.JobProgress()
            val existingItem = currentProgress.capabilitiesDetailedProgress[capabilityName]
                ?: org.wip.plugintoolkit.features.job.model.CapabilityProgressItem()
            val newItem = existingItem.copy(
                secondaryProgress = data.fraction,
                secondaryMessage = data.message,
                secondaryCurrent = data.current,
                secondaryTotal = data.total,
                secondaryUnit = data.unit,
                secondaryDisplayMode = data.displayMode
            )
            val updatedDetailed = currentProgress.capabilitiesDetailedProgress + (capabilityName to newItem)
            curr + (jobId to currentProgress.copy(capabilitiesDetailedProgress = updatedDetailed))
        }
    }

    fun clearCapabilitySecondaryProgress(jobId: String, capabilityName: String) {
        _jobProgress.update { curr ->
            val currentProgress = curr[jobId] ?: return@update curr
            val existingItem = currentProgress.capabilitiesDetailedProgress[capabilityName] ?: return@update curr
            val newItem = existingItem.copy(
                secondaryProgress = null,
                secondaryMessage = null,
                secondaryCurrent = null,
                secondaryTotal = null,
                secondaryUnit = null
            )
            curr + (jobId to currentProgress.copy(
                capabilitiesDetailedProgress = currentProgress.capabilitiesDetailedProgress + (capabilityName to newItem)
            ))
        }
    }

    fun removeCapabilityProgress(jobId: String, capabilityName: String) {
        _jobProgress.update { current ->
            val currentProgress = current[jobId] ?: return@update current
            val updatedCaps = currentProgress.capabilitiesProgress - capabilityName
            val updatedDetailed = currentProgress.capabilitiesDetailedProgress - capabilityName
            current + (jobId to currentProgress.copy(
                capabilitiesProgress = updatedCaps,
                capabilitiesDetailedProgress = updatedDetailed
            ))
        }
    }

    fun addJobLog(jobId: String, message: String, level: String = "INFO") {
        addJobLogInternal(jobId = jobId, message = message, level = level, logTag = jobId)
    }

    private fun addJobLogInternal(
        jobId: String,
        message: String,
        level: String,
        logTag: String,
        diskMessageOverride: String? = null,
        throwable: Throwable? = null
    ) {
        val now = Clock.System.now()
        val local = now.toLocalDateTime(TimeZone.currentSystemDefault())
        val timestamp = "${local.hour.toString().padStart(2, '0')}:${
            local.minute.toString().padStart(2, '0')
        }:${local.second.toString().padStart(2, '0')}"

        val prefix = if (level == "VERBOSE") "[$jobId] " else ""

        val jobSettings = settingsRepository.settings.value.jobs
        val maxLines = jobSettings.maxLogLines
        val maxLineLength = jobSettings.maxLogLineLength

        // Truncate lazily inside Kermit lambdas so giant payloads are never dumped untruncated
        // to disk logs and disabled severities incur zero truncation allocations.
        emitToKermit(
            level = level,
            logTag = logTag,
            rawMessage = diskMessageOverride ?: message,
            maxLineLength = maxLineLength,
            throwable = throwable
        )

        val rawLines = message.lines()
        val formattedLines = rawLines.mapIndexed { index, rawLine ->
            val header = if (index == 0) "[$timestamp] [$level] $prefix" else "        "
            val fullLine = "$header$rawLine"
            if (maxLineLength > 0 && fullLine.length > maxLineLength) {
                fullLine.take(maxLineLength) + TRUNCATED_SUFFIX
            } else {
                fullLine
            }
        }

        _jobLogs.update { currentLogs ->
            val logs = currentLogs[jobId] ?: emptyList()
            val combined = logs + formattedLines
            val pruned = if (maxLines == -1) combined else combined.takeLast(maxLines)
            currentLogs + (jobId to pruned)
        }
    }

    private fun emitToKermit(
        level: String,
        logTag: String,
        rawMessage: String,
        maxLineLength: Int,
        throwable: Throwable? = null
    ) {
        when (level) {
            "VERBOSE" -> Logger.v { "[$logTag] ${truncateForDiskLog(rawMessage, maxLineLength)}" }
            "DEBUG" -> Logger.d { "[$logTag] ${truncateForDiskLog(rawMessage, maxLineLength)}" }
            "INFO" -> Logger.i { "[$logTag] ${truncateForDiskLog(rawMessage, maxLineLength)}" }
            "WARN" -> Logger.w { "[$logTag] ${truncateForDiskLog(rawMessage, maxLineLength)}" }
            "ERROR" -> if (throwable != null) {
                Logger.e(throwable) { "[$logTag] ${truncateForDiskLog(rawMessage, maxLineLength)}" }
            } else {
                Logger.e { "[$logTag] ${truncateForDiskLog(rawMessage, maxLineLength)}" }
            }
        }
    }

    private fun truncateForDiskLog(message: String, maxLineLength: Int): String =
        if (maxLineLength > 0 && message.length > maxLineLength) {
            message.take(maxLineLength) + TRUNCATED_SUFFIX
        } else {
            message
        }

    fun tryCompleteJob(
        jobId: String,
        result: String?,
        completedAt: Instant = clock(),
        onBeforePublishCompleted: ((BackgroundJob) -> Unit)? = null
    ): Boolean {
        if (!finalizingJobIds.add(jobId)) {
            val job = _jobs.value.find { it.id == jobId }
            Logger.w { "Attempted to complete job $jobId, but it is already finalizing or not Running (current: ${job?.status})" }
            return false
        }
        var completedJob: BackgroundJob? = null
        try {
            val candidate = _jobs.value.find { it.id == jobId }
            if (candidate == null || (candidate.status != JobStatus.Running && candidate.status != JobStatus.PauseRequested)) {
                Logger.w { "Attempted to complete job $jobId, but it was not in Running state (current: ${candidate?.status})" }
                return false
            }
            completedJob = candidate
            val startedAt = candidate.startedAt ?: candidate.enqueuedAt
            val activeDurationMs = computeActiveDurationMs(candidate, completedAt)
            if (
                settingsRepository.settings.value.jobs.enableTimeEstimation &&
                (candidate.type == JobType.Capability || candidate.type == JobType.Flow)
            ) {
                updateJobProgressWithEta(
                    jobId = jobId,
                    progress = 1.0f,
                    etaSnapshot = LiveEtaSnapshot(
                        estimatedRemainingMs = 0L,
                        estimatedTotalMs = activeDurationMs,
                        confidence = EstimateConfidence.HIGH
                    ),
                    ignorePauseFreeze = true
                )
            } else {
                updateJobProgress(jobId, 1.0f)
            }
            val currentMem = MemoryUtils.getCurrentMemoryUsageBytes() + ProcessMemoryUtils.getAllDescendantsMemoryBytes()
            lastLoggedProgress.remove(jobId)
            activeJobEtaStates.remove(jobId)

            val metrics = createExecutionMetrics(jobId, startedAt, completedAt, currentMem, activeDurationMs)
            val finishedJob = candidate.copy(
                status = JobStatus.Completed,
                completedAt = completedAt,
                result = result,
                accumulatedActiveMs = activeDurationMs,
                currentSegmentStartedAt = null,
                executionMetrics = metrics
            )
            runCatching { onBeforePublishCompleted?.invoke(finishedJob) }
                .onFailure { Logger.w(it) { "JobManager: Error in onBeforePublishCompleted callback for job $jobId" } }
            // Publish to _endedJobs before removing from _jobs so concurrent lookups never observe a null gap.
            appendEndedJob(finishedJob)
            _jobs.update { currentList -> currentList.filterNot { it.id == jobId } }
        } finally {
            finalizingJobIds.remove(jobId)
        }

        addHistoryEntryInternal(jobId, completedJob.name, "Completed")
        Logger.i { "Job $jobId (${completedJob.name}) completed successfully" }
        jobSignal.trySend(Unit)
        return true
    }

    fun tryFailJob(jobId: String, errorMessage: String?, resumeState: JsonElement? = null): Boolean {
        if (!finalizingJobIds.add(jobId)) {
            val job = _jobs.value.find { it.id == jobId }
            Logger.w { "Attempted to fail job $jobId, but it is already finalizing or not Running (current: ${job?.status})" }
            return false
        }
        var failedJob: BackgroundJob? = null
        try {
            val candidate = _jobs.value.find { it.id == jobId }
            if (candidate == null || (candidate.status != JobStatus.Running && candidate.status != JobStatus.PauseRequested)) {
                Logger.w { "Attempted to fail job $jobId, but it was not in Running state (current: ${candidate?.status})" }
                return false
            }
            failedJob = candidate
            val completedAt = clock()
            val startedAt = candidate.startedAt ?: candidate.enqueuedAt
            val activeDurationMs = computeActiveDurationMs(candidate, completedAt)
            val currentMem = MemoryUtils.getCurrentMemoryUsageBytes() + ProcessMemoryUtils.getAllDescendantsMemoryBytes()
            lastLoggedProgress.remove(jobId)
            activeJobEtaStates.remove(jobId)

            val metrics = createExecutionMetrics(jobId, startedAt, completedAt, currentMem, activeDurationMs)
            val finishedJob = candidate.copy(
                status = JobStatus.Failed,
                errorMessage = errorMessage,
                completedAt = completedAt,
                accumulatedActiveMs = activeDurationMs,
                currentSegmentStartedAt = null,
                executionMetrics = metrics,
                resumeState = resumeState ?: candidate.resumeState
            )
            if (finishedJob.resumeState != null) {
                saveResumeState(finishedJob)
            }
            // Publish to _endedJobs before removing from _jobs so concurrent lookups never observe a null gap.
            appendEndedJob(finishedJob)
            _jobs.update { currentList -> currentList.filterNot { it.id == jobId } }
        } finally {
            finalizingJobIds.remove(jobId)
        }

        addHistoryEntryInternal(jobId, failedJob.name, "Failed", errorMessage)
        Logger.e { "Job $jobId (${failedJob.name}) failed: $errorMessage" }
        jobSignal.trySend(Unit)
        return true
    }

    suspend fun registerJobHandle(jobId: String, handle: JobHandle) {
        var shouldCancel = false
        var shouldPause = false
        handlesMutex.withLock {
            val job = _jobs.value.find { it.id == jobId }
            if (jobId in finalizingJobIds || job == null || (
                    job.status != JobStatus.Running &&
                    job.status != JobStatus.Paused &&
                    job.status != JobStatus.PauseRequested
                )
            ) {
                shouldCancel = true
            } else {
                val pauseNow = job.status == JobStatus.PauseRequested
                activeJobHandles[jobId] = ActiveJobHandle(handle, pauseForwarded = pauseNow)
                shouldPause = pauseNow
            }
        }
        if (shouldCancel) {
            handle.cancel(force = true)
        } else if (shouldPause) {
            handle.pause()
        }
    }

    suspend fun unregisterJobHandle(jobId: String) {
        handlesMutex.withLock {
            activeJobHandles.remove(jobId)
        }
    }

    fun tryPauseJob(jobId: String, resumeState: JsonElement): Boolean {
        if (!finalizingJobIds.add(jobId)) return false
        var pausedJob: BackgroundJob? = null
        try {
            _jobs.update { currentList ->
                pausedJob = null
                val job = currentList.find { it.id == jobId } ?: return@update currentList
                if (job.status == JobStatus.Running || job.status == JobStatus.PauseRequested || job.status == JobStatus.Paused) {
                    val now = clock()
                    val accumulatedMs = computeActiveDurationMs(job, now)
                    val updated = job.copy(
                        status = JobStatus.Paused,
                        resumeState = resumeState,
                        completedAt = null, // It's not finished
                        accumulatedActiveMs = accumulatedMs,
                        currentSegmentStartedAt = null
                    )
                    pausedJob = updated
                    currentList.map { if (it.id == jobId) updated else it }
                } else {
                    currentList
                }
            }
        } finally {
            finalizingJobIds.remove(jobId)
        }

        val paused = pausedJob
        if (paused != null) {
            freezeJobEtaSnapshot(jobId)
            addHistoryEntryInternal(jobId, paused.name, "Paused")
            Logger.i { "Job $jobId (${paused.name}) successfully paused with state" }

            // Persist the state
            saveResumeState(paused)
            jobSignal.trySend(Unit)
            return true
        }
        return false
    }

    fun getPluginLogger(pkg: String, jobId: String? = null): PluginLogger {
        val tag = if (jobId != null) "$pkg/$jobId" else pkg
        fun logAtLevel(level: String, message: String, throwable: Throwable? = null) {
            if (jobId != null) {
                val jobMsg = if (throwable != null) "$message: ${throwable.message}" else message
                addJobLogInternal(
                    jobId = jobId,
                    message = jobMsg,
                    level = level,
                    logTag = tag,
                    diskMessageOverride = message,
                    throwable = throwable
                )
            } else {
                val maxLineLength = settingsRepository.settings.value.jobs.maxLogLineLength
                emitToKermit(
                    level = level,
                    logTag = tag,
                    rawMessage = message,
                    maxLineLength = maxLineLength,
                    throwable = throwable
                )
            }
        }
        return object : PluginLogger {
            override fun verbose(message: String) = logAtLevel("VERBOSE", message)
            override fun debug(message: String) = logAtLevel("DEBUG", message)
            override fun info(message: String) = logAtLevel("INFO", message)
            override fun warn(message: String) = logAtLevel("WARN", message)
            override fun error(message: String, throwable: Throwable?) = logAtLevel("ERROR", message, throwable)
        }
    }

    private fun saveResumeState(job: BackgroundJob) {
        // In a real app, this would write to a file in the plugin's cache folder.
        // For now, we rely on the BackgroundJob list persistence if it exists.
        // But the user requested a specific JSON file.
        // We need PluginLoader to get the path.
        val installPath = PluginLoader.getPluginInstallPath(job.pluginId)
        if (installPath != null) {
            scope.launch(loomDispatcher) {
                val fs = DefaultPluginFileSystem.createCacheOnly(installPath)
                val stateString = resumeStateJson.encodeToString(JsonElement.serializer(), job.resumeState ?: JsonNull)
                val resumePathResult = RelativePath.from("resumes/${job.id}.json")
                if (resumePathResult.isSuccess) {
                    val resumePath = resumePathResult.getOrThrow()
                    fs.writeTextFile(resumePath, stateString)

                    // Update resumes.json index
                    val indexFileResult = RelativePath.from("resumes.json")
                    if (indexFileResult.isSuccess) {
                        val indexFile = indexFileResult.getOrThrow()
                        val currentIndex = if (fs.exists(indexFile)) {
                            val content = fs.readTextFile(indexFile) ?: "{}"
                            try {
                                resumeStateJson.decodeFromString<Map<String, String>>(content)
                            } catch (e: Exception) {
                                Logger.w(e) { "Error decoding resumes.json index" }
                                emptyMap()
                            }
                        } else emptyMap()

                        val newIndex = currentIndex + (job.id to "resumes/${job.id}.json")
                        fs.writeTextFile(indexFile, resumeStateJson.encodeToString(newIndex))
                    }
                }
            }
        }
    }

    fun addHistoryEntry(jobId: String, jobName: String, event: String, details: String? = null) {
        addHistoryEntryInternal(jobId, jobName, event, details)
    }

    private fun addHistoryEntryInternal(jobId: String, jobName: String, event: String, details: String? = null) {
        val entry = JobHistoryEntry(jobId, jobName, event = event, details = details)
        _history.update { currentList ->
            val newList = listOf(entry) + currentList
            if (newList.size > maxHistoryLength) {
                newList.take(maxHistoryLength)
            } else {
                newList
            }
        }
    }

    fun removeJobs(predicate: (BackgroundJob) -> Boolean) {
        _jobs.update { it.filterNot(predicate) }
    }

    private fun clearJobMetrics(jobId: String) {
        lastLoggedProgress.remove(jobId)
        activeJobEtaStates.remove(jobId)
        activeJobCapabilityMetrics.remove(jobId)
        activeJobPeakMemory.remove(jobId)
        activeJobPeakVram.remove(jobId)
        activeJobPeakCpu.remove(jobId)
        activeJobResourceTimeline.remove(jobId)
    }

    fun clearEndedJob(jobId: String) {
        var removedJob: BackgroundJob? = null
        _endedJobs.update { currentEnded ->
            removedJob = currentEnded.find { it.id == jobId }
            currentEnded.filterNot { k -> k.id == jobId }
        }
        _jobLogs.update { it - jobId }
        clearJobMetrics(jobId)
        val job = removedJob
        if (job != null && job.resumeState != null) {
            try {
                scratchDiskManager.deleteJobSandbox(jobId, job.scratchDir)
            } catch (_: Exception) {}
        }
    }

    fun clearAllEndedJobs() {
        val ended = _endedJobs.getAndUpdate { emptyList() }
        val endedIds = ended.map { it.id }.toSet()
        _jobLogs.update { it.filterKeys { k -> k !in endedIds } }
        ended.forEach { job ->
            clearJobMetrics(job.id)
            if (job.resumeState != null) {
                try {
                    scratchDiskManager.deleteJobSandbox(job.id, job.scratchDir)
                } catch (_: Exception) {}
            }
        }
    }

    suspend fun stopAll() {
        stopAllWithTimeout(DEFAULT_STOP_ALL_JOIN_TIMEOUT_MS)
    }

    internal suspend fun stopAllWithTimeout(joinTimeoutMs: Long) {
        isStopped.value = true
        managerLifecycleJob.cancel()
        val workersToStop = workersMutex.withLock {
            val snapshot = workers.toList() + retiringWorkers.toList()
            workers.clear()
            retiringWorkers.clear()
            snapshot
        }
        val handlesToCancel = handlesMutex.withLock {
            val snapshot = activeJobHandles.values.map { it.handle }
            activeJobHandles.clear()
            snapshot
        }
        handlesToCancel.forEach { handle ->
            runCatching { handle.cancel(force = true) }
                .onFailure { Logger.w(it) { "Error cancelling active job handle during stopAll()" } }
        }
        workersToStop.forEach { it.stop() }
        val workerJobs = workersToStop.map { it.lifecycleJob }
        if (workerJobs.isNotEmpty()) {
            val joined = withTimeoutOrNull(joinTimeoutMs) {
                workerJobs.joinAll()
                true
            }
            if (joined == null) {
                val remaining = workerJobs.count { !it.isCompleted }
                Logger.w { "JobManager.stopAll() timed out after ${joinTimeoutMs}ms with $remaining worker(s) still active." }
            }
        }
    }

    companion object {
        private const val DEFAULT_STOP_ALL_JOIN_TIMEOUT_MS = 5_000L
        private const val DEFAULT_JOBS_SAVE_DEBOUNCE_MS = 400L
        private const val TRUNCATED_SUFFIX = "... [truncated]"
        private val jobIdSequence = atomic(0L)
        private val resumeStateJson = Json { prettyPrint = true }

        /**
         * Generates a unique job ID combining [prefix], epoch milliseconds, and a monotonic atomic sequence.
         */
        fun nextJobId(prefix: String): String {
            val timestampMs = Clock.System.now().toEpochMilliseconds()
            val seq = jobIdSequence.incrementAndGet()
            return "$prefix-$timestampMs-$seq"
        }

        internal fun createForTest(
            scope: CoroutineScope,
            settingsRepository: SettingsRepository,
            saveDebounceMs: Long = DEFAULT_JOBS_SAVE_DEBOUNCE_MS,
            jobRepository: JobRepository = JobRepository(settingsRepository.persistence),
            onSaveJobs: (suspend (List<BackgroundJob>) -> Unit)? = null,
            clock: () -> Instant = { Clock.System.now() },
            workerDependencies: JobWorkerDependencies? = null
        ): JobManager = JobManager(
            scope = scope,
            settingsRepository = settingsRepository,
            scratchDiskManager = null,
            workerDependencies = workerDependencies,
            jobRepository = jobRepository,
            saveDebounceMs = saveDebounceMs,
            onSaveJobs = onSaveJobs,
            clock = clock
        )
    }
}

