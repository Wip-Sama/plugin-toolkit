package org.wip.plugintoolkit.features.job.logic

import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.EstimateSource
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Computed live ETA snapshot attached to [org.wip.plugintoolkit.features.job.model.JobProgress].
 */
data class LiveEtaSnapshot(
    val estimatedRemainingMs: Long,
    val estimatedTotalMs: Long,
    val confidence: EstimateConfidence
)

/**
 * Pure-Kotlin live ETA blending calculator shared by [JobManager] (single capability jobs)
 * and [FlowEngine] (sequential multi-node flow jobs via [FlowLiveEtaTracker]).
 */
object LiveEtaCalculator {

    /** Minimum determinate progress fraction required before emitting cold-start velocity ETA. */
    const val COLD_START_MIN_PROGRESS: Float = 0.05f

    /** Minimum active elapsed duration (ms) required before emitting cold-start velocity ETA. */
    const val COLD_START_MIN_ELAPSED_MS: Long = 500L

    /** Exponential moving average smoothing factor for cold-start live velocity ETA. */
    const val COLD_START_EMA_ALPHA: Double = 0.35

    private const val COLD_START_MEDIUM_CONFIDENCE_PROGRESS: Float = 0.35f
    private const val LIVE_UPGRADE_PROGRESS_THRESHOLD: Double = 0.50
    private const val LIVE_UPGRADE_ELAPSED_MS: Long = 1_000L
    private const val MIN_POSITIVE_PROGRESS: Double = 1e-6

    /**
     * Computes a smoothly blended live ETA for a single capability or flow node step.
     *
     * - When [priorTotalMs] is present and determinate [progress] is in `(0, 1]`, applies:
     *   `T_rem = (1 - p^2) * max(0, T_prior - t_elapsed) + p^2 * (t_elapsed * (1 - p) / p)`
     *   (evaluated via the algebraically identical, singularity-free form
     *   `(1 - p^2) * max(0, T_prior - t_elapsed) + p * (1 - p) * t_elapsed`).
     * - When [priorTotalMs] is absent (`N == 0`), returns `null` until `progress >= 0.05` and
     *   `activeElapsedMs >= 500ms`, then emits an EMA-smoothed live velocity ETA.
     * - When [progress] is `null` (indeterminate) or `<= 0f`, uses `max(0, T_prior - t_elapsed)`
     *   if [priorTotalMs] is available, or `null` otherwise.
     */
    fun computeSingleStepEta(
        priorTotalMs: Long?,
        priorConfidence: EstimateConfidence = if (priorTotalMs != null) EstimateConfidence.LOW else EstimateConfidence.NONE,
        activeElapsedMs: Long,
        progress: Float?,
        previousSmoothedRemainingMs: Long? = null
    ): LiveEtaSnapshot? {
        val elapsed = activeElapsedMs.coerceAtLeast(0L)
        val sanitizedPrior = priorTotalMs?.coerceAtLeast(0L)
        val finiteProgress = progress?.takeIf { it.isFinite() }

        if (finiteProgress != null && finiteProgress >= 1.0f) {
            return LiveEtaSnapshot(
                estimatedRemainingMs = 0L,
                estimatedTotalMs = elapsed,
                confidence = EstimateConfidence.HIGH
            )
        }

        if (finiteProgress == null || finiteProgress <= 0f) {
            if (sanitizedPrior == null) {
                return null
            }
            val remaining = (sanitizedPrior - elapsed).coerceAtLeast(0L)
            val confidence = priorConfidence.takeIf { it != EstimateConfidence.NONE } ?: EstimateConfidence.LOW
            return LiveEtaSnapshot(
                estimatedRemainingMs = remaining,
                estimatedTotalMs = elapsed + remaining,
                confidence = confidence
            )
        }

        val clampedP = finiteProgress.coerceIn(0f, 1f)
        val p = clampedP.toDouble().coerceAtLeast(MIN_POSITIVE_PROGRESS)

        if (sanitizedPrior != null) {
            val priorRemaining = (sanitizedPrior - elapsed).coerceAtLeast(0L).toDouble()
            val pSquared = p * p
            // Algebraically identical to p^2 * (elapsed * (1 - p) / p), without near-zero division blowup.
            val liveVelocityWeighted = p * (1.0 - p) * elapsed.toDouble()
            val rawBlended = (1.0 - pSquared) * priorRemaining + liveVelocityWeighted
            if (!rawBlended.isFinite()) return null
            val blendedRemaining = rawBlended
                .roundToLong()
                .coerceAtLeast(0L)
            val baseConfidence = priorConfidence.takeIf { it != EstimateConfidence.NONE } ?: EstimateConfidence.LOW
            val confidence = if (
                baseConfidence == EstimateConfidence.LOW &&
                p >= LIVE_UPGRADE_PROGRESS_THRESHOLD &&
                elapsed >= LIVE_UPGRADE_ELAPSED_MS
            ) {
                EstimateConfidence.MEDIUM
            } else {
                baseConfidence
            }
            return LiveEtaSnapshot(
                estimatedRemainingMs = blendedRemaining,
                estimatedTotalMs = elapsed + blendedRemaining,
                confidence = confidence
            )
        }

        // Cold start (no historical prior): gate on progress >= 0.05 AND activeElapsed >= 500ms
        if (clampedP < COLD_START_MIN_PROGRESS || elapsed < COLD_START_MIN_ELAPSED_MS) {
            return null
        }

        val rawVelocityRemaining = (elapsed.toDouble() * (1.0 - p) / p).coerceAtLeast(0.0)
        if (!rawVelocityRemaining.isFinite()) return null
        val smoothedRemaining = if (previousSmoothedRemainingMs != null) {
            val ema = COLD_START_EMA_ALPHA * rawVelocityRemaining +
                (1.0 - COLD_START_EMA_ALPHA) * previousSmoothedRemainingMs.coerceAtLeast(0L).toDouble()
            if (!ema.isFinite()) return null
            ema.roundToLong().coerceAtLeast(0L)
        } else {
            rawVelocityRemaining.roundToLong().coerceAtLeast(0L)
        }
        val confidence = if (clampedP >= COLD_START_MEDIUM_CONFIDENCE_PROGRESS) {
            EstimateConfidence.MEDIUM
        } else {
            EstimateConfidence.LOW
        }
        return LiveEtaSnapshot(
            estimatedRemainingMs = smoothedRemaining,
            estimatedTotalMs = elapsed + smoothedRemaining,
            confidence = confidence
        )
    }
}

