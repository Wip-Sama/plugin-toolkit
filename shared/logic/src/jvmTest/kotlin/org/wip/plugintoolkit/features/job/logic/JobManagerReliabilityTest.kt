package org.wip.plugintoolkit.features.job.logic

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.JobHandle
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
import org.wip.plugintoolkit.features.job.model.ResourceUsageSample
import org.wip.plugintoolkit.features.job.utils.ProcessGpuUtils
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleCoordinator
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.JobSettings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

class JobManagerReliabilityTest {

    private class FakeSettingsPersistence(private val rootDir: String) : SettingsPersistence {
        var settings = AppSettings(jobs = JobSettings(maxConcurrentJobs = 4, pluginTimeoutMs = -1L))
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

    @Test
    fun testConcurrentTerminalTransitionsPreserveMetricsAndSingleEndedEntry() = runTest {
        val tempDir = Files.createTempDirectory("jm_cas_metrics").toFile()
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, backgroundScope)
            settingsRepo.isLoaded.first { it }
            val jobManager = JobManager(backgroundScope, settingsRepo)
            jobManager.stopAll()

            repeat(15) { round ->
                val jobId = "race-job-$round"
                val job = BackgroundJob(
                    id = jobId,
                    name = "Race Job $round",
                    type = JobType.Capability,
                    pluginId = "test-plugin",
                    capabilityName = "cap-$round",
                    keepResult = true
                )
                jobManager.enqueueJob(job)
                val claimed = jobManager.waitForNextJob()
                assertEquals(jobId, claimed.id)

                jobManager.recordCapabilityMetric(
                    jobId = jobId,
                    capabilityName = "cap-$round",
                    durationMs = 123L,
                    memoryBytes = 4096L,
                    peakVramBytes = 8192L,
                    avgProcessCpuPercent = 25.0,
                    peakProcessCpuPercent = 40.0
                )
                jobManager.recordLivePeakMemory(jobId, 16384L)
                jobManager.recordLivePeakVram(jobId, 32768L)
                jobManager.recordLivePeakCpu(jobId, 55.5)
                jobManager.recordResourceSample(
                    jobId,
                    ResourceUsageSample(
                        timestamp = Clock.System.now(),
                        elapsedMs = 10L,
                        ramUsageBytes = 16384L,
                        totalRamBytes = 65536L,
                        processVramBytes = 32768L,
                        processCpuPercent = 55.5,
                        systemCpuPercent = 30.0,
                        availableCores = 4
                    )
                )

                val winners = AtomicInteger(0)
                withContext(Dispatchers.Default) {
                    val noise = launch {
                        repeat(20) { idx ->
                            jobManager.updateJob("nonexistent-$idx") { it }
                        }
                    }
                    val tasks = listOf(
                        async {
                            if (jobManager.tryCompleteJob(jobId, "ok")) winners.incrementAndGet()
                        },
                        async {
                            if (jobManager.tryFailJob(jobId, "err")) winners.incrementAndGet()
                        },
                        async {
                            val before = jobManager.endedJobs.value.any { it.id == jobId }
                            jobManager.cancelJob(jobId, force = true)
                            if (!before && jobManager.endedJobs.value.find { it.id == jobId }?.status == JobStatus.Cancelled) {
                                winners.incrementAndGet()
                            }
                        }
                    )
                    tasks.awaitAll()
                    noise.join()
                }

                // Job must no longer be in active _jobs and must appear exactly once in _endedJobs
                assertTrue(jobManager.jobs.value.none { it.id == jobId })
                val endedMatches = jobManager.endedJobs.value.filter { it.id == jobId }
                assertEquals(1, endedMatches.size, "Expected single ended entry for $jobId")
                val ended = endedMatches.single()
                val metrics = ended.executionMetrics
                assertNotNull(metrics, "Execution metrics must not be wiped by CAS retries")
                assertEquals(1, metrics.capabilityMetrics.size)
                assertTrue((metrics.memoryUsageBytes ?: 0L) >= 16384L)
                assertEquals(32768L, metrics.peakProcessVramBytes)
                assertEquals(55.5, metrics.peakProcessCpuPercent)
                assertEquals(1, metrics.resourceTimeline.size)
                assertTrue(winners.get() >= 1)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testConcurrentWaitForNextJobClaimsEachJobExactlyOnce() = runTest {
        val tempDir = Files.createTempDirectory("jm_claim_race").toFile()
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            persistence.settings = AppSettings(jobs = JobSettings(maxConcurrentJobs = 20))
            val settingsRepo = SettingsRepository(persistence, backgroundScope)
            settingsRepo.isLoaded.first { it }
            val jobManager = JobManager(backgroundScope, settingsRepo)
            jobManager.stopAll()

            val totalJobs = 20
            repeat(totalJobs) { idx ->
                jobManager.enqueueJob(
                    BackgroundJob(
                        id = "claim-$idx",
                        name = "Claim $idx",
                        type = JobType.Capability,
                        pluginId = "p",
                        capabilityName = "c-$idx",
                        keepResult = true
                    )
                )
            }

            val claimedIds = withContext(Dispatchers.Default) {
                (0 until totalJobs).map {
                    async { jobManager.waitForNextJob().id }
                }.awaitAll()
            }

            assertEquals(totalJobs, claimedIds.size)
            assertEquals(totalJobs, claimedIds.toSet().size, "Every job must be claimed by at most one worker")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testClearEndedJobAndClearAllEndedJobsRemoveAllSixMetricMaps() = runTest {
        val tempDir = Files.createTempDirectory("jm_clear_metrics").toFile()
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, backgroundScope)
            settingsRepo.isLoaded.first { it }
            val jobManager = JobManager(backgroundScope, settingsRepo)
            jobManager.stopAll()

            fun enqueueAndFinish(id: String) {
                jobManager.enqueueJob(
                    BackgroundJob(
                        id = id,
                        name = "Job $id",
                        type = JobType.Capability,
                        pluginId = "p",
                        capabilityName = "cap-$id",
                        keepResult = true
                    )
                )
            }

            enqueueAndFinish("job-a")
            enqueueAndFinish("job-b")
            val claimedA = jobManager.waitForNextJob()
            val claimedB = jobManager.waitForNextJob()
            jobManager.tryCompleteJob(claimedA.id, "done-a")
            jobManager.tryCompleteJob(claimedB.id, "done-b")

            // Simulate late/stray resource metrics recorded after completion on both ended jobs
            listOf("job-a", "job-b").forEach { id ->
                jobManager.recordLivePeakMemory(id, 10_000L)
                jobManager.recordLivePeakVram(id, 20_000L)
                jobManager.recordLivePeakCpu(id, 77.0)
                jobManager.recordCapabilityMetric(id, "late-cap", 50L, 10_000L, peakVramBytes = 20_000L)
                jobManager.recordResourceSample(
                    id,
                    ResourceUsageSample(
                        timestamp = Clock.System.now(),
                        elapsedMs = 1L,
                        ramUsageBytes = 10_000L,
                        totalRamBytes = 64_000L
                    )
                )
            }

            // Clearing job-a must clear all metric maps for job-a while leaving job-b intact
            jobManager.clearEndedJob("job-a")
            assertNull(jobManager.getLivePeakMemory("job-a"))
            assertNull(jobManager.getLivePeakVram("job-a"))
            assertNull(jobManager.getLivePeakCpu("job-a"))
            assertTrue(jobManager.getResourceTimeline("job-a").isEmpty())

            assertEquals(10_000L, jobManager.getLivePeakMemory("job-b"))
            assertEquals(20_000L, jobManager.getLivePeakVram("job-b"))
            assertEquals(77.0, jobManager.getLivePeakCpu("job-b"))
            assertEquals(1, jobManager.getResourceTimeline("job-b").size)

            // Clearing all ended jobs must clear job-b's metric maps as well
            jobManager.clearAllEndedJobs()
            assertNull(jobManager.getLivePeakMemory("job-b"))
            assertNull(jobManager.getLivePeakVram("job-b"))
            assertNull(jobManager.getLivePeakCpu("job-b"))
            assertTrue(jobManager.getResourceTimeline("job-b").isEmpty())
            assertTrue(jobManager.endedJobs.value.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testRapidRestartJobProducesUniqueMonotonicIds() = runTest {
        val tempDir = Files.createTempDirectory("jm_restart_ids").toFile()
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, backgroundScope)
            settingsRepo.isLoaded.first { it }
            val jobManager = JobManager(backgroundScope, settingsRepo)
            jobManager.stopAll()

            val seed = BackgroundJob(
                id = "seed-job",
                name = "Seed Job",
                type = JobType.Capability,
                pluginId = "p",
                capabilityName = "fast_cap",
                keepResult = true
            )
            jobManager.enqueueJob(seed)
            val claimed = jobManager.waitForNextJob()
            jobManager.tryCompleteJob(claimed.id, "ok")

            val ids = (1..50).map {
                val restartedId = jobManager.restartJob("seed-job")
                assertNotNull(restartedId)
                restartedId
            }

            assertEquals(50, ids.toSet().size, "Rapid restarts within the same ms must never collide")
            assertEquals(50, jobManager.jobs.value.size)
            val suffixes = ids.map { it.substringAfterLast('-').toLong() }
            assertEquals(suffixes.sorted(), suffixes, "Sequence suffixes must be strictly monotonic")
            assertEquals(50, suffixes.toSet().size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testStopAllJoinsActiveWorkersBeforeReturning() = runTest {
        val tempDir = Files.createTempDirectory("jm_stop_join").toFile()
        val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            persistence.settings = AppSettings(jobs = JobSettings(maxConcurrentJobs = 1, pluginTimeoutMs = -1L))
            val settingsRepo = SettingsRepository(persistence, realScope)
            settingsRepo.isLoaded.first { it }

            val cleanupStarted = CompletableDeferred<Unit>()
            val cleanupFinished = AtomicBoolean(false)
            val jobStarted = CompletableDeferred<Unit>()

            val mockPluginManager = mockk<PluginManager>(relaxed = true)
            val mockLifecycleCoordinator = mockk<PluginLifecycleCoordinator>(relaxed = true)
            val mockNotificationService = mockk<NotificationService>(relaxed = true)
            val mockScratch = mockk<ScratchDiskManager>(relaxed = true)
            val cleanupManager = SandboxCleanupManager()

            every { mockScratch.getJobNodeSandboxDir(any(), any(), any()) } returns File(tempDir, "sandbox/node_0").apply { mkdirs() }.absolutePath
            every { mockScratch.getJobSandboxDir(any(), any()) } returns File(tempDir, "sandbox").apply { mkdirs() }.absolutePath
            every { mockScratch.deleteJobSandbox(any(), any()) } answers {
                cleanupStarted.complete(Unit)
                Thread.sleep(150L)
                cleanupFinished.set(true)
            }

            val workerDeps = JobWorkerDependencies(
                settingsRepository = settingsRepo,
                settingsPersistence = persistence,
                scratchDiskManager = mockScratch,
                sandboxCleanupManager = cleanupManager,
                notificationService = mockNotificationService,
                pluginManagerProvider = { mockPluginManager },
                lifecycleCoordinatorProvider = { mockLifecycleCoordinator }
            )

            mockkObject(PluginLoader)
            val mockEntry = mockk<PluginEntry>(relaxed = true)
            val mockProcessor = mockk<DataProcessor>(relaxed = true)
            every { PluginLoader.getPluginById("join-plugin") } returns mockEntry
            every { mockEntry.getManifest() } returns Result.success(
                PluginManifest(
                    manifestVersion = "1.0",
                    plugin = PluginInfo("join-plugin", "Join Plugin", "1.0.0", "Test"),
                    capabilities = listOf(Capability(name = "slow", description = "slow", returnType = DataType.Primitive(PrimitiveType.STRING))),
                    requirements = Requirements(128, 1000)
                )
            )
            every { mockEntry.getProcessor() } returns Result.success(mockProcessor)
            every { mockProcessor.observeProgress() } returns null
            coEvery { mockProcessor.process(any(), any()) } coAnswers {
                jobStarted.complete(Unit)
                delay(60_000L)
                ExecutionResult.Success(PluginResponse(JsonPrimitive("never")))
            }

            val jobManager = JobManager(realScope, settingsRepo, mockScratch, workerDeps)
            jobManager.enqueueJob(
                BackgroundJob(
                    id = "join-test-job",
                    name = "Join Test Job",
                    type = JobType.Capability,
                    pluginId = "join-plugin",
                    capabilityName = "slow"
                )
            )

            withContext(Dispatchers.Default) {
                withTimeout(5_000L) { jobStarted.await() }
                jobManager.stopAll()
            }

            assertTrue(cleanupStarted.isCompleted, "Worker finally cleanup should have started")
            assertTrue(cleanupFinished.get(), "stopAll() must wait until active worker sandbox cleanup finishes")
        } finally {
            realScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testNoNullLookupVisibilityGapDuringSlowOsMetricFinalization() = runTest {
        val tempDir = Files.createTempDirectory("jm_visibility_gap").toFile()
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, backgroundScope)
            settingsRepo.isLoaded.first { it }
            val jobManager = JobManager(backgroundScope, settingsRepo)
            jobManager.stopAll()

            val jobId = "visibility-gap-job"
            jobManager.enqueueJob(
                BackgroundJob(
                    id = jobId,
                    name = "Visibility Gap Job",
                    type = JobType.Capability,
                    pluginId = "p",
                    capabilityName = "c",
                    keepResult = true
                )
            )
            val claimed = jobManager.waitForNextJob()
            assertEquals(jobId, claimed.id)

            mockkObject(ProcessGpuUtils)
            val enteredSlowOsQuery = CountDownLatch(1)
            every { ProcessGpuUtils.getSystemVramBytes() } answers {
                enteredSlowOsQuery.countDown()
                Thread.sleep(120L)
                Pair(1024L, 4096L)
            }

            val nullObservations = AtomicInteger(0)
            val totalObservations = AtomicInteger(0)
            val stopPolling = AtomicBoolean(false)

            withContext(Dispatchers.Default) {
                val poller = launch {
                    while (!stopPolling.get()) {
                        val found = jobManager.jobs.value.find { it.id == jobId }
                            ?: jobManager.endedJobs.value.find { it.id == jobId }
                        totalObservations.incrementAndGet()
                        if (found == null) {
                            nullObservations.incrementAndGet()
                        }
                        Thread.yield()
                    }
                }
                val completed = jobManager.tryCompleteJob(jobId, "ok")
                stopPolling.set(true)
                poller.join()
                assertTrue(completed)
            }

            assertTrue(enteredSlowOsQuery.count == 0L, "Slow OS VRAM query should have executed during finalization")
            assertTrue(totalObservations.get() > 0, "Expected concurrent lookups during finalization")
            assertEquals(
                0,
                nullObservations.get(),
                "Job must never transiently vanish from both _jobs and _endedJobs during OS metric finalization"
            )
            assertEquals(JobStatus.Completed, jobManager.endedJobs.value.find { it.id == jobId }?.status)
            assertTrue(jobManager.jobs.value.none { it.id == jobId })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testRegisterJobHandleRacingWithCancelJobNeverOrphansHandle() = runTest {
        val tempDir = Files.createTempDirectory("jm_handle_cancel_race").toFile()
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, backgroundScope)
            settingsRepo.isLoaded.first { it }
            val jobManager = JobManager(backgroundScope, settingsRepo)
            jobManager.stopAll()

            val jobId = "handle-race-job"
            jobManager.enqueueJob(
                BackgroundJob(
                    id = jobId,
                    name = "Handle Race Job",
                    type = JobType.Capability,
                    pluginId = "p",
                    capabilityName = "c",
                    keepResult = true
                )
            )
            jobManager.waitForNextJob()

            mockkObject(ProcessGpuUtils)
            val cancelInFinalization = CountDownLatch(1)
            val releaseCancel = CountDownLatch(1)
            every { ProcessGpuUtils.getSystemVramBytes() } answers {
                cancelInFinalization.countDown()
                releaseCancel.await(3, TimeUnit.SECONDS)
                null
            }

            val handleCancelled = AtomicBoolean(false)
            val handle = object : JobHandle {
                override suspend fun awaitResult(): ExecutionResult =
                    ExecutionResult.Success(PluginResponse(JsonPrimitive("never")))
                override fun pause() {}
                override fun cancel(force: Boolean) {
                    handleCancelled.set(true)
                }
            }

            withContext(Dispatchers.Default) {
                val cancelTask = launch {
                    jobManager.cancelJob(jobId, force = true)
                }
                assertTrue(cancelInFinalization.await(3, TimeUnit.SECONDS))
                // Register handle while cancelJob is mid-finalization (job is still in _jobs during OS query)
                jobManager.registerJobHandle(jobId, handle)
                releaseCancel.countDown()
                cancelTask.join()
            }

            assertTrue(handleCancelled.get(), "Handle registered concurrently with cancelJob must be cancelled")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testStopAllWithTimeoutReturnsBoundedWhenWorkerHangsUninterruptibly() = runTest {
        val tempDir = Files.createTempDirectory("jm_stop_timeout").toFile()
        val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val uninterruptibleRelease = CountDownLatch(1)
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            persistence.settings = AppSettings(jobs = JobSettings(maxConcurrentJobs = 1, pluginTimeoutMs = -1L))
            val settingsRepo = SettingsRepository(persistence, realScope)
            settingsRepo.isLoaded.first { it }

            val enteredBlockingCall = CompletableDeferred<Unit>()
            val mockPluginManager = mockk<PluginManager>(relaxed = true)
            val mockLifecycleCoordinator = mockk<PluginLifecycleCoordinator>(relaxed = true)
            val mockNotificationService = mockk<NotificationService>(relaxed = true)
            val mockScratch = mockk<ScratchDiskManager>(relaxed = true)
            every { mockScratch.getJobNodeSandboxDir(any(), any(), any()) } returns File(tempDir, "sb/node_0").apply { mkdirs() }.absolutePath
            every { mockScratch.getJobSandboxDir(any(), any()) } returns File(tempDir, "sb").apply { mkdirs() }.absolutePath

            val workerDeps = JobWorkerDependencies(
                settingsRepository = settingsRepo,
                settingsPersistence = persistence,
                scratchDiskManager = mockScratch,
                sandboxCleanupManager = SandboxCleanupManager(),
                notificationService = mockNotificationService,
                pluginManagerProvider = { mockPluginManager },
                lifecycleCoordinatorProvider = { mockLifecycleCoordinator }
            )

            mockkObject(PluginLoader)
            val mockEntry = mockk<PluginEntry>(relaxed = true)
            val mockProcessor = mockk<DataProcessor>(relaxed = true)
            every { PluginLoader.getPluginById("hung-plugin") } returns mockEntry
            every { mockEntry.getManifest() } returns Result.success(
                PluginManifest(
                    manifestVersion = "1.0",
                    plugin = PluginInfo("hung-plugin", "Hung Plugin", "1.0.0", "Test"),
                    capabilities = listOf(Capability(name = "block", description = "block", returnType = DataType.Primitive(PrimitiveType.STRING))),
                    requirements = Requirements(128, 1000)
                )
            )
            every { mockEntry.getProcessor() } returns Result.success(mockProcessor)
            every { mockProcessor.observeProgress() } returns null
            coEvery { mockProcessor.process(any(), any()) } coAnswers {
                enteredBlockingCall.complete(Unit)
                // Simulate uninterruptible native/blocking I/O ignoring coroutine cancellation
                while (!uninterruptibleRelease.await(50, TimeUnit.MILLISECONDS)) {
                    // keep blocking until test teardown releases latch
                }
                ExecutionResult.Success(PluginResponse(JsonPrimitive("done")))
            }

            val jobManager = JobManager(realScope, settingsRepo, mockScratch, workerDeps)
            jobManager.enqueueJob(
                BackgroundJob(
                    id = "hung-worker-job",
                    name = "Hung Worker Job",
                    type = JobType.Capability,
                    pluginId = "hung-plugin",
                    capabilityName = "block"
                )
            )

            val elapsedMs = withContext(Dispatchers.Default) {
                withTimeout(5_000L) { enteredBlockingCall.await() }
                val startNanos = System.nanoTime()
                jobManager.stopAllWithTimeout(joinTimeoutMs = 150L)
                (System.nanoTime() - startNanos) / 1_000_000L
            }

            assertTrue(
                elapsedMs < 2_000L,
                "stopAllWithTimeout must return promptly on uninterruptibly hung workers (elapsed=${elapsedMs}ms)"
            )
        } finally {
            uninterruptibleRelease.countDown()
            realScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testEndedJobsEvictionCleansEvictedMetricMaps() = runTest {
        val tempDir = Files.createTempDirectory("jm_evict_metrics").toFile()
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            persistence.settings = AppSettings(jobs = JobSettings(maxConcurrentJobs = 4, maxEndedJobs = 2))
            val settingsRepo = SettingsRepository(persistence, backgroundScope)
            settingsRepo.isLoaded.first { it }
            val jobManager = JobManager(backgroundScope, settingsRepo)
            jobManager.stopAll()

            fun runAndComplete(id: String) {
                jobManager.enqueueJob(
                    BackgroundJob(
                        id = id,
                        name = "Job $id",
                        type = JobType.Capability,
                        pluginId = "p",
                        capabilityName = "cap-$id",
                        keepResult = true
                    )
                )
            }

            runAndComplete("evict-1")
            jobManager.waitForNextJob()
            jobManager.tryCompleteJob("evict-1", "r1")
            // Simulate late stray metrics arriving after completion
            jobManager.recordLivePeakMemory("evict-1", 5_000L)
            jobManager.recordLivePeakVram("evict-1", 6_000L)
            jobManager.recordLivePeakCpu("evict-1", 42.0)
            jobManager.recordResourceSample(
                "evict-1",
                ResourceUsageSample(
                    timestamp = Clock.System.now(),
                    elapsedMs = 1L,
                    ramUsageBytes = 5_000L,
                    totalRamBytes = 64_000L
                )
            )

            runAndComplete("evict-2")
            jobManager.waitForNextJob()
            jobManager.tryCompleteJob("evict-2", "r2")

            // Completing evict-3 evicts evict-1 because maxEndedJobs == 2
            runAndComplete("evict-3")
            jobManager.waitForNextJob()
            jobManager.tryCompleteJob("evict-3", "r3")

            assertFalse(jobManager.endedJobs.value.any { it.id == "evict-1" })
            assertNull(jobManager.getLivePeakMemory("evict-1"))
            assertNull(jobManager.getLivePeakVram("evict-1"))
            assertNull(jobManager.getLivePeakCpu("evict-1"))
            assertTrue(jobManager.getResourceTimeline("evict-1").isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testPauseJobBeforeRegisterJobHandleImmediatelyForwardsPause() = runTest {
        val tempDir = Files.createTempDirectory("jm_pause_before_handle").toFile()
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, backgroundScope)
            settingsRepo.isLoaded.first { it }
            val jobManager = JobManager(backgroundScope, settingsRepo)
            jobManager.stopAll()

            val jobId = "cap-pause-race-job"
            jobManager.enqueueJob(
                BackgroundJob(
                    id = jobId,
                    name = "Capability Pause Race Job",
                    type = JobType.Capability,
                    pluginId = "test-plugin",
                    capabilityName = "long_cap",
                    isPausable = true,
                    keepResult = true
                )
            )
            val claimed = jobManager.waitForNextJob()
            assertEquals(JobStatus.Running, claimed.status)

            // Pause arrives while job is Running but before worker calls registerJobHandle()
            jobManager.pauseJob(jobId)
            assertEquals(
                JobStatus.PauseRequested,
                jobManager.jobs.value.find { it.id == jobId }?.status,
                "Running job must transition to PauseRequested on pauseJob()"
            )

            val pauseCalls = AtomicInteger(0)
            val cancelForwarded = AtomicBoolean(false)
            val handle = object : JobHandle {
                override suspend fun awaitResult(): ExecutionResult =
                    ExecutionResult.Success(PluginResponse(JsonPrimitive("never")))
                override fun pause() {
                    pauseCalls.incrementAndGet()
                }
                override fun cancel(force: Boolean) {
                    cancelForwarded.set(true)
                }
            }

            jobManager.registerJobHandle(jobId, handle)

            assertEquals(
                1,
                pauseCalls.get(),
                "registerJobHandle() must immediately forward handle.pause() once when job is already PauseRequested"
            )
            assertFalse(cancelForwarded.get(), "registerJobHandle() must not cancel a PauseRequested job")

            // A redundant pauseJob() call while already PauseRequested must not invoke pause() a second time
            jobManager.pauseJob(jobId)
            assertEquals(1, pauseCalls.get(), "Redundant pauseJob() must not duplicate handle.pause()")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testConcurrentPauseJobAndRegisterJobHandleForwardsPauseExactlyOnce() = runTest {
        val tempDir = Files.createTempDirectory("jm_pause_register_concurrent").toFile()
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, backgroundScope)
            settingsRepo.isLoaded.first { it }
            val jobManager = JobManager(backgroundScope, settingsRepo)
            jobManager.stopAll()

            withContext(Dispatchers.Default) {
                repeat(50) { iteration ->
                    val jobId = "cap-pause-concurrent-$iteration"
                    jobManager.enqueueJob(
                        BackgroundJob(
                            id = jobId,
                            name = "Concurrent Pause Race $iteration",
                            type = JobType.Capability,
                            pluginId = "test-plugin",
                            capabilityName = "long_cap",
                            isPausable = true,
                            keepResult = true
                        )
                    )
                    val claimed = jobManager.waitForNextJob()
                    assertEquals(JobStatus.Running, claimed.status)

                    val pauseCalls = AtomicInteger(0)
                    val cancelCalls = AtomicInteger(0)
                    val handle = object : JobHandle {
                        override suspend fun awaitResult(): ExecutionResult =
                            ExecutionResult.Success(PluginResponse(JsonPrimitive("never")))
                        override fun pause() {
                            pauseCalls.incrementAndGet()
                        }
                        override fun cancel(force: Boolean) {
                            cancelCalls.incrementAndGet()
                        }
                    }

                    val gate = CompletableDeferred<Unit>()
                    val pauseTask = async {
                        gate.await()
                        jobManager.pauseJob(jobId)
                    }
                    val registerTask = async {
                        gate.await()
                        jobManager.registerJobHandle(jobId, handle)
                    }
                    gate.complete(Unit)
                    awaitAll(pauseTask, registerTask)

                    assertEquals(
                        1,
                        pauseCalls.get(),
                        "Iteration $iteration: concurrent pauseJob/registerJobHandle must forward handle.pause() exactly once"
                    )
                    assertEquals(0, cancelCalls.get(), "Iteration $iteration: handle must not be cancelled")
                    jobManager.unregisterJobHandle(jobId)
                    jobManager.tryCompleteJob(jobId, "ok")
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testDebouncedPersistenceCoalescesBurstsFlushJobsIsImmediateAndErrorsSurvive() = runBlocking {
        val tempDir = Files.createTempDirectory("jm_debounce_flush").toFile()
        val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val persistence = FakeSettingsPersistence(tempDir.absolutePath)
            val settingsRepo = SettingsRepository(persistence, realScope)
            settingsRepo.isLoaded.first { it }

            val saveCount = AtomicInteger(0)
            val failNextSave = AtomicBoolean(false)
            val lastSavedIds = mutableListOf<String>()
            val jobManager = JobManager.createForTest(
                scope = realScope,
                settingsRepository = settingsRepo,
                saveDebounceMs = 300L,
                onSaveJobs = { jobs ->
                    if (failNextSave.getAndSet(false)) {
                        throw IOException("Simulated transient jobs.json write failure")
                    }
                    saveCount.incrementAndGet()
                    synchronized(lastSavedIds) {
                        lastSavedIds.clear()
                        lastSavedIds.addAll(jobs.map { it.id })
                    }
                }
            )
            // Allow initial load to complete, then burst-enqueue/pause jobs inside the debounce window
            delay(50L)
            repeat(11) { idx ->
                val jobId = "burst-$idx"
                jobManager.enqueueJob(
                    BackgroundJob(
                        id = jobId,
                        name = "Burst $jobId",
                        type = JobType.Capability,
                        pluginId = "test-plugin",
                        capabilityName = "cap"
                    )
                )
                jobManager.pauseJob(jobId)
            }
            assertEquals(0, saveCount.get(), "Rapid burst should stay coalesced during debounce window")

            // flushJobs() must write immediately without waiting for debounce timer
            jobManager.flushJobs()
            assertEquals(1, saveCount.get(), "flushJobs() must persist immediately")
            synchronized(lastSavedIds) {
                assertEquals(11, lastSavedIds.size)
            }

            // Letting the debounce timer elapse must not perform a duplicate write of the same snapshot
            delay(450L)
            assertEquals(1, saveCount.get(), "Debounce timer must not rewrite already-flushed job state")

            // Transient failure must be swallowed inside the persistence loop so subsequent saves succeed
            failNextSave.set(true)
            jobManager.enqueueJob(
                BackgroundJob(
                    id = "after-fail-1",
                    name = "After Fail 1",
                    type = JobType.Capability,
                    pluginId = "test-plugin",
                    capabilityName = "cap"
                )
            )
            jobManager.pauseJob("after-fail-1")
            delay(450L)
            assertEquals(1, saveCount.get(), "Simulated failure should prevent saveCount increment")

            jobManager.enqueueJob(
                BackgroundJob(
                    id = "after-fail-2",
                    name = "After Fail 2",
                    type = JobType.Capability,
                    pluginId = "test-plugin",
                    capabilityName = "cap"
                )
            )
            jobManager.pauseJob("after-fail-2")
            delay(450L)
            assertEquals(2, saveCount.get(), "Debounced persistence collector must stay alive after transient failure")
            synchronized(lastSavedIds) {
                assertTrue("after-fail-2" in lastSavedIds)
            }

            // Also verify real JobRepository atomic persistence via flushJobs()
            val realDir = Files.createTempDirectory("jm_real_flush").toFile()
            try {
                val realPersistence = FakeSettingsPersistence(realDir.absolutePath)
                val realSettings = SettingsRepository(realPersistence, realScope)
                realSettings.isLoaded.first { it }
                val realJobManager = JobManager(realScope, realSettings)
                realJobManager.enqueueJob(
                    BackgroundJob(
                        id = "real-paused",
                        name = "Real Paused",
                        type = JobType.Capability,
                        pluginId = "test-plugin",
                        capabilityName = "cap"
                    )
                )
                realJobManager.pauseJob("real-paused")
                realJobManager.flushJobs()
                val jobsFile = File(realPersistence.getJobsDir(), "jobs.json")
                assertTrue(jobsFile.isFile, "jobs.json must be created immediately by flushJobs()")
                val persisted = PERSISTENCE_JSON.decodeFromString<List<BackgroundJob>>(
                    jobsFile.readText(Charsets.UTF_8)
                )
                assertTrue(persisted.any { it.id == "real-paused" })
                val leftoverTmps = jobsFile.parentFile.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
                assertTrue(leftoverTmps.isEmpty(), "Expected no leftover .tmp files in jobs dir, found: $leftoverTmps")
            } finally {
                realDir.deleteRecursively()
            }
        } finally {
            realScope.cancel()
            tempDir.deleteRecursively()
        }
    }

    private companion object {
        val PERSISTENCE_JSON = Json { ignoreUnknownKeys = true }
    }
}
