package org.wip.plugintoolkit.features.flows.viewmodel

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset as ModelOffset
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.plugin.model.InstalledPlugin
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.ConnectionCurveStyle
import org.wip.plugintoolkit.features.settings.model.FlowSettings
import org.wip.plugintoolkit.features.settings.model.OrthogonalStepMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FlowPersistenceDelegateTest {

    private val flowRepository = mockk<FlowRepository>(relaxed = true)
    private val settingsRepository = mockk<SettingsRepository>(relaxed = true)
    private val elementsDelegate = FlowBoardElementsDelegate(FlowNodeManager(), flowRepository, null)
    private val delegate = FlowPersistenceDelegate(flowRepository, settingsRepository, elementsDelegate)

    @Test
    fun buildInitialLoadedStateAppliesSettingsDefaultsAndComputesNextId() {
        every { settingsRepository.settings } returns MutableStateFlow(
            AppSettings(
                flows = FlowSettings(
                    autosave = true,
                    defaultConnectionStyle = ConnectionCurveStyle.Orthogonal,
                    defaultConnectionRoundness = 0.75f,
                    defaultOrthogonalStepMode = OrthogonalStepMode.Middle,
                    defaultOrthogonalPortLead = true,
                    hideConnectionPointsUnlessHovered = true
                )
            )
        )
        every { settingsRepository.isLoaded } returns MutableStateFlow(true)

        val targetFlow = Flow(
            name = "MyFlow",
            nodes = listOf(Node.SystemNode(5L, ModelOffset.Zero, "Log", "Log", emptyList(), emptyList()))
        )
        val loaded = delegate.buildInitialLoadedState(FlowEditorState(), "MyFlow", listOf(targetFlow))

        assertTrue(delegate.isAutoSaveEnabled())
        assertEquals(6L, loaded.nextId)
        assertEquals(ConnectionCurveStyle.Orthogonal, loaded.connectionCurveStyle)
        assertEquals(0.75f, loaded.connectionRoundness)
        assertEquals(OrthogonalStepMode.Middle, loaded.orthogonalStepMode)
        assertTrue(loaded.orthogonalPortLead)
        assertTrue(loaded.hideConnectionPointsUnlessHovered)
        assertFalse(loaded.hasUnsavedChanges)
    }

    @Test
    fun saveAndSaveAsRespectReadOnlyAndBlankNames() {
        val readOnlyState = FlowEditorState(flow = Flow("Locked"), isReadOnly = true, hasUnsavedChanges = true)
        assertTrue(delegate.save(readOnlyState, bypassReadOnly = false).hasUnsavedChanges)
        verify(exactly = 0) { flowRepository.saveFlow(any()) }

        assertFalse(delegate.save(readOnlyState, bypassReadOnly = true).hasUnsavedChanges)
        verify(exactly = 1) { flowRepository.saveFlow(Flow("Locked")) }

        val blankState = FlowEditorState(flow = Flow(""), hasUnsavedChanges = true)
        assertTrue(delegate.save(blankState, bypassReadOnly = true).hasUnsavedChanges)
        assertTrue(delegate.saveAs(blankState, "", bypassReadOnly = true).hasUnsavedChanges)

        assertFalse(delegate.saveAs(readOnlyState, "CopyFlow", bypassReadOnly = true).hasUnsavedChanges)
        verify(exactly = 1) { flowRepository.saveFlow(Flow("CopyFlow")) }
    }

    @Test
    fun computeReadOnlyStateDetectsRunningAndSubflowUsage() {
        every { flowRepository.isFlowLocked("Target") } returns true
        val parent = Flow(
            name = "Parent",
            nodes = listOf(
                Node.SubFlowNode(
                    id = 1L,
                    position = ModelOffset.Zero,
                    flowName = "Target",
                    inputs = emptyList(),
                    outputs = emptyList()
                )
            )
        )
        val state = FlowEditorState(flow = Flow("Target"), flows = listOf(Flow("Target"), parent))
        val computed = delegate.computeReadOnlyState(state)

        assertTrue(computed.isReadOnly)
        assertEquals(listOf(ReadOnlyReason.Running, ReadOnlyReason.UsedInOtherFlows), computed.readOnlyReasons)

        val blankComputed = delegate.computeReadOnlyState(FlowEditorState(flow = Flow("")))
        assertFalse(blankComputed.isReadOnly)
        assertTrue(blankComputed.readOnlyReasons.isEmpty())
    }

    @Test
    fun flowEditorViewModelPluginManifestsReactivelyTracksPluginManagerWithoutKoin() = runBlocking {
        val flowsFlow = MutableStateFlow(listOf(Flow("ReactiveFlow")))
        val installedFlow = MutableStateFlow(emptyList<InstalledPlugin>())
        val loadedFlow = MutableStateFlow(emptySet<String>())
        val pluginManager = mockk<PluginManager>(relaxed = true)
        val manifest = PluginManifest(
            manifestVersion = "1.0",
            plugin = PluginInfo(id = "p1", name = "P1", version = "1.0.0", description = "Test plugin"),
            requirements = Requirements(minMemoryMb = 0, minExecutionTimeMs = 0, targetAppVersion = "5.0.0"),
            capabilities = listOf(Capability(name = "run", description = "Run", returnType = DataType.Primitive(PrimitiveType.STRING)))
        )

        every { flowRepository.flows } returns flowsFlow
        every { pluginManager.installedPlugins } returns installedFlow
        every { pluginManager.loadedPlugins } returns loadedFlow
        every { pluginManager.getManifest("p1") } returns manifest

        val vm = FlowEditorViewModel(
            initialFlowName = "ReactiveFlow",
            flowRepository = flowRepository,
            pluginManager = pluginManager
        )
        assertTrue(vm.pluginManifests.value.isEmpty())

        installedFlow.value = listOf(
            InstalledPlugin(
                pkg = "p1",
                name = "P1",
                version = "1.0.0",
                installPath = "/tmp/p1.jar",
                isEnabled = true,
                isValidated = true
            )
        )
        loadedFlow.value = setOf("p1")

        for (i in 1..50) {
            if (vm.pluginManifests.value.size == 1) break
            delay(10)
        }
        assertEquals(listOf(manifest), vm.pluginManifests.value)
    }
}
