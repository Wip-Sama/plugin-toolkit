package org.wip.plugintoolkit.features.job.logic

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.wip.plugintoolkit.features.job.utils.ProcessMemoryUtils
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class JobResourceSamplerTest {

    private class FakeSettingsPersistence : SettingsPersistence {
        var settings = AppSettings()
        override suspend fun load(): AppSettings = settings
        override suspend fun save(settings: AppSettings) {
            this.settings = settings
        }

        override fun getSettingsDir(): String = "/tmp"
        override fun getJobsDir(): String = "/tmp/jobs"
        override fun openLogFolder() {}
        override fun openLatestLog() {}
    }

    @Test
    fun testJobResourceSamplerLifecycleAndMetrics() = runTest {
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val manager = JobManager(backgroundScope, settingsRepo)

        val sampler = JobResourceSampler(
            jobId = "test-job-123",
            samplingIntervalMs = 100L,
            getActivePids = { emptyList() },
            manager = manager
        )

        // Initial snapshot recorded
        assertTrue(sampler.getSamples().isNotEmpty(), "Sampler should have captured initial baseline sample")
        val initialSample = sampler.getSamples().first()
        assertTrue(initialSample.ramUsageBytes >= 0L)

        // Event-driven node transition snapshots
        val step1Sample = sampler.recordSnapshot(activeCapability = "image_processor", activeNodeId = "101")
        assertEquals("image_processor", step1Sample.activeCapability)
        assertEquals("101", step1Sample.activeNodeId)

        val step2Sample = sampler.recordSnapshot(activeCapability = "ocr_reader", activeNodeId = "102")
        assertEquals("ocr_reader", step2Sample.activeCapability)
        assertEquals("102", step2Sample.activeNodeId)

        // Finish sampler
        val finalMetrics = sampler.finish(activeCapability = "ocr_reader", activeNodeId = "102")
        assertTrue(finalMetrics.peakMemoryBytes >= 0L)
        assertTrue(finalMetrics.timeline.size >= 3, "Timeline should contain all snapshots")

        // Samples recorded in JobManager timeline
        val timelineInManager = manager.getResourceTimeline("test-job-123")
        assertTrue(timelineInManager.isNotEmpty(), "JobManager should have recorded the timeline samples")
    }

    @Test
    fun testRecordLivePeakIsInvokedOutsideSamplerLock() {
        mockkObject(ProcessMemoryUtils)
        try {
            val samplerRef = AtomicReference<JobResourceSampler?>()
            val lockContended = AtomicBoolean(false)
            val probeExecuted = AtomicBoolean(false)

            var callIndex = 0
            every { ProcessMemoryUtils.getTotalTrackedMemoryBytes(any()) } answers {
                callIndex++
                if (callIndex == 1) 1_024L else 128L * 1024L * 1024L
            }

            val mockManager = mockk<JobManager>(relaxed = true)
            every { mockManager.recordLivePeakMemory(any(), any()) } answers {
                val s = samplerRef.get()
                if (s != null) {
                    val latch = CountDownLatch(1)
                    val probe = Thread {
                        // getSamples() acquires synchronized(lock); if recordLivePeakMemory were called
                        // while holding lock, this thread would deadlock until timeout.
                        s.getSamples()
                        probeExecuted.set(true)
                        latch.countDown()
                    }
                    probe.start()
                    if (!latch.await(2, TimeUnit.SECONDS)) {
                        lockContended.set(true)
                        probe.interrupt()
                    }
                }
            }

            val sampler = JobResourceSampler(
                jobId = "lock-check-job",
                samplingIntervalMs = 100L,
                getActivePids = { emptyList() },
                manager = mockManager
            )
            samplerRef.set(sampler)
            sampler.recordSnapshot()

            assertTrue(probeExecuted.get(), "Expected recordLivePeakMemory callback to run probe thread on peak increase")
            assertFalse(lockContended.get(), "recordLivePeakMemory must not be invoked while holding sampler lock")
        } finally {
            unmockkObject(ProcessMemoryUtils)
        }
    }

    @Test
    fun testStartPollsOnIoDispatcherAndCancelsCleanly() = runTest {
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val manager = JobManager(backgroundScope, settingsRepo)
        val sampler = JobResourceSampler(
            jobId = "poll-job",
            samplingIntervalMs = 100L,
            getActivePids = { emptyList() },
            manager = manager
        )
        val initialCount = sampler.getSamples().size

        val job = sampler.start(backgroundScope)
        try {
            withContext(Dispatchers.Default) {
                withTimeout(5_000L) {
                    while (sampler.getSamples().size <= initialCount) {
                        delay(25L)
                    }
                }
            }
        } finally {
            job.cancel()
        }

        assertTrue(sampler.getSamples().size > initialCount, "Periodic sampler should have captured additional samples")
        manager.stopAll()
    }
}
