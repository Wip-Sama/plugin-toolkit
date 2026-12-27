package org.wip.plugintoolkit.features.flows.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.flow_info_button_tooltip
import plugintoolkit.composeapp.generated.resources.node_port_inactive_connected_warning
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.FlowGroup
import org.wip.plugintoolkit.features.flows.model.FlowLabel
import org.wip.plugintoolkit.features.flows.ui.toModelOffset
import org.wip.plugintoolkit.features.flows.ui.toComposeOffset
import org.wip.plugintoolkit.features.flows.ui.canvas.BoardGridAndConnectionsCanvas
import org.wip.plugintoolkit.features.flows.ui.canvas.BoardInteractionState
import org.wip.plugintoolkit.features.flows.ui.canvas.StructuredConnectionStartInfo
import org.wip.plugintoolkit.features.flows.ui.canvas.SelectionBoxCanvas
import org.wip.plugintoolkit.features.flows.ui.canvas.boardConnectionTapGesture
import org.wip.plugintoolkit.features.flows.ui.canvas.boardKeyboardHandler
import org.wip.plugintoolkit.features.flows.ui.canvas.boardPanGesture
import org.wip.plugintoolkit.features.flows.ui.canvas.boardPointerEventGesture
import org.wip.plugintoolkit.features.flows.ui.canvas.boardSelectionBoxGesture
import org.wip.plugintoolkit.features.flows.utils.BoardMathUtils
import org.wip.plugintoolkit.features.flows.viewmodel.FlowEditorState
import org.wip.plugintoolkit.features.settings.model.ConnectionCurveStyle
import org.wip.plugintoolkit.features.settings.model.OrthogonalStepMode
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutSituation
import org.wip.plugintoolkit.features.shortcuts.ui.LocalShortcutManager
import org.wip.plugintoolkit.features.controls.ui.LocalCanvasControlScheme
import org.wip.plugintoolkit.shared.components.LocalOverlayHost
import org.wip.plugintoolkit.shared.components.LocalTooltipState
import org.wip.plugintoolkit.shared.components.menu.ToolkitDropdownMenuItem
import org.wip.plugintoolkit.shared.components.tooltip
import kotlin.math.roundToInt

/**
 * Precomputed incoming/outgoing external connection flags for all groups on a board.
 */
internal data class GroupConnectionFlags(
    val groupsWithIncoming: Set<Long>,
    val groupsWithOutgoing: Set<Long>
)

/**
 * Computes which groups have external incoming or outgoing connections in a single O(G + C) pass.
 */
internal fun computeGroupConnectionFlags(
    groups: List<FlowGroup>,
    connections: List<Connection>
): GroupConnectionFlags {
    if (groups.isEmpty() || connections.isEmpty()) {
        return GroupConnectionFlags(emptySet(), emptySet())
    }
    val nodeToGroupIds = HashMap<Long, MutableList<Long>>()
    val groupNodeSets = HashMap<Long, Set<Long>>(groups.size)
    for (group in groups) {
        val nodeSet = group.nodeIds.toSet()
        groupNodeSets[group.id] = nodeSet
        for (nodeId in nodeSet) {
            nodeToGroupIds.getOrPut(nodeId) { mutableListOf() }.add(group.id)
        }
    }
    val incoming = HashSet<Long>()
    val outgoing = HashSet<Long>()
    for (connection in connections) {
        val sourceGroups = nodeToGroupIds[connection.sourceNodeId]
        if (sourceGroups != null) {
            for (groupId in sourceGroups) {
                if (connection.targetNodeId !in groupNodeSets[groupId].orEmpty()) {
                    outgoing.add(groupId)
                }
            }
        }
        val targetGroups = nodeToGroupIds[connection.targetNodeId]
        if (targetGroups != null) {
            for (groupId in targetGroups) {
                if (connection.sourceNodeId !in groupNodeSets[groupId].orEmpty()) {
                    incoming.add(groupId)
                }
            }
        }
    }
    return GroupConnectionFlags(groupsWithIncoming = incoming, groupsWithOutgoing = outgoing)
}

/**
 * Collects distinct non-blank colors across all flow elements while preserving insertion order.
 */
internal fun collectDistinctFlowColors(flow: Flow): List<String> {
    val result = LinkedHashSet<String>()
    flow.nodes.forEach { it.color?.takeIf(String::isNotBlank)?.let(result::add) }
    flow.connections.forEach { it.color?.takeIf(String::isNotBlank)?.let(result::add) }
    flow.junctions.forEach { it.color?.takeIf(String::isNotBlank)?.let(result::add) }
    flow.groups.forEach { it.color?.takeIf(String::isNotBlank)?.let(result::add) }
    flow.labels.forEach { it.color?.takeIf(String::isNotBlank)?.let(result::add) }
    return result.toList()
}

/**
 * Computes the screen-space midpoint of a direct connection badge, applying [scale] and [offset] exactly once.
 */
internal fun computeOrderBadgeScreenMidpoint(
    sourceBoardPos: Offset,
    targetBoardPos: Offset,
    scale: Float,
    offset: Offset
): Offset {
    val startPos = (sourceBoardPos * scale) + offset
    val endPos = (targetBoardPos * scale) + offset
    return BoardMathUtils.getBezierMidpoint(startPos, endPos)
}

