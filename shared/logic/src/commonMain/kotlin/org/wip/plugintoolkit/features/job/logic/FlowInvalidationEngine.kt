package org.wip.plugintoolkit.features.job.logic

import co.touchlab.kermit.Logger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.wip.plugintoolkit.api.ParameterRole
import org.wip.plugintoolkit.core.DefaultSystemConfig
import org.wip.plugintoolkit.features.flows.logic.FlowTopologyUtils
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.job.model.ComputedValuePayload
import org.wip.plugintoolkit.features.job.model.DurableFlowRun
import org.wip.plugintoolkit.features.job.model.FlowInvalidationPlan
import org.wip.plugintoolkit.features.job.model.FlowNodeRunState
import org.wip.plugintoolkit.features.job.model.FlowNodeStatus
import org.wip.plugintoolkit.features.job.model.FlowRunCheckpoint
import org.wip.plugintoolkit.features.job.model.InvalidationMutationResult
import org.wip.plugintoolkit.features.job.model.SideEffectNodeWarning
import org.wip.plugintoolkit.features.job.model.nodeTypeIdentifier
import java.io.File
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Pure graph analysis and state invalidation engine for [DurableFlowRun] instances.
 *
 * Operates strictly on [Flow.getEffectiveConnections] (junction-collapsed graphs) and performs no
 * filesystem I/O. Computes downstream invalidation blast radii, enforces atomic loop-header and
 * subflow boundaries, guards against targeting skipped conditional branches, and enumerates
 * external side effects (including recursively inside `SubFlowNode` and external-subflow `for`/
 * `while` snapshots).
 */
