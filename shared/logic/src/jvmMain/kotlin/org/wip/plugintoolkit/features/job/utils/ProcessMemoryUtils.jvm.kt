package org.wip.plugintoolkit.features.job.utils

import com.sun.jna.Native
import com.sun.jna.Structure
import com.sun.jna.platform.win32.BaseTSD
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.win32.StdCallLibrary
import org.wip.plugintoolkit.core.utils.FileUtils
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.streams.toList

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual object ProcessMemoryUtils {
    private const val MAC_PS_TIMEOUT_MS = 2_000L
    private const val FORCED_TERMINATION_WAIT_MS = 200L
    private const val OUTPUT_READER_JOIN_TIMEOUT_MS = 200L
    private const val MAX_PROCESS_OUTPUT_BYTES = 1_048_576
    private const val PROCESS_READ_BUFFER_SIZE = 4_096

    actual fun getProcessMemoryBytes(pid: Long): Long {
        if (pid <= 0L) return 0L
        return when {
            FileUtils.isWindows -> getWindowsProcessMemory(pid)
            FileUtils.isLinux -> getLinuxProcessMemory(pid)
            FileUtils.isMac -> getMacProcessMemory(pid)
            else -> getLinuxProcessMemory(pid)
        }
    }

    actual fun getDescendantPids(): List<Long> {
        return try {
            ProcessHandle.current().descendants()
                .filter { it.isAlive }
                .map { it.pid() }
                .toList()
        } catch (e: Throwable) {
            emptyList()
        }
    }

    actual fun getAllDescendantsMemoryBytes(): Long {
        val pids = getDescendantPids()
        if (pids.isEmpty()) return 0L
        return pids.sumOf { getProcessMemoryBytes(it) }
    }

    actual fun isProcessAlive(pid: Long): Boolean {
        if (pid <= 0L) return false
        return try {
            ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        } catch (e: Throwable) {
            false
        }
    }

    actual fun getTotalTrackedMemoryBytes(extraPids: Collection<Long>): Long {
        val allPids = (getDescendantPids() + extraPids.filter { it > 0L }).distinct()
        if (allPids.isEmpty()) return 0L
        return allPids.sumOf { getProcessMemoryBytes(it) }
    }

    private fun getWindowsProcessMemory(pid: Long): Long {
        val processQueryInformation = 0x0400
        val processVmRead = 0x0010
        val handle = Kernel32.INSTANCE.OpenProcess(
            processQueryInformation or processVmRead,
            false,
            pid.toInt()
        ) ?: return 0L
        return try {
            val counters = WindowsPsapi.PROCESS_MEMORY_COUNTERS()
            if (WindowsPsapi.INSTANCE.GetProcessMemoryInfo(handle, counters, counters.size())) {
                counters.WorkingSetSize.toLong()
            } else {
                0L
            }
        } catch (e: Throwable) {
            0L
        } finally {
            Kernel32.INSTANCE.CloseHandle(handle)
        }
    }

    private fun getLinuxProcessMemory(pid: Long): Long {
        return try {
            val statusFile = File("/proc/$pid/status")
            if (!statusFile.exists()) return 0L
            val lines = statusFile.readLines()
            val vmRssLine = lines.firstOrNull { it.startsWith("VmRSS:") } ?: return 0L
            val parts = vmRssLine.substringAfter(":").trim().split("\\s+".toRegex())
            val kb = parts.firstOrNull()?.toLongOrNull() ?: 0L
            kb * 1024L
        } catch (e: Throwable) {
            0L
        }
    }

    private fun getMacProcessMemory(pid: Long): Long {
        val output = executeBoundedProcess(listOf("ps", "-o", "rss=", "-p", pid.toString()), MAC_PS_TIMEOUT_MS)
            ?: return 0L
        val kb = output.toLongOrNull() ?: 0L
        return kb * 1024L
    }

    /**
     * Executes a short-lived command with a bounded wait timeout while draining stdout/stderr
     * concurrently so large output cannot fill the OS pipe buffer and deadlock, forcibly terminating
     * the subprocess if it does not finish within [timeoutMs].
     */
    internal fun executeBoundedProcess(command: List<String>, timeoutMs: Long = MAC_PS_TIMEOUT_MS): String? {
        var proc: Process? = null
        var readerThread: Thread? = null
        return try {
            proc = ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
            val startedProc = proc
            val outputFuture = CompletableFuture<String>()
            readerThread = Thread.startVirtualThread {
                try {
                    startedProc.inputStream.use { input ->
                        val buffer = ByteArray(PROCESS_READ_BUFFER_SIZE)
                        val out = ByteArrayOutputStream()
                        var total = 0
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            val remaining = MAX_PROCESS_OUTPUT_BYTES - total
                            if (remaining > 0) {
                                val toWrite = minOf(read, remaining)
                                out.write(buffer, 0, toWrite)
                                total += toWrite
                            }
                        }
                        outputFuture.complete(out.toString(Charsets.UTF_8))
                    }
                } catch (t: Throwable) {
                    outputFuture.completeExceptionally(t)
                }
            }
            val finished = startedProc.waitFor(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            if (!finished) {
                startedProc.destroyForcibly()
                runCatching { startedProc.inputStream.close() }
                startedProc.waitFor(FORCED_TERMINATION_WAIT_MS, TimeUnit.MILLISECONDS)
                return null
            }
            if (startedProc.exitValue() != 0) {
                return null
            }
            outputFuture.get(OUTPUT_READER_JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS).trim()
        } catch (_: Throwable) {
            proc?.destroyForcibly()
            null
        } finally {
            proc?.let { p ->
                runCatching { p.inputStream.close() }
                runCatching { p.outputStream.close() }
                runCatching { p.errorStream.close() }
                if (p.isAlive) {
                    p.destroyForcibly()
                }
            }
            readerThread?.let { t ->
                if (t.isAlive) {
                    t.interrupt()
                }
            }
        }
    }

    private interface WindowsPsapi : StdCallLibrary {
        @Structure.FieldOrder(
            "cb", "PageFaultCount", "PeakWorkingSetSize", "WorkingSetSize",
            "QuotaPeakPagedPoolUsage", "QuotaPagedPoolUsage",
            "QuotaPeakNonPagedPoolUsage", "QuotaNonPagedPoolUsage",
            "PagefileUsage", "PeakPagefileUsage"
        )
        class PROCESS_MEMORY_COUNTERS : Structure() {
            @JvmField var cb: Int = 0
            @JvmField var PageFaultCount: Int = 0
            @JvmField var PeakWorkingSetSize: BaseTSD.SIZE_T = BaseTSD.SIZE_T()
            @JvmField var WorkingSetSize: BaseTSD.SIZE_T = BaseTSD.SIZE_T()
            @JvmField var QuotaPeakPagedPoolUsage: BaseTSD.SIZE_T = BaseTSD.SIZE_T()
            @JvmField var QuotaPagedPoolUsage: BaseTSD.SIZE_T = BaseTSD.SIZE_T()
            @JvmField var QuotaPeakNonPagedPoolUsage: BaseTSD.SIZE_T = BaseTSD.SIZE_T()
            @JvmField var QuotaNonPagedPoolUsage: BaseTSD.SIZE_T = BaseTSD.SIZE_T()
            @JvmField var PagefileUsage: BaseTSD.SIZE_T = BaseTSD.SIZE_T()
            @JvmField var PeakPagefileUsage: BaseTSD.SIZE_T = BaseTSD.SIZE_T()

            init {
                cb = size()
            }
        }

        fun GetProcessMemoryInfo(
            hProcess: WinNT.HANDLE,
            ppsmemCounters: PROCESS_MEMORY_COUNTERS,
            cb: Int
        ): Boolean

        companion object {
            val INSTANCE: WindowsPsapi by lazy {
                Native.load("psapi", WindowsPsapi::class.java)
            }
        }
    }
}
