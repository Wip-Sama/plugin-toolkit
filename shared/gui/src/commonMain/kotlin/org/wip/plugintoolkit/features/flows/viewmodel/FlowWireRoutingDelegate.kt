package org.wip.plugintoolkit.features.flows.viewmodel

import org.wip.plugintoolkit.api.CompatibilityResult
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.checkSemanticCompatibility
import org.wip.plugintoolkit.api.format
import org.wip.plugintoolkit.api.isCompatibleWith
import org.wip.plugintoolkit.core.model.localizedWithArgs
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.features.flows.history.AddJunctionCommand
import org.wip.plugintoolkit.features.flows.history.AddNodeCommand
import org.wip.plugintoolkit.features.flows.history.CompositeCommand
import org.wip.plugintoolkit.features.flows.history.ConnectPortsCommand
import org.wip.plugintoolkit.features.flows.history.DeleteConnectionSegmentCommand
import org.wip.plugintoolkit.features.flows.history.DeleteJunctionCommand
import org.wip.plugintoolkit.features.flows.history.DisconnectPortsCommand
import org.wip.plugintoolkit.features.flows.history.FlowCommand
import org.wip.plugintoolkit.features.flows.history.MoveBoardElementsCommand
import org.wip.plugintoolkit.features.flows.history.MoveJunctionCommand
import org.wip.plugintoolkit.features.flows.history.UpdateConnectionOrderCommand
import org.wip.plugintoolkit.features.flows.history.UpdateWaypointsCommand
import org.wip.plugintoolkit.features.flows.logic.FlowCycleDetector
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.FlowJunction
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset as ModelOffset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.flow_editor_input_already_connected_error

