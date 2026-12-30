package org.wip.plugintoolkit.features.flows.viewmodel

import io.mockk.mockk
import io.mockk.verify
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.features.flows.history.AddJunctionCommand
import org.wip.plugintoolkit.features.flows.history.ConnectPortsCommand
import org.wip.plugintoolkit.features.flows.history.DeleteConnectionSegmentCommand
import org.wip.plugintoolkit.features.flows.history.DeleteJunctionCommand
import org.wip.plugintoolkit.features.flows.history.DisconnectPortsCommand
import org.wip.plugintoolkit.features.flows.history.MoveBoardElementsCommand
import org.wip.plugintoolkit.features.flows.history.MoveJunctionCommand
import org.wip.plugintoolkit.features.flows.history.UpdateWaypointsCommand
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.FlowJunction
import org.wip.plugintoolkit.features.flows.model.InputPort
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset as ModelOffset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlowWireRoutingDelegateTest {

    private val notificationService = mockk<NotificationService>(relaxed = true)
    private val connectionManager = FlowConnectionManager(notificationService = notificationService)
    private val delegate = FlowWireRoutingDelegate(connectionManager, notificationService)

    private fun stringNode(id: Long): Node.SystemNode = Node.SystemNode(
        id = id,
        position = ModelOffset(id * 100f, 0f),
        title = "Node $id",
        systemAction = "Log",
        inputs = listOf(InputPort("in", "In", DataType.Primitive(PrimitiveType.STRING))),
        outputs = listOf(OutputPort("out", "Out", DataType.Primitive(PrimitiveType.STRING)))
    )

    private fun intNode(id: Long): Node.SystemNode = Node.SystemNode(
        id = id,
        position = ModelOffset(id * 100f, 0f),
        title = "Int $id",
        systemAction = "Log",
        inputs = listOf(InputPort("in", "In", DataType.Primitive(PrimitiveType.INT))),
        outputs = listOf(OutputPort("out", "Out", DataType.Primitive(PrimitiveType.INT)))
    )

    @Test
    fun connectAndDeletePortsProduceCommandsAndCancelPending() {
        val state = FlowEditorState(
            flow = Flow("F", nodes = listOf(stringNode(1L), stringNode(2L))),
            pendingConnection = PendingConnection(1L, "out", 2L, "in", DataType.Primitive(PrimitiveType.STRING), DataType.Primitive(PrimitiveType.STRING))
        )

        val cancelled = delegate.handleEvent(state, FlowEvent.CancelPendingConnection)!!.state
        assertNull(cancelled.pendingConnection)

        val connected = delegate.handleEvent(cancelled, FlowEvent.ConnectPorts(1L, "out", 2L, "in"))!!
        assertEquals(1, connected.state.flow.connections.size)
        assertIs<ConnectPortsCommand>(connected.command)
        assertTrue(connected.shouldRunTypeInference)

        val conn = connected.state.flow.connections.first()
        val deleted = delegate.handleEvent(connected.state, FlowEvent.DeleteConnection(conn))!!
        assertTrue(deleted.state.flow.connections.isEmpty())
        assertIs<DisconnectPortsCommand>(deleted.command)
    }

    @Test
    fun addJunctionAndBranchValidatesTypesAndCyclesAndCreatesBranches() {
        val conn = Connection(1L, "out", 2L, "in")
        val state = FlowEditorState(
            flow = Flow("F", nodes = listOf(stringNode(1L), stringNode(2L), stringNode(3L), intNode(4L)), connections = listOf(conn))
        )

        // Duplicate entrypoint rejected
        val dupEntry = delegate.handleEvent(
            state,
            FlowEvent.AddJunctionAndBranch(conn, ModelOffset(150f, 0f), branchSourceNodeId = 3L, branchSourcePortId = "out")
        )!!
        assertEquals(0, dupEntry.state.flow.junctions.size)
        verify { notificationService.toast(match<String> { it.contains("single entrypoint", ignoreCase = true) }) }

        // Incompatible target type rejected
        val badType = delegate.handleEvent(
            state,
            FlowEvent.AddJunctionAndBranch(conn, ModelOffset(150f, 0f), branchTargetNodeId = 4L, branchTargetPortId = "in")
        )!!
        assertEquals(0, badType.state.flow.junctions.size)
        verify { notificationService.toast(match<String> { it.contains("incompatible data types", ignoreCase = true) }) }

        // Valid target branch creates junction + 3 connections
        val branched = delegate.handleEvent(
            state,
            FlowEvent.AddJunctionAndBranch(conn, ModelOffset(150f, 0f), branchTargetNodeId = 3L, branchTargetPortId = "in")
        )!!
        assertEquals(1, branched.state.flow.junctions.size)
        assertEquals(3, branched.state.flow.connections.size)
        assertIs<AddJunctionCommand>(branched.command)
    }

    @Test
    fun splitConnectionAndFinalizeStructuredCreateIntermediateJunctionChains() {
        val conn = Connection(1L, "out", 2L, "in")
        val state = FlowEditorState(
            flow = Flow("F", nodes = listOf(stringNode(1L), stringNode(2L), stringNode(3L)), connections = listOf(conn))
        )

        val split = delegate.handleEvent(
            state,
            FlowEvent.SplitConnectionAndConnect(
                connection = conn,
                splitPosition = ModelOffset(150f, 0f),
                targetNodeId = 3L,
                targetPortId = "in",
                intermediatePoints = listOf(ModelOffset(150f, 80f))
            )
        )!!
        assertEquals(2, split.state.flow.junctions.size)
        assertEquals(4, split.state.flow.connections.size)
        assertIs<AddJunctionCommand>(split.command)
        assertTrue(split.shouldRunTypeInference)

        val structuredState = FlowEditorState(flow = Flow("S", nodes = listOf(stringNode(1L), stringNode(2L))))
        val structured = delegate.handleEvent(
            structuredState,
            FlowEvent.FinalizeStructuredConnectionWithPoints(
                sourceNodeId = 1L,
                sourcePortId = "out",
                targetNodeId = 2L,
                targetPortId = "in",
                points = listOf(ModelOffset(120f, 0f), ModelOffset(120f, 60f))
            )
        )!!
        assertEquals(2, structured.state.flow.junctions.size)
        assertEquals(3, structured.state.flow.connections.size)
    }

    @Test
    fun waypointAndSegmentOperationsUpdateGeometryAndEmitCommands() {
        val conn = Connection(1L, "out", 2L, "in")
        val state = FlowEditorState(
            flow = Flow("F", nodes = listOf(stringNode(1L), stringNode(2L)), connections = listOf(conn))
        )

        val addedWp = delegate.handleEvent(state, FlowEvent.AddWaypoint(conn, ModelOffset(150f, 50f), index = 0))!!
        assertEquals(listOf(ModelOffset(150f, 50f)), addedWp.state.flow.connections.first().waypoints)
        assertIs<UpdateWaypointsCommand>(addedWp.command)

        val connWithWp = addedWp.state.flow.connections.first()
        val movedWp = delegate.handleEvent(addedWp.state, FlowEvent.MoveWaypoint(connWithWp, 0, ModelOffset(160f, 60f)))!!
        assertEquals(listOf(ModelOffset(160f, 60f)), movedWp.state.flow.connections.first().waypoints)

        // Delete first segment turns waypoint into a junction
        val connMovedWp = movedWp.state.flow.connections.first()
        val deletedSeg = delegate.handleEvent(movedWp.state, FlowEvent.DeleteConnectionSegment(connMovedWp, segmentIndex = 0))!!
        assertEquals(1, deletedSeg.state.flow.junctions.size)
        assertIs<DeleteConnectionSegmentCommand>(deletedSeg.command)

        // Delete waypoint back on original
        val deletedWp = delegate.handleEvent(movedWp.state, FlowEvent.DeleteWaypoint(connMovedWp, 0))!!
        assertTrue(deletedWp.state.flow.connections.first().waypoints.isEmpty())
    }

    @Test
    fun moveEndMoveAndDeleteJunctionAndFloatingConnectionWorkProperly() {
        val junc = FlowJunction(10L, ModelOffset(150f, 0f))
        val c1 = Connection(1L, "out", -1L, "", targetJunctionId = 10L)
        val c2 = Connection(-1L, "", 2L, "in", sourceJunctionId = 10L)
        val state = FlowEditorState(
            flow = Flow("F", nodes = listOf(stringNode(1L), stringNode(2L)), junctions = listOf(junc), connections = listOf(c1, c2))
        )

        val transient = delegate.handleEvent(state, FlowEvent.MoveJunction(10L, ModelOffset(10f, 20f), isTransient = true))!!
        assertNull(transient.command)
        assertEquals(ModelOffset(160f, 20f), transient.state.flow.junctions.first().position)

        val committed = delegate.handleEvent(state, FlowEvent.MoveJunction(10L, ModelOffset(10f, 20f), isTransient = false))!!
        assertIs<MoveJunctionCommand>(committed.command)

        val endMove = delegate.handleEvent(
            state,
            FlowEvent.EndMoveJunction(pointMoves = mapOf(10L to (ModelOffset(150f, 0f) to ModelOffset(160f, 20f))))
        )!!
        assertIs<MoveJunctionCommand>(endMove.command)

        val endSeg = delegate.handleEvent(state, FlowEvent.EndMoveSegment(Connection(1L, "out", 2L, "in"), 0, ModelOffset(10f, 0f)))!!
        assertIs<MoveBoardElementsCommand>(endSeg.command)

        val deletedJunc = delegate.handleEvent(state, FlowEvent.DeleteJunction(10L))!!
        assertTrue(deletedJunc.state.flow.junctions.isEmpty())
        assertIs<DeleteJunctionCommand>(deletedJunc.command)

        val floating = delegate.handleEvent(
            FlowEditorState(flow = Flow("F", nodes = listOf(stringNode(1L)))),
            FlowEvent.CreateFloatingConnection(1L, "out", ModelOffset(200f, 200f))
        )!!
        assertEquals(1, floating.state.flow.connections.size)
        assertEquals(Connection.FLOATING_NODE_ID, floating.state.flow.connections.first().targetNodeId)
    }
}
