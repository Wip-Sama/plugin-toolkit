package org.wip.plugintoolkit.features.flows.logic

import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node

/**
 * Resolved loop topology for a `for` or `while` system node, computed strictly over
 * [Flow.getEffectiveConnections] (with intermediate junctions collapsed).
 */
data class LoopTopology(
    val loopNodeId: Long,
    val loopBodyNodeIds: Set<Long> = emptySet(),
    val postLoopNodeIds: Set<Long> = emptySet(),
    val loopStartConnections: List<Connection> = emptyList(),
    val internalLoopConnections: List<Connection> = emptyList(),
    val postLoopConnections: List<Connection> = emptyList()
)

/**
 * Shared flow graph topology utilities operating strictly on effective (junction-collapsed)
 * connections so runtime loop executors and graph invalidation engines agree on loop boundaries.
 */
object FlowTopologyUtils {
    const val POST_LOOP_PORT_ID: String = "output_data"
    private val FOR_LOOP_START_PORTS: Set<String> = setOf("item", "index")
    private val WHILE_LOOP_START_PORTS: Set<String> = setOf("item", "iteration")
    private val LOOP_SYSTEM_ACTIONS: Set<String> = setOf("for", "while")

    /**
     * Returns `true` when [node] is a `for` or `while` loop header system node.
     */
    fun isLoopNode(node: Node): Boolean =
        node is Node.SystemNode && node.systemAction.lowercase() in LOOP_SYSTEM_ACTIONS

    /**
     * Resolves the inline loop body and post-loop subgraph of [loopNodeId] using
     * [Flow.getEffectiveConnections], properly collapsing any intermediate [FlowJunction] hops.
     *
     * Nodes reachable from the `output_data` port are classified as [LoopTopology.postLoopNodeIds].
     * Nodes reachable from loop iteration ports (`item`, `index`, `iteration`, or any non-`output_data`
     * port when none of those are wired) that are not in [LoopTopology.postLoopNodeIds] are classified
     * as [LoopTopology.loopBodyNodeIds].
     */
    fun resolveLoopTopology(
        flow: Flow,
        loopNodeId: Long,
        effectiveConnections: List<Connection> = flow.getEffectiveConnections()
    ): LoopTopology {
        val nodesById = flow.nodes.associateBy { it.id }
        val loopNode = nodesById[loopNodeId] ?: return LoopTopology(loopNodeId = loopNodeId)
        if (!isLoopNode(loopNode)) {
            return LoopTopology(loopNodeId = loopNodeId)
        }

        val outgoingBySource = effectiveConnections.groupBy { it.sourceNodeId }
        val directConnections = outgoingBySource[loopNodeId]
            .orEmpty()
            .filter { it.targetNodeId in nodesById && it.targetNodeId != loopNodeId }

        val preferredStartPorts = when ((loopNode as? Node.SystemNode)?.systemAction?.lowercase()) {
            "while" -> WHILE_LOOP_START_PORTS
            else -> FOR_LOOP_START_PORTS
        }
        val rawLoopStartConnections = directConnections
            .filter { it.sourcePortId in preferredStartPorts }
            .ifEmpty { directConnections.filter { it.sourcePortId != POST_LOOP_PORT_ID } }
        val postLoopConnections = directConnections.filter { it.sourcePortId == POST_LOOP_PORT_ID }

        val postLoopNodeIds = linkedSetOf<Long>()
        val postQueue = ArrayDeque<Long>()
        for (conn in postLoopConnections) {
            if (conn.targetNodeId != loopNodeId && postLoopNodeIds.add(conn.targetNodeId)) {
                postQueue.addLast(conn.targetNodeId)
            }
        }
        while (postQueue.isNotEmpty()) {
            val current = postQueue.removeFirst()
            for (conn in outgoingBySource[current].orEmpty()) {
                val targetId = conn.targetNodeId
                if (targetId in nodesById && targetId != loopNodeId && postLoopNodeIds.add(targetId)) {
                    postQueue.addLast(targetId)
                }
            }
        }

        val loopBodyNodeIds = linkedSetOf<Long>()
        val bodyQueue = ArrayDeque<Long>()
        for (conn in rawLoopStartConnections) {
            val targetId = conn.targetNodeId
            if (targetId != loopNodeId && targetId !in postLoopNodeIds && loopBodyNodeIds.add(targetId)) {
                bodyQueue.addLast(targetId)
            }
        }
        while (bodyQueue.isNotEmpty()) {
            val current = bodyQueue.removeFirst()
            for (conn in outgoingBySource[current].orEmpty()) {
                val targetId = conn.targetNodeId
                if (targetId in nodesById &&
                    targetId != loopNodeId &&
                    targetId !in postLoopNodeIds &&
                    loopBodyNodeIds.add(targetId)
                ) {
                    bodyQueue.addLast(targetId)
                }
            }
        }

        val loopStartConnections = rawLoopStartConnections.filter { it.targetNodeId in loopBodyNodeIds }
        val internalLoopConnections = effectiveConnections.filter {
            it.sourceNodeId in loopBodyNodeIds && it.targetNodeId in loopBodyNodeIds
        }

        return LoopTopology(
            loopNodeId = loopNodeId,
            loopBodyNodeIds = loopBodyNodeIds,
            postLoopNodeIds = postLoopNodeIds,
            loopStartConnections = loopStartConnections,
            internalLoopConnections = internalLoopConnections,
            postLoopConnections = postLoopConnections
        )
    }

    /**
     * Resolves [LoopTopology] for every `for` and `while` system node present in [flow].
     */
    fun resolveAllLoopTopologies(
        flow: Flow,
        effectiveConnections: List<Connection> = flow.getEffectiveConnections()
    ): Map<Long, LoopTopology> {
        val result = linkedMapOf<Long, LoopTopology>()
        for (node in flow.nodes) {
            if (isLoopNode(node)) {
                result[node.id] = resolveLoopTopology(flow, node.id, effectiveConnections)
            }
        }
        return result
    }

    /**
     * If [nodeId] lies inside one or more inline `for`/`while` loop bodies, returns the ID of the
     * outermost owning loop header node; otherwise returns `null`.
     */
    fun findOutermostOwningLoopHeader(
        flow: Flow,
        nodeId: Long,
        effectiveConnections: List<Connection> = flow.getEffectiveConnections()
    ): Long? {
        val loopTopologies = resolveAllLoopTopologies(flow, effectiveConnections)
        if (loopTopologies.isEmpty()) return null

        var current = nodeId
        var outermost: Long? = null
        val visited = mutableSetOf(nodeId)
        while (true) {
            val owners = loopTopologies.values
                .filter { current in it.loopBodyNodeIds && it.loopNodeId !in visited }
                .sortedBy { it.loopNodeId }
            val nextOwner = owners.firstOrNull { candidate ->
                owners.none { other ->
                    other.loopNodeId != candidate.loopNodeId && candidate.loopNodeId in other.loopBodyNodeIds
                }
            } ?: owners.firstOrNull() ?: break
            outermost = nextOwner.loopNodeId
            visited.add(nextOwner.loopNodeId)
            current = nextOwner.loopNodeId
        }
        return outermost
    }
}