/**
 * Live ETA state tracker for a sequential root flow execution.
 *
 * Computes remaining ETA as:
 * `(current active node blended remaining ETA) + (sum of precomputed estimates for remaining unexecuted nodes in topological order)`
 * instead of naive equal-weight `elapsed / mainProgress`.
 */
internal class FlowLiveEtaTracker(
    private val plan: TimeEstimationService.FlowEtaPlan
) {
    private val lock = Any()
    private var currentNodeId: Long? = null
    private var currentNodeStartActiveElapsedMs: Long = 0L
    private var currentNodePriorActiveElapsedMs: Long = 0L
    private var currentNodePreviousSmoothedRemMs: Long? = null
    private val executedNodeIds = mutableSetOf<Long>()
    private val resolvedConditionals = mutableMapOf<Long, Boolean>()
    private val pausedNodeActiveElapsedMs = mutableMapOf<Long, Long>()

    fun initialize(
        alreadyExecutedNodeIds: Set<Long>,
        activeNodeIds: Set<Long> = emptySet(),
        currentJobActiveElapsedMs: Long,
        restoredNodeActiveElapsedMs: Map<Long, Long> = emptyMap()
    ): LiveEtaSnapshot? = synchronized(lock) {
        executedNodeIds.clear()
        executedNodeIds.addAll(alreadyExecutedNodeIds)
        resolvedConditionals.clear()
        pausedNodeActiveElapsedMs.clear()
        for ((nid, ms) in restoredNodeActiveElapsedMs) {
            if (nid !in alreadyExecutedNodeIds && ms > 0L) {
                pausedNodeActiveElapsedMs[nid] = ms
            }
        }
        for ((condId, branchInfo) in plan.conditionalBranchesByNode) {
            if (condId in alreadyExecutedNodeIds) {
                val trueActivated = branchInfo.trueOnlyNodes.any { it in activeNodeIds || it in alreadyExecutedNodeIds }
                val falseActivated = branchInfo.falseOnlyNodes.any { it in activeNodeIds || it in alreadyExecutedNodeIds }
                when {
                    trueActivated && !falseActivated -> resolvedConditionals[condId] = true
                    falseActivated && !trueActivated -> resolvedConditionals[condId] = false
                }
            }
        }
        currentNodeId = null
        currentNodeStartActiveElapsedMs = currentJobActiveElapsedMs.coerceAtLeast(0L)
        currentNodePriorActiveElapsedMs = 0L
        currentNodePreviousSmoothedRemMs = null
        computeCurrentEtaLocked(
            activeNodeProgress = null,
            currentJobActiveElapsedMs = currentJobActiveElapsedMs
        )
    }

    fun onNodeStarted(
        nodeId: Long,
        currentJobActiveElapsedMs: Long,
        priorNodeActiveElapsedMs: Long? = null
    ): LiveEtaSnapshot? = synchronized(lock) {
        val restoredPrior = priorNodeActiveElapsedMs ?: pausedNodeActiveElapsedMs.remove(nodeId) ?: 0L
        currentNodeId = nodeId
        currentNodeStartActiveElapsedMs = currentJobActiveElapsedMs.coerceAtLeast(0L)
        currentNodePriorActiveElapsedMs = restoredPrior.coerceAtLeast(0L)
        currentNodePreviousSmoothedRemMs = null
        computeCurrentEtaLocked(
            activeNodeProgress = null,
            currentJobActiveElapsedMs = currentJobActiveElapsedMs
        )
    }

    /**
     * Captures the cumulative active execution time spent on any in-progress or previously paused
     * nodes so a flow resume restores accurate node-level active elapsed timing without drift.
     */
    fun snapshotNodeActiveElapsedMs(currentJobActiveElapsedMs: Long): Map<Long, Long> = synchronized(lock) {
        val snapshot = pausedNodeActiveElapsedMs.toMutableMap()
        val activeId = currentNodeId
        if (activeId != null && activeId !in executedNodeIds) {
            val jobElapsed = currentJobActiveElapsedMs.coerceAtLeast(0L)
            val totalNodeActive = currentNodePriorActiveElapsedMs +
                (jobElapsed - currentNodeStartActiveElapsedMs).coerceAtLeast(0L)
            if (totalNodeActive > 0L) {
                snapshot[activeId] = totalNodeActive
            }
        }
        snapshot
    }

    fun onConditionalEvaluated(
        conditionalNodeId: Long,
        tookTrueBranch: Boolean
    ) = synchronized(lock) {
        resolvedConditionals[conditionalNodeId] = tookTrueBranch
    }

    fun onNodeCompleted(
        nodeId: Long,
        allExecutedNodeIds: Set<Long>,
        currentJobActiveElapsedMs: Long
    ): LiveEtaSnapshot? = synchronized(lock) {
        executedNodeIds.add(nodeId)
        executedNodeIds.addAll(allExecutedNodeIds)
        pausedNodeActiveElapsedMs.remove(nodeId)
        allExecutedNodeIds.forEach { pausedNodeActiveElapsedMs.remove(it) }
        if (currentNodeId == nodeId) {
            currentNodeId = null
            currentNodePriorActiveElapsedMs = 0L
            currentNodePreviousSmoothedRemMs = null
        }
        computeCurrentEtaLocked(
            activeNodeProgress = null,
            currentJobActiveElapsedMs = currentJobActiveElapsedMs
        )
    }

    fun computeCurrentEta(
        activeNodeProgress: Float?,
        currentJobActiveElapsedMs: Long
    ): LiveEtaSnapshot? = synchronized(lock) {
        computeCurrentEtaLocked(
            activeNodeProgress = activeNodeProgress,
            currentJobActiveElapsedMs = currentJobActiveElapsedMs
        )
    }

    private fun computeCurrentEtaLocked(
        activeNodeProgress: Float?,
        currentJobActiveElapsedMs: Long
    ): LiveEtaSnapshot? {
        val jobElapsed = currentJobActiveElapsedMs.coerceAtLeast(0L)
        val activeId = currentNodeId

        val activeStepEta: LiveEtaSnapshot? = if (activeId != null) {
            val nodeEst = plan.topLevelNodeEstimates[activeId] ?: plan.allIndividualNodeEstimates[activeId]
            val nodeActiveElapsed = currentNodePriorActiveElapsedMs +
                (jobElapsed - currentNodeStartActiveElapsedMs).coerceAtLeast(0L)
            val computed = LiveEtaCalculator.computeSingleStepEta(
                priorTotalMs = nodeEst?.expectedMs,
                priorConfidence = nodeEst?.confidence ?: EstimateConfidence.NONE,
                activeElapsedMs = nodeActiveElapsed,
                progress = activeNodeProgress,
                previousSmoothedRemainingMs = currentNodePreviousSmoothedRemMs
            )
            if (nodeEst?.expectedMs == null && computed != null) {
                currentNodePreviousSmoothedRemMs = computed.estimatedRemainingMs
            }
            computed
        } else {
            null
        }

        // Determine which nodes are hidden inside unexecuted/active controllers or skipped conditional branches.
        // Traverse in topological order so outer controllers always hide inner controllers before inner rules run.
        val hiddenOrSkipped = mutableSetOf<Long>()
        val orderedControllers = buildList {
            for (nid in plan.executionOrder) {
                if (nid in plan.ownedSubgraphByController) add(nid)
            }
            for (nid in plan.ownedSubgraphByController.keys) {
                if (nid !in this) add(nid)
            }
        }
        for (controllerId in orderedControllers) {
            val ownedIds = plan.ownedSubgraphByController[controllerId] ?: continue
            if (controllerId in hiddenOrSkipped) {
                hiddenOrSkipped.addAll(ownedIds)
                continue
            }
            val branchDecision = resolvedConditionals[controllerId]
            if (branchDecision != null) {
                val branchInfo = plan.conditionalBranchesByNode[controllerId]
                if (branchInfo != null) {
                    if (branchDecision) {
                        hiddenOrSkipped.addAll(branchInfo.falseOnlyNodes)
                    } else {
                        hiddenOrSkipped.addAll(branchInfo.trueOnlyNodes)
                    }
                }
            } else {
                // Controller has not resolved its branch (or is a for/while loop):
                // - Before/during controller: controller's own estimate covers ownedIds.
                // - After controller (non-conditional loop, or conditional whose taken branch had no exclusive nodes):
                //   all ownedIds either already executed or were skipped.
                hiddenOrSkipped.addAll(ownedIds)
            }
        }

        var remainingNodesSumMs = 0L
        var remainingNodeCount = 0
        var hasPositiveRemainingNode = false
        var hasUnknownRemainingNode = false
        var remainingConfidence = EstimateConfidence.HIGH

        for (nodeId in plan.executionOrder) {
            if (nodeId == activeId || nodeId in executedNodeIds || nodeId in hiddenOrSkipped) {
                continue
            }
            remainingNodeCount++
            val est = plan.topLevelNodeEstimates[nodeId] ?: plan.allIndividualNodeEstimates[nodeId]
            if (est == null || !est.hasEstimate) {
                hasUnknownRemainingNode = true
            } else {
                val priorSpent = pausedNodeActiveElapsedMs[nodeId] ?: 0L
                val expMs = ((est.expectedMs ?: 0L) - priorSpent).coerceAtLeast(0L)
                remainingNodesSumMs = safeAddEta(remainingNodesSumMs, expMs)
                if (expMs > 0L) {
                    hasPositiveRemainingNode = true
                    remainingConfidence = TimeEstimationService.minConfidence(remainingConfidence, est.confidence)
                }
            }
        }

        if (activeId == null) {
            if (remainingNodeCount == 0) {
                return LiveEtaSnapshot(
                    estimatedRemainingMs = 0L,
                    estimatedTotalMs = jobElapsed,
                    confidence = EstimateConfidence.HIGH
                )
            }
            if (!hasUnknownRemainingNode) {
                val conf = if (hasPositiveRemainingNode) remainingConfidence else EstimateConfidence.HIGH
                return LiveEtaSnapshot(
                    estimatedRemainingMs = remainingNodesSumMs,
                    estimatedTotalMs = safeAddEta(jobElapsed, remainingNodesSumMs),
                    confidence = conf
                )
            }
            return fallbackToWholeFlowPrior(jobElapsed, remainingNodesSumMs)
        }

        if (activeStepEta != null && !hasUnknownRemainingNode) {
            val totalRemaining = safeAddEta(activeStepEta.estimatedRemainingMs, remainingNodesSumMs)
            val combinedConfidence = if (hasPositiveRemainingNode) {
                TimeEstimationService.minConfidence(activeStepEta.confidence, remainingConfidence)
            } else {
                activeStepEta.confidence
            }
            return LiveEtaSnapshot(
                estimatedRemainingMs = totalRemaining,
                estimatedTotalMs = safeAddEta(jobElapsed, totalRemaining),
                confidence = combinedConfidence
            )
        }

        val knownLowerBound = safeAddEta(activeStepEta?.estimatedRemainingMs ?: 0L, remainingNodesSumMs)
        return fallbackToWholeFlowPrior(jobElapsed, knownLowerBound)
    }

    private fun fallbackToWholeFlowPrior(
        jobElapsed: Long,
        knownMinimumRemainingMs: Long
    ): LiveEtaSnapshot? {
        val overall = plan.overallEstimate
        // Only fall back to overallEstimate when it comes from genuine whole-flow historical
        // observations; a partial FLOW_COMPOSITE already omitted the unknown node(s) and would
        // otherwise fabricate a misleading 0ms remaining ETA.
        if (!overall.hasEstimate || overall.source != EstimateSource.FLOW_HISTORY) return null
        val overallPrior = overall.expectedMs ?: return null
        val remaining = max(knownMinimumRemainingMs, (overallPrior - jobElapsed).coerceAtLeast(0L))
        return LiveEtaSnapshot(
            estimatedRemainingMs = remaining,
            estimatedTotalMs = safeAddEta(jobElapsed, remaining),
            confidence = overall.confidence
        )
    }

    private fun safeAddEta(a: Long, b: Long): Long {
        val sum = a + b
        return if (a > 0L && b > 0L && sum < 0L) Long.MAX_VALUE else sum.coerceAtLeast(0L)
    }
}
