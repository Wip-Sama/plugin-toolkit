package org.wip.plugintoolkit.core.utils

import java.io.File
import java.nio.file.Files
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppLockManagerTest {
    private lateinit var tempDir: File

    @BeforeTest
    fun setup() {
        tempDir = Files.createTempDirectory("plugintoolkit_lock_test").toFile()
    }

    @AfterTest
    fun tearDown() {
        AppLockManager.setActivationHandler(null)
        AppLockManager.setJsonRpcHandler(null)
        AppLockManager.releaseLock()
        tempDir.deleteRecursively()
    }

    @Test
    fun testAcquireAndReleaseLock() {
        val result = AppLockManager.acquireLock(tempDir)
        assertTrue(result is LockResult.Acquired, "Expected lock to be acquired successfully")
        assertTrue(AppLockManager.isLockAcquired(), "isLockAcquired should return true")

        val lockFile = File(tempDir, ".lock")
        val infoFile = File(tempDir, ".lock.info")
        assertTrue(lockFile.exists(), "Lock file should be created on disk")
        assertTrue(infoFile.exists(), "Lock metadata file should be created on disk")

        val currentPid = AppLockManager.getCurrentLockPid()
        assertNotNull(currentPid, "PID should be tracked by AppLockManager")
        assertEquals(ProcessHandle.current().pid(), currentPid, "PID should match current process")
        val ipcPort = AppLockManager.getCurrentIpcPort()
        assertNotNull(ipcPort, "IPC port should be bound when lock is acquired")
        assertTrue(ipcPort > 0, "IPC port should be positive")

        AppLockManager.releaseLock()
        assertFalse(AppLockManager.isLockAcquired(), "isLockAcquired should return false after release")
        assertFalse(lockFile.exists(), "Lock file should be deleted on release")
        assertFalse(infoFile.exists(), "Lock metadata file should be deleted on release")
        assertNull(AppLockManager.getCurrentIpcPort(), "IPC port should be cleared on release")
    }

    @Test
    fun testAlreadyRunningWhenLockHeld() {
        val firstResult = AppLockManager.acquireLock(tempDir)
        assertTrue(firstResult is LockResult.Acquired)

        val secondResult = AppLockManager.acquireLock(tempDir)
        assertTrue(secondResult is LockResult.AlreadyRunning, "Subsequent acquire on same lock should indicate AlreadyRunning")
        assertEquals(AppLockManager.getCurrentIpcPort(), secondResult.ipcPort)
        assertNotNull(secondResult.ipcToken, "AlreadyRunning should expose IPC token from metadata file")
    }

    @Test
    fun testSignalExistingInstanceInvokesActivationHandler() {
        val firstResult = AppLockManager.acquireLock(tempDir)
        assertTrue(firstResult is LockResult.Acquired)

        val activatedLatch = CountDownLatch(1)
        val callCount = AtomicInteger(0)
        AppLockManager.setActivationHandler {
            callCount.incrementAndGet()
            activatedLatch.countDown()
        }

        val secondResult = AppLockManager.acquireLock(tempDir)
        assertTrue(secondResult is LockResult.AlreadyRunning)

        val signaled = AppLockManager.signalExistingInstance(secondResult)
        assertTrue(signaled, "Signaling running instance with valid token should succeed")
        assertTrue(activatedLatch.await(2, TimeUnit.SECONDS), "Activation handler should be invoked")
        assertEquals(1, callCount.get())
    }

    @Test
    fun testDeferredActivationDeliveredWhenHandlerRegistered() {
        val firstResult = AppLockManager.acquireLock(tempDir)
        assertTrue(firstResult is LockResult.Acquired)

        val secondResult = AppLockManager.acquireLock(tempDir)
        assertTrue(secondResult is LockResult.AlreadyRunning)

        // Signal before any UI activation handler is registered
        val signaled = AppLockManager.signalExistingInstance(secondResult)
        assertTrue(signaled, "Signaling before handler registration should still acknowledge")

        val delivered = AtomicInteger(0)
        AppLockManager.setActivationHandler {
            delivered.incrementAndGet()
        }
        assertEquals(1, delivered.get(), "Deferred activation should be delivered immediately upon registration")
    }

    @Test
    fun testSignalRejectedWithInvalidTokenAndAfterRelease() {
        val firstResult = AppLockManager.acquireLock(tempDir)
        assertTrue(firstResult is LockResult.Acquired)

        val callCount = AtomicInteger(0)
        AppLockManager.setActivationHandler { callCount.incrementAndGet() }

        val secondResult = AppLockManager.acquireLock(tempDir)
        assertTrue(secondResult is LockResult.AlreadyRunning)

        val wrongToken = secondResult.copy(ipcToken = "invalid-token")
        assertFalse(AppLockManager.signalExistingInstance(wrongToken), "Invalid token must be rejected")
        assertEquals(0, callCount.get(), "Handler must not be invoked for invalid token")

        AppLockManager.releaseLock()
        assertFalse(AppLockManager.signalExistingInstance(secondResult), "Signaling after release must return false")
    }

    @Test
    fun testForceClearAndAcquire() {
        val initialAcquire = AppLockManager.acquireLock(tempDir)
        assertTrue(initialAcquire is LockResult.Acquired)

        val forceResult = AppLockManager.forceClearAndAcquire(tempDir)
        assertTrue(forceResult is LockResult.Acquired, "Force clear and acquire should successfully re-acquire the lock")
        assertTrue(AppLockManager.isLockAcquired())
    }

    @Test
    fun testV2JsonLockInfoAndProbeRunningInstance() {
        val acquired = AppLockManager.acquireLock(tempDir, ownerType = LockOwnerType.CLI)
        assertTrue(acquired is LockResult.Acquired)
        assertEquals(LockOwnerType.CLI, AppLockManager.getCurrentOwnerType())

        val infoRaw = File(tempDir, ".lock.info").readText(Charsets.UTF_8).trim()
        assertTrue(infoRaw.startsWith("{"), "v2 .lock.info must be JSON")

        val probed = AppLockManager.probeRunningInstance(tempDir)
        assertNotNull(probed)
        assertEquals(LockOwnerType.CLI, probed.ownerType)
        assertEquals(AppLockManager.PROTOCOL_VERSION_V2, probed.protocolVersion)
        assertEquals(AppLockManager.getCurrentIpcPort(), probed.ipcPort)
        assertTrue("jsonrpc-v2" in probed.capabilities)

        AppLockManager.releaseLock()
        assertNull(AppLockManager.probeRunningInstance(tempDir))
    }

    @Test
    fun testLegacyFourLineLockInfoParsing() {
        val currentPid = ProcessHandle.current().pid()
        val infoFile = File(tempDir, ".lock.info")
        infoFile.writeText("$currentPid\n123456\n43210\nlegacy-token\n", Charsets.UTF_8)

        val probed = AppLockManager.probeRunningInstance(tempDir)
        assertNotNull(probed)
        assertEquals(currentPid, probed.pid)
        assertEquals(43210, probed.ipcPort)
        assertEquals("legacy-token", probed.ipcToken)
        assertEquals(LockOwnerType.DESKTOP, probed.ownerType)
    }

    @Test
    fun testJsonRpcHandlerAndLegacyActivateCoexist() {
        val acquired = AppLockManager.acquireLock(tempDir, ownerType = LockOwnerType.DESKTOP)
        assertTrue(acquired is LockResult.Acquired)

        val receivedFirstLine = AtomicReference<String?>(null)
        val rpcLatch = CountDownLatch(1)
        AppLockManager.setJsonRpcHandler { firstLine, _, writer, _ ->
            receivedFirstLine.set(firstLine)
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}\n")
            writer.flush()
            rpcLatch.countDown()
        }

        val activatedLatch = CountDownLatch(1)
        AppLockManager.setActivationHandler { activatedLatch.countDown() }

        val port = AppLockManager.getCurrentIpcPort()!!
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"rpc.ping\"}\n")
            writer.flush()
            val response = reader.readLine()
            assertTrue(response.contains("\"ok\":true"))
        }
        assertTrue(rpcLatch.await(2, TimeUnit.SECONDS))
        assertTrue(receivedFirstLine.get()?.contains("rpc.ping") == true)

        val running = AppLockManager.probeRunningInstance(tempDir)!!
        assertTrue(AppLockManager.signalExistingInstance(running))
        assertTrue(activatedLatch.await(2, TimeUnit.SECONDS))
    }
}
