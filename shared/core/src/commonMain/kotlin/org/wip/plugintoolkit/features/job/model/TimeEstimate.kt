package org.wip.plugintoolkit.features.job.model

import kotlinx.serialization.Serializable

/**
 * Confidence tier for an execution duration or live remaining ETA estimate.
 */
@Serializable
enum class EstimateConfidence {
    /** No trustworthy estimate is available (e.g. cold start with zero samples or estimation disabled). */
    NONE,

    /** Low confidence (few samples, high dispersion, or dynamic/unbounded control flow). */
    LOW,

    /** Moderate confidence (adequate history, moderate variance, or target-level option fallback). */
    MEDIUM,

    /** High confidence (substantial tight exact-option history or deterministic node duration). */
    HIGH
}

/**
 * Statistical or structural origin of a [TimeEstimate] or [NodeTimeEstimate].
 */
@Serializable
enum class EstimateSource {
    /** No estimate could be produced. */
    NONE,

    /** Robust linear regression over exact `(targetKey, optionFingerprint)` historical samples. */
    EXACT_REGRESSION,

    /** Robust recency-weighted median over exact `(targetKey, optionFingerprint)` historical samples. */
    EXACT_MEDIAN,

    /** Robust linear regression over target-wide `(targetKey, *)` fallback samples. */
    TARGET_REGRESSION,

    /** Robust recency-weighted median over target-wide `(targetKey, *)` fallback samples. */
    TARGET_MEDIAN,

    /** Exact deterministic duration (e.g. literal `delay` node or zero-cost utility node). */
    DETERMINISTIC,

    /** Sequential topological composition of per-node estimates across a flow graph. */
    FLOW_COMPOSITE,

    /** Whole-flow historical timing observations (or history-dominated blend). */
    FLOW_HISTORY
}

/**
 * Per-node duration estimate produced while analyzing a flow graph in topological order.
 */
@Serializable
data class NodeTimeEstimate(
    val nodeId: Long,
    val nodeTitle: String = "",
    val nodeKind: String = "",
    val expectedMs: Long? = null,
    val lowerBoundMs: Long? = null,
    val upperBoundMs: Long? = null,
    val confidence: EstimateConfidence = EstimateConfidence.NONE,
    val source: EstimateSource = EstimateSource.NONE,
    val sampleCount: Int = 0,
    val warnings: List<String> = emptyList()
) {
    /** Whether this node carries a concrete expected duration estimate. */
    val hasEstimate: Boolean
        get() = expectedMs != null && confidence != EstimateConfidence.NONE
}

/**
 * Statistical or composite execution time estimate for a capability or flow.
 *
 * When estimation is disabled or insufficient history exists (`N == 0`), [expectedMs] is `null`,
 * [confidence] is [EstimateConfidence.NONE], and [source] is [EstimateSource.NONE].
 */
@Serializable
data class TimeEstimate(
    val expectedMs: Long? = null,
    val lowerBoundMs: Long? = null,
    val upperBoundMs: Long? = null,
    val confidence: EstimateConfidence = EstimateConfidence.NONE,
    val source: EstimateSource = EstimateSource.NONE,
    val sampleCount: Int = 0,
    val inputBytesTotal: Long? = null,
    val inputItemCount: Int? = null,
    val inputSizeTruncated: Boolean = false,
    val nodeEstimates: List<NodeTimeEstimate> = emptyList(),
    val warnings: List<String> = emptyList()
) {
    /** Whether this estimate contains a usable expected duration. */
    val hasEstimate: Boolean
        get() = expectedMs != null && confidence != EstimateConfidence.NONE

    companion object {
        /**
         * Creates an empty [TimeEstimate] representing the absence of any statistical estimate.
         */
        fun none(
            warnings: List<String> = emptyList(),
            inputBytesTotal: Long? = null,
            inputItemCount: Int? = null,
            inputSizeTruncated: Boolean = false,
            nodeEstimates: List<NodeTimeEstimate> = emptyList()
        ): TimeEstimate = TimeEstimate(
            expectedMs = null,
            lowerBoundMs = null,
            upperBoundMs = null,
            confidence = EstimateConfidence.NONE,
            source = EstimateSource.NONE,
            sampleCount = 0,
            inputBytesTotal = inputBytesTotal,
            inputItemCount = inputItemCount,
            inputSizeTruncated = inputSizeTruncated,
            nodeEstimates = nodeEstimates,
            warnings = warnings
        )
    }
}
