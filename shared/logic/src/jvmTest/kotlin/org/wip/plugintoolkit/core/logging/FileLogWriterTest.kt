package org.wip.plugintoolkit.core.logging

import co.touchlab.kermit.Severity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.wip.plugintoolkit.features.settings.model.LoggingSettings
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.zip.GZIPInputStream
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileLogWriterTest {

    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = createTempDirectory("file-log-writer-test-").toFile()
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun testFailedGzipRetainsAndSuccessfulGzipReplacesLogFileDeterministically() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)
        val oldLogKeep = File(tempDir, "2026_05_01.log").apply {
            writeText("[10:00:00.000] I/Test: must survive failed gzip\n")
        }

        // Case 1: compression returns false -> original .log MUST be retained
        val failingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = failingScope,
                clock = fixedClock,
                compressor = { false }
            ) {
                LoggingSettings(logsToKeep = 3, compressOldLogs = true, compressedLogsToKeep = 5)
            }
            writer.cleanupOldLogsNow()
            writer.flush()

            assertTrue(oldLogKeep.exists(), "Original .log file must NOT be deleted when compression returns false")
            assertFalse(File(tempDir, "2026_05_01.log.gz").exists())
        } finally {
            failingScope.cancel()
        }

        // Case 2: real default compression succeeds -> .gz created with exact content and original .log deleted
        val successScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = successScope,
                clock = fixedClock,
                compressor = FileLogWriter::defaultCompressFile
            ) {
                LoggingSettings(logsToKeep = 3, compressOldLogs = true, compressedLogsToKeep = 5)
            }
            writer.cleanupOldLogsNow()
            writer.flush()

            val gzFile = File(tempDir, "2026_05_01.log.gz")
            assertTrue(gzFile.exists(), "Compressed .gz archive must exist after successful compression")
            assertFalse(oldLogKeep.exists(), "Original .log file should be deleted after successful compression")
            val decompressed = GZIPInputStream(gzFile.inputStream()).bufferedReader().use { it.readText() }
            assertEquals("[10:00:00.000] I/Test: must survive failed gzip\n", decompressed)
        } finally {
            successScope.cancel()
        }
    }

    @Test
    fun testConcurrentLoggingSerializesAppendsWithoutDateCorruptionOrDroppedLines() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T15:30:45.123Z"), ZoneOffset.UTC)
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val threadCount = 8
        val messagesPerThread = 50
        val expectedTotal = threadCount * messagesPerThread

        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = writerScope,
                clock = fixedClock
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }

            val jobs: List<Job> = (0 until threadCount).map { worker ->
                launch(Dispatchers.Default) {
                    repeat(messagesPerThread) { index ->
                        writer.log(
                            severity = Severity.Info,
                            message = "worker-$worker-msg-$index",
                            tag = "ConcurrencyTest",
                            throwable = null
                        )
                    }
                }
            }
            jobs.joinAll()
            writer.flush()

            val todayLog = File(tempDir, "2026_05_10.log")
            assertTrue(todayLog.exists(), "Today's log file must be created")
            val lines = todayLog.readLines().filter { it.isNotBlank() }
            assertEquals(expectedTotal, lines.size, "All concurrent log lines must be written without drops")
            lines.forEach { line ->
                assertTrue(
                    line.startsWith("[15:30:45.123] I/ConcurrencyTest: worker-"),
                    "Unexpected or corrupted log line: $line"
                )
            }
        } finally {
            writerScope.cancel()
        }
    }

    @Test
    fun testDefaultCompressFileReturnsFalseOnMissingSource() {
        val missing = Path(File(tempDir, "does_not_exist.log").absolutePath)
        assertFalse(FileLogWriter.defaultCompressFile(missing))
        assertFalse(SystemFileSystem.exists(Path("${missing}.gz")))
        assertFalse(SystemFileSystem.exists(Path("${missing}.gz.tmp")))
    }

    @Test
    fun testFlushDoesNotHangAfterWriterScopeCancelled() = runBlocking {
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val writer = FileLogWriter.createForTest(
            logsDir = Path(tempDir.absolutePath),
            scope = writerScope
        ) {
            LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
        }
        writer.log(Severity.Info, "before-cancel", "FlushTest", null)
        writer.flush()

        writerScope.cancel()
        writerScope.coroutineContext[Job]?.join()

        // Calling flush after scope cancellation must return promptly without hanging
        withTimeout(2_000L) {
            writer.flush()
        }
    }

    @Test
    fun testPreCancelledScopeDoesNotHangFlushOrCleanup() = runBlocking {
        val cancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).apply {
            cancel()
        }
        val writer = FileLogWriter.createForTest(
            logsDir = Path(tempDir.absolutePath),
            scope = cancelledScope
        ) {
            LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
        }

        writer.log(Severity.Info, "ignored-on-cancelled-scope", "PreCancelledTest", null)
        withTimeout(2_000L) {
            writer.flush()
            writer.cleanupOldLogsNow()
        }
    }

    @Test
    fun testScopeCancelledBeforeConsumerStartsCancelsPendingFlushAndCleanup() = runBlocking {
        val dispatched = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val gatedDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatched.complete(Unit)
                Dispatchers.IO.dispatch(context) {
                    runBlocking { gate.await() }
                    block.run()
                }
            }
        }

        val writerScope = CoroutineScope(SupervisorJob() + gatedDispatcher)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = writerScope
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }
            dispatched.await()

            val pendingFlush = async(start = CoroutineStart.UNDISPATCHED) { writer.flush() }
            val pendingCleanup = async(start = CoroutineStart.UNDISPATCHED) { writer.cleanupOldLogsNow() }

            // Cancel scope before the consumer coroutine can ever enter its try block
            writerScope.cancel()
            gate.complete(Unit)

            withTimeout(2_000L) {
                assertFailsWith<CancellationException> { pendingFlush.await() }
                assertFailsWith<CancellationException> { pendingCleanup.await() }
                writer.flush()
                writer.cleanupOldLogsNow()
            }
        } finally {
            gate.complete(Unit)
            writerScope.cancel()
        }
    }

    @Test
    fun testNegativeCompressedLogsToKeepIsClampedWithoutCrashingAndWritesUtf8() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)
        val oldGz = File(tempDir, "2026_05_01.log.gz").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = writerScope,
                clock = fixedClock
            ) {
                LoggingSettings(logsToKeep = 3, compressOldLogs = true, compressedLogsToKeep = -5)
            }
            writer.log(Severity.Info, "UTF8-check-✓-日本語", "Utf8Test", null)
            writer.cleanupOldLogsNow()
            writer.flush()

            assertFalse(oldGz.exists(), "Negative compressedLogsToKeep should clamp to 0 and delete old archives safely")
            val todayLog = File(tempDir, "2026_05_10.log")
            assertTrue(todayLog.readText(Charsets.UTF_8).contains("UTF8-check-✓-日本語"))
        } finally {
            writerScope.cancel()
        }
    }
}
