package org.wip.plugintoolkit.features.job.logic

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.ParameterMetadata
import org.wip.plugintoolkit.api.ParameterRole
import org.wip.plugintoolkit.api.PluginContext
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PluginRequest
import org.wip.plugintoolkit.api.PluginResponse
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.core.PortableSystemConfig
import org.wip.plugintoolkit.core.utils.DefaultSemanticRegistry
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.InputPort
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.flows.model.SubflowPortMapping
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.model.PluginSettingsStore
import org.wip.plugintoolkit.features.settings.logic.JvmSettingsPersistence
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

class JobActiveDurationAndTimingTest {

    private lateinit var tempDir: File
    private lateinit var testScope: CoroutineScope

    private val flowJson = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("job_active_duration_timing_test").toFile()
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @AfterTest
    fun tearDown() {
        runBlocking {
            testScope.cancel()
        }
        PluginLoader.unloadAll()
        unmockkAll()
        tempDir.deleteRecursively()
    }

    private fun saveFlowFile(appDataDir: String, flow: Flow) {
        val safeName = flow.name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val flowsDir = File(appDataDir, "flows").apply { mkdirs() }
        val file = File(flowsDir, "$safeName.json")
        Files.writeString(file.toPath(), flowJson.encodeToString(Flow.serializer(), flow), StandardCharsets.UTF_8)
    }

    @Test
    fun testPauseResumeAndPauseCancelTrackActiveDurationExcludingIdleTime() = runBlocking {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, testScope)
        val manager = JobManager(testScope, settingsRepo)
        // Stop background workers so we drive exact state transitions deterministically
        manager.stopAll()

        // 1. Pause -> Resume -> Complete accumulates active segments without idle paused gap
        val job1 = BackgroundJob(
            id = "job-active-1",
            name = "Active Segment Job",
            type = JobType.Capability,
            pluginId = "org.test",
            capabilityName = "op"
        )
        manager.enqueueJob(job1)
        val claimed1 = manager.waitForNextJob()
        val firstStartedAt = assertNotNull(claimed1.startedAt)
        assertNotNull(claimed1.currentSegmentStartedAt)

        delay(80L)
        assertTrue(manager.tryPauseJob(job1.id, JsonPrimitive("step-1")))
        val paused1 = assertNotNull(manager.jobs.value.find { it.id == job1.id })
        val prePauseActiveMs = paused1.accumulatedActiveMs
        assertTrue(prePauseActiveMs >= 60L, "Expected pre-pause active duration >= 60ms, got ${prePauseActiveMs}ms")
        assertNull(paused1.currentSegmentStartedAt)

        // Idle while paused for 250ms — must NOT be counted in totalDurationMs
        delay(250L)

        manager.resumeJob(job1.id)
        val claimed2 = manager.waitForNextJob()
        assertEquals(firstStartedAt, claimed2.startedAt, "Resuming a paused job must preserve original startedAt")
        assertEquals(prePauseActiveMs, claimed2.accumulatedActiveMs)
        assertNotNull(claimed2.currentSegmentStartedAt)

        delay(80L)
        assertTrue(manager.tryCompleteJob(job1.id, "done"))

        val completed1 = assertNotNull(manager.endedJobs.value.find { it.id == job1.id })
        val totalActiveMs = assertNotNull(completed1.executionMetrics?.totalDurationMs)
        assertTrue(
            totalActiveMs >= prePauseActiveMs + 60L,
            "Expected active duration ($totalActiveMs ms) to include both pre-pause ($prePauseActiveMs ms) and post-resume segments"
        )
        assertTrue(
            totalActiveMs < prePauseActiveMs + 220L,
            "Expected active duration ($totalActiveMs ms) to exclude the 250ms paused idle window"
        )
        assertNull(completed1.currentSegmentStartedAt)

