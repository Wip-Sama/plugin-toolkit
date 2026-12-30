package org.wip.plugintoolkit.features.job.logic

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.CapabilityContext
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.PluginAction
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginResponse
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.utils.ProcessMemoryUtils
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleCoordinator
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.JobSettings
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JobWorkerReliabilityTest {

    private class FakeSettingsPersistence(
        private val rootDir: String,
        initialSettings: AppSettings = AppSettings(jobs = JobSettings(maxConcurrentJobs = 1, pluginTimeoutMs = -1L))
    ) : SettingsPersistence {
        var settings: AppSettings = initialSettings
        override suspend fun load(): AppSettings = settings
        override suspend fun save(settings: AppSettings) {
            this.settings = settings
        }

        override fun getSettingsDir(): String = rootDir
        override fun getJobsDir(): String = "$rootDir/jobs"
        override fun openLogFolder() {}
        override fun openLatestLog() {}
    }

    @AfterTest
    fun tearDown() {
        unmockkAll()
    }

    private fun createWorkerDependencies(
        persistence: SettingsPersistence,
        settingsRepo: SettingsRepository,
        pluginManager: PluginManager,
        lifecycleCoordinator: PluginLifecycleCoordinator,
        notificationService: NotificationService,
        scratchDiskManager: ScratchDiskManager,
        cleanupManager: SandboxCleanupManager
    ): JobWorkerDependencies = JobWorkerDependencies(
        settingsRepository = settingsRepo,
        settingsPersistence = persistence,
        scratchDiskManager = scratchDiskManager,
        sandboxCleanupManager = cleanupManager,
        notificationService = notificationService,
        pluginManagerProvider = { pluginManager },
        lifecycleCoordinatorProvider = { lifecycleCoordinator }
    )

    @Test
    fun testStopGracefullyWhileIdleCompletesWorkerLifecycle() = runTest {
        val tempDir = Files.createTempDirectory("jw_idle_stop").toFile()
        val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, realScope)
            settingsRepo.isLoaded.first { it }
            val scratch = ScratchDiskManager(settingsRepo, persistence)
            val workerDeps = createWorkerDependencies(
                persistence,
                settingsRepo,
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                scratch,
                SandboxCleanupManager()
            )
            val manager = JobManager(realScope, settingsRepo, scratch, workerDeps)
            manager.stopAll()

            val worker = JobWorker(10, manager, realScope)
            worker.start()

            withContext(Dispatchers.Default) {
                delay(50L)
                worker.stopGracefully()
                withTimeout(3_000L) {
                    worker.lifecycleJob.join()
                }
            }

            assertTrue(worker.lifecycleJob.isCompleted)
            assertFalse(worker.isExecutingJob)
        } finally {
            realScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testStopGracefullyFinishesClaimedJobWithoutStrandingInRunning() = runTest {
        val tempDir = Files.createTempDirectory("jw_graceful_finish").toFile()
        val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, realScope)
            settingsRepo.isLoaded.first { it }

            val mockPluginManager = mockk<PluginManager>(relaxed = true)
            val mockLifecycle = mockk<PluginLifecycleCoordinator>(relaxed = true)
            val mockNotification = mockk<NotificationService>(relaxed = true)
            val mockScratch = mockk<ScratchDiskManager>(relaxed = true)
            every { mockScratch.getJobNodeSandboxDir(any(), any(), any()) } returns File(tempDir, "sb/node_0").apply { mkdirs() }.absolutePath
            every { mockScratch.getJobSandboxDir(any(), any()) } returns File(tempDir, "sb").apply { mkdirs() }.absolutePath

            val workerDeps = createWorkerDependencies(persistence, settingsRepo, mockPluginManager, mockLifecycle, mockNotification, mockScratch, SandboxCleanupManager())

            mockkObject(PluginLoader)
            val mockEntry = mockk<PluginEntry>(relaxed = true)
            val mockProcessor = mockk<DataProcessor>(relaxed = true)
            val started = CompletableDeferred<Unit>()
            val allowFinish = CompletableDeferred<Unit>()

            every { PluginLoader.getPluginById("graceful-plugin") } returns mockEntry
            every { mockEntry.getManifest() } returns Result.success(
                PluginManifest(
                    manifestVersion = "1.0",
                    plugin = PluginInfo("graceful-plugin", "Graceful Plugin", "1.0.0", "Test"),
                    capabilities = listOf(Capability(name = "work", description = "work", returnType = DataType.Primitive(PrimitiveType.STRING))),
                    requirements = Requirements(128, 1000)
                )
            )
            every { mockEntry.getProcessor() } returns Result.success(mockProcessor)
            every { mockProcessor.observeProgress() } returns null
            coEvery { mockProcessor.process(any(), any()) } coAnswers {
                started.complete(Unit)
                allowFinish.await()
                ExecutionResult.Success(PluginResponse(JsonPrimitive("completed-ok")))
            }

            val manager = JobManager(realScope, settingsRepo, mockScratch, workerDeps)
            manager.stopAll()

            val worker = JobWorker(1, manager, realScope)
            worker.start()

            val job1 = BackgroundJob(
                id = "graceful-job-1",
                name = "Graceful Job 1",
                type = JobType.Capability,
                pluginId = "graceful-plugin",
                capabilityName = "work",
                keepResult = true
            )
            val job2 = BackgroundJob(
                id = "graceful-job-2",
                name = "Graceful Job 2",
                type = JobType.Capability,
                pluginId = "graceful-plugin",
                capabilityName = "work",
                keepResult = true
            )
            manager.enqueueJob(job1)
            manager.enqueueJob(job2)

            withContext(Dispatchers.Default) {
                withTimeout(5_000L) { started.await() }
                assertTrue(worker.isExecutingJob)

                // Request graceful stop while job1 is executing
                worker.stopGracefully()

                // Release job1 so it completes
                allowFinish.complete(Unit)

                withTimeout(5_000L) {
                    worker.lifecycleJob.join()
                }
            }

            // job1 must be Completed (never stranded in Running)
            val ended1 = manager.endedJobs.value.find { it.id == "graceful-job-1" }
            assertNotNull(ended1, "job1 must complete and move to endedJobs")
            assertEquals(JobStatus.Completed, ended1.status)
            assertTrue(manager.jobs.value.none { it.id == "graceful-job-1" })

            // job2 must remain Queued because the worker stopped after finishing job1
            val queued2 = manager.jobs.value.find { it.id == "graceful-job-2" }
            assertNotNull(queued2)
            assertEquals(JobStatus.Queued, queued2.status)
        } finally {
            realScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testCapabilityTimeoutPreservesTimeoutCancellationExceptionAndLogsLeakWarning() = runTest {
        val tempDir = Files.createTempDirectory("jw_timeout").toFile()
        val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val persistence = FakeSettingsPersistence(
                tempDir.absolutePath,
                AppSettings(
                    jobs = JobSettings(
                        maxConcurrentJobs = 1,
                        pluginTimeoutMs = 60L,
                        enableTransientRetries = false
                    )
                )
            )
            val settingsRepo = SettingsRepository(persistence, realScope)
            settingsRepo.isLoaded.first { it }

            val mockPluginManager = mockk<PluginManager>(relaxed = true)
            val mockLifecycle = mockk<PluginLifecycleCoordinator>(relaxed = true)
            val mockNotification = mockk<NotificationService>(relaxed = true)
            val mockScratch = mockk<ScratchDiskManager>(relaxed = true)
            every { mockScratch.getJobNodeSandboxDir(any(), any(), any()) } returns File(tempDir, "sb/node_0").apply { mkdirs() }.absolutePath
            every { mockScratch.getJobSandboxDir(any(), any()) } returns File(tempDir, "sb").apply { mkdirs() }.absolutePath

            val workerDeps = createWorkerDependencies(persistence, settingsRepo, mockPluginManager, mockLifecycle, mockNotification, mockScratch, SandboxCleanupManager())

            mockkObject(PluginLoader)
            val mockEntry = mockk<PluginEntry>(relaxed = true)
            val mockProcessor = mockk<DataProcessor>(relaxed = true)
            every { PluginLoader.getPluginById("timeout-plugin") } returns mockEntry
            every { mockEntry.getManifest() } returns Result.success(
                PluginManifest(
                    manifestVersion = "1.0",
                    plugin = PluginInfo("timeout-plugin", "Timeout Plugin", "1.0.0", "Test"),
                    capabilities = listOf(Capability(name = "hang", description = "hang", returnType = DataType.Primitive(PrimitiveType.STRING))),
                    requirements = Requirements(128, 1000)
                )
            )
            every { mockEntry.getProcessor() } returns Result.success(mockProcessor)
            every { mockProcessor.observeProgress() } returns null
            coEvery { mockProcessor.process(any(), any()) } coAnswers {
                delay(10_000L)
                ExecutionResult.Success(PluginResponse(JsonPrimitive("too-late")))
            }

            val manager = JobManager(realScope, settingsRepo, mockScratch, workerDeps)
            val job = BackgroundJob(
                id = "timeout-cap-job",
                name = "Timeout Cap Job",
                type = JobType.Capability,
                pluginId = "timeout-plugin",
                capabilityName = "hang"
            )
            manager.enqueueJob(job)

            withContext(Dispatchers.Default) {
                withTimeout(5_000L) {
                    while (manager.endedJobs.value.none { it.id == job.id }) {
                        delay(15L)
                    }
                }
                manager.stopAll()
            }

            val failed = manager.endedJobs.value.find { it.id == job.id }
            assertNotNull(failed)
            assertEquals(JobStatus.Failed, failed.status)
            assertTrue(
                failed.errorMessage?.contains("Plugin execution timed out and may have leaked resources.") == true,
                "Expected TimeoutCancellationException branch to execute, actual error: ${failed.errorMessage}"
            )
        } finally {
            realScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testCancelledJobStillRegistersFailedSandboxDeletionUnderNonCancellable() = runTest {
        val tempDir = Files.createTempDirectory("jw_noncancellable_cleanup").toFile()
        val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, realScope)
            settingsRepo.isLoaded.first { it }

            val sandboxDirPath = File(tempDir, "jobs/cancel-cleanup-job/sandbox").apply { mkdirs() }.absolutePath
            val mockPluginManager = mockk<PluginManager>(relaxed = true)
            val mockLifecycle = mockk<PluginLifecycleCoordinator>(relaxed = true)
            val mockNotification = mockk<NotificationService>(relaxed = true)
            val mockScratch = mockk<ScratchDiskManager>(relaxed = true)
            val spyCleanup = spyk(SandboxCleanupManager())
            val registered = CompletableDeferred<String>()

            every { mockScratch.getJobNodeSandboxDir(any(), any(), any()) } returns File(sandboxDirPath, "node_0").apply { mkdirs() }.absolutePath
            every { mockScratch.getJobSandboxDir(any(), any()) } returns sandboxDirPath
            every { mockScratch.deleteJobSandbox(any(), any()) } throws IOException("Simulated Windows file lock")
            coEvery { spyCleanup.registerFailedDeletion(any()) } coAnswers {
                callOriginal()
                registered.complete(firstArg())
            }

            val workerDeps = createWorkerDependencies(persistence, settingsRepo, mockPluginManager, mockLifecycle, mockNotification, mockScratch, spyCleanup)

            mockkObject(PluginLoader)
            val mockEntry = mockk<PluginEntry>(relaxed = true)
            val mockProcessor = mockk<DataProcessor>(relaxed = true)
            val running = CompletableDeferred<Unit>()

            every { PluginLoader.getPluginById("cancel-plugin") } returns mockEntry
            every { mockEntry.getManifest() } returns Result.success(
                PluginManifest(
                    manifestVersion = "1.0",
                    plugin = PluginInfo("cancel-plugin", "Cancel Plugin", "1.0.0", "Test"),
                    capabilities = listOf(Capability(name = "long_task", description = "long", returnType = DataType.Primitive(PrimitiveType.STRING))),
                    requirements = Requirements(128, 1000)
                )
            )
            every { mockEntry.getProcessor() } returns Result.success(mockProcessor)
            every { mockProcessor.observeProgress() } returns null
            coEvery { mockProcessor.process(any(), any()) } coAnswers {
                running.complete(Unit)
                delay(60_000L)
                ExecutionResult.Success(PluginResponse(JsonPrimitive("never")))
            }

            val manager = JobManager(realScope, settingsRepo, mockScratch, workerDeps)
            val job = BackgroundJob(
                id = "cancel-cleanup-job",
                name = "Cancel Cleanup Job",
                type = JobType.Capability,
                pluginId = "cancel-plugin",
                capabilityName = "long_task"
            )
            manager.enqueueJob(job)

            val recordedPath = withContext(Dispatchers.Default) {
                withTimeout(5_000L) { running.await() }
                manager.cancelJob(job.id, force = true)
                val path = withTimeout(5_000L) { registered.await() }
                manager.stopAll()
                path
            }

            assertEquals(sandboxDirPath, recordedPath)
            coVerify(exactly = 1) { spyCleanup.registerFailedDeletion(sandboxDirPath) }
        } finally {
            realScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testSetupUpdateValidationActionAndInteractiveRejectionPaths() = runTest {
        val tempDir = Files.createTempDirectory("jw_lifecycle_paths").toFile()
        val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, realScope)
            settingsRepo.isLoaded.first { it }

            val mockPluginManager = mockk<PluginManager>(relaxed = true)
            val mockLifecycle = mockk<PluginLifecycleCoordinator>(relaxed = true)
            val mockNotification = mockk<NotificationService>(relaxed = true)
            val mockScratch = mockk<ScratchDiskManager>(relaxed = true)
            every { mockScratch.getJobNodeSandboxDir(any(), any(), any()) } returns File(tempDir, "sb/node_0").apply { mkdirs() }.absolutePath
            every { mockScratch.getJobSandboxDir(any(), any()) } returns File(tempDir, "sb").apply { mkdirs() }.absolutePath

            val workerDeps = createWorkerDependencies(persistence, settingsRepo, mockPluginManager, mockLifecycle, mockNotification, mockScratch, SandboxCleanupManager())

            mockkObject(PluginLoader)
            val mockEntry = mockk<PluginEntry>(relaxed = true)
            val mockProcessor = mockk<DataProcessor>(relaxed = true)
            val testAction = PluginAction(
                name = "Refresh Cache",
                description = "Refreshes plugin cache",
                functionName = "refresh_cache",
                showToast = true,
                toastMessage = "Cache refreshed"
            )
            val manifest = PluginManifest(
                manifestVersion = "1.0",
                plugin = PluginInfo("life-plugin", "Life Plugin", "1.0.0", "Test"),
                capabilities = listOf(
                    Capability(
                        name = "interactive_cap",
                        description = "UI tool",
                        returnType = DataType.Primitive(PrimitiveType.STRING),
                        context = CapabilityContext.INTERACTIVE_ONLY,
                        isInteractive = true
                    ),
                    Capability(
                        name = "pausable_cap",
                        description = "Pausable",
                        returnType = DataType.Primitive(PrimitiveType.STRING)
                    )
                ),
                actions = listOf(testAction),
                hasSetupHandler = true,
                hasUpdateHandler = true,
                requirements = Requirements(128, 1000)
            )

            every { PluginLoader.getPluginById("life-plugin") } returns mockEntry
            every { mockEntry.getManifest() } returns Result.success(manifest)
            every { mockEntry.getProcessor() } returns Result.success(mockProcessor)
            every { mockProcessor.observeProgress() } returns null
            coEvery { mockEntry.performSetup(any()) } returns Result.success(Unit)
            coEvery { mockEntry.performUpdate(any()) } returns Result.failure(RuntimeException("Update boom"))
            coEvery { mockEntry.validate(any()) } returns Result.success(Unit)
            coEvery { mockProcessor.runAction(testAction, any(), any()) } returns Result.success(Unit)
            coEvery { mockProcessor.process(any(), any()) } returns ExecutionResult.Paused(JsonPrimitive("checkpoint-1"))

            val manager = JobManager(realScope, settingsRepo, mockScratch, workerDeps)
            val jobs = listOf(
                BackgroundJob("j-setup", "Setup", JobType.Setup, pluginId = "life-plugin", capabilityName = "setup", keepResult = true),
                BackgroundJob("j-update", "Update", JobType.Update, pluginId = "life-plugin", capabilityName = "update", keepResult = true),
                BackgroundJob("j-validate", "Validate", JobType.Validation, pluginId = "life-plugin", capabilityName = "validate", keepResult = true),
                BackgroundJob("j-action", "Action", JobType.PluginAction, pluginId = "life-plugin", capabilityName = "refresh_cache", keepResult = true),
                BackgroundJob("j-interactive", "Interactive", JobType.Capability, pluginId = "life-plugin", capabilityName = "interactive_cap", keepResult = true),
                BackgroundJob("j-paused", "Paused", JobType.Capability, pluginId = "life-plugin", capabilityName = "pausable_cap", keepResult = true)
            )
            jobs.forEach { manager.enqueueJob(it) }

            withContext(Dispatchers.Default) {
                withTimeout(10_000L) {
                    while (true) {
                        val endedIds = manager.endedJobs.value.map { it.id }.toSet()
                        val pausedDone = manager.jobs.value.find { it.id == "j-paused" }?.status == JobStatus.Paused
                        if (setOf("j-setup", "j-update", "j-validate", "j-action", "j-interactive").all { it in endedIds } && pausedDone) {
                            break
                        }
                        delay(20L)
                    }
                }
                manager.stopAll()
            }

            assertEquals(JobStatus.Completed, manager.endedJobs.value.first { it.id == "j-setup" }.status)
            assertEquals(JobStatus.Failed, manager.endedJobs.value.first { it.id == "j-update" }.status)
            assertEquals(JobStatus.Completed, manager.endedJobs.value.first { it.id == "j-validate" }.status)
            assertEquals(JobStatus.Completed, manager.endedJobs.value.first { it.id == "j-action" }.status)
            assertEquals(JobStatus.Failed, manager.endedJobs.value.first { it.id == "j-interactive" }.status)
            assertEquals(JobStatus.Paused, manager.jobs.value.first { it.id == "j-paused" }.status)
            coVerify(atLeast = 1) { mockNotification.toast("Cache refreshed") }
        } finally {
            realScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testStopGracefullyMidClaimInsideWaitForNextJobRescuesJobWithoutStranding() = runTest {
        val tempDir = Files.createTempDirectory("jw_mid_claim_stop").toFile()
        val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, realScope)
            settingsRepo.isLoaded.first { it }

            val mockPluginManager = mockk<PluginManager>(relaxed = true)
            val mockLifecycle = mockk<PluginLifecycleCoordinator>(relaxed = true)
            val mockNotification = mockk<NotificationService>(relaxed = true)
            val mockScratch = mockk<ScratchDiskManager>(relaxed = true)
            every { mockScratch.getJobNodeSandboxDir(any(), any(), any()) } returns File(tempDir, "sb/node_0").apply { mkdirs() }.absolutePath
            every { mockScratch.getJobSandboxDir(any(), any()) } returns File(tempDir, "sb").apply { mkdirs() }.absolutePath

            val workerDeps = createWorkerDependencies(persistence, settingsRepo, mockPluginManager, mockLifecycle, mockNotification, mockScratch, SandboxCleanupManager())

            mockkObject(PluginLoader)
            mockkObject(ProcessMemoryUtils)

            val mockEntry = mockk<PluginEntry>(relaxed = true)
            val mockProcessor = mockk<DataProcessor>(relaxed = true)
            every { PluginLoader.getPluginById("mid-claim-plugin") } returns mockEntry
            every { mockEntry.getManifest() } returns Result.success(
                PluginManifest(
                    manifestVersion = "1.0",
                    plugin = PluginInfo("mid-claim-plugin", "Mid Claim Plugin", "1.0.0", "Test"),
                    capabilities = listOf(Capability(name = "work", description = "work", returnType = DataType.Primitive(PrimitiveType.STRING))),
                    requirements = Requirements(128, 1000)
                )
            )
            every { mockEntry.getProcessor() } returns Result.success(mockProcessor)
            every { mockProcessor.observeProgress() } returns null
            coEvery { mockProcessor.process(any(), any()) } returns ExecutionResult.Success(
                PluginResponse(JsonPrimitive("rescued-ok"))
            )

            // Deterministically pause waitForNextJob() RIGHT AFTER _jobs.update transitioned the job to Running,
            // while it executes getAllDescendantsMemoryBytes() before returning to JobWorker.
            val insidePostClaimOsQuery = CountDownLatch(1)
            val releasePostClaimOsQuery = CountDownLatch(1)
            val blockedOnce = AtomicBoolean(false)
            every { ProcessMemoryUtils.getAllDescendantsMemoryBytes() } answers {
                if (blockedOnce.compareAndSet(false, true)) {
                    insidePostClaimOsQuery.countDown()
                    releasePostClaimOsQuery.await(5, TimeUnit.SECONDS)
                }
                0L
            }

            val manager = JobManager(realScope, settingsRepo, mockScratch, workerDeps)
            manager.stopAll()

            val worker = JobWorker(99, manager, realScope)
            worker.start()

            manager.enqueueJob(
                BackgroundJob(
                    id = "mid-claim-job",
                    name = "Mid Claim Job",
                    type = JobType.Capability,
                    pluginId = "mid-claim-plugin",
                    capabilityName = "work",
                    keepResult = true
                )
            )

            withContext(Dispatchers.Default) {
                assertTrue(
                    insidePostClaimOsQuery.await(5, TimeUnit.SECONDS),
                    "Worker should have claimed job and entered post-claim OS memory query"
                )
                assertEquals(
                    JobStatus.Running,
                    manager.jobs.value.find { it.id == "mid-claim-job" }?.status,
                    "Job must already be marked Running in _jobs at the moment stopGracefully() fires"
                )

                // Fire stopGracefully() right in the middle of waitForNextJob()'s post-claim window
                worker.stopGracefully()
                // Brief pause so cancellation propagates to waitDeferred before post-claim OS query returns
                delay(50L)
                releasePostClaimOsQuery.countDown()

                withTimeout(5_000L) {
                    worker.lifecycleJob.join()
                }
            }

            // Rescued job must have executed to completion and MUST NOT be stranded in JobStatus.Running
            assertTrue(
                manager.jobs.value.none { it.id == "mid-claim-job" },
                "Claimed job must never be stranded in active _jobs after concurrent stopGracefully()"
            )
            val completed = manager.endedJobs.value.find { it.id == "mid-claim-job" }
            assertNotNull(completed, "Rescued job must finish and land in endedJobs")
            assertEquals(JobStatus.Completed, completed.status)
        } finally {
            realScope.cancel()
            tempDir.deleteRecursively()
        }
    }
}
