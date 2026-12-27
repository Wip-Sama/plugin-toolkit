package org.wip.plugintoolkit.features.flows.viewmodel

import androidx.compose.ui.geometry.Offset
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ParameterMetadata
import org.wip.plugintoolkit.api.ParameterRole
import org.wip.plugintoolkit.api.PluginInfo
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.api.Requirements
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.features.flows.history.AddGroupCommand
import org.wip.plugintoolkit.features.flows.history.AddLabelCommand
import org.wip.plugintoolkit.features.flows.history.AddNodeCommand
import org.wip.plugintoolkit.features.flows.history.CompositeCommand
import org.wip.plugintoolkit.features.flows.history.DeleteGroupCommand
import org.wip.plugintoolkit.features.flows.history.DeleteLabelCommand
import org.wip.plugintoolkit.features.flows.history.DeleteNodesCommand
import org.wip.plugintoolkit.features.flows.history.MoveGroupCommand
import org.wip.plugintoolkit.features.flows.history.MoveLabelCommand
import org.wip.plugintoolkit.features.flows.history.MoveNodesCommand
import org.wip.plugintoolkit.features.flows.history.ReplaceNodeCommand
import org.wip.plugintoolkit.features.flows.history.ResizeGroupCommand
import org.wip.plugintoolkit.features.flows.history.UpdateGroupCommand
import org.wip.plugintoolkit.features.flows.history.UpdateLabelCommand
import org.wip.plugintoolkit.features.flows.history.UpdateNodeCommand
import org.wip.plugintoolkit.features.flows.logic.FlowRepository
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.FlowGroup
import org.wip.plugintoolkit.features.flows.model.FlowLabel
import org.wip.plugintoolkit.features.flows.model.InputPort
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset as ModelOffset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FlowBoardElementsDelegateTest {

    private val flowRepository = mockk<FlowRepository>(relaxed = true)
    private val notificationService = mockk<NotificationService>(relaxed = true)
    private val delegate = FlowBoardElementsDelegate(
        nodeManager = FlowNodeManager(),
        flowRepository = flowRepository,
        notificationService = notificationService
    )

    private val pluginInfo = PluginInfo(id = "test.plugin", name = "Test", version = "1.0.0", description = "Test plugin")

    @Test
    fun addCapabilityNodeCreatesFallbackResultAndMirrorsOutputLocation() {
        val capability = Capability(
            name = "process",
            description = "Processes input",
            returnType = DataType.Primitive(PrimitiveType.STRING),
            parameters = mapOf(
                "input" to ParameterMetadata(type = DataType.Primitive(PrimitiveType.STRING), description = "Input param"),
                "outDir" to ParameterMetadata(
                    type = DataType.Primitive(PrimitiveType.STRING),
                    description = "Output dir",
                    role = ParameterRole.OUTPUT_LOCATION
                )
            ),
            outputs = null
        )

        val result = delegate.handleEvent(
            FlowEditorState(flow = Flow("F"), nextId = 1L),
            FlowEvent.AddCapabilityNode(pluginInfo, capability, Offset(120f, 80f))
        )!!

        assertEquals(1, result.state.flow.nodes.size)
        val node = assertIs<Node.CapabilityNode>(result.state.flow.nodes.first())
        assertEquals(listOf("input", "outDir"), node.inputs.map { it.id })
        assertEquals(listOf("result", "outDir"), node.outputs.map { it.id })
        assertIs<AddNodeCommand>(result.command)
        assertTrue(result.shouldRunTypeInference)
    }

    @Test
    fun addSubFlowAndExpandSubFlowHandleNormalAndCycleCases() {
        val subFlow = Flow(
            name = "Sub",
            nodes = listOf(
                Node.FlowInputNode(1L, ModelOffset(0f, 0f), outputs = listOf(OutputPort("input_data", "In", DataType.Primitive(PrimitiveType.STRING)))),
                Node.SystemNode(2L, ModelOffset(100f, 0f), "Log", "Log", listOf(InputPort("message", "Message", DataType.Primitive(PrimitiveType.STRING))), emptyList()),
                Node.FlowOutputNode(3L, ModelOffset(200f, 0f), inputs = listOf(InputPort("output_data", "Out", DataType.Primitive(PrimitiveType.STRING))))
            ),
            connections = listOf(Connection(1L, "input_data", 2L, "message"))
        )
        val mainFlow = Flow(name = "Main")
        val state = FlowEditorState(flow = mainFlow, flows = listOf(mainFlow, subFlow), nextId = 1L)

        // Normal add
        val added = delegate.handleEvent(state, FlowEvent.AddSubFlowNode("Sub", Offset(100f, 100f)))!!
        val subNode = assertIs<Node.SubFlowNode>(added.state.flow.nodes.first())
        assertEquals("Sub", subNode.flowName)
        assertEquals(1, subNode.inputMappings.size)
        assertEquals(1, subNode.outputMappings.size)

        // Self-cycle blocked
        val cycleAttempt = delegate.handleEvent(state, FlowEvent.AddSubFlowNode("Main", Offset(0f, 0f)))!!
        assertTrue(cycleAttempt.state.flow.nodes.isEmpty())
        verify { notificationService.toast(match<String> { it.contains("cyclic", ignoreCase = true) }) }

        // Expand subflow
        val expanded = delegate.handleEvent(added.state, FlowEvent.ExpandSubFlow(subNode.id))!!
        assertTrue(expanded.state.flow.nodes.none { it is Node.SubFlowNode })
        assertIs<CompositeCommand>(expanded.command)
    }

    @Test
    fun moveAndEndMoveNodeUpdateGroupContainmentAndRecordMoveCommand() {
        val node = Node.SystemNode(1L, ModelOffset(0f, 0f), "Log", "Log", emptyList(), emptyList())
        val group = FlowGroup(10L, "G", ModelOffset(100f, 100f), ModelOffset(300f, 200f), nodeIds = emptyList())
        val initial = FlowEditorState(flow = Flow("F", nodes = listOf(node), groups = listOf(group)))

        val moved = delegate.handleEvent(initial, FlowEvent.MoveNode(1L, Offset(150f, 150f), snap = false))!!.state
        val ended = delegate.handleEvent(moved, FlowEvent.EndMoveNode(1L))!!

        assertEquals(listOf(1L), ended.state.flow.groups.first().nodeIds)
        assertIs<MoveNodesCommand>(ended.command)
        assertTrue(ended.shouldRunTypeInference)
    }

    @Test
    fun deleteRefreshAndReplaceNodeWorkCleanly() {
        val cap = Capability(name = "cap", description = "d", returnType = DataType.Primitive(PrimitiveType.STRING))
        val capNode = Node.CapabilityNode(
            id = 1L,
            position = ModelOffset.Zero,
            pluginInfo = pluginInfo,
            capability = cap,
            inputs = emptyList(),
            outputs = listOf(OutputPort("result", "Result", DataType.Primitive(PrimitiveType.STRING))),
            isBroken = true
        )
        val state = FlowEditorState(flow = Flow("F", nodes = listOf(capNode)))

        // Missing manifest -> toast & unchanged
        every { flowRepository.getAvailableManifests() } returns emptyMap()
        val missingRefresh = delegate.handleEvent(state, FlowEvent.RefreshNode(1L))!!
        assertTrue(assertIs<Node.CapabilityNode>(missingRefresh.state.flow.nodes.first()).isBroken)
        verify { notificationService.toast(match<String> { it.contains("not found", ignoreCase = true) }) }

        // Available manifest -> healed
        every { flowRepository.getAvailableManifests() } returns mapOf(
            pluginInfo.id to PluginManifest(
                manifestVersion = "1.0",
                plugin = pluginInfo,
                requirements = Requirements(minMemoryMb = 0, minExecutionTimeMs = 0, targetAppVersion = "5.0.0"),
                capabilities = listOf(cap)
            )
        )
        val refreshed = delegate.handleEvent(state, FlowEvent.RefreshBrokenNodes)!!
        assertTrue(!assertIs<Node.CapabilityNode>(refreshed.state.flow.nodes.first()).isBroken)
        assertTrue(refreshed.shouldRunTypeInference)

        // Replace node
        val replacement = Node.SystemNode(1L, ModelOffset.Zero, "Log", "Log", emptyList(), emptyList())
        val replaced = delegate.handleEvent(
            refreshed.state,
            FlowEvent.ReplaceNode(1L, replacement, emptyMap(), emptyMap())
        )!!
        assertIs<Node.SystemNode>(replaced.state.flow.nodes.first())
        assertIs<ReplaceNodeCommand>(replaced.command)

        // Delete node
        val deleted = delegate.handleEvent(replaced.state, FlowEvent.DeleteNode(1L))!!
        assertTrue(deleted.state.flow.nodes.isEmpty())
        assertIs<DeleteNodesCommand>(deleted.command)
    }

    @Test
    fun groupAndLabelLifecycleOperationsProduceExpectedCommands() {
        var state = FlowEditorState(flow = Flow("F"))

        // Group CRUD + move + resize
        val addedGroup = delegate.handleEvent(state, FlowEvent.AddGroup(ModelOffset(12f, 18f)))!!
        val group = addedGroup.state.flow.groups.first()
        assertIs<AddGroupCommand>(addedGroup.command)

        val updatedGroup = delegate.handleEvent(addedGroup.state, FlowEvent.UpdateGroup(group.copy(title = "Renamed")))!!
        assertEquals("Renamed", updatedGroup.state.flow.groups.first().title)
        assertIs<UpdateGroupCommand>(updatedGroup.command)

        val nodeInside = Node.SystemNode(1L, ModelOffset(50f, 50f), "Log", "Log", emptyList(), emptyList())
        val withNode = updatedGroup.state.copy(
            flow = updatedGroup.state.flow.copy(
                nodes = listOf(nodeInside),
                groups = listOf(updatedGroup.state.flow.groups.first().copy(nodeIds = listOf(1L)))
            )
        )
        val movedGroup = delegate.handleEvent(withNode, FlowEvent.MoveGroup(group.id, ModelOffset(100f, 50f), snap = true))!!
        assertIs<MoveGroupCommand>(movedGroup.command)
        assertEquals(ModelOffset(150f, 100f), movedGroup.state.flow.nodes.first().position)

        val resizedGroup = delegate.handleEvent(
            movedGroup.state,
            FlowEvent.ResizeGroup(group.id, ModelOffset.Zero, ModelOffset(-999f, -999f), snap = true)
        )!!
        assertIs<ResizeGroupCommand>(resizedGroup.command)
        assertEquals(ModelOffset(150f, 100f), resizedGroup.state.flow.groups.first().size)

        val deletedGroup = delegate.handleEvent(resizedGroup.state, FlowEvent.DeleteGroup(resizedGroup.state.flow.groups.first()))!!
        assertTrue(deletedGroup.state.flow.groups.isEmpty())
        assertIs<DeleteGroupCommand>(deletedGroup.command)

        // Label CRUD + move
        val addedLabel = delegate.handleEvent(deletedGroup.state, FlowEvent.AddLabel(ModelOffset(10f, 20f)))!!
        val label = addedLabel.state.flow.labels.first()
        assertIs<AddLabelCommand>(addedLabel.command)

        val updatedLabel = delegate.handleEvent(addedLabel.state, FlowEvent.UpdateLabel(label.copy(text = "Hello")))!!
        assertEquals("Hello", updatedLabel.state.flow.labels.first().text)
        assertIs<UpdateLabelCommand>(updatedLabel.command)

        val movedLabel = delegate.handleEvent(updatedLabel.state, FlowEvent.MoveLabel(label.id, ModelOffset(50f, 50f), snap = true))!!
        assertIs<MoveLabelCommand>(movedLabel.command)

        val deletedLabel = delegate.handleEvent(movedLabel.state, FlowEvent.DeleteLabel(movedLabel.state.flow.labels.first()))!!
        assertTrue(deletedLabel.state.flow.labels.isEmpty())
        assertIs<DeleteLabelCommand>(deletedLabel.command)
    }

    @Test
    fun collapseAndNodeCollapseTogglesEmitUpdateNodeCommand() {
        val node = Node.SystemNode(1L, ModelOffset.Zero, "Log", "Log", emptyList(), emptyList())
        val state = FlowEditorState(flow = Flow("F", nodes = listOf(node)))

        val collapsed = delegate.handleEvent(state, FlowEvent.ToggleNodeCollapse(1L))!!
        assertTrue(collapsed.state.flow.nodes.first().isCollapsed)
        assertIs<UpdateNodeCommand>(collapsed.command)

        val inputsCollapsed = delegate.handleEvent(collapsed.state, FlowEvent.ToggleNodeInputsCollapse(1L))!!
        assertFalse(inputsCollapsed.state.flow.nodes.first().isInputsCollapsed)

        val outputsCollapsed = delegate.handleEvent(inputsCollapsed.state, FlowEvent.ToggleNodeOutputsCollapse(1L))!!
        assertFalse(outputsCollapsed.state.flow.nodes.first().isOutputsCollapsed)
    }
}