        // 2. Pause -> Cancel excludes paused idle time
        val job2 = BackgroundJob(
            id = "job-pause-cancel",
            name = "Pause Cancel Job",
            type = JobType.Capability,
            pluginId = "org.test",
            capabilityName = "op"
        )
        manager.enqueueJob(job2)
        manager.waitForNextJob()
        delay(70L)
        assertTrue(manager.tryPauseJob(job2.id, JsonPrimitive("paused-state")))
        val paused2Ms = assertNotNull(manager.jobs.value.find { it.id == job2.id }?.accumulatedActiveMs)
        assertTrue(paused2Ms >= 50L)

        delay(250L) // Idle paused time that must NOT leak into cancelled totalDurationMs
        manager.cancelJob(job2.id)
        val cancelled2 = assertNotNull(manager.endedJobs.value.find { it.id == job2.id })
        assertEquals(JobStatus.Cancelled, cancelled2.status)
        assertEquals(
            paused2Ms,
            cancelled2.executionMetrics?.totalDurationMs,
            "Cancelling a paused job must keep only pre-pause active time and zero paused idle time"
        )

        // 3. Queued -> Cancel yields 0ms active duration despite queued wait time
        val job3 = BackgroundJob(
            id = "job-queued-cancel",
            name = "Queued Cancel Job",
            type = JobType.Capability,
            pluginId = "org.test",
            capabilityName = "op"
        )
        manager.enqueueJob(job3)
        delay(120L)
        manager.cancelJob(job3.id)
        val cancelled3 = assertNotNull(manager.endedJobs.value.find { it.id == job3.id })
        assertEquals(0L, cancelled3.executionMetrics?.totalDurationMs)

        // 4. Multi-pause cycle: Pause -> Resume -> Pause -> Resume -> Complete excludes BOTH paused idle windows
        val job4 = BackgroundJob(
            id = "job-multi-pause",
            name = "Multi Pause Job",
            type = JobType.Capability,
            pluginId = "org.test",
            capabilityName = "op"
        )
        manager.enqueueJob(job4)
        manager.waitForNextJob()
        delay(60L)
        assertTrue(manager.tryPauseJob(job4.id, JsonPrimitive("ckpt-1")))
        val seg1Ms = assertNotNull(manager.jobs.value.find { it.id == job4.id }?.accumulatedActiveMs)
        delay(200L) // Idle window 1

        manager.resumeJob(job4.id)
        manager.waitForNextJob()
        delay(60L)
        assertTrue(manager.tryPauseJob(job4.id, JsonPrimitive("ckpt-2")))
        val seg12Ms = assertNotNull(manager.jobs.value.find { it.id == job4.id }?.accumulatedActiveMs)
        assertTrue(seg12Ms >= seg1Ms + 40L, "Second active segment must accumulate onto first")
        assertTrue(seg12Ms < seg1Ms + 180L, "First paused idle window must not leak into accumulatedActiveMs")
        delay(200L) // Idle window 2

        manager.resumeJob(job4.id)
        manager.waitForNextJob()
        delay(60L)
        assertTrue(manager.tryCompleteJob(job4.id, "multi-done"))
        val completed4 = assertNotNull(manager.endedJobs.value.find { it.id == job4.id })
        val total4Ms = assertNotNull(completed4.executionMetrics?.totalDurationMs)
        assertTrue(total4Ms >= seg12Ms + 40L, "Third active segment must accumulate onto prior segments")
        assertTrue(total4Ms < seg12Ms + 180L, "Second paused idle window must not leak into totalDurationMs")

        // 5. Pause -> Fail -> Resume -> Complete accumulates active segments while excluding both idle gaps
        val job5 = BackgroundJob(
            id = "job-pause-fail-resume",
            name = "Pause Fail Resume Job",
            type = JobType.Capability,
            pluginId = "org.test",
            capabilityName = "op"
        )
        manager.enqueueJob(job5)
        manager.waitForNextJob()
        delay(60L)
        assertTrue(manager.tryFailJob(job5.id, "transient crash", resumeState = JsonPrimitive("fail-ckpt")))
        val failed5 = assertNotNull(manager.endedJobs.value.find { it.id == job5.id })
        val preFailMs = assertNotNull(failed5.executionMetrics?.totalDurationMs)
        assertTrue(preFailMs >= 40L)
        delay(220L) // Failed idle gap