private class FlowColorCache(
    var colors: List<String> = emptyList(),
    var initialized: Boolean = false
)

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun BoardCanvas(
    state: FlowEditorState,
    flow: Flow,
    onPan: (Offset) -> Unit,
    onZoom: (Float, Offset, Boolean) -> Unit,
    isDrawingConnection: Boolean,
    draggingNodeFromPalette: PaletteNode?,
    getPortBoardPosition: (Long, String, Boolean) -> Offset?,
    highlightedPortId: String?,
    highlightedNodeId: Long?,
    connectionStartNodeId: Long?,
    connectionStartPortId: String?,
    connectionStartIsOutput: Boolean,
    connectionCurrentPos: Offset,
    onBoardLayoutCoordinatesChanged: (LayoutCoordinates) -> Unit,
    onBoardSizeChanged: (IntSize) -> Unit,
    onDeleteConnection: (Connection) -> Unit,
    onDetachConnection: (Connection, Boolean, Offset) -> Unit,
    onConnectionDrag: (Offset) -> Unit,
    onConnectionDrop: (Boolean) -> Unit,
    onMoveConnectionFirst: (Connection) -> Unit,
    onMoveConnectionLast: (Connection) -> Unit,
    selectedNodeIds: Set<Long>,
    onSelectNodes: (Set<Long>) -> Unit,
    onClearSelection: () -> Unit,
    onDeleteSelectedNodes: () -> Unit,
    onCopy: () -> Unit,
    onPaste: (Offset) -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    nodeSizes: Map<Long, IntSize>,
    isReadOnly: Boolean = false,
    problematicConnections: Set<Connection> = emptySet(),
    portLayoutVersion: LongState? = null,
    onTogglePaintTool: () -> Unit = {},
    onToggleWashTool: () -> Unit = {},
    onSelectPaintColor: (String) -> Unit = {},
    onAddGroup: () -> Unit = {},
    onAddLabel: () -> Unit = {},
    onUpdateGroup: (FlowGroup) -> Unit = {},
    onDeleteGroup: (FlowGroup) -> Unit = {},
    onMoveGroup: (Long, org.wip.plugintoolkit.features.flows.model.Offset, Boolean) -> Unit = { _, _, _ -> },
    onUpdateLabel: (FlowLabel) -> Unit = {},
    onDeleteLabel: (FlowLabel) -> Unit = {},
    onMoveLabel: (Long, org.wip.plugintoolkit.features.flows.model.Offset, Boolean) -> Unit = { _, _, _ -> },
    onMoveElement: (Long, Offset) -> Unit = { _, _ -> },
    onEndMoveElement: (Long) -> Unit = {},
    onMoveSegment: ((Connection, Int, org.wip.plugintoolkit.features.flows.model.Offset) -> Unit)? = null,
    onEndMoveSegment: ((Connection, Int, org.wip.plugintoolkit.features.flows.model.Offset) -> Unit)? = null,
    onChangeConnectionStyle: (ConnectionCurveStyle) -> Unit = {},
    onChangeConnectionRoundness: (Float) -> Unit = {},
    onChangeOrthogonalStepMode: (OrthogonalStepMode) -> Unit = {},
    onChangeOrthogonalPortLead: (Boolean) -> Unit = {},
    onPaintConnection: ((Connection) -> Unit)? = null,
    onWashConnection: ((Connection) -> Unit)? = null,
    onPaintGroup: ((Long) -> Unit)? = null,
    onWashGroup: ((Long) -> Unit)? = null,
    onPaintLabel: ((Long) -> Unit)? = null,
    onWashLabel: ((Long) -> Unit)? = null,
    onPaintJunction: ((Long) -> Unit)? = null,
    onWashJunction: ((Long) -> Unit)? = null,
    onMoveJunction: ((Long, org.wip.plugintoolkit.features.flows.model.Offset) -> Unit)? = null,
    onEndMoveJunction: ((Map<Long, Pair<org.wip.plugintoolkit.features.flows.model.Offset, org.wip.plugintoolkit.features.flows.model.Offset>>, Map<Long, Pair<org.wip.plugintoolkit.features.flows.model.Offset, org.wip.plugintoolkit.features.flows.model.Offset>>, Map<Long, Pair<org.wip.plugintoolkit.features.flows.model.Offset, org.wip.plugintoolkit.features.flows.model.Offset>>, Map<Long, Pair<org.wip.plugintoolkit.features.flows.model.Offset, org.wip.plugintoolkit.features.flows.model.Offset>>) -> Unit)? = null,
    onDeleteJunction: ((Long) -> Unit)? = null,
    onSampleColor: (String) -> Unit = {},
    onResizeGroup: (Long, Offset, Offset, Boolean) -> Unit = { _, _, _, _ -> },
    onSelectLabels: (Set<Long>) -> Unit = {},
    onSelectGroups: (Set<Long>) -> Unit = {},
    onSelectPoints: (Set<Long>) -> Unit = {},
    onSelectGroup: ((Long, Boolean) -> Unit)? = null,
    onSelectLabel: ((Long, Boolean) -> Unit)? = null,
    onAddWaypoint: (Connection, Offset) -> Unit = { _, _ -> },
    onMoveWaypoint: (Connection, Int, org.wip.plugintoolkit.features.flows.model.Offset) -> Unit = { _, _, _ -> },
    onDeleteWaypoint: (Connection, Int) -> Unit = { _, _ -> },
    onDeleteConnectionSegment: (Connection, Int) -> Unit = { _, _ -> },
    onInsertWaypoint: (Connection, Int, org.wip.plugintoolkit.features.flows.model.Offset) -> Unit = { _, _, _ -> },
    onFinalizeStructuredConnection: (Long?, String?, Long?, Long, String, List<org.wip.plugintoolkit.features.flows.model.Offset>, Long?) -> Unit = { _, _, _, _, _, _, _ -> },
    onLeaveStructuredConnectionAtLastPoint: (Long?, String?, Long?, List<org.wip.plugintoolkit.features.flows.model.Offset>) -> Unit = { _, _, _, _ -> },
    onSplitConnectionAndConnect: ((Connection, org.wip.plugintoolkit.features.flows.model.Offset, Long?, String?, Long?, Long?, String?, Long?, List<org.wip.plugintoolkit.features.flows.model.Offset>) -> Unit)? = null,
    onResetDrawingConnection: () -> Unit = {},
    onToggleStructuredConnectionMode: () -> Unit = {},
    onAddJunctionAndBranch: (Connection, Offset, Int) -> Unit = { _, _, _ -> },
    onToggleEyedropper: () -> Unit = {},
    onToggleAdvancedConnectionMode: () -> Unit = {},
    onToggleHideConnectionPorts: () -> Unit = {},
    onPaintSelection: () -> Unit = {},
    onWashSelection: () -> Unit = {},
    onExportImage: (() -> Unit)? = null,
    structuredConnectionStartInfo: StructuredConnectionStartInfo? = null,
    onClearStructuredConnectionStartInfo: () -> Unit = {},
    interactionState: BoardInteractionState = remember { BoardInteractionState() },
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.(hoveredConnection: Connection?, hoveredNodeId: Long?, onHoverNode: (Long?) -> Unit) -> Unit
) {
    val currentDensity = LocalDensity.current
    val boardDensity = remember(currentDensity) {
        if (currentDensity.density == 1f) currentDensity
        else Density(density = 1f, fontScale = currentDensity.fontScale * currentDensity.density)
    }
    val density = boardDensity
    val focusRequester = remember { FocusRequester() }
    val shortcutManager = LocalShortcutManager.current
    val controlScheme = LocalCanvasControlScheme.current

    var boardSize by remember { mutableStateOf(IntSize.Zero) }

    var hoveredConnectionTooltipVisible by remember { mutableStateOf(false) }
    LaunchedEffect(interactionState.hoveredConnection) {
        hoveredConnectionTooltipVisible = false
        if (interactionState.hoveredConnection != null) {
            delay(1000)
            hoveredConnectionTooltipVisible = true
        }
    }

    LaunchedEffect(flow.connections) {
        if (interactionState.hoveredConnection != null && !flow.connections.contains(interactionState.hoveredConnection)) {
            interactionState.clearHoveredConnection()
        }
    }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    LaunchedEffect(structuredConnectionStartInfo) {
        structuredConnectionStartInfo?.let { info ->
            interactionState.isDrawingStructuredConnection = true
            interactionState.structuredConnectionStartNodeId = info.nodeId
            interactionState.structuredConnectionStartPortId = info.portId
            interactionState.structuredConnectionStartIsOutput = info.isOutput
            interactionState.structuredConnectionSourceJunctionId = info.sourceJunctionId
            interactionState.structuredConnectionPoints = info.initialWaypoints.toMutableList()
            val portPos = if (info.nodeId != null && info.portId != null) {
                getPortBoardPosition(info.nodeId, info.portId, info.isOutput) ?: Offset.Zero
            } else Offset.Zero
            interactionState.structuredConnectionLivePos = info.livePos ?: portPos
            onClearStructuredConnectionStartInfo()
        }
    }

    LaunchedEffect(
        shortcutManager,
        interactionState.hoveredConnection,
        interactionState.hoveredNodeId,
        interactionState.hoveredJunctionId,
        interactionState.hoveredWaypoint,
        interactionState.hoveredMidpoint,
        interactionState.selectedConnection,
        interactionState.selectedJunctionId,
        selectedNodeIds,
        state.selectedPointIds,
        state.selectedLabelIds,
        state.selectedGroupIds
    ) {
        if (shortcutManager != null) {
            val zones = mutableSetOf(ShortcutSituation.Global, ShortcutSituation.FlowBoard)
            val hasSelection = selectedNodeIds.isNotEmpty() ||
                state.selectedPointIds.isNotEmpty() ||
                state.selectedLabelIds.isNotEmpty() ||
                state.selectedGroupIds.isNotEmpty() ||
                interactionState.selectedConnection != null ||
                interactionState.selectedJunctionId != null
            if (hasSelection) {
                zones.add(ShortcutSituation.FlowSelection)
            }
            if (interactionState.hoveredNodeId != null) {
                zones.add(ShortcutSituation.FlowNode)
            }
            if (interactionState.hoveredConnection != null) {
                zones.add(ShortcutSituation.FlowWire)
            }
            if (interactionState.hoveredJunctionId != null ||
                interactionState.hoveredWaypoint != null ||
                interactionState.hoveredMidpoint != null
            ) {
                zones.add(ShortcutSituation.FlowConnectionPoint)
            }
            shortcutManager.setActiveSituations(zones)

            val pointer = when {
                interactionState.hoveredJunctionId != null ||
                interactionState.hoveredWaypoint != null ||
                interactionState.hoveredMidpoint != null -> ShortcutSituation.FlowConnectionPoint
                interactionState.hoveredNodeId != null -> ShortcutSituation.FlowNode
                interactionState.hoveredConnection != null -> ShortcutSituation.FlowWire
                else -> ShortcutSituation.FlowBoard
            }
            shortcutManager.setPointerSituation(pointer)
        }
    }

    DisposableEffect(shortcutManager) {
        onDispose {
            shortcutManager?.setActiveSituations(setOf(ShortcutSituation.Global))
            shortcutManager?.setPointerSituation(null)
        }
    }

    val dimensions = ToolkitTheme.dimensions
    val spacing = ToolkitTheme.spacing

    CompositionLocalProvider(LocalDensity provides boardDensity) {
        Box(
            modifier = modifier
                .fillMaxSize()
            .testTag("board_canvas")
            .onGloballyPositioned { onBoardLayoutCoordinatesChanged(it) }
            .onSizeChanged {
                boardSize = it
                onBoardSizeChanged(it)
            }
            .onPointerEvent(PointerEventType.Exit) {
                shortcutManager?.setPointerSituation(null)
            }
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .focusRequester(focusRequester)
            .focusable()
            .boardKeyboardHandler(
                interactionState = interactionState,
                scale = state.scale,
                offset = state.offset.toComposeOffset(),
                getPortBoardPosition = getPortBoardPosition,
                selectedNodeIds = selectedNodeIds,
                selectedPointIds = state.selectedPointIds,
                selectedLabelIds = state.selectedLabelIds,
                selectedGroupIds = state.selectedGroupIds,
                onDeleteSelectedNodes = onDeleteSelectedNodes,
                onUndo = onUndo,
                onRedo = onRedo,
                onCopy = onCopy,
                onPaste = onPaste,
                isReadOnly = isReadOnly,
                onTogglePaintTool = onTogglePaintTool,
                onToggleWashTool = onToggleWashTool,
                onToggleStructuredConnectionMode = onToggleStructuredConnectionMode,
                onToggleEyedropper = onToggleEyedropper,
                onLeaveStructuredConnectionAtLastPoint = { sNodeId, sPortId, sJuncId, pts ->
                    onLeaveStructuredConnectionAtLastPoint(sNodeId, sPortId, sJuncId, pts.map { it.toModelOffset() })
                },
                onExportImage = onExportImage,
                shortcutManager = shortcutManager
            )
            .boardConnectionTapGesture(
                interactionState = interactionState,
                connections = flow.connections,
                scale = state.scale,
                offset = state.offset.toComposeOffset(),
                getPortBoardPosition = getPortBoardPosition,
                focusRequester = focusRequester,
                nodes = flow.nodes,
                nodeSizes = nodeSizes,
                density = density,
                defaultNodeWidthPx = with(density) { dimensions.nodeWidth.toPx() },
                onClearSelection = onClearSelection,
                isPaintToolActive = state.isPaintToolActive,
                isWashToolActive = state.isWashToolActive,
                isEyedropperActive = state.isEyedropperActive,
                onPaintConnection = onPaintConnection,
                onWashConnection = onWashConnection,
                onSampleColor = onSampleColor,
                junctions = flow.junctions,
                curveStyle = state.connectionCurveStyle,
                roundness = state.connectionRoundness,
                orthogonalStepMode = state.orthogonalStepMode ?: flow.orthogonalStepMode ?: OrthogonalStepMode.Auto,
                orthogonalPortLead = state.orthogonalPortLead ?: flow.orthogonalPortLead ?: false,
                groups = flow.groups,
                labels = flow.labels
            )
            .boardPanGesture(
                focusRequester = focusRequester,
                controlScheme = controlScheme,
                shortcutManager = shortcutManager,
                onPan = onPan
            )
            .boardPointerEventGesture(
                interactionState = interactionState,
                isDrawingConnection = isDrawingConnection,
                scale = state.scale,
                offset = state.offset.toComposeOffset(),
                nodes = flow.nodes,
                connections = flow.connections,
                getPortBoardPosition = getPortBoardPosition,
                onZoom = onZoom,
                onConnectionDrag = onConnectionDrag,
                onConnectionDrop = onConnectionDrop,
                onDeleteConnection = onDeleteConnection,
                onDetachConnection = onDetachConnection,
                junctions = flow.junctions,
                onMoveJunction = onMoveJunction,
                onEndMoveJunction = onEndMoveJunction,
                onDeleteJunction = onDeleteJunction,
                onAddWaypoint = onAddWaypoint,
                onMoveWaypoint = onMoveWaypoint,
                onDeleteWaypoint = onDeleteWaypoint,
                onDeleteConnectionSegment = onDeleteConnectionSegment,
                onInsertWaypoint = onInsertWaypoint,
                onFinalizeStructuredConnection = onFinalizeStructuredConnection,
                connectionStartNodeId = connectionStartNodeId,
                connectionStartPortId = connectionStartPortId,
                connectionStartIsOutput = connectionStartIsOutput,
                curveStyle = state.connectionCurveStyle,
                roundness = state.connectionRoundness,
                orthogonalStepMode = state.orthogonalStepMode ?: flow.orthogonalStepMode ?: OrthogonalStepMode.Auto,
                orthogonalPortLead = state.orthogonalPortLead ?: flow.orthogonalPortLead ?: false,
                isAdvancedConnectionMode = state.isAdvancedConnectionMode,
                onAddJunctionAndBranch = onAddJunctionAndBranch,
                selectedPointIds = state.selectedPointIds,
                selectedNodeIds = selectedNodeIds,
                selectedGroupIds = state.selectedGroupIds,
                selectedLabelIds = state.selectedLabelIds,
                groups = flow.groups,
                labels = flow.labels,
                onSelectPoints = onSelectPoints,
                onSplitConnectionAndConnect = onSplitConnectionAndConnect,
                onResetDrawingConnection = onResetDrawingConnection,
                controlScheme = controlScheme,
                shortcutManager = shortcutManager,
                highlightedNodeId = highlightedNodeId,
                highlightedPortId = highlightedPortId,
                onSelectNodes = onSelectNodes,
                onSelectGroups = onSelectGroups,
                onSelectLabels = onSelectLabels,
                isPaintToolActive = state.isPaintToolActive,
                isWashToolActive = state.isWashToolActive,
                isEyedropperActive = state.isEyedropperActive,
                onPaintConnection = onPaintConnection,
                onWashConnection = onWashConnection,
                onPaintJunction = onPaintJunction,
                onWashJunction = onWashJunction,
                onSampleColor = onSampleColor,
                onMoveSegment = onMoveSegment,
                onEndMoveSegment = onEndMoveSegment,
                nodeSizes = nodeSizes,
                density = density,
                defaultNodeWidthPx = with(density) { dimensions.nodeWidth.toPx() }
            )
            .boardSelectionBoxGesture(
                interactionState = interactionState,
                isDrawingConnection = isDrawingConnection,
                nodes = flow.nodes,
                nodeSizes = nodeSizes,
                density = density,
                scale = state.scale,
                offset = state.offset.toComposeOffset(),
                defaultNodeWidthPx = with(density) { dimensions.nodeWidth.toPx() },
                focusRequester = focusRequester,
                onSelectNodes = onSelectNodes,
                labels = flow.labels,
                groups = flow.groups,
                junctions = flow.junctions,
                onSelectLabels = onSelectLabels,
                onSelectGroups = onSelectGroups,
                onSelectPoints = onSelectPoints,
                isPaintToolActive = state.isPaintToolActive,
                isWashToolActive = state.isWashToolActive,
                onPaintSelection = onPaintSelection,
                onWashSelection = onWashSelection,
                controlScheme = controlScheme,
                shortcutManager = shortcutManager
            )
    ) {
        val draggedId = state.draggedNodeId
        val isDraggedNode = remember(draggedId, flow.nodes) {
            draggedId != null && flow.nodes.any { it.id == draggedId }
        }
        val isDraggedGroup = remember(draggedId, flow.groups) {
            draggedId != null && flow.groups.any { it.id == draggedId }
        }
        val isDraggedLabel = remember(draggedId, flow.labels) {
            draggedId != null && flow.labels.any { it.id == draggedId }
        }
        val isDraggedPoint = remember(draggedId, flow.junctions) {
            draggedId != null && flow.junctions.any { it.id == draggedId }
        }

        val isDraggedInSelection = remember(
            draggedId,
            isDraggedNode,
            isDraggedGroup,
            isDraggedLabel,
            isDraggedPoint,
            state.selectedNodeIds,
            state.selectedGroupIds,
            state.selectedLabelIds,
            state.selectedPointIds
        ) {
            draggedId != null && (
                (isDraggedNode && state.selectedNodeIds.contains(draggedId)) ||
                (isDraggedGroup && state.selectedGroupIds.contains(draggedId)) ||
                (isDraggedLabel && state.selectedLabelIds.contains(draggedId)) ||
                (isDraggedPoint && state.selectedPointIds.contains(draggedId))
            )
        }

        val movingGroupIds = remember(draggedId, isDraggedGroup, state.selectedGroupIds, isDraggedInSelection) {
            if (draggedId == null) emptySet()
            else if (isDraggedInSelection) state.selectedGroupIds + (if (isDraggedGroup) setOf(draggedId) else emptySet())
            else if (isDraggedGroup) setOf(draggedId)
            else emptySet()
        }

        val movingLabelIds = remember(draggedId, isDraggedLabel, state.selectedLabelIds, isDraggedInSelection) {
            if (draggedId == null) emptySet()
            else if (isDraggedInSelection) state.selectedLabelIds + (if (isDraggedLabel) setOf(draggedId) else emptySet())
            else if (isDraggedLabel) setOf(draggedId)
            else emptySet()
        }

        val movingPointIds = remember(draggedId, isDraggedPoint, state.selectedPointIds, isDraggedInSelection, state.capturedJunctionIds) {
            val base = if (draggedId == null) emptySet()
            else if (isDraggedInSelection) state.selectedPointIds + (if (isDraggedPoint) setOf(draggedId) else emptySet())
            else if (isDraggedPoint) setOf(draggedId)
            else emptySet()
            base + state.capturedJunctionIds
        }

        val renderedGroups = remember(flow.groups, movingGroupIds, state.currentDragOffset) {
            if (state.currentDragOffset == org.wip.plugintoolkit.features.flows.model.Offset.Zero || movingGroupIds.isEmpty()) {
                flow.groups
            } else {
                flow.groups.map { grp ->
                    if (movingGroupIds.contains(grp.id)) {
                        grp.copy(position = grp.position + state.currentDragOffset)
                    } else grp
                }
            }
        }

        val renderedJunctions = remember(flow.junctions, movingPointIds, state.currentDragOffset) {
            if (state.currentDragOffset == org.wip.plugintoolkit.features.flows.model.Offset.Zero || movingPointIds.isEmpty()) {
                flow.junctions
            } else {
                flow.junctions.map { junc ->
                    if (movingPointIds.contains(junc.id)) {
                        junc.copy(position = junc.position + state.currentDragOffset)
                    } else junc
                }
            }
        }

        val renderedFlow = remember(flow, renderedGroups, renderedJunctions) {
            if (renderedGroups === flow.groups && renderedJunctions === flow.junctions) flow
            else flow.copy(groups = renderedGroups, junctions = renderedJunctions)
        }

        // 1. Grid and Connections Canvas
        BoardGridAndConnectionsCanvas(
            state = state,
            flow = renderedFlow,
            interactionState = interactionState,
            isDrawingConnection = isDrawingConnection,
            connectionStartNodeId = connectionStartNodeId,
            connectionStartPortId = connectionStartPortId,
            connectionStartIsOutput = connectionStartIsOutput,
            highlightedPortId = highlightedPortId,
            highlightedNodeId = highlightedNodeId,
            getPortBoardPosition = getPortBoardPosition,
            connectionCurrentPos = connectionCurrentPos,
            problematicConnections = problematicConnections,
            portLayoutVersion = portLayoutVersion,
            curveStyle = state.connectionCurveStyle,
            roundness = state.connectionRoundness,
            stepMode = state.orthogonalStepMode ?: flow.orthogonalStepMode ?: OrthogonalStepMode.Auto,
            orthogonalPortLead = state.orthogonalPortLead ?: flow.orthogonalPortLead ?: false
        )

        // 1.1 Groups Layer (Behind nodes and labels)
        val groupConnectionFlags = remember(flow.groups, flow.connections) {
            computeGroupConnectionFlags(flow.groups, flow.connections)
        }
        val draggedNode = remember(draggedId, state.flow.nodes) {
            draggedId?.let { id -> state.flow.nodes.find { it.id == id } }
        }
        val draggedNodeCurrPos = draggedNode?.let { it.position + state.currentDragOffset }

        flow.groups.forEach { group ->
            androidx.compose.runtime.key(group.id) {
                val hasIncoming = group.id in groupConnectionFlags.groupsWithIncoming
                val hasOutgoing = group.id in groupConnectionFlags.groupsWithOutgoing
                val isDropTarget = draggedNodeCurrPos != null &&
                    draggedNodeCurrPos.x >= group.position.x &&
                    draggedNodeCurrPos.x <= group.position.x + group.size.x &&
                    draggedNodeCurrPos.y >= group.position.y &&
                    draggedNodeCurrPos.y <= group.position.y + group.size.y

                val isGroupSelected = state.selectedGroupIds.contains(group.id)
                val isMoving = movingGroupIds.contains(group.id)
                val groupDragOffset = if (isMoving) state.currentDragOffset.toComposeOffset() else Offset.Zero
                
                val isBlocked = interactionState.hoveredJunctionId != null || 
                                interactionState.hoveredWaypoint != null || 
                                interactionState.hoveredMidpoint != null ||
                                interactionState.hoveredConnection != null ||
                                isDrawingConnection || interactionState.isDrawingStructuredConnection

                BoardElementContainer(
                    position = group.position.toComposeOffset(),
                    dragOffset = groupDragOffset,
                    scale = state.scale,
                    boardOffset = state.offset.toComposeOffset()
                ) {
                    FlowGroupComponent(
                        group = group,
                        stateScale = state.scale,
                        stateOffset = state.offset.toComposeOffset(),
                        isReadOnly = isReadOnly,
                        onUpdateGroup = onUpdateGroup,
                        onDeleteGroup = onDeleteGroup,
                        onDragDelta = { delta -> onMoveGroup(group.id, delta.toModelOffset(), false) },
                        onMove = onMoveElement,
                        onEndMove = onEndMoveElement,
                        isSelected = isGroupSelected,
                        onSelectGroup = onSelectGroup,
                        onPress = onSelectGroup,
                        isDropTarget = isDropTarget,
                        hasIncomingConnections = hasIncoming,
                        hasOutgoingConnections = hasOutgoing,
                        isPaintToolActive = state.isPaintToolActive,
                        isWashToolActive = state.isWashToolActive,
                        isEyedropperActive = state.isEyedropperActive,
                        onPaintGroup = onPaintGroup,
                        onWashGroup = onWashGroup,
                        onSampleColor = onSampleColor,
                        onResizeGroup = onResizeGroup,
                        isInteractionBlocked = isBlocked && !isMoving
                    )
                }
            }
        }

        // 1.2 Labels Layer
        flow.labels.forEach { label ->
            androidx.compose.runtime.key(label.id) {
                val isLabelSelected = state.selectedLabelIds.contains(label.id)
                val isMoving = movingLabelIds.contains(label.id)
                val labelDragOffset = if (isMoving) state.currentDragOffset.toComposeOffset() else Offset.Zero

                BoardElementContainer(
                    position = label.position.toComposeOffset(),
                    dragOffset = labelDragOffset,
                    scale = state.scale,
                    boardOffset = state.offset.toComposeOffset()
                ) {
                    FlowLabelComponent(
                        label = label,
                        stateScale = state.scale,
                        stateOffset = state.offset.toComposeOffset(),
                        isReadOnly = isReadOnly,
                        onUpdateLabel = onUpdateLabel,
                        onDeleteLabel = onDeleteLabel,
                        onDragDelta = { delta -> onMoveLabel(label.id, delta.toModelOffset(), false) },
                        onMove = onMoveElement,
                        onEndMove = onEndMoveElement,
                        isSelected = isLabelSelected,
                        onSelectLabel = onSelectLabel,
                        onPress = onSelectLabel,
                        isPaintToolActive = state.isPaintToolActive,
                        isWashToolActive = state.isWashToolActive,
                        isEyedropperActive = state.isEyedropperActive,
                        onPaintLabel = onPaintLabel,
                        onWashLabel = onWashLabel,
                        onSampleColor = onSampleColor
                    )
                }
            }
        }

        // Connection Hover Tooltip
        if (hoveredConnectionTooltipVisible && interactionState.hoveredConnection != null) {
            val conn = interactionState.hoveredConnection!!
            val isProblem = problematicConnections.contains(conn)
            val validationError = state.validationErrors.firstOrNull {
                it.sourceNodeId == conn.sourceNodeId && it.sourcePortId == conn.sourcePortId &&
                        it.targetNodeId == conn.targetNodeId && it.targetPortId == conn.targetPortId
            }
            val tooltipMsg = when {
                validationError != null -> validationError.message
                isProblem -> stringResource(Res.string.node_port_inactive_connected_warning)
                else -> null
            }
            if (tooltipMsg != null) {
                Popup(
                    offset = IntOffset(
                        interactionState.lastPointerPosition.x.toInt() + 16,
                        interactionState.lastPointerPosition.y.toInt() + 16
                    ),
                    properties = PopupProperties(focusable = false)
                ) {
                    Box(
                        modifier = Modifier
                            .shadow(ToolkitTheme.dimensions.elevationHigh, ToolkitTheme.shapes.extraSmall)
                            .background(MaterialTheme.colorScheme.surfaceVariant, ToolkitTheme.shapes.extraSmall)
                            .border(ToolkitTheme.dimensions.borderUnselected, MaterialTheme.colorScheme.outlineVariant, ToolkitTheme.shapes.extraSmall)
                            .padding(horizontal = ToolkitTheme.spacing.small, vertical = ToolkitTheme.spacing.extraSmall)
                    ) {
                        Text(
                            text = tooltipMsg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // 2. Render main children (nodes, preview)
        content(interactionState.hoveredConnection, interactionState.hoveredNodeId) { interactionState.hoveredNodeId = it }

        // 3. Selection Box overlay drawing
        SelectionBoxCanvas(
            interactionState = interactionState,
            scale = state.scale,
            offset = state.offset.toComposeOffset()
        )

        // 4. Order Badges
        val boardOffsetCompose = state.offset.toComposeOffset()
        flow.connections.forEach { conn ->
            if (conn.orderIndex != null) {
                androidx.compose.runtime.key(
                    conn.sourceNodeId,
                    conn.sourcePortId,
                    conn.targetNodeId,
                    conn.targetPortId
                ) {
                    ConnectionOrderBadge(
                        conn = conn,
                        scale = state.scale,
                        boardOffset = boardOffsetCompose,
                        portLayoutVersion = portLayoutVersion,
                        getPortBoardPosition = getPortBoardPosition,
                        onMoveConnectionFirst = onMoveConnectionFirst,
                        onMoveConnectionLast = onMoveConnectionLast
                    )
                }
            }
        }

        // 6. Floating App Bar (M3 Toolbar + Zoom Controls)
        val centerPosition = Offset(boardSize.width / 2f, boardSize.height / 2f)
        val isActivelyDragging = state.draggedNodeId != null ||
            interactionState.draggingJunctionId != null ||
            interactionState.draggingWaypoint != null ||
            interactionState.draggingSegment != null
        val colorCache = remember { FlowColorCache() }
        val skipColorScan = isActivelyDragging && colorCache.initialized
        val colorsInFlow = remember(
            if (skipColorScan) null else flow.nodes,
            if (skipColorScan) null else flow.connections,
            if (skipColorScan) null else flow.junctions,
            if (skipColorScan) null else flow.groups,
            if (skipColorScan) null else flow.labels
        ) {
            if (skipColorScan) {
                colorCache.colors
            } else {
                collectDistinctFlowColors(flow).also {
                    colorCache.colors = it
                    colorCache.initialized = true
                }
            }
        }

        Box(modifier = Modifier.align(Alignment.BottomCenter)) {
            CompositionLocalProvider(LocalDensity provides currentDensity) {
                FlowFloatingAppBar(
                    scale = state.scale,
                    isReadOnly = isReadOnly,
                    isPaintToolActive = state.isPaintToolActive,
                    isWashToolActive = state.isWashToolActive,
                    isEyedropperActive = state.isEyedropperActive,
                    isAdvancedConnectionMode = state.isAdvancedConnectionMode,
                    hideConnectionPointsUnlessHovered = state.hideConnectionPointsUnlessHovered,
                    activePaintColor = state.activePaintColor,
                    colorsInFlow = colorsInFlow,
                    connectionStyle = state.connectionCurveStyle,
                    connectionRoundness = state.connectionRoundness,
                    orthogonalStepMode = state.orthogonalStepMode ?: flow.orthogonalStepMode ?: OrthogonalStepMode.Auto,
                    orthogonalPortLead = state.orthogonalPortLead ?: flow.orthogonalPortLead ?: false,
                    onTogglePaintTool = onTogglePaintTool,
                    onToggleWashTool = onToggleWashTool,
                    onToggleEyedropper = onToggleEyedropper,
                    onToggleAdvancedConnectionMode = onToggleAdvancedConnectionMode,
                    onToggleHideConnectionPoints = onToggleHideConnectionPorts,
                    onSelectPaintColor = onSelectPaintColor,
                    onAddGroup = onAddGroup,
                    onAddLabel = onAddLabel,
                    onChangeConnectionStyle = onChangeConnectionStyle,
                    onChangeConnectionRoundness = onChangeConnectionRoundness,
                    onChangeOrthogonalStepMode = onChangeOrthogonalStepMode,
                    onChangeOrthogonalPortLead = onChangeOrthogonalPortLead,
                    onZoomIn = { onZoom(-1f, centerPosition, false) },
                    onZoomOut = { onZoom(1f, centerPosition, false) },
                    onExportImage = onExportImage,
                    modifier = Modifier
                )
            }
        }
    }
}
}

@Composable
private fun ConnectionOrderBadge(
    conn: Connection,
    scale: Float,
    boardOffset: Offset,
    portLayoutVersion: LongState?,
    getPortBoardPosition: (Long, String, Boolean) -> Offset?,
    onMoveConnectionFirst: (Connection) -> Unit,
    onMoveConnectionLast: (Connection) -> Unit
) {
    val dimensions = ToolkitTheme.dimensions
    val spacing = ToolkitTheme.spacing
    val overlay = LocalOverlayHost.current
    var showMenu by remember { mutableStateOf(false) }
    var wasMenuShown by remember { mutableStateOf(false) }

    DisposableEffect(overlay) {
        onDispose {
            if (wasMenuShown) {
                wasMenuShown = false
                overlay?.hide()
            }
        }
    }

    LaunchedEffect(showMenu, scale, boardOffset, overlay) {
        if (showMenu) {
            val sourcePos = getPortBoardPosition(conn.sourceNodeId, conn.sourcePortId, true)
            val targetPos = getPortBoardPosition(conn.targetNodeId, conn.targetPortId, false)
            if (sourcePos == null || targetPos == null) {
                showMenu = false
                return@LaunchedEffect
            }
            val popupPos = computeOrderBadgeScreenMidpoint(sourcePos, targetPos, scale, boardOffset)
            val bounds = Rect(
                left = popupPos.x,
                top = popupPos.y,
                right = popupPos.x,
                bottom = popupPos.y
            )
            wasMenuShown = true
            overlay?.show(
                bounds = bounds,
                onDismiss = { showMenu = false }
            ) {
                Card(
                    elevation = CardDefaults.cardElevation(defaultElevation = ToolkitTheme.dimensions.menuElevation),
                    shape = ToolkitTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                    modifier = Modifier.widthIn(min = ToolkitTheme.dimensions.menuMinWidth).clip(ToolkitTheme.shapes.large)
                ) {
                    Column(
                        modifier = Modifier.padding(
                            horizontal = ToolkitTheme.spacing.xs,
                            vertical = ToolkitTheme.spacing.xs
                        ),
                        verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.extraExtraSmall)
                    ) {
                        ToolkitDropdownMenuItem(
                            text = { Text("Move to Start") },
                            onClick = {
                                onMoveConnectionFirst(conn)
                                showMenu = false
                            }
                        )
                        ToolkitDropdownMenuItem(
                            text = { Text("Move to End") },
                            onClick = {
                                onMoveConnectionLast(conn)
                                showMenu = false
                            }
                        )
                    }
                }
            }
        } else if (wasMenuShown) {
            wasMenuShown = false
            overlay?.hide()
        }
    }

    Box(
        modifier = Modifier
            .testTag("order_badge_${conn.sourceNodeId}_${conn.targetNodeId}")
            .offset {
                // Read portLayoutVersion strictly in placement phase.
                if ((portLayoutVersion?.longValue ?: 0L) < 0L) return@offset IntOffset.Zero
                val currentSourcePortBoardPos = getPortBoardPosition(conn.sourceNodeId, conn.sourcePortId, true)
                val currentTargetPortBoardPos = getPortBoardPosition(conn.targetNodeId, conn.targetPortId, false)
                if (currentSourcePortBoardPos != null && currentTargetPortBoardPos != null) {
                    val currentMidPoint = computeOrderBadgeScreenMidpoint(
                        currentSourcePortBoardPos,
                        currentTargetPortBoardPos,
                        scale,
                        boardOffset
                    )
                    IntOffset(
                        (currentMidPoint.x - spacing.mediumSmall.toPx()).roundToInt(),
                        (currentMidPoint.y - spacing.mediumSmall.toPx()).roundToInt()
                    )
                } else {
                    IntOffset.Zero
                }
            }
            .graphicsLayer {
                // Read portLayoutVersion strictly in draw phase and hide when port coordinates are not yet ready.
                if ((portLayoutVersion?.longValue ?: 0L) < 0L) {
                    alpha = 0f
                    return@graphicsLayer
                }
                val hasCoords = getPortBoardPosition(conn.sourceNodeId, conn.sourcePortId, true) != null &&
                    getPortBoardPosition(conn.targetNodeId, conn.targetPortId, false) != null
                alpha = if (hasCoords) 1f else 0f
            }
            .size(dimensions.iconMedium)
            .background(MaterialTheme.colorScheme.background, CircleShape)
            .border(dimensions.borderUnselected, MaterialTheme.colorScheme.primary, CircleShape)
            .clickable {
                val hasCoords = getPortBoardPosition(conn.sourceNodeId, conn.sourcePortId, true) != null &&
                    getPortBoardPosition(conn.targetNodeId, conn.targetPortId, false) != null
                if (hasCoords) {
                    showMenu = true
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = conn.orderIndex.toString(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onBackground,
            fontWeight = FontWeight.Bold
        )
    }
}
