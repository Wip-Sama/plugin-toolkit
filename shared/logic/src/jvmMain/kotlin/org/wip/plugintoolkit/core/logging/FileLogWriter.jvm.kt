package org.wip.plugintoolkit.core.logging

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Severity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.io.asInputStream
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.wip.plugintoolkit.features.settings.model.LoggingSettings
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream

/**
 * Thread-safe, crash-safe, disk-friendly JVM [LogWriter].
 *
 * Key guarantees:
 * - Holds ONE persistent [FileOutputStream] + [BufferedWriter] per active `yyyy_MM_dd.log`,
 *   reopening only on date rollover, size rotation, or I/O error.
 * - Coalesces routine `Verbose`/`Debug`/`Info` flushes to the OS page cache on an idle/age timer
 *   or buffer threshold, while flushing `Warn`/`Error`/`Assert` immediately.
 * - Reserves `fd.sync()` strictly for explicit crash/shutdown flushes (`syncToDisk = true`).
 * - Uses a bounded normal queue that drops only low-severity lines on saturation (emitting a
 *   single coalesced drop notice once space frees up), while guaranteeing `Warn`/`Error`/`Assert`
 *   delivery via an unbounded overflow priority channel.
 * - Performs Windows-safe size rotation (flushing and closing the active stream before rename),
 *   date-rollover cleanup, and total log directory byte-budget eviction without ever deleting
 *   the active `yyyy_MM_dd.log`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FileLogWriter private constructor(
    private val logsDir: Path,
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val compressor: (Path) -> Boolean,
    private val queueCapacity: Int,
    private val flushIntervalMs: Long,
    private val flushThresholdBytes: Long,
    private val maxFileSizeBytesOverride: Long?,
    private val maxTotalLogSizeBytesOverride: Long?,
    private val rotationRetryBackoffMs: Long,
    private val onFlushEnqueued: (() -> Unit)?,
    private val settingsProvider: () -> LoggingSettings
) : LogWriter() {

    constructor(
        logsDir: Path,
        scope: CoroutineScope,
        settingsProvider: () -> LoggingSettings
    ) : this(
        logsDir = logsDir,
        scope = scope,
        clock = Clock.systemDefaultZone(),
        compressor = ::defaultCompressFile,
        queueCapacity = DEFAULT_QUEUE_CAPACITY,
        flushIntervalMs = DEFAULT_FLUSH_INTERVAL_MS,
        flushThresholdBytes = DEFAULT_FLUSH_THRESHOLD_BYTES,
        maxFileSizeBytesOverride = null,
        maxTotalLogSizeBytesOverride = null,
        rotationRetryBackoffMs = DEFAULT_ROTATION_RETRY_BACKOFF_MS,
        onFlushEnqueued = null,
        settingsProvider = settingsProvider
    )

    private class CommandSignal {
        private val deferred = CompletableDeferred<Unit>()
        private val latch = CountDownLatch(1)

        @Volatile
        private var blockingSucceeded: Boolean = false

        fun complete(succeeded: Boolean = true) {
            blockingSucceeded = succeeded
            deferred.complete(Unit)
            latch.countDown()
        }

        fun cancel(cause: CancellationException) {
            blockingSucceeded = false
            deferred.cancel(cause)
            latch.countDown()
        }

        fun finishOnShutdown(flushed: Boolean, cause: CancellationException) {
            blockingSucceeded = flushed
            deferred.cancel(cause)
            latch.countDown()
        }

        suspend fun awaitSuspend() {
            deferred.await()
        }

        fun awaitBlocking(timeoutMs: Long): Boolean {
            val completed = latch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            return completed && blockingSucceeded
        }
    }

    private sealed interface WriterCommand {
        data class Append(
            val dateString: String,
            val payload: String,
            val severity: Severity
        ) : WriterCommand

        data class Cleanup(val signal: CommandSignal? = null) : WriterCommand
        data class Flush(val signal: CommandSignal, val syncToDisk: Boolean = false) : WriterCommand
        data class Close(val signal: CommandSignal, val syncToDisk: Boolean = true) : WriterCommand
        data object IdleFlush : WriterCommand
    }

    private data class ParsedLogFile(
        val file: File,
        val date: LocalDate,
        val rotationIndex: Int?,
        val isGz: Boolean
    )

    private val settings get() = settingsProvider()
    private val effectiveQueueCapacity = queueCapacity.coerceAtLeast(1)
    private val normalChannel = Channel<WriterCommand.Append>(capacity = effectiveQueueCapacity)
    private val priorityChannel = Channel<WriterCommand.Append>(capacity = Channel.UNLIMITED)
    private val controlChannel = Channel<WriterCommand>(capacity = Channel.UNLIMITED)

    private val isAcceptingLogs = AtomicBoolean(true)
    private val shutdownCompleted = AtomicBoolean(false)
    private val syncRequestedForShutdown = AtomicBoolean(false)
    private val shutdownLock = Any()
    private val shutdownCompleteLatch = CountDownLatch(1)
    private val droppedLowSeverityCount = AtomicLong(0L)

    @Volatile
    private var shutdownFlushSucceeded: Boolean = true

    internal val streamOpenCount = AtomicLong(0L)
    internal val flushCount = AtomicLong(0L)
    internal val syncCount = AtomicLong(0L)

    // Persistent writer state owned exclusively by the serialized consumer (or shutdownLock during teardown)
    private var activeDateString: String? = null
    private var activeFile: File? = null
    private var activeFos: FileOutputStream? = null
    private var activeWriter: BufferedWriter? = null
    private var currentFileBytes: Long = 0L
    private var hasUnflushedData: Boolean = false
    private var unflushedBytes: Long = 0L
    private var firstUnflushedNanoTime: Long = 0L
    private var lastCleanupDate: LocalDate = LocalDate.now(clock)
    private var lastRotationDateString: String? = null
    private var lastRotationIndex: Int = 0
    private var rotationRetryAfterNanoTime: Long = 0L
    private val unsyncedFiles = LinkedHashSet<File>()

    init {
        if (!SystemFileSystem.exists(logsDir)) {
            SystemFileSystem.createDirectories(logsDir)
        }
        startWriterConsumer()
        if (isAcceptingLogs.get()) {
            controlChannel.trySend(WriterCommand.Cleanup())
        }
    }

    private fun startWriterConsumer() {
        if (!scope.isActive) {
            finalizeShutdown(syncToDisk = false)
            return
        }
        val consumerJob = scope.launch {
            var closedByCommand = false
            try {
                while (isActive && !closedByCommand) {
                    if (hasUnflushedData) {
                        val elapsedMs = (System.nanoTime() - firstUnflushedNanoTime) / NANOS_PER_MILLI
                        if (elapsedMs >= flushIntervalMs) {
                            emitDroppedNoticeIfNeeded(forceFlush = false)
                            flushActiveWriter(syncToDisk = false)
                        }
                    }

                    val command: WriterCommand? = if (hasUnflushedData) {
                        val elapsedMs = (System.nanoTime() - firstUnflushedNanoTime) / NANOS_PER_MILLI
                        val remainingTimeoutMs = (flushIntervalMs - elapsedMs).coerceAtLeast(1L)
                        select {
                            controlChannel.onReceiveCatching { it.getOrNull() }
                            priorityChannel.onReceiveCatching { it.getOrNull() }
                            normalChannel.onReceiveCatching { it.getOrNull() }
                            onTimeout(remainingTimeoutMs) { WriterCommand.IdleFlush }
                        }
                    } else {
                        select {
                            controlChannel.onReceiveCatching { it.getOrNull() }
                            priorityChannel.onReceiveCatching { it.getOrNull() }
                            normalChannel.onReceiveCatching { it.getOrNull() }
                        }
                    }

                    if (command == null) {
                        break
                    }

                    try {
                        when (command) {
                            is WriterCommand.Append -> processAppendBatch(command)
                            is WriterCommand.IdleFlush -> {
                                emitDroppedNoticeIfNeeded(forceFlush = false)
                                flushActiveWriter(syncToDisk = false)
                            }
                            is WriterCommand.Cleanup -> {
                                try {
                                    performCleanupOldLogs()
                                } finally {
                                    command.signal?.complete()
                                }
                            }
                            is WriterCommand.Flush -> handleFlush(command)
                            is WriterCommand.Close -> {
                                finalizeShutdown(syncToDisk = command.syncToDisk)
                                command.signal.complete()
                                closedByCommand = true
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        System.err.println("FileLogWriter: Unexpected error in writer loop: ${e.message}")
                    }
                }
            } finally {
                finalizeShutdown(syncToDisk = false)
            }
        }
        consumerJob.invokeOnCompletion {
            finalizeShutdown(syncToDisk = false)
        }
    }

    private fun processAppendBatch(first: WriterCommand.Append) {
        var needsImmediateFlush = first.severity.isHighSeverity()
        writeAppendEntry(first, flushImmediatelyIfHighSeverity = false)

        var processed = 1
        var normalQueueDrained = false

        while (processed < MAX_BATCH_SIZE) {
            val nextPriority = priorityChannel.tryReceive().getOrNull()
            if (nextPriority != null) {
                if (nextPriority.severity.isHighSeverity()) {
                    needsImmediateFlush = true
                }
                writeAppendEntry(nextPriority, flushImmediatelyIfHighSeverity = false)
                processed++
                continue
            }

            val nextNormal = normalChannel.tryReceive().getOrNull()
            if (nextNormal != null) {
                if (nextNormal.severity.isHighSeverity()) {
                    needsImmediateFlush = true
                }
                writeAppendEntry(nextNormal, flushImmediatelyIfHighSeverity = false)
                processed++
            } else {
                normalQueueDrained = true
                break
            }
        }

        if (normalQueueDrained || droppedLowSeverityCount.get() >= DROPPED_REPORT_THRESHOLD) {
            emitDroppedNoticeIfNeeded(forceFlush = false)
        }

        if (needsImmediateFlush || unflushedBytes >= flushThresholdBytes) {
            flushActiveWriter(syncToDisk = false)
        }
    }

    private fun handleFlush(command: WriterCommand.Flush) {
        var flushOk = false
        try {
            val priorityCap = if (command.syncToDisk) MAX_SYNC_PRIORITY_FLUSH_DRAIN else MAX_PRIORITY_FLUSH_DRAIN
            var drainedPriority = 0
            while (drainedPriority < priorityCap) {
                val nextPriority = priorityChannel.tryReceive().getOrNull() ?: break
                writeAppendEntry(
                    entry = nextPriority,
                    flushImmediatelyIfHighSeverity = false,
                    syncOnRotate = command.syncToDisk
                )
                drainedPriority++
            }
            var drainedNormal = 0
            while (drainedNormal < effectiveQueueCapacity) {
                val nextNormal = normalChannel.tryReceive().getOrNull() ?: break
                writeAppendEntry(
                    entry = nextNormal,
                    flushImmediatelyIfHighSeverity = false,
                    syncOnRotate = command.syncToDisk
                )
                drainedNormal++
            }
            // Drain any priority entries that arrived while draining normalChannel
            while (drainedPriority < priorityCap) {
                val nextPriority = priorityChannel.tryReceive().getOrNull() ?: break
                writeAppendEntry(
                    entry = nextPriority,
                    flushImmediatelyIfHighSeverity = false,
                    syncOnRotate = command.syncToDisk
                )
                drainedPriority++
            }
            emitDroppedNoticeIfNeeded(forceFlush = false, syncOnRotate = command.syncToDisk)
            flushOk = flushActiveWriter(syncToDisk = command.syncToDisk)
        } finally {
            command.signal.complete(succeeded = flushOk)
        }
    }

    private fun finalizeShutdown(syncToDisk: Boolean) {
        synchronized(shutdownLock) {
            if (!shutdownCompleted.compareAndSet(false, true)) {
                return
            }
            var finalSync = syncToDisk || syncRequestedForShutdown.get()
            val pendingCloses = mutableListOf<CommandSignal>()
            val pendingFlushes = mutableListOf<CommandSignal>()
            val pendingCleanups = mutableListOf<CommandSignal>()
            var flushOk = false
            try {
                isAcceptingLogs.set(false)
                normalChannel.close()
                priorityChannel.close()
                controlChannel.close()

                // Inspect pending control commands first so syncToDisk requests from Close/Flush
                // are honored even if the final drained appends trigger size rotation.
                while (true) {
                    val remaining = controlChannel.tryReceive().getOrNull() ?: break
                    when (remaining) {
                        is WriterCommand.Close -> {
                            if (remaining.syncToDisk) {
                                finalSync = true
                            }
                            pendingCloses.add(remaining.signal)
                        }
                        is WriterCommand.Flush -> {
                            if (remaining.syncToDisk) {
                                finalSync = true
                            }
                            pendingFlushes.add(remaining.signal)
                        }
                        is WriterCommand.Cleanup -> {
                            remaining.signal?.let { pendingCleanups.add(it) }
                        }
                        is WriterCommand.Append, WriterCommand.IdleFlush -> Unit
                    }
                }

                // Drain every remaining queued Append command so logs are not discarded on shutdown/cancel.
                while (true) {
                    val nextPriority = priorityChannel.tryReceive().getOrNull() ?: break
                    writeAppendEntry(
                        entry = nextPriority,
                        flushImmediatelyIfHighSeverity = false,
                        syncOnRotate = finalSync || syncRequestedForShutdown.get()
                    )
                }
                while (true) {
                    val nextNormal = normalChannel.tryReceive().getOrNull() ?: break
                    writeAppendEntry(
                        entry = nextNormal,
                        flushImmediatelyIfHighSeverity = false,
                        syncOnRotate = finalSync || syncRequestedForShutdown.get()
                    )
                }

                val shouldSync = finalSync || syncRequestedForShutdown.get()
                emitDroppedNoticeIfNeeded(forceFlush = false, syncOnRotate = shouldSync)

                flushOk = flushActiveWriter(syncToDisk = shouldSync || syncRequestedForShutdown.get())
                closeActiveWriter()
            } finally {
                shutdownFlushSucceeded = flushOk
                val stopCause = CancellationException("FileLogWriter stopped")
                pendingCloses.forEach { it.complete(succeeded = flushOk) }
                pendingFlushes.forEach { it.finishOnShutdown(flushed = flushOk, cause = stopCause) }
                pendingCleanups.forEach { it.cancel(stopCause) }
                shutdownCompleteLatch.countDown()
            }
        }
    }

    private fun writeAppendEntry(
        entry: WriterCommand.Append,
        flushImmediatelyIfHighSeverity: Boolean,
        reopenOnRotate: Boolean = true,
        syncOnRotate: Boolean = false
    ) {
        val today = LocalDate.now(clock)
        if (activeDateString != null && activeDateString != entry.dateString) {
            emitDroppedNoticeIfNeeded(
                forceFlush = false,
                reopenOnRotate = false,
                syncOnRotate = syncOnRotate
            )
            flushActiveWriter(syncToDisk = syncOnRotate)
            closeActiveWriter()
            performCleanupOldLogs()
        } else if (today != lastCleanupDate) {
            performCleanupOldLogs()
        }

        if (activeWriter == null || activeDateString != entry.dateString) {
            if (openActiveWriter(entry.dateString) == null) return
        }

        val bytes = utf8ByteLength(entry.payload)
        if (!writePayloadWithRetry(entry.dateString, entry.payload)) return

        currentFileBytes += bytes
        if (!hasUnflushedData) {
            hasUnflushedData = true
            firstUnflushedNanoTime = System.nanoTime()
        }
        unflushedBytes += bytes

        val maxFileSizeBytes = effectiveMaxFileSizeBytes()
        if (currentFileBytes >= maxFileSizeBytes && canAttemptRotation()) {
            rotateActiveLog(
                dateString = entry.dateString,
                reopenAfterRotation = reopenOnRotate,
                syncBeforeRotate = syncOnRotate
            )
        } else if (
            (flushImmediatelyIfHighSeverity && entry.severity.isHighSeverity()) ||
            unflushedBytes >= flushThresholdBytes
        ) {
            flushActiveWriter(syncToDisk = false)
        }
    }

    private fun emitDroppedNoticeIfNeeded(
        forceFlush: Boolean,
        reopenOnRotate: Boolean = true,
        syncOnRotate: Boolean = false
    ) {
        val dropped = droppedLowSeverityCount.getAndSet(0L)
        if (dropped <= 0L) return

        val now = ZonedDateTime.now(clock)
        val dateString = activeDateString ?: now.format(DATE_FORMATTER)
        val timestamp = now.format(TIME_FORMATTER)
        val noticePayload = "[$timestamp] W/FileLogWriter: [Dropped $dropped low-severity log lines]${System.lineSeparator()}"

        if (activeWriter == null || activeDateString != dateString) {
            if (openActiveWriter(dateString) == null) return
        }
        if (!writePayloadWithRetry(dateString, noticePayload)) return

        val bytes = utf8ByteLength(noticePayload)
        currentFileBytes += bytes
        if (!hasUnflushedData) {
            hasUnflushedData = true
            firstUnflushedNanoTime = System.nanoTime()
        }
        unflushedBytes += bytes

        if (currentFileBytes >= effectiveMaxFileSizeBytes() && canAttemptRotation()) {
            rotateActiveLog(
                dateString = dateString,
                reopenAfterRotation = reopenOnRotate,
                syncBeforeRotate = syncOnRotate
            )
        } else if (forceFlush || unflushedBytes >= flushThresholdBytes) {
            flushActiveWriter(syncToDisk = false)
        }
    }

    private fun canAttemptRotation(): Boolean =
        rotationRetryAfterNanoTime == 0L || System.nanoTime() >= rotationRetryAfterNanoTime

    private fun openActiveWriter(dateString: String): BufferedWriter? {
        closeActiveWriter()
        var fos: FileOutputStream? = null
        return try {
            val dir = File(logsDir.toString())
            if (!dir.exists()) {
                dir.mkdirs()
            }
            val targetFile = File(dir, "$dateString.log")
            fos = FileOutputStream(targetFile, true)
            val writer = BufferedWriter(OutputStreamWriter(fos, StandardCharsets.UTF_8), WRITER_BUFFER_SIZE)
            activeDateString = dateString
            activeFile = targetFile
            activeFos = fos
            activeWriter = writer
            currentFileBytes = targetFile.length()
            hasUnflushedData = false
            unflushedBytes = 0L
            streamOpenCount.incrementAndGet()
            writer
        } catch (e: IOException) {
            runCatching { fos?.close() }
            System.err.println("FileLogWriter: Failed to open log file '$dateString.log': ${e.message}")
            closeActiveWriter()
            null
        }
    }

    private fun writePayloadWithRetry(dateString: String, payload: String): Boolean {
        for (attempt in 0..1) {
            val writer = activeWriter ?: openActiveWriter(dateString) ?: return false
            try {
                writer.write(payload)
                activeFile?.let { unsyncedFiles.add(it) }
                return true
            } catch (e: IOException) {
                System.err.println(
                    "FileLogWriter: Failed to write to log file '$dateString.log' (attempt ${attempt + 1}): ${e.message}"
                )
                closeActiveWriter()
            }
        }
        return false
    }

    private fun flushActiveWriter(syncToDisk: Boolean): Boolean {
        val writer = activeWriter
        var activeOk = true
        if (writer != null) {
            activeOk = try {
                if (hasUnflushedData || syncToDisk) {
                    writer.flush()
                    flushCount.incrementAndGet()
                    hasUnflushedData = false
                    unflushedBytes = 0L
                }
                if (syncToDisk) {
                    activeFos?.fd?.sync()
                    syncCount.incrementAndGet()
                    activeFile?.let { unsyncedFiles.remove(it) }
                }
                true
            } catch (e: IOException) {
                System.err.println("FileLogWriter: Failed to flush log file '${activeFile?.name}': ${e.message}")
                closeActiveWriter()
                false
            }
        }
        val remainingSynced = if (syncToDisk && unsyncedFiles.isNotEmpty()) {
            syncRemainingUnsyncedFiles()
        } else {
            true
        }
        return activeOk && remainingSynced
    }

    private fun syncRemainingUnsyncedFiles(): Boolean {
        var allSynced = true
        val snapshot = unsyncedFiles.toList()
        for (file in snapshot) {
            if (!file.isFile) {
                unsyncedFiles.remove(file)
                continue
            }
            try {
                FileChannel.open(file.toPath(), StandardOpenOption.WRITE).use { channel ->
                    channel.force(true)
                }
                syncCount.incrementAndGet()
                unsyncedFiles.remove(file)
            } catch (e: IOException) {
                System.err.println("FileLogWriter: Failed to fsync log file '${file.name}': ${e.message}")
                allSynced = false
            }
        }
        return allSynced
    }

    private fun ensurePostShutdownSync(): Boolean =
        synchronized(shutdownLock) {
            syncRemainingUnsyncedFiles()
        }

    private fun closeActiveWriter() {
        try {
            runCatching { activeWriter?.close() }
            runCatching { activeFos?.close() }
        } finally {
            activeWriter = null
            activeFos = null
            activeFile = null
            activeDateString = null
            currentFileBytes = 0L
            hasUnflushedData = false
            unflushedBytes = 0L
        }
    }

    private fun rotateActiveLog(
        dateString: String,
        reopenAfterRotation: Boolean = true,
        syncBeforeRotate: Boolean = false
    ) {
        // Mandatory on Windows: flush and close the active FileOutputStream BEFORE renaming.
        flushActiveWriter(syncToDisk = syncBeforeRotate)
        closeActiveWriter()

        val dir = File(logsDir.toString())
        val sourceFile = File(dir, "$dateString.log")
        val currentSettings = settings
        if (sourceFile.isFile) {
            val nextIndex = nextRotationIndexForDate(dir, dateString)
            val rotatedFile = File(dir, "$dateString.$nextIndex.log")
            val moved = try {
                moveFileSafely(sourceFile, rotatedFile)
                true
            } catch (e: IOException) {
                rotationRetryAfterNanoTime = System.nanoTime() + rotationRetryBackoffMs * NANOS_PER_MILLI
                System.err.println(
                    "FileLogWriter: Failed to rotate '${sourceFile.name}' -> '${rotatedFile.name}': ${e.message}"
                )
                false
            }

            if (moved) {
                val wasUnsynced = unsyncedFiles.remove(sourceFile)
                lastRotationDateString = dateString
                lastRotationIndex = nextIndex
                rotationRetryAfterNanoTime = 0L
                if (currentSettings.compressOldLogs) {
                    val rotatedPath = Path(rotatedFile.absolutePath)
                    if (compressFile(rotatedPath)) {
                        runCatching { rotatedFile.delete() }
                        if (wasUnsynced) {
                            unsyncedFiles.add(File("${rotatedFile.absolutePath}.gz"))
                        }
                        enforceCompressedLogRetention(dir, currentSettings)
                    } else {
                        if (wasUnsynced) {
                            unsyncedFiles.add(rotatedFile)
                        }
                        System.err.println(
                            "FileLogWriter: Retaining uncompressed rotated log '${rotatedFile.name}' because compression failed"
                        )
                    }
                } else if (wasUnsynced) {
                    unsyncedFiles.add(rotatedFile)
                }
            }
        }

        enforceMaxTotalLogSize(protectedActiveFileName = "$dateString.log")
        if (reopenAfterRotation) {
            openActiveWriter(dateString)
        }
    }

    private fun nextRotationIndexForDate(dir: File, dateString: String): Int {
        val targetDate = try {
            LocalDate.parse(dateString, DATE_FORMATTER)
        } catch (_: Exception) {
            null
        }
        val maxExistingIndex = if (targetDate != null) {
            listParsedLogFiles(dir)
                .asSequence()
                .filter { it.date == targetDate && it.rotationIndex != null }
                .mapNotNull { it.rotationIndex }
                .maxOrNull() ?: 0
        } else {
            0
        }
        val rememberedIndex = if (lastRotationDateString == dateString) lastRotationIndex else 0
        var candidate = maxOf(maxExistingIndex, rememberedIndex) + 1
        while (
            File(dir, "$dateString.$candidate.log").exists() ||
            File(dir, "$dateString.$candidate.log.gz").exists()
        ) {
            candidate++
        }
        return candidate
    }

    override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
        if (!isAcceptingLogs.get()) return

        val now = ZonedDateTime.now(clock)
        val timestamp = now.format(TIME_FORMATTER)
        val dateString = now.format(DATE_FORMATTER)

        val severityChar = when (severity) {
            Severity.Verbose -> "V"
            Severity.Debug -> "D"
            Severity.Info -> "I"
            Severity.Warn -> "W"
            Severity.Error -> "E"
            Severity.Assert -> "A"
        }

        val payload = buildString {
            append('[')
            append(timestamp)
            append("] ")
            append(severityChar)
            append('/')
            append(tag)
            append(": ")
            append(message)
            append(System.lineSeparator())
            if (throwable != null) {
                val sw = StringWriter()
                PrintWriter(sw).use { pw -> throwable.printStackTrace(pw) }
                append(sw.toString())
            }
        }

        val command = WriterCommand.Append(dateString, payload, severity)
        val normalResult = normalChannel.trySend(command)
        if (normalResult.isSuccess || normalResult.isClosed) {
            return
        }

        // Queue saturated: never drop Warn/Error/Assert; drop only Verbose/Debug/Info.
        if (severity.isHighSeverity()) {
            priorityChannel.trySend(command)
        } else {
            droppedLowSeverityCount.incrementAndGet()
        }
    }

    /**
     * Suspends until all log writes and cleanups enqueued prior to this call have been flushed to the OS page cache.
     */
    suspend fun flush() {
        val signal = CommandSignal()
        if (controlChannel.trySend(WriterCommand.Flush(signal, syncToDisk = false)).isSuccess) {
            onFlushEnqueued?.invoke()
            signal.awaitSuspend()
        }
    }

    /**
     * Blocks the calling thread up to [timeoutMs] until queued logs are flushed to the OS page cache,
     * and optionally forced to physical disk via `fd.sync()` when [syncToDisk] is `true`.
     *
     * Intended for JVM shutdown hooks and uncaught exception handlers where suspending is not possible.
     */
    fun flushBlocking(timeoutMs: Long = DEFAULT_BLOCKING_TIMEOUT_MS, syncToDisk: Boolean = false): Boolean {
        val clampedTimeout = timeoutMs.coerceAtLeast(0L)
        if (!shutdownCompleted.get()) {
            val signal = CommandSignal()
            if (controlChannel.trySend(WriterCommand.Flush(signal, syncToDisk = syncToDisk)).isSuccess) {
                onFlushEnqueued?.invoke()
                return signal.awaitBlocking(clampedTimeout)
            }
        }
        if (syncToDisk) {
            syncRequestedForShutdown.set(true)
        }
        val completed = shutdownCompleteLatch.await(clampedTimeout, TimeUnit.MILLISECONDS)
        if (!completed) return false
        val postSyncOk = if (syncToDisk) ensurePostShutdownSync() else true
        return shutdownFlushSucceeded && postSyncOk
    }

    /**
     * Stops accepting new logs, drains all queued log lines, flushes (and optionally fsyncs),
     * and closes the persistent log file stream. Blocks up to [timeoutMs].
     */
    fun closeBlocking(timeoutMs: Long = DEFAULT_BLOCKING_TIMEOUT_MS, syncToDisk: Boolean = true) {
        val clampedTimeout = timeoutMs.coerceAtLeast(0L)
        isAcceptingLogs.set(false)
        if (syncToDisk) {
            syncRequestedForShutdown.set(true)
        }
        if (shutdownCompleteLatch.count > 0L) {
            val signal = CommandSignal()
            controlChannel.trySend(WriterCommand.Close(signal, syncToDisk = syncToDisk))
            val completed = shutdownCompleteLatch.await(clampedTimeout, TimeUnit.MILLISECONDS)
            if (completed && syncToDisk) {
                ensurePostShutdownSync()
            }
        } else if (syncToDisk) {
            ensurePostShutdownSync()
        }
    }

    internal suspend fun cleanupOldLogsNow() {
        val signal = CommandSignal()
        if (controlChannel.trySend(WriterCommand.Cleanup(signal)).isSuccess) {
            signal.awaitSuspend()
        }
    }

    private fun performCleanupOldLogs() {
        try {
            val dir = File(logsDir.toString())
            if (!dir.isDirectory) return

            val today = LocalDate.now(clock)
            val todayStr = today.format(DATE_FORMATTER)
            val protectedActiveFileName = activeFile?.name ?: "$todayStr.log"
            val currentSettings = settings

            val parsedFiles = listParsedLogFiles(dir)

            // 1. Age-based compression and deletion of .log files (including rotated logs from old days)
            parsedFiles
                .filter { !it.isGz }
                .forEach { entry ->
                    if (entry.file.name == protectedActiveFileName) return@forEach
                    val daysOld = ChronoUnit.DAYS.between(entry.date, today)
                    if (daysOld >= currentSettings.logsToKeep) {
                        val filePath = Path(entry.file.absolutePath)
                        try {
                            if (currentSettings.compressOldLogs) {
                                if (compressFile(filePath)) {
                                    entry.file.delete()
                                    unsyncedFiles.remove(entry.file)
                                } else {
                                    System.err.println(
                                        "FileLogWriter: Retaining uncompressed log '${entry.file.name}' because compression failed"
                                    )
                                }
                            } else {
                                entry.file.delete()
                                unsyncedFiles.remove(entry.file)
                            }
                        } catch (e: Exception) {
                            System.err.println("FileLogWriter: Failed to rotate log '${entry.file.name}': ${e.message}")
                        }
                    }
                }

            // 2. Count-based retention of .gz archives (newest first)
            enforceCompressedLogRetention(dir, currentSettings)

            // 3. Enforce total log directory size budget across all .gz and .log files
            enforceMaxTotalLogSize(protectedActiveFileName)
            lastCleanupDate = today
        } catch (e: Exception) {
            System.err.println("FileLogWriter: Failed to cleanup old logs: ${e.message}")
        }
    }

    private fun enforceCompressedLogRetention(dir: File, currentSettings: LoggingSettings) {
        val updatedGzFiles = listParsedLogFiles(dir)
            .filter { it.isGz }
            .sortedWith(NEWEST_FIRST_COMPARATOR)
        val maxCompressedToKeep = currentSettings.compressedLogsToKeep.coerceAtLeast(0)
        if (updatedGzFiles.size > maxCompressedToKeep) {
            updatedGzFiles.drop(maxCompressedToKeep).forEach { gzEntry ->
                try {
                    gzEntry.file.delete()
                    unsyncedFiles.remove(gzEntry.file)
                } catch (e: Exception) {
                    System.err.println(
                        "FileLogWriter: Failed to delete old archive '${gzEntry.file.name}': ${e.message}"
                    )
                }
            }
        }
    }

    private fun enforceMaxTotalLogSize(protectedActiveFileName: String) {
        val dir = File(logsDir.toString())
        if (!dir.isDirectory) return

        val maxTotalBytes = effectiveMaxTotalLogSizeBytes()
        val parsedFiles = listParsedLogFiles(dir)
        if (parsedFiles.isEmpty()) return

        var totalBytes = parsedFiles.sumOf { entry ->
            if (entry.file.name == protectedActiveFileName) {
                maxOf(entry.file.length(), currentFileBytes)
            } else {
                entry.file.length()
            }
        }
        if (totalBytes <= maxTotalBytes) return

        // Evict oldest .gz files first, then oldest rotated .log files, then oldest older-day .log files.
        // NEVER delete the active yyyy_MM_dd.log.
        val evictionCandidates = parsedFiles
            .filter { it.file.name != protectedActiveFileName }
            .sortedWith(EVICTION_ORDER_COMPARATOR)

        for (candidate in evictionCandidates) {
            if (totalBytes <= maxTotalBytes) break
            val fileSize = candidate.file.length()
            val deleted = try {
                candidate.file.delete() || !candidate.file.exists()
            } catch (e: Exception) {
                System.err.println(
                    "FileLogWriter: Failed to evict log '${candidate.file.name}' under size budget: ${e.message}"
                )
                false
            }
            if (deleted) {
                unsyncedFiles.remove(candidate.file)
                totalBytes = (totalBytes - fileSize).coerceAtLeast(0L)
            }
        }
    }

    private fun listParsedLogFiles(dir: File): List<ParsedLogFile> {
        val rawFiles = dir.listFiles() ?: return emptyList()
        return rawFiles.mapNotNull { file ->
            if (!file.isFile) return@mapNotNull null
            parseLogFile(file)
        }
    }

    private fun parseLogFile(file: File): ParsedLogFile? {
        val match = LOG_FILE_NAME_REGEX.matchEntire(file.name) ?: return null
        val date = try {
            LocalDate.parse(match.groupValues[1], DATE_FORMATTER)
        } catch (_: Exception) {
            return null
        }
        val rotationGroup = match.groupValues[2]
        val rotationIndex = if (rotationGroup.isEmpty()) {
            null
        } else {
            rotationGroup.toIntOrNull() ?: return null
        }
        val isGz = match.groupValues[3].isNotEmpty()
        return ParsedLogFile(
            file = file,
            date = date,
            rotationIndex = rotationIndex,
            isGz = isGz
        )
    }

    private fun effectiveMaxFileSizeBytes(): Long =
        maxFileSizeBytesOverride
            ?: (settings.maxLogFileSizeMb.coerceAtLeast(1).toLong() * BYTES_PER_MB)

    private fun effectiveMaxTotalLogSizeBytes(): Long =
        maxTotalLogSizeBytesOverride
            ?: (settings.maxTotalLogSizeMb.coerceAtLeast(1).toLong() * BYTES_PER_MB)

    internal fun compressFile(file: Path): Boolean = compressor(file)

    companion object {
        private const val BYTES_PER_MB: Long = 1024L * 1024L
        private const val NANOS_PER_MILLI: Long = 1_000_000L
        private const val WRITER_BUFFER_SIZE: Int = 16 * 1024
        private const val DEFAULT_QUEUE_CAPACITY: Int = 4_096
        private const val DEFAULT_FLUSH_INTERVAL_MS: Long = 1_000L
        private const val DEFAULT_FLUSH_THRESHOLD_BYTES: Long = 16L * 1024L
        private const val DEFAULT_BLOCKING_TIMEOUT_MS: Long = 2_000L
        private const val DEFAULT_ROTATION_RETRY_BACKOFF_MS: Long = 5_000L
        private const val MAX_BATCH_SIZE: Int = 64
        private const val MAX_PRIORITY_FLUSH_DRAIN: Int = 16_384
        private const val MAX_SYNC_PRIORITY_FLUSH_DRAIN: Int = 65_536
        private const val DROPPED_REPORT_THRESHOLD: Long = 10_000L

        private val TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT)
        private val DATE_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy_MM_dd", Locale.ROOT)
        private val LOG_FILE_NAME_REGEX: Regex =
            Regex("""^(\d{4}_\d{2}_\d{2})(?:\.(\d+))?\.log(\.gz)?$""")

        private val NEWEST_FIRST_COMPARATOR: Comparator<ParsedLogFile> =
            compareByDescending<ParsedLogFile> { it.date }
                .thenByDescending { it.rotationIndex == null }
                .thenByDescending { it.rotationIndex ?: Int.MAX_VALUE }
                .thenBy { it.isGz }

        private val EVICTION_ORDER_COMPARATOR: Comparator<ParsedLogFile> =
            compareBy<ParsedLogFile> { entry ->
                when {
                    entry.isGz -> 0
                    entry.rotationIndex != null -> 1
                    else -> 2
                }
            }
                .thenBy { it.date }
                .thenBy { it.rotationIndex ?: Int.MAX_VALUE }

        private fun Severity.isHighSeverity(): Boolean =
            this == Severity.Warn || this == Severity.Error || this == Severity.Assert

        private fun moveFileSafely(source: File, target: File) {
            try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        }

        internal fun utf8ByteLength(text: String): Long {
            var bytes = 0L
            var i = 0
            val len = text.length
            while (i < len) {
                val ch = text[i]
                when {
                    ch.code < 0x80 -> {
                        bytes += 1L
                        i += 1
                    }
                    ch.code < 0x800 -> {
                        bytes += 2L
                        i += 1
                    }
                    Character.isHighSurrogate(ch) && i + 1 < len && Character.isLowSurrogate(text[i + 1]) -> {
                        bytes += 4L
                        i += 2
                    }
                    else -> {
                        bytes += 3L
                        i += 1
                    }
                }
            }
            return bytes
        }

        internal fun defaultCompressFile(file: Path): Boolean {
            val targetGz = File("${file}.gz")
            val tempGz = File("${file}.gz.tmp")
            return try {
                SystemFileSystem.source(file).buffered().asInputStream().use { input ->
                    GZIPOutputStream(tempGz.outputStream().buffered()).use { output ->
                        input.copyTo(output)
                        output.finish()
                    }
                }
                if (!tempGz.isFile || tempGz.length() <= 0L) {
                    tempGz.delete()
                    return false
                }
                moveFileSafely(tempGz, targetGz)
                true
            } catch (e: Exception) {
                tempGz.delete()
                System.err.println("FileLogWriter: Failed to compress log file ${file.name}: ${e.message}")
                false
            }
        }

        internal fun createForTest(
            logsDir: Path,
            scope: CoroutineScope,
            clock: Clock = Clock.systemDefaultZone(),
            compressor: (Path) -> Boolean = ::defaultCompressFile,
            queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
            flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
            flushThresholdBytes: Long = DEFAULT_FLUSH_THRESHOLD_BYTES,
            maxFileSizeBytesOverride: Long? = null,
            maxTotalLogSizeBytesOverride: Long? = null,
            rotationRetryBackoffMs: Long = DEFAULT_ROTATION_RETRY_BACKOFF_MS,
            onFlushEnqueued: (() -> Unit)? = null,
            settingsProvider: () -> LoggingSettings
        ): FileLogWriter = FileLogWriter(
            logsDir = logsDir,
            scope = scope,
            clock = clock,
            compressor = compressor,
            queueCapacity = queueCapacity,
            flushIntervalMs = flushIntervalMs,
            flushThresholdBytes = flushThresholdBytes,
            maxFileSizeBytesOverride = maxFileSizeBytesOverride,
            maxTotalLogSizeBytesOverride = maxTotalLogSizeBytesOverride,
            rotationRetryBackoffMs = rotationRetryBackoffMs,
            onFlushEnqueued = onFlushEnqueued,
            settingsProvider = settingsProvider
        )
    }
}
