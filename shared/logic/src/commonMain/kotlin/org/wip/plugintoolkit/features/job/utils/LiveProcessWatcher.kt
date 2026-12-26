package org.wip.plugintoolkit.features.job.utils

import org.wip.plugintoolkit.api.ProcessWatcher
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.Volatile
import kotlin.math.max

/**
 * Concrete implementation of [ProcessWatcher] backed by [ProcessMemoryUtils].
 */
class LiveProcessWatcher(
    override val pid: Long,
    private val onClose: (LiveProcessWatcher) -> Unit = {}
) : ProcessWatcher {
    private val peakMemoryBytes = AtomicLong(0L)

    @Volatile
    private var isClosed: Boolean = false
    private val closeTriggered = AtomicBoolean(false)

    override val isAlive: Boolean
        get() = !isClosed && ProcessMemoryUtils.isProcessAlive(pid)

    override fun getCurrentMemoryBytes(): Long {
        if (isClosed) return 0L
        val current = ProcessMemoryUtils.getProcessMemoryBytes(pid)
        if (current > 0L) {
            peakMemoryBytes.accumulateAndGet(current, ::max)
        }
        return current
    }

    override fun getPeakMemoryBytes(): Long {
        getCurrentMemoryBytes()
        return peakMemoryBytes.get()
    }

    override fun close() {
        isClosed = true
        if (closeTriggered.compareAndSet(false, true)) {
            onClose(this)
        }
    }
}
