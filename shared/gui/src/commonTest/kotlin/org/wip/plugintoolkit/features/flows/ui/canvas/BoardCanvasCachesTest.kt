package org.wip.plugintoolkit.features.flows.ui.canvas

import androidx.compose.ui.geometry.Offset
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.FlowGroup
import org.wip.plugintoolkit.features.flows.model.FlowJunction
import org.wip.plugintoolkit.features.flows.model.FlowLabel
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset as ModelOffset
import org.wip.plugintoolkit.features.flows.ui.collectDistinctFlowColors
import org.wip.plugintoolkit.features.flows.ui.computeGroupConnectionFlags
import org.wip.plugintoolkit.features.flows.ui.computeOrderBadgeScreenMidpoint
import org.wip.plugintoolkit.features.flows.utils.BoardMathUtils
import org.wip.plugintoolkit.features.settings.model.ConnectionCurveStyle
import org.wip.plugintoolkit.features.settings.model.OrthogonalStepMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class BoardCanvasCachesTest {

    @Test
    fun gridPointsCacheReusesListForUnchangedGeometryAndRebuildsOnChange() {
        val cache = GridPointsCache()
        val first = cache.getOriginPoints(cols = 4, rows = 3, scaledGridSize = 50f)
        val second = cache.getOriginPoints(cols = 4, rows = 3, scaledGridSize = 50f)
        assertSame(first, second)
        assertEquals(20, first.size)
        assertEquals(Offset.Zero, first.first())
        assertEquals(Offset(200f, 150f), first.last())

        val zoomed = cache.getOriginPoints(cols = 4, rows = 3, scaledGridSize = 75f)
        assertNotSame(first, zoomed)
        assertEquals(Offset(300f, 225f), zoomed.last())

        val resized = cache.getOriginPoints(cols = 5, rows = 3, scaledGridSize = 75f)
        assertNotSame(zoomed, resized)
        assertEquals(24, resized.size)
    }

    @Test
    fun connectionPathCacheReusesPathAcrossFramesAndEvictsUnusedEntries() {
        val cache = ConnectionPathCache<Any>()
        val baseKey = ConnectionPathCacheKey(
            boardPoints = listOf(Offset(0f, 0f), Offset(100f, 50f)),
            scale = 1f,
            style = ConnectionCurveStyle.CardinalSpline,
            roundness = 0.5f,
            stepMode = OrthogonalStepMode.Auto,
            orthogonalPortLead = false,
            startHorizontal = true,
            endHorizontal = true,
            startFilletLeadIn = null,
            endTrimDistance = 0f,
            startBorderX = null,
            endBorderX = null,
            useMiddleRoute = true,
            startPortLead = false,
            endPortLead = false
        )
        val otherKey = baseKey.copy(scale = 2f)

        var buildCount = 0
        cache.beginFrame()
        val path1 = cache.getOrCompute(baseKey) { buildCount++; Any() }
        cache.endFrame()
        assertEquals(1, buildCount)

        // Same key next frame is reused.
        cache.beginFrame()
        val path2 = cache.getOrCompute(baseKey) { buildCount++; Any() }
        cache.endFrame()
        assertSame(path1, path2)
        assertEquals(1, buildCount)

        // Frame using only otherKey evicts baseKey.
        cache.beginFrame()
        val otherPath = cache.getOrCompute(otherKey) { buildCount++; Any() }
        cache.endFrame()
        assertNotSame(path1, otherPath)
        assertEquals(2, buildCount)

        // Re-requesting baseKey after eviction recomputes it.
        cache.beginFrame()
        val path3 = cache.getOrCompute(baseKey) { buildCount++; Any() }
        cache.endFrame()
        assertNotSame(path1, path3)
        assertEquals(3, buildCount)
    }

    @Test
    fun computeGroupConnectionFlagsDistinguishesInternalAndExternalEdges() {
        val g1 = FlowGroup(id = 10L, title = "G1", position = ModelOffset.Zero, size = ModelOffset(100f, 100f), nodeIds = listOf(1L, 2L))
        val g2 = FlowGroup(id = 20L, title = "G2", position = ModelOffset.Zero, size = ModelOffset(100f, 100f), nodeIds = listOf(3L))
        val g3 = FlowGroup(id = 30L, title = "G3", position = ModelOffset.Zero, size = ModelOffset(100f, 100f), nodeIds = listOf(2L, 4L))
        val connections = listOf(
            Connection(1L, "o", 2L, "i"), // internal to G1, incoming to G3
            Connection(2L, "o", 3L, "i"), // outgoing from G1 & G3, incoming to G2
            Connection(5L, "o", 6L, "i")  // unrelated
        )

        val flags = computeGroupConnectionFlags(listOf(g1, g2, g3), connections)
        assertEquals(setOf(20L, 30L), flags.groupsWithIncoming)
        assertEquals(setOf(10L, 30L), flags.groupsWithOutgoing)
    }

    @Test
    fun collectDistinctFlowColorsDeduplicatesAndSkipsBlanks() {
        val flow = Flow(
            name = "Colors",
            nodes = listOf(
                Node.SystemNode(1L, ModelOffset.Zero, "A", "log", emptyList(), emptyList(), color = "#FF0000"),
                Node.SystemNode(2L, ModelOffset.Zero, "B", "log", emptyList(), emptyList(), color = "  ")
            ),
            connections = listOf(
                Connection(1L, "o", 2L, "i", color = "#00FF00"),
                Connection(1L, "o2", 2L, "i2", color = "#FF0000")
            ),
            junctions = listOf(FlowJunction(10L, ModelOffset.Zero, color = "#0000FF")),
            groups = listOf(FlowGroup(20L, "G", ModelOffset.Zero, ModelOffset(10f, 10f), color = "#00FF00")),
            labels = listOf(FlowLabel(30L, "L", ModelOffset.Zero, color = "#FFFF00"))
        )

        assertEquals(listOf("#FF0000", "#00FF00", "#0000FF", "#FFFF00"), collectDistinctFlowColors(flow))
    }

    @Test
    fun computeOrderBadgeScreenMidpointAppliesScaleAndOffsetExactlyOnce() {
        val src = Offset(100f, 200f)
        val tgt = Offset(300f, 400f)
        val scale = 2f
        val offset = Offset(50f, -25f)

        val expected = BoardMathUtils.getBezierMidpoint(
            start = (src * scale) + offset,
            end = (tgt * scale) + offset
        )
        val actual = computeOrderBadgeScreenMidpoint(src, tgt, scale, offset)

        assertEquals(expected.x, actual.x, absoluteTolerance = 0.001f)
        assertEquals(expected.y, actual.y, absoluteTolerance = 0.001f)
        assertTrue(actual.x != (expected.x * scale) + offset.x)
    }
}