class FlowInvalidationEngine(
    private val flowRunsDirName: String = DefaultSystemConfig().FLOW_RUNS_DIR_NAME,
    private val clockNow: () -> Instant = { Clock.System.now() }
) {

    /**
     * Plans invalidation starting from [fromNodeId] within [run] without mutating [run].
     */
    fun planInvalidation(run: DurableFlowRun, fromNodeId: Long): FlowInvalidationPlan {
        val flow = run.flowSnapshot
        val nodesById = flow.nodes.associateBy { it.id }
        val effectiveConnections = flow.getEffectiveConnections()
        val executedIds = resolveExecutedNodeIds(run)
        val activeIds = run.checkpoint?.activeNodes.orEmpty()

        if (fromNodeId !in nodesById) {
            return FlowInvalidationPlan(
                jobId = run.jobId,
                requestedNodeId = fromNodeId,
                effectiveRootNodeId = fromNodeId,
                promotedFromLoopBody = false,
                invalidatedNodeIds = emptyList(),
                preservedNodeIds = flow.nodes.map { it.id }.filter { it in executedIds },
                pendingNodeIds = flow.nodes.map { it.id }.filter { it !in executedIds },
                sideEffectNodes = emptyList(),
                requiresConfirmation = false,
                reason = "Node $fromNodeId does not exist in flow snapshot '${run.flowName}'."
            )
        }

        val owningLoopHeader = FlowTopologyUtils.findOutermostOwningLoopHeader(
            flow = flow,
            nodeId = fromNodeId,
            effectiveConnections = effectiveConnections
        )
        val effectiveRootNodeId = owningLoopHeader ?: fromNodeId
        val promotedFromLoopBody = owningLoopHeader != null

        val blockingConditional = findBlockingUpstreamConditional(
            run = run,
            targetNodeId = effectiveRootNodeId,
            nodesById = nodesById,
            effectiveConnections = effectiveConnections,
            executedIds = executedIds,
            activeIds = activeIds
        )
        if (blockingConditional != null) {
            val targetNode = nodesById.getValue(effectiveRootNodeId)
            val preservedIds = flow.nodes.map { it.id }.filter { it in executedIds }
            val pendingIds = flow.nodes.map { it.id }.filter { it !in executedIds }
            return FlowInvalidationPlan(
                jobId = run.jobId,
                requestedNodeId = fromNodeId,
                effectiveRootNodeId = effectiveRootNodeId,
                promotedFromLoopBody = promotedFromLoopBody,
                invalidatedNodeIds = emptyList(),
                preservedNodeIds = preservedIds,
                pendingNodeIds = pendingIds,
                sideEffectNodes = emptyList(),
                requiresConfirmation = false,
                reason = "Node '${targetNode.title}' ($effectiveRootNodeId) is in an inactive/skipped branch of " +
                    "upstream conditional node '${blockingConditional.title}' (${blockingConditional.id}). " +
                    "Invalidate conditional node ${blockingConditional.id} instead to re-evaluate the branch."
            )
        }

        val invalidatedNodeIds = collectDownstreamInvalidatedNodes(
            flow = flow,
            rootNodeId = effectiveRootNodeId,
            nodesById = nodesById,
            effectiveConnections = effectiveConnections
        )
        val invalidatedSet = invalidatedNodeIds.toSet()

        val preservedNodeIds = flow.nodes
            .map { it.id }
            .filter { it !in invalidatedSet && it in executedIds }
        val pendingNodeIds = flow.nodes
            .map { it.id }
            .filter { it !in invalidatedSet && it !in executedIds }

        val runArtifactsDir = resolveRunArtifactsDir(run.scratchRoot, run.runId)
        val sideEffectNodes = analyzeSideEffects(
            run = run,
            flow = flow,
            effectiveConnections = effectiveConnections,
            targetNodeIds = invalidatedNodeIds,
            runArtifactsDir = runArtifactsDir,
            isRootFlow = true,
            subflowPath = emptyList(),
            visitedFlowNames = setOf(flow.name)
        )

        return FlowInvalidationPlan(
            jobId = run.jobId,
            requestedNodeId = fromNodeId,
            effectiveRootNodeId = effectiveRootNodeId,
            promotedFromLoopBody = promotedFromLoopBody,
            invalidatedNodeIds = invalidatedNodeIds,
            preservedNodeIds = preservedNodeIds,
            pendingNodeIds = pendingNodeIds,
            sideEffectNodes = sideEffectNodes,
            requiresConfirmation = sideEffectNodes.isNotEmpty(),
            reason = null
        )
    }

    /**
     * Applies [plan] to [run], returning an immutable updated [DurableFlowRun] along with
     * invalidated artifact paths and spilled checkpoint file paths eligible for cleanup.
     */
    fun applyInvalidation(
        run: DurableFlowRun,
        plan: FlowInvalidationPlan
    ): InvalidationMutationResult {
        if (plan.invalidatedNodeIds.isEmpty()) {
            return InvalidationMutationResult(
                updatedRun = run,
                plan = plan,
                invalidatedArtifactPaths = emptyList(),
                spilledFilesToDelete = emptyList(),
                mutated = false
            )
        }

        val flow = run.flowSnapshot
        val nodesById = flow.nodes.associateBy { it.id }
        val effectiveConnections = flow.getEffectiveConnections()
        val invalidatedSet = plan.invalidatedNodeIds.toSet()

        val invalidatedArtifactPaths = mutableListOf<String>()
        val updatedNodeStates = run.nodeStates.toMutableMap()
        for (nodeId in plan.invalidatedNodeIds) {
            val existing = updatedNodeStates[nodeId]
            if (existing != null) {
                invalidatedArtifactPaths.addAll(existing.artifactPaths)
                updatedNodeStates[nodeId] = existing.copy(
                    status = FlowNodeStatus.INVALIDATED,
                    startedAt = null,
                    completedAt = null,
                    durationMs = null,
                    errorMessage = null,
                    outputSummary = null,
                    artifactPaths = emptyList()
                )
            } else {
                val node = nodesById[nodeId]
                if (node != null) {
                    updatedNodeStates[nodeId] = FlowNodeRunState(
                        nodeId = node.id,
                        title = node.title,
                        nodeType = nodeTypeIdentifier(node),
                        status = FlowNodeStatus.INVALIDATED,
                        attempt = 0
                    )
                }
            }
        }

        val spilledFilesToDelete = mutableListOf<String>()
        val existingCheckpoint = run.checkpoint
        val updatedCheckpoint = if (existingCheckpoint != null) {
            val newExecutedNodeIds = existingCheckpoint.executedNodeIds - invalidatedSet

            val retainedComputedValues = existingCheckpoint.computedValues.filter { entry ->
                if (entry.nodeId in invalidatedSet) {
                    val payload = entry.payload
                    if (payload is ComputedValuePayload.SpillRef) {
                        spilledFilesToDelete.add(payload.relativePath)
                    }
                    false
                } else {
                    true
                }
            }

            val newCapabilityResumeStates = existingCheckpoint.capabilityResumeStates.filterKeys {
                it !in invalidatedSet
            }
            val newLoopCheckpoints = existingCheckpoint.loopCheckpoints.filterKeys {
                it !in invalidatedSet
            }
            val newNodeActiveElapsedMs = existingCheckpoint.nodeActiveElapsedMs.filterKeys {
                it !in invalidatedSet
            }

            val newActiveNodes = recomputeActiveNodes(
                run = run,
                effectiveConnections = effectiveConnections,
                nodesById = nodesById,
                previousActiveNodes = existingCheckpoint.activeNodes,
                invalidatedSet = invalidatedSet,
                effectiveRootNodeId = plan.effectiveRootNodeId,
                newExecutedNodeIds = newExecutedNodeIds,
                remainingCheckpoint = existingCheckpoint.copy(
                    executedNodeIds = newExecutedNodeIds,
                    computedValues = retainedComputedValues
                )
            )

            FlowRunCheckpoint(
                executedNodeIds = newExecutedNodeIds,
                activeNodes = newActiveNodes,
                computedValues = retainedComputedValues,
                capabilityResumeStates = newCapabilityResumeStates,
                loopCheckpoints = newLoopCheckpoints,
                nodeActiveElapsedMs = newNodeActiveElapsedMs
            )
        } else {
            null
        }

        val updatedRun = run.copy(
            nodeStates = updatedNodeStates,
            checkpoint = updatedCheckpoint,
            updatedAt = clockNow()
        )

        return InvalidationMutationResult(
            updatedRun = updatedRun,
            plan = plan,
            invalidatedArtifactPaths = invalidatedArtifactPaths.distinct(),
            spilledFilesToDelete = spilledFilesToDelete.distinct(),
            mutated = true
        )
    }

    private fun resolveExecutedNodeIds(run: DurableFlowRun): Set<Long> = buildSet {
        addAll(run.checkpoint?.executedNodeIds.orEmpty())
        for ((nodeId, state) in run.nodeStates) {
            if (state.status == FlowNodeStatus.COMPLETED) {
                add(nodeId)
            }
        }
    }

    private fun collectDownstreamInvalidatedNodes(
        flow: Flow,
        rootNodeId: Long,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>
    ): List<Long> {
        val outgoingBySource = effectiveConnections.groupBy { it.sourceNodeId }
        val loopTopologies = FlowTopologyUtils.resolveAllLoopTopologies(flow, effectiveConnections)

        val visited = linkedSetOf<Long>()
        val queue = ArrayDeque<Long>()
        if (rootNodeId in nodesById && visited.add(rootNodeId)) {
            queue.addLast(rootNodeId)
        }

        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()

            // Atomic loop boundary: if BFS reaches any node inside an inline loop body via an
            // external side-input, pull in its outermost owning loop header so the loop never
            // stays COMPLETED with stale output_data or loopCheckpoints.
            val owningLoopHeader = FlowTopologyUtils.findOutermostOwningLoopHeader(
                flow = flow,
                nodeId = current,
                effectiveConnections = effectiveConnections
            )
            if (owningLoopHeader != null && owningLoopHeader in nodesById && visited.add(owningLoopHeader)) {
                queue.addLast(owningLoopHeader)
            }

            // Atomic loop boundary: invalidating a loop header invalidates both its body and post-loop graph.
            loopTopologies[current]?.let { topology ->
                for (bodyNodeId in topology.loopBodyNodeIds) {
                    if (bodyNodeId in nodesById && visited.add(bodyNodeId)) {
                        queue.addLast(bodyNodeId)
                    }
                }
                for (postNodeId in topology.postLoopNodeIds) {
                    if (postNodeId in nodesById && visited.add(postNodeId)) {
                        queue.addLast(postNodeId)
                    }
                }
            }

            // Standard forward BFS traverses all outgoing effective edges (including BOTH if_true & if_false on conditionals).
            for (conn in outgoingBySource[current].orEmpty()) {
                val targetId = conn.targetNodeId
                if (targetId in nodesById && visited.add(targetId)) {
                    queue.addLast(targetId)
                }
            }
        }

        return visited.toList()
    }

    /**
     * Checks whether [targetNodeId] is strictly inside an inactive/skipped branch of an executed
     * upstream `conditional` node. Returns the governing upstream conditional node when blocked,
     * or `null` if invalidation may proceed.
     */
    private fun findBlockingUpstreamConditional(
        run: DurableFlowRun,
        targetNodeId: Long,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        executedIds: Set<Long>,
        activeIds: Set<Long>
    ): Node.SystemNode? {
        val targetStatus = run.nodeStates[targetNodeId]?.status
        if (targetNodeId in executedIds ||
            targetNodeId in activeIds ||
            targetStatus in ACTIVE_OR_EXECUTED_STATUSES
        ) {
            return null
        }

        val takenBranchByConditional = resolveTakenConditionalBranches(
            flow = run.flowSnapshot,
            nodesById = nodesById,
            effectiveConnections = effectiveConnections,
            executedIds = executedIds,
            activeIds = activeIds,
            nodeStates = run.nodeStates,
            checkpoint = run.checkpoint
        )
        if (takenBranchByConditional.isEmpty()) return null

        val activeReachable = computeActiveGraphReachableNodes(
            nodesById = nodesById,
            effectiveConnections = effectiveConnections,
            executedIds = executedIds,
            activeIds = activeIds,
            takenBranchByConditional = takenBranchByConditional
        )
        if (targetNodeId in activeReachable) {
            return null
        }

        // Find the executed conditional whose untaken (inactive) region reaches targetNodeId
        // without passing back through active/executed nodes (ensuring sequential conditionals
        // attribute skipped nodes to the innermost governing conditional).
        val outgoingBySource = effectiveConnections.groupBy { it.sourceNodeId }
        for ((condId, takenPort) in takenBranchByConditional) {
            val untakenPort = if (takenPort == PORT_IF_TRUE) PORT_IF_FALSE else PORT_IF_TRUE
            val untakenStarts = outgoingBySource[condId]
                .orEmpty()
                .filter { it.sourcePortId == untakenPort }
                .map { it.targetNodeId }
            if (isReachableWithinInactiveRegion(untakenStarts, targetNodeId, outgoingBySource, nodesById, activeReachable)) {
                return nodesById[condId] as? Node.SystemNode
            }
        }
        return null
    }

    private fun resolveTakenConditionalBranches(
        flow: Flow,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        executedIds: Set<Long>,
        activeIds: Set<Long>,
        nodeStates: Map<Long, FlowNodeRunState>,
        checkpoint: FlowRunCheckpoint?
    ): Map<Long, String> {
        val outgoingBySource = effectiveConnections.groupBy { it.sourceNodeId }
        val result = linkedMapOf<Long, String>()

        for ((nodeId, node) in nodesById) {
            if (node !is Node.SystemNode || !node.systemAction.equals(ACTION_CONDITIONAL, ignoreCase = true)) {
                continue
            }
            if (nodeId !in executedIds) continue

            val outgoing = outgoingBySource[nodeId].orEmpty()
            val trueTargets = outgoing.filter { it.sourcePortId == PORT_IF_TRUE }.map { it.targetNodeId }.toSet()
            val falseTargets = outgoing.filter { it.sourcePortId == PORT_IF_FALSE }.map { it.targetNodeId }.toSet()

            val trueOnlyTargets = trueTargets - falseTargets
            val falseOnlyTargets = falseTargets - trueTargets

            val trueActive = trueOnlyTargets.any { id ->
                id in executedIds || id in activeIds || nodeStates[id]?.status in ACTIVE_OR_EXECUTED_STATUSES
            }
            val falseActive = falseOnlyTargets.any { id ->
                id in executedIds || id in activeIds || nodeStates[id]?.status in ACTIVE_OR_EXECUTED_STATUSES
            }

            val takenPort = when {
                trueActive && !falseActive -> PORT_IF_TRUE
                falseActive && !trueActive -> PORT_IF_FALSE
                else -> {
                    val trueVal = checkpoint?.getComputedValue(nodeId, PORT_IF_TRUE)
                    val falseVal = checkpoint?.getComputedValue(nodeId, PORT_IF_FALSE)
                    val hasTruePayload = isNonNullPayload(trueVal)
                    val hasFalsePayload = isNonNullPayload(falseVal)
                    when {
                        hasTruePayload && !hasFalsePayload -> PORT_IF_TRUE
                        hasFalsePayload && !hasTruePayload -> PORT_IF_FALSE
                        else -> {
                            val trueAllSkipped = trueOnlyTargets.isNotEmpty() &&
                                trueOnlyTargets.all { nodeStates[it]?.status == FlowNodeStatus.SKIPPED }
                            val falseAllSkipped = falseOnlyTargets.isNotEmpty() &&
                                falseOnlyTargets.all { nodeStates[it]?.status == FlowNodeStatus.SKIPPED }
                            when {
                                falseAllSkipped && !trueAllSkipped -> PORT_IF_TRUE
                                trueAllSkipped && !falseAllSkipped -> PORT_IF_FALSE
                                else -> evaluateConditionalBranchFromInputs(
                                    flow = flow,
                                    node = node,
                                    nodesById = nodesById,
                                    effectiveConnections = effectiveConnections,
                                    checkpoint = checkpoint
                                )
                            }
                        }
                    }
                }
            }
            if (takenPort != null) {
                result[nodeId] = takenPort
            }
        }
        return result
    }

    private fun evaluateConditionalBranchFromInputs(
        flow: Flow,
        node: Node.SystemNode,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        checkpoint: FlowRunCheckpoint?
    ): String? {
        val conditionVal = resolveRawInputValue(
            flow = flow,
            node = node,
            portId = "condition",
            nodesById = nodesById,
            effectiveConnections = effectiveConnections,
            checkpoint = checkpoint,
            isRootFlow = true
        ) ?: return null
        val expectedVal = resolveRawInputValue(
            flow = flow,
            node = node,
            portId = "expected_value",
            nodesById = nodesById,
            effectiveConnections = effectiveConnections,
            checkpoint = checkpoint,
            isRootFlow = true
        )
        val evaluated = if (expectedVal != null) {
            stringifyPrimitive(conditionVal) == stringifyPrimitive(expectedVal)
        } else {
            toBooleanOrFalse(conditionVal)
        }
        return if (evaluated) PORT_IF_TRUE else PORT_IF_FALSE
    }

    private fun computeActiveGraphReachableNodes(
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        executedIds: Set<Long>,
        activeIds: Set<Long>,
        takenBranchByConditional: Map<Long, String>
    ): Set<Long> {
        val activeEdges = effectiveConnections.filterNot { conn ->
            val taken = takenBranchByConditional[conn.sourceNodeId]
            taken != null && conn.sourcePortId in CONDITIONAL_BRANCH_PORTS && conn.sourcePortId != taken
        }
        val outgoingBySource = activeEdges.groupBy { it.sourceNodeId }
        val nodesWithIncoming = effectiveConnections.map { it.targetNodeId }.toSet()

        val reachable = mutableSetOf<Long>()
        val queue = ArrayDeque<Long>()
        for (nodeId in nodesById.keys) {
            if (nodeId !in nodesWithIncoming || nodeId in executedIds || nodeId in activeIds) {
                if (reachable.add(nodeId)) {
                    queue.addLast(nodeId)
                }
            }
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (conn in outgoingBySource[current].orEmpty()) {
                if (conn.targetNodeId in nodesById && reachable.add(conn.targetNodeId)) {
                    queue.addLast(conn.targetNodeId)
                }
            }
        }
        return reachable
    }

    private fun isReachableWithinInactiveRegion(
        seeds: List<Long>,
        targetNodeId: Long,
        outgoingBySource: Map<Long, List<Connection>>,
        nodesById: Map<Long, Node>,
        activeReachable: Set<Long>
    ): Boolean {
        val visited = mutableSetOf<Long>()
        val queue = ArrayDeque<Long>()
        for (seed in seeds) {
            if (seed == targetNodeId) return true
            if (seed in nodesById && seed !in activeReachable && visited.add(seed)) {
                queue.addLast(seed)
            }
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (conn in outgoingBySource[current].orEmpty()) {
                val next = conn.targetNodeId
                if (next == targetNodeId) return true
                if (next in nodesById && next !in activeReachable && visited.add(next)) {
                    queue.addLast(next)
                }
            }
        }
        return false
    }

    private fun recomputeActiveNodes(
        run: DurableFlowRun,
        effectiveConnections: List<Connection>,
        nodesById: Map<Long, Node>,
        previousActiveNodes: Set<Long>,
        invalidatedSet: Set<Long>,
        effectiveRootNodeId: Long,
        newExecutedNodeIds: Set<Long>,
        remainingCheckpoint: FlowRunCheckpoint
    ): Set<Long> {
        val newActive = (previousActiveNodes - invalidatedSet).toMutableSet()
        val incomingByTarget = effectiveConnections
            .filter { it.sourceNodeId in nodesById && it.targetNodeId in nodesById }
            .groupBy { it.targetNodeId }

        val takenBranchByConditional = resolveTakenConditionalBranches(
            flow = run.flowSnapshot,
            nodesById = nodesById,
            effectiveConnections = effectiveConnections,
            executedIds = newExecutedNodeIds,
            activeIds = newActive,
            nodeStates = run.nodeStates.filterKeys { it !in invalidatedSet },
            checkpoint = remainingCheckpoint
        )
        val activeReachable = computeActiveGraphReachableNodes(
            nodesById = nodesById,
            effectiveConnections = effectiveConnections,
            executedIds = newExecutedNodeIds,
            activeIds = newActive,
            takenBranchByConditional = takenBranchByConditional
        )

        val candidatesToSeed = buildSet {
            if (effectiveRootNodeId in nodesById) add(effectiveRootNodeId)
            for (nodeId in invalidatedSet) {
                val node = nodesById[nodeId] ?: continue
                if (FlowTopologyUtils.isLoopNode(node)) {
                    add(nodeId)
                }
            }
        }

        for (candidateId in candidatesToSeed) {
            val incoming = incomingByTarget[candidateId].orEmpty()
            if (incoming.isEmpty()) {
                newActive.add(candidateId)
                continue
            }
            val relevantIncoming = incoming.filter { conn ->
                val taken = takenBranchByConditional[conn.sourceNodeId]
                val isUntakenConditionalEdge =
                    taken != null && conn.sourcePortId in CONDITIONAL_BRANCH_PORTS && conn.sourcePortId != taken
                !isUntakenConditionalEdge && conn.sourceNodeId in activeReachable
            }
            if (relevantIncoming.isNotEmpty() && relevantIncoming.all { it.sourceNodeId in newExecutedNodeIds }) {
                newActive.add(candidateId)
            }
        }
        return newActive
    }

    private fun analyzeSideEffects(
        run: DurableFlowRun,
        flow: Flow,
        effectiveConnections: List<Connection>,
        targetNodeIds: List<Long>,
        runArtifactsDir: String,
        isRootFlow: Boolean,
        subflowPath: List<String>,
        visitedFlowNames: Set<String>
    ): List<SideEffectNodeWarning> {
        val nodesById = flow.nodes.associateBy { it.id }
        val warnings = mutableListOf<SideEffectNodeWarning>()

        for (nodeId in targetNodeIds) {
            val node = nodesById[nodeId] ?: continue
            when (node) {
                is Node.SystemNode -> {
                    val action = node.systemAction.lowercase()
                    when (action) {
                        ACTION_SAVE, ACTION_SAVE_FILE, ACTION_SAVE_FOLDER, ACTION_CREATE_FOLDER -> {
                            val isDestructive = action != ACTION_CREATE_FOLDER && (
                                resolveBooleanInput(
                                    flow = flow,
                                    node = node,
                                    portId = "is_destructive",
                                    nodesById = nodesById,
                                    effectiveConnections = effectiveConnections,
                                    checkpoint = run.checkpoint,
                                    isRootFlow = isRootFlow
                                ) ||
                                    (isRootFlow && run.nodeStates[node.id]?.isDestructive == true)
                                )
                            val targets = extractSystemFileNodeTargets(
                                flow = flow,
                                node = node,
                                action = action,
                                nodesById = nodesById,
                                effectiveConnections = effectiveConnections,
                                checkpoint = run.checkpoint,
                                isRootFlow = isRootFlow
                            )
                            val summary = when {
                                action == ACTION_CREATE_FOLDER -> "Creates directory on host filesystem"
                                isDestructive -> "Destructive '$action' writes output and deletes source"
                                else -> "Writes file or folder output via '$action'"
                            }
                            warnings.add(
                                SideEffectNodeWarning(
                                    nodeId = node.id,
                                    title = node.title,
                                    nodeType = nodeTypeIdentifier(node),
                                    isDestructive = isDestructive,
                                    summary = summary,
                                    targetPaths = targets,
                                    subflowPath = subflowPath
                                )
                            )
                        }

                        ACTION_FOR, ACTION_WHILE -> {
                            val subflowName = resolveStringInput(
                                flow = flow,
                                node = node,
                                portId = "subflow_name",
                                nodesById = nodesById,
                                effectiveConnections = effectiveConnections,
                                checkpoint = run.checkpoint,
                                isRootFlow = isRootFlow
                            )?.trim().orEmpty()
                            if (subflowName.isNotEmpty()) {
                                inspectSubflowSnapshot(
                                    run = run,
                                    subflowName = subflowName,
                                    runArtifactsDir = runArtifactsDir,
                                    subflowPath = subflowPath + subflowName,
                                    visitedFlowNames = visitedFlowNames,
                                    sink = warnings
                                )
                            }
                        }
                    }
                }

                is Node.CapabilityNode -> {
                    val fileAccess = node.capability.fileAccess
                    val recordedState = if (isRootFlow) run.nodeStates[node.id] else null
                    val isDestructive = fileAccess?.isDestructive == true || recordedState?.isDestructive == true
                    val writesFiles = fileAccess?.writesFiles == true
                    val recordedExternalSideEffect = recordedState?.hasExternalSideEffects == true
                    val externalOutputPaths = findExternalOutputLocationPaths(
                        flow = flow,
                        node = node,
                        nodesById = nodesById,
                        effectiveConnections = effectiveConnections,
                        run = run,
                        runArtifactsDir = runArtifactsDir,
                        isRootFlow = isRootFlow
                    )

                    if (isDestructive || writesFiles || recordedExternalSideEffect || externalOutputPaths.isNotEmpty()) {
                        val reasons = buildList {
                            if (isDestructive) add("destructive file access")
                            if (writesFiles) add("writes host files")
                            if (externalOutputPaths.isNotEmpty()) {
                                add("OUTPUT_LOCATION bound outside run artifact directory")
                            }
                            if (recordedExternalSideEffect && isEmpty()) {
                                add("recorded external side effects")
                            }
                        }
                        warnings.add(
                            SideEffectNodeWarning(
                                nodeId = node.id,
                                title = node.title,
                                nodeType = nodeTypeIdentifier(node),
                                isDestructive = isDestructive,
                                summary = "Capability '${node.capability.name}' has external side effects: ${reasons.joinToString(", ")}",
                                targetPaths = externalOutputPaths,
                                subflowPath = subflowPath
                            )
                        )
                    }
                }

                is Node.SubFlowNode -> {
                    inspectSubflowSnapshot(
                        run = run,
                        subflowName = node.flowName,
                        runArtifactsDir = runArtifactsDir,
                        subflowPath = subflowPath + node.flowName,
                        visitedFlowNames = visitedFlowNames,
                        sink = warnings
                    )
                }

                is Node.FlowInputNode,
                is Node.FlowOutputNode -> Unit
            }
        }

        return warnings
    }

    private fun inspectSubflowSnapshot(
        run: DurableFlowRun,
        subflowName: String,
        runArtifactsDir: String,
        subflowPath: List<String>,
        visitedFlowNames: Set<String>,
        sink: MutableList<SideEffectNodeWarning>
    ) {
        if (subflowName in visitedFlowNames) return
        val subflow = run.subflowSnapshots[subflowName]
        if (subflow == null) {
            Logger.w {
                "FlowInvalidationEngine: Subflow snapshot '$subflowName' not present in run '${run.runId}'; " +
                    "skipping recursive side-effect inspection"
            }
            return
        }
        sink.addAll(
            analyzeSideEffects(
                run = run,
                flow = subflow,
                effectiveConnections = subflow.getEffectiveConnections(),
                targetNodeIds = subflow.nodes.map { it.id },
                runArtifactsDir = runArtifactsDir,
                isRootFlow = false,
                subflowPath = subflowPath,
                visitedFlowNames = visitedFlowNames + subflowName
            )
        )
    }

    private fun findExternalOutputLocationPaths(
        flow: Flow,
        node: Node.CapabilityNode,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        run: DurableFlowRun,
        runArtifactsDir: String,
        isRootFlow: Boolean
    ): List<String> {
        val parameters = node.capability.parameters ?: return emptyList()
        val artifactsCanonical = safeResolveCanonicalPath(runArtifactsDir)
        val externalPaths = linkedSetOf<String>()

        for ((paramKey, metadata) in parameters) {
            if (metadata.role != ParameterRole.OUTPUT_LOCATION) continue
            // Follow runtime resolution precedence so an explicit internal artifact override is
            // not masked by a fallback default, while wired upstream outputs are always inspected.
            val effectiveValue = (if (isRootFlow) run.checkpoint?.getComputedInlineValue(node.id, paramKey) else null)
                ?.takeIf { it !is JsonNull }
                ?: resolveRawInputValue(
                    flow = flow,
                    node = node,
                    portId = paramKey,
                    nodesById = nodesById,
                    effectiveConnections = effectiveConnections,
                    checkpoint = run.checkpoint,
                    isRootFlow = isRootFlow
                )
                ?: metadata.defaultValue

            val boundStrings = extractNonBlankPaths(effectiveValue).distinct()
            for (boundPath in boundStrings) {
                if (!isPathInsideRunArtifactsDir(boundPath, artifactsCanonical)) {
                    externalPaths.add(boundPath)
                }
            }
        }

        return externalPaths.toList()
    }

    private fun isPathInsideRunArtifactsDir(rawPath: String, artifactsCanonical: String): Boolean {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return true
        val isAbsolute = try {
            FlowFilePathSecurity.isAbsoluteOrRooted(trimmed)
        } catch (_: Exception) {
            return false
        }
        if (!isAbsolute) {
            // Relative output paths resolve against flow_workspace, outside the run artifact directory.
            return false
        }
        val targetCanonical = safeResolveCanonicalPath(trimmed)
        return SystemPathSecurity.isPathWithinDirectory(targetCanonical, artifactsCanonical)
    }

    private fun safeResolveCanonicalPath(pathStr: String): String =
        runCatching { SystemPathSecurity.resolveRealCanonicalPath(pathStr) }
            .getOrElse { File(pathStr).absoluteFile.normalize().path }

    private fun resolveRunArtifactsDir(scratchRoot: String, runId: String): String {
        val normalizedRoot = scratchRoot.trim().replace('\\', '/').trimEnd('/')
        return "$normalizedRoot/$flowRunsDirName/$runId/$ARTIFACTS_DIR_NAME"
    }

    private fun extractSystemFileNodeTargets(
        flow: Flow,
        node: Node.SystemNode,
        action: String,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        checkpoint: FlowRunCheckpoint?,
        isRootFlow: Boolean
    ): List<String> = when (action) {
        ACTION_SAVE -> listOfNotNull(
            resolveStringInput(flow, node, "file_path", nodesById, effectiveConnections, checkpoint, isRootFlow)
                ?.takeIf { it.isNotBlank() }
        )

        ACTION_SAVE_FILE -> {
            val folder = resolveStringInput(
                flow, node, "destination_folder", nodesById, effectiveConnections, checkpoint, isRootFlow
            )?.takeIf { it.isNotBlank() }
            val name = resolveStringInput(
                flow, node, "file_name", nodesById, effectiveConnections, checkpoint, isRootFlow
            )?.takeIf { it.isNotBlank() }
            listOfNotNull(joinOptionalTarget(folder, name))
        }

        ACTION_SAVE_FOLDER -> {
            val folder = resolveStringInput(
                flow, node, "destination_folder", nodesById, effectiveConnections, checkpoint, isRootFlow
            )?.takeIf { it.isNotBlank() }
            val name = resolveStringInput(
                flow, node, "folder_name", nodesById, effectiveConnections, checkpoint, isRootFlow
            )?.takeIf { it.isNotBlank() }
            listOfNotNull(joinOptionalTarget(folder, name))
        }

        ACTION_CREATE_FOLDER -> {
            val base = resolveStringInput(
                flow, node, "path", nodesById, effectiveConnections, checkpoint, isRootFlow
            )?.takeIf { it.isNotBlank() }
            val name = resolveStringInput(
                flow, node, "folder_name", nodesById, effectiveConnections, checkpoint, isRootFlow
            )?.takeIf { it.isNotBlank() }
            listOfNotNull(joinOptionalTarget(base, name))
        }

        else -> emptyList()
    }

    private fun joinOptionalTarget(base: String?, child: String?): String? = when {
        base != null && child != null -> File(base, child).path
        base != null -> base
        child != null -> child
        else -> null
    }

    private fun resolveStringInput(
        flow: Flow,
        node: Node,
        portId: String,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        checkpoint: FlowRunCheckpoint?,
        isRootFlow: Boolean
    ): String? {
        val raw = resolveRawInputValue(flow, node, portId, nodesById, effectiveConnections, checkpoint, isRootFlow)
            ?: return null
        return stringifyPrimitive(raw)
    }

    private fun resolveBooleanInput(
        flow: Flow,
        node: Node,
        portId: String,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        checkpoint: FlowRunCheckpoint?,
        isRootFlow: Boolean
    ): Boolean {
        val raw = resolveRawInputValue(flow, node, portId, nodesById, effectiveConnections, checkpoint, isRootFlow)
            ?: return false
        return toBooleanOrFalse(raw)
    }

    private fun stringifyPrimitive(raw: Any?): String? = when (raw) {
        null, is JsonNull -> null
        is String -> raw
        is JsonPrimitive -> if (raw.isString) raw.content else raw.toString()
        else -> raw.toString()
    }

    private fun toBooleanOrFalse(raw: Any?): Boolean = when (raw) {
        is Boolean -> raw
        is String -> raw.equals("true", ignoreCase = true)
        is Number -> raw.toInt() != 0
        is JsonPrimitive -> raw.booleanOrNull ?: raw.content.equals("true", ignoreCase = true)
        else -> false
    }

    private fun resolveRawInputValue(
        flow: Flow,
        node: Node,
        portId: String,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        checkpoint: FlowRunCheckpoint?,
        isRootFlow: Boolean
    ): Any? {
        // 1. Check wired upstream connection (checkpoint output for root flow, or FlowInputNode default).
        val conn = effectiveConnections
            .firstOrNull { it.targetNodeId == node.id && it.targetPortId == portId }
        if (conn != null) {
            if (isRootFlow && checkpoint != null) {
                val wired = checkpoint.getComputedInlineValue(conn.sourceNodeId, conn.sourcePortId)
                if (wired != null && wired !is JsonNull) {
                    return wired
                }
            }
            val sourceNode = nodesById[conn.sourceNodeId]
            if (sourceNode is Node.FlowInputNode) {
                val srcKey = "${sourceNode.id}_${conn.sourcePortId}"
                val srcOverride = flow.defaultValues[srcKey]
                    ?: flow.defaultValues["${sourceNode.id}"]
                    ?: flow.defaultValues[conn.sourcePortId]
                if (srcOverride != null && srcOverride !is JsonNull) {
                    return srcOverride
                }
                val srcDefault = sourceNode.defaultValue
                if (srcDefault != null && srcDefault !is JsonNull) {
                    return srcDefault
                }
            }
        }
        // 2. Check flow-level defaultValues override.
        val overrideKey = "${node.id}_$portId"
        val overrideVal = flow.defaultValues[overrideKey]
        if (overrideVal != null && overrideVal !is JsonNull) {
            return overrideVal
        }
        // 3. Check port value / defaultValue.
        val port = node.inputs.find { it.id == portId }
        val portVal = port?.value
        if (portVal != null && portVal !is JsonNull) {
            return portVal
        }
        val portDefault = port?.defaultValue
        if (portDefault != null && portDefault !is JsonNull) {
            return portDefault
        }
        return null
    }

    private fun extractNonBlankPaths(raw: Any?): List<String> = when (raw) {
        null, is JsonNull -> emptyList()
        is String -> raw.trim().takeIf { it.isNotEmpty() }?.let(::listOf).orEmpty()
        is JsonPrimitive -> if (raw.isString) {
            raw.content.trim().takeIf { it.isNotEmpty() }?.let(::listOf).orEmpty()
        } else {
            emptyList()
        }
        is JsonArray -> raw.flatMap(::extractNonBlankPaths)
        is Iterable<*> -> raw.flatMap(::extractNonBlankPaths)
        else -> emptyList()
    }

    private fun isNonNullPayload(payload: ComputedValuePayload?): Boolean = when (payload) {
        null -> false
        is ComputedValuePayload.Inline -> payload.value !is JsonNull
        is ComputedValuePayload.SpillRef -> payload.byteSize > 0L
    }

    companion object {
        private const val ACTION_CONDITIONAL: String = "conditional"
        private const val ACTION_SAVE: String = "save"
        private const val ACTION_SAVE_FILE: String = "save_file"
        private const val ACTION_SAVE_FOLDER: String = "save_folder"
        private const val ACTION_CREATE_FOLDER: String = "create_folder"
        private const val ACTION_FOR: String = "for"
        private const val ACTION_WHILE: String = "while"
        private const val PORT_IF_TRUE: String = "if_true"
        private const val PORT_IF_FALSE: String = "if_false"
        private const val ARTIFACTS_DIR_NAME: String = "artifacts"
        private val CONDITIONAL_BRANCH_PORTS: Set<String> = setOf(PORT_IF_TRUE, PORT_IF_FALSE)
        private val ACTIVE_OR_EXECUTED_STATUSES: Set<FlowNodeStatus> = setOf(
            FlowNodeStatus.COMPLETED,
            FlowNodeStatus.RUNNING,
            FlowNodeStatus.FAILED,
            FlowNodeStatus.INTERRUPTED,
            FlowNodeStatus.CANCELLED
        )
    }
}
