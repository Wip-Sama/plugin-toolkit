package org.wip.plugintoolkit.features.job.logic

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.JobHandle
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginRequest
import org.wip.plugintoolkit.api.PluginSignal
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.utils.DefaultSemanticRegistry
import org.wip.plugintoolkit.core.utils.FormatUtils
import org.wip.plugintoolkit.core.utils.SemanticRegistry
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.model.TimingSample
import org.wip.plugintoolkit.features.plugin.logic.DefaultExecutionFileSystem
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleCoordinator
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

/**
 * Explicit runtime dependencies for [JobWorker] and [FlowEngine], avoiding any static Koin
 * `GlobalContext` lookups while permitting lazy resolution of mutually-dependent services
 * (such as [PluginManager] and [PluginLifecycleCoordinator], which themselves depend on [JobManager]).
 */
class JobWorkerDependencies(
    val settingsRepository: SettingsRepository,
    val settingsPersistence: SettingsPersistence = settingsRepository.persistence,
    val scratchDiskManager: ScratchDiskManager = ScratchDiskManager(settingsRepository, settingsPersistence),
    val sandboxCleanupManager: SandboxCleanupManager? = null,
    val notificationService: NotificationService? = null,
    val timingHistoryRepository: TimingHistoryRepository? = null,
    val timeEstimationService: TimeEstimationService? = null,
    val semanticRegistry: SemanticRegistry = DefaultSemanticRegistry(),
    private val pluginManagerProvider: () -> PluginManager? = { null },
    private val lifecycleCoordinatorProvider: () -> PluginLifecycleCoordinator? = { null },
    private val executorRegistryProvider: () -> SystemNodeExecutorRegistry = {
        DefaultSystemNodeExecutorRegistry(DefaultSemanticRegistry())
    }
) {
    val pluginManager: PluginManager? get() = pluginManagerProvider()
    val lifecycleCoordinator: PluginLifecycleCoordinator? get() = lifecycleCoordinatorProvider()
    val executorRegistry: SystemNodeExecutorRegistry get() = executorRegistryProvider()
}

