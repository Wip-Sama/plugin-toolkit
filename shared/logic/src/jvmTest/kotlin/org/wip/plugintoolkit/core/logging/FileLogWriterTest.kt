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
import kotlinx.coroutines.delay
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
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
        repeat(50) { iteration ->
            val cancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).apply {
                cancel()
            }
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = cancelledScope
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }

            writer.log(Severity.Info, "ignored-on-cancelled-scope-$iteration", "PreCancelledTest", null)
            withTimeout(2_000L) {
                writer.flush()
                writer.cleanupOldLogsNow()
            }
            assertTrue(writer.flushBlocking(timeoutMs = 500L, syncToDisk = true))
            writer.closeBlocking(timeoutMs = 500L, syncToDisk = true)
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

    @Test
    fun testPersistentWriterReusesSingleStreamAcrossWritesWithoutPerLineSync() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = writerScope,
                clock = fixedClock,
                flushIntervalMs = 500L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }

            repeat(120) { idx ->
                writer.log(Severity.Info, "steady-line-$idx", "ReuseTest", null)
            }
            writer.flush()

            assertEquals(1L, writer.streamOpenCount.get(), "Persistent writer must open the active daily file only once")
            assertEquals(0L, writer.syncCount.get(), "Routine flushes must not invoke fd.sync()")

            val lines = File(tempDir, "2026_05_10.log").readLines().filter { it.isNotBlank() }
            assertEquals(120, lines.size)
        } finally {
            writerScope.cancel()
        }
    }

    @Test
    fun testWarnErrorAssertFlushImmediatelyWhileInfoCoalescesOnIdleTimer() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val todayLog = File(tempDir, "2026_05_10.log")
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = writerScope,
                clock = fixedClock,
                flushIntervalMs = 15_000L // Long timer so only immediate severity flush or explicit flush writes
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }

            // 1. Warn flushes immediately without calling writer.flush()
            writer.log(Severity.Info, "buffered-info-before-warn", "FlushPolicy", null)
            writer.log(Severity.Warn, "immediate-warn-line", "FlushPolicy", null)

            withTimeout(2_000L) {
                while (!todayLog.exists() || !todayLog.readText().contains("immediate-warn-line")) {
                    delay(15L)
                }
            }
            assertTrue(todayLog.readText().contains("buffered-info-before-warn"))
            assertEquals(0L, writer.syncCount.get(), "Immediate Warn flush should flush to OS page cache without fd.sync()")

            // 2. Error and Assert also flush immediately without calling writer.flush()
            writer.log(Severity.Error, "immediate-error-line", "FlushPolicy", null)
            writer.log(Severity.Assert, "immediate-assert-line", "FlushPolicy", null)

            withTimeout(2_000L) {
                while (!todayLog.readText().contains("immediate-assert-line")) {
                    delay(15L)
                }
            }
            assertTrue(todayLog.readText().contains("immediate-error-line"))
            assertEquals(0L, writer.syncCount.get())
        } finally {
            writerScope.cancel()
        }

        // 3. Routine Info coalesces and flushes automatically via the idle timer
        val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = timerScope,
                clock = fixedClock,
                flushIntervalMs = 120L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }
            writer.log(Severity.Info, "idle-timer-info-line", "IdleTimerTest", null)

            withTimeout(2_000L) {
                while (!todayLog.readText().contains("idle-timer-info-line")) {
                    delay(20L)
                }
            }
            assertEquals(0L, writer.syncCount.get())
        } finally {
            timerScope.cancel()
        }
    }

    @Test
    fun testBoundedQueueDropsLowSeverityWithCoalescedNoticeWhileNeverDroppingHighSeverity() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)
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
                scope = writerScope,
                clock = fixedClock,
                queueCapacity = 8
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }
            dispatched.await()

            // Flood while consumer is paused: 60 low-severity + 12 high-severity lines
            repeat(40) { i -> writer.log(Severity.Info, "low-info-$i", "QueueTest", null) }
            repeat(10) { i -> writer.log(Severity.Debug, "low-debug-$i", "QueueTest", null) }
            repeat(10) { i -> writer.log(Severity.Verbose, "low-verbose-$i", "QueueTest", null) }
            repeat(5) { i -> writer.log(Severity.Warn, "high-warn-$i", "QueueTest", null) }
            repeat(5) { i -> writer.log(Severity.Error, "high-error-$i", "QueueTest", null) }
            repeat(2) { i -> writer.log(Severity.Assert, "high-assert-$i", "QueueTest", null) }

            gate.complete(Unit)
            writer.flush()

            val lines = File(tempDir, "2026_05_10.log").readLines().filter { it.isNotBlank() }

            // Every single Warn/Error/Assert MUST be present
            repeat(5) { i -> assertTrue(lines.any { it.contains("high-warn-$i") }, "Missing warn-$i") }
            repeat(5) { i -> assertTrue(lines.any { it.contains("high-error-$i") }, "Missing error-$i") }
            repeat(2) { i -> assertTrue(lines.any { it.contains("high-assert-$i") }, "Missing assert-$i") }

            // Low-severity overflow must be reported via a single coalesced drop notice with exact count
            val dropRegex = Regex("""\[Dropped (\d+) low-severity log lines]""")
            val dropMatches = lines.mapNotNull { dropRegex.find(it) }
            assertEquals(1, dropMatches.size, "Expected exactly one coalesced drop notice, found: $dropMatches")
            val reportedDropped = dropMatches.single().groupValues[1].toInt()
            val writtenLowCount = lines.count {
                it.contains("low-info-") || it.contains("low-debug-") || it.contains("low-verbose-")
            }
            assertTrue(reportedDropped > 0, "Expected low-severity drops when queue capacity=8 is flooded with 60 lines")
            assertEquals(60, writtenLowCount + reportedDropped, "Written + dropped low-severity lines must account for all 60")
        } finally {
            gate.complete(Unit)
            writerScope.cancel()
        }
    }

    @Test
    fun testWindowsSafeSizeRotationUncompressedAndCompressed() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)

        // Part 1: Uncompressed rotation creates yyyy_MM_dd.1.log, yyyy_MM_dd.2.log while keeping yyyy_MM_dd.log active
        val dir1 = File(tempDir, "uncompressed").apply { mkdirs() }
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(dir1.absolutePath),
                scope = scope1,
                clock = fixedClock,
                maxFileSizeBytesOverride = 500L,
                maxTotalLogSizeBytesOverride = 100_000L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 14)
            }

            val totalMessages = 25
            repeat(totalMessages) { idx ->
                writer.log(Severity.Info, "rot-msg-$idx-${"A".repeat(60)}", "RotTest", null)
            }
            writer.closeBlocking(timeoutMs = 2_000L, syncToDisk = false)

            val activeFile = File(dir1, "2026_05_10.log")
            val rotated1 = File(dir1, "2026_05_10.1.log")
            val rotated2 = File(dir1, "2026_05_10.2.log")
            assertTrue(activeFile.exists(), "Active yyyy_MM_dd.log must exist after rotation")
            assertTrue(rotated1.exists(), "First rotated file yyyy_MM_dd.1.log must exist")
            assertTrue(rotated2.exists(), "Second rotated file yyyy_MM_dd.2.log must exist")
            assertTrue(writer.streamOpenCount.get() >= 3L, "Writer should reopen only on each rotation")

            // Verify zero lost messages across all rotated + active files
            val allLines = dir1.listFiles()
                ?.filter { it.name.endsWith(".log") }
                ?.flatMap { it.readLines() }
                ?.filter { it.isNotBlank() }
                .orEmpty()
            assertEquals(totalMessages, allLines.size, "No log lines may be lost across size rotations")
        } finally {
            scope1.cancel()
        }

        // Part 2: Compressed rotation compresses rotated segments to .gz and keeps yyyy_MM_dd.log active
        val dir2 = File(tempDir, "compressed").apply { mkdirs() }
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(dir2.absolutePath),
                scope = scope2,
                clock = fixedClock,
                maxFileSizeBytesOverride = 500L,
                maxTotalLogSizeBytesOverride = 100_000L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = true, compressedLogsToKeep = 14)
            }

            repeat(15) { idx ->
                writer.log(Severity.Info, "gz-rot-msg-$idx-${"B".repeat(60)}", "RotGzTest", null)
            }
            writer.closeBlocking(timeoutMs = 2_000L, syncToDisk = false)

            assertTrue(File(dir2, "2026_05_10.log").exists(), "Active yyyy_MM_dd.log must stay uncompressed and active")
            assertTrue(File(dir2, "2026_05_10.1.log.gz").exists(), "Rotated segment should be compressed to .1.log.gz")
            assertFalse(File(dir2, "2026_05_10.1.log").exists(), "Original rotated .log should be deleted after successful gzip")
        } finally {
            scope2.cancel()
        }
    }

    @Test
    fun testMidnightDateRolloverTriggersCleanupAndReopensNewDailyLog() = runBlocking {
        val currentInstant = AtomicReference(Instant.parse("2026-05-10T23:59:59Z"))
        val mutableClock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = currentInstant.get()
        }

        // 2026_05_07 is 3 days old on May 10 (kept when logsToKeep=4), and 4 days old on May 11 (deleted on rollover)
        val borderlineOldLog = File(tempDir, "2026_05_07.log").apply {
            writeText("[10:00:00.000] I/Old: borderline log\n")
        }
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = writerScope,
                clock = mutableClock
            ) {
                LoggingSettings(logsToKeep = 4, compressOldLogs = false, compressedLogsToKeep = 5)
            }

            writer.log(Severity.Info, "before-midnight", "RolloverTest", null)
            writer.flush()

            assertTrue(File(tempDir, "2026_05_10.log").exists())
            assertTrue(borderlineOldLog.exists(), "3-day-old log must still be kept before midnight rollover")
            assertEquals(1L, writer.streamOpenCount.get())

            // Advance past midnight into 2026-05-11
            currentInstant.set(Instant.parse("2026-05-11T00:00:01Z"))
            writer.log(Severity.Info, "after-midnight", "RolloverTest", null)
            writer.flush()

            assertTrue(File(tempDir, "2026_05_11.log").exists(), "New daily log must be opened after midnight")
            assertTrue(File(tempDir, "2026_05_11.log").readText().contains("after-midnight"))
            assertFalse(borderlineOldLog.exists(), "Date rollover must trigger performCleanupOldLogs() and evict expired logs")
            assertEquals(2L, writer.streamOpenCount.get(), "Writer must reopen once on date rollover")
        } finally {
            writerScope.cancel()
        }
    }

    @Test
    fun testMaxTotalLogSizeEvictsOldestArchivesAndRotatedLogsNeverActiveLog() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)

        // Create files totaling > 2,000 bytes (budget = 1,200 bytes)
        val oldestGz = File(tempDir, "2026_05_01.log.gz").apply { writeBytes(ByteArray(500) { 1 }) }
        val newerGz = File(tempDir, "2026_05_02.log.gz").apply { writeBytes(ByteArray(500) { 2 }) }
        val rotated1 = File(tempDir, "2026_05_10.1.log").apply { writeBytes(ByteArray(500) { 3 }) }
        val rotated2 = File(tempDir, "2026_05_10.2.log").apply { writeBytes(ByteArray(500) { 4 }) }
        val activeLog = File(tempDir, "2026_05_10.log").apply { writeBytes(ByteArray(600) { 'A'.code.toByte() }) }

        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = writerScope,
                clock = fixedClock,
                maxTotalLogSizeBytesOverride = 1_200L
            ) {
                LoggingSettings(logsToKeep = 30, compressOldLogs = true, compressedLogsToKeep = 30)
            }

            writer.cleanupOldLogsNow()
            writer.flush()

            // Total started at 2600 bytes -> evict oldest .gz (500), newer .gz (500), rotated1 (500) -> 1100 <= 1200
            assertFalse(oldestGz.exists(), "Oldest .gz must be evicted first")
            assertFalse(newerGz.exists(), "Second oldest .gz must be evicted before rotated logs")
            assertFalse(rotated1.exists(), "Oldest rotated .log must be evicted next")
            assertTrue(rotated2.exists(), "Newer rotated .log should survive once budget is met")
            assertTrue(activeLog.exists(), "Active yyyy_MM_dd.log must NEVER be deleted")
        } finally {
            writerScope.cancel()
        }

        // Edge case: even if active log ALONE exceeds maxTotalLogSizeBytes, active log must NEVER be deleted
        val strictScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = strictScope,
                clock = fixedClock,
                maxTotalLogSizeBytesOverride = 100L
            ) {
                LoggingSettings(logsToKeep = 30, compressOldLogs = true, compressedLogsToKeep = 30)
            }
            writer.cleanupOldLogsNow()
            writer.flush()

            assertFalse(rotated2.exists(), "All non-active logs should be evicted when under strict budget")
            assertTrue(activeLog.exists(), "Active yyyy_MM_dd.log must NEVER be deleted even when exceeding total budget alone")
        } finally {
            strictScope.cancel()
        }
    }

    @Test
    fun testFlushBlockingAndCloseBlockingDrainQueuedLogsAndSyncToDisk() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = writerScope,
                clock = fixedClock,
                flushIntervalMs = 30_000L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }

            writer.log(Severity.Info, "before-blocking-flush", "SyncTest", null)
            assertTrue(writer.flushBlocking(timeoutMs = 2_000L, syncToDisk = true))
            assertEquals(1L, writer.syncCount.get(), "flushBlocking(syncToDisk=true) must invoke fd.sync()")

            // Writer must remain open and usable after flushBlocking
            repeat(25) { i ->
                writer.log(Severity.Info, "queued-before-close-$i", "SyncTest", null)
            }
            writer.log(Severity.Error, "final-crash-error", "SyncTest", null)

            writer.closeBlocking(timeoutMs = 2_000L, syncToDisk = true)
            assertTrue(writer.syncCount.get() >= 2L, "closeBlocking(syncToDisk=true) must invoke fd.sync()")

            // Subsequent logs after closeBlocking must be ignored cleanly
            writer.log(Severity.Error, "after-close-ignored", "SyncTest", null)

            val content = File(tempDir, "2026_05_10.log").readText()
            assertTrue(content.contains("before-blocking-flush"))
            repeat(25) { i ->
                assertTrue(content.contains("queued-before-close-$i"), "Missing queued message $i on closeBlocking")
            }
            assertTrue(content.contains("final-crash-error"))
            assertFalse(content.contains("after-close-ignored"))

            // Repeated closeBlocking must be idempotent
            writer.closeBlocking(timeoutMs = 500L, syncToDisk = true)
        } finally {
            writerScope.cancel()
        }
    }

    @Test
    fun testScopeCancellationDrainsQueuedAppendCommandsInsteadOfDiscardingThem() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)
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
                scope = writerScope,
                clock = fixedClock,
                flushIntervalMs = 30_000L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }
            dispatched.await()

            // Enqueue messages while consumer is blocked, then cancel scope before consumer processes them
            repeat(15) { i ->
                writer.log(Severity.Info, "drain-on-cancel-$i", "CancelDrainTest", null)
            }
            writer.log(Severity.Error, "drain-on-cancel-error", "CancelDrainTest", null)

            writerScope.cancel()
            gate.complete(Unit)
            writerScope.coroutineContext[Job]?.join()

            val todayLog = File(tempDir, "2026_05_10.log")
            assertTrue(todayLog.exists(), "Queued Append commands must be drained to disk on scope cancellation")
            val content = todayLog.readText()
            repeat(15) { i ->
                assertTrue(content.contains("drain-on-cancel-$i"), "Queued info $i was discarded on scope cancellation")
            }
            assertTrue(content.contains("drain-on-cancel-error"), "Queued error was discarded on scope cancellation")
        } finally {
            gate.complete(Unit)
            writerScope.cancel()
        }
    }

    @Test
    fun testSizeRotationIndicesRemainMonotonicAfterBudgetEviction() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = writerScope,
                clock = fixedClock,
                maxFileSizeBytesOverride = 220L,
                maxTotalLogSizeBytesOverride = 550L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 14)
            }

            // Trigger 4 distinct rotations on the same day so budget eviction deletes earlier rotated segments
            for (batch in 1..4) {
                repeat(3) { line ->
                    writer.log(Severity.Info, "batch-$batch-line-$line-${"X".repeat(55)}", "MonotonicRot", null)
                }
                writer.flush()
            }
            writer.closeBlocking(timeoutMs = 2_000L, syncToDisk = false)

            val activeFile = File(tempDir, "2026_05_10.log")
            assertTrue(activeFile.exists(), "Active daily log must survive budget eviction")

            val rotatedFiles = tempDir.listFiles()
                ?.filter { it.name.matches(Regex("""^2026_05_10\.\d+\.log$""")) }
                .orEmpty()
            assertTrue(rotatedFiles.isNotEmpty(), "At least one newest rotated segment should remain within budget")
            assertFalse(
                File(tempDir, "2026_05_10.1.log").exists(),
                "Evicted index .1.log must NOT be reused by newer rotations"
            )

            val highestIndex = rotatedFiles.maxOf {
                it.name.removePrefix("2026_05_10.").removeSuffix(".log").toInt()
            }
            assertTrue(
                highestIndex >= 4,
                "Rotation index must advance monotonically past evicted indices (got max=$highestIndex, files=${rotatedFiles.map { it.name }})"
            )

            val survivingText = (rotatedFiles + activeFile).joinToString("\n") { it.readText() }
            assertTrue(survivingText.contains("batch-4-line-2"), "Newest batch must survive instead of being evicted as .1.log")
            assertFalse(survivingText.contains("batch-1-line-0"), "Oldest batch should have been evicted under tight budget")
        } finally {
            writerScope.cancel()
        }
    }

    @Test
    fun testFlushBlockingSyncToDiskSurvivesConcurrentScopeCancellation() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)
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
        val flushEnqueued = CompletableDeferred<Unit>()
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = writerScope,
                clock = fixedClock,
                flushIntervalMs = 30_000L,
                onFlushEnqueued = { flushEnqueued.complete(Unit) }
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }
            dispatched.await()

            writer.log(Severity.Error, "crash-before-cancel", "CrashSyncTest", null)

            // Queue flushBlocking(syncToDisk = true) while consumer is still gated, then cancel scope
            val flushResult = async(Dispatchers.IO) {
                writer.flushBlocking(timeoutMs = 2_000L, syncToDisk = true)
            }
            flushEnqueued.await()

            writerScope.cancel()
            gate.complete(Unit)

            assertTrue(
                flushResult.await(),
                "flushBlocking(syncToDisk=true) racing with scope cancellation must wait for shutdown drain+sync and return true"
            )
            assertTrue(
                writer.syncCount.get() >= 1L,
                "finalizeShutdown must preserve syncToDisk=true from queued Flush commands"
            )
            val todayLog = File(tempDir, "2026_05_10.log")
            assertTrue(todayLog.exists() && todayLog.readText().contains("crash-before-cancel"))
        } finally {
            gate.complete(Unit)
            writerScope.cancel()
        }
    }

    @Test
    fun testCompressedRotationEnforcesCompressedLogsToKeepAndSurvivesCompressionFailure() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)

        // Part A: Successful compression enforces compressedLogsToKeep during same-day rotations
        val dirA = File(tempDir, "gz-retention").apply { mkdirs() }
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(dirA.absolutePath),
                scope = scopeA,
                clock = fixedClock,
                maxFileSizeBytesOverride = 220L,
                maxTotalLogSizeBytesOverride = 1_000_000L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = true, compressedLogsToKeep = 2)
            }

            repeat(15) { i ->
                writer.log(Severity.Info, "gz-cap-line-$i-${"G".repeat(60)}", "GzRetention", null)
            }
            writer.closeBlocking(timeoutMs = 2_000L, syncToDisk = false)

            val gzFiles = dirA.listFiles()
                ?.filter { it.name.endsWith(".log.gz") }
                ?.map { it.name }
                ?.sorted()
                .orEmpty()
            assertEquals(2, gzFiles.size, "At most compressedLogsToKeep=2 .gz archives should remain, found: $gzFiles")
            assertFalse("2026_05_10.1.log.gz" in gzFiles, "Oldest compressed rotation .1.log.gz should have been pruned")
        } finally {
            scopeA.cancel()
        }

        // Part B: Failing compressor retains uncompressed rotated segments without index collision
        val dirB = File(tempDir, "gz-failure").apply { mkdirs() }
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(dirB.absolutePath),
                scope = scopeB,
                clock = fixedClock,
                compressor = { false },
                maxFileSizeBytesOverride = 220L,
                maxTotalLogSizeBytesOverride = 1_000_000L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = true, compressedLogsToKeep = 5)
            }

            repeat(9) { i ->
                writer.log(Severity.Info, "gz-fail-line-$i-${"F".repeat(60)}", "GzFail", null)
            }
            writer.closeBlocking(timeoutMs = 2_000L, syncToDisk = false)

            assertTrue(File(dirB, "2026_05_10.1.log").exists(), "First uncompressed rotated log must be retained on gzip failure")
            assertTrue(File(dirB, "2026_05_10.2.log").exists(), "Second uncompressed rotated log must advance index cleanly")
            assertTrue(
                dirB.listFiles()?.none { it.name.endsWith(".gz") } == true,
                "No .gz archives should exist when compressor fails"
            )
        } finally {
            scopeB.cancel()
        }
    }

    @Test
    fun testMidnightRolloverDroppedNoticeRotationDoesNotLeaveEmptyYesterdayFile() = runBlocking {
        val currentInstant = AtomicReference(Instant.parse("2026-05-10T23:59:59Z"))
        val mutableClock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = currentInstant.get()
        }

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
                scope = writerScope,
                clock = mutableClock,
                queueCapacity = 2,
                maxFileSizeBytesOverride = 180L,
                maxTotalLogSizeBytesOverride = 100_000L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }
            dispatched.await()

            // Fill queue with 2 lines (~140 bytes total, just under 180) and drop 5 more lines
            writer.log(Severity.Info, "y1-${"A".repeat(45)}", "MidDrop", null)
            writer.log(Severity.Info, "y2-${"A".repeat(45)}", "MidDrop", null)
            repeat(5) { idx ->
                writer.log(Severity.Info, "dropped-$idx", "MidDrop", null)
            }

            // Advance past midnight and send a priority entry (which arrives on the new day after yesterday is opened)
            currentInstant.set(Instant.parse("2026-05-11T00:00:01Z"))
            writer.log(Severity.Warn, "new-day-warn", "MidDrop", null)

            gate.complete(Unit)
            writer.flush()

            val todayFile = File(tempDir, "2026_05_11.log")
            assertTrue(todayFile.exists() && todayFile.readText().contains("new-day-warn"))

            val yesterdayFile = File(tempDir, "2026_05_10.log")
            if (File(tempDir, "2026_05_10.1.log").exists()) {
                assertFalse(
                    yesterdayFile.exists() && yesterdayFile.length() == 0L,
                    "Date rollover must not leave behind a stray 0-byte yesterday .log after rotating"
                )
            }
        } finally {
            gate.complete(Unit)
            writerScope.cancel()
        }
    }

    @Test
    fun testPreExistingOversizedLogRotatesWithoutLosingDataAndFlushBlockingDrainsPriorityBurst() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)

        // Part A: Pre-existing oversized yyyy_MM_dd.log rotates on first write without data loss
        val dirA = File(tempDir, "preexisting").apply { mkdirs() }
        val preExisting = File(dirA, "2026_05_10.log").apply {
            writeText("[08:00:00.000] I/PreExisting: ${"P".repeat(400)}\n")
        }
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(dirA.absolutePath),
                scope = scopeA,
                clock = fixedClock,
                maxFileSizeBytesOverride = 300L,
                maxTotalLogSizeBytesOverride = 100_000L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }

            writer.log(Severity.Info, "first-new-line", "PreTest", null)
            writer.log(Severity.Info, "second-new-line", "PreTest", null)
            writer.closeBlocking(timeoutMs = 2_000L, syncToDisk = false)

            val rotated1 = File(dirA, "2026_05_10.1.log")
            assertTrue(rotated1.exists(), "Pre-existing oversized log must rotate to .1.log")
            assertTrue(rotated1.readText().contains("PreExisting"), "Pre-existing content must be preserved in .1.log")
            assertTrue(preExisting.exists() && preExisting.readText().contains("second-new-line"))
        } finally {
            scopeA.cancel()
        }

        // Part B: flushBlocking(syncToDisk = true) drains > 1,500 queued priority ERROR lines + full normal queue
        val dirB = File(tempDir, "priority-burst").apply { mkdirs() }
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
        val scopeB = CoroutineScope(SupervisorJob() + gatedDispatcher)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(dirB.absolutePath),
                scope = scopeB,
                clock = fixedClock,
                queueCapacity = 8,
                flushIntervalMs = 30_000L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }
            dispatched.await()

            val normalCount = 8
            val errorBurstCount = 1_500
            repeat(normalCount) { i -> writer.log(Severity.Info, "burst-normal-$i", "BurstTest", null) }
            repeat(errorBurstCount) { i -> writer.log(Severity.Error, "burst-error-$i", "BurstTest", null) }

            gate.complete(Unit)
            assertTrue(writer.flushBlocking(timeoutMs = 5_000L, syncToDisk = true))

            val content = File(dirB, "2026_05_10.log").readText()
            assertTrue(content.contains("burst-normal-0") && content.contains("burst-normal-${normalCount - 1}"))
            assertTrue(content.contains("burst-error-0") && content.contains("burst-error-${errorBurstCount - 1}"))
        } finally {
            gate.complete(Unit)
            scopeB.cancel()
        }
    }

    @Test
    fun testControlCommandsNotStarvedByContinuousLoggingLoad() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val keepFlooding = AtomicBoolean(true)
        var floodJobs: List<Job> = emptyList()
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = writerScope,
                clock = fixedClock,
                queueCapacity = 64,
                flushIntervalMs = 30_000L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }

            // Continuously flood normalChannel across 4 concurrent producers so normalChannel stays saturated
            val startedSignals = List(4) { CompletableDeferred<Unit>() }
            floodJobs = startedSignals.mapIndexed { worker, started ->
                launch(Dispatchers.Default) {
                    var counter = 0L
                    started.complete(Unit)
                    while (keepFlooding.get()) {
                        writer.log(Severity.Info, "continuous-flood-$worker-${counter++}", "StarvationTest", null)
                    }
                }
            }
            startedSignals.forEach { it.await() }
            delay(50L)

            // flushBlocking(syncToDisk = true) MUST NOT starve behind normalChannel
            val flushed = writer.flushBlocking(timeoutMs = 1_500L, syncToDisk = true)
            assertTrue(flushed, "flushBlocking(syncToDisk=true) must not be starved by continuous normalChannel logging")
            assertTrue(writer.syncCount.get() >= 1L, "flushBlocking(syncToDisk=true) must invoke fd.sync()")

            // Suspending flush() must also complete promptly under continuous logging
            withTimeout(1_500L) {
                writer.flush()
            }
        } finally {
            keepFlooding.set(false)
            floodJobs.joinAll()
            writerScope.cancel()
        }
    }

    @Test
    fun testFlushBlockingAndCloseBlockingSyncToDiskAfterScopeCancellation() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)

        // Case 1: scope.cancel() completes finalizeShutdown(syncToDisk=false) BEFORE flushBlocking(syncToDisk=true)
        val dir1 = File(tempDir, "post-cancel-flush").apply { mkdirs() }
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(dir1.absolutePath),
                scope = scope1,
                clock = fixedClock,
                flushIntervalMs = 30_000L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }
            writer.log(Severity.Error, "crash-before-scope-cancel-flush", "PostCancelSync", null)
            scope1.cancel()
            scope1.coroutineContext[Job]?.join()

            assertEquals(0L, writer.syncCount.get(), "Scope cancellation alone should not fsync")
            assertTrue(
                writer.flushBlocking(timeoutMs = 2_000L, syncToDisk = true),
                "flushBlocking(syncToDisk=true) after scope cancellation must succeed"
            )
            assertTrue(
                writer.syncCount.get() >= 1L,
                "flushBlocking(syncToDisk=true) after scope cancellation must still fsync written log file to disk"
            )
            assertTrue(File(dir1, "2026_05_10.log").readText().contains("crash-before-scope-cancel-flush"))
        } finally {
            scope1.cancel()
        }

        // Case 2: scope.cancel() completes finalizeShutdown(syncToDisk=false) BEFORE closeBlocking(syncToDisk=true)
        val dir2 = File(tempDir, "post-cancel-close").apply { mkdirs() }
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(dir2.absolutePath),
                scope = scope2,
                clock = fixedClock,
                flushIntervalMs = 30_000L
            ) {
                LoggingSettings(logsToKeep = 7, compressOldLogs = false, compressedLogsToKeep = 5)
            }
            writer.log(Severity.Error, "crash-before-scope-cancel-close", "PostCancelSync", null)
            scope2.cancel()
            scope2.coroutineContext[Job]?.join()

            assertEquals(0L, writer.syncCount.get())
            writer.closeBlocking(timeoutMs = 2_000L, syncToDisk = true)
            assertTrue(
                writer.syncCount.get() >= 1L,
                "closeBlocking(syncToDisk=true) after scope cancellation must still fsync written log file to disk"
            )
            assertTrue(File(dir2, "2026_05_10.log").readText().contains("crash-before-scope-cancel-close"))
        } finally {
            scope2.cancel()
        }
    }

    @Test
    fun testOverflowRotationIndexFilenameNotMisclassifiedAsActiveLog() = runBlocking {
        val fixedClock = Clock.fixed(Instant.parse("2026-05-10T12:00:00Z"), ZoneOffset.UTC)
        // Create an old log with an integer-overflow rotation suffix and a valid old log
        val overflowFile = File(tempDir, "2026_05_01.999999999999999.log").apply {
            writeText("bogus overflow rotation file\n")
        }
        val validOldLog = File(tempDir, "2026_05_01.log").apply {
            writeText("valid old log\n")
        }
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val writer = FileLogWriter.createForTest(
                logsDir = Path(tempDir.absolutePath),
                scope = writerScope,
                clock = fixedClock
            ) {
                LoggingSettings(logsToKeep = 3, compressOldLogs = false, compressedLogsToKeep = 5)
            }
            writer.cleanupOldLogsNow()
            writer.flush()

            assertFalse(validOldLog.exists(), "Valid expired old log must be cleaned up")
            // Unrecognized/overflow filenames should be ignored rather than misclassified as unrotated daily logs
            assertTrue(overflowFile.exists(), "Overflow-index filename must be ignored, not misparsed as unrotated daily log")
        } finally {
            writerScope.cancel()
        }
    }
}
