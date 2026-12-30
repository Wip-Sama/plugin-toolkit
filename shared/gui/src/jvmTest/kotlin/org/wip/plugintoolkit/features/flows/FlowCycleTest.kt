package org.wip.plugintoolkit.features.flows

import androidx.compose.ui.geometry.Offset
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import kotlinx.serialization.json.Json
import org.wip.plugintoolkit.core.SystemConfig
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.viewmodel.FlowEditorState
import org.wip.plugintoolkit.features.flows.viewmodel.FlowEditorViewModel
import org.wip.plugintoolkit.features.flows.viewmodel.FlowEvent
import org.wip.plugintoolkit.features.flows.viewmodel.ReadOnlyReason
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import org.wip.plugintoolkit.features.settings.model.AppSettings
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val TEMP_DIR_PREFIX = "flow_cycle_test"
private const val POLL_MAX_ATTEMPTS = 200
private const val POLL_INTERVAL_MS = 10L
private val FLOW_FILE_UNSAFE_CHARS_REGEX = Regex("[\\\\/:*?\"<>|]")

class MockSettingsPersistence(
    private val settingsDir: String? = null
) : SettingsPersistence {

    private val resolvedDir: String by lazy {
        settingsDir ?: Files.createTempDirectory(TEMP_DIR_PREFIX).also {
            it.toFile().deleteOnExit()
        }.toAbsolutePath().toString()
    }

    override suspend fun load(): AppSettings = AppSettings()
    override suspend fun save(settings: AppSettings) {}
    override fun getSettingsDir(): String = resolvedDir
    override fun getJobsDir(): String = "$resolvedDir/jobs"
    override fun openLogFolder() {}
    override fun openLatestLog() {}
}

class FlowCycleTest {

