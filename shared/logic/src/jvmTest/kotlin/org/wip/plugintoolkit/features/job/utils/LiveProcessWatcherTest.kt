package org.wip.plugintoolkit.features.job.utils

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveProcessWatcherTest {

    @AfterTest
    fun tearDown() {
        runCatching { unmockkObject(ProcessMemoryUtils) }
    }

    @Test
    fun testPeakMemoryMonotonicallyTracksMaxAcrossConcurrentReaders() = runTest {
        mockkObject(ProcessMemoryUtils)
        val counter = AtomicLong(0L)
        val maxExpected = 500L * 1024L

        every { ProcessMemoryUtils.isProcessAlive(42L) } returns true
        every { ProcessMemoryUtils.getProcessMemoryBytes(42L) } answers {
            val step = counter.incrementAndGet()
            // Oscillating values peaking at step == 250
            if (step == 250L) maxExpected else ((step % 100L) + 1L) * 1024L
        }

        val watcher = LiveProcessWatcher(pid = 42L)
        assertTrue(watcher.isAlive)

        withContext(Dispatchers.Default) {
            (1..8).map {
                async {
                    repeat(60) {
                        watcher.getCurrentMemoryBytes()
                    }
                }
            }.awaitAll()
        }

        assertEquals(maxExpected, watcher.getPeakMemoryBytes())
    }

    @Test
    fun testCloseIsVolatileIdempotentAndStopsReportingMemory() = runTest {
        mockkObject(ProcessMemoryUtils)
        every { ProcessMemoryUtils.isProcessAlive(99L) } returns true
        every { ProcessMemoryUtils.getProcessMemoryBytes(99L) } returns 4096L

        val onCloseCalls = AtomicInteger(0)
        val watcher = LiveProcessWatcher(pid = 99L) {
            onCloseCalls.incrementAndGet()
        }

        assertEquals(4096L, watcher.getCurrentMemoryBytes())
        assertTrue(watcher.isAlive)

        withContext(Dispatchers.Default) {
            (1..16).map {
                async { watcher.close() }
            }.awaitAll()
        }

        assertEquals(1, onCloseCalls.get(), "onClose callback must fire exactly once under concurrent close()")
        assertFalse(watcher.isAlive, "Watcher must report not alive immediately after close()")
        assertEquals(0L, watcher.getCurrentMemoryBytes(), "Closed watcher must report 0 current memory")
        assertEquals(4096L, watcher.getPeakMemoryBytes(), "Peak memory must be retained after close()")
    }
}
