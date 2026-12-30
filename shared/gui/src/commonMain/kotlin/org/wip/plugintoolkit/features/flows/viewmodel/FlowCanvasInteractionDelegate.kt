package org.wip.plugintoolkit.features.flows.viewmodel

import androidx.compose.ui.geometry.Offset
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.features.flows.history.AddGroupCommand
import org.wip.plugintoolkit.features.flows.history.AddJunctionCommand
import org.wip.plugintoolkit.features.flows.history.AddLabelCommand
import org.wip.plugintoolkit.features.flows.history.AddNodeCommand
import org.wip.plugintoolkit.features.flows.history.CompositeCommand
import org.wip.plugintoolkit.features.flows.history.ConnectPortsCommand
import org.wip.plugintoolkit.features.flows.history.DeleteGroupCommand
import org.wip.plugintoolkit.features.flows.history.DeleteLabelCommand
import org.wip.plugintoolkit.features.flows.history.DeleteNodesCommand
import org.wip.plugintoolkit.features.flows.history.FlowCommand
import org.wip.plugintoolkit.features.flows.history.PaintElementsCommand
import org.wip.plugintoolkit.features.flows.model.Offset as ModelOffset
import org.wip.plugintoolkit.features.flows.ui.plus
import org.wip.plugintoolkit.features.flows.ui.snapToGrid
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository

internal class FlowCanvasInteractionDelegate(
    private val nodeManager: FlowNodeManager,
    private val clipboardService: FlowClipboardService,
    private val settingsRepository: SettingsRepository?,
    private val notificationService: NotificationService?
) {
    private val minZoom = 0.1f
    private val maxZoom = 5.0f
    private val zoomLevels = listOf(0.1f, 0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f, 4.0f, 5.0f)

    fun pan(currentState: FlowEditorState, delta: Offset): FlowEditorState =
        nodeManager.handlePan(currentState, delta)

    fun zoom(
        currentState: FlowEditorState,
        delta: Float,
        focusPosition: Offset,
        isShiftPressed: Boolean
    ): FlowEditorState {
        val currentZoom = currentState.scale
        val factor = if (isShiftPressed) {
            if (delta > 0) 1.20f else 1f / 1.20f
        } else {
            if (delta > 0) 1.05f else 1f / 1.05f
        }
        val newScale = (currentZoom * factor).coerceIn(minZoom, maxZoom)
        val panDelta = ModelOffset(
            (focusPosition.x - currentState.offset.x) * (1f - newScale / currentZoom),
            (focusPosition.y - currentState.offset.y) * (1f - newScale / currentZoom)
        )
        return currentState.copy(
            scale = newScale,
            offset = currentState.offset + panDelta
        )
    }

    fun setZoom(currentState: FlowEditorState, scale: Float): FlowEditorState =
        currentState.copy(scale = scale.coerceIn(minZoom, maxZoom))

    fun zoomIn(currentState: FlowEditorState): FlowEditorState {
        val nextZoom = zoomLevels.firstOrNull { it > currentState.scale + 0.01f } ?: zoomLevels.last()
        return setZoom(currentState, nextZoom)
    }

    fun zoomOut(currentState: FlowEditorState): FlowEditorState {
        val nextZoom = zoomLevels.lastOrNull { it < currentState.scale - 0.01f } ?: zoomLevels.first()
        return setZoom(currentState, nextZoom)
    }

    fun resetZoom(currentState: FlowEditorState): FlowEditorState = setZoom(currentState, 1.0f)

    fun resetBoard(currentState: FlowEditorState): FlowEventResult {
        val command = if (currentState.flow.nodes.isNotEmpty() || currentState.flow.connections.isNotEmpty()) {
            DeleteNodesCommand(currentState.flow.nodes, currentState.flow.connections)
        } else {
            null
        }
        val newFlow = currentState.flow.copy(nodes = emptyList(), connections = emptyList())
        return FlowEventResult(
            state = currentState.copy(
                flow = newFlow,
                offset = ModelOffset.Zero,
                scale = 1f,
                hasUnsavedChanges = true
            ),
            command = command
        )
    }

    fun handleEvent(currentState: FlowEditorState, event: FlowEvent): FlowEventResult? = when (event) {
        is FlowEvent.Pan -> FlowEventResult(pan(currentState, event.delta))
        is FlowEvent.Zoom -> FlowEventResult(zoom(currentState, event.delta, event.focusPosition, event.isShiftPressed))
        is FlowEvent.SetZoom -> FlowEventResult(setZoom(currentState, event.scale))
        is FlowEvent.ResetBoard -> resetBoard(currentState)

        is FlowEvent.CopySelectedNodes -> {
            copySelectedNodes(currentState)
            FlowEventResult(currentState)
        }

        is FlowEvent.PasteNodes -> pasteNodes(currentState, event.position)

        is FlowEvent.SelectNodes -> FlowEventResult(currentState.copy(selectedNodeIds = event.ids))
        is FlowEvent.SelectLabels -> FlowEventResult(currentState.copy(selectedLabelIds = event.ids))
        is FlowEvent.SelectGroups -> FlowEventResult(currentState.copy(selectedGroupIds = event.ids))
        is FlowEvent.SelectPoints -> FlowEventResult(currentState.copy(selectedPointIds = event.ids))

        is FlowEvent.ToggleGroupSelection -> FlowEventResult(
            currentState.copy(selectedGroupIds = toggleId(currentState.selectedGroupIds, event.groupId))
        )

        is FlowEvent.ToggleLabelSelection -> FlowEventResult(
            currentState.copy(selectedLabelIds = toggleId(currentState.selectedLabelIds, event.labelId))
        )

        is FlowEvent.TogglePointSelection -> FlowEventResult(
            currentState.copy(selectedPointIds = toggleId(currentState.selectedPointIds, event.pointId))
        )

        is FlowEvent.ClearSelection -> FlowEventResult(
            currentState.copy(
                selectedNodeIds = emptySet(),
                selectedLabelIds = emptySet(),
                selectedGroupIds = emptySet(),
                selectedPointIds = emptySet(),
                draggedNodeId = null,
                currentDragOffset = ModelOffset.Zero,
                ghostPosition = null,
                capturedJunctionIds = emptySet(),
                capturedWaypoints = emptyMap()
            )
        )

        is FlowEvent.DeleteSelectedNodes -> deleteSelectedNodes(currentState)

        is FlowEvent.TogglePaintTool -> FlowEventResult(
            currentState.copy(
                isPaintToolActive = !currentState.isPaintToolActive,
                isWashToolActive = false,
                isEyedropperActive = false
            )
        )

        is FlowEvent.ToggleWashTool -> FlowEventResult(
            currentState.copy(
                isWashToolActive = !currentState.isWashToolActive,
                isPaintToolActive = false,
                isEyedropperActive = false
            )
        )

        is FlowEvent.ToggleEyedropper -> FlowEventResult(
            currentState.copy(
                isEyedropperActive = !currentState.isEyedropperActive,
                isPaintToolActive = false,
                isWashToolActive = false
            )
        )

        is FlowEvent.SampleColor -> {
            notificationService?.toast("Sampled color: ${event.color}")
            FlowEventResult(
                currentState.copy(
                    activePaintColor = event.color,
                    isEyedropperActive = false
                )
            )
        }

        is FlowEvent.ToggleAdvancedConnectionMode -> FlowEventResult(
            currentState.copy(isAdvancedConnectionMode = !currentState.isAdvancedConnectionMode)
        )

        is FlowEvent.SetActivePaintColor -> FlowEventResult(
            currentState.copy(activePaintColor = event.color)
        )

        is FlowEvent.PaintNode -> paintOrWashSelectionOrSingle(
            currentState = currentState,
            isSelected = currentState.selectedNodeIds.contains(event.nodeId),
            color = currentState.activePaintColor,
            forceConnections = event.isForce
        ) {
            val color = currentState.activePaintColor
            val updatedNodes = currentState.flow.nodes.map {
                if (it.id == event.nodeId) it.copyWithColor(color) else it
            }
            val updatedConnections = currentState.flow.connections.map { conn ->
                if (conn.sourceNodeId == event.nodeId && (event.isForce || conn.color == null)) {
                    conn.copy(color = color)
                } else {
                    conn
                }
            }
            currentState.flow.copy(nodes = updatedNodes, connections = updatedConnections)
        }

        is FlowEvent.PaintConnection -> paintConnection(currentState, event.connection, currentState.activePaintColor)

        is FlowEvent.PaintGroup -> paintOrWashSelectionOrSingle(
            currentState = currentState,
            isSelected = currentState.selectedGroupIds.contains(event.groupId),
            color = currentState.activePaintColor
        ) {
            val color = currentState.activePaintColor
            currentState.flow.copy(
                groups = currentState.flow.groups.map { if (it.id == event.groupId) it.copy(color = color) else it }
            )
        }

        is FlowEvent.PaintLabel -> paintOrWashSelectionOrSingle(
            currentState = currentState,
            isSelected = currentState.selectedLabelIds.contains(event.labelId),
            color = currentState.activePaintColor
        ) {
            val color = currentState.activePaintColor
            currentState.flow.copy(
                labels = currentState.flow.labels.map { if (it.id == event.labelId) it.copy(color = color) else it }
            )
        }

        is FlowEvent.PaintJunction -> paintOrWashSelectionOrSingle(
            currentState = currentState,
            isSelected = currentState.selectedPointIds.contains(event.junctionId),
            color = currentState.activePaintColor
        ) {
            val color = currentState.activePaintColor
            currentState.flow.copy(
                junctions = currentState.flow.junctions.map { if (it.id == event.junctionId) it.copy(color = color) else it }
            )
        }

        is FlowEvent.WashNode -> paintOrWashSelectionOrSingle(
            currentState = currentState,
            isSelected = currentState.selectedNodeIds.contains(event.nodeId),
            color = null
        ) {
            currentState.flow.copy(
                nodes = currentState.flow.nodes.map { if (it.id == event.nodeId) it.copyWithColor(null) else it }
            )
        }

        is FlowEvent.WashConnection -> paintConnection(currentState, event.connection, null)

        is FlowEvent.WashGroup -> paintOrWashSelectionOrSingle(
            currentState = currentState,
            isSelected = currentState.selectedGroupIds.contains(event.groupId),
            color = null
        ) {
            currentState.flow.copy(
                groups = currentState.flow.groups.map { if (it.id == event.groupId) it.copy(color = null) else it }
            )
        }

        is FlowEvent.WashLabel -> paintOrWashSelectionOrSingle(
            currentState = currentState,
            isSelected = currentState.selectedLabelIds.contains(event.labelId),
            color = null
        ) {
            currentState.flow.copy(
                labels = currentState.flow.labels.map { if (it.id == event.labelId) it.copy(color = null) else it }
            )
        }

        is FlowEvent.WashJunction -> paintOrWashSelectionOrSingle(
            currentState = currentState,
            isSelected = currentState.selectedPointIds.contains(event.junctionId),
            color = null
        ) {
            currentState.flow.copy(
                junctions = currentState.flow.junctions.map { if (it.id == event.junctionId) it.copy(color = null) else it }
            )
        }

        is FlowEvent.PaintSelection -> paintSelectionIfNonEmpty(currentState, currentState.activePaintColor)
        is FlowEvent.WashSelection -> paintSelectionIfNonEmpty(currentState, null)

        is FlowEvent.UpdateConnectionCurveStyle -> FlowEventResult(
            currentState.copy(
                connectionCurveStyle = event.style,
                flow = currentState.flow.copy(connectionCurveStyle = event.style),
                hasUnsavedChanges = true
            )
        )

        is FlowEvent.UpdateConnectionRoundness -> FlowEventResult(
            currentState.copy(
                connectionRoundness = event.roundness,
                flow = currentState.flow.copy(connectionRoundness = event.roundness),
                hasUnsavedChanges = true
            )
        )

        is FlowEvent.UpdateOrthogonalStepMode -> FlowEventResult(
            currentState.copy(
                orthogonalStepMode = event.mode,
                flow = currentState.flow.copy(orthogonalStepMode = event.mode),
                hasUnsavedChanges = true
            )
        )

        is FlowEvent.UpdateOrthogonalPortLead -> FlowEventResult(
            currentState.copy(
                orthogonalPortLead = event.enabled,
                flow = currentState.flow.copy(orthogonalPortLead = event.enabled),
                hasUnsavedChanges = true
            )
        )

        is FlowEvent.ToggleStructuredConnectionMode -> FlowEventResult(
            currentState.copy(isAdvancedConnectionMode = !currentState.isAdvancedConnectionMode)
        )

        is FlowEvent.ToggleHideConnectionPorts -> {
            val newHide = !currentState.hideConnectionPointsUnlessHovered
            settingsRepository?.updateSettings { appSettings ->
                appSettings.copy(flows = appSettings.flows.copy(hideConnectionPointsUnlessHovered = newHide))
            }
            FlowEventResult(currentState.copy(hideConnectionPointsUnlessHovered = newHide))
        }

        else -> null
    }

    private fun toggleId(ids: Set<Long>, targetId: Long): Set<Long> =
        if (ids.contains(targetId)) ids - targetId else ids + targetId

    private fun totalSelectionCount(state: FlowEditorState): Int =
        state.selectedNodeIds.size + state.selectedGroupIds.size + state.selectedLabelIds.size + state.selectedPointIds.size

    private fun paintOrWashSelectionOrSingle(
        currentState: FlowEditorState,
        isSelected: Boolean,
        color: String?,
        forceConnections: Boolean = false,
        singleTransform: () -> org.wip.plugintoolkit.features.flows.model.Flow
    ): FlowEventResult {
        if (isSelected && totalSelectionCount(currentState) > 1) {
            val newState = applyPaintToSelection(currentState, color, forceConnections)
            return FlowEventResult(newState, PaintElementsCommand(currentState.flow, newState.flow))
        }
        val newFlow = singleTransform()
        return FlowEventResult(
            state = currentState.copy(flow = newFlow, hasUnsavedChanges = true),
            command = PaintElementsCommand(currentState.flow, newFlow)
        )
    }

    private fun paintConnection(
        currentState: FlowEditorState,
        targetConnection: org.wip.plugintoolkit.features.flows.model.Connection,
        color: String?
    ): FlowEventResult {
        val newFlow = currentState.flow.copy(
            connections = currentState.flow.connections.map {
                if (it == targetConnection) it.copy(color = color) else it
            }
        )
        return FlowEventResult(
            state = currentState.copy(flow = newFlow, hasUnsavedChanges = true),
            command = PaintElementsCommand(currentState.flow, newFlow)
        )
    }

    private fun paintSelectionIfNonEmpty(currentState: FlowEditorState, color: String?): FlowEventResult {
        if (totalSelectionCount(currentState) == 0) return FlowEventResult(currentState)
        val newState = applyPaintToSelection(currentState, color)
        return FlowEventResult(newState, PaintElementsCommand(currentState.flow, newState.flow))
    }

    fun applyPaintToSelection(
        currentState: FlowEditorState,
        color: String?,
        forceConnections: Boolean = false
    ): FlowEditorState {
        val selectedNodeIds = currentState.selectedNodeIds
        val selectedGroupIds = currentState.selectedGroupIds
        val selectedLabelIds = currentState.selectedLabelIds
        val selectedPointIds = currentState.selectedPointIds

        val updatedNodes = currentState.flow.nodes.map { node ->
            if (node.id in selectedNodeIds) node.copyWithColor(color) else node
        }
        val updatedGroups = currentState.flow.groups.map { grp ->
            if (grp.id in selectedGroupIds) grp.copy(color = color) else grp
        }
        val updatedLabels = currentState.flow.labels.map { lbl ->
            if (lbl.id in selectedLabelIds) lbl.copy(color = color) else lbl
        }
        val updatedJunctions = currentState.flow.junctions.map { junc ->
            if (junc.id in selectedPointIds) junc.copy(color = color) else junc
        }
        val updatedConnections = currentState.flow.connections.map { conn ->
            if (conn.sourceNodeId in selectedNodeIds || (conn.sourceJunctionId != null && conn.sourceJunctionId in selectedPointIds)) {
                if (forceConnections || conn.color == null || color == null) {
                    conn.copy(color = color)
                } else {
                    conn
                }
            } else {
                conn
            }
        }
        val newFlow = currentState.flow.copy(
            nodes = updatedNodes,
            groups = updatedGroups,
            labels = updatedLabels,
            junctions = updatedJunctions,
            connections = updatedConnections
        )
        return currentState.copy(flow = newFlow, hasUnsavedChanges = true)
    }

    private fun copySelectedNodes(currentState: FlowEditorState) {
        val selectedNodes = currentState.selectedNodeIds
        val selectedGroups = currentState.selectedGroupIds
        val selectedLabels = currentState.selectedLabelIds
        val selectedPoints = currentState.selectedPointIds

        if (selectedNodes.isEmpty() && selectedGroups.isEmpty() && selectedLabels.isEmpty() && selectedPoints.isEmpty()) {
            return
        }

        val groupContainedNodeIds = currentState.flow.groups
            .filter { it.id in selectedGroups }
            .flatMap { it.nodeIds }
            .toSet()
        val allNodesToCopy = selectedNodes + groupContainedNodeIds

        val wireJunctions = mutableSetOf<Long>()
        for (conn in currentState.flow.connections) {
            val tree = currentState.flow.findConnectedWireTree(conn)
            val treeNodes = currentState.flow.findConnectedNodesForWireTree(tree)
            if (treeNodes.isNotEmpty() && treeNodes.all { it in allNodesToCopy }) {
                tree.forEach { c ->
                    c.sourceJunctionId?.let { wireJunctions.add(it) }
                    c.targetJunctionId?.let { wireJunctions.add(it) }
                }
            }
        }
        val allJunctionsToCopy = selectedPoints + wireJunctions

        clipboardService.copy(
            nodes = currentState.flow.nodes.filter { it.id in allNodesToCopy },
            junctions = currentState.flow.junctions.filter { it.id in allJunctionsToCopy },
            connections = currentState.flow.connections.filter { conn ->
                val sourceValid = (conn.sourceNodeId in allNodesToCopy) || (conn.sourceJunctionId != null && conn.sourceJunctionId in allJunctionsToCopy)
                val targetValid = (conn.targetNodeId in allNodesToCopy) || (conn.targetJunctionId != null && conn.targetJunctionId in allJunctionsToCopy) || (conn.floatingTarget != null)
                sourceValid && targetValid
            },
            groups = currentState.flow.groups.filter { it.id in selectedGroups },
            labels = currentState.flow.labels.filter { it.id in selectedLabels }
        )
    }

    private fun pasteNodes(currentState: FlowEditorState, position: Offset): FlowEventResult {
        val clipboard = clipboardService.getContents()
        if (!clipboard.isNotEmpty) return FlowEventResult(currentState)

        var nextId = currentState.nextId
        val idMapping = mutableMapOf<Long, Long>()
        val newNodes = clipboard.nodes.map { node ->
            val newId = nextId++
            idMapping[node.id] = newId
            node.copyWithId(newId)
        }

        var nextJuncId = (currentState.flow.junctions.maxOfOrNull { it.id } ?: 0L) + 1L
        val junctionIdMapping = mutableMapOf<Long, Long>()
        val newJunctions = clipboard.junctions.map { junc ->
            val newJId = nextJuncId++
            junctionIdMapping[junc.id] = newJId
            junc.copy(id = newJId)
        }

        val offsetDelta = if (newNodes.isNotEmpty() || newJunctions.isNotEmpty()) {
            val allPositions = newNodes.map { it.position } + newJunctions.map { it.position }
            val minX = allPositions.minOfOrNull { it.x } ?: 0f
            val minY = allPositions.minOfOrNull { it.y } ?: 0f
            val maxX = allPositions.maxOfOrNull { it.x } ?: 0f
            val maxY = allPositions.maxOfOrNull { it.y } ?: 0f
            val centerX = minX + (maxX - minX) / 2f
            val centerY = minY + (maxY - minY) / 2f
            ModelOffset(position.x - centerX, position.y - centerY)
        } else {
            ModelOffset(30f, 30f)
        }

        val positionedNodes = newNodes.map { node ->
            node.copyWithPosition((node.position + offsetDelta).snapToGrid())
        }
        val positionedJunctions = newJunctions.map { junc ->
            junc.copy(position = (junc.position + offsetDelta).snapToGrid())
        }

        val newConnections = clipboard.connections.mapNotNull { conn ->
            val newSourceId = if (conn.sourceNodeId >= 0L) idMapping[conn.sourceNodeId] else conn.sourceNodeId
            val newTargetId = if (conn.targetNodeId >= 0L) idMapping[conn.targetNodeId] else conn.targetNodeId
            val newSourceJuncId = if (conn.sourceJunctionId != null) junctionIdMapping[conn.sourceJunctionId] else null
            val newTargetJuncId = if (conn.targetJunctionId != null) junctionIdMapping[conn.targetJunctionId] else null

            val validSource = (conn.sourceNodeId >= 0L && newSourceId != null) || (conn.sourceJunctionId != null && newSourceJuncId != null)
            val validTarget = (conn.targetNodeId >= 0L && newTargetId != null) || (conn.targetJunctionId != null && newTargetJuncId != null) || (conn.floatingTarget != null)
            if (validSource && validTarget) {
                conn.copy(
                    sourceNodeId = newSourceId ?: conn.sourceNodeId,
                    targetNodeId = newTargetId ?: conn.targetNodeId,
                    sourceJunctionId = newSourceJuncId,
                    targetJunctionId = newTargetJuncId,
                    waypoints = conn.waypoints.map { (it + offsetDelta).snapToGrid() }
                )
            } else {
                null
            }
        }

        var nextGroupId = (currentState.flow.groups.maxOfOrNull { it.id } ?: 0L) + 1L
        val positionedGroups = clipboard.groups.map { grp ->
            val newGId = nextGroupId++
            grp.copy(
                id = newGId,
                position = (grp.position + offsetDelta).snapToGrid(),
                nodeIds = grp.nodeIds.mapNotNull { idMapping[it] }
            )
        }

        var nextLabelId = (currentState.flow.labels.maxOfOrNull { it.id } ?: 0L) + 1L
        val positionedLabels = clipboard.labels.map { lbl ->
            val newLId = nextLabelId++
            lbl.copy(
                id = newLId,
                position = (lbl.position + offsetDelta).snapToGrid()
            )
        }

        val newState = currentState.copy(
            nextId = maxOf(nextId, nextJuncId),
            flow = currentState.flow.copy(
                nodes = currentState.flow.nodes + positionedNodes,
                junctions = currentState.flow.junctions + positionedJunctions,
                connections = currentState.flow.connections + newConnections,
                groups = currentState.flow.groups + positionedGroups,
                labels = currentState.flow.labels + positionedLabels
            ),
            selectedNodeIds = positionedNodes.map { it.id }.toSet(),
            selectedPointIds = positionedJunctions.map { it.id }.toSet(),
            selectedGroupIds = positionedGroups.map { it.id }.toSet(),
            selectedLabelIds = positionedLabels.map { it.id }.toSet(),
            hasUnsavedChanges = true
        )
        val commands = positionedNodes.map { AddNodeCommand(it) } +
            positionedJunctions.map { AddJunctionCommand(it) } +
            newConnections.map { ConnectPortsCommand(it) } +
            positionedGroups.map { AddGroupCommand(it) } +
            positionedLabels.map { AddLabelCommand(it) }
        return FlowEventResult(
            state = newState,
            command = CompositeCommand("Paste elements", commands),
            shouldRunTypeInference = true
        )
    }

    private fun deleteSelectedNodes(currentState: FlowEditorState): FlowEventResult {
        var workingFlow = currentState.flow
        for (juncId in currentState.selectedPointIds) {
            workingFlow = workingFlow.removeJunctionWithBridging(juncId).first
        }
        val deletedNodes = workingFlow.nodes.filter { it.id in currentState.selectedNodeIds }
        val cascadeConns = workingFlow.connections.filter {
            it.sourceNodeId in currentState.selectedNodeIds || it.targetNodeId in currentState.selectedNodeIds
        }
        val deletedLabels = workingFlow.labels.filter { it.id in currentState.selectedLabelIds }
        val deletedGroups = workingFlow.groups.filter { it.id in currentState.selectedGroupIds }
        val deletedPoints = currentState.flow.junctions.filter { it.id in currentState.selectedPointIds }

        val updatedFlow = workingFlow.copy(
            nodes = workingFlow.nodes.filter { it.id !in currentState.selectedNodeIds },
            connections = workingFlow.connections.filter { it !in cascadeConns },
            labels = workingFlow.labels.filter { it.id !in currentState.selectedLabelIds },
            groups = workingFlow.groups.filter { it.id !in currentState.selectedGroupIds }
        ).purgeStrayPoints()

        val newState = currentState.copy(
            flow = updatedFlow,
            selectedNodeIds = emptySet(),
            selectedLabelIds = emptySet(),
            selectedGroupIds = emptySet(),
            selectedPointIds = emptySet(),
            hasUnsavedChanges = true
        )
        val updatedConnSet = updatedFlow.connections.toSet()
        val updatedJuncIds = updatedFlow.junctions.map { j -> j.id }.toSet()
        val originalConnSet = currentState.flow.connections.toSet()

        val removedConns = currentState.flow.connections.filter { it !in updatedConnSet }
        val removedJuncs = (currentState.flow.junctions.filter { it.id !in updatedJuncIds } + deletedPoints).distinctBy { it.id }
        val addedConns = updatedFlow.connections.filter { it !in originalConnSet }

        val nodeIndices = currentState.flow.nodes.mapIndexed { idx, n -> n.id to idx }.toMap()
        val commands = mutableListOf<FlowCommand>()
        if (deletedNodes.isNotEmpty() || removedConns.isNotEmpty() || removedJuncs.isNotEmpty() || addedConns.isNotEmpty()) {
            commands.add(
                DeleteNodesCommand(
                    deletedNodes = deletedNodes,
                    cascadeConnections = removedConns,
                    cascadeJunctions = removedJuncs,
                    addedConnections = addedConns,
                    originalNodeIndices = nodeIndices,
                    originalSelectedNodeIds = currentState.selectedNodeIds,
                    originalSelectedPointIds = currentState.selectedPointIds
                )
            )
        }
        deletedLabels.forEach { commands.add(DeleteLabelCommand(it)) }
        deletedGroups.forEach { commands.add(DeleteGroupCommand(it)) }

        return FlowEventResult(
            state = newState,
            command = if (commands.isNotEmpty()) CompositeCommand("Delete selected elements", commands) else null,
            shouldRunTypeInference = true
        )
    }
}
