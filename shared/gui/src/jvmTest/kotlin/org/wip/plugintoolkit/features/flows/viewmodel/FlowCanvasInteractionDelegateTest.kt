package org.wip.plugintoolkit.features.flows.viewmodel

import androidx.compose.ui.geometry.Offset
import io.mockk.mockk
import io.mockk.verify
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.features.flows.history.CompositeCommand
import org.wip.plugintoolkit.features.flows.history.DeleteNodesCommand
import org.wip.plugintoolkit.features.flows.history.PaintElementsCommand
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.FlowGroup
import org.wip.plugintoolkit.features.flows.model.FlowJunction
import org.wip.plugintoolkit.features.flows.model.FlowLabel
import org.wip.plugintoolkit.features.flows.model.InputPort
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset as ModelOffset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.ConnectionCurveStyle
import org.wip.plugintoolkit.features.settings.model.OrthogonalStepMode
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PrimitiveType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlowCanvasInteractionDelegateTest {

    private val notificationService = mockk<NotificationService>(relaxed = true)
    private val settingsRepository = mockk<SettingsRepository>(relaxed = true)
    private val clipboard = InMemoryFlowClipboardService()
    private val delegate = FlowCanvasInteractionDelegate(
        nodeManager = FlowNodeManager(),
        clipboardService = clipboard,
        settingsRepository = settingsRepository,
        notificationService = notificationService
    )

    private fun testNode(id: Long, pos: ModelOffset = ModelOffset.Zero, color: String? = null): Node.SystemNode =
        Node.SystemNode(
            id = id,
            position = pos,
            title = "Node $id",
            systemAction = "Log",
            inputs = listOf(InputPort("in", "In", DataType.Primitive(PrimitiveType.ANY))),
            outputs = listOf(OutputPort("out", "Out", DataType.Primitive(PrimitiveType.ANY))),
            color = color
        )

    @Test
    fun panZoomAndZoomBoundsWorkAsExpected() {
        val initial = FlowEditorState(offset = ModelOffset(10f, 20f), scale = 1.0f)
        val panned = delegate.pan(initial, Offset(15f, -5f))
        assertEquals(ModelOffset(25f, 15f), panned.offset)

        val zoomedNormal = delegate.zoom(initial, delta = 1f, focusPosition = Offset(100f, 100f), isShiftPressed = false)
        assertEquals(1.05f, zoomedNormal.scale, 0.001f)

        val zoomedShiftOut = delegate.zoom(initial, delta = -1f, focusPosition = Offset(100f, 100f), isShiftPressed = true)
        assertEquals(1f / 1.20f, zoomedShiftOut.scale, 0.001f)

        assertEquals(5.0f, delegate.setZoom(initial, 99f).scale)
        assertEquals(0.1f, delegate.setZoom(initial, 0.001f).scale)
        assertEquals(1.25f, delegate.zoomIn(initial).scale)
        assertEquals(0.75f, delegate.zoomOut(initial).scale)
        assertEquals(1.0f, delegate.resetZoom(zoomedNormal).scale)
    }

    @Test
    fun resetBoardClearsNodesAndConnectionsAndRecordsCommand() {
        val node = testNode(1L)
        val conn = Connection(1L, "out", 2L, "in")
        val state = FlowEditorState(
            flow = Flow("F", nodes = listOf(node), connections = listOf(conn)),
            offset = ModelOffset(50f, 60f),
            scale = 2.0f
        )

        val result = delegate.resetBoard(state)
        assertTrue(result.state.flow.nodes.isEmpty())
        assertTrue(result.state.flow.connections.isEmpty())
        assertEquals(ModelOffset.Zero, result.state.offset)
        assertEquals(1.0f, result.state.scale)
        assertTrue(result.state.hasUnsavedChanges)
        assertIs<DeleteNodesCommand>(result.command)

        val emptyResult = delegate.resetBoard(FlowEditorState(flow = Flow("Empty")))
        assertNull(emptyResult.command)
    }

    @Test
    fun selectionAndToggleEventsUpdateSelectedSets() {
        var state = FlowEditorState()
        state = delegate.handleEvent(state, FlowEvent.SelectNodes(setOf(1L, 2L)))!!.state
        state = delegate.handleEvent(state, FlowEvent.SelectGroups(setOf(10L)))!!.state
        state = delegate.handleEvent(state, FlowEvent.SelectLabels(setOf(20L)))!!.state
        state = delegate.handleEvent(state, FlowEvent.SelectPoints(setOf(30L)))!!.state
        assertEquals(setOf(1L, 2L), state.selectedNodeIds)

        state = delegate.handleEvent(state, FlowEvent.ToggleGroupSelection(10L))!!.state
        state = delegate.handleEvent(state, FlowEvent.ToggleGroupSelection(11L))!!.state
        state = delegate.handleEvent(state, FlowEvent.ToggleLabelSelection(21L))!!.state
        state = delegate.handleEvent(state, FlowEvent.TogglePointSelection(30L))!!.state
        assertEquals(setOf(11L), state.selectedGroupIds)
        assertEquals(setOf(20L, 21L), state.selectedLabelIds)
        assertTrue(state.selectedPointIds.isEmpty())

        val cleared = delegate.handleEvent(state, FlowEvent.ClearSelection)!!.state
        assertTrue(cleared.selectedNodeIds.isEmpty())
        assertTrue(cleared.selectedGroupIds.isEmpty())
        assertTrue(cleared.selectedLabelIds.isEmpty())
        assertTrue(cleared.selectedPointIds.isEmpty())
    }

    @Test
    fun deleteSelectedNodesCascadesConnectionsAndDeletesLabelsGroupsAndPoints() {
        val n1 = testNode(1L)
        val n2 = testNode(2L)
        val j1 = FlowJunction(10L, ModelOffset(50f, 50f))
        val l1 = FlowLabel(20L, "Note", ModelOffset.Zero)
        val g1 = FlowGroup(30L, "Grp", ModelOffset.Zero, ModelOffset(200f, 200f), nodeIds = listOf(1L))
        val conn = Connection(1L, "out", 2L, "in")
        val state = FlowEditorState(
            flow = Flow("F", nodes = listOf(n1, n2), connections = listOf(conn), junctions = listOf(j1), labels = listOf(l1), groups = listOf(g1)),
            selectedNodeIds = setOf(1L),
            selectedLabelIds = setOf(20L),
            selectedGroupIds = setOf(30L),
            selectedPointIds = setOf(10L)
        )

        val result = delegate.handleEvent(state, FlowEvent.DeleteSelectedNodes)!!
        assertEquals(listOf(n2), result.state.flow.nodes)
        assertTrue(result.state.flow.connections.isEmpty())
        assertTrue(result.state.flow.labels.isEmpty())
        assertTrue(result.state.flow.groups.isEmpty())
        assertTrue(result.state.flow.junctions.isEmpty())
        assertTrue(result.shouldRunTypeInference)
        assertIs<CompositeCommand>(result.command)
    }

    @Test
    fun paintWashAndEyedropperToolsUpdateStateAndElements() {
        val n1 = testNode(1L)
        val n2 = testNode(2L)
        val conn = Connection(1L, "out", 2L, "in", color = "#111111")
        val grp = FlowGroup(3L, "G", ModelOffset.Zero, ModelOffset(100f, 100f))
        val lbl = FlowLabel(4L, "L", ModelOffset.Zero)
        val junc = FlowJunction(5L, ModelOffset.Zero)
        var state = FlowEditorState(
            flow = Flow("F", nodes = listOf(n1, n2), connections = listOf(conn), groups = listOf(grp), labels = listOf(lbl), junctions = listOf(junc)),
            activePaintColor = "#FF0000"
        )

        state = delegate.handleEvent(state, FlowEvent.TogglePaintTool)!!.state
        assertTrue(state.isPaintToolActive)
        state = delegate.handleEvent(state, FlowEvent.ToggleWashTool)!!.state
        assertFalse(state.isPaintToolActive)
        assertTrue(state.isWashToolActive)
        state = delegate.handleEvent(state, FlowEvent.ToggleEyedropper)!!.state
        assertFalse(state.isWashToolActive)
        assertTrue(state.isEyedropperActive)

        state = delegate.handleEvent(state, FlowEvent.SampleColor("#00FF00"))!!.state
        assertEquals("#00FF00", state.activePaintColor)
        assertFalse(state.isEyedropperActive)
        verify { notificationService.toast("Sampled color: #00FF00") }

        // Single paint without force preserves existing connection color
        val paintNoForce = delegate.handleEvent(state, FlowEvent.PaintNode(1L, isForce = false))!!
        assertEquals("#00FF00", paintNoForce.state.flow.nodes.first { it.id == 1L }.color)
        assertEquals("#111111", paintNoForce.state.flow.connections.first().color)
        assertIs<PaintElementsCommand>(paintNoForce.command)

        // Single paint with force overwrites connection color
        val paintForce = delegate.handleEvent(state, FlowEvent.PaintNode(1L, isForce = true))!!
        assertEquals("#00FF00", paintForce.state.flow.connections.first().color)

        // Multi-selection paint & wash
        val selectedState = paintForce.state.copy(
            selectedNodeIds = setOf(1L, 2L),
            selectedGroupIds = setOf(3L),
            selectedLabelIds = setOf(4L),
            selectedPointIds = setOf(5L)
        )
        val paintedSel = delegate.handleEvent(selectedState, FlowEvent.PaintSelection)!!.state
        assertEquals("#00FF00", paintedSel.flow.groups.first().color)
        assertEquals("#00FF00", paintedSel.flow.labels.first().color)
        assertEquals("#00FF00", paintedSel.flow.junctions.first().color)

        val washedSel = delegate.handleEvent(paintedSel, FlowEvent.WashSelection)!!.state
        assertNull(washedSel.flow.nodes.first().color)
        assertNull(washedSel.flow.groups.first().color)
        assertNull(washedSel.flow.labels.first().color)
        assertNull(washedSel.flow.junctions.first().color)
        assertNull(washedSel.flow.connections.first().color)

        val paintedConn = delegate.handleEvent(washedSel, FlowEvent.PaintConnection(washedSel.flow.connections.first()))!!.state
        assertEquals("#00FF00", paintedConn.flow.connections.first().color)
        val washedConn = delegate.handleEvent(paintedConn, FlowEvent.WashConnection(paintedConn.flow.connections.first()))!!.state
        assertNull(washedConn.flow.connections.first().color)
    }

    @Test
    fun copyAndPasteRemapsElementIdsAndPreservesConnections() {
        val n1 = testNode(1L, ModelOffset(0f, 0f))
        val n2 = testNode(2L, ModelOffset(200f, 0f))
        val conn = Connection(1L, "out", 2L, "in")
        val grp = FlowGroup(10L, "G", ModelOffset(0f, 0f), ModelOffset(300f, 200f), nodeIds = listOf(1L))
        val lbl = FlowLabel(20L, "L", ModelOffset(50f, 50f))
        val state = FlowEditorState(
            flow = Flow("F", nodes = listOf(n1, n2), connections = listOf(conn), groups = listOf(grp), labels = listOf(lbl)),
            nextId = 3L,
            selectedNodeIds = setOf(1L, 2L),
            selectedGroupIds = setOf(10L),
            selectedLabelIds = setOf(20L)
        )

        delegate.handleEvent(state, FlowEvent.CopySelectedNodes)
        val pasted = delegate.handleEvent(state, FlowEvent.PasteNodes(Offset(500f, 500f)))!!

        assertEquals(4, pasted.state.flow.nodes.size)
        assertEquals(2, pasted.state.flow.connections.size)
        assertEquals(2, pasted.state.flow.groups.size)
        assertEquals(2, pasted.state.flow.labels.size)
        assertEquals(setOf(3L, 4L), pasted.state.selectedNodeIds)
        assertTrue(pasted.shouldRunTypeInference)
        assertIs<CompositeCommand>(pasted.command)
        val newConn = pasted.state.flow.connections.last()
        assertEquals(3L, newConn.sourceNodeId)
        assertEquals(4L, newConn.targetNodeId)
    }

    @Test
    fun styleAndDisplayEventsUpdateStateAndSettingsRepository() {
        var state = FlowEditorState(flow = Flow("F"))
        state = delegate.handleEvent(state, FlowEvent.UpdateConnectionCurveStyle(ConnectionCurveStyle.Orthogonal))!!.state
        assertEquals(ConnectionCurveStyle.Orthogonal, state.connectionCurveStyle)
        assertEquals(ConnectionCurveStyle.Orthogonal, state.flow.connectionCurveStyle)

        state = delegate.handleEvent(state, FlowEvent.UpdateConnectionRoundness(0.8f))!!.state
        assertEquals(0.8f, state.connectionRoundness)

        state = delegate.handleEvent(state, FlowEvent.UpdateOrthogonalStepMode(OrthogonalStepMode.Middle))!!.state
        assertEquals(OrthogonalStepMode.Middle, state.orthogonalStepMode)

        state = delegate.handleEvent(state, FlowEvent.UpdateOrthogonalPortLead(true))!!.state
        assertTrue(state.orthogonalPortLead)

        state = delegate.handleEvent(state, FlowEvent.ToggleStructuredConnectionMode)!!.state
        assertTrue(state.isAdvancedConnectionMode)

        state = delegate.handleEvent(state, FlowEvent.ToggleHideConnectionPorts)!!.state
        assertTrue(state.hideConnectionPointsUnlessHovered)
        verify { settingsRepository.updateSettings(any<(AppSettings) -> AppSettings>()) }
    }
}
