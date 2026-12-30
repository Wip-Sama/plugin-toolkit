package org.wip.plugintoolkit.features.plugin.sdui

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.wip.plugintoolkit.api.DataProcessor
import org.wip.plugintoolkit.api.ExecutionFileSystem
import org.wip.plugintoolkit.api.ExecutionResult
import org.wip.plugintoolkit.api.HostFileSystem
import org.wip.plugintoolkit.api.PluginContext
import org.wip.plugintoolkit.api.PluginEntry
import org.wip.plugintoolkit.api.PluginFileSystem
import org.wip.plugintoolkit.api.PluginLogger
import org.wip.plugintoolkit.api.PluginRequest
import org.wip.plugintoolkit.api.PluginResponse
import org.wip.plugintoolkit.api.PluginSignal
import org.wip.plugintoolkit.api.PluginSignalManager
import org.wip.plugintoolkit.api.PluginStorage
import org.wip.plugintoolkit.api.ProgressReporter
import org.wip.plugintoolkit.api.RelativePath
import org.wip.plugintoolkit.api.sdui.ButtonNode
import org.wip.plugintoolkit.api.sdui.CapabilityJobStatus
import org.wip.plugintoolkit.api.sdui.ColumnNode
import org.wip.plugintoolkit.api.sdui.ErrorBoundaryNode
import org.wip.plugintoolkit.api.sdui.InteractiveUiProcessor
import org.wip.plugintoolkit.api.sdui.TextNode
import org.wip.plugintoolkit.api.sdui.UiEvent
import org.wip.plugintoolkit.api.sdui.UiNodeTree
import org.wip.plugintoolkit.api.sdui.UiSessionContext
import org.wip.plugintoolkit.api.sdui.uiTree
import org.wip.plugintoolkit.features.job.logic.JobManager
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.plugin.logic.DefaultPluginContext
import org.wip.plugintoolkit.features.plugin.logic.DynamicHostFileSystem
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.RestrictedHostFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PluginUiSessionManagerTest {

    private class DummyPluginContext : PluginContext {
        override val logger: PluginLogger = object : PluginLogger {
            override fun info(message: String) {}
            override fun warn(message: String) {}
            override fun error(message: String, throwable: Throwable?) {}
            override fun debug(message: String) {}
            override fun verbose(message: String) {}
        }
        override val progress: ProgressReporter = object : ProgressReporter {
            override fun report(progress: Float) {}
            override fun report(progress: Float, message: String?) {}
        }
        override val fileSystem: PluginFileSystem = object : PluginFileSystem {
            override suspend fun readFile(relativePath: RelativePath): ByteArray? = null
            override suspend fun readTextFile(relativePath: RelativePath): String? = null
            override suspend fun writeFile(relativePath: RelativePath, data: ByteArray): Result<Unit> = Result.success(Unit)
            override suspend fun writeTextFile(relativePath: RelativePath, text: String): Result<Unit> = Result.success(Unit)
            override suspend fun exists(relativePath: RelativePath): Boolean = false
            override suspend fun listFiles(relativePath: RelativePath): List<String> = emptyList()
            override suspend fun deleteFile(relativePath: RelativePath): Result<Unit> = Result.success(Unit)
            override fun getBasePath(): String = "/tmp"
            override suspend fun extractResource(resourcePath: String, targetRelativePath: RelativePath): Result<Unit> = Result.success(Unit)
        }
        override val cacheFileSystem: PluginFileSystem get() = fileSystem
        override val executionFileSystem: ExecutionFileSystem = object : ExecutionFileSystem {
            override suspend fun readFile(relativePath: RelativePath): ByteArray? = null
            override suspend fun readTextFile(relativePath: RelativePath): String? = null
            override suspend fun writeFile(relativePath: RelativePath, data: ByteArray): Result<Unit> = Result.success(Unit)
            override suspend fun writeTextFile(relativePath: RelativePath, text: String): Result<Unit> = Result.success(Unit)
            override suspend fun exists(relativePath: RelativePath): Boolean = false
            override suspend fun listFiles(relativePath: RelativePath): List<String> = emptyList()
            override suspend fun deleteFile(relativePath: RelativePath): Result<Unit> = Result.success(Unit)
            override fun getBasePath(): String = "/tmp/exec"
        }
        override val hostFileSystem: HostFileSystem = object : HostFileSystem {
            override suspend fun readFile(absolutePath: String): ByteArray? = null
            override suspend fun readTextFile(absolutePath: String): String? = null
            override suspend fun writeFile(absolutePath: String, data: ByteArray): Result<Unit> = Result.success(Unit)
            override suspend fun writeTextFile(absolutePath: String, text: String): Result<Unit> = Result.success(Unit)
            override suspend fun exists(absolutePath: String): Boolean = false
            override suspend fun listFiles(absolutePath: String): List<String> = emptyList()
            override suspend fun deleteFile(absolutePath: String): Result<Unit> = Result.success(Unit)
            override suspend fun createDirectory(absolutePath: String): Result<Unit> = Result.success(Unit)
        }
        override val settings: Map<String, JsonElement> = emptyMap()
        override val storage: PluginStorage = object : PluginStorage {
            private val map = mutableMapOf<String, JsonElement>()
            override suspend fun get(key: String): JsonElement? = map[key]
            override suspend fun put(key: String, value: JsonElement) { map[key] = value }
            override suspend fun getAll(): Map<String, JsonElement> = map.toMap()
            override suspend fun remove(key: String) { map.remove(key) }
        }
        override val signals: PluginSignalManager = object : PluginSignalManager {
            override fun onSignal(handler: suspend (PluginSignal) -> Unit) {}
            override suspend fun sendSignal(signal: PluginSignal) {}
        }
        var toastShown: String? = null
        override fun showToast(message: String) {
            toastShown = message
        }
        var lastRequiredAction: String? = null
        override fun setRequiredAction(actionName: String?) {
            lastRequiredAction = actionName
        }
    }

    @Test
    fun testSessionLifecycleNormalFlow() = runTest {
        val manager = PluginUiSessionManager(this, UnconfinedTestDispatcher(testScheduler))
        val context = DummyPluginContext()

        val processor = object : InteractiveUiProcessor {
            override fun openUiSession(
                context: UiSessionContext,
                events: Flow<UiEvent>
            ): Flow<UiNodeTree> = flow {
                emit(uiTree {
                    column {
                        text("Counter: 0", id = "counter_text")
                        button(id = "submit_btn", label = "Submit")
                    }
                })

                events.collect { event ->
                    if (event is UiEvent.Click && event.nodeId == "submit_btn") {
                        context.completeSession(PluginResponse(result = JsonPrimitive("success")))
                    }
                }
            }
        }

        val handle = manager.startSession("test.plugin", "demoCap", context, processor)
        assertTrue(handle.isActive)
        assertNotNull(manager.getSession(handle.sessionId))

        // Wait for initial tree
        advanceUntilIdle()
        val currentTree = handle.uiNodeTree.value
        val root = assertIs<ColumnNode>(currentTree.root)
        assertEquals(2, root.children.size)

        // Dispatch click to complete
        handle.dispatchEvent(UiEvent.Click(nodeId = "submit_btn"))
        advanceUntilIdle()

        val result = handle.awaitResult()
        val success = assertIs<ExecutionResult.Success>(result)
        assertEquals(JsonPrimitive("success"), success.response.result)
        assertFalse(handle.isActive)
        assertNull(manager.getSession(handle.sessionId))
    }

    @Test
    fun testSessionCancellation() = runTest {
        val manager = PluginUiSessionManager(this, UnconfinedTestDispatcher(testScheduler))
        val context = DummyPluginContext()

        val processor = object : InteractiveUiProcessor {
            override fun openUiSession(
                context: UiSessionContext,
                events: Flow<UiEvent>
            ): Flow<UiNodeTree> = flow {
                emit(uiTree {
                    text("Running...")
                })
            }
        }

        val handle = manager.startSession("test.plugin", "cancelCap", context, processor)
        advanceUntilIdle()
        assertTrue(handle.isActive)

        handle.cancel("User aborted")
        advanceUntilIdle()

        val result = handle.awaitResult()
        val error = assertIs<ExecutionResult.Error>(result)
        assertEquals("User aborted", error.message)
        assertFalse(handle.isActive)
    }

    @Test
    fun testSessionSanitizationOnEmission() = runTest {
        val manager = PluginUiSessionManager(this, UnconfinedTestDispatcher(testScheduler))
        val context = DummyPluginContext()

        val processor = object : InteractiveUiProcessor {
            override fun openUiSession(
                context: UiSessionContext,
                events: Flow<UiEvent>
            ): Flow<UiNodeTree> = flow {
                // Emit tree with colliding duplicate IDs
                emit(UiNodeTree(
                    root = ColumnNode(
                        id = "root",
                        children = listOf(
                            TextNode(id = "dup", text = "First"),
                            TextNode(id = "dup", text = "Second")
                        )
                    )
                ))
            }
        }

        val handle = manager.startSession("test.plugin", "sanitizeCap", context, processor)
        advanceUntilIdle()

        val tree = handle.uiNodeTree.value
        val root = assertIs<ColumnNode>(tree.root)
        assertEquals(2, root.children.size)
        assertIs<TextNode>(root.children[0])
        val errorNode = assertIs<ErrorBoundaryNode>(root.children[1])
        assertTrue(errorNode.errorMessage.contains("Duplicate node ID collision"))

        handle.close()
    }

    @Test
    fun testSessionManagerCloseAll() = runTest {
        val manager = PluginUiSessionManager(this, UnconfinedTestDispatcher(testScheduler))
        val context = DummyPluginContext()

        val processor = object : InteractiveUiProcessor {
            override fun openUiSession(
                context: UiSessionContext,
                events: Flow<UiEvent>
            ): Flow<UiNodeTree> = flow {
                emit(uiTree { text("Session") })
            }
        }

        val handle1 = manager.startSession("test.p1", "cap1", context, processor)
        val handle2 = manager.startSession("test.p2", "cap2", context, processor)

        advanceUntilIdle()
        assertNotNull(manager.getSession(handle1.sessionId))
        assertNotNull(manager.getSession(handle2.sessionId))

        manager.closeAll()
        assertFalse(handle1.isActive)
        assertFalse(handle2.isActive)
        assertNull(manager.getSession(handle1.sessionId))
        assertNull(manager.getSession(handle2.sessionId))
    }

    @Test
    fun testSessionSettingsFlowAndMutationDelegation() = runTest {
        val manager = PluginUiSessionManager(this, UnconfinedTestDispatcher(testScheduler))
        val baseContext = DummyPluginContext()
        var capturedContext: UiSessionContext? = null

        val processor = object : InteractiveUiProcessor {
            override fun openUiSession(
                context: UiSessionContext,
                events: Flow<UiEvent>
            ): Flow<UiNodeTree> = flow {
                capturedContext = context
                emit(uiTree { text("Ready") })
            }
        }

        val handle = manager.startSession("test.p1", "cap1", baseContext, processor)
        advanceUntilIdle()

        val sessionCtx = assertNotNull(capturedContext)
        assertEquals(emptyMap(), sessionCtx.settingsFlow.value)

        // Update single setting
        sessionCtx.updateSetting("apiEndpoint", JsonPrimitive("https://api.manhwa.test"))
        advanceUntilIdle()
        assertEquals(JsonPrimitive("https://api.manhwa.test"), sessionCtx.settingsFlow.value["apiEndpoint"])
        assertEquals(JsonPrimitive("https://api.manhwa.test"), sessionCtx.settings["apiEndpoint"])

        // Update multiple settings
        sessionCtx.updateSettings(mapOf("retryLimit" to JsonPrimitive(3), "debug" to JsonPrimitive(true)))
        advanceUntilIdle()
        assertEquals(JsonPrimitive(3), sessionCtx.settingsFlow.value["retryLimit"])
        assertEquals(JsonPrimitive(true), sessionCtx.settingsFlow.value["debug"])
        assertEquals(JsonPrimitive("https://api.manhwa.test"), sessionCtx.settingsFlow.value["apiEndpoint"])

        handle.close()
    }

    @Test
    fun testSessionInitialParametersForwarding() = runTest {
        val manager = PluginUiSessionManager(this, UnconfinedTestDispatcher(testScheduler))
        val baseContext = DummyPluginContext()
        var receivedParams: Map<String, JsonElement>? = null

        val processor = object : InteractiveUiProcessor {
            override fun openUiSession(
                context: UiSessionContext,
                events: Flow<UiEvent>
            ): Flow<UiNodeTree> = flow {
                receivedParams = context.initialParameters
                emit(uiTree { text("Params: ${context.initialParameters.size}") })
            }
        }

        val params = mapOf("startPage" to JsonPrimitive(42), "filterMode" to JsonPrimitive("highRes"))
        val handle = manager.startSession("test.p1", "cap1", baseContext, processor, initialParameters = params)
        advanceUntilIdle()

        assertEquals(params, handle.initialParameters)
        assertEquals(params, receivedParams)
        assertEquals(JsonPrimitive(42), receivedParams?.get("startPage"))

        handle.close()
    }

    @Test
    fun testSessionCapabilityExecutionAndObservation() = runTest {
        val manager = PluginUiSessionManager(this, UnconfinedTestDispatcher(testScheduler))
        val baseContext = DummyPluginContext()
        var capturedContext: UiSessionContext? = null

        val processor = object : InteractiveUiProcessor {
            override fun openUiSession(
                context: UiSessionContext,
                events: Flow<UiEvent>
            ): Flow<UiNodeTree> = flow {
                capturedContext = context
                emit(uiTree { text("Running") })
            }
        }

        val handle = manager.startSession("test.p1", "cap1", baseContext, processor)
        advanceUntilIdle()

        val sessionCtx = assertNotNull(capturedContext)
        assertEquals(0, sessionCtx.capabilityJobs.value.size)

        // Launch an inline capability (no processor registered in loader -> gracefully returns error snapshot)
        val jobId = sessionCtx.launchCapability("nonExistentCap", mapOf("k" to JsonPrimitive("v")), runInBackgroundQueue = false)
        assertTrue(jobId.isNotEmpty())
        advanceUntilIdle()

        val jobs = sessionCtx.capabilityJobs.value
        assertEquals(1, jobs.size)
        val snapshot = jobs[0]
        assertEquals(jobId, snapshot.jobId)
        assertEquals("nonExistentCap", snapshot.capabilityName)
        assertTrue(snapshot.isTerminal)

        // Verify observeCapabilityJob
        val observedJob = sessionCtx.observeCapabilityJob(jobId).first()
        assertEquals(jobId, observedJob.jobId)

        handle.close()
    }

    @Test
    fun testTransactionalEventBurstAbove64IsDeliveredWithoutDrops() = runTest {
        val manager = PluginUiSessionManager(this, StandardTestDispatcher(testScheduler))
        val context = DummyPluginContext()
        val burstCount = 150
        val receivedIds = mutableListOf<String>()

        val processor = object : InteractiveUiProcessor {
            override fun openUiSession(context: UiSessionContext, events: Flow<UiEvent>): Flow<UiNodeTree> = flow {
                emit(uiTree { text("Ready") })
                events.collect { event ->
                    if (event is UiEvent.Click) {
                        receivedIds.add(event.nodeId)
                        if (receivedIds.size == burstCount) {
                            context.completeSession(PluginResponse(result = JsonPrimitive("all_received")))
                        }
                    }
                }
            }
        }

        val handle = manager.startSession("test.burst", "burstCap", context, processor)
        // Dispatch 150 transactional clicks BEFORE the coroutine starts collecting
        repeat(burstCount) { i ->
            handle.dispatchEvent(UiEvent.Click(nodeId = "btn_$i"))
        }
        advanceUntilIdle()

        val result = assertIs<ExecutionResult.Success>(handle.awaitResult())
        assertEquals(JsonPrimitive("all_received"), result.response.result)
        assertEquals(burstCount, receivedIds.size)
        assertEquals("btn_0", receivedIds.first())
        assertEquals("btn_${burstCount - 1}", receivedIds.last())
    }

    @Test
    fun testInlineCapabilityCancellationMarksStatusCancelledNotFailed() = runTest {
        val pluginId = "test.cancel.inline"
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()

        val mockProc = object : DataProcessor {
            override suspend fun process(request: PluginRequest, context: PluginContext): ExecutionResult {
                started.complete(Unit)
                gate.await()
                return ExecutionResult.Success(PluginResponse(JsonPrimitive("never")))
            }
        }
        val mockEntry = mockk<PluginEntry>(relaxed = true)
        every { mockEntry.getProcessor() } returns Result.success(mockProc)

        mockkObject(PluginLoader)
        try {
            every { PluginLoader.getPluginById(pluginId) } returns mockEntry

            val manager = PluginUiSessionManager(this, UnconfinedTestDispatcher(testScheduler))
            val context = DummyPluginContext()
            var capturedContext: UiSessionContext? = null

            val processor = object : InteractiveUiProcessor {
                override fun openUiSession(context: UiSessionContext, events: Flow<UiEvent>): Flow<UiNodeTree> = flow {
                    capturedContext = context
                    emit(uiTree { text("Active") })
                }
            }

            val handle = manager.startSession(pluginId, "cap", context, processor)
            advanceUntilIdle()

            val sessionCtx = assertNotNull(capturedContext)
            val jobId = sessionCtx.launchCapability("longOp", emptyMap(), runInBackgroundQueue = false)
            started.await()

            sessionCtx.cancelCapabilityJob(jobId)
            advanceUntilIdle()

            val snapshot = sessionCtx.capabilityJobs.value.single { it.jobId == jobId }
            assertEquals(CapabilityJobStatus.CANCELLED, snapshot.status)
            assertTrue(snapshot.isTerminal)

            handle.close()
        } finally {
            unmockkObject(PluginLoader)
        }
    }

    @Test
    fun testBackgroundJobCombineCollectorTerminatesUponTerminalStatus() = runTest {
        val jobsFlow = MutableStateFlow<List<BackgroundJob>>(emptyList())
        val endedJobsFlow = MutableStateFlow<List<BackgroundJob>>(emptyList())
        val progressFlow = MutableStateFlow<Map<String, JobProgress>>(emptyMap())
        val logsFlow = MutableStateFlow<Map<String, List<String>>>(emptyMap())

        val mockJobManager = mockk<JobManager>(relaxed = true)
        every { mockJobManager.jobs } returns jobsFlow
        every { mockJobManager.endedJobs } returns endedJobsFlow
        every { mockJobManager.jobProgress } returns progressFlow
        every { mockJobManager.jobLogs } returns logsFlow
        every { mockJobManager.enqueueJob(any()) } answers {
            val job = firstArg<BackgroundJob>()
            jobsFlow.value = listOf(job.copy(status = JobStatus.Running))
        }

        val manager = PluginUiSessionManager(
            appScope = this,
            jobManager = mockJobManager,
            pluginManager = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val context = DummyPluginContext()
        var capturedContext: UiSessionContext? = null

        val processor = object : InteractiveUiProcessor {
            override fun openUiSession(context: UiSessionContext, events: Flow<UiEvent>): Flow<UiNodeTree> = flow {
                capturedContext = context
                emit(uiTree { text("Active") })
            }
        }

        val handle = manager.startSession("test.bg", "cap", context, processor)
        advanceUntilIdle()

        val sessionCtx = assertNotNull(capturedContext)
        val jobId = sessionCtx.launchCapability("bgCap", emptyMap(), runInBackgroundQueue = true)
        advanceUntilIdle()

        // While running, the combine collector is actively subscribed to jobManager flows
        assertEquals(1, jobsFlow.subscriptionCount.value)
        assertEquals(CapabilityJobStatus.RUNNING, sessionCtx.capabilityJobs.value.single { it.jobId == jobId }.status)

        // Transition job to terminal Completed status
        val runningJob = jobsFlow.value.single()
        jobsFlow.value = emptyList()
        endedJobsFlow.value = listOf(runningJob.copy(status = JobStatus.Completed, result = "done"))
        advanceUntilIdle()

        val terminalSnapshot = sessionCtx.capabilityJobs.value.single { it.jobId == jobId }
        assertEquals(CapabilityJobStatus.COMPLETED, terminalSnapshot.status)
        assertTrue(terminalSnapshot.isTerminal)
        // Collector MUST have terminated and unsubscribed from all flows
        assertEquals(0, jobsFlow.subscriptionCount.value)
        assertEquals(0, endedJobsFlow.subscriptionCount.value)

        handle.close()
    }

    @Test
    fun testConcurrentInlineLaunchesProduceUniqueJobIds() = runBlocking {
        val manager = PluginUiSessionManager(this, Dispatchers.Default)
        val context = DummyPluginContext()
        val capturedContext = CompletableDeferred<UiSessionContext>()

        val processor = object : InteractiveUiProcessor {
            override fun openUiSession(context: UiSessionContext, events: Flow<UiEvent>): Flow<UiNodeTree> = flow {
                capturedContext.complete(context)
                emit(uiTree { text("Ready") })
            }
        }

        val handle = manager.startSession("test.atomic", "cap", context, processor)
        val sessionCtx = capturedContext.await()

        val ids = (1..50).map {
            async(Dispatchers.Default) {
                sessionCtx.launchCapability("cap", emptyMap(), runInBackgroundQueue = false)
            }
        }.awaitAll()

        assertEquals(50, ids.toSet().size, "Atomic executionJobCounter must never produce duplicate job IDs")
        handle.close()
    }

    @Test
    fun testBackgroundJobCombineCollectorTerminatesUponCancelledStatusWithErrorResult() = runTest {
        val jobsFlow = MutableStateFlow<List<BackgroundJob>>(emptyList())
        val endedJobsFlow = MutableStateFlow<List<BackgroundJob>>(emptyList())
        val progressFlow = MutableStateFlow<Map<String, JobProgress>>(emptyMap())
        val logsFlow = MutableStateFlow<Map<String, List<String>>>(emptyMap())

        val mockJobManager = mockk<JobManager>(relaxed = true)
        every { mockJobManager.jobs } returns jobsFlow
        every { mockJobManager.endedJobs } returns endedJobsFlow
        every { mockJobManager.jobProgress } returns progressFlow
        every { mockJobManager.jobLogs } returns logsFlow
        every { mockJobManager.enqueueJob(any()) } answers {
            val job = firstArg<BackgroundJob>()
            jobsFlow.value = listOf(job.copy(status = JobStatus.Running))
        }

        val manager = PluginUiSessionManager(
            appScope = this,
            jobManager = mockJobManager,
            pluginManager = null,
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val context = DummyPluginContext()
        var capturedContext: UiSessionContext? = null

        val processor = object : InteractiveUiProcessor {
            override fun openUiSession(context: UiSessionContext, events: Flow<UiEvent>): Flow<UiNodeTree> = flow {
                capturedContext = context
                emit(uiTree { text("Active") })
            }
        }

        val handle = manager.startSession("test.bg.cancelled", "cap", context, processor)
        advanceUntilIdle()

        val sessionCtx = assertNotNull(capturedContext)
        val jobId = sessionCtx.launchCapability("bgCap", emptyMap(), runInBackgroundQueue = true)
        advanceUntilIdle()

        assertEquals(1, jobsFlow.subscriptionCount.value)

        // Simulate real JobManager _jobs -> _endedJobs handoff with Cancelled status
        val runningJob = jobsFlow.value.single()
        jobsFlow.value = emptyList()
        endedJobsFlow.value = listOf(runningJob.copy(status = JobStatus.Cancelled, errorMessage = "User stopped"))
        advanceUntilIdle()

        val terminalSnapshot = sessionCtx.capabilityJobs.value.single { it.jobId == jobId }
        assertEquals(CapabilityJobStatus.CANCELLED, terminalSnapshot.status)
        assertTrue(terminalSnapshot.isTerminal)
        val err = assertIs<ExecutionResult.Error>(terminalSnapshot.result)
        assertEquals("User stopped", err.message)
        assertEquals(0, jobsFlow.subscriptionCount.value)
        assertEquals(0, endedJobsFlow.subscriptionCount.value)

        handle.close()
    }

    @Test
    fun testUserApprovedSduiFileGrantsWorkWithRestrictedHostFileSystem() = runTest {
        val grantedPaths = mutableSetOf<String>()
        val recordingDynamicFs = object : DynamicHostFileSystem {
            override fun grantAccess(absolutePath: String) {
                grantedPaths.add(absolutePath)
            }

            override suspend fun readFile(absolutePath: String): ByteArray? {
                if (absolutePath !in grantedPaths) throw SecurityException("Denied: $absolutePath")
                return "content:$absolutePath".encodeToByteArray()
            }

            override suspend fun readTextFile(absolutePath: String): String? {
                if (absolutePath !in grantedPaths) throw SecurityException("Denied: $absolutePath")
                return "content:$absolutePath"
            }

            override suspend fun writeFile(absolutePath: String, data: ByteArray): Result<Unit> = Result.success(Unit)
            override suspend fun writeTextFile(absolutePath: String, text: String): Result<Unit> = Result.success(Unit)
            override suspend fun exists(absolutePath: String): Boolean = absolutePath in grantedPaths
            override suspend fun listFiles(absolutePath: String): List<String> = emptyList()
            override suspend fun deleteFile(absolutePath: String): Result<Unit> = Result.success(Unit)
            override suspend fun createDirectory(absolutePath: String): Result<Unit> = Result.success(Unit)
        }

        val dummy = DummyPluginContext()
        val restrictedFs = RestrictedHostFileSystem(recordingDynamicFs)
        val context = DefaultPluginContext(
            logger = dummy.logger,
            progress = dummy.progress,
            fileSystem = dummy.fileSystem,
            cacheFileSystem = dummy.cacheFileSystem,
            executionFileSystem = dummy.executionFileSystem,
            hostFileSystem = restrictedFs,
            settings = emptyMap(),
            storage = dummy.storage,
            signals = dummy.signals
        ).apply {
            dynamicHostFileSystem = recordingDynamicFs
        }

        assertFalse(context.hostFileSystem is DynamicHostFileSystem)

        val pickedSingle = "/user/selected/single.txt"
        val pickedMultiA = "/user/selected/a.txt"
        val pickedMultiB = "/user/selected/b.txt"
        val pickedDir = "/user/selected/folder"
        val savedPath = "/user/saved/output.txt"
        val eventPicked = "/user/events/picked.txt"
        val eventDropped = "/user/events/dropped.txt"

        val bridge = object : PluginUiHostBridge {
            override suspend fun pickFile(title: String?, allowedExtensions: List<String>): String = pickedSingle
            override suspend fun pickFiles(title: String?, allowedExtensions: List<String>): List<String> =
                listOf(pickedMultiA, pickedMultiB)
            override suspend fun pickDirectory(title: String?): String = pickedDir
            override suspend fun saveFile(defaultName: String, extension: String, bytes: ByteArray): String = savedPath
        }

        val manager = PluginUiSessionManager(this, UnconfinedTestDispatcher(testScheduler))
        var capturedContext: UiSessionContext? = null
        val processor = object : InteractiveUiProcessor {
            override fun openUiSession(context: UiSessionContext, events: Flow<UiEvent>): Flow<UiNodeTree> = flow {
                capturedContext = context
                emit(uiTree { text("Ready") })
            }
        }

        val handle = manager.startSession(
            pluginId = "test.plugin",
            capabilityName = "grantCap",
            context = context,
            processor = processor,
            hostBridge = bridge
        )
        advanceUntilIdle()

        val sessionCtx = assertNotNull(capturedContext)
        assertFalse(sessionCtx.hostFileSystem is DynamicHostFileSystem)
        assertFalse(handle.hostFileSystem is DynamicHostFileSystem)

        // Ungranted paths remain denied on the plugin-facing facade
        assertFailsWith<SecurityException> { sessionCtx.hostFileSystem.readTextFile(pickedSingle) }
        assertFailsWith<SecurityException> { sessionCtx.hostFileSystem.readTextFile(savedPath) }

        // User-approved bridge calls grant access on the underlying DynamicHostFileSystem
        assertEquals(pickedSingle, sessionCtx.pickFile("Pick", listOf("txt")))
        assertEquals("content:$pickedSingle", sessionCtx.hostFileSystem.readTextFile(pickedSingle))

        assertEquals(listOf(pickedMultiA, pickedMultiB), sessionCtx.pickFiles("Pick Many", listOf("txt")))
        assertEquals("content:$pickedMultiA", sessionCtx.hostFileSystem.readTextFile(pickedMultiA))
        assertEquals("content:$pickedMultiB", sessionCtx.hostFileSystem.readTextFile(pickedMultiB))

        assertEquals(pickedDir, sessionCtx.pickDirectory("Pick Dir"))
        assertTrue(pickedDir in grantedPaths)

        assertEquals(savedPath, sessionCtx.saveFile("output", "txt", byteArrayOf(1, 2, 3)))
        assertEquals("content:$savedPath", sessionCtx.hostFileSystem.readTextFile(savedPath))

        // User-approved FilesPicked and FilesDropped events also grant access
        handle.dispatchEvent(UiEvent.FilesPicked(nodeId = "picker", paths = listOf(" $eventPicked ", "")))
        handle.dispatchEvent(UiEvent.FilesDropped(nodeId = "dropzone", paths = listOf(eventDropped)))
        advanceUntilIdle()

        assertTrue(eventPicked in grantedPaths)
        assertEquals("content:$eventPicked", sessionCtx.hostFileSystem.readTextFile(eventPicked))
        assertTrue(eventDropped in grantedPaths)
        assertEquals("content:$eventDropped", sessionCtx.hostFileSystem.readTextFile(eventDropped))

        handle.close()
    }

    @Test
    fun testInlineCapabilityLoggerPreservesExactSeverityLevels() = runTest {
        val pluginId = "test.inline.severity"
        val recorded = mutableListOf<Triple<String, String, Throwable?>>()
        val sampleCause = IllegalStateException("inline boom")

        val baseContext = DummyPluginContext()
        val recordingLogger = object : PluginLogger {
            override fun verbose(message: String) { recorded.add(Triple("VERBOSE", message, null)) }
            override fun debug(message: String) { recorded.add(Triple("DEBUG", message, null)) }
            override fun info(message: String) { recorded.add(Triple("INFO", message, null)) }
            override fun warn(message: String) { recorded.add(Triple("WARN", message, null)) }
            override fun error(message: String, throwable: Throwable?) { recorded.add(Triple("ERROR", message, throwable)) }
        }
        val recordingContext = object : PluginContext by baseContext {
            override val logger: PluginLogger get() = recordingLogger
        }

        val mockProc = object : DataProcessor {
            override suspend fun process(request: PluginRequest, context: PluginContext): ExecutionResult {
                context.logger.verbose("v-msg")
                context.logger.debug("d-msg")
                context.logger.info("i-msg")
                context.logger.warn("w-msg")
                context.logger.error("e-msg", sampleCause)
                return ExecutionResult.Success(PluginResponse(JsonPrimitive("ok")))
            }
        }
        val mockEntry = mockk<PluginEntry>(relaxed = true)
        every { mockEntry.getProcessor() } returns Result.success(mockProc)

        mockkObject(PluginLoader)
        try {
            every { PluginLoader.getPluginById(pluginId) } returns mockEntry

            val manager = PluginUiSessionManager(this, UnconfinedTestDispatcher(testScheduler))
            var capturedContext: UiSessionContext? = null
            val processor = object : InteractiveUiProcessor {
                override fun openUiSession(context: UiSessionContext, events: Flow<UiEvent>): Flow<UiNodeTree> = flow {
                    capturedContext = context
                    emit(uiTree { text("Ready") })
                }
            }

            val handle = manager.startSession(pluginId, "uiCap", recordingContext, processor)
            advanceUntilIdle()

            val sessionCtx = assertNotNull(capturedContext)
            val result = sessionCtx.executeCapability("workerCap", emptyMap())
            advanceUntilIdle()

            assertIs<ExecutionResult.Success>(result)
            assertEquals(
                listOf<Triple<String, String, Throwable?>>(
                    Triple("VERBOSE", "[workerCap] v-msg", null),
                    Triple("DEBUG", "[workerCap] d-msg", null),
                    Triple("INFO", "[workerCap] i-msg", null),
                    Triple("WARN", "[workerCap] w-msg", null),
                    Triple("ERROR", "[workerCap] e-msg", sampleCause)
                ),
                recorded,
                "Inline capability logger must forward every log level to its matching context.logger method"
            )

            val snapshot = sessionCtx.capabilityJobs.value.single { it.capabilityName == "workerCap" }
            assertEquals(
                listOf(
                    "[VERBOSE] v-msg",
                    "[DEBUG] d-msg",
                    "[INFO] i-msg",
                    "[WARN] w-msg",
                    "[ERROR] e-msg - inline boom"
                ),
                snapshot.recentLogs
            )

            handle.close()
        } finally {
            unmockkObject(PluginLoader)
        }
    }
}
