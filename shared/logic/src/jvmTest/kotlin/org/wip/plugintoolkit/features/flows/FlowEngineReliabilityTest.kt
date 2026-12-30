package org.wip.plugintoolkit.features.flows

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import kotlinx.serialization.json.JsonPrimitive
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.PluginContext
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginResponse
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.core.utils.DefaultSemanticRegistry
import org.wip.plugintoolkit.core.utils.SemanticRegistry
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.job.logic.DefaultSystemNodeExecutorRegistry
import org.wip.plugintoolkit.features.job.logic.FlowEngine
import org.wip.plugintoolkit.features.job.logic.FlowExecutionFailureException
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.plugin.logic.PluginLifecycleCoordinator
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.JobSettings
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FlowEngineReliabilityTest : JobWorkerFlowTestBase() {

    @Test
    fun testMissingSubFlowFileFailsExplicitlyInsteadOfSilentlyReturningNull() = runTest {
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val manager = JobManager(backgroundScope, settingsRepo)
        val mockPluginManager = mockk<PluginManager>(relaxed = true)
        val mockLifecycle = mockk<PluginLifecycleCoordinator>(relaxed = true)

        stopKoin()
        startKoin {
            modules(module {
                single<SettingsPersistence> { persistence }
                single { settingsRepo }
                single { mockPluginManager }
                single { mockLifecycle }
                single<SemanticRegistry> { DefaultSemanticRegistry() }
            })
        }

        val subFlowNode = Node.SubFlowNode(
            id = 10L,
            position = Offset.Zero,
            flowName = "does_not_exist_subflow",
            inputs = emptyList(),
            outputs = listOf(OutputPort("out", "out", DataType.Primitive(PrimitiveType.STRING)))
        )
        val outputNode = createOutputNode(20L, "final_out", DataType.Primitive(PrimitiveType.STRING))
        val flow = Flow(
            name = "parent_with_missing_subflow",
            nodes = listOf(subFlowNode, outputNode),
            connections = listOf(Connection(10L, "out", 20L, "input_data"))
        )
        val job = BackgroundJob(
            id = "missing-subflow-job",
            name = "Missing Subflow Job",
            type = JobType.Flow,
            pluginId = "system",
            capabilityName = flow.name
        )

        val engine = FlowEngine(
            manager,
            DefaultSystemNodeExecutorRegistry(DefaultSemanticRegistry()),
            mockPluginManager,
            mockLifecycle,
            backgroundScope
        )

        val ex = assertFailsWith<FlowExecutionFailureException> {
            engine.executeSubFlowRecursively(flow, job, persistence.getSettingsDir())
        }
        assertTrue(
            ex.message.contains("Subflow file not found: does_not_exist_subflow"),
            "Expected explicit missing subflow failure, got: ${ex.message}"
        )
        manager.stopAll()
    }

    @Test
    fun testMissingPluginLockStateDefaultsToEmptyMapInsteadOfFoldingOtherPlugins() = runTest {
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        val manager = JobManager(backgroundScope, settingsRepo)

        val locksFlow = MutableStateFlow(
            mapOf("unrelated-plugin" to mapOf("gpu_ready" to true))
        )
        val mockPluginManager = mockk<PluginManager>(relaxed = true)
        val mockContext = mockk<PluginContext>(relaxed = true)
        every { mockPluginManager.pluginLocksState } returns locksFlow
        every { mockPluginManager.loadPluginSettings("locked-plugin") } returns PluginSettingsStore(emptyMap())
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any(), any(), any()) } returns mockContext
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any(), any()) } returns mockContext
        val mockLifecycle = mockk<PluginLifecycleCoordinator>(relaxed = true)

        stopKoin()
        startKoin {
            modules(module {
                single<SettingsPersistence> { persistence }
                single { settingsRepo }
                single { mockPluginManager }
                single { mockLifecycle }
                single<SemanticRegistry> { DefaultSemanticRegistry() }
            })
        }

        mockkObject(PluginLoader)
        val mockEntry = mockk<PluginEntry>(relaxed = true)
        val mockProcessor = mockk<DataProcessor>(relaxed = true)
        val lockedCapability = Capability(
            name = "gpu_task",
            description = "Requires gpu_ready lock",
            returnType = DataType.Primitive(PrimitiveType.STRING),
            requiredLocks = listOf("gpu_ready")
        )
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo("locked-plugin", "Locked Plugin", "1.0.0", "Test"),
            capabilities = listOf(lockedCapability),
            requirements = Requirements(128, 1000)
        )
        every { PluginLoader.getPluginById("locked-plugin") } returns mockEntry
        every { mockEntry.getManifest() } returns Result.success(manifest)
        every { mockEntry.getProcessor() } returns Result.success(mockProcessor)
        coEvery { mockProcessor.process(any(), any()) } returns ExecutionResult.Success(
            PluginResponse(JsonPrimitive("gpu-done"))
        )

        val capNode = Node.CapabilityNode(
            id = 1L,
            position = Offset.Zero,
            pluginInfo = manifest.plugin,
            capability = lockedCapability,
            inputs = emptyList(),
            outputs = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.STRING)))
        )
        val outputNode = createOutputNode(2L, "out", DataType.Primitive(PrimitiveType.STRING))
        val flow = Flow(
            name = "lock_isolation_flow",
            nodes = listOf(capNode, outputNode),
            connections = listOf(Connection(1L, "result", 2L, "input_data"))
        )
        val job = BackgroundJob(
            id = "lock-isolation-job",
            name = "Lock Isolation Job",
            type = JobType.Flow,
            pluginId = "system",
            capabilityName = flow.name
        )

        val engine = FlowEngine(
            manager,
            DefaultSystemNodeExecutorRegistry(DefaultSemanticRegistry()),
            mockPluginManager,
            mockLifecycle,
            backgroundScope
        )

        // With locked-plugin absent from pluginLocksState, it MUST NOT inherit unrelated-plugin's gpu_ready=true
        val ex = assertFailsWith<FlowExecutionFailureException> {
            engine.executeSubFlowRecursively(flow, job, persistence.getSettingsDir())
        }
        assertTrue(
            ex.message.contains("is locked") && ex.message.contains("gpu_ready"),
            "Expected locked capability failure, got: ${ex.message}"
        )

        // Once locked-plugin itself publishes gpu_ready=true, execution must succeed
        locksFlow.value = mapOf(
            "unrelated-plugin" to mapOf("gpu_ready" to true),
            "locked-plugin" to mapOf("gpu_ready" to true)
        )
        val outputs = engine.executeSubFlowRecursively(flow, job, persistence.getSettingsDir())
        assertEquals("gpu-done", outputs["out"])
        manager.stopAll()
    }

    @Test
    fun testCapabilityNodeTimeoutWithTransientRetriesExhaustedFailsWithTimeout() = runTest {
        val realScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val persistence = FakeSettingsPersistence()
            persistence.settings = AppSettings(
                jobs = JobSettings(
                    maxConcurrentJobs = 1,
                    pluginTimeoutMs = 40L,
                    enableTransientRetries = true,
                    maxRetries = 1
                )
            )
            val settingsRepo = SettingsRepository(persistence, realScope)
            settingsRepo.isLoaded.first { it }
            val manager = JobManager(realScope, settingsRepo)
            manager.stopAll()

            val mockPluginManager = mockk<PluginManager>(relaxed = true)
            val mockContext = mockk<PluginContext>(relaxed = true)
            every { mockPluginManager.pluginLocksState } returns MutableStateFlow(emptyMap())
            every { mockPluginManager.loadPluginSettings("retry-plugin") } returns PluginSettingsStore(emptyMap())
            every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any(), any(), any()) } returns mockContext
            every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any(), any()) } returns mockContext
            val mockLifecycle = mockk<PluginLifecycleCoordinator>(relaxed = true)

            stopKoin()
            startKoin {
                modules(module {
                    single<SettingsPersistence> { persistence }
                    single { settingsRepo }
                    single { mockPluginManager }
                    single { mockLifecycle }
                    single<SemanticRegistry> { DefaultSemanticRegistry() }
                })
            }

            mockkObject(PluginLoader)
            val mockEntry = mockk<PluginEntry>(relaxed = true)
            val mockProcessor = mockk<DataProcessor>(relaxed = true)
            val attempts = AtomicInteger(0)
            val slowCap = Capability(
                name = "slow_node_cap",
                description = "Times out",
                returnType = DataType.Primitive(PrimitiveType.STRING)
            )
            val manifest = PluginManifest(
                manifestVersion = "1.0",
                plugin = PluginInfo("retry-plugin", "Retry Plugin", "1.0.0", "Test"),
                capabilities = listOf(slowCap),
                requirements = Requirements(128, 1000)
            )
            every { PluginLoader.getPluginById("retry-plugin") } returns mockEntry
            every { mockEntry.getManifest() } returns Result.success(manifest)
            every { mockEntry.getProcessor() } returns Result.success(mockProcessor)
            coEvery { mockProcessor.process(any(), any()) } coAnswers {
                attempts.incrementAndGet()
                delay(10_000L)
                ExecutionResult.Success(PluginResponse(JsonPrimitive("late")))
            }

            val capNode = Node.CapabilityNode(
                id = 1L,
                position = Offset.Zero,
                pluginInfo = manifest.plugin,
                capability = slowCap,
                inputs = emptyList(),
                outputs = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.STRING)))
            )
            val outputNode = createOutputNode(2L, "out", DataType.Primitive(PrimitiveType.STRING))
            val flow = Flow(
                name = "timeout_retry_flow",
                nodes = listOf(capNode, outputNode),
                connections = listOf(Connection(1L, "result", 2L, "input_data"))
            )
            val job = BackgroundJob(
                id = "timeout-retry-job",
                name = "Timeout Retry Job",
                type = JobType.Flow,
                pluginId = "system",
                capabilityName = flow.name
            )

            val engine = FlowEngine(
                manager,
                DefaultSystemNodeExecutorRegistry(DefaultSemanticRegistry()),
                mockPluginManager,
                mockLifecycle,
                realScope
            )

            val ex = withContext(Dispatchers.Default) {
                assertFailsWith<FlowExecutionFailureException> {
                    engine.executeSubFlowRecursively(flow, job, persistence.getSettingsDir())
                }
            }
            assertEquals(2, attempts.get(), "Expected initial attempt + 1 retry before exhaustion")
            assertTrue(
                ex.message.contains("Timed out", ignoreCase = true),
                "Expected TimeoutCancellationException details on exhaustion, got: ${ex.message}"
            )
        } finally {
            realScope.cancel()
        }
    }

    @Test
    fun testCancelledExecuteFlowJobUnregistersHandleUnderNonCancellable() = runTest {
        val persistence = FakeSettingsPersistence()
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        settingsRepo.isLoaded.first { it }
        val manager = spyk(JobManager(backgroundScope, settingsRepo))
        manager.stopAll()

        val mockPluginManager = mockk<PluginManager>(relaxed = true)
        val mockContext = mockk<PluginContext>(relaxed = true)
        every { mockPluginManager.pluginLocksState } returns MutableStateFlow(emptyMap())
        every { mockPluginManager.loadPluginSettings("cancel-flow-plugin") } returns PluginSettingsStore(emptyMap())
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any(), any(), any()) } returns mockContext
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any(), any()) } returns mockContext
        val mockLifecycle = mockk<PluginLifecycleCoordinator>(relaxed = true)

        stopKoin()
        startKoin {
            modules(module {
                single<SettingsPersistence> { persistence }
                single { settingsRepo }
                single { mockPluginManager }
                single { mockLifecycle }
                single<SemanticRegistry> { DefaultSemanticRegistry() }
            })
        }

        mockkObject(PluginLoader)
        val mockEntry = mockk<PluginEntry>(relaxed = true)
        val mockProcessor = mockk<DataProcessor>(relaxed = true)
        val enteredCap = CompletableDeferred<Unit>()
        val waitCap = Capability(
            name = "wait_cap",
            description = "Waits until cancelled",
            returnType = DataType.Primitive(PrimitiveType.STRING)
        )
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo("cancel-flow-plugin", "Cancel Flow Plugin", "1.0.0", "Test"),
            capabilities = listOf(waitCap),
            requirements = Requirements(128, 1000)
        )
        every { PluginLoader.getPluginById("cancel-flow-plugin") } returns mockEntry
        every { mockEntry.getManifest() } returns Result.success(manifest)
        every { mockEntry.getProcessor() } returns Result.success(mockProcessor)
        coEvery { mockProcessor.process(any(), any()) } coAnswers {
            enteredCap.complete(Unit)
            delay(60_000L)
            ExecutionResult.Success(PluginResponse(JsonPrimitive("never")))
        }

        val capNode = Node.CapabilityNode(
            id = 1L,
            position = Offset.Zero,
            pluginInfo = manifest.plugin,
            capability = waitCap,
            inputs = emptyList(),
            outputs = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.STRING)))
        )
        val outputNode = createOutputNode(2L, "out", DataType.Primitive(PrimitiveType.STRING))
        val flow = Flow(
            name = "cancel_unregister_flow",
            nodes = listOf(capNode, outputNode),
            connections = listOf(Connection(1L, "result", 2L, "input_data"))
        )

        val appDataDir = persistence.getSettingsDir()
        val flowFile = Path("$appDataDir/flows/${flow.name}.json")
        flowFile.parent?.let { parent ->
            if (!SystemFileSystem.exists(parent)) SystemFileSystem.createDirectories(parent)
        }
        SystemFileSystem.sink(flowFile).buffered().use {
            it.writeString(json.encodeToString(Flow.serializer(), flow))
        }

        val job = BackgroundJob(
            id = "cancel-unregister-job",
            name = "Cancel Unregister Job",
            type = JobType.Flow,
            pluginId = "system",
            capabilityName = flow.name
        )
        manager.enqueueJob(job)
        val running = manager.waitForNextJob()

        val engine = FlowEngine(
            manager,
            DefaultSystemNodeExecutorRegistry(DefaultSemanticRegistry()),
            mockPluginManager,
            mockLifecycle,
            backgroundScope
        )

        withContext(Dispatchers.Default) {
            val runner = launch {
                engine.executeFlowJob(running)
            }
            withTimeout(5_000L) { enteredCap.await() }
            runner.cancelAndJoin()
        }

        coVerify(atLeast = 1) { manager.unregisterJobHandle(job.id) }
    }

    @Test
    fun testFlowCompletionLogsCompactInfoSummaryAndCappedDebugPayload() = runTest {
        val persistence = FakeSettingsPersistence()
        persistence.settings = persistence.settings.copy(
            jobs = persistence.settings.jobs.copy(maxLogLineLength = 250)
        )
        val settingsRepo = SettingsRepository(persistence, backgroundScope)
        settingsRepo.isLoaded.first { it }
        val manager = JobManager(backgroundScope, settingsRepo)
        val mockPluginManager = mockk<PluginManager>(relaxed = true)
        val mockContext = mockk<PluginContext>(relaxed = true)
        val mockLifecycle = mockk<PluginLifecycleCoordinator>(relaxed = true)

        every { mockPluginManager.pluginLocksState } returns MutableStateFlow(emptyMap())
        every { mockPluginManager.loadPluginSettings(any()) } returns PluginSettingsStore(emptyMap())
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any(), any(), any()) } returns mockContext
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any(), any()) } returns mockContext

        stopKoin()
        startKoin {
            modules(module {
                single<SettingsPersistence> { persistence }
                single { settingsRepo }
                single { mockPluginManager }
                single { mockLifecycle }
                single<SemanticRegistry> { DefaultSemanticRegistry() }
            })
        }

        val largeOutput = "BIGDATA_".repeat(800) // 6,400 chars
        val cap = Capability("emitBig", "Emit big payload", returnType = DataType.Primitive(PrimitiveType.STRING))
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo("big.plugin", "Big Plugin", "1.0.0", "Test"),
            capabilities = listOf(cap),
            requirements = Requirements(128, 1000)
        )
        val mockProcessor = mockk<DataProcessor>()
        val mockEntry = mockk<PluginEntry>(relaxed = true)
        every { mockEntry.getManifest() } returns Result.success(manifest)
        every { mockEntry.getProcessor() } returns Result.success(mockProcessor)

        mockkObject(PluginLoader)
        every { PluginLoader.getPluginById("big.plugin") } returns mockEntry
        every { PluginLoader.getPluginInstallPath("big.plugin") } returns persistence.getSettingsDir()
        coEvery { mockProcessor.process(any(), any()) } returns ExecutionResult.Success(
            PluginResponse(JsonPrimitive(largeOutput))
        )

        val capNode = Node.CapabilityNode(
            id = 1L,
            position = Offset.Zero,
            pluginInfo = manifest.plugin,
            capability = cap,
            inputs = emptyList(),
            outputs = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.STRING)))
        )
        val outputNode = createOutputNode(2L, "big_out", DataType.Primitive(PrimitiveType.STRING))
        val flow = Flow(
            name = "big_output_flow",
            nodes = listOf(capNode, outputNode),
            connections = listOf(Connection(1L, "result", 2L, "input_data"))
        )

        val appDataDir = persistence.getSettingsDir()
        val flowFile = Path("$appDataDir/flows/${flow.name}.json")
        flowFile.parent?.let { parent ->
            if (!SystemFileSystem.exists(parent)) SystemFileSystem.createDirectories(parent)
        }
        SystemFileSystem.sink(flowFile).buffered().use {
            it.writeString(json.encodeToString(Flow.serializer(), flow))
        }

        val job = BackgroundJob(
            id = "big-output-job",
            name = "Big Output Job",
            type = JobType.Flow,
            pluginId = "system",
            capabilityName = flow.name
        )
        manager.enqueueJob(job)
        val running = manager.waitForNextJob()

        val captured = mutableListOf<Pair<Severity, String>>()
        val captureWriter = object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                synchronized(captured) {
                    captured.add(severity to message)
                }
            }
        }
        val previousWriters = Logger.config.logWriterList
        val previousMinSeverity = Logger.config.minSeverity
        Logger.setLogWriters(listOf(captureWriter))
        Logger.setMinSeverity(Severity.Debug)

        try {
            val engine = FlowEngine(
                manager,
                DefaultSystemNodeExecutorRegistry(DefaultSemanticRegistry()),
                mockPluginManager,
                mockLifecycle,
                backgroundScope
            )
            engine.executeFlowJob(running)

            val infoSuccessLog = captured.single {
                it.first == Severity.Info && it.second.contains("Flow executed successfully.")
            }.second
            assertTrue(infoSuccessLog.contains("Output keys: 1"))
            assertTrue(infoSuccessLog.contains("bytes"))
            assertTrue(
                infoSuccessLog.length < 400,
                "INFO completion log must be a compact summary, not a raw finalJson dump (len=${infoSuccessLog.length})"
            )

            val debugPayloadLog = captured.single {
                it.first == Severity.Debug && it.second.contains("Flow final output payload:")
            }.second
            assertTrue(debugPayloadLog.contains("... [truncated"))
            assertTrue(
                debugPayloadLog.length < 400,
                "DEBUG payload log must remain capped to maxLogLineLength (len=${debugPayloadLog.length})"
            )

            // Full result must still be preserved on the completed job itself
            val ended = manager.endedJobs.value.single { it.id == job.id }
            assertTrue(ended.result?.contains(largeOutput) == true)
        } finally {
            Logger.setLogWriters(previousWriters)
            Logger.setMinSeverity(previousMinSeverity)
            manager.stopAll()
        }
    }
}