internal class FlowWireRoutingDelegate(
    private val connectionManager: FlowConnectionManager,
    private val notificationService: NotificationService?
) {
    private companion object {
        const val SINGLE_ENTRYPOINT_ERROR = "Connections must have a single entrypoint"
        const val INCOMPATIBLE_SEMANTICS_ERROR = "Cannot connect: semantic types are incompatible"
        const val CYCLE_ERROR = "Cannot connect: Connecting these ports would create a loop (Directed Cyclic Graph). Enforcing Directed Acyclic Graph (DAG)."
    }

    fun handleEvent(currentState: FlowEditorState, event: FlowEvent): FlowEventResult? = when (event) {
        is FlowEvent.ConnectPorts -> connectPorts(currentState, event)
        is FlowEvent.TryConnectPorts -> tryConnectPorts(currentState, event)
        is FlowEvent.CancelPendingConnection -> FlowEventResult(currentState.copy(pendingConnection = null))
        is FlowEvent.AutoConvertAndConnect -> autoConvertAndConnect(currentState, event)
        is FlowEvent.DeleteConnection -> deleteConnection(currentState, event.connection)
        is FlowEvent.UpdateConnectionOrder -> updateConnectionOrder(
            currentState,
            connectionManager.handleUpdateConnectionOrder(currentState, event.connection, event.newOrderIndex)
        )
        is FlowEvent.MoveConnectionFirst -> updateConnectionOrder(
            currentState,
            connectionManager.handleMoveConnectionFirst(currentState, event.connection)
        )
        is FlowEvent.MoveConnectionLast -> updateConnectionOrder(
            currentState,
            connectionManager.handleMoveConnectionLast(currentState, event.connection)
        )
        is FlowEvent.AddJunctionAndBranch -> addJunctionAndBranch(currentState, event)
        is FlowEvent.SplitConnectionAndConnect -> splitConnectionAndConnect(currentState, event)
        is FlowEvent.FinalizeStructuredConnectionWithPoints -> finalizeStructuredConnectionWithPoints(currentState, event)
        is FlowEvent.NormalizeWirePoints -> normalizeWirePoints(currentState)
        is FlowEvent.AddWaypoint -> addWaypoint(currentState, event)
        is FlowEvent.MoveWaypoint -> moveWaypoint(currentState, event)
        is FlowEvent.DeleteWaypoint -> deleteWaypoint(currentState, event)
        is FlowEvent.DeleteConnectionSegment -> deleteConnectionSegment(currentState, event)
        is FlowEvent.MoveJunction -> moveJunction(currentState, event)
        is FlowEvent.EndMoveJunction -> endMoveJunction(currentState, event)
        is FlowEvent.MoveSegment -> moveSegment(currentState, event)
        is FlowEvent.EndMoveSegment -> endMoveSegment(currentState, event)
        is FlowEvent.DeleteJunction -> deleteJunction(currentState, event.junctionId)
        is FlowEvent.CreateFloatingConnection -> createFloatingConnection(currentState, event)
        is FlowEvent.ConnectPortsWithWaypoints -> connectPortsWithWaypoints(currentState, event)
        else -> null
    }

    private fun findMatchingConnection(
        connections: List<Connection>,
        target: Connection,
        allowExactMatch: Boolean = true
    ): Connection? = connections.find {
        (allowExactMatch && it == target) || (
            it.sourceNodeId == target.sourceNodeId &&
                it.sourcePortId == target.sourcePortId &&
                it.targetNodeId == target.targetNodeId &&
                it.targetPortId == target.targetPortId &&
                it.sourceJunctionId == target.sourceJunctionId &&
                it.targetJunctionId == target.targetJunctionId
            )
    }

    private fun validateSourceToTargetPort(
        flow: Flow,
        sourceNodeId: Long,
        sourceJunctionId: Long?,
        sourcePort: OutputPort?,
        targetNodeId: Long,
        targetPortId: String,
        targetJunctionId: Long? = null
    ): Boolean {
        val tgtNode = flow.nodes.find { it.id == targetNodeId }
        val tgtPort = tgtNode?.inputs?.find { it.id == targetPortId }
        if (tgtPort != null && tgtPort.dataType !is DataType.Array && flow.isInputPortAlreadyConnected(targetNodeId, targetPortId)) {
            notificationService?.toast(Res.string.flow_editor_input_already_connected_error.localizedWithArgs(targetPortId))
            return false
        }
        if (sourcePort != null && tgtPort != null) {
            if (!sourcePort.dataType.isCompatibleWith(tgtPort.dataType)) {
                notificationService?.toast("Cannot connect: incompatible data types (${sourcePort.dataType.format()} cannot connect to ${tgtPort.dataType.format()})")
                return false
            }
            if (sourcePort.semanticTypes.isNotEmpty() && tgtPort.semanticTypes.isNotEmpty()) {
                val semCheck = checkSemanticCompatibility(sourcePort.semanticTypes, tgtPort.semanticTypes)
                if (semCheck is CompatibilityResult.Incompatible) {
                    notificationService?.toast(INCOMPATIBLE_SEMANTICS_ERROR)
                    return false
                }
            }
            val createsCycle = if (sourceJunctionId != null || targetJunctionId != null) {
                FlowCycleDetector.wouldCreateCycle(
                    sourceNodeId = sourceNodeId,
                    sourceJunctionId = sourceJunctionId,
                    targetNodeId = targetNodeId,
                    targetJunctionId = targetJunctionId,
                    connections = flow.connections
                )
            } else {
                FlowCycleDetector.wouldCreateCycle(sourceNodeId, targetNodeId, flow.connections)
            }
            if (createsCycle) {
                notificationService?.toast(CYCLE_ERROR)
                return false
            }
        }
        return true
    }

    private fun resolveSourceFromEntrypoint(flow: Flow, epInfo: Pair<Long, String>?): Pair<Node, OutputPort>? {
        if (epInfo == null) return null
        val srcNode = flow.nodes.find { it.id == epInfo.first }
        val srcPort = srcNode?.outputs?.find { it.id == epInfo.second }
        return if (srcNode != null && srcPort != null) srcNode to srcPort else null
    }

    private fun connectPorts(currentState: FlowEditorState, event: FlowEvent.ConnectPorts): FlowEventResult {
        val newState = connectionManager.handleConnectPorts(
            currentState,
            event.sourceNodeId,
            event.sourcePortId,
            event.targetNodeId,
            event.targetPortId
        )
        val pendingCommand = if (newState !== currentState) {
            val addedConn = newState.flow.connections.firstOrNull { it !in currentState.flow.connections }
            val removedConns = currentState.flow.connections.filter { it !in newState.flow.connections }
            addedConn?.let { ConnectPortsCommand(it, removedConns, currentState.flow.connections) }
        } else {
            null
        }
        return FlowEventResult(state = newState, command = pendingCommand, shouldRunTypeInference = true)
    }

    private fun tryConnectPorts(currentState: FlowEditorState, event: FlowEvent.TryConnectPorts): FlowEventResult {
        val newState = connectionManager.handleTryConnectPorts(
            currentState,
            event.sourceNodeId,
            event.sourcePortId,
            event.targetNodeId,
            event.targetPortId,
            event.isShiftPressed
        )
        if (newState !== currentState && newState.flow.connections != currentState.flow.connections) {
            val addedNode = newState.flow.nodes.firstOrNull { it !in currentState.flow.nodes }
            val addedConns = newState.flow.connections.filter { it !in currentState.flow.connections }
            val removedConns = currentState.flow.connections.filter { it !in newState.flow.connections }
            val pendingCommand = if (addedNode != null) {
                val commands = mutableListOf<FlowCommand>(AddNodeCommand(addedNode))
                addedConns.forEach { conn ->
                    commands.add(ConnectPortsCommand(conn, if (conn == addedConns.last()) removedConns else emptyList(), currentState.flow.connections))
                }
                CompositeCommand("Auto convert and connect", commands)
            } else if (addedConns.isNotEmpty()) {
                ConnectPortsCommand(addedConns.first(), removedConns, currentState.flow.connections)
            } else {
                null
            }
            return FlowEventResult(state = newState, command = pendingCommand, shouldRunTypeInference = true)
        }
        return FlowEventResult(state = newState)
    }

    private fun autoConvertAndConnect(currentState: FlowEditorState, event: FlowEvent.AutoConvertAndConnect): FlowEventResult {
        val newState = connectionManager.handleAutoConvertAndConnect(
            currentState,
            event.sourceNodeId,
            event.sourcePortId,
            event.targetNodeId,
            event.targetPortId
        )
        val pendingCommand = if (newState !== currentState) {
            val addedNode = newState.flow.nodes.firstOrNull { it !in currentState.flow.nodes }
            val addedConns = newState.flow.connections.filter { it !in currentState.flow.connections }
            val removedConns = currentState.flow.connections.filter { it !in newState.flow.connections }
            val commands = mutableListOf<FlowCommand>()
            if (addedNode != null) commands.add(AddNodeCommand(addedNode))
            addedConns.forEach { conn ->
                commands.add(ConnectPortsCommand(conn, if (conn == addedConns.last()) removedConns else emptyList(), currentState.flow.connections))
            }
            CompositeCommand("Auto convert and connect", commands)
        } else {
            null
        }
        return FlowEventResult(state = newState, command = pendingCommand, shouldRunTypeInference = true)
    }

    private fun deleteConnection(currentState: FlowEditorState, connection: Connection): FlowEventResult {
        val beforeFlow = currentState.flow
        val newState = connectionManager.handleDeleteConnection(currentState, connection)
        val pendingCommand = if (newState !== currentState) {
            val updatedConnSet = newState.flow.connections.toSet()
            val updatedJuncIds = newState.flow.junctions.map { j -> j.id }.toSet()
            val removedConns = beforeFlow.connections.filter { it !in updatedConnSet }
            val removedJuncs = beforeFlow.junctions.filter { it.id !in updatedJuncIds }
            DisconnectPortsCommand(
                connection = connection,
                cascadeConnections = removedConns.filter { it != connection },
                cascadeJunctions = removedJuncs
            )
        } else {
            null
        }
        return FlowEventResult(state = newState, command = pendingCommand, shouldRunTypeInference = true)
    }

    private fun updateConnectionOrder(currentState: FlowEditorState, newState: FlowEditorState): FlowEventResult {
        val pendingCommand = if (newState !== currentState && newState.flow.connections != currentState.flow.connections) {
            UpdateConnectionOrderCommand(currentState.flow.connections, newState.flow.connections)
        } else {
            null
        }
        return FlowEventResult(state = newState, command = pendingCommand)
    }

    private fun addJunctionAndBranch(currentState: FlowEditorState, event: FlowEvent.AddJunctionAndBranch): FlowEventResult {
        if (event.branchSourceNodeId != null && event.branchSourcePortId != null) {
            if (currentState.flow.hasExistingEntrypoint(event.connection)) {
                notificationService?.toast(SINGLE_ENTRYPOINT_ERROR)
                return FlowEventResult(currentState)
            }
        } else if (event.branchTargetNodeId != null && event.branchTargetPortId != null) {
            val source = resolveSourceFromEntrypoint(currentState.flow, currentState.flow.findConnectionEntrypoint(event.connection))
            if (!validateSourceToTargetPort(
                    flow = currentState.flow,
                    sourceNodeId = source?.first?.id ?: -1L,
                    sourceJunctionId = null,
                    sourcePort = source?.second,
                    targetNodeId = event.branchTargetNodeId,
                    targetPortId = event.branchTargetPortId
                )
            ) {
                return FlowEventResult(currentState)
            }
        }

        val newJunctionId = (currentState.flow.junctions.maxOfOrNull { it.id } ?: 0L) + 1L
        val junction = FlowJunction(id = newJunctionId, position = event.splitPosition, color = event.connection.color)
        val segIdx = event.segmentIndex ?: 0
        val conn1 = event.connection.copy(
            targetNodeId = -1L,
            targetPortId = "",
            targetJunctionId = newJunctionId,
            waypoints = event.connection.waypoints.take(segIdx)
        )
        val conn2 = Connection(
            sourceNodeId = -1L,
            sourcePortId = "",
            sourceJunctionId = newJunctionId,
            targetNodeId = event.connection.targetNodeId,
            targetPortId = event.connection.targetPortId,
            targetJunctionId = event.connection.targetJunctionId,
            waypoints = event.connection.waypoints.drop(segIdx),
            isStructured = event.connection.isStructured,
            orderIndex = event.connection.orderIndex,
            color = event.connection.color
        )
        val branchConns = mutableListOf<Connection>()
        if (event.branchSourceNodeId != null && event.branchSourcePortId != null) {
            branchConns.add(
                Connection(
                    sourceNodeId = event.branchSourceNodeId,
                    sourcePortId = event.branchSourcePortId,
                    targetNodeId = -1L,
                    targetPortId = "",
                    targetJunctionId = newJunctionId,
                    isStructured = event.connection.isStructured,
                    color = event.connection.color
                )
            )
        } else if (event.branchTargetNodeId != null && event.branchTargetPortId != null) {
            branchConns.add(
                Connection(
                    sourceNodeId = -1L,
                    sourcePortId = "",
                    sourceJunctionId = newJunctionId,
                    targetNodeId = event.branchTargetNodeId,
                    targetPortId = event.branchTargetPortId,
                    isStructured = event.connection.isStructured,
                    color = event.connection.color
                )
            )
        }
        val createdConnections = listOf(conn1, conn2) + branchConns
        val newConnections = currentState.flow.connections.filter { it != event.connection } + createdConnections
        return FlowEventResult(
            state = currentState.copy(
                flow = currentState.flow.copy(
                    junctions = currentState.flow.junctions + junction,
                    connections = newConnections
                ),
                hasUnsavedChanges = true
            ),
            command = AddJunctionCommand(junction, event.connection, createdConnections)
        )
    }

    private fun splitConnectionAndConnect(
        currentState: FlowEditorState,
        event: FlowEvent.SplitConnectionAndConnect
    ): FlowEventResult {
        if (event.targetNodeId != null && event.targetPortId != null) {
            val source = resolveSourceFromEntrypoint(currentState.flow, currentState.flow.findConnectionEntrypoint(event.connection))
            if (!validateSourceToTargetPort(
                    flow = currentState.flow,
                    sourceNodeId = source?.first?.id ?: -1L,
                    sourceJunctionId = null,
                    sourcePort = source?.second,
                    targetNodeId = event.targetNodeId,
                    targetPortId = event.targetPortId
                )
            ) {
                return FlowEventResult(currentState)
            }
        } else if (event.sourceNodeId != null || event.sourceJunctionId != null) {
            if (currentState.flow.hasExistingEntrypoint(event.connection)) {
                notificationService?.toast(SINGLE_ENTRYPOINT_ERROR)
                return FlowEventResult(currentState)
            }
        } else if (event.targetJunctionId != null) {
            if (currentState.flow.isJunctionAlreadyTargeted(event.targetJunctionId) || currentState.flow.hasExistingEntrypoint(event.targetJunctionId)) {
                notificationService?.toast(SINGLE_ENTRYPOINT_ERROR)
                return FlowEventResult(currentState)
            }
        }

        val newJunctionId = (currentState.flow.junctions.maxOfOrNull { it.id } ?: 0L) + 1L
        val junction = FlowJunction(id = newJunctionId, position = event.splitPosition, color = event.connection.color)
        val conn1 = event.connection.copy(
            targetNodeId = -1L,
            targetPortId = "",
            targetJunctionId = newJunctionId,
            floatingTarget = null
        )
        val conn2 = Connection(
            sourceNodeId = -1L,
            sourcePortId = "",
            sourceJunctionId = newJunctionId,
            targetNodeId = event.connection.targetNodeId,
            targetPortId = event.connection.targetPortId,
            targetJunctionId = event.connection.targetJunctionId,
            orderIndex = event.connection.orderIndex,
            color = event.connection.color,
            floatingTarget = event.connection.floatingTarget,
            isStructured = event.connection.isStructured
        )

        val branchConns = mutableListOf<Connection>()
        val intermediateJunctions = mutableListOf<FlowJunction>()
        var nextJuncId = newJunctionId + 1L

        val (startNodeId, startPortId, startJuncId, endNodeId, endPortId, endJuncId) = when {
            event.targetNodeId != null -> ConnectionEndpoints(-1L, "", newJunctionId, event.targetNodeId, event.targetPortId ?: "", event.targetJunctionId)
            event.sourceNodeId != null || event.sourceJunctionId != null -> ConnectionEndpoints(event.sourceNodeId ?: -1L, event.sourcePortId ?: "", event.sourceJunctionId, -1L, "", newJunctionId)
            else -> null
        } ?: ConnectionEndpoints(-1L, "", null, -1L, "", null)

        if (event.targetNodeId != null || event.sourceNodeId != null || event.sourceJunctionId != null) {
            var prevSrcNodeId = startNodeId
            var prevSrcPortId = startPortId
            var prevSrcJuncId = startJuncId
            for (pt in event.intermediatePoints) {
                intermediateJunctions.add(FlowJunction(id = nextJuncId, position = pt, color = event.connection.color))
                branchConns.add(
                    Connection(
                        sourceNodeId = prevSrcNodeId,
                        sourcePortId = prevSrcPortId,
                        sourceJunctionId = prevSrcJuncId,
                        targetNodeId = -1L,
                        targetPortId = "",
                        targetJunctionId = nextJuncId,
                        isStructured = true,
                        color = event.connection.color
                    )
                )
                prevSrcNodeId = -1L
                prevSrcPortId = ""
                prevSrcJuncId = nextJuncId
                nextJuncId++
            }
            branchConns.add(
                Connection(
                    sourceNodeId = prevSrcNodeId,
                    sourcePortId = prevSrcPortId,
                    sourceJunctionId = prevSrcJuncId,
                    targetNodeId = endNodeId,
                    targetPortId = endPortId,
                    targetJunctionId = endJuncId,
                    isStructured = event.intermediatePoints.isNotEmpty(),
                    color = event.connection.color
                )
            )
        }

        val createdConnections = listOf(conn1, conn2) + branchConns
        val newConnections = currentState.flow.connections.filter { it != event.connection } + createdConnections
        val newJunctions = currentState.flow.junctions + junction + intermediateJunctions
        return FlowEventResult(
            state = currentState.copy(
                flow = currentState.flow.copy(
                    junctions = newJunctions,
                    connections = newConnections
                ).purgeStrayPoints(),
                hasUnsavedChanges = true
            ),
            command = AddJunctionCommand(junction, event.connection, createdConnections),
            shouldRunTypeInference = true
        )
    }

    private fun finalizeStructuredConnectionWithPoints(
        currentState: FlowEditorState,
        event: FlowEvent.FinalizeStructuredConnectionWithPoints
    ): FlowEventResult {
        val sNodeId = event.sourceNodeId ?: -1L
        val sPortId = event.sourcePortId ?: ""
        val sJuncId = event.sourceJunctionId
        val tNodeId = event.targetNodeId
        val tPortId = event.targetPortId
        val tJuncId = event.targetJunctionId

        val effectiveSource = if (sNodeId != -1L && sPortId.isNotEmpty()) {
            val sNode = currentState.flow.nodes.find { it.id == sNodeId }
            val sPort = sNode?.outputs?.find { it.id == sPortId }
            if (sNode != null && sPort != null) sNode to sPort else null
        } else if (sJuncId != null) {
            resolveSourceFromEntrypoint(currentState.flow, currentState.flow.findJunctionEntrypoint(sJuncId))
        } else {
            null
        }

        if (tNodeId >= 0L && tPortId.isNotEmpty()) {
            if (!validateSourceToTargetPort(
                    flow = currentState.flow,
                    sourceNodeId = sNodeId,
                    sourceJunctionId = sJuncId,
                    sourcePort = effectiveSource?.second,
                    targetNodeId = tNodeId,
                    targetPortId = tPortId,
                    targetJunctionId = tJuncId
                )
            ) {
                return FlowEventResult(currentState)
            }
        }

        if (tJuncId != null) {
            if (currentState.flow.isJunctionAlreadyTargeted(tJuncId) || currentState.flow.hasExistingEntrypoint(tJuncId)) {
                notificationService?.toast(SINGLE_ENTRYPOINT_ERROR)
                return FlowEventResult(currentState)
            }
            if (effectiveSource != null) {
                val downstream = currentState.flow.findDownstreamTargets(tJuncId)
                for (tgt in downstream) {
                    val tNode = currentState.flow.nodes.find { it.id == tgt.first }
                    val tPort = tNode?.inputs?.find { it.id == tgt.second }
                    if (tPort != null && tPort.dataType !is DataType.Array && currentState.flow.isInputPortAlreadyConnected(tgt.first, tgt.second)) {
                        notificationService?.toast(Res.string.flow_editor_input_already_connected_error.localizedWithArgs(tgt.second))
                        return FlowEventResult(currentState)
                    }
                    if (tPort != null && !effectiveSource.second.dataType.isCompatibleWith(tPort.dataType)) {
                        notificationService?.toast("Cannot connect: incompatible data types (${effectiveSource.second.dataType.format()} cannot connect to ${tPort.dataType.format()})")
                        return FlowEventResult(currentState)
                    }
                }
            }
        }

        var nextJuncId = (currentState.flow.junctions.maxOfOrNull { it.id } ?: 0L) + 1L
        val newJunctions = mutableListOf<FlowJunction>()
        val segmentConns = mutableListOf<Connection>()
        var prevSrcNodeId = sNodeId
        var prevSrcPortId = sPortId
        var prevSrcJuncId = sJuncId

        for (pt in event.points) {
            newJunctions.add(FlowJunction(id = nextJuncId, position = pt))
            segmentConns.add(
                Connection(
                    sourceNodeId = prevSrcNodeId,
                    sourcePortId = prevSrcPortId,
                    sourceJunctionId = prevSrcJuncId,
                    targetNodeId = -1L,
                    targetPortId = "",
                    targetJunctionId = nextJuncId,
                    isStructured = true
                )
            )
            prevSrcNodeId = -1L
            prevSrcPortId = ""
            prevSrcJuncId = nextJuncId
            nextJuncId++
        }

        segmentConns.add(
            Connection(
                sourceNodeId = prevSrcNodeId,
                sourcePortId = prevSrcPortId,
                sourceJunctionId = prevSrcJuncId,
                targetNodeId = tNodeId,
                targetPortId = tPortId,
                targetJunctionId = tJuncId,
                isStructured = true
            )
        )

        return FlowEventResult(
            state = currentState.copy(
                flow = currentState.flow.copy(
                    junctions = currentState.flow.junctions + newJunctions,
                    connections = currentState.flow.connections + segmentConns
                ),
                hasUnsavedChanges = true
            ),
            shouldRunTypeInference = true
        )
    }

    private fun normalizeWirePoints(currentState: FlowEditorState): FlowEventResult {
        val normalizedFlow = currentState.flow.normalizeWirePoints()
        return if (normalizedFlow != currentState.flow) {
            FlowEventResult(
                state = currentState.copy(flow = normalizedFlow, hasUnsavedChanges = true),
                shouldRunTypeInference = true
            )
        } else {
            FlowEventResult(currentState)
        }
    }

    private fun addWaypoint(currentState: FlowEditorState, event: FlowEvent.AddWaypoint): FlowEventResult {
        val conn = findMatchingConnection(currentState.flow.connections, event.connection) ?: return FlowEventResult(currentState)
        val oldWps = conn.waypoints
        val newWps = if (event.index != null && event.index in 0..oldWps.size) {
            oldWps.toMutableList().apply { add(event.index, event.point) }
        } else {
            oldWps + event.point
        }
        return updateConnectionWaypoints(currentState, conn, oldWps, newWps)
    }

    private fun moveWaypoint(currentState: FlowEditorState, event: FlowEvent.MoveWaypoint): FlowEventResult {
        val conn = findMatchingConnection(currentState.flow.connections, event.connection) ?: return FlowEventResult(currentState)
        if (event.index !in conn.waypoints.indices) return FlowEventResult(currentState)
        val oldWps = conn.waypoints
        val newWps = oldWps.toMutableList().apply { set(event.index, event.newPoint) }
        return updateConnectionWaypoints(currentState, conn, oldWps, newWps)
    }

    private fun deleteWaypoint(currentState: FlowEditorState, event: FlowEvent.DeleteWaypoint): FlowEventResult {
        val conn = findMatchingConnection(currentState.flow.connections, event.connection) ?: return FlowEventResult(currentState)
        if (event.index !in conn.waypoints.indices) return FlowEventResult(currentState)
        val oldWps = conn.waypoints
        val newWps = oldWps.toMutableList().apply { removeAt(event.index) }
        return updateConnectionWaypoints(currentState, conn, oldWps, newWps)
    }

    private fun updateConnectionWaypoints(
        currentState: FlowEditorState,
        conn: Connection,
        oldWps: List<ModelOffset>,
        newWps: List<ModelOffset>
    ): FlowEventResult = FlowEventResult(
        state = currentState.copy(
            flow = currentState.flow.copy(
                connections = currentState.flow.connections.map { if (it == conn) it.copy(waypoints = newWps) else it }
            ),
            hasUnsavedChanges = true
        ),
        command = UpdateWaypointsCommand(conn, oldWps, newWps)
    )

    private fun deleteConnectionSegment(currentState: FlowEditorState, event: FlowEvent.DeleteConnectionSegment): FlowEventResult {
        val conn = findMatchingConnection(currentState.flow.connections, event.connection) ?: return FlowEventResult(currentState)
        val wps = conn.waypoints
        val count = wps.size
        val segIdx = event.segmentIndex
        return when {
            count == 0 -> deleteConnection(currentState, conn)
            segIdx == 0 -> {
                val newJuncId = (currentState.flow.junctions.maxOfOrNull { it.id } ?: 0L) + 1L
                val newJunc = FlowJunction(newJuncId, wps[0], conn.color)
                val remConn = conn.copy(
                    sourceNodeId = -1L,
                    sourcePortId = "",
                    sourceJunctionId = newJuncId,
                    waypoints = wps.drop(1)
                )
                val newState = currentState.copy(
                    flow = currentState.flow.copy(
                        junctions = currentState.flow.junctions + newJunc,
                        connections = currentState.flow.connections.filter { it != conn } + remConn
                    ),
                    hasUnsavedChanges = true
                )
                FlowEventResult(
                    state = newState,
                    command = DeleteConnectionSegmentCommand(
                        currentState.flow.connections,
                        currentState.flow.junctions,
                        newState.flow.connections,
                        newState.flow.junctions
                    ),
                    shouldRunTypeInference = true
                )
            }
            segIdx >= count -> {
                val remConn = conn.copy(
                    targetNodeId = -1L,
                    targetPortId = "",
                    targetJunctionId = null,
                    floatingTarget = wps[count - 1],
                    waypoints = wps.take(count - 1)
                )
                val newState = currentState.copy(
                    flow = currentState.flow.copy(
                        connections = currentState.flow.connections.filter { it != conn } + remConn
                    ),
                    hasUnsavedChanges = true
                )
                FlowEventResult(
                    state = newState,
                    command = DeleteConnectionSegmentCommand(
                        currentState.flow.connections,
                        currentState.flow.junctions,
                        newState.flow.connections,
                        newState.flow.junctions
                    ),
                    shouldRunTypeInference = true
                )
            }
            else -> {
                val conn1 = conn.copy(
                    targetNodeId = -1L,
                    targetPortId = "",
                    targetJunctionId = null,
                    floatingTarget = wps[segIdx - 1],
                    waypoints = wps.take(segIdx - 1)
                )
                val newJuncId = (currentState.flow.junctions.maxOfOrNull { it.id } ?: 0L) + 1L
                val newJunc = FlowJunction(newJuncId, wps[segIdx], conn.color)
                val conn2 = conn.copy(
                    sourceNodeId = -1L,
                    sourcePortId = "",
                    sourceJunctionId = newJuncId,
                    waypoints = wps.drop(segIdx + 1)
                )
                val newState = currentState.copy(
                    flow = currentState.flow.copy(
                        junctions = currentState.flow.junctions + newJunc,
                        connections = currentState.flow.connections.filter { it != conn } + conn1 + conn2
                    ),
                    hasUnsavedChanges = true
                )
                FlowEventResult(
                    state = newState,
                    command = DeleteConnectionSegmentCommand(
                        currentState.flow.connections,
                        currentState.flow.junctions,
                        newState.flow.connections,
                        newState.flow.junctions
                    ),
                    shouldRunTypeInference = true
                )
            }
        }
    }

    private fun moveJunction(currentState: FlowEditorState, event: FlowEvent.MoveJunction): FlowEventResult {
        val junc = currentState.flow.junctions.find { it.id == event.junctionId } ?: return FlowEventResult(currentState)
        val isSelected = currentState.selectedPointIds.contains(event.junctionId)
        val pointsToMove = if (isSelected) currentState.selectedPointIds else setOf(event.junctionId)
        val nodesToMove = if (isSelected) currentState.selectedNodeIds else emptySet()
        val groupsToMove = if (isSelected) currentState.selectedGroupIds else emptySet()
        val labelsToMove = if (isSelected) currentState.selectedLabelIds else emptySet()

        val newState = currentState.copy(
            flow = currentState.flow.copy(
                junctions = currentState.flow.junctions.map {
                    if (it.id in pointsToMove) it.copy(position = it.position + event.delta) else it
                },
                nodes = currentState.flow.nodes.map {
                    if (it.id in nodesToMove) it.copyWithPosition(it.position + event.delta) else it
                },
                groups = currentState.flow.groups.map {
                    if (it.id in groupsToMove) it.copy(position = it.position + event.delta) else it
                },
                labels = currentState.flow.labels.map {
                    if (it.id in labelsToMove) it.copy(position = it.position + event.delta) else it
                }
            ),
            hasUnsavedChanges = true
        )

        val pendingCommand = if (!event.isTransient) {
            if (nodesToMove.isNotEmpty() || groupsToMove.isNotEmpty() || labelsToMove.isNotEmpty() || pointsToMove.size > 1) {
                MoveBoardElementsCommand(
                    nodeMoves = nodesToMove.associateWith { id ->
                        val pos = currentState.flow.nodes.find { it.id == id }?.position ?: ModelOffset.Zero
                        pos to (pos + event.delta)
                    },
                    groupMoves = groupsToMove.associateWith { id ->
                        val pos = currentState.flow.groups.find { it.id == id }?.position ?: ModelOffset.Zero
                        pos to (pos + event.delta)
                    },
                    labelMoves = labelsToMove.associateWith { id ->
                        val pos = currentState.flow.labels.find { it.id == id }?.position ?: ModelOffset.Zero
                        pos to (pos + event.delta)
                    },
                    pointMoves = pointsToMove.associateWith { id ->
                        val pos = currentState.flow.junctions.find { it.id == id }?.position ?: ModelOffset.Zero
                        pos to (pos + event.delta)
                    }
                )
            } else {
                MoveJunctionCommand(event.junctionId, junc.position, junc.position + event.delta)
            }
        } else {
            null
        }
        return FlowEventResult(state = newState, command = pendingCommand)
    }

    private fun endMoveJunction(currentState: FlowEditorState, event: FlowEvent.EndMoveJunction): FlowEventResult {
        val pendingCommand = if (event.nodeMoves.isNotEmpty() || event.groupMoves.isNotEmpty() || event.labelMoves.isNotEmpty() || event.pointMoves.size > 1) {
            MoveBoardElementsCommand(
                nodeMoves = event.nodeMoves,
                groupMoves = event.groupMoves,
                labelMoves = event.labelMoves,
                pointMoves = event.pointMoves
            )
        } else if (event.pointMoves.size == 1) {
            val (jId, pair) = event.pointMoves.entries.first()
            MoveJunctionCommand(jId, pair.first, pair.second)
        } else {
            null
        }
        return FlowEventResult(state = currentState, command = pendingCommand)
    }

    private fun moveSegment(currentState: FlowEditorState, event: FlowEvent.MoveSegment): FlowEventResult {
        val conn = findMatchingConnection(currentState.flow.connections, event.connection, allowExactMatch = false)
            ?: event.connection
        val wCount = conn.waypoints.size
        val segIdx = event.segmentIndex.coerceIn(0, wCount)

        val nodesToMove = listOfNotNull(
            if (segIdx == 0 && conn.sourceJunctionId == null && conn.sourceNodeId != Connection.FLOATING_NODE_ID) conn.sourceNodeId else null,
            if (segIdx == wCount && conn.targetJunctionId == null && conn.targetNodeId != Connection.FLOATING_NODE_ID) conn.targetNodeId else null
        ).toSet()
        val junctionsToMove = listOfNotNull(
            if (segIdx == 0) conn.sourceJunctionId else null,
            if (segIdx == wCount) conn.targetJunctionId else null
        ).toSet()
        val wpIndicesToMove = listOfNotNull(
            if (segIdx > 0) segIdx - 1 else null,
            if (segIdx < wCount) segIdx else null
        ).toSet()

        val updatedNodes = if (nodesToMove.isNotEmpty()) {
            currentState.flow.nodes.map { n ->
                if (n.id in nodesToMove) n.copyWithPosition(n.position + event.delta) else n
            }
        } else {
            currentState.flow.nodes
        }
        val updatedJunctions = if (junctionsToMove.isNotEmpty()) {
            currentState.flow.junctions.map { j ->
                if (j.id in junctionsToMove) j.copyWithPosition(j.position + event.delta) else j
            }
        } else {
            currentState.flow.junctions
        }
        val updatedConnections = if (wpIndicesToMove.isNotEmpty()) {
            currentState.flow.connections.map { c ->
                if (c == conn) {
                    c.copy(waypoints = c.waypoints.mapIndexed { idx, wp -> if (idx in wpIndicesToMove) wp + event.delta else wp })
                } else {
                    c
                }
            }
        } else {
            currentState.flow.connections
        }

        return FlowEventResult(
            state = currentState.copy(
                flow = currentState.flow.copy(
                    nodes = updatedNodes,
                    junctions = updatedJunctions,
                    connections = updatedConnections
                ),
                hasUnsavedChanges = true
            )
        )
    }

    private fun endMoveSegment(currentState: FlowEditorState, event: FlowEvent.EndMoveSegment): FlowEventResult {
        val conn = findMatchingConnection(currentState.flow.connections, event.connection, allowExactMatch = false)
            ?: event.connection
        val segIdx = event.segmentIndex.coerceIn(0, conn.waypoints.size)
        val wCount = conn.waypoints.size

        val nodesToMove = listOfNotNull(
            if (segIdx == 0 && conn.sourceJunctionId == null && conn.sourceNodeId != Connection.FLOATING_NODE_ID) conn.sourceNodeId else null,
            if (segIdx == wCount && conn.targetJunctionId == null && conn.targetNodeId != Connection.FLOATING_NODE_ID) conn.targetNodeId else null
        ).toSet()
        val junctionsToMove = listOfNotNull(
            if (segIdx == 0) conn.sourceJunctionId else null,
            if (segIdx == wCount) conn.targetJunctionId else null
        ).toSet()

        val pendingCommand = if (nodesToMove.isNotEmpty() || junctionsToMove.isNotEmpty()) {
            MoveBoardElementsCommand(
                nodeMoves = nodesToMove.associateWith { id ->
                    val pos = currentState.flow.nodes.find { it.id == id }?.position ?: ModelOffset.Zero
                    (pos - event.totalDelta) to pos
                },
                pointMoves = junctionsToMove.associateWith { id ->
                    val pos = currentState.flow.junctions.find { it.id == id }?.position ?: ModelOffset.Zero
                    (pos - event.totalDelta) to pos
                }
            )
        } else {
            null
        }
        return FlowEventResult(state = currentState, command = pendingCommand)
    }

    private fun deleteJunction(currentState: FlowEditorState, junctionId: Long): FlowEventResult {
        val junc = currentState.flow.junctions.find { it.id == junctionId } ?: return FlowEventResult(currentState)
        val (updatedFlow, _, _) = currentState.flow.removeJunctionWithBridging(junctionId)
        val purgedFlow = updatedFlow.purgeStrayPoints()
        val purgedConnSet = purgedFlow.connections.toSet()
        val origConnSet = currentState.flow.connections.toSet()
        val finalRemoved = currentState.flow.connections.filter { it !in purgedConnSet }
        val finalAdded = purgedFlow.connections.filter { it !in origConnSet }
        return FlowEventResult(
            state = currentState.copy(
                flow = purgedFlow,
                selectedPointIds = currentState.selectedPointIds - junctionId,
                hasUnsavedChanges = true
            ),
            command = DeleteJunctionCommand(junc, cascadingConnections = finalRemoved, addedConnections = finalAdded),
            shouldRunTypeInference = true
        )
    }

    private fun createFloatingConnection(currentState: FlowEditorState, event: FlowEvent.CreateFloatingConnection): FlowEventResult {
        val floating = Connection(
            sourceNodeId = event.sourceNodeId,
            sourcePortId = event.sourcePortId,
            targetNodeId = Connection.FLOATING_NODE_ID,
            targetPortId = Connection.FLOATING_PORT_ID,
            waypoints = event.waypoints,
            sourceJunctionId = event.sourceJunctionId,
            floatingTarget = event.floatingTarget,
            isStructured = event.isStructured
        )
        return FlowEventResult(
            state = currentState.copy(
                flow = currentState.flow.copy(connections = currentState.flow.connections + floating),
                hasUnsavedChanges = true
            )
        )
    }

    private fun connectPortsWithWaypoints(currentState: FlowEditorState, event: FlowEvent.ConnectPortsWithWaypoints): FlowEventResult {
        val targetNode = currentState.flow.nodes.find { it.id == event.targetNodeId }
        val targetPort = targetNode?.inputs?.find { it.id == event.targetPortId }
        val isList = targetPort?.dataType is DataType.Array
        val removedConns = if (isList) emptyList() else currentState.flow.connections.filter {
            it.targetNodeId == event.targetNodeId && it.targetPortId == event.targetPortId
        }
        val newState = connectionManager.handleConnectPortsWithWaypoints(
            currentState,
            event.sourceNodeId,
            event.sourcePortId,
            event.sourceJunctionId,
            event.targetNodeId,
            event.targetPortId,
            event.waypoints,
            event.isStructured,
            event.targetJunctionId
        )
        return if (newState !== currentState && newState.flow.connections != currentState.flow.connections) {
            val addedConn = newState.flow.connections.lastOrNull()
            FlowEventResult(
                state = newState,
                command = addedConn?.let { ConnectPortsCommand(it, removedConns, currentState.flow.connections) },
                shouldRunTypeInference = true
            )
        } else {
            FlowEventResult(newState)
        }
    }

    private data class ConnectionEndpoints(
        val sourceNodeId: Long,
        val sourcePortId: String,
        val sourceJunctionId: Long?,
        val targetNodeId: Long,
        val targetPortId: String,
        val targetJunctionId: Long?
    )
}
