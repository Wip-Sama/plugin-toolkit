package org.wip.plugintoolkit.features.job.utils

import java.io.File
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProcessMemoryUtilsTest {

    @Test
    fun testCurrentProcessMemoryIsPositive() {
        val currentPid = ProcessHandle.current().pid()
        val memBytes = ProcessMemoryUtils.getProcessMemoryBytes(currentPid)
        assertTrue(memBytes > 0L, "Current process memory should be > 0 bytes, but was $memBytes")
    }

    @Test
    fun testInvalidPidReturnsZero() {
        val memBytes = ProcessMemoryUtils.getProcessMemoryBytes(-1L)
        assertTrue(memBytes == 0L, "Invalid PID memory should be 0")
    }

    @Test
    fun testDescendantPidsCanBeQueried() {
        // Just verify it runs safely without throwing
        val pids = ProcessMemoryUtils.getDescendantPids()
        assertTrue(pids.size >= 0)
        val totalMem = ProcessMemoryUtils.getAllDescendantsMemoryBytes()
        assertTrue(totalMem >= 0L)
    }

    @Test
    fun testExecuteBoundedProcessReturnsOutputAndTerminatesSlowProcess() {
        val javaBin = File(File(System.getProperty("java.home"), "bin"), "java").absolutePath
        val versionOut = ProcessMemoryUtils.executeBoundedProcess(listOf(javaBin, "-version"), timeoutMs = 5_000L)
        assertNotNull(versionOut, "Fast bounded process should return captured output")

        val slowCommand = if (System.getProperty("os.name").lowercase().contains("win")) {
            listOf("powershell", "-NoProfile", "-Command", "Start-Sleep -Seconds 15")
        } else {
            listOf("sleep", "15")
        }
        val startNanos = System.nanoTime()
        val timedOut = ProcessMemoryUtils.executeBoundedProcess(slowCommand, timeoutMs = 150L)
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertNull(timedOut, "Timed-out subprocess must be forcibly killed and return null")
        assertTrue(elapsedMs < 5_000L, "Bounded process wait should not block until child exits (elapsed=${elapsedMs}ms)")
    }

    @Test
    fun testExecuteBoundedProcessDrainsLargeOutputWithoutPipeDeadlock() {
        val largeOutputCommand = if (System.getProperty("os.name").lowercase().contains("win")) {
            listOf("powershell", "-NoProfile", "-Command", "Write-Output ('X' * 32768)")
        } else {
            listOf("sh", "-c", "head -c 32768 /dev/zero | tr '\\0' 'X'")
        }
        val startNanos = System.nanoTime()
        val output = ProcessMemoryUtils.executeBoundedProcess(largeOutputCommand, timeoutMs = 5_000L)
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertNotNull(output, "Large stdout (> OS pipe buffer) must be drained concurrently without deadlocking")
        assertTrue(output.length >= 32_768, "Expected at least 32768 chars, got ${output.length}")
        assertTrue(elapsedMs < 5_000L, "Draining large output should complete quickly (elapsed=${elapsedMs}ms)")
    }
}
