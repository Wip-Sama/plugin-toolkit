package org.wip.plugintoolkit.control.model

import kotlinx.serialization.Serializable
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.EstimateSource
import org.wip.plugintoolkit.features.job.model.NodeTimeEstimate
import org.wip.plugintoolkit.features.job.model.TimeEstimate

/**
 * Serializable control-plane representation of a per-node duration estimate within a flow.
 */
@Serializable
data class NodeTimeEstimateDto(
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
)

/**
 * Serializable control-plane representation of a statistical or composite execution time estimate.
 */
@Serializable
data class TimeEstimateDto(
    val expectedMs: Long? = null,
    val lowerBoundMs: Long? = null,
    val upperBoundMs: Long? = null,
    val confidence: EstimateConfidence = EstimateConfidence.NONE,
    val source: EstimateSource = EstimateSource.NONE,
    val sampleCount: Int = 0,
    val inputBytesTotal: Long? = null,
    val inputItemCount: Int? = null,
    val inputSizeTruncated: Boolean = false,
    val nodeEstimates: List<NodeTimeEstimateDto> = emptyList(),
    val warnings: List<String> = emptyList()
)

/**
 * Converts a domain [NodeTimeEstimate] into its transport-level [NodeTimeEstimateDto].
 */
fun NodeTimeEstimate.toDto(): NodeTimeEstimateDto = NodeTimeEstimateDto(
    nodeId = nodeId,
    nodeTitle = nodeTitle,
    nodeKind = nodeKind,
    expectedMs = expectedMs,
    lowerBoundMs = lowerBoundMs,
    upperBoundMs = upperBoundMs,
    confidence = confidence,
    source = source,
    sampleCount = sampleCount,
    warnings = warnings
)

/**
 * Converts a domain [TimeEstimate] into its transport-level [TimeEstimateDto].
 */
fun TimeEstimate.toDto(): TimeEstimateDto = TimeEstimateDto(
    expectedMs = expectedMs,
    lowerBoundMs = lowerBoundMs,
    upperBoundMs = upperBoundMs,
    confidence = confidence,
    source = source,
    sampleCount = sampleCount,
    inputBytesTotal = inputBytesTotal,
    inputItemCount = inputItemCount,
    inputSizeTruncated = inputSizeTruncated,
    nodeEstimates = nodeEstimates.map { it.toDto() },
    warnings = warnings
)
