package org.wip.plugintoolkit.features.flows.logic

import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.ConnectionPoint
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.flows.model.Offset
import org.wip.plugintoolkit.features.flows.model.OutputPort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlowTopologyUtilsTest {

    private fun sysNode(id: Long, action: String, title: String = action): Node.SystemNode =
        Node.SystemNode(
            id = id,
            position = Offset.Zero,
            title = title,
            systemAction = action,
            inputs = emptyList(),
            outputs = listOf(OutputPort("output", "output", DataType.Primitive(PrimitiveType.ANY)))
        )

    @Test
    fun testResolveLoopTopologyThroughChainedJunctionsSeparatesBodyAndPostLoop() {
        val forNode = sysNode(1L, "for", "For")
        val body1 = sysNode(2L, "log", "Body 1")
        val body2 = sysNode(3L, "log", "Body 2")
        val post1 = sysNode(4L, "log", "Post 1")
        val post2 = sysNode(5L, "log", "Post 2")

        val j1 = ConnectionPoint(100L, Offset.Zero)
        val j2 = ConnectionPoint(101L, Offset.Zero)
        val j3 = ConnectionPoint(102L, Offset.Zero)
        val j4 = ConnectionPoint(103L, Offset.Zero)

        val flow = Flow(
            name = "JunctionLoopTopology",
            nodes = listOf(forNode, body1, body2, post1, post2),
            junctions = listOf(j1, j2, j3, j4),
            connections = listOf(
                // For.item -> j1 -> j2 -> body1 -> body2
                Connection(1L, "item", -1L, "", targetJunctionId = 100L),
                Connection(-1L, "", -1L, "", sourceJunctionId = 100L, targetJunctionId = 101L),
                Connection(-1L, "", 2L, "message", sourceJunctionId = 101L),
                Connection(2L, "output", -1L, "", targetJunctionId = 102L),
                Connection(-1L, "", 3L, "message", sourceJunctionId = 102L),
                // For.output_data -> j4 -> post1 -> post2, and body2 -> post1 (must stay post-loop)
                Connection(1L, "output_data", -1L, "", targetJunctionId = 103L),
                Connection(-1L, "", 4L, "message", sourceJunctionId = 103L),
                Connection(4L, "output", 5L, "message"),
                Connection(3L, "output", 4L, "data")
            )
        )

        val topology = FlowTopologyUtils.resolveLoopTopology(flow, 1L)
        assertEquals(1L, topology.loopNodeId)
        assertEquals(setOf(2L, 3L), topology.loopBodyNodeIds)
        assertEquals(setOf(4L, 5L), topology.postLoopNodeIds)
        assertEquals(1, topology.loopStartConnections.size)
        assertEquals(2L, topology.loopStartConnections.first().targetNodeId)
        assertEquals(1, topology.internalLoopConnections.size)
        assertEquals(2L, topology.internalLoopConnections.first().sourceNodeId)
        assertEquals(3L, topology.internalLoopConnections.first().targetNodeId)
        assertEquals(1, topology.postLoopConnections.size)
        assertEquals(4L, topology.postLoopConnections.first().targetNodeId)

        assertEquals(1L, FlowTopologyUtils.findOutermostOwningLoopHeader(flow, 2L))
        assertEquals(1L, FlowTopologyUtils.findOutermostOwningLoopHeader(flow, 3L))
        assertNull(FlowTopologyUtils.findOutermostOwningLoopHeader(flow, 4L))
        assertNull(FlowTopologyUtils.findOutermostOwningLoopHeader(flow, 5L))
        assertNull(FlowTopologyUtils.findOutermostOwningLoopHeader(flow, 1L))
    }

    @Test
    fun testWhileLoopAndNestedLoopOutermostHeaderResolution() {
        val outerWhile = sysNode(10L, "while", "Outer While")
        val innerFor = sysNode(20L, "for", "Inner For")
        val innerBody = sysNode(30L, "log", "Inner Body")
        val outerPost = sysNode(40L, "log", "Outer Post")

        val flow = Flow(
            name = "NestedLoops",
            nodes = listOf(outerWhile, innerFor, innerBody, outerPost),
            connections = listOf(
                Connection(10L, "iteration", 20L, "input_data"),
                Connection(20L, "item", 30L, "message"),
                Connection(10L, "output_data", 40L, "message")
            )
        )

        assertTrue(FlowTopologyUtils.isLoopNode(outerWhile))
        assertTrue(FlowTopologyUtils.isLoopNode(innerFor))
        assertFalse(FlowTopologyUtils.isLoopNode(innerBody))

        val outerTopology = FlowTopologyUtils.resolveLoopTopology(flow, 10L)
        assertEquals(setOf(20L, 30L), outerTopology.loopBodyNodeIds)
        assertEquals(setOf(40L), outerTopology.postLoopNodeIds)

        val innerTopology = FlowTopologyUtils.resolveLoopTopology(flow, 20L)
        assertEquals(setOf(30L), innerTopology.loopBodyNodeIds)
        assertEquals(emptySet(), innerTopology.postLoopNodeIds)

        // Inner body and inner loop header both promote to outermost loop header (10L).
        assertEquals(10L, FlowTopologyUtils.findOutermostOwningLoopHeader(flow, 30L))
        assertEquals(10L, FlowTopologyUtils.findOutermostOwningLoopHeader(flow, 20L))
        assertNull(FlowTopologyUtils.findOutermostOwningLoopHeader(flow, 40L))
    }

    @Test
    fun testUnknownOrNonLoopNodeReturnsEmptyTopology() {
        val logNode = sysNode(1L, "log")
        val downstream = sysNode(2L, "log")
        val flow = Flow(
            name = "NonLoop",
            nodes = listOf(logNode, downstream),
            connections = listOf(Connection(1L, "output", 2L, "message"))
        )
        val missing = FlowTopologyUtils.resolveLoopTopology(flow, 999L)
        assertEquals(emptySet(), missing.loopBodyNodeIds)
        assertEquals(emptySet(), missing.postLoopNodeIds)

        val nonLoop = FlowTopologyUtils.resolveLoopTopology(flow, 1L)
        assertEquals(emptySet(), nonLoop.loopBodyNodeIds)
        assertEquals(emptySet(), nonLoop.postLoopNodeIds)
        assertEquals(emptyMap(), FlowTopologyUtils.resolveAllLoopTopologies(flow))
    }
}
