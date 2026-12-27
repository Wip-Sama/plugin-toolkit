package org.wip.plugintoolkit.core.logging

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Severity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.io.asInputStream
import kotlinx.io.asOutputStream
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.wip.plugintoolkit.features.settings.model.LoggingSettings
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.zip.GZIPOutputStream

/**
 * Thread-safe JVM [LogWriter] that formats timestamps with immutable [DateTimeFormatter] instances,
 * serializes all file appends and rotation operations through a single [Channel] consumer, and
 * retains original `.log` files whenever GZIP compression fails.
 */
class FileLogWriter private constructor(
    private val logsDir: Path,
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val compressor: (Path) -> Boolean,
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
        settingsProvider = settingsProvider
    )

    private sealed interface WriterCommand {
        data class Append(val dateString: String, val payload: String) : WriterCommand
        data class Cleanup(val done: CompletableDeferred<Unit>? = null) : WriterCommand
        data class Flush(val done: CompletableDeferred<Unit>) : WriterCommand
    }

    private val settings get() = settingsProvider()
    private val commandChannel = Channel<WriterCommand>(capacity = Channel.UNLIMITED)

    init {
        if (!SystemFileSystem.exists(logsDir)) {
            SystemFileSystem.createDirectories(logsDir)
        }
        startWriterConsumer()
        commandChannel.trySend(WriterCommand.Cleanup())
    }

    private fun startWriterConsumer() {
        val consumerJob = scope.launch {
            var bufferedNext: WriterCommand? = null
            try {
                while (isActive) {
                    val command = bufferedNext?.also { bufferedNext = null }
                        ?: commandChannel.receiveCatching().getOrNull()
                        ?: break
                    try {
                        when (command) {
                            is WriterCommand.Append -> bufferedNext = writeBatch(command)
                            is WriterCommand.Cleanup -> {
                                try {
                                    performCleanupOldLogs()
                                } finally {
                                    command.done?.complete(Unit)
                                }
                            }
                            is WriterCommand.Flush -> command.done.complete(Unit)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        System.err.println("FileLogWriter: Unexpected error in writer loop: ${e.message}")
                    }
                }
            } finally {
                closeAndDrainChannel(bufferedNext)
            }
        }
        consumerJob.invokeOnCompletion {
            closeAndDrainChannel(null)
        }
    }

    private fun closeAndDrainChannel(bufferedNext: WriterCommand?) {
        commandChannel.close()
        cancelPendingCommand(bufferedNext)
        while (true) {
            val remaining = commandChannel.tryReceive().getOrNull() ?: break
            cancelPendingCommand(remaining)
        }
    }

    private fun cancelPendingCommand(command: WriterCommand?) {
        when (command) {
            is WriterCommand.Flush -> command.done.cancel(CancellationException("FileLogWriter stopped"))
            is WriterCommand.Cleanup -> command.done?.cancel(CancellationException("FileLogWriter stopped"))
            is WriterCommand.Append, null -> Unit
        }
    }

    private fun writeBatch(first: WriterCommand.Append): WriterCommand? {
        val logFile = Path("$logsDir/${first.dateString}.log")
        var nextDeferred: WriterCommand? = null
        val payloads = mutableListOf(first.payload)

        // Opportunistically batch consecutive appends targeting the same daily file
        while (payloads.size < MAX_BATCH_SIZE) {
            val next = commandChannel.tryReceive().getOrNull() ?: break
            if (next is WriterCommand.Append && next.dateString == first.dateString) {
                payloads.add(next.payload)
            } else {
                nextDeferred = next
                break
            }
        }

        try {
            if (!SystemFileSystem.exists(logsDir)) {
                SystemFileSystem.createDirectories(logsDir)
            }
            SystemFileSystem.sink(logFile, append = true).buffered().asOutputStream().use { fos ->
                BufferedWriter(OutputStreamWriter(fos, StandardCharsets.UTF_8)).use { writer ->
                    for (entry in payloads) {
                        writer.write(entry)
                    }
                    writer.flush()
                }
            }
        } catch (e: Exception) {
            System.err.println("FileLogWriter: Failed to write to log file '${logFile.name}': ${e.message}")
        }

        return nextDeferred
    }

    override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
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

        commandChannel.trySend(WriterCommand.Append(dateString, payload))
    }

    /**
     * Suspends until all log writes and cleanups enqueued prior to this call have completed.
     */
    suspend fun flush() {
        val done = CompletableDeferred<Unit>()
        if (commandChannel.trySend(WriterCommand.Flush(done)).isSuccess) {
            done.await()
        }
    }

    internal suspend fun cleanupOldLogsNow() {
        val done = CompletableDeferred<Unit>()
        if (commandChannel.trySend(WriterCommand.Cleanup(done)).isSuccess) {
            done.await()
        }
    }

    private fun performCleanupOldLogs() {
        try {
            if (!SystemFileSystem.exists(logsDir)) return
            val files = SystemFileSystem.list(logsDir).toList()

            val logFiles = files.filter { it.name.endsWith(".log") }.sortedByDescending { it.name }
            val today = LocalDate.now(clock)
            val todayStr = today.format(DATE_FORMATTER)
            val currentSettings = settings

            // 1. Handle compression and deletion of .log files
            logFiles.forEach { file ->
                val fileName = file.name.substringBeforeLast(".")
                if (fileName == todayStr) return@forEach // Don't touch today's log

                val fileDate = try {
                    LocalDate.parse(fileName, DATE_FORMATTER)
                } catch (_: Exception) {
                    null
                } ?: return@forEach
                val daysOld = ChronoUnit.DAYS.between(fileDate, today)

                if (daysOld >= currentSettings.logsToKeep) {
                    try {
                        if (currentSettings.compressOldLogs) {
                            if (compressFile(file)) {
                                SystemFileSystem.delete(file)
                            } else {
                                System.err.println(
                                    "FileLogWriter: Retaining uncompressed log '${file.name}' because compression failed"
                                )
                            }
                        } else {
                            SystemFileSystem.delete(file)
                        }
                    } catch (e: Exception) {
                        System.err.println("FileLogWriter: Failed to rotate log '${file.name}': ${e.message}")
                    }
                }
            }

            // 2. Handle cleanup of .gz files
            val updatedGzFiles = SystemFileSystem.list(logsDir)
                .filter { it.name.endsWith(".gz") }
                .sortedByDescending { it.name }
                .toList()
            val maxCompressedToKeep = currentSettings.compressedLogsToKeep.coerceAtLeast(0)
            if (updatedGzFiles.size > maxCompressedToKeep) {
                updatedGzFiles.drop(maxCompressedToKeep).forEach { gzFile ->
                    try {
                        SystemFileSystem.delete(gzFile)
                    } catch (e: Exception) {
                        System.err.println("FileLogWriter: Failed to delete old archive '${gzFile.name}': ${e.message}")
                    }
                }
            }
        } catch (e: Exception) {
            System.err.println("FileLogWriter: Failed to cleanup old logs: ${e.message}")
        }
    }

    internal fun compressFile(file: Path): Boolean = compressor(file)

    companion object {
        private const val MAX_BATCH_SIZE: Int = 64

        private val TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT)
        private val DATE_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy_MM_dd", Locale.ROOT)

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
                try {
                    Files.move(
                        tempGz.toPath(),
                        targetGz.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(
                        tempGz.toPath(),
                        targetGz.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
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
            settingsProvider: () -> LoggingSettings
        ): FileLogWriter = FileLogWriter(
            logsDir = logsDir,
            scope = scope,
            clock = clock,
            compressor = compressor,
            settingsProvider = settingsProvider
        )
    }
}