        manager.resumeJob(job5.id)
        manager.waitForNextJob()
        delay(60L)
        assertTrue(manager.tryCompleteJob(job5.id, "recovered"))
        val completed5 = assertNotNull(manager.endedJobs.value.find { it.id == job5.id })
        val total5Ms = assertNotNull(completed5.executionMetrics?.totalDurationMs)
        assertTrue(total5Ms >= preFailMs + 40L, "Post-failure resumed segment must accumulate onto pre-failure active time")
        assertTrue(total5Ms < preFailMs + 190L, "Failed idle gap must not leak into resumed totalDurationMs")
    }

    @Test
    fun testCapabilityTimingSamplesRecordedStrictlyOnVerifiedSuccess() = runBlocking {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, testScope)
        val timingRepo = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = testScope,
            saveDebounceMs = 20L
        )
        timingRepo.awaitLoaded()

        val mockPluginManager = mockk<PluginManager>(relaxed = true)
        val mockPluginContext = mockk<PluginContext>(relaxed = true)
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any(), any(), any()) } returns mockPluginContext
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any(), any()) } returns mockPluginContext
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any()) } returns mockPluginContext
        every { mockPluginManager.loadPluginSettings(any()) } returns PluginSettingsStore()

        val inputFile = File(tempDir, "sample_input.dat").apply { writeBytes(ByteArray(320)) }
        val capability = Capability(
            name = "compress",
            description = "Compress input",
            returnType = DataType.Primitive(PrimitiveType.STRING),
            parameters = mapOf(
                "src" to ParameterMetadata(
                    description = "Input file",
                    type = DataType.Primitive(PrimitiveType.STRING),
                    role = ParameterRole.INPUT_LOCATION
                ),
                "level" to ParameterMetadata(
                    description = "Compression level",
                    type = DataType.Primitive(PrimitiveType.INT),
                    defaultValue = JsonPrimitive(5)
                )
            )
        )
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo("org.test.strict", "Strict Plugin", "2.1.0", "desc"),
            requirements = Requirements(64, 10),
            capabilities = listOf(capability)
        )

        mockkObject(PluginLoader)
        val mockPluginEntry = mockk<PluginEntry>(relaxed = true)
        val mockProcessor = mockk<DataProcessor>(relaxed = true)
        every { mockProcessor.observeProgress() } returns null
        every { PluginLoader.getPluginById("org.test.strict") } returns mockPluginEntry
        every { mockPluginEntry.getManifest() } returns Result.success(manifest)
        every { mockPluginEntry.getProcessor() } returns Result.success(mockProcessor)

        val nextResult = AtomicInteger(0)
        val cancelGate = CompletableDeferred<Unit>()
        coEvery { mockProcessor.process(any(), any()) } coAnswers {
            when (nextResult.get()) {
                0 -> ExecutionResult.Error("Simulated failure")
                1 -> ExecutionResult.Paused(JsonPrimitive("checkpoint"))
                2 -> {
                    cancelGate.complete(Unit)
                    delay(10_000L)
                    ExecutionResult.Success(PluginResponse(JsonPrimitive("never")))
                }
                else -> {
                    delay(25L)
                    ExecutionResult.Success(PluginResponse(JsonPrimitive("ok")))
                }
            }
        }

        val workerDeps = JobWorkerDependencies(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            timingHistoryRepository = timingRepo,
            semanticRegistry = DefaultSemanticRegistry(),
            pluginManagerProvider = { mockPluginManager }
        )
        val manager = JobManager(testScope, settingsRepo, workerDependencies = workerDeps)

        try {
            val baseParams = mapOf(
                "src" to JsonPrimitive(inputFile.absolutePath),
                "level" to JsonPrimitive(7)
            )

            // 1. Error attempt -> NO timing sample
            nextResult.set(0)
            manager.enqueueJob(
                BackgroundJob("cap-err", "Err", JobType.Capability, pluginId = "org.test.strict", capabilityName = "compress", parameters = baseParams)
            )
            withTimeout(5_000L) {
                while (manager.endedJobs.value.none { it.id == "cap-err" }) delay(10L)
            }
            assertTrue(timingRepo.getCapabilitySamples("org.test.strict", "compress").isEmpty())

            // 2. Paused attempt -> NO timing sample
            nextResult.set(1)
            manager.enqueueJob(
                BackgroundJob("cap-pause", "Pause", JobType.Capability, pluginId = "org.test.strict", capabilityName = "compress", parameters = baseParams, isPausable = true)
            )
            withTimeout(5_000L) {
                while (manager.jobs.value.none { it.id == "cap-pause" && it.status == JobStatus.Paused }) delay(10L)
            }
            assertTrue(timingRepo.getCapabilitySamples("org.test.strict", "compress").isEmpty())
            manager.cancelJob("cap-pause")

            // 3. Cancelled mid-run -> NO timing sample
            nextResult.set(2)
            manager.enqueueJob(
                BackgroundJob("cap-cancel", "Cancel", JobType.Capability, pluginId = "org.test.strict", capabilityName = "compress", parameters = baseParams)
            )
            withTimeout(5_000L) { cancelGate.await() }
            manager.cancelJob("cap-cancel", force = true)
            delay(50L)
            assertTrue(timingRepo.getCapabilitySamples("org.test.strict", "compress").isEmpty())

            // 4. Verified Success -> EXACTLY ONE timing sample with metadata
            nextResult.set(3)
            manager.enqueueJob(
                BackgroundJob("cap-ok", "Success", JobType.Capability, pluginId = "org.test.strict", capabilityName = "compress", parameters = baseParams)
            )
            withTimeout(5_000L) {
                while (manager.endedJobs.value.none { it.id == "cap-ok" }) delay(10L)
            }
            val completedJob = assertNotNull(manager.endedJobs.value.find { it.id == "cap-ok" })
            assertEquals(JobStatus.Completed, completedJob.status)
            assertEquals("org.test.strict", completedJob.executionMetrics?.capabilityMetrics?.single()?.pluginId)

            val samples = timingRepo.getCapabilitySamples("org.test.strict", "compress")
            assertEquals(1, samples.size, "Strictly verified Success should record exactly one timing sample")
            val sample = samples.single()
            assertEquals(320L, sample.inputBytesTotal)
            assertEquals(1, sample.inputItemCount)
            assertEquals("2.1.0", sample.pluginVersion)
            assertNotNull(sample.optionFingerprint)
            assertTrue(sample.durationMs >= 15L)
        } finally {
            manager.stopAll()
        }
    }

    @Test
    fun testSubflowLoopMetricPropagationAndFileIoSystemNodeTiming() = runBlocking {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, testScope)
        val timingRepo = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = testScope,
            saveDebounceMs = 20L
        )
        timingRepo.awaitLoaded()

        val mockPluginManager = mockk<PluginManager>(relaxed = true)
        val mockPluginContext = mockk<PluginContext>(relaxed = true)
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any(), any(), any()) } returns mockPluginContext
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any(), any()) } returns mockPluginContext
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any()) } returns mockPluginContext
        every { mockPluginManager.loadPluginSettings(any()) } returns PluginSettingsStore()

        val pluginInfo = PluginInfo("org.test.nested", "Nested Plugin", "1.5.0", "desc")
        val subCap = Capability(
            name = "subStep",
            description = "Subflow step",
            returnType = DataType.Primitive(PrimitiveType.STRING),
            parameters = mapOf(
                "text" to ParameterMetadata(description = "Input text", type = DataType.Primitive(PrimitiveType.STRING))
            )
        )
        val loopCap = Capability(
            name = "loopStep",
            description = "Loop step",
            returnType = DataType.Primitive(PrimitiveType.STRING),
            parameters = mapOf(
                "item" to ParameterMetadata(description = "Item", type = DataType.Primitive(PrimitiveType.STRING))
            )
        )
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = pluginInfo,
            requirements = Requirements(64, 10),
            capabilities = listOf(subCap, loopCap)
        )

        mockkObject(PluginLoader)
        val mockPluginEntry = mockk<PluginEntry>(relaxed = true)
        val mockProcessor = mockk<DataProcessor>(relaxed = true)
        every { mockProcessor.observeProgress() } returns null
        every { PluginLoader.getPluginById(pluginInfo.id) } returns mockPluginEntry
        every { mockPluginEntry.getManifest() } returns Result.success(manifest)
        every { mockPluginEntry.getProcessor() } returns Result.success(mockProcessor)

        coEvery { mockProcessor.process(any(), any()) } coAnswers {
            val req = firstArg<PluginRequest>()
            delay(10L)
            ExecutionResult.Success(PluginResponse(JsonObject(mapOf("result" to JsonPrimitive("${req.method}_done")))))
        }

        val appDataDir = persistence.getSettingsDir()
        val workspaceDir = File(appDataDir, FLOW_WORKSPACE_SUBDIR).apply { mkdirs() }
        val loadSourceFile = File(workspaceDir, "seed.txt").apply { writeText("hello-world") }

        // Child subflow containing a CapabilityNode (id = 102)
        val childFlow = Flow(
            name = "ChildSubFlow",
            nodes = listOf(
                Node.FlowInputNode(
                    id = 101L,
                    position = Offset.Zero,
                    outputs = listOf(OutputPort("output_data", "in_text", DataType.Primitive(PrimitiveType.STRING)))
                ),
                Node.CapabilityNode(
                    id = 102L,
                    position = Offset.Zero,
                    pluginInfo = pluginInfo,
                    capability = subCap,
                    inputs = listOf(InputPort("text", "text", DataType.Primitive(PrimitiveType.STRING))),
                    outputs = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.STRING)))
                ),
                Node.FlowOutputNode(
                    id = 103L,
                    position = Offset.Zero,
                    inputs = listOf(InputPort("input_data", "out_text", DataType.Primitive(PrimitiveType.STRING)))
                )
            ),
            connections = listOf(
                Connection(101L, "output_data", 102L, "text"),
                Connection(102L, "result", 103L, "input_data")
            )
        )
        saveFlowFile(appDataDir, childFlow)

        // Root flow:
        // 1: Load system node -> 2: SubFlowNode(ChildSubFlow) -> 3: Save system node
        // 4: For loop (0..3) -> 5: CapabilityNode(loopStep)
        // -> 6: FlowOutputNode
        val rootFlow = Flow(
            name = "RootFlowWithSubflowAndLoop",
            nodes = listOf(
                Node.SystemNode(
                    id = 1L,
                    position = Offset.Zero,
                    title = "Load",
                    systemAction = "load",
                    inputs = listOf(
                        InputPort("file_path", "file_path", DataType.Primitive(PrimitiveType.STRING), value = loadSourceFile.name)
                    ),
                    outputs = listOf(OutputPort("data", "data", DataType.Primitive(PrimitiveType.STRING)))
                ),
                Node.SubFlowNode(
                    id = 2L,
                    position = Offset.Zero,
                    flowName = "ChildSubFlow",
                    inputs = listOf(InputPort("in_port", "in_port", DataType.Primitive(PrimitiveType.STRING))),
                    outputs = listOf(OutputPort("out_port", "out_port", DataType.Primitive(PrimitiveType.STRING))),
                    inputMappings = listOf(SubflowPortMapping("in_port", 101L)),
                    outputMappings = listOf(SubflowPortMapping("out_port", 103L))
                ),
                Node.SystemNode(
                    id = 3L,
                    position = Offset.Zero,
                    title = "Save",
                    systemAction = "save",
                    inputs = listOf(
                        InputPort("data", "data", DataType.Primitive(PrimitiveType.STRING)),
                        InputPort("file_path", "file_path", DataType.Primitive(PrimitiveType.STRING), value = "saved_out.txt")
                    ),
                    outputs = listOf(OutputPort("saved_path", "saved_path", DataType.Primitive(PrimitiveType.STRING)))
                ),
                Node.SystemNode(
                    id = 4L,
                    position = Offset.Zero,
                    title = "For",
                    systemAction = "for",
                    inputs = listOf(
                        InputPort("start", "start", DataType.Primitive(PrimitiveType.INT), value = 0),
                        InputPort("end", "end", DataType.Primitive(PrimitiveType.INT), value = 3),
                        InputPort("step", "step", DataType.Primitive(PrimitiveType.INT), value = 1)
                    ),
                    outputs = listOf(
                        OutputPort("item", "item", DataType.Primitive(PrimitiveType.ANY)),
                        OutputPort("output_data", "output_data", DataType.Array(DataType.Primitive(PrimitiveType.ANY)))
                    )
                ),
                Node.CapabilityNode(
                    id = 5L,
                    position = Offset.Zero,
                    pluginInfo = pluginInfo,
                    capability = loopCap,
                    inputs = listOf(InputPort("item", "item", DataType.Primitive(PrimitiveType.STRING))),
                    outputs = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.STRING)))
                ),
                Node.FlowOutputNode(
                    id = 6L,
                    position = Offset.Zero,
                    inputs = listOf(InputPort("input_data", "saved", DataType.Primitive(PrimitiveType.STRING)))
                )
            ),
            connections = listOf(
                Connection(1L, "data", 2L, "in_port"),
                Connection(2L, "out_port", 3L, "data"),
                Connection(3L, "saved_path", 6L, "input_data"),
                Connection(4L, "item", 5L, "item")
            )
        )
        saveFlowFile(appDataDir, rootFlow)

        val workerDeps = JobWorkerDependencies(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            timingHistoryRepository = timingRepo,
            semanticRegistry = DefaultSemanticRegistry(),
            pluginManagerProvider = { mockPluginManager }
        )
        val manager = JobManager(testScope, settingsRepo, workerDependencies = workerDeps)

        try {
            val flowJob = BackgroundJob(
                id = "root-flow-job",
                name = "Root Flow",
                type = JobType.Flow,
                pluginId = "system",
                capabilityName = rootFlow.name
            )
            manager.enqueueJob(flowJob)

            withTimeout(10_000L) {
                while (manager.endedJobs.value.none { it.id == flowJob.id }) delay(15L)
            }

            val completed = assertNotNull(manager.endedJobs.value.find { it.id == flowJob.id })
            assertEquals(JobStatus.Completed, completed.status, "Flow failed: ${completed.errorMessage}")
            assertTrue(File(workspaceDir, "saved_out.txt").isFile, "Save system node must preserve normal behavior")

            val metrics = assertNotNull(completed.executionMetrics)
            val subMetrics = metrics.capabilityMetrics.filter { it.capabilityName == "subStep" }
            val loopMetrics = metrics.capabilityMetrics.filter { it.capabilityName == "loopStep" }
            assertEquals(1, subMetrics.size, "SubFlowNode capability metric must bubble up to root job")
            assertEquals(pluginInfo.id, subMetrics.single().pluginId)
            assertEquals("102", subMetrics.single().nodeId)

            assertEquals(3, loopMetrics.size, "For-loop dynamic subflow capability metrics (3 iterations) must bubble up to root job")
            assertTrue(loopMetrics.all { it.pluginId == pluginInfo.id && it.nodeId == "5" })

            // Verify timing history captured subflow capability, loop capabilities, file I/O system nodes, and root flow
            assertEquals(1, timingRepo.getCapabilitySamples(pluginInfo.id, "subStep").size)
            assertEquals(3, timingRepo.getCapabilitySamples(pluginInfo.id, "loopStep").size)
            assertEquals(1, timingRepo.getCapabilitySamples("system", "load").size)
            assertEquals(1, timingRepo.getCapabilitySamples("system", "save").size)

            val flowSamples = timingRepo.getFlowSamples(rootFlow.name)
            assertEquals(1, flowSamples.size)
            assertTrue("102" in flowSamples.single().nodeDurationsMs)
            assertTrue("5" in flowSamples.single().nodeDurationsMs)
        } finally {
            manager.stopAll()
        }
    }

    @Test
    fun testWhileLoopMetricPropagationAndSaveFileSaveFolderTiming() = runBlocking {
        val config = PortableSystemConfig(tempDir.absolutePath)
        val persistence = JvmSettingsPersistence(config)
        val settingsRepo = SettingsRepository(persistence, testScope)
        val timingRepo = TimingHistoryRepository(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            systemConfig = config,
            scope = testScope,
            saveDebounceMs = 20L
        )
        timingRepo.awaitLoaded()

        val mockPluginManager = mockk<PluginManager>(relaxed = true)
        val mockPluginContext = mockk<PluginContext>(relaxed = true)
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any(), any(), any()) } returns mockPluginContext
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any(), any()) } returns mockPluginContext
        every { mockPluginManager.createPluginContext(any(), any(), any(), any(), any()) } returns mockPluginContext
        every { mockPluginManager.loadPluginSettings(any()) } returns PluginSettingsStore()

        val pluginInfo = PluginInfo("org.test.while", "While Plugin", "1.0.0", "desc")
        val incCap = Capability(
            name = "increment",
            description = "Increment counter",
            returnType = DataType.Primitive(PrimitiveType.INT),
            parameters = mapOf(
                "value" to ParameterMetadata(description = "Current count", type = DataType.Primitive(PrimitiveType.INT))
            )
        )
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = pluginInfo,
            requirements = Requirements(64, 10),
            capabilities = listOf(incCap)
        )

        mockkObject(PluginLoader)
        val mockPluginEntry = mockk<PluginEntry>(relaxed = true)
        val mockProcessor = mockk<DataProcessor>(relaxed = true)
        every { mockProcessor.observeProgress() } returns null
        every { PluginLoader.getPluginById(pluginInfo.id) } returns mockPluginEntry
        every { mockPluginEntry.getManifest() } returns Result.success(manifest)
        every { mockPluginEntry.getProcessor() } returns Result.success(mockProcessor)

        val counter = AtomicInteger(0)
        coEvery { mockProcessor.process(any(), any()) } coAnswers {
            delay(5L)
            val next = counter.incrementAndGet()
            ExecutionResult.Success(PluginResponse(JsonPrimitive(next)))
        }

        val appDataDir = persistence.getSettingsDir()
        val workspaceDir = File(appDataDir, FLOW_WORKSPACE_SUBDIR).apply { mkdirs() }
        val srcFile = File(workspaceDir, "orig.txt").apply { writeText("payload") }
        val srcFolder = File(workspaceDir, "orig_dir").apply { mkdirs() }
        File(srcFolder, "nested.txt").writeText("nested-payload")
        val destFolder = File(workspaceDir, "dest_dir").apply { mkdirs() }

        val whileFlow = Flow(
            name = "WhileAndSaveFileFolderFlow",
            nodes = listOf(
                Node.SystemNode(
                    id = 1L,
                    position = Offset.Zero,
                    title = "While",
                    systemAction = "while",
                    inputs = listOf(
                        InputPort("condition", "condition", DataType.Primitive(PrimitiveType.BOOLEAN), value = true),
                        InputPort("input_data", "input_data", DataType.Primitive(PrimitiveType.INT), value = 0),
                        InputPort("max_iterations", "max_iterations", DataType.Primitive(PrimitiveType.INT), value = 2)
                    ),
                    outputs = listOf(
                        OutputPort("item", "item", DataType.Primitive(PrimitiveType.ANY)),
                        OutputPort("iteration", "iteration", DataType.Primitive(PrimitiveType.INT)),
                        OutputPort("output_data", "output_data", DataType.Primitive(PrimitiveType.ANY))
                    )
                ),
                Node.CapabilityNode(
                    id = 2L,
                    position = Offset.Zero,
                    pluginInfo = pluginInfo,
                    capability = incCap,
                    inputs = listOf(InputPort("value", "value", DataType.Primitive(PrimitiveType.INT))),
                    outputs = listOf(OutputPort("result", "result", DataType.Primitive(PrimitiveType.INT)))
                ),
                Node.SystemNode(
                    id = 3L,
                    position = Offset.Zero,
                    title = "Save File",
                    systemAction = "save_file",
                    inputs = listOf(
                        InputPort("data", "data", DataType.Primitive(PrimitiveType.STRING), value = srcFile.name),
                        InputPort("destination_folder", "destination_folder", DataType.Primitive(PrimitiveType.STRING), value = destFolder.name),
                        InputPort("file_name", "file_name", DataType.Primitive(PrimitiveType.STRING), value = "copied.txt")
                    ),
                    outputs = listOf(OutputPort("saved_path", "saved_path", DataType.Primitive(PrimitiveType.STRING)))
                ),
                Node.SystemNode(
                    id = 4L,
                    position = Offset.Zero,
                    title = "Save Folder",
                    systemAction = "save_folder",
                    inputs = listOf(
                        InputPort("data", "data", DataType.Primitive(PrimitiveType.STRING), value = srcFolder.name),
                        InputPort("destination_folder", "destination_folder", DataType.Primitive(PrimitiveType.STRING), value = destFolder.name),
                        InputPort("folder_name", "folder_name", DataType.Primitive(PrimitiveType.STRING), value = "copied_dir")
                    ),
                    outputs = listOf(OutputPort("saved_path", "saved_path", DataType.Primitive(PrimitiveType.STRING)))
                ),
                Node.FlowOutputNode(
                    id = 5L,
                    position = Offset.Zero,
                    inputs = listOf(InputPort("input_data", "final_count", DataType.Primitive(PrimitiveType.ANY)))
                )
            ),
            connections = listOf(
                Connection(1L, "item", 2L, "value"),
                Connection(1L, "output_data", 5L, "input_data")
            )
        )
        saveFlowFile(appDataDir, whileFlow)

        val workerDeps = JobWorkerDependencies(
            settingsRepository = settingsRepo,
            settingsPersistence = persistence,
            timingHistoryRepository = timingRepo,
            semanticRegistry = DefaultSemanticRegistry(),
            pluginManagerProvider = { mockPluginManager }
        )
        val manager = JobManager(testScope, settingsRepo, workerDependencies = workerDeps)

        try {
            val flowJob = BackgroundJob(
                id = "while-flow-job",
                name = "While Flow",
                type = JobType.Flow,
                pluginId = "system",
                capabilityName = whileFlow.name
            )
            manager.enqueueJob(flowJob)
            withTimeout(10_000L) {
                while (manager.endedJobs.value.none { it.id == flowJob.id }) delay(15L)
            }

            val completed = assertNotNull(manager.endedJobs.value.find { it.id == flowJob.id })
            assertEquals(JobStatus.Completed, completed.status, "While flow failed: ${completed.errorMessage}")
            assertTrue(File(destFolder, "copied.txt").isFile)
            assertTrue(File(File(destFolder, "copied_dir"), "nested.txt").isFile)

            val metrics = assertNotNull(completed.executionMetrics)
            val whileMetrics = metrics.capabilityMetrics.filter { it.capabilityName == "increment" }
            assertEquals(2, whileMetrics.size, "While-loop dynamic subflow metrics must propagate to root job")
            assertTrue(whileMetrics.all { it.pluginId == pluginInfo.id && it.nodeId == "2" })

            assertEquals(2, timingRepo.getCapabilitySamples(pluginInfo.id, "increment").size)
            assertEquals(1, timingRepo.getCapabilitySamples("system", "save_file").size)
            assertEquals(1, timingRepo.getCapabilitySamples("system", "save_folder").size)
            assertEquals(1, timingRepo.getFlowSamples(whileFlow.name).size)
        } finally {
            manager.stopAll()
        }
    }
}
