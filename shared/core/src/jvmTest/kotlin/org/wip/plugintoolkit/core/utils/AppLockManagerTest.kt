package org.wip.plugintoolkit.core.utils

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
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

    @Test
    fun testLockInfoCreatedAtomicallyWithOwnerOnlyPermissions() {
        val result = AppLockManager.acquireLock(tempDir)
        assertIs<LockResult.Acquired>(result)

        val infoFile = File(tempDir, ".lock.info")
        assertTrue(infoFile.exists(), ".lock.info must exist")

        // Ensure no leftover temporary staging files remain in lockDir
        val leftoverTemps = tempDir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue(leftoverTemps.isEmpty(), "No temporary .tmp lock metadata files should remain: $leftoverTemps")

        val infoPath = infoFile.toPath()
        val fileStore = Files.getFileStore(infoPath)
        if (fileStore.supportsFileAttributeView(PosixFileAttributeView::class.java)) {
            val perms = Files.getPosixFilePermissions(infoPath)
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                perms,
                ".lock.info must have 0600 POSIX permissions"
            )
        } else if (fileStore.supportsFileAttributeView(AclFileAttributeView::class.java)) {
            val aclView = Files.getFileAttributeView(infoPath, AclFileAttributeView::class.java)
            assertNotNull(aclView, "AclFileAttributeView should be available on NTFS")
            val owner = aclView.owner
            val entries = aclView.acl
            assertTrue(entries.isNotEmpty(), ".lock.info ACL must contain owner entry")
            assertTrue(
                entries.all { it.principal() == owner && it.type() == AclEntryType.ALLOW },
                "Expected strictly owner-only ALLOW ACL entries for $owner, found: $entries"
            )
        }
    }

    @Test
    fun testStopIpcServerClosesActiveClientSockets() {
        val result = AppLockManager.acquireLock(tempDir)
        assertIs<LockResult.Acquired>(result)

        val handlerEntered = CountDownLatch(1)
        val handlerExited = CountDownLatch(1)
        AppLockManager.setJsonRpcHandler { _, reader, _, _ ->
            handlerEntered.countDown()
            try {
                // Block until server closes active client socket during stopIpcServer()
                while (reader.readLine() != null) {
                    // Wait for EOF or socket close
                }
            } catch (_: Throwable) {
                // Expected when stopIpcServer() closes the socket
            } finally {
                handlerExited.countDown()
            }
        }

        val port = AppLockManager.getCurrentIpcPort()!!
        val clientSocket = Socket(InetAddress.getLoopbackAddress(), port)
        try {
            clientSocket.soTimeout = 3000
            val writer = OutputStreamWriter(clientSocket.getOutputStream(), Charsets.UTF_8)
            val reader = BufferedReader(InputStreamReader(clientSocket.getInputStream(), Charsets.UTF_8))
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"rpc.ping\"}\n")
            writer.flush()

            assertTrue(handlerEntered.await(2, TimeUnit.SECONDS), "RPC handler should accept client connection")
            assertTrue(AppLockManager.getActiveIpcClientCount() >= 1, "Active IPC client socket must be tracked")

            AppLockManager.releaseLock()

            assertTrue(
                handlerExited.await(2, TimeUnit.SECONDS),
                "releaseLock()/stopIpcServer() must close active client sockets and unblock handlers"
            )
            assertEquals(0, AppLockManager.getActiveIpcClientCount(), "Active client socket registry must be empty after stop")

            val clientSawClose = try {
                reader.readLine() == null
            } catch (_: Throwable) {
                true
            }
            assertTrue(clientSawClose, "Client socket must observe server-side close after stopIpcServer()")
        } finally {
            try {
                clientSocket.close()
            } catch (_: Throwable) {
            }
        }
    }

    @Test
    fun testIpcServerBoundedExecutorRejectsExcessConcurrentConnections() {
        val result = AppLockManager.acquireLock(tempDir)
        assertIs<LockResult.Acquired>(result)

        val maxClients = AppLockManager.getMaxConcurrentIpcClients()
        val allEntered = CountDownLatch(maxClients)
        val activeCount = AtomicInteger(0)
        val maxObserved = AtomicInteger(0)

        AppLockManager.setJsonRpcHandler { _, reader, _, _ ->
            val current = activeCount.incrementAndGet()
            maxObserved.accumulateAndGet(current, Math::max)
            allEntered.countDown()
            try {
                while (reader.readLine() != null) {
                    // Hold slot until server shutdown
                }
            } catch (_: Throwable) {
            } finally {
                activeCount.decrementAndGet()
            }
        }

        val port = AppLockManager.getCurrentIpcPort()!!
        val heldSockets = mutableListOf<Socket>()
        try {
            repeat(maxClients) {
                val socket = Socket(InetAddress.getLoopbackAddress(), port)
                heldSockets.add(socket)
                val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
                writer.write("{\"jsonrpc\":\"2.0\",\"id\":$it,\"method\":\"rpc.ping\"}\n")
                writer.flush()
            }
            assertTrue(allEntered.await(5, TimeUnit.SECONDS), "All $maxClients bounded IPC slots should enter")

            // Next connection exceeds bounded pool capacity and must be closed/rejected
            val extraRejected = AtomicBoolean(false)
            Socket(InetAddress.getLoopbackAddress(), port).use { extra ->
                extra.soTimeout = 2000
                try {
                    val writer = OutputStreamWriter(extra.getOutputStream(), Charsets.UTF_8)
                    val reader = BufferedReader(InputStreamReader(extra.getInputStream(), Charsets.UTF_8))
                    writer.write("{\"jsonrpc\":\"2.0\",\"id\":999,\"method\":\"rpc.ping\"}\n")
                    writer.flush()
                    extraRejected.set(reader.readLine() == null)
                } catch (_: Throwable) {
                    extraRejected.set(true)
                }
            }
            assertTrue(extraRejected.get(), "Connection beyond bounded IPC capacity ($maxClients) must be rejected/closed")
            assertTrue(maxObserved.get() <= maxClients, "Concurrent IPC worker count must not exceed $maxClients")
        } finally {
            AppLockManager.releaseLock()
            heldSockets.forEach { socket ->
                try {
                    socket.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    @Test
    fun testStaleLockReclamationBoundedRetryDoesNotOverflowStack() {
        val deadPid = findDeadPid()
        val lockFile = File(tempDir, ".lock")
        val infoFile = File(tempDir, ".lock.info")

        // Hold an active OS FileLock in this JVM while metadata advertises a dead PID;
        // previously this caused unbounded recursion -> StackOverflowError.
        RandomAccessFile(lockFile, "rw").use { raf ->
            raf.channel.lock().use {
                infoFile.writeText(
                    """{"protocolVersion":2,"pid":$deadPid,"startedAt":12345,"ownerType":"DESKTOP"}""",
                    Charsets.UTF_8
                )

                val result = AppLockManager.acquireLock(tempDir)
                assertIs<LockResult.AlreadyRunning>(
                    result,
                    "Unreclaimable locked file with dead PID must terminate bounded retries cleanly as AlreadyRunning"
                )
                assertEquals(deadPid, result.pid)
            }
        }

        // Once the FileLock is released, stale lock reclamation must succeed cleanly
        val reclaimed = AppLockManager.acquireLock(tempDir)
        assertIs<LockResult.Acquired>(reclaimed, "Unlocked stale lock with dead PID should be reclaimed cleanly")
        assertEquals(ProcessHandle.current().pid(), AppLockManager.getCurrentLockPid())
    }

    @Test
    fun testIpcServerRejectsOversizedUnauthenticatedFirstLine() {
        val result = AppLockManager.acquireLock(tempDir)
        assertIs<LockResult.Acquired>(result)

        val rpcCalled = AtomicBoolean(false)
        AppLockManager.setJsonRpcHandler { _, _, _, _ ->
            rpcCalled.set(true)
        }
        val activatedLatch = CountDownLatch(1)
        AppLockManager.setActivationHandler { activatedLatch.countDown() }

        val port = AppLockManager.getCurrentIpcPort()!!
        val startNanos = System.nanoTime()
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 2000
            val out = socket.getOutputStream()
            // Send a JSON-looking line exceeding the pre-auth first-line cap (256 KiB) terminated by newline
            val prefix = "{\"jsonrpc\":\"2.0\",\"padding\":\"".toByteArray(Charsets.UTF_8)
            val chunk = ByteArray(8192) { 'A'.code.toByte() }
            try {
                out.write(prefix)
                repeat(32) {
                    out.write(chunk)
                    out.flush()
                }
                out.write("\"}\n".toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (_: Throwable) {
                // Server closing socket mid-write is expected
            }
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val closedOrNull = try {
                reader.readLine() == null
            } catch (_: Throwable) {
                true
            }
            assertTrue(closedOrNull, "Server must reject and close connection on oversized pre-auth line")
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
        assertFalse(rpcCalled.get(), "Oversized first line must be rejected before invoking JsonRpcConnectionHandler")
        assertTrue(elapsedMs < 800L, "Oversized line should be rejected immediately rather than waiting for read timeout (elapsed=${elapsedMs}ms)")

        // Server must remain healthy and responsive for valid clients
        val running = AppLockManager.probeRunningInstance(tempDir)
        assertNotNull(running)
        assertTrue(AppLockManager.signalExistingInstance(running), "Valid IPC activation must succeed after oversized attack")
        assertTrue(activatedLatch.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun testIpcServerEnforcesTotalFirstLineDeadlineAgainstSlowloris() {
        val result = AppLockManager.acquireLock(tempDir)
        assertIs<LockResult.Acquired>(result)

        val port = AppLockManager.getCurrentIpcPort()!!
        val startNanos = System.nanoTime()
        var evictedWhileDripping = false
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            val out = socket.getOutputStream()
            // Drip 1 byte every 200ms (shorter than single-read soTimeout=1000ms) for up to 2.2 seconds.
            // Server must cut off the connection once total first-line deadline (~1000ms) elapses.
            for (i in 0 until 11) {
                try {
                    out.write('X'.code)
                    out.flush()
                } catch (_: Throwable) {
                    evictedWhileDripping = true
                    break
                }
                Thread.sleep(200)
                if (i >= 5 && AppLockManager.getActiveIpcClientCount() == 0) {
                    evictedWhileDripping = true
                    break
                }
            }
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
        assertTrue(
            evictedWhileDripping,
            "Slowloris connection dripping bytes without newline must be evicted by total first-line deadline while dripping (elapsed=${elapsedMs}ms)"
        )
    }

    @Test
    fun testReleaseLockFromInsideJsonRpcWorkerThreadDoesNotDeadlock() {
        val result = AppLockManager.acquireLock(tempDir)
        assertIs<LockResult.Acquired>(result)

        val releaseCompleted = CountDownLatch(1)
        AppLockManager.setJsonRpcHandler { _, _, writer, _ ->
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"stopping\":true}}\n")
            writer.flush()
            AppLockManager.releaseLock()
            releaseCompleted.countDown()
        }

        val port = AppLockManager.getCurrentIpcPort()!!
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 2000
            val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"system.shutdown\"}\n")
            writer.flush()
            val response = reader.readLine()
            assertTrue(response?.contains("\"stopping\":true") == true)
        }

        assertTrue(
            releaseCompleted.await(2, TimeUnit.SECONDS),
            "Calling releaseLock() from inside an IPC worker thread must not deadlock"
        )
        assertFalse(AppLockManager.isLockAcquired())
    }

    @Test
    fun testLockInfoReplacesPreexistingFileAndPreservesOwnerOnlyAclAcrossReacquire() {
        val infoFile = File(tempDir, ".lock.info")
        // Simulate pre-existing legacy .lock.info written with default inherited permissions
        infoFile.writeText("legacy-plaintext-info", Charsets.UTF_8)

        val firstAcquire = AppLockManager.acquireLock(tempDir)
        assertIs<LockResult.Acquired>(firstAcquire)

        val infoPath = infoFile.toPath()
        val fileStore = Files.getFileStore(infoPath)
        fun assertOwnerOnly() {
            if (fileStore.supportsFileAttributeView(PosixFileAttributeView::class.java)) {
                assertEquals(
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(infoPath)
                )
            } else if (fileStore.supportsFileAttributeView(AclFileAttributeView::class.java)) {
                val aclView = Files.getFileAttributeView(infoPath, AclFileAttributeView::class.java)
                assertNotNull(aclView)
                val owner = aclView.owner
                val entries = aclView.acl
                assertTrue(entries.isNotEmpty())
                assertTrue(
                    entries.all { it.principal() == owner && it.type() == AclEntryType.ALLOW },
                    "Expected strictly owner-only ACL entries for $owner, got: $entries"
                )
            }
        }
        assertOwnerOnly()

        // Preserve the strictly owner-only .lock.info by moving it to a sibling directory (preserving NTFS DACL)
        // and verify acquiring a lock directly over an existing owner-only .lock.info succeeds cleanly.
        val secondDir = File(tempDir, "reacquire_over_restricted").apply { mkdirs() }
        val restrictedCopy = File(secondDir, ".lock.info").toPath()
        Files.move(infoPath, restrictedCopy)
        AppLockManager.releaseLock()

        val secondAcquire = AppLockManager.acquireLock(secondDir)
        assertIs<LockResult.Acquired>(secondAcquire)
        assertTrue(Files.exists(restrictedCopy))
        if (fileStore.supportsFileAttributeView(PosixFileAttributeView::class.java)) {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(restrictedCopy)
            )
        } else if (fileStore.supportsFileAttributeView(AclFileAttributeView::class.java)) {
            val aclView = Files.getFileAttributeView(restrictedCopy, AclFileAttributeView::class.java)
            assertNotNull(aclView)
            assertTrue(
                aclView.acl.isNotEmpty() && aclView.acl.all { it.principal() == aclView.owner && it.type() == AclEntryType.ALLOW },
                "Replaced .lock.info must remain strictly owner-only: ${aclView.acl}"
            )
        }
    }

    @Test
    fun testJsonRpcCrlfHandshakePreservesSubsequentLinesCleanly() {
        val acquired = AppLockManager.acquireLock(tempDir, ownerType = LockOwnerType.DESKTOP)
        assertIs<LockResult.Acquired>(acquired)

        val secondLineRef = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        AppLockManager.setJsonRpcHandler { firstLine, reader, writer, _ ->
            assertEquals("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"rpc.auth\"}", firstLine)
            val secondLine = reader.readLine()
            secondLineRef.set(secondLine)
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"second\":true}}\n")
            writer.flush()
            latch.countDown()
        }

        val port = AppLockManager.getCurrentIpcPort()!!
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 2000
            val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            // Send two pipelined JSON-RPC frames separated by CRLF (\r\n)
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"rpc.auth\"}\r\n")
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"rpc.ping\"}\r\n")
            writer.flush()
            val response = reader.readLine()
            assertTrue(response?.contains("\"second\":true") == true)
        }
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"rpc.ping\"}", secondLineRef.get())
    }

    @Test
    fun testJsonRpcHandlerReceivesUnderlyingSocketForNativeTimeout() {
        val acquired = AppLockManager.acquireLock(tempDir, ownerType = LockOwnerType.DESKTOP)
        assertIs<LockResult.Acquired>(acquired)

        val receivedSocketRef = AtomicReference<Socket?>(null)
        val configuredSoTimeoutRef = AtomicReference<Int?>(null)
        val latch = CountDownLatch(1)
        AppLockManager.setJsonRpcHandler(object : AppLockManager.JsonRpcConnectionHandler {
            override fun handle(
                firstLine: String,
                reader: BufferedReader,
                writer: BufferedWriter,
                expectedToken: String
            ) {
                error("Socket-aware overload must be invoked by AppLockManager")
            }

            override fun handle(
                firstLine: String,
                reader: BufferedReader,
                writer: BufferedWriter,
                expectedToken: String,
                socket: Socket?
            ) {
                receivedSocketRef.set(socket)
                if (socket != null) {
                    socket.soTimeout = 250
                    configuredSoTimeoutRef.set(socket.soTimeout)
                }
                writer.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"socketForwarded\":true}}\n")
                writer.flush()
                latch.countDown()
            }
        })

        val port = AppLockManager.getCurrentIpcPort()!!
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 2000
            val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"rpc.authenticate\"}\n")
            writer.flush()
            val response = reader.readLine()
            assertTrue(response?.contains("\"socketForwarded\":true") == true)
        }
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertNotNull(receivedSocketRef.get(), "AppLockManager must forward non-null Socket to JsonRpcConnectionHandler")
        assertEquals(250, configuredSoTimeoutRef.get(), "Handler must be able to configure native socket.soTimeout")
    }

    private fun findDeadPid(): Long {
        var candidate = 999_999_999L
        while (ProcessHandle.of(candidate).isPresent) {
            candidate -= 17L
        }
        return candidate
    }
}
