package org.wip.plugintoolkit.features.flows.ui.canvas

import androidx.compose.ui.geometry.Rect
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PortLayoutTrackerTest {

    @Test
    fun firstUpdateReturnsTrueAndSubEpsilonChangeReturnsFalse() {
        val tracker = PortLayoutTracker(epsilon = 0.5f)
        val key = Triple(1L, "in_a", false)
        val initial = PortBoundsSnapshot(Rect(10f, 20f, 30f, 40f), isBoardSpace = true)

        assertTrue(tracker.updateBoundsOnly(key, initial))
        assertFalse(tracker.updateBoundsOnly(key, PortBoundsSnapshot(Rect(10.4f, 20.5f, 29.6f, 40.0f), isBoardSpace = true)))
    }

    @Test
    fun supraEpsilonChangeReturnsTrue() {
        val tracker = PortLayoutTracker(epsilon = 0.5f)
        val key = Triple(1L, "out_a", true)
        val initial = PortBoundsSnapshot(Rect(10f, 20f, 30f, 40f), isBoardSpace = true)

        assertTrue(tracker.updateBoundsOnly(key, initial))
        assertTrue(tracker.updateBoundsOnly(key, PortBoundsSnapshot(Rect(10.6f, 20f, 30f, 40f), isBoardSpace = true)))
        assertFalse(tracker.updateBoundsOnly(key, PortBoundsSnapshot(Rect(10.9f, 20.2f, 30.1f, 40.1f), isBoardSpace = true)))
    }

    @Test
    fun coordinateSpaceTransitionReturnsTrueEvenWithSameNumericRect() {
        val tracker = PortLayoutTracker(epsilon = 0.5f)
        val key = Triple(2L, "in_b", false)
        val rect = Rect(10f, 20f, 30f, 40f)

        assertTrue(tracker.updateBoundsOnly(key, PortBoundsSnapshot(rect, isBoardSpace = false)))
        assertTrue(tracker.updateBoundsOnly(key, PortBoundsSnapshot(rect, isBoardSpace = true)))
        assertFalse(tracker.updateBoundsOnly(key, PortBoundsSnapshot(rect, isBoardSpace = true)))
    }

    @Test
    fun removePortAndRemoveNodePortsReturnTrueOnlyWhenEntriesExisted() {
        val tracker = PortLayoutTracker()
        val key1 = Triple(1L, "in_a", false)
        val key2 = Triple(1L, "out_a", true)
        val key3 = Triple(2L, "in_b", false)

        assertFalse(tracker.removePort(key1))
        assertFalse(tracker.removeNodePorts(1L))
        assertFalse(tracker.removeNodePorts(setOf(1L, 2L)))

        tracker.updateBoundsOnly(key1, PortBoundsSnapshot(Rect(0f, 0f, 10f, 10f), isBoardSpace = true))
        tracker.updateBoundsOnly(key2, PortBoundsSnapshot(Rect(10f, 0f, 20f, 10f), isBoardSpace = true))
        tracker.updateBoundsOnly(key3, PortBoundsSnapshot(Rect(20f, 0f, 30f, 10f), isBoardSpace = true))

        assertTrue(tracker.removePort(key1))
        assertFalse(tracker.removePort(key1))

        assertTrue(tracker.removeNodePorts(1L))
        assertFalse(tracker.removeNodePorts(1L))

        assertTrue(tracker.removeNodePorts(setOf(2L, 99L)))
        assertFalse(tracker.removeNodePorts(setOf(2L, 99L)))
    }
}
