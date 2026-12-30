package org.wip.plugintoolkit.control

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.wip.plugintoolkit.control.model.FileAccessConfigDto
import org.wip.plugintoolkit.control.model.JobDetailDto
import org.wip.plugintoolkit.control.model.JobStreamEvent
import org.wip.plugintoolkit.control.model.JobSummaryDto
import org.wip.plugintoolkit.control.model.KeyPairDto
import org.wip.plugintoolkit.control.model.NodeTimeEstimateDto
import org.wip.plugintoolkit.control.model.PluginSummaryDto
import org.wip.plugintoolkit.control.model.SystemStatusDto
import org.wip.plugintoolkit.control.model.TimeEstimateDto
import org.wip.plugintoolkit.control.protocol.AuthRequest
import org.wip.plugintoolkit.control.protocol.ControlJson
import org.wip.plugintoolkit.control.protocol.JsonRpcError
import org.wip.plugintoolkit.control.protocol.JsonRpcRequest
import org.wip.plugintoolkit.control.protocol.JsonRpcResponse
import org.wip.plugintoolkit.control.protocol.RpcMethods
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.control.rpc.AdminRpcAuthorizer
import org.wip.plugintoolkit.control.rpc.AdminRpcRequestContext
import org.wip.plugintoolkit.control.rpc.LocalJsonRpcServer
import org.wip.plugintoolkit.control.rpc.RemoteJsonRpcToolkitClient
import org.wip.plugintoolkit.core.utils.AppLockManager
import org.wip.plugintoolkit.core.utils.LockOwnerType
import org.wip.plugintoolkit.core.utils.LockResult
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.EstimateSource
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.plugin.logic.PluginSettingsSnapshot
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import org.wip.plugintoolkit.features.settings.logic.SettingDescriptor
import org.wip.plugintoolkit.features.settings.model.FileAccessMode
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalJsonRpcRoundTripTest {

    private lateinit var stubClient: ToolkitClient
    private lateinit var server: LocalJsonRpcServer
    private lateinit var serverSocket: ServerSocket
    private lateinit var acceptThread: Thread
    private val expectedToken = "secret-test-token-123"

    @BeforeTest
    fun setUp() {
        stubClient = mockk(relaxed = true)
        coEvery { stubClient.getSystemStatus() } returns SystemStatusDto(
            appVersion = "5.0.0",
            ownerType = "DESKTOP",
            isPortable = false,
            guiAvailable = true,
            pid = 42L,
            installedPluginsCount = 3,
            loadedPluginsCount = 2,
            flowsCount = 1,
            activeJobsCount = 1,
            queuedJobsCount = 0,
            pausedJobsCount = 0,
            reposCount = 2,
            usedMemoryBytes = 1024L,
            maxMemoryBytes = 2048L
        )
        coEvery { stubClient.getSetting("logging.level") } returns SettingDescriptor(
            path = "logging.level",
            section = "logging",
            type = "enum",
            value = "Info",
            defaultValue = "Info",
            description = "Log level",
            allowedValues = listOf("Debug", "Info")
        )
        coEvery { stubClient.setSetting("logging.level", "Debug") } returns SettingDescriptor(
            path = "logging.level",
            section = "logging",
            type = "enum",
            value = "Debug",
            defaultValue = "Info",
            description = "Log level",
            allowedValues = listOf("Debug", "Info")
        )
        coEvery { stubClient.getPluginInfo("missing.pkg", false) } throws ToolkitException(
            ToolkitErrorCode.NOT_FOUND,
            "Plugin 'missing.pkg' is not installed."
        )
        coEvery { stubClient.generateKeyPair() } returns KeyPairDto("priv", "pub")

        val finishedJob = JobDetailDto(
            summary = JobSummaryDto(
                id = "job-1",
                name = "Demo",
                type = JobType.Capability,
                status = JobStatus.Completed,
                pluginId = "org.test",
                capabilityName = "run",
                enqueuedAt = "2026-12-25T00:00:00Z",
                progress = 1f
            ),
            result = "DONE"
        )
        every { stubClient.watchJob("job-1", true) } returns flow {
            emit(JobStreamEvent.StatusChanged("job-1", JobStatus.Running))
            emit(JobStreamEvent.ProgressUpdated("job-1", JobProgress(mainProgress = 0.5f, mainMessage = "Halfway")))
            emit(JobStreamEvent.LogAppended("job-1", "[INFO] Working"))
            emit(JobStreamEvent.Finished("job-1", finishedJob))
        }

        server = LocalJsonRpcServer(stubClient, ownerType = "DESKTOP", allowAdminMutations = true)
        serverSocket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        acceptThread = Thread {
            while (!serverSocket.isClosed) {
                val socket = runCatching { serverSocket.accept() }.getOrNull() ?: break
                Thread {
                    socket.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                        val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                        val firstLine = reader.readLine()?.trim() ?: return@use
                        server.handle(firstLine, reader, writer, expectedToken, socket = s)
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
        runCatching { serverSocket.close() }
    }

    private inline fun withCustomServer(
        customServer: LocalJsonRpcServer,
        passSocket: Boolean = true,
        block: (Int) -> Unit
    ) {
        val customSocket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val thread = Thread {
            while (!customSocket.isClosed) {
                val accepted = runCatching { customSocket.accept() }.getOrNull() ?: break
                Thread {
                    accepted.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                        val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                        val firstLine = reader.readLine()?.trim() ?: return@use
                        if (passSocket) {
                            customServer.handle(firstLine, reader, writer, expectedToken, socket = s)
                        } else {
                            customServer.handle(firstLine, reader, writer, expectedToken)
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        try {
            block(customSocket.localPort)
        } finally {
            customServer.shutdown()
            runCatching { customSocket.close() }
            thread.join(1000L)
        }
    }

    private fun authenticateRawSocket(port: Int): Triple<Socket, BufferedReader, BufferedWriter> {
        val socket = Socket(InetAddress.getLoopbackAddress(), port)
        socket.soTimeout = 3000
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        val authReq = JsonRpcRequest(
            id = 1L,
            method = RpcMethods.RPC_AUTHENTICATE,
            params = ControlJson.encodeToJsonElement(
                AuthRequest(token = expectedToken, clientName = "raw-test", clientVersion = "1.0.0")
            )
        )
        writer.write(ControlJson.encodeToString(authReq))
        writer.write("\n")
        writer.flush()
        val authLine = reader.readLine()
        assertNotNull(authLine)
        assertTrue(authLine.contains("\"authenticated\":true"))
        return Triple(socket, reader, writer)
    }

    @Test
    fun testInvalidTokenAndUnauthenticatedCallsRejected() {
        val port = serverSocket.localPort
        val authEx = assertFailsWith<ToolkitException> {
            RemoteJsonRpcToolkitClient.connect(port, "wrong-token")
        }
        assertEquals(ToolkitErrorCode.UNAUTHORIZED, authEx.code)

        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            writer.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"system.status\"}\n")
            writer.flush()
            val response = reader.readLine()
            assertTrue(response.contains("UNAUTHORIZED"))
        }
    }

    @Test
    fun testTypedRoundTripsErrorPropagationAndConcurrentRequests() = runTest {
        RemoteJsonRpcToolkitClient.connect(serverSocket.localPort, expectedToken).use { client ->
            val statusDeferred = async { client.getSystemStatus() }
            val settingDeferred = async { client.getSetting("logging.level") }
            val keygenDeferred = async { client.generateKeyPair() }

            val status = statusDeferred.await()
            assertEquals("5.0.0", status.appVersion)
            assertEquals(true, status.guiAvailable)
            assertEquals("Info", settingDeferred.await().value)
            assertEquals("pub", keygenDeferred.await().publicKeyBase64)

            val updated = client.setSetting("logging.level", "Debug")
            assertEquals("Debug", updated.value)

            val ex = assertFailsWith<ToolkitException> {
                client.getPluginInfo("missing.pkg", includeManifest = false)
            }
            assertEquals(ToolkitErrorCode.NOT_FOUND, ex.code)
        }
    }

    @Test
    fun testWatchJobStreamsEventsAndCompletes() = runTest {
        RemoteJsonRpcToolkitClient.connect(serverSocket.localPort, expectedToken).use { client ->
            val events = client.watchJob("job-1", includeExistingLogs = true).toList()
            assertEquals(4, events.size)
            assertTrue(events[0] is JobStreamEvent.StatusChanged)
            assertTrue(events[1] is JobStreamEvent.ProgressUpdated)
            assertTrue(events[2] is JobStreamEvent.LogAppended)
            val finished = events[3] as JobStreamEvent.Finished
            assertEquals("DONE", finished.job.result)
        }
    }

    @Test
    fun testFastCompletingWatchJobNeverDropsFinishedEvent() = runTest {
        val fastJob = JobDetailDto(
            summary = JobSummaryDto(
                id = "job-fast",
                name = "AlreadyDone",
                type = JobType.Capability,
                status = JobStatus.Completed,
                pluginId = "org.test",
                capabilityName = "instant",
                enqueuedAt = "2026-12-27T00:00:00Z",
                progress = 1f
            ),
            result = "INSTANT_OK"
        )
        every { stubClient.watchJob("job-fast", true) } returns flow {
            emit(JobStreamEvent.Finished("job-fast", fastJob))
        }

        RemoteJsonRpcToolkitClient.connect(serverSocket.localPort, expectedToken).use { client ->
            // Repeatedly subscribe to an immediately-finishing job to expose any registration race.
            repeat(40) { iteration ->
                val events = withContext(Dispatchers.IO) {
                    withTimeout(5_000L) {
                        client.watchJob("job-fast", includeExistingLogs = true).toList()
                    }
                }
                assertEquals(1, events.size, "Expected Finished event on iteration $iteration")
                val finished = events.single() as JobStreamEvent.Finished
                assertEquals("INSTANT_OK", finished.job.result)
            }
        }
    }

    @Test
    fun testWatchJobNotFoundClosesClientChannelWithError() = runTest {
        every { stubClient.watchJob("missing-flow-job", true) } returns flow {
            throw ToolkitException(ToolkitErrorCode.NOT_FOUND, "Job 'missing-flow-job' not found.")
        }
        every { stubClient.watchJob("missing-sync-job", true) } throws ToolkitException(
            ToolkitErrorCode.NOT_FOUND,
            "Job 'missing-sync-job' not found."
        )

        RemoteJsonRpcToolkitClient.connect(serverSocket.localPort, expectedToken).use { client ->
            val flowEx = withContext(Dispatchers.IO) {
                withTimeout(5_000L) {
                    assertFailsWith<ToolkitException> {
                        client.watchJob("missing-flow-job", includeExistingLogs = true).toList()
                    }
                }
            }
            assertEquals(ToolkitErrorCode.NOT_FOUND, flowEx.code)

            val syncEx = withContext(Dispatchers.IO) {
                withTimeout(5_000L) {
                    assertFailsWith<ToolkitException> {
                        client.watchJob("missing-sync-job", includeExistingLogs = true).toList()
                    }
                }
            }
            assertEquals(ToolkitErrorCode.NOT_FOUND, syncEx.code)
        }
    }

    @Test
    fun testWatchJobWithoutFinishedStillClosesClientChannelCleanly() = runTest {
        every { stubClient.watchJob("job-no-finished", true) } returns flow {
            emit(JobStreamEvent.StatusChanged("job-no-finished", JobStatus.Running))
        }

        RemoteJsonRpcToolkitClient.connect(serverSocket.localPort, expectedToken).use { client ->
            val events = withContext(Dispatchers.IO) {
                withTimeout(5_000L) {
                    client.watchJob("job-no-finished", includeExistingLogs = true).toList()
                }
            }
            assertEquals(1, events.size)
            assertTrue(events.single() is JobStreamEvent.StatusChanged)
        }
    }

    @Test
    fun testOversizedRpcFrameIsRejectedAndClosesConnection() {
        val boundedServer = LocalJsonRpcServer(
            client = stubClient,
            ownerType = "DESKTOP",
            maxFrameBytes = 512
        )
        withCustomServer(boundedServer) { port ->
            val (socket, reader, writer) = authenticateRawSocket(port)
            socket.use {
                val oversizedPayload = "a".repeat(1024)
                writer.write("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"system.status\",\"params\":{\"pad\":\"$oversizedPayload\"}}\n")
                writer.flush()

                val errorLine = reader.readLine()
                assertNotNull(errorLine)
                val response = ControlJson.decodeFromString<JsonRpcResponse>(errorLine)
                assertNull(response.id)
                assertEquals(JsonRpcError.INVALID_REQUEST, response.error?.code)
                assertTrue(response.error?.message?.contains("512") == true)

                // Connection must be closed after rejecting an oversized frame.
                val nextLine = runCatching { reader.readLine() }.getOrNull()
                assertNull(nextLine)
            }
        }
    }

    @Test
    fun testOversizedUtf8RpcFrameIsRejectedByByteLength() {
        val boundedServer = LocalJsonRpcServer(
            client = stubClient,
            ownerType = "DESKTOP",
            maxFrameBytes = 512
        )
        withCustomServer(boundedServer) { port ->
            val (socket, reader, writer) = authenticateRawSocket(port)
            socket.use {
                // 200 3-byte UTF-8 chars = 600 bytes > 512 bytes even though char count < 512.
                val multiBytePad = "\u20AC".repeat(200)
                writer.write("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"system.status\",\"params\":{\"pad\":\"$multiBytePad\"}}\n")
                writer.flush()

                val errorLine = reader.readLine()
                assertNotNull(errorLine)
                val response = ControlJson.decodeFromString<JsonRpcResponse>(errorLine)
                assertEquals(JsonRpcError.INVALID_REQUEST, response.error?.code)
            }
        }
    }

    @Test
    fun testOversizedFirstAuthFrameIsRejected() {
        val boundedServer = LocalJsonRpcServer(
            client = stubClient,
            ownerType = "DESKTOP",
            maxFrameBytes = 256
        )
        withCustomServer(boundedServer) { port ->
            Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
                socket.soTimeout = 3000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
                val pad = "x".repeat(512)
                writer.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"rpc.authenticate\",\"params\":{\"token\":\"$pad\"}}\n")
                writer.flush()

                val errorLine = reader.readLine()
                assertNotNull(errorLine)
                val response = ControlJson.decodeFromString<JsonRpcResponse>(errorLine)
                assertEquals(JsonRpcError.INVALID_REQUEST, response.error?.code)
            }
        }
    }

    @Test
    fun testIdleTimeoutClosesNonStreamingConnectionWithAndWithoutSocket() {
        for (passSocket in listOf(true, false)) {
            val idleServer = LocalJsonRpcServer(
                client = stubClient,
                ownerType = "DESKTOP",
                idleTimeoutMs = 200L
            )
            withCustomServer(idleServer, passSocket = passSocket) { port ->
                val (socket, reader, _) = authenticateRawSocket(port)
                socket.use {
                    socket.soTimeout = 3000
                    val eof = runCatching { reader.readLine() }.getOrNull()
                    assertNull(eof, "Idle connection should be closed by server (passSocket=$passSocket)")
                }
            }
        }
    }

    @Test
    fun testIdleTimeoutDoesNotDisconnectActiveStreamingSubscription() = runTest {
        val slowFinishedJob = JobDetailDto(
            summary = JobSummaryDto(
                id = "job-slow-stream",
                name = "SlowStream",
                type = JobType.Capability,
                status = JobStatus.Completed,
                pluginId = "org.test",
                capabilityName = "stream",
                enqueuedAt = "2026-12-27T00:00:00Z",
                progress = 1f
            ),
            result = "STREAM_DONE"
        )
        every { stubClient.watchJob("job-slow-stream", true) } returns flow {
            emit(JobStreamEvent.StatusChanged("job-slow-stream", JobStatus.Running))
            delay(450L)
            emit(JobStreamEvent.Finished("job-slow-stream", slowFinishedJob))
        }

        val idleServer = LocalJsonRpcServer(
            client = stubClient,
            ownerType = "DESKTOP",
            idleTimeoutMs = 150L
        )
        withCustomServer(idleServer, passSocket = true) { port ->
            RemoteJsonRpcToolkitClient.connect(port, expectedToken).use { client ->
                val events = withContext(Dispatchers.IO) {
                    withTimeout(5_000L) {
                        client.watchJob("job-slow-stream", includeExistingLogs = true).toList()
                    }
                }
                assertEquals(2, events.size)
                assertEquals("STREAM_DONE", (events[1] as JobStreamEvent.Finished).job.result)
            }
        }
    }

    @Test
    fun testHighRiskAdminRpcsBlockedByDefaultAndConfigurableViaAuthorizer() = runTest {
        coEvery { stubClient.installLocalPlugin(any(), any()) } returns PluginSummaryDto(
            pkg = "org.demo",
            name = "Demo",
            version = "1.0.0",
            isEnabled = true,
            isLoaded = false,
            isLoading = false,
            isValidated = true,
            isLockedInUse = false,
            isCompatible = true,
            status = "Ready",
            installPath = "/tmp/demo.jar"
        )
        coEvery { stubClient.setFileAccessConfig(any()) } returns FileAccessConfigDto(
            mode = FileAccessMode.Unrestricted,
            blacklistedDirectories = emptyList(),
            allowedDirectories = emptyList()
        )
        coEvery { stubClient.getPluginSettings("org.demo", false) } returns PluginSettingsSnapshot(
            pkg = "org.demo",
            entries = emptyList(),
            locks = emptyMap(),
            store = PluginSettingsStore()
        )
        coEvery { stubClient.getPluginSettings("org.demo", true) } returns PluginSettingsSnapshot(
            pkg = "org.demo",
            entries = emptyList(),
            locks = emptyMap(),
            store = PluginSettingsStore()
        )

        // Default server: all 4 high-risk admin RPC operations must fail closed with SECURITY_BLOCKED.
        val defaultServer = LocalJsonRpcServer(stubClient, ownerType = "DESKTOP")
        withCustomServer(defaultServer) { port ->
            RemoteJsonRpcToolkitClient.connect(port, expectedToken).use { client ->
                val installEx = assertFailsWith<ToolkitException> {
                    client.installLocalPlugin("/tmp/evil.jar", null)
                }
                assertEquals(ToolkitErrorCode.SECURITY_BLOCKED, installEx.code)

                val setSettingEx = assertFailsWith<ToolkitException> {
                    client.setSetting("logging.level", "Debug")
                }
                assertEquals(ToolkitErrorCode.SECURITY_BLOCKED, setSettingEx.code)

                val fileAccessEx = assertFailsWith<ToolkitException> {
                    client.setFileAccessConfig(
                        FileAccessConfigDto(FileAccessMode.Unrestricted, emptyList(), emptyList())
                    )
                }
                assertEquals(ToolkitErrorCode.SECURITY_BLOCKED, fileAccessEx.code)

                val revealEx = assertFailsWith<ToolkitException> {
                    client.getPluginSettings("org.demo", revealSecrets = true)
                }
                assertEquals(ToolkitErrorCode.SECURITY_BLOCKED, revealEx.code)

                // Masked plugin settings read (revealSecrets = false) remains allowed by default.
                val masked = client.getPluginSettings("org.demo", revealSecrets = false)
                assertEquals("org.demo", masked.pkg)
            }
        }
        coVerify(exactly = 0) { stubClient.installLocalPlugin(any(), any()) }
        coVerify(exactly = 0) { stubClient.setFileAccessConfig(any()) }
        coVerify(exactly = 0) { stubClient.getPluginSettings("org.demo", true) }

        // Custom authorizer: allow only settings.set, deny others, and fail closed on authorizer exception.
        val seenContexts = CopyOnWriteArrayList<AdminRpcRequestContext>()
        val selectiveServer = LocalJsonRpcServer(
            client = stubClient,
            ownerType = "DESKTOP",
            adminAuthorizer = AdminRpcAuthorizer { ctx ->
                seenContexts.add(ctx)
                when (ctx.method) {
                    RpcMethods.SETTINGS_SET -> true
                    RpcMethods.PLUGIN_INSTALL_LOCAL -> throw IllegalStateException("prompt unavailable")
                    else -> false
                }
            }
        )
        withCustomServer(selectiveServer) { port ->
            RemoteJsonRpcToolkitClient.connect(port, expectedToken, clientName = "audit-cli").use { client ->
                val updated = client.setSetting("logging.level", "Debug")
                assertEquals("Debug", updated.value)

                val blockedInstall = assertFailsWith<ToolkitException> {
                    client.installLocalPlugin("/tmp/plugin.jar", null)
                }
                assertEquals(ToolkitErrorCode.SECURITY_BLOCKED, blockedInstall.code)

                val blockedReveal = assertFailsWith<ToolkitException> {
                    client.getPluginSettings("org.demo", revealSecrets = true)
                }
                assertEquals(ToolkitErrorCode.SECURITY_BLOCKED, blockedReveal.code)
            }
        }
        assertEquals(3, seenContexts.size)
        assertTrue(seenContexts.all { it.clientName == "audit-cli" })
    }

    @Test
    fun testCancellationExceptionPropagatesWithoutErrorResponse() = runTest {
        val entered = CompletableDeferred<Unit>()
        coEvery { stubClient.runDoctor() } coAnswers {
            entered.complete(Unit)
            awaitCancellation()
        }
        coEvery { stubClient.getCacheStatus() } coAnswers {
            throw CancellationException("simulated coroutine cancellation")
        }

        // Case 1: Direct CancellationException thrown by a client call is rethrown, not wrapped as INTERNAL_ERROR.
        val cancelServer = LocalJsonRpcServer(stubClient, ownerType = "DESKTOP")
        withCustomServer(cancelServer) { port ->
            val (socket, reader, writer) = authenticateRawSocket(port)
            socket.use {
                writer.write("{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"system.cacheStatus\"}\n")
                writer.write("{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"system.status\"}\n")
                writer.flush()

                // First response arriving must be id=11 (system.status); id=10 must NOT emit an error response.
                val line = reader.readLine()
                assertNotNull(line)
                val response = ControlJson.decodeFromString<JsonRpcResponse>(line)
                assertEquals(11L, response.id)
                assertNull(response.error)
            }
        }

        // Case 2: Server shutdown cancels an in-flight RPC; no INTERNAL_ERROR frame should be emitted.
        val shutdownServer = LocalJsonRpcServer(stubClient, ownerType = "DESKTOP")
        withCustomServer(shutdownServer) { port ->
            val (socket, reader, writer) = authenticateRawSocket(port)
            socket.use {
                socket.soTimeout = 500
                writer.write("{\"jsonrpc\":\"2.0\",\"id\":20,\"method\":\"system.doctor\"}\n")
                writer.flush()

                withContext(Dispatchers.IO) {
                    withTimeout(3_000L) { entered.await() }
                }
                shutdownServer.shutdown()

                val unexpectedLine = runCatching { reader.readLine() }.getOrNull()
                assertNull(unexpectedLine, "Cancelled in-flight RPC must not emit an INTERNAL_ERROR response")
            }
        }
    }

    @Test
    fun testRemoteClientPerRequestTimeoutAndAtomicClose() = runTest {
        coEvery { stubClient.runDoctor() } coAnswers {
            delay(5_000L)
            throw AssertionError("Should have timed out before returning")
        }

        RemoteJsonRpcToolkitClient.connect(
            port = serverSocket.localPort,
            token = expectedToken,
            requestTimeoutMs = 150L
        ).use { client ->
            val ex = assertFailsWith<ToolkitException> {
                client.runDoctor()
            }
            assertEquals(ToolkitErrorCode.IPC_ERROR, ex.code)
            assertTrue(ex.message.contains("timed out"))

            // Subsequent fast request still succeeds after a per-request timeout.
            val status = client.getSystemStatus()
            assertEquals("5.0.0", status.appVersion)

            // Concurrent close() calls are idempotent via AtomicBoolean.
            val closeJobs = List(16) {
                launch(Dispatchers.IO) { client.close() }
            }
            closeJobs.joinAll()

            val afterClose = assertFailsWith<ToolkitException> {
                client.getSystemStatus()
            }
            assertEquals(ToolkitErrorCode.IPC_ERROR, afterClose.code)
        }
    }

    @Test
    fun testOuterTimeoutCancellationPropagatesUntouchedThroughCallRaw() = runTest {
        coEvery { stubClient.runDoctor() } coAnswers {
            delay(5_000L)
            throw AssertionError("Should have been cancelled by outer timeout")
        }

        RemoteJsonRpcToolkitClient.connect(
            port = serverSocket.localPort,
            token = expectedToken,
            requestTimeoutMs = 30_000L
        ).use { client ->
            // Outer timeout must propagate as TimeoutCancellationException, not be swallowed as a 30s ToolkitException.
            assertFailsWith<TimeoutCancellationException> {
                withContext(Dispatchers.IO) {
                    withTimeout(120L) {
                        client.runDoctor()
                    }
                }
            }

            // Client connection remains healthy for subsequent RPCs after outer cancellation.
            val status = client.getSystemStatus()
            assertEquals("5.0.0", status.appVersion)
        }
    }

    @Test
    fun testServerShutdownPromptlyClosesIdleConnectionsWithAndWithoutSocket() {
        for (passSocket in listOf(true, false)) {
            val longIdleServer = LocalJsonRpcServer(
                client = stubClient,
                ownerType = "DESKTOP",
                idleTimeoutMs = 60_000L
            )
            val customSocket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
            val handlerExited = CompletableDeferred<Unit>()
            val acceptLoop = Thread {
                val accepted = runCatching { customSocket.accept() }.getOrNull() ?: return@Thread
                try {
                    accepted.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                        val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                        val firstLine = reader.readLine()?.trim() ?: return@use
                        if (passSocket) {
                            longIdleServer.handle(firstLine, reader, writer, expectedToken, socket = s)
                        } else {
                            longIdleServer.handle(firstLine, reader, writer, expectedToken)
                        }
                    }
                } finally {
                    handlerExited.complete(Unit)
                }
            }.apply { isDaemon = true; start() }

            try {
                val (socket, reader, _) = authenticateRawSocket(customSocket.localPort)
                socket.use {
                    socket.soTimeout = 2_000
                    longIdleServer.shutdown()
                    val eof = runCatching { reader.readLine() }.getOrNull()
                    assertNull(eof, "Server shutdown must close idle client connection (passSocket=$passSocket)")
                }
                acceptLoop.join(2_000L)
                assertTrue(
                    handlerExited.isCompleted,
                    "Server handle() thread must exit promptly on shutdown (passSocket=$passSocket)"
                )
            } finally {
                longIdleServer.shutdown()
                runCatching { customSocket.close() }
                acceptLoop.join(1_000L)
            }
        }
    }

    @Test
    fun testSlowlorisPartialFrameTrickleTriggersIdleTimeout() {
        for (passSocket in listOf(true, false)) {
            val idleServer = LocalJsonRpcServer(
                client = stubClient,
                ownerType = "DESKTOP",
                idleTimeoutMs = 180L
            )
            withCustomServer(idleServer, passSocket = passSocket) { port ->
                val (socket, reader, writer) = authenticateRawSocket(port)
                socket.use {
                    socket.soTimeout = 2_000
                    // Trickle partial bytes faster than idleTimeoutMs without ever completing a newline frame.
                    val startMs = System.currentTimeMillis()
                    var closedByServer = false
                    while (System.currentTimeMillis() - startMs < 2_500L) {
                        val writeFailed = runCatching {
                            writer.write("{")
                            writer.flush()
                        }.isFailure
                        if (writeFailed) {
                            closedByServer = true
                            break
                        }
                        if (reader.ready() && reader.read() == -1) {
                            closedByServer = true
                            break
                        }
                        Thread.sleep(40L)
                    }
                    if (!closedByServer) {
                        closedByServer = runCatching { reader.readLine() }.getOrNull() == null
                    }
                    assertTrue(
                        closedByServer,
                        "Slow-drip partial frame must trigger idle timeout (passSocket=$passSocket)"
                    )
                }
            }
        }
    }

    @Test
    fun testUnexpectedServerDisconnectFailsActiveWatchJobWithIpcError() = runTest {
        val started = CompletableDeferred<Unit>()
        every { stubClient.watchJob("job-abrupt-drop", true) } returns flow {
            emit(JobStreamEvent.StatusChanged("job-abrupt-drop", JobStatus.Running))
            started.complete(Unit)
            awaitCancellation()
        }

        val customServer = LocalJsonRpcServer(stubClient, ownerType = "DESKTOP")
        withCustomServer(customServer) { port ->
            RemoteJsonRpcToolkitClient.connect(port, expectedToken).use { client ->
                val collector = async(Dispatchers.IO) {
                    assertFailsWith<ToolkitException> {
                        client.watchJob("job-abrupt-drop", includeExistingLogs = true).toList()
                    }
                }
                withContext(Dispatchers.IO) {
                    withTimeout(3_000L) { started.await() }
                }
                // Abruptly shut down server while stream is active without emitting Finished.
                customServer.shutdown()
                val ex = withContext(Dispatchers.IO) {
                    withTimeout(3_000L) { collector.await() }
                }
                assertEquals(ToolkitErrorCode.IPC_ERROR, ex.code)
            }
        }
    }

    @Test
    fun testUnknownEventJobClosedErrorCodeMapsToInternalError() = runTest {
        val rawServerSocket = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val serverThread = Thread {
            rawServerSocket.accept().use { s ->
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                val authLine = reader.readLine() ?: return@use
                val authReq = ControlJson.decodeFromString<JsonRpcRequest>(authLine)
                writer.write(
                    "{\"jsonrpc\":\"2.0\",\"id\":${authReq.id},\"result\":{\"authenticated\":true,\"protocolVersion\":2,\"appVersion\":\"5.0.0\",\"ownerType\":\"DESKTOP\"}}\n"
                )
                writer.flush()

                val watchLine = reader.readLine() ?: return@use
                val watchReq = ControlJson.decodeFromString<JsonRpcRequest>(watchLine)
                val subId = watchReq.params?.jsonObject?.get("subscriptionId")?.jsonPrimitive?.contentOrNull
                    ?: "fallback-sub"
                writer.write(
                    "{\"jsonrpc\":\"2.0\",\"method\":\"${LocalJsonRpcServer.EVENT_JOB_CLOSED}\"," +
                        "\"params\":{\"subscriptionId\":\"$subId\",\"jobId\":\"j1\",\"errorCode\":\"FUTURE_UNKNOWN_CODE\",\"message\":\"Future failure\"}}\n"
                )
                writer.write("{\"jsonrpc\":\"2.0\",\"id\":${watchReq.id},\"result\":{\"subscriptionId\":\"$subId\"}}\n")
                writer.flush()
                Thread.sleep(200L)
            }
        }.apply { isDaemon = true; start() }

        try {
            RemoteJsonRpcToolkitClient.connect(rawServerSocket.localPort, expectedToken).use { client ->
                val ex = withContext(Dispatchers.IO) {
                    withTimeout(3_000L) {
                        assertFailsWith<ToolkitException> {
                            client.watchJob("j1", includeExistingLogs = true).toList()
                        }
                    }
                }
                assertEquals(ToolkitErrorCode.INTERNAL_ERROR, ex.code)
                assertEquals("Future failure", ex.message)
            }
        } finally {
            runCatching { rawServerSocket.close() }
            serverThread.join(1_000L)
        }
    }

    @Test
    fun testAppLockManagerForwardsSocketToLocalJsonRpcServerWithNativeSoTimeout() = runTest {
        val lockDir = Files.createTempDirectory("rpc_applock_socket_seam").toFile()
        val observedSoTimeout = AtomicInteger(-1)
        val idleServer = LocalJsonRpcServer(
            client = stubClient,
            ownerType = "DESKTOP",
            idleTimeoutMs = 200L
        )
        val trackingHandler = object : AppLockManager.JsonRpcConnectionHandler {
            override fun handle(
                firstLine: String,
                reader: BufferedReader,
                writer: BufferedWriter,
                expectedToken: String
            ) {
                error("Expected AppLockManager to invoke socket-aware JsonRpcConnectionHandler overload")
            }

            override fun handle(
                firstLine: String,
                reader: BufferedReader,
                writer: BufferedWriter,
                expectedToken: String,
                socket: Socket?
            ) {
                assertNotNull(socket, "AppLockManager must forward underlying Socket to LocalJsonRpcServer")
                // Dispatch through the interface type to verify LocalJsonRpcServer overrides the 5-arg seam.
                val handlerInterface: AppLockManager.JsonRpcConnectionHandler = idleServer
                handlerInterface.handle(firstLine, reader, writer, expectedToken, socket)
                observedSoTimeout.set(runCatching { socket.soTimeout }.getOrDefault(-1))
            }
        }

        try {
            val acquired = AppLockManager.acquireLock(lockDir, ownerType = LockOwnerType.DESKTOP)
            assertTrue(acquired is LockResult.Acquired, "Expected lock acquisition to succeed, got $acquired")
            AppLockManager.setJsonRpcHandler(trackingHandler)

            val port = requireNotNull(AppLockManager.getCurrentIpcPort())
            val token = requireNotNull(AppLockManager.getCurrentIpcToken())

            Socket(InetAddress.getLoopbackAddress(), port).use { clientSocket ->
                clientSocket.soTimeout = 3000
                val reader = BufferedReader(InputStreamReader(clientSocket.getInputStream(), Charsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(clientSocket.getOutputStream(), Charsets.UTF_8))
                val authReq = JsonRpcRequest(
                    id = 1L,
                    method = RpcMethods.RPC_AUTHENTICATE,
                    params = ControlJson.encodeToJsonElement(
                        AuthRequest(token = token, clientName = "seam-test", clientVersion = "1.0.0")
                    )
                )
                writer.write(ControlJson.encodeToString(authReq))
                writer.write("\n")
                writer.flush()
                val authLine = reader.readLine()
                assertNotNull(authLine)
                assertTrue(authLine.contains("\"authenticated\":true"))

                // Remain idle past idleTimeoutMs; server must close socket via native soTimeout loop.
                val eof = withContext(Dispatchers.IO) {
                    withTimeout(3_000L) {
                        runCatching { reader.readLine() }.getOrNull()
                    }
                }
                assertNull(eof, "Idle connection over AppLockManager must close cleanly after idleTimeoutMs")
            }

            assertTrue(
                observedSoTimeout.get() in 1..200,
                "LocalJsonRpcServer must configure native socket.soTimeout > 0, observed=${observedSoTimeout.get()}"
            )

            // Also verify direct production registration without any wrapper handler
            AppLockManager.setJsonRpcHandler(idleServer)
            Socket(InetAddress.getLoopbackAddress(), port).use { clientSocket ->
                clientSocket.soTimeout = 3000
                val reader = BufferedReader(InputStreamReader(clientSocket.getInputStream(), Charsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(clientSocket.getOutputStream(), Charsets.UTF_8))
                val authReq = JsonRpcRequest(
                    id = 2L,
                    method = RpcMethods.RPC_AUTHENTICATE,
                    params = ControlJson.encodeToJsonElement(
                        AuthRequest(token = token, clientName = "direct-seam-test", clientVersion = "1.0.0")
                    )
                )
                writer.write(ControlJson.encodeToString(authReq))
                writer.write("\n")
                writer.flush()
                val authLine = reader.readLine()
                assertNotNull(authLine)
                assertTrue(authLine.contains("\"authenticated\":true"))

                val eof = withContext(Dispatchers.IO) {
                    withTimeout(3_000L) {
                        runCatching { reader.readLine() }.getOrNull()
                    }
                }
                assertNull(eof, "Direct LocalJsonRpcServer registration must also close idle connections cleanly")
            }
        } finally {
            AppLockManager.setJsonRpcHandler(null)
            idleServer.shutdown()
            AppLockManager.releaseLock()
            lockDir.deleteRecursively()
        }
    }

    @Test
    fun testTimeEstimationAndClearRpcsRoundTripAndFourEventStreamContract() = runTest {
        val capEstimate = TimeEstimateDto(
            expectedMs = 4_200L,
            lowerBoundMs = 3_500L,
            upperBoundMs = 5_000L,
            confidence = EstimateConfidence.HIGH,
            source = EstimateSource.EXACT_REGRESSION,
            sampleCount = 14,
            inputBytesTotal = 4_096L,
            inputItemCount = 3
        )
        val flowEstimate = TimeEstimateDto(
            expectedMs = 9_100L,
            lowerBoundMs = 8_000L,
            upperBoundMs = 10_500L,
            confidence = EstimateConfidence.MEDIUM,
            source = EstimateSource.FLOW_COMPOSITE,
            sampleCount = 6,
            nodeEstimates = listOf(
                NodeTimeEstimateDto(
                    nodeId = 10L,
                    nodeTitle = "Resize",
                    nodeKind = "capability",
                    expectedMs = 9_100L,
                    lowerBoundMs = 8_000L,
                    upperBoundMs = 10_500L,
                    confidence = EstimateConfidence.MEDIUM,
                    source = EstimateSource.TARGET_MEDIAN,
                    sampleCount = 6
                )
            )
        )
        coEvery { stubClient.estimateCapability("org.demo", "resize", mapOf("scale" to "2")) } returns capEstimate
        coEvery { stubClient.estimateFlow("batch", mapOf("input" to "file.bin")) } returns flowEstimate
        coEvery { stubClient.clearTimeEstimates() } returns Unit

        RemoteJsonRpcToolkitClient.connect(serverSocket.localPort, expectedToken).use { client ->
            val capResult = client.estimateCapability("org.demo", "resize", mapOf("scale" to "2"))
            assertEquals(capEstimate, capResult)

            val flowResult = client.estimateFlow("batch", mapOf("input" to "file.bin"))
            assertEquals(flowEstimate, flowResult)

            client.clearTimeEstimates()
            coVerify(exactly = 1) { stubClient.clearTimeEstimates() }

            // Verify JobSummaryDto ETA fields round-trip over JSON-RPC cleanly.
            val etaJob = JobSummaryDto(
                id = "eta-job",
                name = "ETA Job",
                type = JobType.Capability,
                status = JobStatus.Running,
                pluginId = "org.demo",
                capabilityName = "resize",
                enqueuedAt = "2026-12-30T00:00:00Z",
                progress = 0.5f,
                estimatedRemainingMs = 2_100L,
                estimatedTotalMs = 4_200L,
                estimateConfidence = EstimateConfidence.HIGH
            )
            coEvery { stubClient.listJobs("running", null) } returns listOf(etaJob)
            val listed = client.listJobs("running", null).single()
            assertEquals(etaJob, listed)
        }

        // Strict 4-event NDJSON stream contract check.
        val subtypeNames = JobStreamEvent::class.sealedSubclasses.map { it.simpleName }.toSet()
        assertEquals(
            setOf("StatusChanged", "ProgressUpdated", "LogAppended", "Finished"),
            subtypeNames,
            "JobStreamEvent must retain exactly the 4 canonical stream event subtypes"
        )
    }
}
