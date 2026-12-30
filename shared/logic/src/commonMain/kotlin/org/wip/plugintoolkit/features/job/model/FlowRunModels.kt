package org.wip.plugintoolkit.features.job.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Execution lifecycle status of a single node within a [DurableFlowRun].
 */
@Serializable
enum class FlowNodeStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
    INTERRUPTED,
    INVALIDATED,
    SKIPPED
}

/**
 * Durable per-node execution state tracked inside a [DurableFlowRun].
 */
@Serializable
data class FlowNodeRunState(
    val nodeId: Long,
    val title: String,
    val nodeType: String,
    val status: FlowNodeStatus = FlowNodeStatus.PENDING,
    val attempt: Int = 0,
    val startedAt: Instant? = null,
    val completedAt: Instant? = null,
    val durationMs: Long? = null,
    val errorMessage: String? = null,
    val outputSummary: String? = null,
    val artifactPaths: List<String> = emptyList(),
    val hasExternalSideEffects: Boolean = false,
    val isDestructive: Boolean = false
)

/**
 * Structured, pausable checkpoint state shared by both inline dynamic loops and external-subflow
 * `for` / `while` loop nodes.
 */
@Serializable
data class LoopCheckpointState(
    val loopNodeId: Long,
    val currentIteration: Int = 0,
    val totalIterations: Int? = null,
    val accumulatedOutputs: List<JsonElement> = emptyList(),
    val nestedCheckpoint: JsonElement? = null,
    val currentAccumulator: JsonElement? = null,
    val hasCurrentAccumulator: Boolean = false,
    val currentCondition: Boolean? = null
)

/**
 * Serialized representation of a computed node output value inside [FlowRunCheckpoint].
 *
 * Small payloads are stored directly via [Inline]. Payloads exceeding the repository spill
 * threshold (64 KiB UTF-8 JSON) are spilled to an attempt-versioned artifact file and referenced
 * via [SpillRef] on disk, then transparently hydrated back into [Inline] on load.
 */
@Serializable
sealed interface ComputedValuePayload {
    @Serializable
    @SerialName("inline")
    data class Inline(
        val value: JsonElement
    ) : ComputedValuePayload

    @Serializable
    @SerialName("spill_ref")
    data class SpillRef(
        val relativePath: String,
        val byteSize: Long,
        val sha256: String? = null
    ) : ComputedValuePayload
}

/**
 * Single persisted output value produced by node [nodeId] on output port [portId].
 */
@Serializable
data class ComputedPortValue(
    val nodeId: Long,
    val portId: String,
    val payload: ComputedValuePayload
)

/**
 * Durable execution checkpoint for a [DurableFlowRun], written to `checkpoint.json`.
 */
@Serializable
data class FlowRunCheckpoint(
    val executedNodeIds: Set<Long> = emptySet(),
    val activeNodes: Set<Long> = emptySet(),
    val computedValues: List<ComputedPortValue> = emptyList(),
    val capabilityResumeStates: Map<Long, JsonElement> = emptyMap(),
    val loopCheckpoints: Map<Long, LoopCheckpointState> = emptyMap(),
    val nodeActiveElapsedMs: Map<Long, Long> = emptyMap()
) {
    /**
     * Returns the stored [ComputedValuePayload] for `(nodeId, portId)`, if present.
     */
    fun getComputedValue(nodeId: Long, portId: String): ComputedValuePayload? =
        computedValues.lastOrNull { it.nodeId == nodeId && it.portId == portId }?.payload

    /**
     * Returns the inline [JsonElement] value for `(nodeId, portId)`, or `null` if missing or spilled.
     */
    fun getComputedInlineValue(nodeId: Long, portId: String): JsonElement? =
        (getComputedValue(nodeId, portId) as? ComputedValuePayload.Inline)?.value
}

/**
 * Complete durable representation of a flow execution run, combining immutable flow snapshots,
 * per-node lifecycle states, and the latest [FlowRunCheckpoint].
 */
@Serializable
data class DurableFlowRun(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val runId: String,
    val jobId: String,
    val flowName: String,
    val flowVersion: String = "1.0.0",
    val flowSnapshot: Flow,
    val subflowSnapshots: Map<String, Flow> = emptyMap(),
    val scratchRoot: String,
    val nodeStates: Map<Long, FlowNodeRunState> = emptyMap(),
    val checkpoint: FlowRunCheckpoint? = null,
    val createdAt: Instant = Clock.System.now(),
    val updatedAt: Instant = createdAt,
    val pinned: Boolean = false
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
    }
}