    private val flowJson = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    private inline fun <T> withIsolatedTestDir(
        block: (settingsDir: String, scopes: MutableList<CoroutineScope>) -> T
    ): T {
        val tempDir = Files.createTempDirectory(TEMP_DIR_PREFIX)
        val scopes = mutableListOf<CoroutineScope>()
        return try {
            block(tempDir.toAbsolutePath().toString(), scopes)
        } finally {
            scopes.forEach { it.cancel() }
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun seedFlowFile(appDataDir: String, flow: Flow) {
        val flowsDir = Path("$appDataDir/flows")
        if (!SystemFileSystem.exists(flowsDir)) {
            SystemFileSystem.createDirectories(flowsDir)
        }
        val safeName = flow.name.replace(FLOW_FILE_UNSAFE_CHARS_REGEX, "_")
        val flowPath = Path("$appDataDir/flows/$safeName.json")
        SystemFileSystem.sink(flowPath).buffered().use {
            it.writeString(flowJson.encodeToString(Flow.serializer(), flow))
        }
    }

    private fun createFlowRepository(
        settingsDir: String,
        scopes: MutableList<CoroutineScope>
    ): Pair<MockSettingsPersistence, FlowRepository> {
        val persistence = MockSettingsPersistence(settingsDir)
        val mockPluginManager = mockk<PluginManager>(relaxed = true)
        every { mockPluginManager.installedPlugins } returns MutableStateFlow(emptyList())
        val mockAppConfig = mockk<SystemConfig>(relaxed = true)
        every { mockAppConfig.FLOWS_FILE_NAME } returns "flows.json"
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { scopes.add(it) }
        val repo = FlowRepository(
            settingsPersistence = persistence,
            pluginManager = mockPluginManager,
            scope = repoScope,
            appConfig = mockAppConfig
        )
        return persistence to repo
    }

    private suspend fun awaitCondition(
        maxAttempts: Int = POLL_MAX_ATTEMPTS,
        intervalMs: Long = POLL_INTERVAL_MS,
        condition: () -> Boolean
    ): Boolean {
        for (attempt in 1..maxAttempts) {
            if (condition()) return true
            delay(intervalMs)
        }
        return condition()
    }

    @Test
    fun testCyclePrevention() = withIsolatedTestDir { settingsDir, _ ->
        val mockFlowRepo = mockk<FlowRepository>(relaxed = true)
        every { mockFlowRepo.flows } returns MutableStateFlow(emptyList())
        val viewModel = FlowEditorViewModel(
            initialFlowName = "Default Flow",
            settingsPersistence = MockSettingsPersistence(settingsDir),
            notificationService = null,
            flowRepository = mockFlowRepo
        )
        runBlocking {
            awaitCondition { viewModel.state.value.flow.name == "Default Flow" }
        }

        // 1. Add some system nodes: Node A (Log), Node B (Log), Node C (Log)
        viewModel.onEvent(FlowEvent.AddSystemNode("Log", Offset(100f, 100f)))
        viewModel.onEvent(FlowEvent.AddSystemNode("Log", Offset(200f, 200f)))
        viewModel.onEvent(FlowEvent.AddSystemNode("Log", Offset(300f, 300f)))

        val state = viewModel.state.value
        val flow = state.flow

        assertEquals(3, flow.nodes.size)
        val nodeA = flow.nodes[0]
        val nodeB = flow.nodes[1]
        val nodeC = flow.nodes[2]

        // 2. Connect Node A (output) -> Node B (message)
        viewModel.onEvent(FlowEvent.ConnectPorts(nodeA.id, "output", nodeB.id, "message"))

        // 3. Connect Node B (output) -> Node C (message)
        viewModel.onEvent(FlowEvent.ConnectPorts(nodeB.id, "output", nodeC.id, "message"))

        assertEquals(2, viewModel.state.value.flow.connections.size)

        // 4. Try to connect Node C (output) -> Node A (message) - This forms a cycle: A -> B -> C -> A
        viewModel.onEvent(FlowEvent.ConnectPorts(nodeC.id, "output", nodeA.id, "message"))

        // Connection should be rejected, so total connections remain 2
        assertEquals(2, viewModel.state.value.flow.connections.size)
        assertFalse(viewModel.state.value.flow.connections.any { it.sourceNodeId == nodeC.id && it.targetNodeId == nodeA.id })

        // 5. Connect Node A (output) -> Node C (message)
        // Note: Node C (message) already has an incoming connection from Node B.
        // Connecting A -> C will replace the existing B -> C connection (single inflow constraint).
        // Since B -> C is replaced by A -> C, the graph becomes A -> B, A -> C (two branches, no cycles).
        // Let's verify this is allowed!
        viewModel.onEvent(FlowEvent.ConnectPorts(nodeA.id, "output", nodeC.id, "message"))

        val currentConnections = viewModel.state.value.flow.connections
        assertEquals(2, currentConnections.size)
        assertTrue(currentConnections.any { it.sourceNodeId == nodeA.id && it.targetNodeId == nodeC.id })
        assertFalse(currentConnections.any { it.sourceNodeId == nodeB.id && it.targetNodeId == nodeC.id })
    }

    @Test
    fun testNestedFlowCyclePrevention() = runBlocking {
        withIsolatedTestDir { appDataDir, scopes ->
            // Seed Flow A, Flow B, Flow C using exact FlowRepository.getFlowPath() filenames
            seedFlowFile(appDataDir, Flow("Flow A"))
            seedFlowFile(appDataDir, Flow("Flow B"))
            seedFlowFile(appDataDir, Flow("Flow C"))

            // 1. Load Flow A
            val (persistenceA, realFlowRepoA) = createFlowRepository(appDataDir, scopes)
            val viewModelA = FlowEditorViewModel(
                initialFlowName = "Flow A",
                settingsPersistence = persistenceA,
                notificationService = null,
                flowRepository = realFlowRepoA
            ).apply { bypassReadOnlyForTesting = true }

            val loadedA = awaitCondition { viewModelA.state.value.flows.size >= 3 }
            assertTrue(loadedA, "Flows failed to load in Flow A editor")

            // 2. Add Flow B as a subflow in Flow A and wait for persistence to complete
            viewModelA.onEvent(FlowEvent.AddSubFlowNode("Flow B", Offset(100f, 100f)))
            viewModelA.onEvent(FlowEvent.Save)
            val savedA = awaitCondition {
                realFlowRepoA.flows.value.find { it.name == "Flow A" }?.nodes?.isNotEmpty() == true
            }
            assertTrue(savedA, "Flow A failed to persist after adding Flow B subflow")

            // 3. Load Flow B
            val (persistenceB, realFlowRepoB) = createFlowRepository(appDataDir, scopes)
            val viewModelB = FlowEditorViewModel(
                initialFlowName = "Flow B",
                settingsPersistence = persistenceB,
                notificationService = null,
                flowRepository = realFlowRepoB
            ).apply { bypassReadOnlyForTesting = true }

            val loadedB = awaitCondition {
                viewModelB.state.value.flows.size >= 3 &&
                    viewModelB.state.value.flows.find { it.name == "Flow A" }?.nodes?.isNotEmpty() == true
            }
            assertTrue(loadedB, "Flows failed to load in Flow B editor")

            // 4. Add Flow C as a subflow in Flow B and wait for persistence to complete
            viewModelB.onEvent(FlowEvent.AddSubFlowNode("Flow C", Offset(100f, 100f)))
            viewModelB.onEvent(FlowEvent.Save)
            val savedB = awaitCondition {
                realFlowRepoB.flows.value.find { it.name == "Flow B" }?.nodes?.isNotEmpty() == true
            }
            assertTrue(savedB, "Flow B failed to persist after adding Flow C subflow")

            // 5. Load Flow C
            val (persistenceC, realFlowRepoC) = createFlowRepository(appDataDir, scopes)
            val viewModelC = FlowEditorViewModel(
                initialFlowName = "Flow C",
                settingsPersistence = persistenceC,
                notificationService = null,
                flowRepository = realFlowRepoC
            ).apply { bypassReadOnlyForTesting = true }

            val loadedC = awaitCondition {
                viewModelC.state.value.flows.size >= 3 &&
                    viewModelC.state.value.flows.find { it.name == "Flow B" }?.nodes?.isNotEmpty() == true
            }
            assertTrue(loadedC, "Flows failed to load in Flow C editor")

            // 6. Try to add Flow A as a subflow inside Flow C - This should form a cycle: A -> B -> C -> A
            val initialNodesCount = viewModelC.state.value.flow.nodes.size
            viewModelC.onEvent(FlowEvent.AddSubFlowNode("Flow A", Offset(100f, 100f)))

            // Connection/Add should be rejected, so nodes count should remain unchanged
            assertEquals(
                initialNodesCount,
                viewModelC.state.value.flow.nodes.size,
                "Should reject subflow addition that forms a cycle"
            )

            // 7. Try to add Flow C to itself as a subflow (self-dependency)
            viewModelC.onEvent(FlowEvent.AddSubFlowNode("Flow C", Offset(100f, 100f)))
            assertEquals(
                initialNodesCount,
                viewModelC.state.value.flow.nodes.size,
                "Should reject self-referential subflow addition"
            )
        }
    }

    @Test
    fun testReadOnlyStateReasons() = runBlocking {
        withIsolatedTestDir { appDataDir, scopes ->
            // Seed Flow A and Flow B using exact FlowRepository.getFlowPath() filenames
            seedFlowFile(appDataDir, Flow("Flow A"))
            seedFlowFile(appDataDir, Flow("Flow B"))

            // 1. Load Flow A and add Flow B as a subflow
            val (persistenceA, realFlowRepoA) = createFlowRepository(appDataDir, scopes)
            val viewModelA = FlowEditorViewModel(
                initialFlowName = "Flow A",
                settingsPersistence = persistenceA,
                notificationService = null,
                flowRepository = realFlowRepoA
            ).apply { bypassReadOnlyForTesting = true }

            val loadedA = awaitCondition { viewModelA.state.value.flows.size >= 2 }
            assertTrue(loadedA, "Flows failed to load in Flow A editor")

            viewModelA.onEvent(FlowEvent.AddSubFlowNode("Flow B", Offset(100f, 100f)))
            viewModelA.onEvent(FlowEvent.Save)
            val savedA = awaitCondition {
                realFlowRepoA.flows.value.find { it.name == "Flow A" }?.nodes?.isNotEmpty() == true
            }
            assertTrue(savedA, "Flow A failed to persist after adding Flow B subflow")

            // 2. Load Flow B without bypassing read-only
            val (persistenceB, realFlowRepoB) = createFlowRepository(appDataDir, scopes)
            val viewModelB = FlowEditorViewModel(
                initialFlowName = "Flow B",
                settingsPersistence = persistenceB,
                notificationService = null,
                flowRepository = realFlowRepoB
            )

            val loadedB = awaitCondition {
                viewModelB.state.value.flows.size >= 2 &&
                    viewModelB.state.value.flows.find { it.name == "Flow A" }?.nodes?.isNotEmpty() == true
            }
            assertTrue(loadedB, "Flows failed to load in Flow B editor")

            viewModelB.updateReadOnlyState()

            val stateB = viewModelB.state.value
            assertTrue(stateB.isReadOnly, "Flow B should be read-only because it is used in Flow A")
            assertTrue(
                stateB.readOnlyReasons.contains(ReadOnlyReason.UsedInOtherFlows),
                "Reason should be UsedInOtherFlows"
            )
        }
    }

    @Test
    fun testConnectionOrderUpdateOnDelete() = withIsolatedTestDir { settingsDir, _ ->
        val mockFlowRepo = mockk<FlowRepository>(relaxed = true)
        every { mockFlowRepo.flows } returns MutableStateFlow(emptyList())
        val viewModel = FlowEditorViewModel(
            initialFlowName = "Default Flow",
            settingsPersistence = MockSettingsPersistence(settingsDir),
            notificationService = null,
            flowRepository = mockFlowRepo
        )
        runBlocking {
            awaitCondition { viewModel.state.value.flow.name == "Default Flow" }
        }

        viewModel.onEvent(FlowEvent.AddSystemNode("Log", Offset(100f, 100f)))
        viewModel.onEvent(FlowEvent.AddSystemNode("Log", Offset(200f, 200f)))
        viewModel.onEvent(FlowEvent.AddSystemNode("Log", Offset(300f, 300f)))
        viewModel.onEvent(FlowEvent.AddSystemNode("Log", Offset(400f, 400f)))

        val state = viewModel.state.value
        val flow = state.flow

        val nodeA = flow.nodes[0]
        val nodeB = flow.nodes[1]
        val nodeC = flow.nodes[2]
        val nodeD = flow.nodes[3]

        // Create a list port on Node D to accept multiple connections (Wait, Log node might not have list ports, let's just make connections and force list port)
        // Actually, auto connect handles orderIndex if target port is a list port.
        // Let's manually add connections with orderIndex.
        val conn1 = Connection(
            sourceNodeId = nodeA.id, sourcePortId = "output",
            targetNodeId = nodeD.id, targetPortId = "list_input", orderIndex = 0
        )
        val conn2 = Connection(
            sourceNodeId = nodeB.id, sourcePortId = "output",
            targetNodeId = nodeD.id, targetPortId = "list_input", orderIndex = 1
        )
        val conn3 = Connection(
            sourceNodeId = nodeC.id, sourcePortId = "output",
            targetNodeId = nodeD.id, targetPortId = "list_input", orderIndex = 2
        )

        // Inject connections
        val stateField = FlowEditorViewModel::class.java.getDeclaredField("_state")
        stateField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val _state = stateField.get(viewModel) as MutableStateFlow<FlowEditorState>
        _state.value = _state.value.copy(flow = flow.copy(connections = listOf(conn1, conn2, conn3)))

        // Delete conn2
        viewModel.onEvent(FlowEvent.DeleteConnection(conn2))

        val updatedConns = viewModel.state.value.flow.connections
        assertEquals(2, updatedConns.size)
        val updatedConn1 = updatedConns.find { it.sourceNodeId == nodeA.id }!!
        val updatedConn3 = updatedConns.find { it.sourceNodeId == nodeC.id }!!

        assertEquals(0, updatedConn1.orderIndex)
        assertEquals(1, updatedConn3.orderIndex) // conn3 should be decremented from 2 to 1
    }

    @Test
    fun testTryConnectPorts() = withIsolatedTestDir { settingsDir, _ ->
        val mockFlowRepo = mockk<FlowRepository>(relaxed = true)
        every { mockFlowRepo.flows } returns MutableStateFlow(emptyList())
        val viewModel = FlowEditorViewModel(
            initialFlowName = "Default Flow",
            settingsPersistence = MockSettingsPersistence(settingsDir),
            notificationService = null,
            flowRepository = mockFlowRepo
        )
        runBlocking {
            awaitCondition { viewModel.state.value.flow.name == "Default Flow" }
        }

        viewModel.onEvent(FlowEvent.AddSystemNode("Log", Offset(100f, 100f)))
        viewModel.onEvent(FlowEvent.AddSystemNode("Log", Offset(200f, 200f)))

        val state = viewModel.state.value
        val flow = state.flow

        val nodeA = flow.nodes[0]
        val nodeB = flow.nodes[1]

        // 1. Same node - should do nothing (no connections, no pending)
        viewModel.onEvent(FlowEvent.TryConnectPorts(nodeA.id, "output", nodeA.id, "message", false))
        assertTrue(viewModel.state.value.flow.connections.isEmpty())
        assertTrue(viewModel.state.value.pendingConnection == null)

        // 2. Valid connection - should connect directly
        viewModel.onEvent(FlowEvent.TryConnectPorts(nodeA.id, "output", nodeB.id, "message", false))
        assertEquals(1, viewModel.state.value.flow.connections.size)
        assertTrue(viewModel.state.value.pendingConnection == null)

        // 3. To test incompatible or pending we would need different datatypes
        // Let's just assume the validation happens by checking pendingConnection state is clean for valid.
    }
}
