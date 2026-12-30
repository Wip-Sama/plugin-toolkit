package org.wip.plugintoolkit.features.flows.ui.canvas

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import kotlin.math.abs

/**
 * Minimum coordinate delta (in board pixels or root pixels when board bounds are unavailable)
 * required before a port layout change invalidates draw-phase connection rendering.
 */
internal const val PORT_LAYOUT_CHANGE_EPSILON_PX: Float = 0.5f

/**
 * Comparable snapshot of a port's bounds together with the coordinate space in which they were measured.
 */
internal data class PortBoundsSnapshot(
    val bounds: Rect,
    val isBoardSpace: Boolean
)

/**
 * Returns `true` when [current] differs from [previous] by coordinate space or by more than [epsilon]
 * on any bounding-box edge.
 */
internal fun hasPortBoundsChanged(
    previous: PortBoundsSnapshot?,
    current: PortBoundsSnapshot,
    epsilon: Float = PORT_LAYOUT_CHANGE_EPSILON_PX
): Boolean {
    if (previous == null || previous.isBoardSpace != current.isBoardSpace) return true
    return abs(previous.bounds.left - current.bounds.left) > epsilon ||
        abs(previous.bounds.top - current.bounds.top) > epsilon ||
        abs(previous.bounds.right - current.bounds.right) > epsilon ||
        abs(previous.bounds.bottom - current.bounds.bottom) > epsilon
}

/**
 * Non-snapshot tracker for port [LayoutCoordinates] that gates draw-phase invalidations behind
 * an epsilon comparison so unchanged `onGloballyPositioned` callbacks stop causing recomposition storms.
 */
internal class PortLayoutTracker(
    private val epsilon: Float = PORT_LAYOUT_CHANGE_EPSILON_PX
) {
    private val layouts = HashMap<Triple<Long, String, Boolean>, LayoutCoordinates>()
    private val bounds = HashMap<Triple<Long, String, Boolean>, PortBoundsSnapshot>()

    fun getCoordinates(nodeId: Long, portId: String, isOutput: Boolean): LayoutCoordinates? =
        layouts[Triple(nodeId, portId, isOutput)]

    /**
     * Records [coords] for [key] and returns `true` only when the port's bounds changed beyond [epsilon]
     * or when the previous entry was missing/detached.
     */
    fun updatePort(
        key: Triple<Long, String, Boolean>,
        coords: LayoutCoordinates,
        boardCoords: LayoutCoordinates?,
        scale: Float,
        offset: Offset
    ): Boolean {
        if (!coords.isAttached) return false

        val snapshot = if (boardCoords != null && boardCoords.isAttached && scale > 0f) {
            val box = boardCoords.localBoundingBoxOf(coords, false)
            PortBoundsSnapshot(
                bounds = Rect(
                    left = (box.left - offset.x) / scale,
                    top = (box.top - offset.y) / scale,
                    right = (box.right - offset.x) / scale,
                    bottom = (box.bottom - offset.y) / scale
                ),
                isBoardSpace = true
            )
        } else {
            PortBoundsSnapshot(
                bounds = coords.boundsInRoot(),
                isBoardSpace = false
            )
        }

        val prevCoords = layouts[key]
        val prevSnapshot = bounds[key]
        val changed = prevCoords == null ||
            !prevCoords.isAttached ||
            hasPortBoundsChanged(prevSnapshot, snapshot, epsilon)

        // Always refresh the plain coordinates reference without triggering snapshot invalidation.
        layouts[key] = coords
        if (changed) {
            bounds[key] = snapshot
        }
        return changed
    }

    /**
     * Pure-geometry overload for unit testing epsilon gating without Compose [LayoutCoordinates].
     */
    internal fun updateBoundsOnly(
        key: Triple<Long, String, Boolean>,
        snapshot: PortBoundsSnapshot
    ): Boolean {
        val prevSnapshot = bounds[key]
        val changed = hasPortBoundsChanged(prevSnapshot, snapshot, epsilon)
        if (changed) {
            bounds[key] = snapshot
        }
        return changed
    }

    /**
     * Removes [key] from both maps and returns `true` only if an entry existed.
     */
    fun removePort(key: Triple<Long, String, Boolean>): Boolean {
        val removedLayout = layouts.remove(key) != null
        val removedBounds = bounds.remove(key) != null
        return removedLayout || removedBounds
    }

    /**
     * Removes all port entries belonging to [nodeId] and returns `true` only if at least one entry existed.
     */
    fun removeNodePorts(nodeId: Long): Boolean {
        var removed = false
        val layoutIterator = layouts.keys.iterator()
        while (layoutIterator.hasNext()) {
            if (layoutIterator.next().first == nodeId) {
                layoutIterator.remove()
                removed = true
            }
        }
        val boundsIterator = bounds.keys.iterator()
        while (boundsIterator.hasNext()) {
            if (boundsIterator.next().first == nodeId) {
                boundsIterator.remove()
                removed = true
            }
        }
        return removed
    }

    /**
     * Removes all port entries belonging to any node in [nodeIds] and returns `true` only if at least one entry existed.
     */
    fun removeNodePorts(nodeIds: Set<Long>): Boolean {
        if (nodeIds.isEmpty()) return false
        var removed = false
        val layoutIterator = layouts.keys.iterator()
        while (layoutIterator.hasNext()) {
            if (layoutIterator.next().first in nodeIds) {
                layoutIterator.remove()
                removed = true
            }
        }
        val boundsIterator = bounds.keys.iterator()
        while (boundsIterator.hasNext()) {
            if (boundsIterator.next().first in nodeIds) {
                boundsIterator.remove()
                removed = true
            }
        }
        return removed
    }
}