/**
 * Warning describing an external side effect (file/folder write, destructive delete, or external
 * output location) that will re-run if the associated node is invalidated and re-executed.
 */
@Serializable
data class SideEffectNodeWarning(
    val nodeId: Long,
    val title: String,
    val nodeType: String,
    val isDestructive: Boolean = false,
    val summary: String,
    val targetPaths: List<String> = emptyList(),
    val subflowPath: List<String> = emptyList()
)

/**
 * Pure graph analysis plan produced before mutating a [DurableFlowRun] for partial re-execution.
 */
@Serializable
data class FlowInvalidationPlan(
    val jobId: String,
    val requestedNodeId: Long,
    val effectiveRootNodeId: Long,
    val promotedFromLoopBody: Boolean = false,
    val invalidatedNodeIds: List<Long> = emptyList(),
    val preservedNodeIds: List<Long> = emptyList(),
    val pendingNodeIds: List<Long> = emptyList(),
    val sideEffectNodes: List<SideEffectNodeWarning> = emptyList(),
    val requiresConfirmation: Boolean = sideEffectNodes.isNotEmpty(),
    val reason: String? = null
)

/**
 * Output of applying a [FlowInvalidationPlan] to a [DurableFlowRun] in memory.
 *
 * Callers can persist [updatedRun] and optionally remove [spilledFilesToDelete] or inspect
 * [invalidatedArtifactPaths] via `FlowRunRepository`.
 */
data class InvalidationMutationResult(
    val updatedRun: DurableFlowRun,
    val plan: FlowInvalidationPlan,
    val invalidatedArtifactPaths: List<String> = emptyList(),
    val spilledFilesToDelete: List<String> = emptyList(),
    val mutated: Boolean = plan.invalidatedNodeIds.isNotEmpty()
)

/**
 * On-disk metadata document stored in `$scratchRoot/flow_runs/<runId>/run.json`.
 */
@Serializable
data class FlowRunMetadataDocument(
    val schemaVersion: Int = DurableFlowRun.CURRENT_SCHEMA_VERSION,
    val runId: String,
    val jobId: String,
    val flowName: String,
    val flowVersion: String = "1.0.0",
    val scratchRoot: String,
    val nodeStates: Map<Long, FlowNodeRunState> = emptyMap(),
    val createdAt: Instant = Clock.System.now(),
    val updatedAt: Instant = createdAt,
    val pinned: Boolean = false
)

/**
 * On-disk immutable snapshot document stored in `$scratchRoot/flow_runs/<runId>/flow_snapshot.json`.
 */
@Serializable
data class FlowSnapshotDocument(
    val schemaVersion: Int = DurableFlowRun.CURRENT_SCHEMA_VERSION,
    val flowSnapshot: Flow,
    val subflowSnapshots: Map<String, Flow> = emptyMap()
)

/**
 * Lightweight summary of a durable flow run loaded from `run.json` without hydrating snapshots
 * or checkpoints.
 */
data class DurableFlowRunSummary(
    val runId: String,
    val jobId: String,
    val flowName: String,
    val flowVersion: String,
    val scratchRoot: String,
    val runDirPath: String,
    val nodeStates: Map<Long, FlowNodeRunState>,
    val createdAt: Instant,
    val updatedAt: Instant,
    val pinned: Boolean,
    val totalSizeBytes: Long
)

/**
 * Summary report returned after executing durable flow run retention garbage collection.
 */
data class FlowRunGcReport(
    val deletedRunIds: List<String> = emptyList(),
    val failedRunIds: List<String> = emptyList(),
    val remainingRunCount: Int = 0,
    val remainingTotalBytes: Long = 0L
)

/**
 * Returns a canonical stable node-type identifier string for [node].
 */
fun nodeTypeIdentifier(node: Node): String = when (node) {
    is Node.CapabilityNode -> "capability:${node.pluginInfo.id}:${node.capability.name}"
    is Node.SystemNode -> "system:${node.systemAction.lowercase()}"
    is Node.FlowInputNode -> "flow_input"
    is Node.FlowOutputNode -> "flow_output"
    is Node.SubFlowNode -> "sub_flow:${node.flowName}"
}
