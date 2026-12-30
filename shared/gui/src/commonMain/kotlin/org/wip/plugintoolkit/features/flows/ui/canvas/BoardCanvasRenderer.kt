package org.wip.plugintoolkit.features.flows.ui.canvas

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LongState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.ui.snapToGrid
import org.wip.plugintoolkit.features.flows.ui.toComposeOffset
import org.wip.plugintoolkit.features.flows.utils.SplineMathUtils
import org.wip.plugintoolkit.features.flows.viewmodel.FlowEditorState
import org.wip.plugintoolkit.features.settings.model.ConnectionCurveStyle
import org.wip.plugintoolkit.features.settings.model.OrthogonalStepMode
import org.wip.plugintoolkit.shared.components.plugin.inputs.parseColorString

private const val DEFAULT_NODE_BORDER_WIDTH_PX = 400f

private data class ConnectionEndpointKey(
    val sourceNodeId: Long,
    val sourcePortId: String,
    val targetNodeId: Long,
    val targetPortId: String
)

/**
 * Reuses a single origin-aligned grid point list across pan, hover, and drag frames,
 * rebuilding only when the grid dimensions or zoom step change.
 */
internal class GridPointsCache {
    private var lastCols: Int = -1
    private var lastRows: Int = -1
    private var lastScaledGridSize: Float = -1f
    private var points: ArrayList<Offset> = ArrayList()

    fun getOriginPoints(cols: Int, rows: Int, scaledGridSize: Float): List<Offset> {
        if (cols == lastCols && rows == lastRows && scaledGridSize == lastScaledGridSize) {
            return points
        }
        val totalPoints = (cols + 1) * (rows + 1)
        val buffer = ArrayList<Offset>(totalPoints)
        for (i in 0..cols) {
            val x = i * scaledGridSize
            for (j in 0..rows) {
                val y = j * scaledGridSize
                buffer.add(Offset(x, y))
            }
        }
        lastCols = cols
        lastRows = rows
        lastScaledGridSize = scaledGridSize
        points = buffer
        return buffer
    }
}

/**
 * Cache key for a connection [Path] computed in scaled-board space (independent of pan offset).
 */
internal data class ConnectionPathCacheKey(
    val boardPoints: List<Offset>,
    val scale: Float,
    val style: ConnectionCurveStyle,
    val roundness: Float,
    val stepMode: OrthogonalStepMode,
    val orthogonalPortLead: Boolean,
    val startHorizontal: Boolean,
    val endHorizontal: Boolean,
    val startFilletLeadIn: Offset?,
    val endTrimDistance: Float,
    val startBorderX: Float?,
    val endBorderX: Float?,
    val useMiddleRoute: Boolean,
    val startPortLead: Boolean,
    val endPortLead: Boolean
)

/**
 * Double-buffered cache for connection [Path] instances that prunes unused entries each draw frame.
 */
internal class ConnectionPathCache<P> {
    private var previous = HashMap<ConnectionPathCacheKey, P>()
    private var current = HashMap<ConnectionPathCacheKey, P>()

    fun beginFrame() {
        current.clear()
    }

    fun getOrCompute(key: ConnectionPathCacheKey, builder: () -> P): P {
        val cached = current[key] ?: previous[key]
        val path = cached ?: builder()
        current[key] = path
        return path
    }

    fun endFrame() {
        val oldPrevious = previous
        previous = current
        current = oldPrevious
        current.clear()
    }
}

