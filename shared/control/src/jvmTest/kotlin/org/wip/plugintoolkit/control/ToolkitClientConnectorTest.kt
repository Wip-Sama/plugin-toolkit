package org.wip.plugintoolkit.control

import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.koin.core.context.GlobalContext
import org.koin.core.qualifier.named
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.core.PortableSystemConfig
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.notification.NotificationType
import org.wip.plugintoolkit.core.utils.AppLockManager
import org.wip.plugintoolkit.core.utils.LockOwnerType
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToolkitClientConnectorTest {

    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("ptk_connector_test").toFile()
    }

    @AfterTest
    fun tearDown() {
        AppLockManager.setJsonRpcHandler(null)
        AppLockManager.releaseLock()
        tempDir.deleteRecursively()
    }

    @Test
    fun testAttachOnlyFailsWhenNoInstanceRunning() = runTest {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val ex = assertFailsWith<ToolkitException> {
            ToolkitClientConnector.connect(
                ConnectionOptions(
                    systemConfig = config,
                    mode = ConnectionMode.ATTACH_ONLY,
                    initProfile = StandaloneInitProfile.MINIMAL
                )
            )
        }
        assertEquals(ToolkitErrorCode.IPC_ERROR, ex.code)
    }

    @Test
    fun testAutoModeStartsStandaloneAndSecondClientAttachesOverIpc() = runTest {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val primary = ToolkitClientConnector.connect(
            ConnectionOptions(
                systemConfig = config,
                mode = ConnectionMode.AUTO,
                initProfile = StandaloneInitProfile.MINIMAL,
                safeMode = true
            )
        )
        try {
            assertFalse(primary.isAttached)
            assertEquals(LockOwnerType.CLI, primary.hostOwnerType)

            val secondary = ToolkitClientConnector.connect(
                ConnectionOptions(
                    systemConfig = config,
                    mode = ConnectionMode.AUTO,
                    initProfile = StandaloneInitProfile.MINIMAL
                )
            )
            try {
                assertTrue(secondary.isAttached)
                assertEquals(LockOwnerType.CLI, secondary.hostOwnerType)
                val status = secondary.client.getSystemStatus()
                assertTrue(status.isPortable)
                assertEquals("CLI", status.ownerType)
            } finally {
                secondary.closeAsync()
            }
        } finally {
            primary.closeAsync()
        }

        assertFalse(AppLockManager.isLockAcquired())
    }

    @Test
    fun testStandaloneUsesIsolatedKoinAndNeverPopulatesGlobalContext() = runTest {
        assertNull(GlobalContext.getOrNull(), "GlobalContext must be empty before standalone connect")
        val config = PortableSystemConfig(tempDir.absolutePath)

        val session = ToolkitClientConnector.connect(
            ConnectionOptions(
                systemConfig = config,
                mode = ConnectionMode.STANDALONE,
                initProfile = StandaloneInitProfile.PLUGINS_METADATA,
                safeMode = false
            )
        )
        try {
            assertNull(
                GlobalContext.getOrNull(),
                "Standalone session must use an isolated koinApplication, not GlobalContext"
            )
            val status = session.client.getSystemStatus()
            assertTrue(status.isPortable)
            assertEquals("CLI", status.ownerType)
        } finally {
            session.closeAsync()
        }

        assertNull(GlobalContext.getOrNull())
        assertFalse(AppLockManager.isLockAcquired())
    }

    @Test
    fun testStandaloneInitFailureRollsBackLockAndClosesIsolatedKoin() = runTest {
        val config = PortableSystemConfig(tempDir.absolutePath)
        var capturedAppScope: CoroutineScope? = null
        var capturedLoomScope: CoroutineScope? = null

        val ex = assertFailsWith<ToolkitException> {
            ToolkitClientConnector.connectWithHooks(
                options = ConnectionOptions(
                    systemConfig = config,
                    mode = ConnectionMode.STANDALONE,
                    initProfile = StandaloneInitProfile.MINIMAL,
                    safeMode = true
                ),
                afterKoinCreated = { koin ->
                    capturedAppScope = koin.get(named("AppScope"))
                    capturedLoomScope = koin.get(named("LoomScope"))
                    assertTrue(AppLockManager.isLockAcquired())
                    throw IllegalStateException("Simulated post-Koin init failure")
                }
            )
        }
        assertEquals(ToolkitErrorCode.INTERNAL_ERROR, ex.code)
        assertFalse(AppLockManager.isLockAcquired(), "Lock must be released on post-Koin init failure")
        assertNull(GlobalContext.getOrNull())
        assertNotNull(capturedAppScope)
        assertNotNull(capturedLoomScope)
        assertFalse(capturedAppScope.isActive, "Isolated Koin AppScope must be cancelled on rollback")
        assertFalse(capturedLoomScope.isActive, "Isolated Koin LoomScope must be cancelled on rollback")

        // Subsequent connect on the same directory succeeds cleanly because the lock was released.
        val recovered = ToolkitClientConnector.connect(
            ConnectionOptions(
                systemConfig = config,
                mode = ConnectionMode.STANDALONE,
                initProfile = StandaloneInitProfile.MINIMAL,
                safeMode = true
            )
        )
        try {
            assertTrue(AppLockManager.isLockAcquired())
        } finally {
            recovered.closeAsync()
        }
        assertFalse(AppLockManager.isLockAcquired())
    }

    @Test
    fun testStandaloneInitCancellationRollsBackLockAndClosesKoin() = runTest {
        val config = PortableSystemConfig(tempDir.absolutePath)
        var capturedAppScope: CoroutineScope? = null

        assertFailsWith<CancellationException> {
            ToolkitClientConnector.connectWithHooks(
                options = ConnectionOptions(
                    systemConfig = config,
                    mode = ConnectionMode.STANDALONE,
                    initProfile = StandaloneInitProfile.MINIMAL,
                    safeMode = true
                ),
                afterKoinCreated = { koin ->
                    capturedAppScope = koin.get(named("AppScope"))
                    throw CancellationException("Simulated startup cancellation")
                }
            )
        }

        assertFalse(AppLockManager.isLockAcquired(), "Lock must be released when standalone init is cancelled")
        assertNotNull(capturedAppScope)
        assertFalse(capturedAppScope.isActive, "Isolated Koin AppScope must be closed on cancellation rollback")
        assertNull(GlobalContext.getOrNull())
    }

    @Test
    fun testConnectedSessionCloseIsAtomicAndRunsUnderNonCancellable() = runTest {
        val cleanupCount = AtomicInteger(0)
        val completedUnderCancellation = AtomicBoolean(false)

        val concurrentSession = ConnectedToolkitSession(
            client = mockk(relaxed = true),
            isAttached = false,
            hostPid = 123L,
            hostOwnerType = LockOwnerType.CLI,
            cleanup = {
                cleanupCount.incrementAndGet()
                withContext(Dispatchers.IO) { delay(20L) }
            }
        )
        val jobs = List(16) { index ->
            launch(Dispatchers.IO) {
                if (index % 2 == 0) concurrentSession.closeAsync() else concurrentSession.close()
            }
        }
        jobs.joinAll()
        assertEquals(1, cleanupCount.get(), "ConnectedToolkitSession cleanup must run exactly once")

        val cancelledSession = ConnectedToolkitSession(
            client = mockk(relaxed = true),
            isAttached = false,
            hostPid = 124L,
            hostOwnerType = LockOwnerType.CLI,
            cleanup = {
                withContext(Dispatchers.IO) { delay(20L) }
                completedUnderCancellation.set(true)
            }
        )
        val started = CompletableDeferred<Unit>()
        val cancellableJob = launch(Dispatchers.IO) {
            try {
                started.complete(Unit)
                awaitCancellation()
            } finally {
                cancelledSession.closeAsync()
            }
        }
        withContext(Dispatchers.IO) {
            withTimeout(3_000L) { started.await() }
        }
        cancellableJob.cancelAndJoin()
        assertTrue(
            completedUnderCancellation.get(),
            "ConnectedToolkitSession.closeAsync must complete cleanup inside NonCancellable"
        )
    }

    @Test
    fun testStandaloneSafeModeSuppressesSettingsDiskWritesAndUsesHeadlessNotificationSink() = runTest {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val receivedNotifications = CopyOnWriteArrayList<String>()
        var notificationService: NotificationService? = null

        val session = ToolkitClientConnector.connectWithHooks(
            options = ConnectionOptions(
                systemConfig = config,
                mode = ConnectionMode.STANDALONE,
                initProfile = StandaloneInitProfile.MINIMAL,
                safeMode = true,
                notificationSink = { receivedNotifications.add(it) }
            ),
            afterKoinCreated = { koin ->
                notificationService = koin.get<NotificationService>()
            }
        )
        try {
            assertNotNull(notificationService)
            notificationService.notify("Title", "Headless message", NotificationType.Info)
            assertTrue(
                receivedNotifications.any { it.contains("Headless message") },
                "Standalone isolated Koin must override NotificationService with HeadlessNotificationService"
            )

            // Mutate a setting in safeMode; transient IsolatedSettingsPersistence must not write settings.json.
            session.client.setSetting("logging.level", "Debug")
        } finally {
            session.closeAsync()
        }

        val settingsFile = File(config.getAppDataDir(), config.SETTINGS_FILE_NAME)
        assertFalse(settingsFile.exists(), "safeMode=true must suppress settings.json writes to disk")
        assertNull(GlobalContext.getOrNull())
    }
}
