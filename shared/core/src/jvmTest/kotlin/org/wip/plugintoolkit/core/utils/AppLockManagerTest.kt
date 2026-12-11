package org.wip.plugintoolkit.core.utils

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
}
