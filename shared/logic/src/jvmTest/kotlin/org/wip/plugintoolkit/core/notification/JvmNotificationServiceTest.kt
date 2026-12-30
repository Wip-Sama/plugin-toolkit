package org.wip.plugintoolkit.core.notification

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.features.settings.model.AppSettings
import java.io.File
import java.time.Instant
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JvmNotificationServiceTest {

    private lateinit var tempDir: File
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    @BeforeTest
    fun setUp() {
        tempDir = createTempDirectory("jvm-notif-test-").toFile()
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun testAsyncHistoryLoadingMergesExistingDiskRecordsWithoutLosingEarlyNotifications() = runBlocking {
        val historyFile = File(tempDir, "notification_history.json")
        val existingRecord = NotificationRecord(
            id = "disk-1",
            timestamp = Instant.now().toEpochMilli(),
            title = "From Disk",
            message = "Persisted earlier",
            type = NotificationType.Info
        )
        historyFile.writeText(json.encodeToString(listOf(existingRecord)))

        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val service = JvmNotificationService.createForTest(
                scope = serviceScope,
                historyFilePath = historyFile.absolutePath
            ) { AppSettings() }

            // Fire an immediate notification while async load may still be in flight
            service.notify("Early Title", "Early Message", NotificationType.Warning)
            service.isHistoryLoaded.first { it }
            service.flushHistory()

            val ids = service.history.value.map { it.title }.toSet()
            assertTrue("From Disk" in ids, "Disk record should be loaded asynchronously")
            assertTrue("Early Title" in ids, "Early in-memory notification must not be overwritten by async load")
            assertFalse(File(tempDir, "notification_history.json.tmp").exists(), "Temp file must be cleaned up after atomic move")
        } finally {
            serviceScope.cancel()
        }
    }

    @Test
    fun testConcurrentNotificationsAndAtomicPersistenceProduceValidJsonWithoutDrops() = runBlocking {
        val historyFile = File(tempDir, "notification_history.json")
        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val workers = 8
        val perWorker = 25
        val expectedTotal = workers * perWorker

        try {
            val service = JvmNotificationService.createForTest(
                scope = serviceScope,
                historyFilePath = historyFile.absolutePath
            ) { AppSettings() }

            service.isHistoryLoaded.first { it }

            val jobs = (0 until workers).map { w ->
                launch(Dispatchers.Default) {
                    repeat(perWorker) { i ->
                        service.notify("Title-$w-$i", "Body-$w-$i", NotificationType.Info)
                    }
                }
            }
            jobs.joinAll()
            service.flushHistory()

            assertEquals(expectedTotal, service.history.value.size)
            assertTrue(historyFile.exists())
            val persisted = json.decodeFromString<List<NotificationRecord>>(historyFile.readText())
            assertEquals(expectedTotal, persisted.size)
            assertFalse(File(tempDir, "notification_history.json.tmp").exists())
        } finally {
            serviceScope.cancel()
        }
    }

    @Test
    fun testRemoveItemAndClearHistoryPersistCleanly() = runBlocking {
        val historyFile = File(tempDir, "notification_history.json")
        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val service = JvmNotificationService.createForTest(
                scope = serviceScope,
                historyFilePath = historyFile.absolutePath
            ) { AppSettings() }

            service.isHistoryLoaded.first { it }
            service.notify("One", "First", NotificationType.Info)
            service.notify("Two", "Second", NotificationType.Error)
            assertEquals(2, service.history.value.size)

            val firstId = service.history.value.first { it.title == "One" }.id
            service.removeHistoryItem(firstId)
            service.flushHistory()
            assertEquals(1, service.history.value.size)
            assertEquals("Two", service.history.value.single().title)

            service.clearHistory()
            service.flushHistory()
            assertTrue(service.history.value.isEmpty())
            val persisted = json.decodeFromString<List<NotificationRecord>>(historyFile.readText())
            assertTrue(persisted.isEmpty())
        } finally {
            serviceScope.cancel()
        }
    }

    @Test
    fun testEarlyNotifyBeforeDelayedLoadDoesNotOverwriteExistingDiskHistory() = runBlocking {
        val historyFile = File(tempDir, "notification_history.json")
        val existingDiskRecords = (1..5).map { idx ->
            NotificationRecord(
                id = "disk-$idx",
                timestamp = Instant.now().toEpochMilli() - idx * 1000L,
                title = "Disk $idx",
                message = "Persisted $idx",
                type = NotificationType.Info
            )
        }
        historyFile.writeText(json.encodeToString(existingDiskRecords))

        val releaseIo = CompletableDeferred<Unit>()
        val gatedIoDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                Dispatchers.IO.dispatch(context) {
                    runBlocking { releaseIo.await() }
                    block.run()
                }
            }
        }

        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val service = JvmNotificationService.createForTest(
                scope = serviceScope,
                historyFilePath = historyFile.absolutePath,
                ioDispatcher = gatedIoDispatcher
            ) { AppSettings() }

            // Trigger multiple early notifications while disk load is still blocked
            service.notify("Early-1", "Msg-1", NotificationType.Warning)
            service.notify("Early-2", "Msg-2", NotificationType.Error)
            service.removeHistoryItem("disk-3")
            assertFalse(service.isHistoryLoaded.value)

            // Release disk I/O and wait for load + persistence
            releaseIo.complete(Unit)
            service.isHistoryLoaded.first { it }
            service.flushHistory()

            val titles = service.history.value.map { it.title }.toSet()
            assertTrue("Early-1" in titles)
            assertTrue("Early-2" in titles)
            assertTrue("Disk 1" in titles, "Existing disk history must not be wiped by early notifications")
            assertTrue("Disk 5" in titles)
            assertFalse("Disk 3" in titles, "Item removed before load completed must not be resurrected")

            val persisted = json.decodeFromString<List<NotificationRecord>>(historyFile.readText())
            assertEquals(6, persisted.size)
        } finally {
            releaseIo.complete(Unit)
            serviceScope.cancel()
        }
    }

    @Test
    fun testClearHistoryBeforeDelayedLoadDoesNotResurrectDiskRecords() = runBlocking {
        val historyFile = File(tempDir, "notification_history.json")
        val existing = NotificationRecord(
            id = "disk-old",
            timestamp = Instant.now().toEpochMilli(),
            title = "Should Stay Cleared",
            message = "Old",
            type = NotificationType.Info
        )
        historyFile.writeText(json.encodeToString(listOf(existing)))

        val releaseIo = CompletableDeferred<Unit>()
        val gatedIoDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                Dispatchers.IO.dispatch(context) {
                    runBlocking { releaseIo.await() }
                    block.run()
                }
            }
        }

        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val service = JvmNotificationService.createForTest(
                scope = serviceScope,
                historyFilePath = historyFile.absolutePath,
                ioDispatcher = gatedIoDispatcher
            ) { AppSettings() }

            service.clearHistory()
            assertFalse(service.isHistoryLoaded.value)

            releaseIo.complete(Unit)
            service.isHistoryLoaded.first { it }
            service.flushHistory()

            assertTrue(service.history.value.isEmpty(), "Disk records must not be resurrected after clearHistory()")
            val persisted = json.decodeFromString<List<NotificationRecord>>(historyFile.readText())
            assertTrue(persisted.isEmpty())
        } finally {
            releaseIo.complete(Unit)
            serviceScope.cancel()
        }
    }

    @Test
    fun testBurstNotificationsCoalesceIntoSingleDebouncedAtomicWrite() = runBlocking {
        val historyFile = File(tempDir, "notification_history.json")
        val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val service = JvmNotificationService.createForTest(
                scope = serviceScope,
                historyFilePath = historyFile.absolutePath,
                saveDebounceMs = 200L
            ) { AppSettings() }

            service.isHistoryLoaded.first { it }
            repeat(25) { idx ->
                service.notify("Burst-$idx", "Message-$idx", NotificationType.Info)
            }
            assertEquals(0L, service.diskWriteCount.value, "Burst should not write immediately before debounce window")

            delay(450L)
            assertEquals(1L, service.diskWriteCount.value, "Rapid notification burst should coalesce into a single write")
            val persisted = json.decodeFromString<List<NotificationRecord>>(historyFile.readText())
            assertEquals(25, persisted.size)
            val leftoverTmps = tempDir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
            assertTrue(leftoverTmps.isEmpty(), "Expected no leftover .tmp files, found: $leftoverTmps")

            // flushHistory() must bypass the debounce timer immediately without causing a redundant second write
            service.notify("Immediate", "Shutdown record", NotificationType.Warning)
            service.flushHistory()
            assertEquals(2L, service.diskWriteCount.value)
            val afterFlush = json.decodeFromString<List<NotificationRecord>>(historyFile.readText())
            assertEquals(26, afterFlush.size)

            delay(350L)
            assertEquals(2L, service.diskWriteCount.value, "Debounced loop must not rewrite an already-flushed version")
        } finally {
            serviceScope.cancel()
        }
    }
}