@Composable
fun BoardGridAndConnectionsCanvas(
    state: FlowEditorState,
    flow: Flow,
    interactionState: BoardInteractionState,
    isDrawingConnection: Boolean,
    connectionStartNodeId: Long?,
    connectionStartPortId: String?,
    connectionStartIsOutput: Boolean,
    highlightedPortId: String?,
    highlightedNodeId: Long?,
    getPortBoardPosition: (Long, String, Boolean) -> Offset?,
    connectionCurrentPos: Offset = Offset.Zero,
    problematicConnections: Set<Connection> = emptySet(),
    portLayoutVersion: LongState? = null,
    curveStyle: ConnectionCurveStyle = ConnectionCurveStyle.CardinalSpline,
    roundness: Float = 0.5f,
    stepMode: OrthogonalStepMode = state.orthogonalStepMode,
    orthogonalPortLead: Boolean = state.orthogonalPortLead,
    modifier: Modifier = Modifier
) {
    val dimensions = ToolkitTheme.dimensions
    val density = LocalDensity.current
    val gridSize = with(density) { dimensions.gridStep.toPx() }
    val opacity = ToolkitTheme.opacity
    val customColors = ToolkitTheme.colors

    val connectionColor = MaterialTheme.colorScheme.primary
    val errorColor = MaterialTheme.colorScheme.error
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val surfaceColor = MaterialTheme.colorScheme.surface
    val junctionMap = remember(flow.junctions) {
        flow.junctions.associate { it.id to it.position.toComposeOffset() }
    }
    val nodesById = remember(flow.nodes) {
        flow.nodes.associateBy { it.id }
    }

    val hoveredWireTree = remember(interactionState.hoveredConnection, flow.connections) {
        interactionState.hoveredConnection?.let { flow.findConnectedWireTree(it) }
    }
    val nodeHoveredWireTree = remember(interactionState.hoveredNodeId, flow.connections) {
        interactionState.hoveredNodeId?.let { flow.findAllConnectionsForNode(it) }
    }
    val hoveredWireJunctionIds = remember(hoveredWireTree) {
        hoveredWireTree?.let { tree ->
            buildSet {
                tree.forEach { conn ->
                    conn.sourceJunctionId?.let { add(it) }
                    conn.targetJunctionId?.let { add(it) }
                }
            }
        }
    }
    val nodeHoveredWireJunctionIds = remember(nodeHoveredWireTree) {
        nodeHoveredWireTree?.let { tree ->
            buildSet {
                tree.forEach { conn ->
                    conn.sourceJunctionId?.let { add(it) }
                    conn.targetJunctionId?.let { add(it) }
                }
            }
        }
    }

    val connectionAlphas = remember(flow.connections, hoveredWireTree, nodeHoveredWireTree, opacity.disabled) {
        flow.connections.associateWith { connection ->
            val isDimmedByConnectionHover = hoveredWireTree != null && connection !in hoveredWireTree
            val isDimmedByNodeHover = nodeHoveredWireTree != null && connection !in nodeHoveredWireTree
            val isDimmed = isDimmedByConnectionHover || isDimmedByNodeHover
            if (isDimmed) opacity.disabled else 1f
        }
    }
    val invalidConnectionKeys = remember(state.validationErrors) {
        if (state.validationErrors.isEmpty()) {
            emptySet()
        } else {
            state.validationErrors.mapTo(HashSet(state.validationErrors.size)) { error ->
                ConnectionEndpointKey(
                    sourceNodeId = error.sourceNodeId,
                    sourcePortId = error.sourcePortId,
                    targetNodeId = error.targetNodeId,
                    targetPortId = error.targetPortId
                )
            }
        }
    }
    val groupHighlightedNodeIds = remember(flow.groups, state.selectedGroupIds) {
        if (state.selectedGroupIds.isEmpty()) {
            emptySet()
        } else {
            buildSet {
                flow.groups.forEach { group ->
                    if (group.id in state.selectedGroupIds) {
                        addAll(group.nodeIds)
                    }
                }
            }
        }
    }
    val gridPointsCache = remember { GridPointsCache() }
    val connectionPathCache = remember { ConnectionPathCache<Path>() }

    Canvas(modifier = modifier.fillMaxSize().testTag("board_grid")) {
        // Read portLayoutVersion strictly in DrawScope so port layout updates invalidate drawing, not composition.
        if ((portLayoutVersion?.longValue ?: 0L) < 0L) return@Canvas
        val canvasOffset = state.offset.toComposeOffset()
        val scaledGridSize = gridSize * state.scale
        val startX = (state.offset.x % scaledGridSize) - scaledGridSize
        val startY = (state.offset.y % scaledGridSize) - scaledGridSize

        val cols = (size.width / scaledGridSize).toInt() + 2
        val rows = (size.height / scaledGridSize).toInt() + 2

        if (state.scale >= 0.4f && scaledGridSize > 0f) {
            val gridPoints = gridPointsCache.getOriginPoints(cols, rows, scaledGridSize)
            translate(left = startX, top = startY) {
                drawPoints(
                    points = gridPoints,
                    pointMode = PointMode.Points,
                    color = gridColor,
                    strokeWidth = 3f * state.scale,
                    cap = StrokeCap.Round
                )
            }
        }

        // Draw junctions (Unified connection points)
        flow.junctions.forEach { junction ->
            val isJuncDimmedByConn = hoveredWireJunctionIds != null && junction.id !in hoveredWireJunctionIds
            val isJuncDimmedByNode = nodeHoveredWireJunctionIds != null && junction.id !in nodeHoveredWireJunctionIds
            val juncAlpha = if (isJuncDimmedByConn || isJuncDimmedByNode) opacity.disabled else 1f

            val center = (junction.position.toComposeOffset() * state.scale) + canvasOffset
            val isHovered = interactionState.hoveredJunctionId == junction.id
            val juncColor = junction.color
            val baseColor = if (!juncColor.isNullOrBlank()) {
                parseColorString(juncColor)
            } else {
                connectionColor
            }
            val color = if (isHovered) Color(0xFFFF2D55) else baseColor
            val isSelected = interactionState.selectedJunctionId == junction.id || junction.id in state.selectedPointIds

            val isJunctionVisible = !state.hideConnectionPointsUnlessHovered ||
                    isHovered || isSelected ||
                    isDrawingConnection || interactionState.isDrawingStructuredConnection ||
                    (hoveredWireJunctionIds != null && !isJuncDimmedByConn) ||
                    (nodeHoveredWireJunctionIds != null && !isJuncDimmedByNode)

            if (isJunctionVisible) {
                drawCircle(
                    color = color.copy(alpha = juncAlpha),
                    radius = 5.5f * state.scale,
                    center = center
                )
                drawCircle(
                    color = surfaceColor.copy(alpha = juncAlpha),
                    radius = 5.5f * state.scale,
                    center = center,
                    style = Stroke(width = 1.5f * state.scale)
                )

                // Prominent selection highlight ring
                if (isSelected) {
                    drawCircle(
                        color = Color(0xFFFF9800),
                        radius = 9f * state.scale,
                        center = center,
                        style = Stroke(width = 2f * state.scale)
                    )
                }
            }
        }

        // Draw connections, waypoints, and midpoints
        connectionPathCache.beginFrame()
        try {
            flow.connections.forEach { connection ->
                val boardPoints = ConnectionHitTester.getConnectionBoardPoints(
                    connection = connection,
                    getPortBoardPosition = getPortBoardPosition,
                    junctionMap = junctionMap,
                    groups = flow.groups,
                    density = this.density
                )

                if (boardPoints != null && boardPoints.size >= 2) {
                    val isInvalid = invalidConnectionKeys.isNotEmpty() &&
                        ConnectionEndpointKey(
                            sourceNodeId = connection.sourceNodeId,
                            sourcePortId = connection.sourcePortId,
                            targetNodeId = connection.targetNodeId,
                            targetPortId = connection.targetPortId
                        ) in invalidConnectionKeys
                    val hasProblem = problematicConnections.contains(connection)
                    val isSelected = interactionState.selectedConnection == connection
                    val isHovered = interactionState.hoveredConnection == connection
                    val isGroupHighlighted = groupHighlightedNodeIds.isNotEmpty() &&
                        (connection.sourceNodeId in groupHighlightedNodeIds ||
                            connection.targetNodeId in groupHighlightedNodeIds)
                    val connColor = connection.color
                    val baseColor = when {
                        isInvalid -> errorColor
                        hasProblem -> customColors.warning
                        !connColor.isNullOrBlank() -> parseColorString(connColor)
                        else -> connectionColor
                    }
                    val color = when {
                        isSelected -> Color(0xFFFF9800)
                        isHovered && interactionState.hoveredConnectionIsSource == null -> Color(0xFFFF2D55)
                        isGroupHighlighted -> baseColor
                        else -> baseColor
                    }.copy(alpha = connectionAlphas[connection] ?: 1f)

                    val strokeWidth = if (isSelected || isHovered || isGroupHighlighted) {
                        dimensions.strokeWidthMedium.toPx()
                    } else {
                        dimensions.strokeWidthThin.toPx()
                    }
                    val (startIsHorizontal, endIsHorizontal) = ConnectionHitTester.getConnectionOrientations(
                        connection = connection,
                        connections = flow.connections,
                        junctionMap = junctionMap,
                        getPortBoardPosition = getPortBoardPosition,
                        groups = flow.groups,
                        density = this.density,
                        stepMode = stepMode,
                        orthogonalPortLead = orthogonalPortLead,
                        nodes = flow.nodes
                    )

                    val filletParams = ConnectionHitTester.getJunctionFilletParams(
                        connection = connection,
                        connections = flow.connections,
                        junctionMap = junctionMap,
                        getPortBoardPosition = getPortBoardPosition,
                        groups = flow.groups,
                        density = this.density,
                        scale = state.scale,
                        offset = Offset.Zero,
                        tension = roundness,
                        stepMode = stepMode,
                        orthogonalPortLead = orthogonalPortLead,
                        nodes = flow.nodes
                    )
                    val startBorderX = if (connection.sourceJunctionId == null && connection.sourceNodeId != Connection.FLOATING_NODE_ID) {
                        nodesById[connection.sourceNodeId]?.let { it.position.x + DEFAULT_NODE_BORDER_WIDTH_PX }
                    } else {
                        null
                    }
                    val endBorderX = if (connection.targetJunctionId == null && !connection.isFloating && connection.targetNodeId != Connection.FLOATING_NODE_ID) {
                        nodesById[connection.targetNodeId]?.position?.x
                    } else {
                        null
                    }
                    val useMiddleRoute = ConnectionHitTester.usesMiddleRouteForDirectConnection(connection, orthogonalPortLead)
                    val startPortLead = ConnectionHitTester.hasStartPortLead(connection, orthogonalPortLead)
                    val endPortLead = ConnectionHitTester.hasEndPortLead(connection, orthogonalPortLead)
                    val cacheKey = ConnectionPathCacheKey(
                        boardPoints = boardPoints,
                        scale = state.scale,
                        style = curveStyle,
                        roundness = roundness,
                        stepMode = stepMode,
                        orthogonalPortLead = orthogonalPortLead,
                        startHorizontal = startIsHorizontal,
                        endHorizontal = endIsHorizontal,
                        startFilletLeadIn = filletParams.startFilletLeadIn,
                        endTrimDistance = filletParams.endTrimDistance,
                        startBorderX = startBorderX,
                        endBorderX = endBorderX,
                        useMiddleRoute = useMiddleRoute,
                        startPortLead = startPortLead,
                        endPortLead = endPortLead
                    )
                    val path = connectionPathCache.getOrCompute(cacheKey) {
                        val scaledPoints = boardPoints.map { it * state.scale }
                        SplineMathUtils.buildConnectionPath(
                            points = scaledPoints,
                            style = curveStyle,
                            tension = roundness,
                            startHorizontal = startIsHorizontal,
                            endHorizontal = endIsHorizontal,
                            scale = state.scale,
                            canvasOffset = Offset.Zero,
                            stepMode = stepMode,
                            startFilletLeadIn = filletParams.startFilletLeadIn,
                            endTrimDistance = filletParams.endTrimDistance,
                            useMiddleRouteForDirectConnection = useMiddleRoute,
                            startPortLead = startPortLead,
                            endPortLead = endPortLead,
                            startBorderX = startBorderX,
                            endBorderX = endBorderX,
                            boardPoints = boardPoints
                        )
                    }
                    translate(left = canvasOffset.x, top = canvasOffset.y) {
                        drawPath(
                            path = path,
                            color = color,
                            style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                        )
                    }

                    // When holding Ctrl to reattach, indicate which end will detach with a prominent ring cap
                    if (isHovered && interactionState.hoveredConnectionIsSource != null) {
                        val detachBoardPos = if (interactionState.hoveredConnectionIsSource == true) boardPoints.first() else boardPoints.last()
                        val detachEndPos = (detachBoardPos * state.scale) + canvasOffset
                        drawCircle(
                            color = Color(0xFFFF2D55),
                            radius = 9f * state.scale,
                            center = detachEndPos
                        )
                        drawCircle(
                            color = surfaceColor,
                            radius = 5.5f * state.scale,
                            center = detachEndPos
                        )
                    }

                    // If floating connection, draw an open ring cap at the floating target end
                    if (connection.isFloating) {
                        val endPos = (boardPoints.last() * state.scale) + canvasOffset
                        drawCircle(
                            color = surfaceColor,
                            radius = 6f * state.scale,
                            center = endPos
                        )
                        drawCircle(
                            color = color,
                            radius = 6f * state.scale,
                            center = endPos,
                            style = Stroke(width = 2.5f * state.scale)
                        )
                    }

                    // Draw Waypoints (Unified connection points)
                    connection.waypoints.forEachIndexed { index, wp ->
                        val center = (wp.toComposeOffset() * state.scale) + canvasOffset
                        val isWpHovered = interactionState.hoveredWaypoint?.first == connection &&
                                interactionState.hoveredWaypoint?.second == index
                        val isWpDragging = interactionState.draggingWaypoint?.first == connection &&
                                interactionState.draggingWaypoint?.second == index

                        val isWpVisible = !state.hideConnectionPointsUnlessHovered ||
                                isWpHovered || isWpDragging ||
                                isDrawingConnection || interactionState.isDrawingStructuredConnection ||
                                isHovered || isSelected || isGroupHighlighted ||
                                (hoveredWireTree != null && connection in hoveredWireTree) ||
                                (nodeHoveredWireTree != null && connection in nodeHoveredWireTree)

                        if (isWpVisible) {
                            val wpRadius = (if (isWpHovered || isWpDragging) 7.5f else 5.5f) * state.scale
                            val wpColor = if (!connColor.isNullOrBlank()) parseColorString(connColor) else connectionColor
                            drawCircle(
                                color = wpColor,
                                radius = wpRadius,
                                center = center
                            )
                            drawCircle(
                                color = surfaceColor,
                                radius = wpRadius,
                                center = center,
                                style = Stroke(width = 1.5f * state.scale)
                            )
                        }
                    }
                }
            }
        } finally {
            connectionPathCache.endFrame()
        }

        // Draw snapping indicator on wire
        interactionState.snappedWirePoint?.let { snapPt ->
            val center = (snapPt * state.scale) + canvasOffset
            drawCircle(
                color = Color(0xFF00E676).copy(alpha = 0.35f),
                radius = 13f * state.scale,
                center = center
            )
            drawCircle(
                color = Color(0xFF00E676),
                radius = 8.5f * state.scale,
                center = center,
                style = Stroke(width = 2.5f * state.scale)
            )
            drawCircle(
                color = surfaceColor,
                radius = 3.5f * state.scale,
                center = center
            )
        }

        // Draw temporary drag connection line
        if (isDrawingConnection && connectionStartNodeId != null && connectionStartPortId != null) {
            val startBoardPos = getPortBoardPosition(connectionStartNodeId, connectionStartPortId, connectionStartIsOutput)
            if (startBoardPos != null) {
                val fallbackPos = if (connectionCurrentPos != Offset.Zero) {
                    connectionCurrentPos
                } else if (interactionState.lastPointerPosition != Offset.Zero) {
                    (interactionState.lastPointerPosition - canvasOffset) / state.scale
                } else {
                    startBoardPos
                }

                var currentPos = if (highlightedPortId != null && highlightedNodeId != null) {
                    getPortBoardPosition(highlightedNodeId, highlightedPortId, !connectionStartIsOutput) ?: fallbackPos
                } else if (interactionState.hoveredJunctionId != null) {
                    junctionMap[interactionState.hoveredJunctionId] ?: fallbackPos
                } else if (interactionState.snappedWirePoint != null) {
                    interactionState.snappedWirePoint!!
                } else {
                    fallbackPos
                }

                if (interactionState.snappedWirePoint == null) {
                    if (interactionState.isShiftModifierPressed) {
                        currentPos = SplineMathUtils.snapToStraightAngle(startBoardPos, currentPos)
                    } else if (interactionState.isCtrlModifierPressed) {
                        currentPos = currentPos.snapToGrid()
                    }
                }

                val (startPos, endPos) = if (connectionStartIsOutput) {
                    startBoardPos to currentPos
                } else {
                    currentPos to startBoardPos
                }

                val boardPts = listOf(startPos, endPos)
                val pts = listOf((startPos * state.scale) + canvasOffset, (endPos * state.scale) + canvasOffset)
                val isTargetNodePort = highlightedPortId != null && highlightedNodeId != null
                val leadStart = if (connectionStartIsOutput) orthogonalPortLead else (isTargetNodePort && orthogonalPortLead)
                val leadEnd = if (!connectionStartIsOutput) orthogonalPortLead else (isTargetNodePort && orthogonalPortLead)

                val previewSourceNodeId = if (connectionStartIsOutput) connectionStartNodeId else (if (isTargetNodePort) highlightedNodeId else null)
                val previewTargetNodeId = if (!connectionStartIsOutput) connectionStartNodeId else (if (isTargetNodePort) highlightedNodeId else null)
                val previewStartBorderX = previewSourceNodeId?.let { id -> nodesById[id] }?.let { it.position.x + DEFAULT_NODE_BORDER_WIDTH_PX }
                val previewEndBorderX = previewTargetNodeId?.let { id -> nodesById[id] }?.position?.x

                val path = SplineMathUtils.buildConnectionPath(
                    pts,
                    curveStyle,
                    roundness,
                    scale = state.scale,
                    canvasOffset = canvasOffset,
                    stepMode = stepMode,
                    useMiddleRouteForDirectConnection = !orthogonalPortLead,
                    startPortLead = leadStart,
                    endPortLead = leadEnd,
                    startBorderX = previewStartBorderX,
                    endBorderX = previewEndBorderX,
                    boardPoints = boardPts
                )
                drawPath(
                    path = path,
                    color = connectionColor.copy(alpha = opacity.disabled),
                    style = Stroke(width = dimensions.strokeWidthThick.toPx(), cap = StrokeCap.Round)
                )
            }
        }

        // Draw structured connection drawing preview (point-by-point creation)
        if (interactionState.isDrawingStructuredConnection) {
            val startBoardPos = when {
                interactionState.structuredConnectionSourceJunctionId != null ->
                    junctionMap[interactionState.structuredConnectionSourceJunctionId]
                interactionState.structuredConnectionStartNodeId != null && interactionState.structuredConnectionStartPortId != null ->
                    getPortBoardPosition(
                        interactionState.structuredConnectionStartNodeId!!,
                        interactionState.structuredConnectionStartPortId!!,
                        interactionState.structuredConnectionStartIsOutput
                    )
                else -> null
            }
            if (startBoardPos != null) {
                val allBoardPts = mutableListOf<Offset>()
                allBoardPts.add(startBoardPos)
                allBoardPts.addAll(interactionState.structuredConnectionPoints)

                val fallbackStructured = if (interactionState.structuredConnectionLivePos != Offset.Zero) {
                    interactionState.structuredConnectionLivePos
                } else {
                    allBoardPts.lastOrNull() ?: startBoardPos
                }

                var liveBoardPos = if (highlightedPortId != null && highlightedNodeId != null) {
                    getPortBoardPosition(highlightedNodeId, highlightedPortId, !interactionState.structuredConnectionStartIsOutput)
                        ?: fallbackStructured
                } else if (interactionState.hoveredJunctionId != null) {
                    junctionMap[interactionState.hoveredJunctionId] ?: fallbackStructured
                } else if (interactionState.snappedWirePoint != null) {
                    interactionState.snappedWirePoint!!
                } else {
                    fallbackStructured
                }

                val lastCommitted = allBoardPts.last()
                if (interactionState.snappedWirePoint == null) {
                    if (interactionState.isShiftModifierPressed) {
                        liveBoardPos = SplineMathUtils.snapToStraightAngle(lastCommitted, liveBoardPos)
                    } else if (interactionState.isCtrlModifierPressed) {
                        liveBoardPos = liveBoardPos.snapToGrid()
                    }
                }
                allBoardPts.add(liveBoardPos)

                val previewScreenPts = allBoardPts.map { (it * state.scale) + canvasOffset }
                val previewLeadIn = if (interactionState.structuredConnectionSourceJunctionId != null) {
                    val dummyConn = Connection(
                        sourceNodeId = -1L,
                        sourcePortId = "",
                        targetNodeId = -1L,
                        targetPortId = "",
                        sourceJunctionId = interactionState.structuredConnectionSourceJunctionId
                    )
                    ConnectionHitTester.getJunctionFilletParams(
                        connection = dummyConn,
                        connections = flow.connections,
                        junctionMap = junctionMap,
                        getPortBoardPosition = getPortBoardPosition,
                        groups = flow.groups,
                        density = this.density,
                        scale = state.scale,
                        offset = canvasOffset,
                        tension = roundness,
                        stepMode = stepMode,
                        orthogonalPortLead = orthogonalPortLead,
                        nodes = flow.nodes
                    ).startFilletLeadIn
                } else null

                val isStartNodePort = interactionState.structuredConnectionStartNodeId != null && interactionState.structuredConnectionSourceJunctionId == null
                val isEndNodePort = highlightedNodeId != null && highlightedPortId != null
                val previewStartBorderX = if (isStartNodePort) nodesById[interactionState.structuredConnectionStartNodeId]?.let { it.position.x + DEFAULT_NODE_BORDER_WIDTH_PX } else null
                val previewEndBorderX = if (isEndNodePort) nodesById[highlightedNodeId]?.position?.x else null

                val previewPath = SplineMathUtils.buildConnectionPath(
                    previewScreenPts,
                    curveStyle,
                    roundness,
                    scale = state.scale,
                    canvasOffset = canvasOffset,
                    stepMode = stepMode,
                    startFilletLeadIn = previewLeadIn,
                    useMiddleRouteForDirectConnection = !orthogonalPortLead,
                    startPortLead = isStartNodePort && orthogonalPortLead,
                    endPortLead = isEndNodePort && orthogonalPortLead,
                    startBorderX = previewStartBorderX,
                    endBorderX = previewEndBorderX,
                    boardPoints = allBoardPts
                )
                drawPath(
                    path = previewPath,
                    color = connectionColor.copy(alpha = 0.9f),
                    style = Stroke(width = dimensions.strokeWidthThick.toPx(), cap = StrokeCap.Round)
                )

                // Draw dots at committed intermediate points
                interactionState.structuredConnectionPoints.forEach { pt ->
                    val scrPt = (pt * state.scale) + canvasOffset
                    drawCircle(
                        color = connectionColor,
                        radius = 5.5f * state.scale,
                        center = scrPt
                    )
                    drawCircle(
                        color = surfaceColor,
                        radius = 5.5f * state.scale,
                        center = scrPt,
                        style = Stroke(width = 1.5f * state.scale)
                    )
                }
            }
        }
    }
}

