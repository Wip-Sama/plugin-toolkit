package org.wip.plugintoolkit.control

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.wip.plugintoolkit.control.model.JobDetailDto
import org.wip.plugintoolkit.control.model.JobStreamEvent
import org.wip.plugintoolkit.control.model.JobSummaryDto
import org.wip.plugintoolkit.control.model.KeyPairDto
import org.wip.plugintoolkit.control.model.SystemStatusDto
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.control.rpc.LocalJsonRpcServer
import org.wip.plugintoolkit.control.rpc.RemoteJsonRpcToolkitClient
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.settings.logic.SettingDescriptor
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

        server = LocalJsonRpcServer(stubClient, ownerType = "DESKTOP")
        serverSocket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        acceptThread = Thread {
            while (!serverSocket.isClosed) {
                val socket = runCatching { serverSocket.accept() }.getOrNull() ?: break
                Thread {
                    socket.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                        val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                        val firstLine = reader.readLine()?.trim() ?: return@use
                        server.handle(firstLine, reader, writer, expectedToken)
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
}