class JobWorker(
    val workerId: Int,
    private val manager: JobManager,
    scope: CoroutineScope,
    private val dependencies: JobWorkerDependencies = manager.workerDependencies
) {
    private val settingsRepository: SettingsRepository get() = dependencies.settingsRepository
    private val settingsPersistence: SettingsPersistence get() = dependencies.settingsPersistence
    private val scratchDiskManager: ScratchDiskManager get() = dependencies.scratchDiskManager
    private val sandboxCleanupManager: SandboxCleanupManager? get() = dependencies.sandboxCleanupManager
    private val notificationService: NotificationService? get() = dependencies.notificationService
    private val timingHistoryRepository: TimingHistoryRepository? get() = dependencies.timingHistoryRepository
    private val timeEstimationService: TimeEstimationService? get() = dependencies.timeEstimationService
    private val semanticRegistry: SemanticRegistry get() = dependencies.semanticRegistry
    private val lifecycleCoordinator: PluginLifecycleCoordinator? get() = dependencies.lifecycleCoordinator
    private val isWorkerActive = AtomicBoolean(true)
    private val hardStopped = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val executing = AtomicBoolean(false)
    val isExecutingJob: Boolean
        get() = executing.get()
    private val stateLock = Any()
    private var waitingJob: Job? = null
    private val workerJob = SupervisorJob(scope.coroutineContext[Job])
    private val workerScope = scope + workerJob
    internal val lifecycleJob: Job
        get() = workerJob

    private val executorRegistry: SystemNodeExecutorRegistry by lazy {
        dependencies.executorRegistry
    }

    private fun requirePluginManager(): PluginManager =
        dependencies.pluginManager
            ?: throw IllegalStateException("PluginManager dependency is not configured for JobWorker $workerId")

    fun start() {
        if (!started.compareAndSet(false, true)) return
        workerScope.launch {
            try {
                while (isWorkerActive.get() && coroutineContext.isActive) {
                    try {
                        Logger.d { "Worker $workerId: Waiting for next job..." }
                        val claimedRef = AtomicReference<BackgroundJob?>(null)
                        var waitDeferred: Deferred<BackgroundJob>? = null
                        val next: BackgroundJob = try {
                            val deferred = synchronized(stateLock) {
                                if (!isWorkerActive.get()) {
                                    null
                                } else {
                                    workerScope.async(start = CoroutineStart.LAZY) {
                                        manager.waitForNextJob(
                                            shouldClaim = { isWorkerActive.get() && !hardStopped.get() },
                                            onClaimed = { claimed -> claimedRef.set(claimed) }
                                        )
                                    }.also { waitingJob = it }
                                }
                            } ?: break
                            waitDeferred = deferred

                            try {
                                deferred.await()
                            } finally {
                                synchronized(stateLock) {
                                    if (waitingJob === deferred) {
                                        waitingJob = null
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            // Join the wait coroutine before inspecting claimedRef so an in-flight CAS claim
                            // inside waitForNextJob() cannot complete after we check claimedRef and strand a job.
                            waitDeferred?.let { deferred ->
                                withContext(NonCancellable) {
                                    deferred.join()
                                }
                            }
                            val rescued = claimedRef.get()
                            if (rescued != null && !hardStopped.get() && workerJob.isActive) {
                                Logger.i { "Worker $workerId: Finishing job ${rescued.id} claimed concurrently with graceful stop" }
                                rescued
                            } else if (rescued != null) {
                                manager.requeueIfRunning(rescued.id)
                                throw e
                            } else if (!isWorkerActive.get() || !isActive) {
                                Logger.i { "Worker $workerId: Stopping loop" }
                                break
                            } else {
                                throw e
                            }
                        }

                        Logger.d { "Worker $workerId: Picked up job ${next.id} (${next.name})" }

                        // Mark executing before launching so stopGracefully() cannot cancel between claim and execute.
                        executing.set(true)
                        val jobExecution = try {
                            launch {
                                try {
                                    executeJob(next)
                                } finally {
                                    executing.set(false)
                                    Logger.d { "Worker $workerId: Finished job ${next.id}" }
                                    withContext(NonCancellable) {
                                        manager.unregisterJobHandle(next.id)
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            executing.set(false)
                            throw t
                        }

                        try {
                            jobExecution.join()
                        } catch (e: Exception) {
                            if (e is CancellationException) {
                                Logger.i { "Worker $workerId: Loop coroutine cancelled while joining job execution" }
                                withContext(NonCancellable) {
                                    jobExecution.cancelAndJoin()
                                }
                                throw e
                            }
                            Logger.e(e) { "Worker $workerId: Error during job coordination" }
                            jobExecution.cancelAndJoin()
                        }

                    } catch (e: CancellationException) {
                        Logger.i { "Worker $workerId: Loop received cancellation" }
                        if (!isWorkerActive.get() || !isActive) {
                            Logger.i { "Worker $workerId: Stopping loop" }
                            break
                        }
                    } catch (e: Exception) {
                        Logger.e(e) { "Worker $workerId encountered error in loop" }
                        // Cooling-off period on error
                        delay(1000.milliseconds)
                    }
                }
            } finally {
                workerJob.complete()
            }
        }
    }

    private suspend fun executeJob(job: BackgroundJob) {
        val latestJob = manager.jobs.value.find { it.id == job.id }
        if (latestJob == null || latestJob.status != JobStatus.Running || manager.isJobFinalizing(job.id)) {
            Logger.w { "Worker $workerId: Job ${job.name} (${job.id}) is not in Running state, aborting" }
            return
        }

        Logger.i { "Worker $workerId starting job ${job.name} (${job.id}) of type ${job.type}" }

        try {
            when (job.type) {
                JobType.Capability -> executeCapabilityJob(job)
                JobType.Setup -> executeSetupJob(job)
                JobType.Update -> executeUpdateJob(job)
                JobType.Validation -> executeValidationJob(job)
                JobType.PluginAction -> executePluginActionJob(job)
                JobType.PluginInstallation -> executeInstallationJob(job)
                JobType.Flow -> executeFlowJob(job)
            }
        } catch (e: PauseFlowException) {
            manager.tryPauseJob(job.id, e.resumeState)
        } catch (e: CancellationException) {
            Logger.w { "Worker $workerId: Job ${job.name} was cancelled" }
            throw e
        } catch (e: FlowExecutionFailureException) {
            manager.tryFailJob(job.id, e.message, resumeState = e.resumeState)
            lifecycleCoordinator?.onLifecycleJobFailed(job, e.message)
            Logger.e(e) { "Worker $workerId flow failure during job ${job.name}" }
        } catch (e: Throwable) {
            manager.tryFailJob(job.id, e.message)
            lifecycleCoordinator?.onLifecycleJobFailed(job, e.message)
            Logger.e(e) { "Worker $workerId exception during job ${job.name}" }
        } finally {
            val currentJob = manager.jobs.value.find { it.id == job.id }
                ?: manager.endedJobs.value.find { it.id == job.id }
            val preserveSandbox = currentJob?.status == JobStatus.Paused ||
                    (currentJob?.type == JobType.Flow && currentJob.status == JobStatus.Failed && currentJob.resumeState != null)
            if (!preserveSandbox) {
                val sandboxDir = runCatching {
                    scratchDiskManager.getJobSandboxDir(job.id, job.scratchDir)
                }.getOrNull()
                if (sandboxDir != null) {
                    try {
                        scratchDiskManager.deleteJobSandbox(job.id, job.scratchDir)
                    } catch (e: Exception) {
                        Logger.w(e) { "Worker $workerId: Failed to delete sandbox dir $sandboxDir. Registering for deferred cleanup." }
                        withContext(NonCancellable) {
                            try {
                                sandboxCleanupManager?.registerFailedDeletion(sandboxDir)
                            } catch (regErr: Exception) {
                                Logger.w(regErr) { "Worker $workerId: Failed to register deferred sandbox cleanup for $sandboxDir" }
                            }
                        }
                    }
                } else {
                    Logger.w { "Worker $workerId: Skipping sandbox cleanup for invalid job id '${job.id}'" }
                }
            } else {
                Logger.i { "Worker $workerId: Preserving sandbox directory for job ${job.id} (status: ${currentJob.status})" }
            }
        }
    }

    private suspend fun executeCapabilityJob(job: BackgroundJob) {
        val plugin = PluginLoader.getPluginById(job.pluginId)
            ?: throw Exception("Plugin ${job.pluginId} not found")

        val manifest = plugin.getManifest().getOrThrow()
        val cap = manifest.capabilities.find { it.name == job.capabilityName }
        if (cap?.context == org.wip.plugintoolkit.api.CapabilityContext.FLOW_ONLY) {
            throw IllegalStateException("Capability '${job.capabilityName}' is scoped only as a node in flows and cannot be executed directly.")
        }
        if (cap?.isInteractive == true || cap?.context == org.wip.plugintoolkit.api.CapabilityContext.INTERACTIVE_ONLY) {
            throw IllegalStateException("Capability '${job.capabilityName}' is an interactive UI tool and cannot be executed as a background automated capability job.")
        }
        val mutableParams = job.parameters.toMutableMap()
        val sandboxDir = scratchDiskManager.getJobNodeSandboxDir(job.id, "node_0", job.scratchDir)
        val appDataDir = settingsPersistence.getSettingsDir().ifBlank { scratchDiskManager.getDefaultScratchDir() }
        val extSettings = try {
            settingsRepository.settings.value.extensions
        } catch (_: Exception) {
            try { settingsPersistence.load().extensions } catch (_: Exception) { null }
        }
        val outputFile = job.parameters["_outputFile"]?.let {
            if (it is JsonPrimitive) it.content else null
        }
        if (!outputFile.isNullOrBlank()) {
            FlowFilePathSecurity.resolveAndValidatePath(
                rawPath = outputFile,
                appDataDir = appDataDir,
                workspaceDir = FlowFilePathSecurity.resolveWorkspaceDir(appDataDir),
                extensionSettings = extSettings,
                jobSandboxDir = sandboxDir,
                operation = "capability _outputFile"
            )
        }

        val (allowedPaths, isDestructive) = resolveFileAccess(
            manifest = manifest,
            capabilityName = job.capabilityName,
            parameters = mutableParams,
            sandboxPath = sandboxDir,
            extensionSettings = extSettings,
            appDataDir = appDataDir
        )

        validateCapabilityParameters(manifest, job.capabilityName, mutableParams)

        val processor = plugin.getProcessor().getOrThrow()
        val execFs = DefaultExecutionFileSystem(sandboxDir)
        val context = requirePluginManager().createPluginContext(
            job.pluginId,
            job.id,
            allowedPaths = allowedPaths,
            isDestructiveAllowed = isDestructive,
            executionFileSystem = execFs
        )

        val request = PluginRequest(
            method = job.capabilityName,
            parameters = mutableParams,
            resumeState = job.resumeState
        )

        val estimator = timeEstimationService
        if (estimator != null && cap != null && settingsRepository.settings.value.jobs.enableTimeEstimation) {
            val priorEstimate = runCatching {
                val pluginSettings = runCatching {
                    requirePluginManager().loadPluginSettings(job.pluginId).settings
                }.getOrDefault(emptyMap())
                estimator.estimateCapability(
                    pluginId = job.pluginId,
                    capability = cap,
                    parameters = job.parameters,
                    manifest = manifest,
                    effectivePluginSettings = pluginSettings
                )
            }.onFailure { t ->
                Logger.w(t) {
                    "Worker $workerId: Failed to compute prior time estimate for '${job.pluginId}:${job.capabilityName}'"
                }
            }.getOrNull()
            manager.setJobTimeEstimate(job.id, priorEstimate)
        }

        val progressFlow = processor.observeProgress()
        val progressJob = progressFlow?.let { flow ->
            workerScope.launch {
                flow.collect { p ->
                    val current = manager.jobs.value.find { it.id == job.id }
                    if (current?.status == JobStatus.Running) {
                        manager.updateJobProgress(job.id, p)
                    } else {
                        this.cancel()
                    }
                }
            }
        }

        val currentJob = currentCoroutineContext()[kotlinx.coroutines.Job]!!
        val lastAttemptDurationMs = AtomicLong(-1L)

        val deferredResult = workerScope.async {
            val settings = settingsRepository.settings.value.jobs
            val timeout = settings.pluginTimeoutMs
            val retries = if (settings.enableTransientRetries) settings.maxRetries else 0
            var attempt = 0
            var lastError: Throwable? = null

            while (attempt <= retries) {
                try {
                    val startMark = kotlin.time.TimeSource.Monotonic.markNow()
                    val sampler = JobResourceSampler(
                        jobId = job.id,
                        samplingIntervalMs = settings.resourceSamplingIntervalMs,
                        getActivePids = { context.getActiveProcessWatchers().map { it.pid } },
                        manager = manager
                    )
                    val samplingJob = sampler.start(workerScope)

                    val processResult = try {
                        if (timeout == -1L) {
                            withContext(Dispatchers.IO) {
                                processor.process(request, context)
                            }
                        } else {
                            withTimeout(timeout.milliseconds) {
                                withContext(Dispatchers.IO) {
                                    processor.process(request, context)
                                }
                            }
                        }
                    } finally {
                        samplingJob.cancel()
                    }

                    val durationMs = startMark.elapsedNow().inWholeMilliseconds
                    lastAttemptDurationMs.set(durationMs)
                    val resourceMetrics = sampler.finish(activeCapability = job.capabilityName)
                    val finalMemory = resourceMetrics.peakMemoryBytes

                    val tracker = (context as? org.wip.plugintoolkit.features.plugin.logic.DefaultPluginContext)?.tracker
                    val bytesRead = tracker?.bytesRead
                    val bytesWritten = tracker?.bytesWritten
                    val networkBytesRead = tracker?.networkBytesRead
                    val networkBytesWritten = tracker?.networkBytesWritten
                    val throughput = tracker?.averageThroughputBytesPerSec

                    manager.recordCapabilityMetric(
                        jobId = job.id,
                        capabilityName = job.capabilityName,
                        durationMs = durationMs,
                        memoryBytes = finalMemory,
                        totalMemoryBytes = finalMemory,
                        bytesRead = bytesRead,
                        bytesWritten = bytesWritten,
                        networkBytesRead = networkBytesRead,
                        networkBytesWritten = networkBytesWritten,
                        throughputBytesPerSec = throughput,
                        peakVramBytes = resourceMetrics.peakVramBytes,
                        avgProcessCpuPercent = resourceMetrics.avgProcessCpuPercent,
                        peakProcessCpuPercent = resourceMetrics.peakProcessCpuPercent,
                        avgSystemCpuPercent = resourceMetrics.avgSystemCpuPercent,
                        pluginId = job.pluginId
                    )
                    return@async processResult
                } catch (e: TimeoutCancellationException) {
                    lastError = e
                    attempt++
                    if (attempt <= retries) {
                        val delayMs = 2000L * (1L shl (attempt - 1))
                        manager.addJobLog(
                            job.id,
                            "Timeout executing capability ${job.capabilityName}, retrying ($attempt/$retries) in ${delayMs}ms...",
                            "WARN"
                        )
                        delay(delayMs.milliseconds)
                    }
                } catch (e: kotlinx.io.IOException) {
                    lastError = e
                    attempt++
                    if (attempt <= retries) {
                        val delayMs = 2000L * (1L shl (attempt - 1))
                        manager.addJobLog(
                            job.id,
                            "IO error executing capability ${job.capabilityName}, retrying ($attempt/$retries) in ${delayMs}ms...",
                            "WARN"
                        )
                        delay(delayMs.milliseconds)
                    }
                } catch (e: Exception) {
                    if (e is PauseFlowException || e is CancellationException) {
                        throw e
                    }
                    throw e
                }
            }
            if (lastError is TimeoutCancellationException) {
                throw lastError
            }
            throw Exception(lastError?.message ?: "Execution failed", lastError)
        }

        val handle = object : JobHandle {
            override suspend fun awaitResult(): ExecutionResult = deferredResult.await()

            override fun pause() {
                workerScope.launch { context.signals.sendSignal(PluginSignal.PAUSE) }
            }

            override fun cancel(force: Boolean) {
                Logger.d { "Worker $workerId: Cancelling capability job ${job.id} (force=$force)" }
                workerScope.launch { context.signals.sendSignal(PluginSignal.CANCEL) }
                deferredResult.cancel()
                currentJob.cancel()
            }
        }
        manager.registerJobHandle(job.id, handle)

        val result = try {
            handle.awaitResult()
        } catch (e: TimeoutCancellationException) {
            Logger.e(e) { "CRITICAL WARNING: Worker $workerId: Capability job ${job.id} timed out. The plugin may be hanging and could leak classloaders." }
            ExecutionResult.Error("Plugin execution timed out and may have leaked resources.", e)
        } catch (e: CancellationException) {
            Logger.w { "Worker $workerId: Capability job ${job.id} was cancelled during await" }
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "Worker $workerId: Capability job ${job.id} failed with exception" }
            ExecutionResult.Error(
                "Capability invocation failed (Plugin: '${job.pluginId}', Capability: '${job.capabilityName}'): ${e.message ?: "Unknown error"}",
                e
            )
        } finally {
            progressJob?.cancel()
        }

        when (result) {
            is ExecutionResult.Success -> {
                val response = result.response
                if (!outputFile.isNullOrBlank()) {
                    try {
                        val savedPath = FlowFilePathSecurity.writeValidatedOutputFile(
                            outputFilePath = outputFile,
                            content = response.result.toString(),
                            appDataDir = appDataDir,
                            extensionSettings = extSettings,
                            jobSandboxDir = sandboxDir,
                            operation = "capability _outputFile"
                        )
                        Logger.i { "Worker $workerId: Saved capability result to $savedPath" }
                    } catch (e: SecurityException) {
                        Logger.e(e) { "Worker $workerId: Denied unsafe _outputFile '$outputFile' for job ${job.id}" }
                        throw e
                    } catch (e: Exception) {
                        Logger.e(e) { "Failed to save capability result to $outputFile" }
                    }
                }

                val executionCompletedAt = Clock.System.now()
                val preparedTiming = prepareVerifiedCapabilityTiming(
                    job = job,
                    manifest = manifest,
                    capability = cap
                )
                val attemptDurationMs = lastAttemptDurationMs.get()
                manager.tryCompleteJob(
                    jobId = job.id,
                    result = response.result.toString(),
                    completedAt = executionCompletedAt,
                    onBeforePublishCompleted = { finishedJob ->
                        preparedTiming?.let { (inputSize, fingerprint) ->
                            val repo = timingHistoryRepository ?: return@let
                            val sampleDurationMs = if (job.resumeState != null) {
                                finishedJob.executionMetrics?.totalDurationMs ?: attemptDurationMs.coerceAtLeast(0L)
                            } else {
                                attemptDurationMs.takeIf { it >= 0L }
                                    ?: finishedJob.executionMetrics?.totalDurationMs
                                    ?: 0L
                            }
                            repo.recordCapabilitySample(
                                pluginId = job.pluginId,
                                capabilityName = job.capabilityName,
                                sample = TimingSample(
                                    timestampEpochMs = Clock.System.now().toEpochMilliseconds(),
                                    durationMs = sampleDurationMs.coerceAtLeast(0L),
                                    inputBytesTotal = inputSize.inputBytesTotal,
                                    inputItemCount = inputSize.inputItemCount,
                                    inputSizeTruncated = inputSize.truncated,
                                    optionFingerprint = fingerprint,
                                    pluginVersion = manifest.plugin.version
                                )
                            )
                        }
                    }
                )
                lifecycleCoordinator?.onLifecycleJobCompleted(job)
            }

            is ExecutionResult.Paused -> {
                manager.tryPauseJob(job.id, result.resumeState)
            }

            is ExecutionResult.Error -> {
                val enhancedMessage =
                    "Capability invocation failed (Plugin: '${job.pluginId}', Capability: '${job.capabilityName}'): ${result.message}"
                manager.tryFailJob(job.id, enhancedMessage)
                lifecycleCoordinator?.onLifecycleJobFailed(job, enhancedMessage)
            }
        }
    }

    private suspend fun executeSetupJob(job: BackgroundJob) {
        val plugin = PluginLoader.getPluginById(job.pluginId)
            ?: throw Exception("Plugin ${job.pluginId} not found")

        val context = requirePluginManager().createPluginContext(job.pluginId, job.id)

        // Register a simple handle for cancellation
        val jobExecution = currentCoroutineContext()[kotlinx.coroutines.Job]!!
        manager.registerJobHandle(job.id, object : JobHandle {
            override suspend fun awaitResult(): ExecutionResult =
                ExecutionResult.Success(org.wip.plugintoolkit.api.PluginResponse(kotlinx.serialization.json.JsonPrimitive("Setup Completed")))

            override fun pause() { /* Not supported */
            }

            override fun cancel(force: Boolean) {
                jobExecution.cancel()
            }
        })

        val pluginName = plugin.getManifest().getOrNull()?.plugin?.name ?: job.pluginId
        manager.updateJobProgress(job.id, 0.1f)
        manager.addJobLog(job.id, "Performing setup for $pluginName...")
        Logger.i { "Worker $workerId: Performing setup for plugin '${job.pluginId}' ($pluginName)" }

        val hasSetup = plugin.getManifest().getOrNull()?.hasSetupHandler == true
        if (!hasSetup) {
            manager.addJobLog(job.id, "No setup handler found, skipping setup phase.")
            Logger.d { "Worker $workerId: Plugin '${job.pluginId}' has no setup handler, skipping." }
        } else {
            val timeout = settingsRepository.settings.value.jobs.pluginTimeoutMs
            val setupResult = try {
                if (timeout == -1L) {
                    withContext(kotlinx.coroutines.Dispatchers.IO) { plugin.performSetup(context) }
                } else {
                    withTimeout(timeout.milliseconds) {
                        withContext(kotlinx.coroutines.Dispatchers.IO) { plugin.performSetup(context) }
                    }
                }
            } catch (e: TimeoutCancellationException) {
                val error = "Setup timed out after ${timeout}ms"
                Logger.e(e) { "Worker $workerId: Setup timed out for '${job.pluginId}'" }
                manager.tryFailJob(job.id, error)
                lifecycleCoordinator?.onLifecycleJobFailed(job, error)
                return
            } catch (e: CancellationException) {
                Logger.w { "Worker $workerId: Setup job for '${job.pluginId}' was cancelled" }
                throw e
            } catch (e: Throwable) {
                val error = e.message ?: "Setup failed with exception"
                Logger.e(e) { "Worker $workerId: Exception during setup of '${job.pluginId}': $error" }
                manager.tryFailJob(job.id, error)
                lifecycleCoordinator?.onLifecycleJobFailed(job, error)
                return
            }

            if (setupResult.isFailure) {
                val error = setupResult.exceptionOrNull()?.message ?: "Setup failed"
                Logger.e { "Worker $workerId: Setup failed for '${job.pluginId}': $error" }
                manager.tryFailJob(job.id, error)
                lifecycleCoordinator?.onLifecycleJobFailed(job, error)
                return
            }
            manager.addJobLog(job.id, "Setup successful.")
            Logger.i { "Worker $workerId: Setup successful for '${job.pluginId}'" }
        }

        manager.updateJobProgress(job.id, 1.0f)
        manager.addJobLog(job.id, "Setup phase completed.")
        manager.tryCompleteJob(job.id, "Success")
        lifecycleCoordinator?.onLifecycleJobCompleted(job)
    }

    private suspend fun executeUpdateJob(job: BackgroundJob) {
        val plugin = PluginLoader.getPluginById(job.pluginId)
            ?: throw Exception("Plugin ${job.pluginId} not found")

        val context = requirePluginManager().createPluginContext(job.pluginId, job.id)

        // Register a simple handle for cancellation
        val jobExecution = currentCoroutineContext()[kotlinx.coroutines.Job]!!
        manager.registerJobHandle(job.id, object : JobHandle {
            override suspend fun awaitResult(): ExecutionResult =
                ExecutionResult.Success(org.wip.plugintoolkit.api.PluginResponse(kotlinx.serialization.json.JsonPrimitive("Update Completed")))

            override fun pause() { /* Not supported */
            }

            override fun cancel(force: Boolean) {
                jobExecution.cancel()
            }
        })

        val pluginName = plugin.getManifest().getOrNull()?.plugin?.name ?: job.pluginId
        manager.updateJobProgress(job.id, 0.2f)
        manager.addJobLog(job.id, "Running update handler for $pluginName...")
        Logger.i { "Worker $workerId: Running update handler for plugin '${job.pluginId}' ($pluginName)" }

        val hasUpdate = plugin.getManifest().getOrNull()?.hasUpdateHandler == true
        if (!hasUpdate) {
            manager.addJobLog(job.id, "No update handler found, skipping update phase.")
            Logger.d { "Worker $workerId: Plugin '${job.pluginId}' has no update handler, skipping." }
        } else {
            val timeout = settingsRepository.settings.value.jobs.pluginTimeoutMs
            val updateResult = try {
                if (timeout == -1L) {
                    withContext(kotlinx.coroutines.Dispatchers.IO) { plugin.performUpdate(context) }
                } else {
                    withTimeout(timeout.milliseconds) {
                        withContext(kotlinx.coroutines.Dispatchers.IO) { plugin.performUpdate(context) }
                    }
                }
            } catch (e: TimeoutCancellationException) {
                val error = "Update timed out after ${timeout}ms"
                Logger.e(e) { "Worker $workerId: Update timed out for '${job.pluginId}'" }
                manager.tryFailJob(job.id, error)
                lifecycleCoordinator?.onLifecycleJobFailed(job, error)
                return
            } catch (e: CancellationException) {
                Logger.w { "Worker $workerId: Update job for '${job.pluginId}' was cancelled" }
                throw e
            } catch (e: Throwable) {
                val error = e.message ?: "Update failed with exception"
                Logger.e(e) { "Worker $workerId: Exception during update of '${job.pluginId}': $error" }
                manager.tryFailJob(job.id, error)
                lifecycleCoordinator?.onLifecycleJobFailed(job, error)
                return
            }

            if (updateResult.isFailure) {
                val error = updateResult.exceptionOrNull()?.message ?: "Update failed"
                Logger.e { "Worker $workerId: Update failed for '${job.pluginId}': $error" }
                manager.tryFailJob(job.id, error)
                lifecycleCoordinator?.onLifecycleJobFailed(job, error)
                return
            }
            manager.addJobLog(job.id, "Update successful.")
            Logger.i { "Worker $workerId: Update successful for '${job.pluginId}'" }
        }

        manager.updateJobProgress(job.id, 1.0f)
        manager.addJobLog(job.id, "Update phase completed.")
        manager.tryCompleteJob(job.id, "Success")
        lifecycleCoordinator?.onLifecycleJobCompleted(job)
    }

    private suspend fun executeValidationJob(job: BackgroundJob) {
        val plugin = PluginLoader.getPluginById(job.pluginId)
            ?: throw Exception("Plugin ${job.pluginId} not found")

        val context = requirePluginManager().createPluginContext(job.pluginId, job.id)

        // Register a simple handle for cancellation
        val jobExecution = currentCoroutineContext()[kotlinx.coroutines.Job]!!
        manager.registerJobHandle(job.id, object : JobHandle {
            override suspend fun awaitResult(): ExecutionResult =
                ExecutionResult.Success(org.wip.plugintoolkit.api.PluginResponse(kotlinx.serialization.json.JsonPrimitive("Validation Completed")))

            override fun pause() { /* Not supported */
            }

            override fun cancel(force: Boolean) {
                jobExecution.cancel()
            }
        })

        val pluginName = plugin.getManifest().getOrNull()?.plugin?.name ?: job.pluginId
        manager.updateJobProgress(job.id, 0.2f)
        manager.addJobLog(job.id, "Running validation for $pluginName...")
        Logger.i { "Worker $workerId: Running validation for plugin '${job.pluginId}' ($pluginName)" }

        val timeout = settingsRepository.settings.value.jobs.pluginTimeoutMs
        val validationResult = try {
            if (timeout == -1L) {
                withContext(kotlinx.coroutines.Dispatchers.IO) { plugin.validate(context) }
            } else {
                withTimeout(timeout.milliseconds) {
                    withContext(kotlinx.coroutines.Dispatchers.IO) { plugin.validate(context) }
                }
            }
        } catch (e: TimeoutCancellationException) {
            val error = "Validation timed out after ${timeout}ms"
            Logger.e(e) { "Worker $workerId: Validation timed out for '${job.pluginId}'" }
            manager.tryFailJob(job.id, error)
            lifecycleCoordinator?.onLifecycleJobFailed(job, error)
            return
        } catch (e: CancellationException) {
            Logger.w { "Worker $workerId: Validation job for '${job.pluginId}' was cancelled" }
            throw e
        } catch (e: Throwable) {
            val error = e.message ?: "Validation failed with exception"
            Logger.e(e) { "Worker $workerId: Exception during validation of '${job.pluginId}': $error" }
            manager.tryFailJob(job.id, error)
            lifecycleCoordinator?.onLifecycleJobFailed(job, error)
            return
        }

        if (validationResult.isFailure) {
            val error = validationResult.exceptionOrNull()?.message ?: "Validation failed"
            Logger.w { "Worker $workerId: Validation failed for '${job.pluginId}': $error" }
            manager.tryFailJob(job.id, error)
            lifecycleCoordinator?.onLifecycleJobFailed(job, error)
            return
        }

        manager.updateJobProgress(job.id, 1.0f)
        manager.addJobLog(job.id, "Validation successful.")
        Logger.i { "Worker $workerId: Validation successful for '${job.pluginId}'" }
        manager.tryCompleteJob(job.id, "Success")
        lifecycleCoordinator?.onLifecycleJobCompleted(job)
    }

    private suspend fun executePluginActionJob(job: BackgroundJob) {
        val plugin = PluginLoader.getPluginById(job.pluginId)
            ?: throw Exception("Plugin ${job.pluginId} not found")

        val processor = plugin.getProcessor().getOrThrow()
        val context = requirePluginManager().createPluginContext(job.pluginId, job.id)

        // Register a simple handle for cancellation
        val jobExecution = currentCoroutineContext()[kotlinx.coroutines.Job]!!
        manager.registerJobHandle(job.id, object : JobHandle {
            override suspend fun awaitResult(): ExecutionResult =
                ExecutionResult.Success(org.wip.plugintoolkit.api.PluginResponse(kotlinx.serialization.json.JsonPrimitive("Action Completed")))

            override fun pause() { /* Not supported for actions currently */
            }

            override fun cancel(force: Boolean) {
                jobExecution.cancel()
            }
        })

        manager.updateJobProgress(job.id, 0.1f)
        manager.addJobLog(job.id, "Executing action: ${job.capabilityName}")

        val manifest = plugin.getManifest().getOrThrow()
        val action = manifest.actions.find { it.functionName == job.capabilityName }
            ?: throw Exception("Action ${job.capabilityName} not found in manifest")

        val startMark = kotlin.time.TimeSource.Monotonic.markNow()
        val result = withContext(kotlinx.coroutines.Dispatchers.IO) { processor.runAction(action, job.parameters, context) }
        val durationMs = startMark.elapsedNow().inWholeMilliseconds

        val tracker = (context as? org.wip.plugintoolkit.features.plugin.logic.DefaultPluginContext)?.tracker
        val bytesRead = tracker?.bytesRead
        val bytesWritten = tracker?.bytesWritten
        val networkBytesRead = tracker?.networkBytesRead
        val networkBytesWritten = tracker?.networkBytesWritten
        val throughput = tracker?.averageThroughputBytesPerSec

        manager.recordCapabilityMetric(
            jobId = job.id,
            capabilityName = action.name,
            durationMs = durationMs,
            memoryBytes = null,
            totalMemoryBytes = null,
            bytesRead = bytesRead,
            bytesWritten = bytesWritten,
            networkBytesRead = networkBytesRead,
            networkBytesWritten = networkBytesWritten,
            throughputBytesPerSec = throughput
        )

        if (result.isSuccess) {
            manager.updateJobProgress(job.id, 1.0f)
            manager.addJobLog(job.id, "Action completed successfully.")
            manager.tryCompleteJob(job.id, "Success")
            lifecycleCoordinator?.onLifecycleJobCompleted(job)
            if (action.showToast) {
                val toastMsg = action.toastMessage?.takeIf { it.isNotBlank() }
                    ?: "Action '${action.name}' completed successfully."
                notificationService?.toast(toastMsg)
            }
        } else {
            val error = result.exceptionOrNull()?.message ?: "Action failed"
            manager.tryFailJob(job.id, error)
            lifecycleCoordinator?.onLifecycleJobFailed(job, error)
            if (action.showToast) {
                notificationService?.toast("Action '${action.name}' failed: $error")
            }
        }
    }

    private suspend fun executeInstallationJob(job: BackgroundJob) {
        manager.addJobLog(job.id, "Starting remote installation for ${job.pluginId}...")
        manager.updateJobProgress(job.id, 0.05f)

        val pluginJson = job.parameters["pluginJson"] ?: throw Exception("Missing pluginJson parameter")
        val targetFolderPath = job.parameters["targetFolderPath"]?.let {
            if (it is kotlinx.serialization.json.JsonPrimitive) it.content else it.toString().removeSurrounding("\"")
        } ?: throw Exception("Missing targetFolderPath parameter")

        val plugin = kotlinx.serialization.json.Json.decodeFromJsonElement(
            org.wip.plugintoolkit.features.repository.model.ExtensionPlugin.serializer(),
            pluginJson
        )

        // Register a simple handle for cancellation
        val jobExecution = currentCoroutineContext()[kotlinx.coroutines.Job]!!
        manager.registerJobHandle(job.id, object : JobHandle {
            override suspend fun awaitResult(): ExecutionResult =
                ExecutionResult.Success(org.wip.plugintoolkit.api.PluginResponse(kotlinx.serialization.json.JsonPrimitive("Installation Completed")))

            override fun pause() { /* Not supported */
            }

            override fun cancel(force: Boolean) {
                jobExecution.cancel()
            }
        })

        val downloadKey = "Downloading: ${plugin.fileName}"
        var lastLogTimeMs = 0L

        val result = try {
            requirePluginManager().installRemote(
                plugin = plugin,
                targetFolderPath = targetFolderPath,
                onProgress = { progress ->
                    manager.updateJobProgress(job.id, progress)
                },
                onDownloadProgress = { bytesRead, totalBytes, fraction ->
                    manager.updateCapabilityProgress(job.id, downloadKey, fraction)

                    val now = Clock.System.now().toEpochMilliseconds()
                    val isComplete = fraction >= 1.0f
                    // Only update the main progress bar and log periodically (every 3 seconds or on completion)
                    // since the secondary progress bar displays real-time download progress.
                    if (now - lastLogTimeMs >= 3000L || isComplete) {
                        lastLogTimeMs = now
                        val mappedOverall = (0.05f + fraction * 0.85f).coerceIn(0.05f, 0.90f)
                        manager.updateJobProgress(job.id, mappedOverall)

                        val formattedCurrent = FormatUtils.formatFileSize(bytesRead)
                        val formattedTotal = totalBytes?.takeIf { it > 0 }?.let { FormatUtils.formatFileSize(it) } ?: "unknown"
                        val percentStr = "${(fraction * 100).toInt()}%"
                        val logMsg = "Downloading ${plugin.fileName}: $formattedCurrent / $formattedTotal ($percentStr)"
                        manager.addJobLog(job.id, logMsg, "INFO")
                    }
                }
            )
        } finally {
            manager.removeCapabilityProgress(job.id, downloadKey)
        }

        if (result.isSuccess) {
            manager.updateJobProgress(job.id, 1.0f)
            manager.addJobLog(job.id, "Installation completed successfully.")
            manager.tryCompleteJob(job.id, "Success")
            lifecycleCoordinator?.onLifecycleJobCompleted(job)
        } else {
            val error = result.exceptionOrNull()?.message ?: "Installation failed"
            manager.tryFailJob(job.id, error)
            lifecycleCoordinator?.onLifecycleJobFailed(job, error)
            workerScope.launch {
                notificationService?.toast("Plugin installation failed: $error")
            }
        }
    }


    private suspend fun prepareVerifiedCapabilityTiming(
        job: BackgroundJob,
        manifest: PluginManifest,
        capability: Capability?
    ): Pair<InputSizeSummary, String?>? {
        if (timingHistoryRepository == null) return null
        if (!settingsRepository.settings.value.jobs.enableTimeEstimation) return null
        return try {
            val inputSize = if (capability != null) {
                InputSizeInspector.inspectCapability(
                    capability = capability,
                    parameters = job.parameters,
                    semanticRegistry = semanticRegistry
                )
            } else {
                InputSizeSummary()
            }
            val pluginSettings = runCatching {
                requirePluginManager().loadPluginSettings(job.pluginId).settings
            }.getOrDefault(emptyMap())
            val fingerprint = if (capability != null) {
                OptionFingerprintBuilder.buildForCapability(
                    capability = capability,
                    parameters = job.parameters,
                    manifestSettings = manifest.settings,
                    effectivePluginSettings = pluginSettings,
                    semanticRegistry = semanticRegistry
                )
            } else {
                null
            }
            inputSize to fingerprint
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Logger.w(t) { "Worker $workerId: Failed to prepare timing metadata for '${job.pluginId}:${job.capabilityName}'" }
            null
        }
    }

    private suspend fun executeFlowJob(job: BackgroundJob) {
        manager.addJobLog(job.id, "Executing via FlowEngine...")
        val engine = FlowEngine(
            manager = manager,
            executorRegistry = executorRegistry,
            pluginManager = requirePluginManager(),
            lifecycleCoordinator = lifecycleCoordinator,
            workerScope = workerScope,
            settingsRepository = settingsRepository,
            settingsPersistence = settingsPersistence,
            scratchDiskManager = scratchDiskManager,
            timingHistoryRepository = timingHistoryRepository,
            timeEstimationService = timeEstimationService,
            semanticRegistry = semanticRegistry
        )
        engine.executeFlowJob(job)
    }

    fun stopGracefully() {
        isWorkerActive.set(false)
        val jobToCancel = synchronized(stateLock) {
            if (!executing.get()) waitingJob else null
        }
        jobToCancel?.cancel()
        if (started.compareAndSet(false, true)) {
            workerJob.complete()
        }
    }

    fun stop() {
        isWorkerActive.set(false)
        hardStopped.set(true)
        workerJob.cancel()
    }
}