@Composable
fun SelectionBoxCanvas(
    interactionState: BoardInteractionState,
    scale: Float = 1f,
    offset: Offset = Offset.Zero,
    modifier: Modifier = Modifier
) {
    val boardStart = interactionState.selectionStart
    val boardEnd = interactionState.selectionEnd
    if (boardStart != null && boardEnd != null) {
        val start = (boardStart * scale) + offset
        val end = (boardEnd * scale) + offset
        val dimensions = ToolkitTheme.dimensions
        val opacity = ToolkitTheme.opacity
        val connectionColor = MaterialTheme.colorScheme.primary
    val errorColor = MaterialTheme.colorScheme.error

        Canvas(modifier = modifier.fillMaxSize().testTag("selection_box")) {
            val rectLeft = minOf(start.x, end.x)
            val rectRight = maxOf(start.x, end.x)
            val rectTop = minOf(start.y, end.y)
            val rectBottom = maxOf(start.y, end.y)

            drawRect(
                color = connectionColor.copy(alpha = opacity.buttonBackground),
                topLeft = Offset(rectLeft, rectTop),
                size = Size(rectRight - rectLeft, rectBottom - rectTop)
            )
            drawRect(
                color = connectionColor,
                topLeft = Offset(rectLeft, rectTop),
                size = Size(rectRight - rectLeft, rectBottom - rectTop),
                style = Stroke(width = dimensions.progressIndicatorStroke.toPx())
            )
        }
    }
}
