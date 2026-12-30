package org.wip.plugintoolkit.control

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.koin.core.context.GlobalContext
import org.koin.core.qualifier.named
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginResponse
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.control.model.CapabilityRunRequest
import org.wip.plugintoolkit.control.model.FlowRunRequest
import org.wip.plugintoolkit.control.model.JobDetailDto
import org.wip.plugintoolkit.control.protocol.ToolkitErrorCode
import org.wip.plugintoolkit.control.protocol.ToolkitException
import org.wip.plugintoolkit.core.PortableSystemConfig
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.notification.NotificationType
import org.wip.plugintoolkit.core.utils.AppLockManager
import org.wip.plugintoolkit.core.utils.LockOwnerType
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.InputPort
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.model.TimingHistoryDocument
import org.wip.plugintoolkit.features.job.model.TimingSample
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.PluginRegistry
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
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

    @Test
    fun testStandaloneExecutesCapabilityAndFlowJobsWithoutGlobalContext() = runTest {
        assertNull(GlobalContext.getOrNull(), "GlobalContext must be null before standalone job/flow test")
        val config = PortableSystemConfig(tempDir.absolutePath)
        val pluginId = "org.test.standalone.runner"
        val pluginInstallDir = File(tempDir, "plugins/$pluginId").apply { mkdirs() }

        val capability = Capability(
            name = "echo_text",
            description = "Echoes input text",
            returnType = DataType.Primitive(PrimitiveType.STRING)
        )
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo(
                id = pluginId,
                name = "Standalone Runner Plugin",
                version = "1.0.0",
                description = "Test plugin for isolated Koin execution"
            ),
            capabilities = listOf(capability),
            requirements = Requirements(minMemoryMb = 64, minExecutionTimeMs = 100)
        )
        val processor = mockk<DataProcessor>(relaxed = true)
        every { processor.observeProgress() } returns null
        coEvery { processor.process(any(), any()) } answers {
            ExecutionResult.Success(PluginResponse(result = JsonPrimitive("isolated-ok")))
        }
        val entry = mockk<PluginEntry>(relaxed = true)
        every { entry.getManifest() } returns Result.success(manifest)
        every { entry.getProcessor() } returns Result.success(processor)

        PluginLoader.registerPlugin(entry, pluginInstallDir.absolutePath)
        var capturedRegistry: PluginRegistry? = null
        var capturedFlowRepo: FlowRepository? = null

        val session = ToolkitClientConnector.connectWithHooks(
            options = ConnectionOptions(
                systemConfig = config,
                mode = ConnectionMode.STANDALONE,
                initProfile = StandaloneInitProfile.PLUGINS_METADATA,
                safeMode = false
            ),
            afterKoinCreated = { koin ->
                capturedRegistry = koin.get()
                capturedFlowRepo = koin.get()
            }
        )
        try {
            assertNull(GlobalContext.getOrNull(), "GlobalContext must remain null after standalone connect")
            val registry = requireNotNull(capturedRegistry)
            val flowRepo = requireNotNull(capturedFlowRepo)

            registry.addOrUpdatePlugin(
                InstalledPlugin(
                    pkg = pluginId,
                    name = "Standalone Runner Plugin",
                    version = "1.0.0",
                    installPath = pluginInstallDir.absolutePath,
                    isEnabled = true,
                    isValidated = true,
                    isSetupCompleted = true
                )
            )

            // 1. Execute a real capability job via standalone JobManager/JobWorker without GlobalContext
            val capJob = session.client.runCapability(
                CapabilityRunRequest(
                    pkg = pluginId,
                    capabilityName = "echo_text",
                    saveResults = true
                )
            )
            val completedCapJob: JobDetailDto = withContext(Dispatchers.Default) {
                withTimeout(10_000L) {
                    var done: JobDetailDto? = null
                    while (done == null) {
                        val current = session.client.getJob(capJob.summary.id)
                        if (current.summary.status == JobStatus.Completed || current.summary.status == JobStatus.Failed) {
                            done = current
                        } else {
                            delay(20L)
                        }
                    }
                    done
                }
            }
            assertEquals(
                JobStatus.Completed,
                completedCapJob.summary.status,
                "Capability job failed without GlobalContext: ${completedCapJob.summary.errorMessage}"
            )
            assertEquals("\"isolated-ok\"", completedCapJob.result)
            assertNull(GlobalContext.getOrNull(), "Capability job execution must never populate GlobalContext")

            // 2. Execute a real flow job via standalone JobWorker/FlowEngine without GlobalContext
            val flowName = "isolated_flow"
            val inputNode = Node.FlowInputNode(
                id = 1L,
                position = Offset.Zero,
                outputs = listOf(OutputPort(id = "output_data", name = "out", dataType = DataType.Primitive(PrimitiveType.STRING))),
                defaultValue = "hello"
            )
            val capNode = Node.CapabilityNode(
                id = 2L,
                position = Offset.Zero,
                pluginInfo = manifest.plugin,
                capability = capability,
                inputs = listOf(InputPort(id = "input", name = "input", dataType = DataType.Primitive(PrimitiveType.STRING))),
                outputs = listOf(OutputPort(id = "result", name = "result", dataType = DataType.Primitive(PrimitiveType.STRING)))
            )
            val outputNode = Node.FlowOutputNode(
                id = 3L,
                position = Offset.Zero,
                inputs = listOf(InputPort(id = "input_data", name = "in", dataType = DataType.Primitive(PrimitiveType.STRING)))
            )
            flowRepo.saveFlow(
                Flow(
                    name = flowName,
                    nodes = listOf(inputNode, capNode, outputNode),
                    connections = listOf(
                        Connection(1L, "output_data", 2L, "input"),
                        Connection(2L, "result", 3L, "input_data")
                    )
                )
            )
            withContext(Dispatchers.Default) {
                withTimeout(5_000L) {
                    flowRepo.flows.first { flows -> flows.any { it.name == flowName } }
                }
            }

            val flowJob = session.client.runFlow(
                FlowRunRequest(
                    flowName = flowName,
                    saveResults = true
                )
            )
            val completedFlowJob: JobDetailDto = withContext(Dispatchers.Default) {
                withTimeout(10_000L) {
                    var done: JobDetailDto? = null
                    while (done == null) {
                        val current = session.client.getJob(flowJob.summary.id)
                        if (current.summary.status == JobStatus.Completed || current.summary.status == JobStatus.Failed) {
                            done = current
                        } else {
                            delay(20L)
                        }
                    }
                    done
                }
            }
            assertEquals(
                JobStatus.Completed,
                completedFlowJob.summary.status,
                "Flow job failed without GlobalContext: ${completedFlowJob.summary.errorMessage}"
            )
            assertTrue(
                completedFlowJob.result?.contains("isolated-ok") == true,
                "Expected flow output to contain 'isolated-ok', got: ${completedFlowJob.result}"
            )
            assertNull(GlobalContext.getOrNull(), "Flow job execution must never populate GlobalContext")
        } finally {
            session.closeAsync()
            PluginLoader.unloadAll()
        }

        assertNull(GlobalContext.getOrNull())
    }

    @Test
    fun testStandaloneCloseFlushesJobsAndWritesSettingsAtomically() = runBlocking {
        val config = PortableSystemConfig(tempDir.absolutePath)
        var capturedJobManager: JobManager? = null

        val session = ToolkitClientConnector.connectWithHooks(
            options = ConnectionOptions(
                systemConfig = config,
                mode = ConnectionMode.STANDALONE,
                initProfile = StandaloneInitProfile.MINIMAL,
                safeMode = false
            ),
            afterKoinCreated = { koin ->
                capturedJobManager = koin.get()
            }
        )
        try {
            val jm = requireNotNull(capturedJobManager)
            // Stop workers & debounce collector first so the job stays deterministically Paused
            // and can only reach jobs.json via closeAsync()'s explicit flushJobs() call.
            jm.stopAll()
            session.client.setSetting("logging.maxLogFileSizeMb", "42")
            jm.enqueueJob(
                BackgroundJob(
                    id = "cli-flush-job",
                    name = "CLI Flush Job",
                    type = JobType.Capability,
                    pluginId = "org.test.cli",
                    capabilityName = "op"
                )
            )
            jm.pauseJob("cli-flush-job")
        } finally {
            session.closeAsync()
        }

        val dataDir = File(config.getAppDataDir())
        val settingsFile = File(dataDir, config.SETTINGS_FILE_NAME)
        assertTrue(settingsFile.isFile, "settings.json must exist after closeAsync()")
        assertTrue(
            settingsFile.readText(Charsets.UTF_8).contains("\"maxLogFileSizeMb\": 42"),
            "Updated setting must be persisted atomically"
        )
        val settingsTmps = dataDir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue(settingsTmps.isEmpty(), "Expected no leftover .tmp files in data dir, found: $settingsTmps")

        val jobsDir = File(dataDir, config.JOBS_DIR_NAME)
        val jobsFile = File(jobsDir, "jobs.json")
        assertTrue(jobsFile.isFile, "jobs.json must be flushed immediately during standalone closeAsync()")
        val persistedJobs = LENIENT_JSON.decodeFromString<List<BackgroundJob>>(
            jobsFile.readText(Charsets.UTF_8)
        )
        assertTrue(
            persistedJobs.any { it.id == "cli-flush-job" && it.status == JobStatus.Paused },
            "Paused job must be persisted to jobs.json on standalone teardown, got: $persistedJobs"
        )
        val jobsTmps = jobsDir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue(jobsTmps.isEmpty(), "Expected no leftover .tmp files in jobs dir, found: $jobsTmps")
    }

    @Test
    fun testTimingHistoryLoadsUnderPluginsMetadataFlushesOnCloseAndRespectsSafeMode() = runTest {
        val config = PortableSystemConfig(tempDir.absolutePath)
        var capturedTimingRepo: TimingHistoryRepository? = null

        val session1 = ToolkitClientConnector.connectWithHooks(
            options = ConnectionOptions(
                systemConfig = config,
                mode = ConnectionMode.STANDALONE,
                initProfile = StandaloneInitProfile.PLUGINS_METADATA,
                safeMode = false
            ),
            afterKoinCreated = { koin ->
                capturedTimingRepo = koin.get()
            }
        )
        try {
            val repo = requireNotNull(capturedTimingRepo)
            assertTrue(repo.isLoaded.value, "TimingHistoryRepository must be loaded under PLUGINS_METADATA")
            repo.recordCapabilitySample(
                pluginId = "org.test.cli",
                capabilityName = "convert",
                sample = TimingSample(timestampEpochMs = 1_700_000_000_000L, durationMs = 420L)
            )
        } finally {
            session1.closeAsync()
        }

        val timingFile = File(File(config.getAppDataDir(), config.JOBS_DIR_NAME), config.TIMING_HISTORY_FILE_NAME)
        assertTrue(timingFile.isFile, "timing_history.json must be flushed during standalone closeAsync()")
        val persisted = LENIENT_JSON.decodeFromString(
            TimingHistoryDocument.serializer(),
            timingFile.readText(Charsets.UTF_8)
        )
        assertEquals(
            420L,
            persisted.capabilities[TimingHistoryRepository.capabilityKey("org.test.cli", "convert")]?.single()?.durationMs
        )

        // Second session under PLUGINS_METADATA loads existing history cleanly
        var reloadedRepo: TimingHistoryRepository? = null
        val session2 = ToolkitClientConnector.connectWithHooks(
            options = ConnectionOptions(
                systemConfig = config,
                mode = ConnectionMode.STANDALONE,
                initProfile = StandaloneInitProfile.PLUGINS_METADATA,
                safeMode = false
            ),
            afterKoinCreated = { koin ->
                reloadedRepo = koin.get()
            }
        )
        try {
            val repo = requireNotNull(reloadedRepo)
            assertTrue(repo.isLoaded.value)
            assertEquals(420L, repo.getCapabilitySamples("org.test.cli", "convert").single().durationMs)
            // Clearing via ToolkitClient persists cleanly under PLUGINS_METADATA.
            session2.client.clearTimeEstimates()
            assertTrue(repo.getCapabilitySamples("org.test.cli", "convert").isEmpty())
        } finally {
            session2.closeAsync()
        }

        val afterClear = LENIENT_JSON.decodeFromString(
            TimingHistoryDocument.serializer(),
            timingFile.readText(Charsets.UTF_8)
        )
        assertTrue(afterClear.capabilities.isEmpty(), "clearTimeEstimates() must persist cleared capabilities map")

        // Safe-mode session must suppress disk reads/writes for timing history
        var safeRepo: TimingHistoryRepository? = null
        val safeSession = ToolkitClientConnector.connectWithHooks(
            options = ConnectionOptions(
                systemConfig = config,
                mode = ConnectionMode.STANDALONE,
                initProfile = StandaloneInitProfile.PLUGINS_METADATA,
                safeMode = true
            ),
            afterKoinCreated = { koin ->
                safeRepo = koin.get()
            }
        )
        try {
            val repo = requireNotNull(safeRepo)
            assertTrue(repo.isLoaded.value)
            assertTrue(
                repo.getCapabilitySamples("org.test.cli", "convert").isEmpty(),
                "Safe-mode session must not read persisted timing_history.json"
            )
            repo.recordCapabilitySample(
                pluginId = "org.test.safe",
                capabilityName = "noop",
                sample = TimingSample(timestampEpochMs = 2L, durationMs = 10L)
            )
        } finally {
            safeSession.closeAsync()
        }

        val afterSafe = LENIENT_JSON.decodeFromString(
            TimingHistoryDocument.serializer(),
            timingFile.readText(Charsets.UTF_8)
        )
        assertNull(
            afterSafe.capabilities[TimingHistoryRepository.capabilityKey("org.test.safe", "noop")],
            "Safe-mode session must not write timing_history.json"
        )
    }

    private companion object {
        val LENIENT_JSON = Json { ignoreUnknownKeys = true }
    }
}
