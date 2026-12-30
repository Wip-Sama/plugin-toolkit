package org.wip.plugintoolkit.features.job.logic

import co.touchlab.kermit.Logger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.DataType
import org.wip.plugintoolkit.api.ParameterMetadata
import org.wip.plugintoolkit.api.ParameterRole
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.api.PrimitiveType
import org.wip.plugintoolkit.core.utils.DefaultSemanticRegistry
import org.wip.plugintoolkit.core.utils.SemanticRegistry
import org.wip.plugintoolkit.features.flows.model.Connection
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.model.Node
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.EstimateSource
import org.wip.plugintoolkit.features.job.model.NodeTimeEstimate
import org.wip.plugintoolkit.features.job.model.TimeEstimate
import org.wip.plugintoolkit.features.job.model.TimingSample
import org.wip.plugintoolkit.features.plugin.logic.PluginLoader
import org.wip.plugintoolkit.features.plugin.logic.PluginManager
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Pure-Kotlin statistical time estimation service for individual capabilities and sequential flows.
 *
 * Honors `settings.jobs.enableTimeEstimation` (returning [EstimateConfidence.NONE] when disabled),
 * performs option-fingerprint fallback (`>= 3` exact samples before falling back to `(targetKey, *)`),
 * applies robust outlier trimming (`> 3 * MAD`), recency-weighted median estimation, Theil-Sen
 * clamped linear regression (`t = a + b * x`, `a >= 0, b >= 0`, `R^2 >= 0.3`), and strictly
 * sequential topological flow composition with cycle/depth guards.
 */
class TimeEstimationService(
    private val timingHistoryRepository: TimingHistoryRepository,
    private val settingsRepository: SettingsRepository,
    private val semanticRegistry: SemanticRegistry = DefaultSemanticRegistry(),
    private val flowResolver: (String) -> Flow? = { null },
    private val pluginManagerProvider: () -> PluginManager? = { null },
    private val pluginManifestProvider: (String) -> PluginManifest? = { pluginId ->
        PluginLoader.getPluginById(pluginId)?.getManifest()?.getOrNull()
    },
    private val pluginEnumsProvider: () -> Map<String, List<String>> = { collectLoadedPluginEnums() }
) {

    /**
     * Estimates execution time for a single capability invocation using bounded input sizing,
     * secret-safe option fingerprinting, and historical timing samples.
     */
    suspend fun estimateCapability(
        pluginId: String,
        capability: Capability,
        parameters: Map<String, JsonElement> = emptyMap(),
        manifest: PluginManifest? = null,
        effectivePluginSettings: Map<String, JsonElement>? = null,
        inputSizeOverride: InputSizeSummary? = null
    ): TimeEstimate {
        if (!isEstimationEnabled()) {
            return TimeEstimate.none()
        }

        val resolvedManifest = manifest ?: pluginManifestProvider(pluginId)
        val resolvedPluginSettings = effectivePluginSettings ?: runCatching {
            pluginManagerProvider()?.loadPluginSettings(pluginId)?.settings
        }.getOrNull().orEmpty()

        val inputSize = inputSizeOverride ?: InputSizeInspector.inspectCapability(
            capability = capability,
            parameters = parameters,
            semanticRegistry = semanticRegistry
        )
        val fingerprint = OptionFingerprintBuilder.buildForCapability(
            capability = capability,
            parameters = parameters,
            manifestSettings = resolvedManifest?.settings,
            effectivePluginSettings = resolvedPluginSettings,
            semanticRegistry = semanticRegistry
        )

        return estimateCapabilityFromKey(
            pluginId = pluginId,
            capabilityName = capability.name,
            optionFingerprint = fingerprint,
            inputSize = inputSize
        )
    }

    /**
     * Estimates execution time for a capability identified by [pluginId] and [capabilityName]
     * given a precomputed [optionFingerprint] and [inputSize].
     */
    fun estimateCapabilityFromKey(
        pluginId: String,
        capabilityName: String,
        optionFingerprint: String? = null,
        inputSize: InputSizeSummary = InputSizeSummary()
    ): TimeEstimate {
        if (!isEstimationEnabled()) {
            return TimeEstimate.none()
        }
        val samples = timingHistoryRepository.getCapabilitySamples(pluginId, capabilityName)
        return estimateFromSamples(
            allSamples = samples,
            optionFingerprint = optionFingerprint,
            inputSize = inputSize,
            isFlowHistory = false
        )
    }

    /**
     * Estimates execution time for [flow] by summing node durations strictly sequentially in
     * topological order (matching [FlowEngine] execution semantics), recursively expanding
     * [Node.SubFlowNode] references with cycle detection and a depth cap of [MAX_SUBFLOW_DEPTH],
     * and combining composite estimates with whole-flow history when available.
     */
    suspend fun estimateFlow(
        flow: Flow,
        parameters: Map<String, JsonElement> = emptyMap(),
        subFlowResolverOverride: ((String) -> Flow?)? = null
    ): TimeEstimate {
        if (!isEstimationEnabled()) {
            return TimeEstimate.none()
        }

        val combinedResolver: (String) -> Flow? = { name ->
            subFlowResolverOverride?.invoke(name) ?: flowResolver(name)
        }

        val analysis = analyzeFlow(
            flow = flow,
            parameters = parameters,
            subFlowResolver = combinedResolver,
            visitedFlowNames = setOf(flow.name),
            depth = 0,
            includeWholeFlowHistory = true
        )
        return analysis.estimate
    }

    /**
     * Analyzes [flow] and returns both the overall [TimeEstimate] and structural metadata
     * (topological order, owned loop/branch subgraphs, per-node estimates) used by
     * [FlowLiveEtaTracker] during live execution.
     */
    internal suspend fun analyzeFlowForLiveEta(
        flow: Flow,
        parameters: Map<String, JsonElement> = emptyMap(),
        subFlowResolverOverride: ((String) -> Flow?)? = null
    ): FlowEtaPlan? {
        if (!isEstimationEnabled()) {
            return null
        }

        val combinedResolver: (String) -> Flow? = { name ->
            subFlowResolverOverride?.invoke(name) ?: flowResolver(name)
        }

        val analysis = analyzeFlow(
            flow = flow,
            parameters = parameters,
            subFlowResolver = combinedResolver,
            visitedFlowNames = setOf(flow.name),
            depth = 0,
            includeWholeFlowHistory = true
        )
        return FlowEtaPlan(
            overallEstimate = analysis.estimate,
            executionOrder = analysis.executionOrder,
            topLevelNodeEstimates = analysis.topLevelNodeEstimates,
            allIndividualNodeEstimates = analysis.allIndividualNodeEstimates,
            ownedSubgraphByController = analysis.ownedSubgraphByController,
            conditionalBranchesByNode = analysis.conditionalBranchesByNode
        )
    }

    /**
     * Core tiered robust statistical estimator over a list of historical [TimingSample]s.
     */
    internal fun estimateFromSamples(
        allSamples: List<TimingSample>,
        optionFingerprint: String?,
        inputSize: InputSizeSummary,
        isFlowHistory: Boolean = false
    ): TimeEstimate {
        if (allSamples.isEmpty()) {
            return TimeEstimate.none(
                inputBytesTotal = inputSize.inputBytesTotal,
                inputItemCount = inputSize.inputItemCount,
                inputSizeTruncated = inputSize.truncated
            )
        }

        val exactSamples = if (optionFingerprint != null) {
            allSamples.filter { it.optionFingerprint == optionFingerprint }
        } else {
            emptyList()
        }

        val usedExactFingerprint = optionFingerprint != null && exactSamples.size >= MIN_EXACT_FINGERPRINT_SAMPLES
        val selectedSamples = if (usedExactFingerprint) exactSamples else allSamples
        val sortedSamples = selectedSamples.sortedBy { it.timestampEpochMs }
        val sampleCount = sortedSamples.size

        val warnings = mutableListOf<String>()
        if (inputSize.truncated) {
            warnings.add("Input size inspection was truncated; falling back to duration median.")
        }

        // Tier 1: Small sample regime (1 <= N < 5)
        if (sampleCount < MIN_REGRESSION_SAMPLES) {
            val filtered = filterDurationOutliers(sortedSamples)
            val weightedValues = buildRecencyWeightedValues(filtered)
            val expected = weightedQuantile(weightedValues, MEDIAN_QUANTILE).coerceAtLeast(0.0)
            val (lower, upper) = computeSmallSampleBounds(weightedValues, expected)
            val source = when {
                isFlowHistory -> EstimateSource.FLOW_HISTORY
                usedExactFingerprint -> EstimateSource.EXACT_MEDIAN
                else -> EstimateSource.TARGET_MEDIAN
            }
            return buildEstimate(
                expected = expected,
                lower = lower,
                upper = upper,
                confidence = EstimateConfidence.LOW,
                source = source,
                sampleCount = sampleCount,
                inputSize = inputSize,
                warnings = warnings
            )
        }

        // Tier 2: N >= 5 — attempt robust Theil-Sen regression when current input size is known and not truncated
        if (!inputSize.truncated) {
            val regressionResult = tryFitSizeRegression(sortedSamples, inputSize)
            if (regressionResult != null) {
                val expected = regressionResult.predictedMs.coerceAtLeast(0.0)
                val halfWidth = max(
                    REGRESSION_SIGMA_MULTIPLIER * regressionResult.residualSigma,
                    expected * MIN_REGRESSION_HALF_WIDTH_RATIO
                )
                val lower = (expected - halfWidth).coerceAtLeast(0.0)
                val upper = max(expected, expected + halfWidth)
                val relDispersion = if (expected > 0.0) regressionResult.residualSigma / expected else 0.0
                val confidence = computeConfidence(
                    sampleCount = regressionResult.inlierCount,
                    relativeDispersion = relDispersion,
                    usedExactFingerprint = usedExactFingerprint,
                    inputSizeTruncated = false,
                    regressionR2 = regressionResult.r2
                )
                val source = when {
                    isFlowHistory -> EstimateSource.FLOW_HISTORY
                    usedExactFingerprint -> EstimateSource.EXACT_REGRESSION
                    else -> EstimateSource.TARGET_REGRESSION
                }
                return buildEstimate(
                    expected = expected,
                    lower = lower,
                    upper = upper,
                    confidence = confidence,
                    source = source,
                    sampleCount = sampleCount,
                    inputSize = inputSize,
                    warnings = warnings
                )
            }
        }

        // Tier 2 Fallback: Trimmed recency-weighted median (R^2 < 0.3, unknown/truncated input size, or zero x-variance)
        val filtered = filterDurationOutliers(sortedSamples)
        val weightedValues = buildRecencyWeightedValues(filtered)
        val expected = weightedQuantile(weightedValues, MEDIAN_QUANTILE).coerceAtLeast(0.0)
        val durations = filtered.map { it.durationMs.toDouble() }
        val sigma = MAD_TO_SIGMA_FACTOR * computeMad(durations)
        val qLow = weightedQuantile(weightedValues, LOWER_QUANTILE)
        val qHigh = weightedQuantile(weightedValues, UPPER_QUANTILE)
        val lower = min(qLow, (expected - MEDIAN_SIGMA_MULTIPLIER * sigma).coerceAtLeast(0.0)).coerceAtLeast(0.0)
        val upper = max(qHigh, expected + MEDIAN_SIGMA_MULTIPLIER * sigma)
        val relDispersion = if (expected > 0.0) sigma / expected else 0.0
        val confidence = computeConfidence(
            sampleCount = filtered.size,
            relativeDispersion = relDispersion,
            usedExactFingerprint = usedExactFingerprint,
            inputSizeTruncated = inputSize.truncated,
            regressionR2 = null
        )
        val source = when {
            isFlowHistory -> EstimateSource.FLOW_HISTORY
            usedExactFingerprint -> EstimateSource.EXACT_MEDIAN
            else -> EstimateSource.TARGET_MEDIAN
        }
        return buildEstimate(
            expected = expected,
            lower = lower,
            upper = upper,
            confidence = confidence,
            source = source,
            sampleCount = sampleCount,
            inputSize = inputSize,
            warnings = warnings
        )
    }

    private suspend fun analyzeFlow(
        flow: Flow,
        parameters: Map<String, JsonElement>,
        subFlowResolver: (String) -> Flow?,
        visitedFlowNames: Set<String>,
        depth: Int,
        includeWholeFlowHistory: Boolean
    ): FlowAnalysisResult {
        val effectiveConnections = flow.getEffectiveConnections()
        val nodesById = flow.nodes.associateBy { it.id }
        val connectionsByTarget = effectiveConnections.groupBy { Pair(it.targetNodeId, it.targetPortId) }
        val connectionsBySource = effectiveConnections.groupBy { Pair(it.sourceNodeId, it.sourcePortId) }

        val executionOrder = computeTopologicalOrder(flow.nodes, effectiveConnections)
        if (executionOrder == null) {
            val warning = "Flow '${flow.name}' contains a cycle and cannot be statically ordered."
            Logger.w { "TimeEstimationService: $warning" }
            return FlowAnalysisResult(
                estimate = TimeEstimate.none(warnings = listOf(warning)),
                executionOrder = emptyList(),
                topLevelNodeEstimates = emptyMap(),
                allIndividualNodeEstimates = emptyMap(),
                ownedSubgraphByController = emptyMap(),
                conditionalBranchesByNode = emptyMap()
            )
        }

        // Pre-identify subgraphs owned by control-flow nodes (`for`, `while`, `conditional`)
        // so inner nodes are estimated inside their controller and never double-counted.
        val ownedSubgraphByController = mutableMapOf<Long, Set<Long>>()
        val conditionalBranchesByNode = mutableMapOf<Long, ConditionalBranchInfo>()
        val ownedNodes = mutableSetOf<Long>()

        for (nodeId in executionOrder) {
            if (nodeId in ownedNodes) continue
            val node = nodesById[nodeId] as? Node.SystemNode ?: continue
            when (node.systemAction.lowercase()) {
                ACTION_FOR, ACTION_WHILE -> {
                    val subflowName = resolveStaticString(
                        node = node,
                        portId = "subflow_name",
                        flow = flow,
                        parameters = parameters,
                        nodesById = nodesById,
                        connectionsByTarget = connectionsByTarget
                    )?.trim().orEmpty()
                    if (subflowName.isEmpty()) {
                        val bodyIds = findInlineLoopBodyNodeIds(node.id, node.systemAction.lowercase(), effectiveConnections)
                        if (bodyIds.isNotEmpty()) {
                            ownedSubgraphByController[node.id] = bodyIds
                            ownedNodes.addAll(bodyIds)
                        }
                    }
                }

                ACTION_CONDITIONAL -> {
                    val branchInfo = findConditionalBranchNodes(node.id, effectiveConnections)
                    val exclusiveNodes = branchInfo.trueOnlyNodes + branchInfo.falseOnlyNodes
                    if (exclusiveNodes.isNotEmpty()) {
                        ownedSubgraphByController[node.id] = exclusiveNodes
                        conditionalBranchesByNode[node.id] = branchInfo
                        ownedNodes.addAll(exclusiveNodes)
                    } else {
                        conditionalBranchesByNode[node.id] = branchInfo
                    }
                }
            }
        }

        // Evaluate individual estimates for conditional exclusive nodes too, so live ETA can
        // switch to the actual taken branch once a conditional resolves at runtime.
        val allIndividualNodeEstimates = mutableMapOf<Long, NodeTimeEstimate>()
        val topLevelNodeEstimates = mutableMapOf<Long, NodeTimeEstimate>()
        val orderedNodeEstimates = mutableListOf<NodeTimeEstimate>()
        val warnings = mutableListOf<String>()

        var hasUncertainOrDynamicNode = false
        var hasConditionalNode = false
        var hasMissingCapabilityHistory = false

        for (nodeId in executionOrder) {
            if (nodeId in ownedNodes) continue
            val node = nodesById[nodeId] ?: continue

            val nodeEst = estimateSingleFlowNode(
                node = node,
                flow = flow,
                parameters = parameters,
                nodesById = nodesById,
                effectiveConnections = effectiveConnections,
                connectionsByTarget = connectionsByTarget,
                connectionsBySource = connectionsBySource,
                executionOrder = executionOrder,
                ownedSubgraphByController = ownedSubgraphByController,
                conditionalBranchesByNode = conditionalBranchesByNode,
                allIndividualNodeEstimates = allIndividualNodeEstimates,
                subFlowResolver = subFlowResolver,
                visitedFlowNames = visitedFlowNames,
                depth = depth
            )

            topLevelNodeEstimates[node.id] = nodeEst.nodeEstimate
            allIndividualNodeEstimates[node.id] = nodeEst.nodeEstimate
            orderedNodeEstimates.add(nodeEst.nodeEstimate)
            warnings.addAll(nodeEst.nodeEstimate.warnings)
            if (nodeEst.isDynamicOrUncertain) hasUncertainOrDynamicNode = true
            if (nodeEst.isConditional) hasConditionalNode = true
            if (!nodeEst.nodeEstimate.hasEstimate) hasMissingCapabilityHistory = true
        }

        val distinctWarnings = warnings.distinct()
        val compositeEstimate = aggregateSequentialNodeEstimates(
            nodeEstimates = orderedNodeEstimates,
            hasUncertainOrDynamicNode = hasUncertainOrDynamicNode,
            hasMissingNode = hasMissingCapabilityHistory,
            warnings = distinctWarnings
        )

        if (!includeWholeFlowHistory) {
            return FlowAnalysisResult(
                estimate = compositeEstimate,
                executionOrder = executionOrder,
                topLevelNodeEstimates = topLevelNodeEstimates,
                allIndividualNodeEstimates = allIndividualNodeEstimates,
                ownedSubgraphByController = ownedSubgraphByController,
                conditionalBranchesByNode = conditionalBranchesByNode
            )
        }

        // Query whole-flow historical samples and combine with composite estimate when appropriate
        val flowSamples = timingHistoryRepository.getFlowSamples(flow.name)
        val flowHistoryEstimate = if (flowSamples.isNotEmpty()) {
            val flowInputSize = InputSizeInspector.inspectFlow(
                flow = flow,
                parameters = parameters,
                semanticRegistry = semanticRegistry,
                subFlowResolver = subFlowResolver
            )
            val manifestsByPluginId = mutableMapOf<String, PluginManifest>()
            val pluginSettingsByPluginId = mutableMapOf<String, Map<String, JsonElement>>()
            collectFlowPluginMetadata(
                flow = flow,
                subFlowResolver = subFlowResolver,
                visited = mutableSetOf(),
                manifestsOut = manifestsByPluginId,
                settingsOut = pluginSettingsByPluginId
            )
            val flowFingerprint = OptionFingerprintBuilder.buildForFlow(
                flow = flow,
                parameters = parameters,
                manifestsByPluginId = manifestsByPluginId,
                pluginSettingsByPluginId = pluginSettingsByPluginId,
                semanticRegistry = semanticRegistry,
                subFlowResolver = subFlowResolver
            )
            estimateFromSamples(
                allSamples = flowSamples,
                optionFingerprint = flowFingerprint,
                inputSize = flowInputSize,
                isFlowHistory = true
            )
        } else {
            TimeEstimate.none()
        }

        val finalEstimate = combineCompositeWithFlowHistory(
            composite = compositeEstimate,
            flowHistory = flowHistoryEstimate,
            orderedNodeEstimates = orderedNodeEstimates,
            hasUncertainOrDynamicNode = hasUncertainOrDynamicNode,
            hasConditionalNode = hasConditionalNode,
            hasMissingCapabilityHistory = hasMissingCapabilityHistory,
            warnings = distinctWarnings
        )

        return FlowAnalysisResult(
            estimate = finalEstimate,
            executionOrder = executionOrder,
            topLevelNodeEstimates = topLevelNodeEstimates,
            allIndividualNodeEstimates = allIndividualNodeEstimates,
            ownedSubgraphByController = ownedSubgraphByController,
            conditionalBranchesByNode = conditionalBranchesByNode
        )
    }

    private suspend fun estimateSingleFlowNode(
        node: Node,
        flow: Flow,
        parameters: Map<String, JsonElement>,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        connectionsByTarget: Map<Pair<Long, String>, List<Connection>>,
        connectionsBySource: Map<Pair<Long, String>, List<Connection>>,
        executionOrder: List<Long>,
        ownedSubgraphByController: MutableMap<Long, Set<Long>>,
        conditionalBranchesByNode: MutableMap<Long, ConditionalBranchInfo>,
        allIndividualNodeEstimates: MutableMap<Long, NodeTimeEstimate>,
        subFlowResolver: (String) -> Flow?,
        visitedFlowNames: Set<String>,
        depth: Int
    ): NodeEstimationOutcome {
        return when (node) {
            is Node.FlowInputNode -> NodeEstimationOutcome(
                zeroDeterministicNodeEstimate(node, "flow_input")
            )

            is Node.FlowOutputNode -> NodeEstimationOutcome(
                zeroDeterministicNodeEstimate(node, "flow_output")
            )

            is Node.CapabilityNode -> {
                val resolved = resolveCapabilityNodeStaticParameters(
                    node = node,
                    flow = flow,
                    parameters = parameters,
                    nodesById = nodesById,
                    connectionsByTarget = connectionsByTarget
                )
                val capEstimate = if (resolved.hasDynamicOptionParameter) {
                    val inputSize = InputSizeInspector.inspectCapability(
                        capability = node.capability,
                        parameters = resolved.parameters,
                        semanticRegistry = semanticRegistry
                    )
                    estimateCapabilityFromKey(
                        pluginId = node.pluginInfo.id,
                        capabilityName = node.capability.name,
                        optionFingerprint = null,
                        inputSize = inputSize
                    )
                } else {
                    estimateCapability(
                        pluginId = node.pluginInfo.id,
                        capability = node.capability,
                        parameters = resolved.parameters
                    )
                }
                NodeEstimationOutcome(
                    nodeEstimate = NodeTimeEstimate(
                        nodeId = node.id,
                        nodeTitle = node.title.ifBlank { node.capability.name },
                        nodeKind = "capability",
                        expectedMs = capEstimate.expectedMs,
                        lowerBoundMs = capEstimate.lowerBoundMs,
                        upperBoundMs = capEstimate.upperBoundMs,
                        confidence = capEstimate.confidence,
                        source = capEstimate.source,
                        sampleCount = capEstimate.sampleCount,
                        warnings = capEstimate.warnings
                    )
                )
            }

            is Node.SubFlowNode -> estimateSubFlowNode(
                node = node,
                flow = flow,
                parameters = parameters,
                nodesById = nodesById,
                connectionsByTarget = connectionsByTarget,
                subFlowResolver = subFlowResolver,
                visitedFlowNames = visitedFlowNames,
                depth = depth
            )

            is Node.SystemNode -> estimateSystemNode(
                node = node,
                flow = flow,
                parameters = parameters,
                nodesById = nodesById,
                effectiveConnections = effectiveConnections,
                connectionsByTarget = connectionsByTarget,
                connectionsBySource = connectionsBySource,
                executionOrder = executionOrder,
                ownedSubgraphByController = ownedSubgraphByController,
                conditionalBranchesByNode = conditionalBranchesByNode,
                allIndividualNodeEstimates = allIndividualNodeEstimates,
                subFlowResolver = subFlowResolver,
                visitedFlowNames = visitedFlowNames,
                depth = depth
            )
        }
    }

    private suspend fun estimateSubFlowNode(
        node: Node.SubFlowNode,
        flow: Flow,
        parameters: Map<String, JsonElement>,
        nodesById: Map<Long, Node>,
        connectionsByTarget: Map<Pair<Long, String>, List<Connection>>,
        subFlowResolver: (String) -> Flow?,
        visitedFlowNames: Set<String>,
        depth: Int
    ): NodeEstimationOutcome {
        val title = node.title.ifBlank { node.flowName }
        if (node.flowName in visitedFlowNames) {
            val warning = "Cycle detected while expanding subflow '${node.flowName}'."
            Logger.w { "TimeEstimationService: $warning" }
            return NodeEstimationOutcome(
                nodeEstimate = NodeTimeEstimate(
                    nodeId = node.id,
                    nodeTitle = title,
                    nodeKind = "subflow",
                    confidence = EstimateConfidence.NONE,
                    source = EstimateSource.NONE,
                    warnings = listOf(warning)
                ),
                isDynamicOrUncertain = true
            )
        }
        if (depth >= MAX_SUBFLOW_DEPTH) {
            val warning = "Subflow recursion depth limit ($MAX_SUBFLOW_DEPTH) exceeded at '${node.flowName}'."
            Logger.w { "TimeEstimationService: $warning" }
            return NodeEstimationOutcome(
                nodeEstimate = NodeTimeEstimate(
                    nodeId = node.id,
                    nodeTitle = title,
                    nodeKind = "subflow",
                    confidence = EstimateConfidence.NONE,
                    source = EstimateSource.NONE,
                    warnings = listOf(warning)
                ),
                isDynamicOrUncertain = true
            )
        }

        val subFlow = subFlowResolver(node.flowName)
        if (subFlow == null) {
            val warning = "Subflow '${node.flowName}' could not be resolved for time estimation."
            return NodeEstimationOutcome(
                nodeEstimate = NodeTimeEstimate(
                    nodeId = node.id,
                    nodeTitle = title,
                    nodeKind = "subflow",
                    confidence = EstimateConfidence.NONE,
                    source = EstimateSource.NONE,
                    warnings = listOf(warning)
                ),
                isDynamicOrUncertain = true
            )
        }

        val subParams = mutableMapOf<String, JsonElement>()
        for (port in node.inputs) {
            val mapping = node.inputMappings.find { it.portId == port.id } ?: continue
            val resolved = resolveStaticPortValue(
                node = node,
                portId = port.id,
                flow = flow,
                parameters = parameters,
                nodesById = nodesById,
                connectionsByTarget = connectionsByTarget
            )
            if (resolved is StaticValue.Known && resolved.value != null) {
                subParams["${mapping.boundaryNodeId}"] = toJsonElement(resolved.value)
            }
        }

        val subAnalysis = analyzeFlow(
            flow = subFlow,
            parameters = subParams,
            subFlowResolver = subFlowResolver,
            visitedFlowNames = visitedFlowNames + node.flowName,
            depth = depth + 1,
            includeWholeFlowHistory = true
        )
        val est = subAnalysis.estimate
        return NodeEstimationOutcome(
            nodeEstimate = NodeTimeEstimate(
                nodeId = node.id,
                nodeTitle = title,
                nodeKind = "subflow",
                expectedMs = est.expectedMs,
                lowerBoundMs = est.lowerBoundMs,
                upperBoundMs = est.upperBoundMs,
                confidence = est.confidence,
                source = est.source,
                sampleCount = est.sampleCount,
                warnings = est.warnings
            ),
            isDynamicOrUncertain = est.confidence == EstimateConfidence.LOW || !est.hasEstimate
        )
    }

    private suspend fun estimateSystemNode(
        node: Node.SystemNode,
        flow: Flow,
        parameters: Map<String, JsonElement>,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        connectionsByTarget: Map<Pair<Long, String>, List<Connection>>,
        connectionsBySource: Map<Pair<Long, String>, List<Connection>>,
        executionOrder: List<Long>,
        ownedSubgraphByController: MutableMap<Long, Set<Long>>,
        conditionalBranchesByNode: MutableMap<Long, ConditionalBranchInfo>,
        allIndividualNodeEstimates: MutableMap<Long, NodeTimeEstimate>,
        subFlowResolver: (String) -> Flow?,
        visitedFlowNames: Set<String>,
        depth: Int
    ): NodeEstimationOutcome {
        val actionLower = node.systemAction.lowercase()
        val title = node.title.ifBlank { node.systemAction }

        return when (actionLower) {
            ACTION_DELAY -> estimateDelayNode(node, title, flow, parameters, nodesById, connectionsByTarget)

            in FILE_IO_SYSTEM_ACTIONS -> {
                val samples = timingHistoryRepository.getCapabilitySamples(SYSTEM_PLUGIN_ID, actionLower)
                if (samples.isEmpty()) {
                    NodeEstimationOutcome(zeroDeterministicNodeEstimate(node, "system:$actionLower"))
                } else {
                    val est = estimateFromSamples(
                        allSamples = samples,
                        optionFingerprint = null,
                        inputSize = InputSizeSummary(),
                        isFlowHistory = false
                    )
                    NodeEstimationOutcome(
                        NodeTimeEstimate(
                            nodeId = node.id,
                            nodeTitle = title,
                            nodeKind = "system:$actionLower",
                            expectedMs = est.expectedMs,
                            lowerBoundMs = est.lowerBoundMs,
                            upperBoundMs = est.upperBoundMs,
                            confidence = est.confidence,
                            source = est.source,
                            sampleCount = est.sampleCount,
                            warnings = est.warnings
                        )
                    )
                }
            }

            ACTION_FOR -> estimateForLoopNode(
                node = node,
                title = title,
                flow = flow,
                parameters = parameters,
                nodesById = nodesById,
                effectiveConnections = effectiveConnections,
                connectionsByTarget = connectionsByTarget,
                connectionsBySource = connectionsBySource,
                executionOrder = executionOrder,
                ownedSubgraphByController = ownedSubgraphByController,
                conditionalBranchesByNode = conditionalBranchesByNode,
                allIndividualNodeEstimates = allIndividualNodeEstimates,
                subFlowResolver = subFlowResolver,
                visitedFlowNames = visitedFlowNames,
                depth = depth
            )

            ACTION_WHILE -> estimateWhileLoopNode(
                node = node,
                title = title,
                flow = flow,
                parameters = parameters,
                nodesById = nodesById,
                effectiveConnections = effectiveConnections,
                connectionsByTarget = connectionsByTarget,
                connectionsBySource = connectionsBySource,
                executionOrder = executionOrder,
                ownedSubgraphByController = ownedSubgraphByController,
                conditionalBranchesByNode = conditionalBranchesByNode,
                allIndividualNodeEstimates = allIndividualNodeEstimates,
                subFlowResolver = subFlowResolver,
                visitedFlowNames = visitedFlowNames,
                depth = depth
            )

            ACTION_CONDITIONAL -> estimateConditionalNode(
                node = node,
                title = title,
                flow = flow,
                parameters = parameters,
                nodesById = nodesById,
                effectiveConnections = effectiveConnections,
                connectionsByTarget = connectionsByTarget,
                connectionsBySource = connectionsBySource,
                executionOrder = executionOrder,
                ownedSubgraphByController = ownedSubgraphByController,
                conditionalBranchesByNode = conditionalBranchesByNode,
                allIndividualNodeEstimates = allIndividualNodeEstimates,
                subFlowResolver = subFlowResolver,
                visitedFlowNames = visitedFlowNames,
                depth = depth
            )

            else -> NodeEstimationOutcome(zeroDeterministicNodeEstimate(node, "system:$actionLower"))
        }
    }

    private fun estimateDelayNode(
        node: Node.SystemNode,
        title: String,
        flow: Flow,
        parameters: Map<String, JsonElement>,
        nodesById: Map<Long, Node>,
        connectionsByTarget: Map<Pair<Long, String>, List<Connection>>
    ): NodeEstimationOutcome {
        val resolved = resolveStaticPortValue(
            node = node,
            portId = "duration",
            flow = flow,
            parameters = parameters,
            nodesById = nodesById,
            connectionsByTarget = connectionsByTarget,
            fallbackDefault = DEFAULT_DELAY_MS
        )
        return when (resolved) {
            is StaticValue.Known -> {
                val durationMs = parseLongOrNull(resolved.value)?.coerceAtLeast(0L) ?: DEFAULT_DELAY_MS
                NodeEstimationOutcome(
                    NodeTimeEstimate(
                        nodeId = node.id,
                        nodeTitle = title,
                        nodeKind = "system:delay",
                        expectedMs = durationMs,
                        lowerBoundMs = durationMs,
                        upperBoundMs = durationMs,
                        confidence = EstimateConfidence.HIGH,
                        source = EstimateSource.DETERMINISTIC
                    )
                )
            }

            StaticValue.Dynamic -> {
                val warning = "Delay node '$title' receives dynamic duration; defaulting to ${DEFAULT_DELAY_MS}ms."
                NodeEstimationOutcome(
                    nodeEstimate = NodeTimeEstimate(
                        nodeId = node.id,
                        nodeTitle = title,
                        nodeKind = "system:delay",
                        expectedMs = DEFAULT_DELAY_MS,
                        lowerBoundMs = 0L,
                        upperBoundMs = DEFAULT_DELAY_MS * DYNAMIC_LOOP_UPPER_MULTIPLIER,
                        confidence = EstimateConfidence.LOW,
                        source = EstimateSource.DETERMINISTIC,
                        warnings = listOf(warning)
                    ),
                    isDynamicOrUncertain = true
                )
            }
        }
    }

    private suspend fun estimateForLoopNode(
        node: Node.SystemNode,
        title: String,
        flow: Flow,
        parameters: Map<String, JsonElement>,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        connectionsByTarget: Map<Pair<Long, String>, List<Connection>>,
        connectionsBySource: Map<Pair<Long, String>, List<Connection>>,
        executionOrder: List<Long>,
        ownedSubgraphByController: MutableMap<Long, Set<Long>>,
        conditionalBranchesByNode: MutableMap<Long, ConditionalBranchInfo>,
        allIndividualNodeEstimates: MutableMap<Long, NodeTimeEstimate>,
        subFlowResolver: (String) -> Flow?,
        visitedFlowNames: Set<String>,
        depth: Int
    ): NodeEstimationOutcome {
        val subflowName = resolveStaticString(
            node = node,
            portId = "subflow_name",
            flow = flow,
            parameters = parameters,
            nodesById = nodesById,
            connectionsByTarget = connectionsByTarget
        )?.trim().orEmpty()

        val bodyEstimate: TimeEstimate
        val iterationCount: Int?

        if (subflowName.isNotEmpty()) {
            iterationCount = resolveStaticRangeCount(node, flow, parameters, nodesById, connectionsByTarget)
            bodyEstimate = estimateReferencedLoopSubflow(
                subflowName = subflowName,
                subFlowResolver = subFlowResolver,
                visitedFlowNames = visitedFlowNames,
                depth = depth
            )
        } else {
            iterationCount = resolveInlineForIterationCount(node, flow, parameters, nodesById, connectionsByTarget)
            val bodyNodeIds = ownedSubgraphByController[node.id].orEmpty()
            bodyEstimate = if (bodyNodeIds.isEmpty()) {
                TimeEstimate(
                    expectedMs = 0L,
                    lowerBoundMs = 0L,
                    upperBoundMs = 0L,
                    confidence = EstimateConfidence.HIGH,
                    source = EstimateSource.DETERMINISTIC
                )
            } else {
                estimateSubgraphSequentially(
                    subgraphNodeIds = bodyNodeIds,
                    flow = flow,
                    parameters = parameters,
                    nodesById = nodesById,
                    effectiveConnections = effectiveConnections,
                    connectionsByTarget = connectionsByTarget,
                    connectionsBySource = connectionsBySource,
                    executionOrder = executionOrder,
                    ownedSubgraphByController = ownedSubgraphByController,
                    conditionalBranchesByNode = conditionalBranchesByNode,
                    allIndividualNodeEstimates = allIndividualNodeEstimates,
                    subFlowResolver = subFlowResolver,
                    visitedFlowNames = visitedFlowNames,
                    depth = depth
                )
            }
        }

        if (iterationCount != null) {
            if (iterationCount == 0) {
                return NodeEstimationOutcome(zeroDeterministicNodeEstimate(node, "system:for"))
            }
            if (!bodyEstimate.hasEstimate) {
                val warnings = bodyEstimate.warnings + "For loop '$title' body lacks timing history."
                return NodeEstimationOutcome(
                    nodeEstimate = NodeTimeEstimate(
                        nodeId = node.id,
                        nodeTitle = title,
                        nodeKind = "system:for",
                        confidence = EstimateConfidence.NONE,
                        source = EstimateSource.NONE,
                        warnings = warnings.distinct()
                    ),
                    isDynamicOrUncertain = true
                )
            }
            val expected = safeMultiply(bodyEstimate.expectedMs ?: 0L, iterationCount.toLong())
            val lower = safeMultiply(bodyEstimate.lowerBoundMs ?: expected, iterationCount.toLong())
            val upper = safeMultiply(bodyEstimate.upperBoundMs ?: expected, iterationCount.toLong())
            return NodeEstimationOutcome(
                nodeEstimate = NodeTimeEstimate(
                    nodeId = node.id,
                    nodeTitle = title,
                    nodeKind = "system:for",
                    expectedMs = expected,
                    lowerBoundMs = lower,
                    upperBoundMs = upper,
                    confidence = bodyEstimate.confidence,
                    source = if (bodyEstimate.source == EstimateSource.DETERMINISTIC) {
                        EstimateSource.DETERMINISTIC
                    } else {
                        EstimateSource.FLOW_COMPOSITE
                    },
                    sampleCount = bodyEstimate.sampleCount,
                    warnings = bodyEstimate.warnings
                ),
                isDynamicOrUncertain = bodyEstimate.confidence == EstimateConfidence.LOW
            )
        }

        // Dynamic/wired iteration count
        val warning = "For loop '$title' has a dynamic iteration count; estimate relies on flow history or single-iteration heuristic."
        val combinedWarnings = (bodyEstimate.warnings + warning).distinct()
        return if (bodyEstimate.hasEstimate && (bodyEstimate.expectedMs ?: 0L) > 0L) {
            val singleExpected = bodyEstimate.expectedMs ?: 0L
            val singleUpper = bodyEstimate.upperBoundMs ?: singleExpected
            NodeEstimationOutcome(
                nodeEstimate = NodeTimeEstimate(
                    nodeId = node.id,
                    nodeTitle = title,
                    nodeKind = "system:for",
                    expectedMs = singleExpected,
                    lowerBoundMs = 0L,
                    upperBoundMs = safeMultiply(max(singleExpected, singleUpper), DYNAMIC_LOOP_UPPER_MULTIPLIER),
                    confidence = EstimateConfidence.LOW,
                    source = EstimateSource.FLOW_COMPOSITE,
                    sampleCount = bodyEstimate.sampleCount,
                    warnings = combinedWarnings
                ),
                isDynamicOrUncertain = true
            )
        } else {
            NodeEstimationOutcome(
                nodeEstimate = NodeTimeEstimate(
                    nodeId = node.id,
                    nodeTitle = title,
                    nodeKind = "system:for",
                    confidence = EstimateConfidence.NONE,
                    source = EstimateSource.NONE,
                    warnings = combinedWarnings
                ),
                isDynamicOrUncertain = true
            )
        }
    }

    private suspend fun estimateWhileLoopNode(
        node: Node.SystemNode,
        title: String,
        flow: Flow,
        parameters: Map<String, JsonElement>,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        connectionsByTarget: Map<Pair<Long, String>, List<Connection>>,
        connectionsBySource: Map<Pair<Long, String>, List<Connection>>,
        executionOrder: List<Long>,
        ownedSubgraphByController: MutableMap<Long, Set<Long>>,
        conditionalBranchesByNode: MutableMap<Long, ConditionalBranchInfo>,
        allIndividualNodeEstimates: MutableMap<Long, NodeTimeEstimate>,
        subFlowResolver: (String) -> Flow?,
        visitedFlowNames: Set<String>,
        depth: Int
    ): NodeEstimationOutcome {
        val condResolved = resolveStaticPortValue(
            node = node,
            portId = "condition",
            flow = flow,
            parameters = parameters,
            nodesById = nodesById,
            connectionsByTarget = connectionsByTarget,
            fallbackDefault = true
        )
        if (condResolved is StaticValue.Known && !parseBoolean(condResolved.value, defaultValue = true)) {
            return NodeEstimationOutcome(zeroDeterministicNodeEstimate(node, "system:while"))
        }

        val subflowName = resolveStaticString(
            node = node,
            portId = "subflow_name",
            flow = flow,
            parameters = parameters,
            nodesById = nodesById,
            connectionsByTarget = connectionsByTarget
        )?.trim().orEmpty()

        val bodyEstimate = if (subflowName.isNotEmpty()) {
            estimateReferencedLoopSubflow(
                subflowName = subflowName,
                subFlowResolver = subFlowResolver,
                visitedFlowNames = visitedFlowNames,
                depth = depth
            )
        } else {
            val bodyNodeIds = ownedSubgraphByController[node.id].orEmpty()
            if (bodyNodeIds.isEmpty()) {
                TimeEstimate.none()
            } else {
                estimateSubgraphSequentially(
                    subgraphNodeIds = bodyNodeIds,
                    flow = flow,
                    parameters = parameters,
                    nodesById = nodesById,
                    effectiveConnections = effectiveConnections,
                    connectionsByTarget = connectionsByTarget,
                    connectionsBySource = connectionsBySource,
                    executionOrder = executionOrder,
                    ownedSubgraphByController = ownedSubgraphByController,
                    conditionalBranchesByNode = conditionalBranchesByNode,
                    allIndividualNodeEstimates = allIndividualNodeEstimates,
                    subFlowResolver = subFlowResolver,
                    visitedFlowNames = visitedFlowNames,
                    depth = depth
                )
            }
        }

        val warning = "While loop '$title' has runtime-dependent iterations; estimate relies on whole-flow history."
        val combinedWarnings = (bodyEstimate.warnings + warning).distinct()
        return if (bodyEstimate.hasEstimate && (bodyEstimate.expectedMs ?: 0L) > 0L) {
            val singleExpected = bodyEstimate.expectedMs ?: 0L
            val singleUpper = bodyEstimate.upperBoundMs ?: singleExpected
            NodeEstimationOutcome(
                nodeEstimate = NodeTimeEstimate(
                    nodeId = node.id,
                    nodeTitle = title,
                    nodeKind = "system:while",
                    expectedMs = singleExpected,
                    lowerBoundMs = 0L,
                    upperBoundMs = safeMultiply(max(singleExpected, singleUpper), DYNAMIC_LOOP_UPPER_MULTIPLIER),
                    confidence = EstimateConfidence.LOW,
                    source = EstimateSource.FLOW_COMPOSITE,
                    sampleCount = bodyEstimate.sampleCount,
                    warnings = combinedWarnings
                ),
                isDynamicOrUncertain = true
            )
        } else {
            NodeEstimationOutcome(
                nodeEstimate = NodeTimeEstimate(
                    nodeId = node.id,
                    nodeTitle = title,
                    nodeKind = "system:while",
                    confidence = EstimateConfidence.NONE,
                    source = EstimateSource.NONE,
                    warnings = combinedWarnings
                ),
                isDynamicOrUncertain = true
            )
        }
    }

    private suspend fun estimateConditionalNode(
        node: Node.SystemNode,
        title: String,
        flow: Flow,
        parameters: Map<String, JsonElement>,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        connectionsByTarget: Map<Pair<Long, String>, List<Connection>>,
        connectionsBySource: Map<Pair<Long, String>, List<Connection>>,
        executionOrder: List<Long>,
        ownedSubgraphByController: MutableMap<Long, Set<Long>>,
        conditionalBranchesByNode: MutableMap<Long, ConditionalBranchInfo>,
        allIndividualNodeEstimates: MutableMap<Long, NodeTimeEstimate>,
        subFlowResolver: (String) -> Flow?,
        visitedFlowNames: Set<String>,
        depth: Int
    ): NodeEstimationOutcome {
        val branchInfo = conditionalBranchesByNode[node.id] ?: ConditionalBranchInfo(emptySet(), emptySet())

        val trueEstimate = if (branchInfo.trueOnlyNodes.isEmpty()) {
            TimeEstimate(
                expectedMs = 0L,
                lowerBoundMs = 0L,
                upperBoundMs = 0L,
                confidence = EstimateConfidence.HIGH,
                source = EstimateSource.DETERMINISTIC
            )
        } else {
            estimateSubgraphSequentially(
                subgraphNodeIds = branchInfo.trueOnlyNodes,
                flow = flow,
                parameters = parameters,
                nodesById = nodesById,
                effectiveConnections = effectiveConnections,
                connectionsByTarget = connectionsByTarget,
                connectionsBySource = connectionsBySource,
                executionOrder = executionOrder,
                ownedSubgraphByController = ownedSubgraphByController,
                conditionalBranchesByNode = conditionalBranchesByNode,
                allIndividualNodeEstimates = allIndividualNodeEstimates,
                subFlowResolver = subFlowResolver,
                visitedFlowNames = visitedFlowNames,
                depth = depth
            )
        }

        val falseEstimate = if (branchInfo.falseOnlyNodes.isEmpty()) {
            TimeEstimate(
                expectedMs = 0L,
                lowerBoundMs = 0L,
                upperBoundMs = 0L,
                confidence = EstimateConfidence.HIGH,
                source = EstimateSource.DETERMINISTIC
            )
        } else {
            estimateSubgraphSequentially(
                subgraphNodeIds = branchInfo.falseOnlyNodes,
                flow = flow,
                parameters = parameters,
                nodesById = nodesById,
                effectiveConnections = effectiveConnections,
                connectionsByTarget = connectionsByTarget,
                connectionsBySource = connectionsBySource,
                executionOrder = executionOrder,
                ownedSubgraphByController = ownedSubgraphByController,
                conditionalBranchesByNode = conditionalBranchesByNode,
                allIndividualNodeEstimates = allIndividualNodeEstimates,
                subFlowResolver = subFlowResolver,
                visitedFlowNames = visitedFlowNames,
                depth = depth
            )
        }

        val warnings = (trueEstimate.warnings + falseEstimate.warnings).toMutableList()
        if (!trueEstimate.hasEstimate && !falseEstimate.hasEstimate) {
            return NodeEstimationOutcome(
                nodeEstimate = NodeTimeEstimate(
                    nodeId = node.id,
                    nodeTitle = title,
                    nodeKind = "system:conditional",
                    confidence = EstimateConfidence.NONE,
                    source = EstimateSource.NONE,
                    warnings = warnings.distinct()
                ),
                isDynamicOrUncertain = true,
                isConditional = true
            )
        }

        if (!trueEstimate.hasEstimate || !falseEstimate.hasEstimate) {
            val known = if (trueEstimate.hasEstimate) trueEstimate else falseEstimate
            val missingLabel = if (!trueEstimate.hasEstimate) "true" else "false"
            warnings.add("Conditional '$title' $missingLabel branch lacks timing history.")
            val knownExpected = known.expectedMs ?: 0L
            return NodeEstimationOutcome(
                nodeEstimate = NodeTimeEstimate(
                    nodeId = node.id,
                    nodeTitle = title,
                    nodeKind = "system:conditional",
                    expectedMs = knownExpected,
                    lowerBoundMs = 0L,
                    upperBoundMs = known.upperBoundMs ?: knownExpected,
                    confidence = EstimateConfidence.LOW,
                    source = EstimateSource.FLOW_COMPOSITE,
                    sampleCount = known.sampleCount,
                    warnings = warnings.distinct()
                ),
                isDynamicOrUncertain = true,
                isConditional = true
            )
        }

        val trueExp = trueEstimate.expectedMs ?: 0L
        val falseExp = falseEstimate.expectedMs ?: 0L
        val trueLow = trueEstimate.lowerBoundMs ?: trueExp
        val falseLow = falseEstimate.lowerBoundMs ?: falseExp
        val trueHigh = trueEstimate.upperBoundMs ?: trueExp
        val falseHigh = falseEstimate.upperBoundMs ?: falseExp

        val lower = min(trueLow, falseLow)
        val upper = max(trueHigh, falseHigh)
        val midpoint = ((trueExp.toDouble() + falseExp.toDouble()) / 2.0).roundToLong()

        val minBranchConf = minConfidence(trueEstimate.confidence, falseEstimate.confidence)
        val conf = if (trueExp == falseExp && lower == upper) {
            minBranchConf
        } else {
            minConfidence(minBranchConf, EstimateConfidence.MEDIUM)
        }
        val source = if (
            trueEstimate.source == EstimateSource.DETERMINISTIC &&
            falseEstimate.source == EstimateSource.DETERMINISTIC &&
            trueExp == falseExp
        ) {
            EstimateSource.DETERMINISTIC
        } else {
            EstimateSource.FLOW_COMPOSITE
        }

        return NodeEstimationOutcome(
            nodeEstimate = NodeTimeEstimate(
                nodeId = node.id,
                nodeTitle = title,
                nodeKind = "system:conditional",
                expectedMs = midpoint,
                lowerBoundMs = lower,
                upperBoundMs = upper,
                confidence = conf,
                source = source,
                sampleCount = trueEstimate.sampleCount + falseEstimate.sampleCount,
                warnings = warnings.distinct()
            ),
            isDynamicOrUncertain = false,
            isConditional = true
        )
    }

    private suspend fun estimateReferencedLoopSubflow(
        subflowName: String,
        subFlowResolver: (String) -> Flow?,
        visitedFlowNames: Set<String>,
        depth: Int
    ): TimeEstimate {
        if (subflowName in visitedFlowNames) {
            return TimeEstimate.none(warnings = listOf("Cycle detected while expanding loop subflow '$subflowName'."))
        }
        if (depth >= MAX_SUBFLOW_DEPTH) {
            return TimeEstimate.none(
                warnings = listOf("Subflow recursion depth limit ($MAX_SUBFLOW_DEPTH) exceeded at '$subflowName'.")
            )
        }
        val subFlow = subFlowResolver(subflowName)
            ?: return TimeEstimate.none(warnings = listOf("Loop subflow '$subflowName' could not be resolved."))
        return analyzeFlow(
            flow = subFlow,
            parameters = emptyMap(),
            subFlowResolver = subFlowResolver,
            visitedFlowNames = visitedFlowNames + subflowName,
            depth = depth + 1,
            includeWholeFlowHistory = true
        ).estimate
    }

    private suspend fun estimateSubgraphSequentially(
        subgraphNodeIds: Set<Long>,
        flow: Flow,
        parameters: Map<String, JsonElement>,
        nodesById: Map<Long, Node>,
        effectiveConnections: List<Connection>,
        connectionsByTarget: Map<Pair<Long, String>, List<Connection>>,
        connectionsBySource: Map<Pair<Long, String>, List<Connection>>,
        executionOrder: List<Long>,
        ownedSubgraphByController: MutableMap<Long, Set<Long>>,
        conditionalBranchesByNode: MutableMap<Long, ConditionalBranchInfo>,
        allIndividualNodeEstimates: MutableMap<Long, NodeTimeEstimate>,
        subFlowResolver: (String) -> Flow?,
        visitedFlowNames: Set<String>,
        depth: Int
    ): TimeEstimate {
        // Compute nested ownership inside the subgraph (e.g., conditional inside a for-loop, or nested conditionals)
        // and register nested controllers into the shared maps so FlowLiveEtaTracker tracks them accurately.
        val innerOwned = mutableSetOf<Long>()

        val subOrderedIds = executionOrder.filter { it in subgraphNodeIds }
        val subConns = effectiveConnections.filter {
            it.sourceNodeId in subgraphNodeIds && it.targetNodeId in subgraphNodeIds
        }

        for (nid in subOrderedIds) {
            if (nid in innerOwned) continue
            val n = nodesById[nid] as? Node.SystemNode ?: continue
            when (n.systemAction.lowercase()) {
                ACTION_FOR, ACTION_WHILE -> {
                    val subflowName = resolveStaticString(
                        node = n,
                        portId = "subflow_name",
                        flow = flow,
                        parameters = parameters,
                        nodesById = nodesById,
                        connectionsByTarget = connectionsByTarget
                    )?.trim().orEmpty()
                    if (subflowName.isEmpty()) {
                        val body = findInlineLoopBodyNodeIds(n.id, n.systemAction.lowercase(), subConns)
                        if (body.isNotEmpty()) {
                            ownedSubgraphByController[n.id] = body
                            innerOwned.addAll(body)
                        }
                    }
                }

                ACTION_CONDITIONAL -> {
                    val branchInfo = findConditionalBranchNodes(n.id, subConns)
                    val excl = branchInfo.trueOnlyNodes + branchInfo.falseOnlyNodes
                    conditionalBranchesByNode[n.id] = branchInfo
                    if (excl.isNotEmpty()) {
                        ownedSubgraphByController[n.id] = excl
                        innerOwned.addAll(excl)
                    }
                }
            }
        }

        val results = mutableListOf<NodeTimeEstimate>()
        var hasDynamic = false
        var hasMissing = false
        val warnings = mutableListOf<String>()

        for (nid in subOrderedIds) {
            if (nid in innerOwned) continue
            val n = nodesById[nid] ?: continue
            val outcome = estimateSingleFlowNode(
                node = n,
                flow = flow,
                parameters = parameters,
                nodesById = nodesById,
                effectiveConnections = effectiveConnections,
                connectionsByTarget = connectionsByTarget,
                connectionsBySource = connectionsBySource,
                executionOrder = executionOrder,
                ownedSubgraphByController = ownedSubgraphByController,
                conditionalBranchesByNode = conditionalBranchesByNode,
                allIndividualNodeEstimates = allIndividualNodeEstimates,
                subFlowResolver = subFlowResolver,
                visitedFlowNames = visitedFlowNames,
                depth = depth
            )
            allIndividualNodeEstimates[n.id] = outcome.nodeEstimate
            results.add(outcome.nodeEstimate)
            warnings.addAll(outcome.nodeEstimate.warnings)
            if (outcome.isDynamicOrUncertain) hasDynamic = true
            if (!outcome.nodeEstimate.hasEstimate) hasMissing = true
        }

        return aggregateSequentialNodeEstimates(
            nodeEstimates = results,
            hasUncertainOrDynamicNode = hasDynamic,
            hasMissingNode = hasMissing,
            warnings = warnings.distinct()
        )
    }

    private fun aggregateSequentialNodeEstimates(
        nodeEstimates: List<NodeTimeEstimate>,
        hasUncertainOrDynamicNode: Boolean,
        hasMissingNode: Boolean,
        warnings: List<String>
    ): TimeEstimate {
        if (nodeEstimates.isEmpty()) {
            return TimeEstimate(
                expectedMs = 0L,
                lowerBoundMs = 0L,
                upperBoundMs = 0L,
                confidence = EstimateConfidence.HIGH,
                source = EstimateSource.DETERMINISTIC,
                nodeEstimates = emptyList(),
                warnings = warnings
            )
        }

        val estimatedNodes = nodeEstimates.filter { it.hasEstimate }
        val nonZeroEstimatedNodes = estimatedNodes.filter { (it.expectedMs ?: 0L) > 0L || (it.upperBoundMs ?: 0L) > 0L }

        if (hasMissingNode && nonZeroEstimatedNodes.isEmpty()) {
            return TimeEstimate.none(
                warnings = warnings,
                nodeEstimates = nodeEstimates
            )
        }

        var sumExpected = 0L
        var sumLower = 0L
        var sumUpper = 0L
        var totalSamples = 0
        var allDeterministic = true
        var lowestConfidence = EstimateConfidence.HIGH

        for (ne in estimatedNodes) {
            val exp = ne.expectedMs ?: 0L
            val low = ne.lowerBoundMs ?: exp
            val high = ne.upperBoundMs ?: exp
            sumExpected = safeAdd(sumExpected, exp)
            sumLower = safeAdd(sumLower, low)
            sumUpper = safeAdd(sumUpper, high)
            totalSamples += ne.sampleCount
            if (ne.source != EstimateSource.DETERMINISTIC) {
                allDeterministic = false
            }
            if (exp > 0L || high > 0L || ne.confidence != EstimateConfidence.HIGH) {
                lowestConfidence = minConfidence(lowestConfidence, ne.confidence)
            }
        }

        val finalConfidence = when {
            hasMissingNode || hasUncertainOrDynamicNode -> EstimateConfidence.LOW
            else -> lowestConfidence
        }
        val finalSource = if (allDeterministic && !hasMissingNode && !hasUncertainOrDynamicNode) {
            EstimateSource.DETERMINISTIC
        } else {
            EstimateSource.FLOW_COMPOSITE
        }
        val finalWarnings = if (hasMissingNode) {
            (warnings + PARTIAL_HISTORY_WARNING).distinct()
        } else {
            warnings
        }

        return TimeEstimate(
            expectedMs = sumExpected,
            lowerBoundMs = min(sumLower, sumExpected),
            upperBoundMs = max(sumUpper, sumExpected),
            confidence = finalConfidence,
            source = finalSource,
            sampleCount = totalSamples,
            nodeEstimates = nodeEstimates,
            warnings = finalWarnings
        )
    }

    private fun combineCompositeWithFlowHistory(
        composite: TimeEstimate,
        flowHistory: TimeEstimate,
        orderedNodeEstimates: List<NodeTimeEstimate>,
        hasUncertainOrDynamicNode: Boolean,
        hasConditionalNode: Boolean,
        hasMissingCapabilityHistory: Boolean,
        warnings: List<String>
    ): TimeEstimate {
        val mergedWarnings = (warnings + composite.warnings + flowHistory.warnings).distinct()

        // Purely deterministic flows (e.g. literal delays / static-count loops over delays) have exact
        // durations and should not be distorted by stale whole-flow history from earlier edits.
        if (
            composite.source == EstimateSource.DETERMINISTIC &&
            !hasConditionalNode &&
            !hasUncertainOrDynamicNode &&
            !hasMissingCapabilityHistory
        ) {
            return composite.copy(
                nodeEstimates = orderedNodeEstimates,
                warnings = (warnings + composite.warnings).distinct()
            )
        }

        // When composite is missing or contains dynamic loops/unestimated capabilities,
        // whole-flow history provides an observed end-to-end anchor.
        if (!composite.hasEstimate || hasMissingCapabilityHistory || hasUncertainOrDynamicNode) {
            if (flowHistory.hasEstimate) {
                return flowHistory.copy(
                    source = EstimateSource.FLOW_HISTORY,
                    nodeEstimates = orderedNodeEstimates,
                    warnings = mergedWarnings
                )
            }
            return composite.copy(
                nodeEstimates = orderedNodeEstimates,
                warnings = mergedWarnings
            )
        }

        // Both composite and whole-flow history are available and complete.
        if (flowHistory.hasEstimate && flowHistory.sampleCount >= MIN_FLOW_HISTORY_BLEND_SAMPLES) {
            val compExp = (composite.expectedMs ?: 0L).toDouble()
            val compLow = (composite.lowerBoundMs ?: composite.expectedMs ?: 0L).toDouble()
            val compHigh = (composite.upperBoundMs ?: composite.expectedMs ?: 0L).toDouble()

            val histExp = (flowHistory.expectedMs ?: 0L).toDouble()
            val histLow = (flowHistory.lowerBoundMs ?: flowHistory.expectedMs ?: 0L).toDouble()
            val histHigh = (flowHistory.upperBoundMs ?: flowHistory.expectedMs ?: 0L).toDouble()

            val wHist = if (hasConditionalNode) {
                (flowHistory.sampleCount.toDouble() / (flowHistory.sampleCount + CONDITIONAL_HISTORY_PRIOR_WEIGHT))
                    .coerceIn(MIN_CONDITIONAL_HISTORY_WEIGHT, MAX_CONDITIONAL_HISTORY_WEIGHT)
            } else {
                (flowHistory.sampleCount.toDouble() / (flowHistory.sampleCount + COMPOSITE_HISTORY_PRIOR_WEIGHT))
                    .coerceIn(MIN_COMPOSITE_HISTORY_WEIGHT, MAX_COMPOSITE_HISTORY_WEIGHT)
            }
            val wComp = 1.0 - wHist

            val blendedExpected = (wComp * compExp + wHist * histExp).roundToLong().coerceAtLeast(0L)
            val blendedLower = (wComp * compLow + wHist * histLow).roundToLong().coerceIn(0L, blendedExpected)
            val blendedUpper = max(blendedExpected, (wComp * compHigh + wHist * histHigh).roundToLong())
            val blendedConfidence = maxConfidence(composite.confidence, flowHistory.confidence)
            val blendedSource = if (wHist >= HISTORY_DOMINANCE_THRESHOLD) {
                EstimateSource.FLOW_HISTORY
            } else {
                EstimateSource.FLOW_COMPOSITE
            }

            return TimeEstimate(
                expectedMs = blendedExpected,
                lowerBoundMs = blendedLower,
                upperBoundMs = blendedUpper,
                confidence = blendedConfidence,
                source = blendedSource,
                sampleCount = flowHistory.sampleCount,
                inputBytesTotal = flowHistory.inputBytesTotal,
                inputItemCount = flowHistory.inputItemCount,
                inputSizeTruncated = flowHistory.inputSizeTruncated,
                nodeEstimates = orderedNodeEstimates,
                warnings = mergedWarnings
            )
        }

        return composite.copy(
            nodeEstimates = orderedNodeEstimates,
            warnings = mergedWarnings
        )
    }

    private fun resolveInlineForIterationCount(
        node: Node.SystemNode,
        flow: Flow,
        parameters: Map<String, JsonElement>,
        nodesById: Map<Long, Node>,
        connectionsByTarget: Map<Pair<Long, String>, List<Connection>>
    ): Int? {
        // 1. "items" port
        val itemsConnected = !connectionsByTarget[Pair(node.id, "items")].isNullOrEmpty()
        val itemsResolved = resolveStaticPortValue(
            node = node,
            portId = "items",
            flow = flow,
            parameters = parameters,
            nodesById = nodesById,
            connectionsByTarget = connectionsByTarget
        )
        if (itemsConnected) {
            return when (itemsResolved) {
                is StaticValue.Known -> countCollectionValue(itemsResolved.value)
                StaticValue.Dynamic -> null
            }
        } else if (itemsResolved is StaticValue.Known && itemsResolved.value != null) {
            return countCollectionValue(itemsResolved.value)
        }

        // 2. "enum_name" port
        val enumResolved = resolveStaticPortValue(
            node = node,
            portId = "enum_name",
            flow = flow,
            parameters = parameters,
            nodesById = nodesById,
            connectionsByTarget = connectionsByTarget
        )
        if (enumResolved is StaticValue.Dynamic) {
            return null
        }
        val enumName = ((enumResolved as? StaticValue.Known)?.value as? String)?.trim().orEmpty()
        if (enumName.isNotEmpty()) {
            val enums = pluginEnumsProvider()
            val options = enums[enumName]
                ?: enums[enumName.substringAfterLast('.')]
                ?: if (enumName.contains(",")) {
                    enumName.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                } else {
                    null
                }
            return options?.size
        }

        // 3. "input_data" port (only treat as iteration collection when it resolves to an array/iterable
        //    or is wired from a DataType.Array source; scalar/control-flow wires like conditional or delay
        //    pass through to the numeric range below, matching ForNodeExecutor).
        val inputDataConns = connectionsByTarget[Pair(node.id, "input_data")].orEmpty()
        val inputDataConnected = inputDataConns.isNotEmpty()
        val inputDataResolved = resolveStaticPortValue(
            node = node,
            portId = "input_data",
            flow = flow,
            parameters = parameters,
            nodesById = nodesById,
            connectionsByTarget = connectionsByTarget
        )
        if (inputDataConnected) {
            return when (inputDataResolved) {
                is StaticValue.Known -> {
                    val v = inputDataResolved.value
                    if (v is Iterable<*> || v is JsonArray) {
                        countCollectionValue(v)
                    } else {
                        resolveStaticRangeCount(node, flow, parameters, nodesById, connectionsByTarget)
                    }
                }

                StaticValue.Dynamic -> {
                    val wiredFromArraySource = inputDataConns.any { conn ->
                        val srcNode = nodesById[conn.sourceNodeId]
                        val srcPortType = srcNode?.outputs?.find { it.id == conn.sourcePortId }?.dataType
                        srcPortType is DataType.Array || (srcNode is Node.FlowInputNode && srcNode.isList)
                    }
                    if (wiredFromArraySource) {
                        null
                    } else {
                        resolveStaticRangeCount(node, flow, parameters, nodesById, connectionsByTarget)
                    }
                }
            }
        } else if (inputDataResolved is StaticValue.Known) {
            val v = inputDataResolved.value
            if (v is Iterable<*> || v is JsonArray) {
                return countCollectionValue(v)
            }
        }

        // 4. Numeric range ("start", "end", "step")
        return resolveStaticRangeCount(node, flow, parameters, nodesById, connectionsByTarget)
    }

    private fun resolveStaticRangeCount(
        node: Node.SystemNode,
        flow: Flow,
        parameters: Map<String, JsonElement>,
        nodesById: Map<Long, Node>,
        connectionsByTarget: Map<Pair<Long, String>, List<Connection>>
    ): Int? {
        val startRes = resolveStaticPortValue(node, "start", flow, parameters, nodesById, connectionsByTarget, 0)
        val endRes = resolveStaticPortValue(node, "end", flow, parameters, nodesById, connectionsByTarget, 10)
        val stepRes = resolveStaticPortValue(node, "step", flow, parameters, nodesById, connectionsByTarget, 1)

        if (startRes !is StaticValue.Known || endRes !is StaticValue.Known || stepRes !is StaticValue.Known) {
            return null
        }

        val start = (parseIntOrNull(startRes.value) ?: 0).toLong()
        val end = (parseIntOrNull(endRes.value) ?: 10).toLong()
        val step = (parseIntOrNull(stepRes.value) ?: 1).toLong()

        if (step == 0L) return 0
        val count = if (step > 0L) {
            if (start < end) ((end - start - 1L) / step) + 1L else 0L
        } else {
            val absStep = -step
            if (start > end) ((start - end - 1L) / absStep) + 1L else 0L
        }
        return count.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }

    private data class ResolvedCapabilityNodeParams(
        val parameters: Map<String, JsonElement>,
        val hasDynamicOptionParameter: Boolean
    )

    private fun resolveCapabilityNodeStaticParameters(
        node: Node.CapabilityNode,
        flow: Flow,
        parameters: Map<String, JsonElement>,
        nodesById: Map<Long, Node>,
        connectionsByTarget: Map<Pair<Long, String>, List<Connection>>
    ): ResolvedCapabilityNodeParams {
        val result = mutableMapOf<String, JsonElement>()
        val paramMetadata = node.capability.parameters.orEmpty()
        val portIds = (node.inputs.map { it.id } + paramMetadata.keys).distinct()
        var hasDynamicOption = false

        for (portId in portIds) {
            val meta = paramMetadata[portId]
            val resolved = resolveStaticPortValue(
                node = node,
                portId = portId,
                flow = flow,
                parameters = parameters,
                nodesById = nodesById,
                connectionsByTarget = connectionsByTarget,
                fallbackDefault = meta?.defaultValue
            )
            when (resolved) {
                is StaticValue.Known -> {
                    if (resolved.value != null) {
                        val jsonVal = toJsonElement(resolved.value)
                        if (jsonVal !is JsonNull) {
                            result[portId] = jsonVal
                        }
                    }
                }

                StaticValue.Dynamic -> {
                    if (meta != null && isFingerprintOptionParameter(meta)) {
                        hasDynamicOption = true
                    }
                }
            }
        }
        return ResolvedCapabilityNodeParams(
            parameters = result,
            hasDynamicOptionParameter = hasDynamicOption
        )
    }

    private fun isFingerprintOptionParameter(meta: ParameterMetadata): Boolean {
        if (meta.secret) return false
        if (meta.role == ParameterRole.INPUT_LOCATION || meta.role == ParameterRole.OUTPUT_LOCATION) return false
        if (!meta.autogeneratedPattern.isNullOrBlank()) return false
        if (isPathSemanticType(meta.semanticTypes, semanticRegistry)) return false
        return true
    }

    private fun resolveStaticString(
        node: Node,
        portId: String,
        flow: Flow,
        parameters: Map<String, JsonElement>,
        nodesById: Map<Long, Node>,
        connectionsByTarget: Map<Pair<Long, String>, List<Connection>>
    ): String? {
        val resolved = resolveStaticPortValue(
            node = node,
            portId = portId,
            flow = flow,
            parameters = parameters,
            nodesById = nodesById,
            connectionsByTarget = connectionsByTarget
        )
        return when (resolved) {
            is StaticValue.Known -> when (val v = resolved.value) {
                is String -> v
                is JsonPrimitive -> v.content
                else -> v?.toString()
            }

            StaticValue.Dynamic -> null
        }
    }

    private fun resolveStaticPortValue(
        node: Node,
        portId: String,
        flow: Flow,
        parameters: Map<String, JsonElement>,
        nodesById: Map<Long, Node>,
        connectionsByTarget: Map<Pair<Long, String>, List<Connection>>,
        fallbackDefault: Any? = null
    ): StaticValue {
        val conns = connectionsByTarget[Pair(node.id, portId)]
        if (!conns.isNullOrEmpty()) {
            val sortedConns = conns.sortedBy { it.orderIndex ?: 0 }
            val targetPort = node.inputs.find { it.id == portId }
            val resolvedItems = mutableListOf<Any?>()
            for (conn in sortedConns) {
                val sourceNode = nodesById[conn.sourceNodeId] as? Node.FlowInputNode
                    ?: return StaticValue.Dynamic
                val value = resolveFlowInputStaticValue(sourceNode, conn.sourcePortId, flow, parameters)
                resolvedItems.add(value)
            }
            return if (targetPort?.dataType is DataType.Array) {
                val flattened = resolvedItems.flatMap { item ->
                    when (item) {
                        is List<*> -> item
                        is JsonArray -> item.map { fromJsonElement(it) }
                        else -> listOf(item)
                    }
                }
                StaticValue.Known(flattened)
            } else {
                StaticValue.Known(resolvedItems.firstOrNull())
            }
        }

        val overrideKey = "${node.id}_$portId"
        val overrideVal = parameters[overrideKey] ?: flow.defaultValues[overrideKey]
        if (overrideVal != null && overrideVal !is JsonNull) {
            return StaticValue.Known(fromJsonElement(overrideVal))
        }

        val port = node.inputs.find { it.id == portId }
        val rawValue = port?.value
        val rawDefault = port?.defaultValue
        val isStringPort =
            port?.dataType is DataType.Primitive && port.dataType.primitiveType == PrimitiveType.STRING
        val isRawValueEmptyString =
            (rawValue is JsonPrimitive && rawValue.isString && rawValue.content.isEmpty()) ||
                (rawValue is String && rawValue.isEmpty())
        val isRawDefaultEmptyString =
            (rawDefault is JsonPrimitive && rawDefault.isString && rawDefault.content.isEmpty()) ||
                (rawDefault is String && rawDefault.isEmpty())

        val chosen = when {
            rawValue != null && rawValue !is JsonNull && (isStringPort || !isRawValueEmptyString) -> rawValue
            rawDefault != null && rawDefault !is JsonNull && (isStringPort || !isRawDefaultEmptyString) -> rawDefault
            else -> fallbackDefault
        }
        val unwrapped = if (chosen is JsonElement) fromJsonElement(chosen) else chosen
        return StaticValue.Known(unwrapped)
    }

    private fun resolveFlowInputStaticValue(
        inputNode: Node.FlowInputNode,
        outputPortId: String,
        flow: Flow,
        parameters: Map<String, JsonElement>
    ): Any? {
        val portKey = "${inputNode.id}_$outputPortId"
        val nodeKey = "${inputNode.id}"
        val jsonVal = parameters[portKey]
            ?: parameters[nodeKey]
            ?: parameters[outputPortId]
            ?: flow.defaultValues[portKey]
            ?: flow.defaultValues[nodeKey]
            ?: flow.defaultValues[outputPortId]
        return jsonVal?.let { fromJsonElement(it) } ?: inputNode.defaultValue
    }

    private suspend fun collectFlowPluginMetadata(
        flow: Flow,
        subFlowResolver: (String) -> Flow?,
        visited: MutableSet<String>,
        manifestsOut: MutableMap<String, PluginManifest>,
        settingsOut: MutableMap<String, Map<String, JsonElement>>,
        depth: Int = 0
    ) {
        if (depth > MAX_SUBFLOW_DEPTH || !visited.add(flow.name)) return
        for (node in flow.nodes) {
            when (node) {
                is Node.CapabilityNode -> {
                    val pluginId = node.pluginInfo.id
                    if (pluginId !in manifestsOut) {
                        pluginManifestProvider(pluginId)?.let { manifestsOut[pluginId] = it }
                    }
                    if (pluginId !in settingsOut) {
                        runCatching { pluginManagerProvider()?.loadPluginSettings(pluginId)?.settings }
                            .getOrNull()
                            ?.let { settingsOut[pluginId] = it }
                    }
                }

                is Node.SubFlowNode -> {
                    subFlowResolver(node.flowName)?.let { subFlow ->
                        collectFlowPluginMetadata(
                            flow = subFlow,
                            subFlowResolver = subFlowResolver,
                            visited = visited,
                            manifestsOut = manifestsOut,
                            settingsOut = settingsOut,
                            depth = depth + 1
                        )
                    }
                }

                else -> Unit
            }
        }
    }

    private fun tryFitSizeRegression(
        sortedSamples: List<TimingSample>,
        inputSize: InputSizeSummary
    ): RegressionFit? {
        val bytesQuery = inputSize.inputBytesTotal
        if (bytesQuery != null) {
            val bytePoints = sortedSamples.mapNotNull { sample ->
                if (sample.inputSizeTruncated) return@mapNotNull null
                val x = sample.inputBytesTotal?.toDouble() ?: return@mapNotNull null
                x to sample.durationMs.toDouble()
            }
            fitTheilSenLinearRegression(bytePoints, bytesQuery.toDouble())?.let { return it }
        }

        val itemsQuery = inputSize.inputItemCount
        if (itemsQuery != null) {
            val itemPoints = sortedSamples.mapNotNull { sample ->
                if (sample.inputSizeTruncated) return@mapNotNull null
                val x = sample.inputItemCount?.toDouble() ?: return@mapNotNull null
                x to sample.durationMs.toDouble()
            }
            fitTheilSenLinearRegression(itemPoints, itemsQuery.toDouble())?.let { return it }
        }

        return null
    }

    /**
     * Fits a robust Theil-Sen linear model `t = a + b * x` with `a >= 0` and `b >= 0`,
     * verifies non-trivial feature variance and `R^2 >= MIN_REGRESSION_R2`, and returns null
     * when the data does not support a linear relationship (triggering median fallback).
     */
    internal fun fitTheilSenLinearRegression(
        points: List<Pair<Double, Double>>,
        xQuery: Double
    ): RegressionFit? {
        if (points.size < MIN_REGRESSION_SAMPLES || !xQuery.isFinite()) return null

        var minX = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        for ((x, y) in points) {
            if (!x.isFinite() || !y.isFinite()) return null
            if (x < minX) minX = x
            if (x > maxX) maxX = x
        }
        if (maxX <= minX) return null

        // Bound worst-case O(N^2) pairwise slope work at large histories (e.g. N=500) using
        // deterministic x-stratified subsampling + unboxed DoubleArray storage.
        val slopePoints = if (points.size > MAX_THEIL_SEN_POINTS) {
            val xSorted = points.sortedBy { it.first }
            val maxIdx = xSorted.lastIndex
            List(MAX_THEIL_SEN_POINTS) { k ->
                val idx = ((k.toLong() * maxIdx.toLong()) / (MAX_THEIL_SEN_POINTS - 1).toLong()).toInt()
                xSorted[idx]
            }
        } else {
            points
        }

        val maxPairs = slopePoints.size * (slopePoints.size - 1) / 2
        val slopes = DoubleArray(maxPairs)
        var slopeCount = 0
        for (i in slopePoints.indices) {
            val (xi, yi) = slopePoints[i]
            for (j in i + 1 until slopePoints.size) {
                val (xj, yj) = slopePoints[j]
                val dx = xj - xi
                if (abs(dx) > EPSILON) {
                    val s = (yj - yi) / dx
                    if (s.isFinite()) {
                        slopes[slopeCount++] = s
                    }
                }
            }
        }
        if (slopeCount == 0) return null

        val rawSlope = unweightedMedian(slopes, slopeCount)
        var slope = rawSlope.coerceAtLeast(0.0)
        val rawIntercept = unweightedMedian(points.map { (x, y) -> y - slope * x })
        val intercept = if (rawIntercept < 0.0) {
            // Refit through the origin (a = 0) so clamping a >= 0 does not bias predictions upward.
            val originSlopes = points.mapNotNull { (x, y) ->
                if (x > EPSILON) y / x else null
            }
            if (originSlopes.isNotEmpty()) {
                slope = unweightedMedian(originSlopes).coerceAtLeast(0.0)
            }
            0.0
        } else {
            rawIntercept
        }
        if (!slope.isFinite() || !intercept.isFinite()) return null

        val allResiduals = points.map { (x, y) -> y - (intercept + slope * x) }
        val resMed = unweightedMedian(allResiduals)
        val resMad = unweightedMedian(allResiduals.map { abs(it - resMed) })
        val effectiveResMad = if (resMad > 0.0) {
            resMad
        } else {
            val yMed = unweightedMedian(points.map { it.second })
            max(yMed * ZERO_MAD_RELATIVE_FLOOR, ZERO_MAD_ABSOLUTE_FLOOR_MS)
        }
        val resThreshold = OUTLIER_MAD_MULTIPLIER * effectiveResMad
        val candidateInliers = points.filterIndexed { index, _ ->
            abs(allResiduals[index] - resMed) <= resThreshold
        }
        val maxTrimmed = (points.size * MAX_REGRESSION_OUTLIER_FRACTION).toInt()
        val trimmedCount = points.size - candidateInliers.size
        val inliers = if (candidateInliers.size >= MIN_REGRESSION_INLIERS && trimmedCount <= maxTrimmed) {
            candidateInliers
        } else {
            points
        }

        val yMean = inliers.sumOf { it.second } / inliers.size
        val ssTot = inliers.sumOf { (_, y) ->
            val diff = y - yMean
            diff * diff
        }
        if (!ssTot.isFinite() || ssTot <= EPSILON) {
            return null
        }
        val ssRes = inliers.sumOf { (x, y) ->
            val residual = y - (intercept + slope * x)
            residual * residual
        }
        val r2 = 1.0 - (ssRes / ssTot)
        if (!r2.isFinite() || r2 < MIN_REGRESSION_R2) {
            return null
        }

        val inlierAbsResiduals = inliers.map { (x, y) -> abs(y - (intercept + slope * x)) }
        val residualSigma = MAD_TO_SIGMA_FACTOR * unweightedMedian(inlierAbsResiduals)
        val predicted = (intercept + slope * xQuery).coerceAtLeast(0.0)
        if (!residualSigma.isFinite() || !predicted.isFinite()) {
            return null
        }

        return RegressionFit(
            intercept = intercept,
            slope = slope,
            r2 = r2,
            residualSigma = residualSigma,
            predictedMs = predicted,
            inlierCount = inliers.size
        )
    }

    private fun filterDurationOutliers(sortedSamples: List<TimingSample>): List<TimingSample> {
        if (sortedSamples.size < MIN_OUTLIER_FILTER_SAMPLES) {
            return sortedSamples
        }
        val durations = sortedSamples.map { it.durationMs.toDouble() }
        val med = unweightedMedian(durations)
        val mad = computeMad(durations, med)
        val effectiveMad = if (mad > 0.0) {
            mad
        } else {
            max(med * ZERO_MAD_RELATIVE_FLOOR, ZERO_MAD_ABSOLUTE_FLOOR_MS)
        }
        val threshold = OUTLIER_MAD_MULTIPLIER * effectiveMad
        val filtered = sortedSamples.filter { abs(it.durationMs.toDouble() - med) <= threshold }
        return filtered.ifEmpty { sortedSamples }
    }

    private fun buildRecencyWeightedValues(sortedSamples: List<TimingSample>): List<Pair<Double, Double>> {
        val count = sortedSamples.size
        return sortedSamples.mapIndexed { index, sample ->
            val ageSteps = (count - 1 - index).toDouble()
            val weight = RECENCY_DECAY_FACTOR.pow(ageSteps)
            sample.durationMs.toDouble() to weight
        }
    }

    private fun computeSmallSampleBounds(
        weightedValues: List<Pair<Double, Double>>,
        expected: Double
    ): Pair<Double, Double> {
        if (weightedValues.size <= 1) {
            val lower = (expected * SINGLE_SAMPLE_LOWER_RATIO).coerceAtLeast(0.0)
            val upper = max(expected, expected * SINGLE_SAMPLE_UPPER_RATIO)
            return lower to upper
        }
        val rawValues = weightedValues.map { it.first }
        val sigma = MAD_TO_SIGMA_FACTOR * computeMad(rawValues)
        val halfWidth = max(SMALL_SAMPLE_SIGMA_MULTIPLIER * sigma, expected * SMALL_SAMPLE_MIN_HALF_WIDTH_RATIO)
        val qLow = weightedQuantile(weightedValues, SMALL_SAMPLE_LOWER_QUANTILE)
        val qHigh = weightedQuantile(weightedValues, SMALL_SAMPLE_UPPER_QUANTILE)
        val lower = min(qLow, (expected - halfWidth).coerceAtLeast(0.0)).coerceAtLeast(0.0)
        val upper = max(qHigh, expected + halfWidth)
        return lower to upper
    }

    private fun computeConfidence(
        sampleCount: Int,
        relativeDispersion: Double,
        usedExactFingerprint: Boolean,
        inputSizeTruncated: Boolean,
        regressionR2: Double?
    ): EstimateConfidence {
        if (sampleCount < MIN_MEDIUM_CONFIDENCE_SAMPLES) {
            return EstimateConfidence.LOW
        }
        val baseConfidence = when {
            sampleCount >= MIN_HIGH_CONFIDENCE_SAMPLES &&
                relativeDispersion <= HIGH_CONFIDENCE_MAX_REL_DISPERSION &&
                (regressionR2 == null || regressionR2 >= HIGH_CONFIDENCE_REGRESSION_R2) -> EstimateConfidence.HIGH

            relativeDispersion <= MEDIUM_CONFIDENCE_MAX_REL_DISPERSION -> EstimateConfidence.MEDIUM

            else -> EstimateConfidence.LOW
        }
        val cap = if (!usedExactFingerprint || inputSizeTruncated) {
            EstimateConfidence.MEDIUM
        } else {
            EstimateConfidence.HIGH
        }
        return minConfidence(baseConfidence, cap)
    }

    private fun buildEstimate(
        expected: Double,
        lower: Double,
        upper: Double,
        confidence: EstimateConfidence,
        source: EstimateSource,
        sampleCount: Int,
        inputSize: InputSizeSummary,
        warnings: List<String>
    ): TimeEstimate {
        if (!expected.isFinite()) {
            return TimeEstimate.none(
                warnings = warnings,
                inputBytesTotal = inputSize.inputBytesTotal,
                inputItemCount = inputSize.inputItemCount,
                inputSizeTruncated = inputSize.truncated
            )
        }
        val safeLower = if (lower.isFinite()) lower else expected
        val safeUpper = if (upper.isFinite()) upper else expected
        val expectedMs = expected.coerceAtLeast(0.0).roundToLong()
        val lowerMs = safeLower.coerceAtLeast(0.0).roundToLong().coerceAtMost(expectedMs)
        val upperMs = max(expectedMs, safeUpper.coerceAtLeast(0.0).roundToLong())
        return TimeEstimate(
            expectedMs = expectedMs,
            lowerBoundMs = lowerMs,
            upperBoundMs = upperMs,
            confidence = confidence,
            source = source,
            sampleCount = sampleCount,
            inputBytesTotal = inputSize.inputBytesTotal,
            inputItemCount = inputSize.inputItemCount,
            inputSizeTruncated = inputSize.truncated,
            warnings = warnings
        )
    }

    private fun isEstimationEnabled(): Boolean =
        settingsRepository.settings.value.jobs.enableTimeEstimation

    private fun zeroDeterministicNodeEstimate(node: Node, kind: String): NodeTimeEstimate =
        NodeTimeEstimate(
            nodeId = node.id,
            nodeTitle = node.title,
            nodeKind = kind,
            expectedMs = 0L,
            lowerBoundMs = 0L,
            upperBoundMs = 0L,
            confidence = EstimateConfidence.HIGH,
            source = EstimateSource.DETERMINISTIC
        )

    private sealed interface StaticValue {
        data class Known(val value: Any?) : StaticValue
        data object Dynamic : StaticValue
    }

    internal data class RegressionFit(
        val intercept: Double,
        val slope: Double,
        val r2: Double,
        val residualSigma: Double,
        val predictedMs: Double,
        val inlierCount: Int
    )

    private data class NodeEstimationOutcome(
        val nodeEstimate: NodeTimeEstimate,
        val isDynamicOrUncertain: Boolean = false,
        val isConditional: Boolean = false
    )

    private data class FlowAnalysisResult(
        val estimate: TimeEstimate,
        val executionOrder: List<Long>,
        val topLevelNodeEstimates: Map<Long, NodeTimeEstimate>,
        val allIndividualNodeEstimates: Map<Long, NodeTimeEstimate>,
        val ownedSubgraphByController: Map<Long, Set<Long>>,
        val conditionalBranchesByNode: Map<Long, ConditionalBranchInfo>
    )

    internal data class ConditionalBranchInfo(
        val trueOnlyNodes: Set<Long>,
        val falseOnlyNodes: Set<Long>
    )

    internal data class FlowEtaPlan(
        val overallEstimate: TimeEstimate,
        val executionOrder: List<Long>,
        val topLevelNodeEstimates: Map<Long, NodeTimeEstimate>,
        val allIndividualNodeEstimates: Map<Long, NodeTimeEstimate>,
        val ownedSubgraphByController: Map<Long, Set<Long>>,
        val conditionalBranchesByNode: Map<Long, ConditionalBranchInfo>
    )

    companion object {
        const val MIN_EXACT_FINGERPRINT_SAMPLES: Int = 3
        const val MIN_OUTLIER_FILTER_SAMPLES: Int = 3
        const val MIN_REGRESSION_SAMPLES: Int = 5
        const val MIN_MEDIUM_CONFIDENCE_SAMPLES: Int = 5
        const val MIN_HIGH_CONFIDENCE_SAMPLES: Int = 10
        const val MAX_SUBFLOW_DEPTH: Int = 50
        const val DEFAULT_DELAY_MS: Long = 1000L

        private const val MIN_REGRESSION_INLIERS: Int = 4
        private const val MAX_THEIL_SEN_POINTS: Int = 128
        private const val PARTIAL_HISTORY_WARNING: String =
            "One or more flow nodes lack timing history; composite estimate is a partial lower bound."

        private const val OUTLIER_MAD_MULTIPLIER: Double = 3.0
        private const val MAD_TO_SIGMA_FACTOR: Double = 1.4826
        private const val ZERO_MAD_RELATIVE_FLOOR: Double = 0.05
        private const val ZERO_MAD_ABSOLUTE_FLOOR_MS: Double = 1.0
        private const val RECENCY_DECAY_FACTOR: Double = 0.85
        private const val MIN_REGRESSION_R2: Double = 0.3
        private const val HIGH_CONFIDENCE_REGRESSION_R2: Double = 0.6
        private const val MAX_REGRESSION_OUTLIER_FRACTION: Double = 0.25
        private const val HIGH_CONFIDENCE_MAX_REL_DISPERSION: Double = 0.25
        private const val MEDIUM_CONFIDENCE_MAX_REL_DISPERSION: Double = 0.60
        private const val SINGLE_SAMPLE_LOWER_RATIO: Double = 0.5
        private const val SINGLE_SAMPLE_UPPER_RATIO: Double = 2.0
        private const val SMALL_SAMPLE_MIN_HALF_WIDTH_RATIO: Double = 0.35
        private const val SMALL_SAMPLE_SIGMA_MULTIPLIER: Double = 2.0
        private const val MEDIAN_SIGMA_MULTIPLIER: Double = 1.5
        private const val REGRESSION_SIGMA_MULTIPLIER: Double = 1.5
        private const val MIN_REGRESSION_HALF_WIDTH_RATIO: Double = 0.05
        private const val MEDIAN_QUANTILE: Double = 0.5
        private const val LOWER_QUANTILE: Double = 0.15
        private const val UPPER_QUANTILE: Double = 0.85
        private const val SMALL_SAMPLE_LOWER_QUANTILE: Double = 0.10
        private const val SMALL_SAMPLE_UPPER_QUANTILE: Double = 0.90
        private const val DYNAMIC_LOOP_UPPER_MULTIPLIER: Long = 3L
        private const val MIN_FLOW_HISTORY_BLEND_SAMPLES: Int = 3
        private const val COMPOSITE_HISTORY_PRIOR_WEIGHT: Double = 5.0
        private const val MIN_COMPOSITE_HISTORY_WEIGHT: Double = 0.25
        private const val MAX_COMPOSITE_HISTORY_WEIGHT: Double = 0.70
        private const val CONDITIONAL_HISTORY_PRIOR_WEIGHT: Double = 2.0
        private const val MIN_CONDITIONAL_HISTORY_WEIGHT: Double = 0.50
        private const val MAX_CONDITIONAL_HISTORY_WEIGHT: Double = 0.85
        private const val HISTORY_DOMINANCE_THRESHOLD: Double = 0.50
        private const val EPSILON: Double = 1e-9

        private const val SYSTEM_PLUGIN_ID: String = "system"
        private const val ACTION_DELAY: String = "delay"
        private const val ACTION_FOR: String = "for"
        private const val ACTION_WHILE: String = "while"
        private const val ACTION_CONDITIONAL: String = "conditional"

        private val FILE_IO_SYSTEM_ACTIONS: Set<String> = setOf(
            "load",
            "save",
            "save_file",
            "save_folder"
        )

        internal fun unweightedMedian(values: List<Double>): Double {
            if (values.isEmpty()) return 0.0
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) {
                sorted[mid]
            } else {
                (sorted[mid - 1] + sorted[mid]) / 2.0
            }
        }

        internal fun unweightedMedian(values: DoubleArray, size: Int): Double {
            if (size <= 0) return 0.0
            values.sort(0, size)
            val mid = size / 2
            return if (size % 2 == 1) {
                values[mid]
            } else {
                (values[mid - 1] + values[mid]) / 2.0
            }
        }

        internal fun computeMad(values: List<Double>, median: Double = unweightedMedian(values)): Double {
            if (values.size <= 1) return 0.0
            return unweightedMedian(values.map { abs(it - median) })
        }

        /**
         * Computes an interpolated weighted quantile at [quantile] in `[0.0, 1.0]` using
         * midpoint cumulative weights so equal weights match exact standard medians and
         * recency weights smoothly emphasize newer samples.
         */
        internal fun weightedQuantile(weightedValues: List<Pair<Double, Double>>, quantile: Double): Double {
            if (weightedValues.isEmpty()) return 0.0
            if (weightedValues.size == 1) return weightedValues[0].first
            val q = quantile.coerceIn(0.0, 1.0)
            val sorted = weightedValues.sortedBy { it.first }
            val totalWeight = sorted.sumOf { it.second }
            if (totalWeight <= EPSILON) {
                return unweightedMedian(sorted.map { it.first })
            }

            var cumulative = 0.0
            val midpoints = DoubleArray(sorted.size)
            for (i in sorted.indices) {
                val w = sorted[i].second
                midpoints[i] = (cumulative + 0.5 * w) / totalWeight
                cumulative += w
            }

            if (q <= midpoints[0]) return sorted[0].first
            if (q >= midpoints[sorted.lastIndex]) return sorted[sorted.lastIndex].first

            for (i in 0 until sorted.lastIndex) {
                val p0 = midpoints[i]
                val p1 = midpoints[i + 1]
                if (q in p0..p1) {
                    val span = p1 - p0
                    if (span <= EPSILON) return sorted[i].first
                    val frac = (q - p0) / span
                    return sorted[i].first + frac * (sorted[i + 1].first - sorted[i].first)
                }
            }
            return sorted[sorted.lastIndex].first
        }

        internal fun computeTopologicalOrder(
            nodes: List<Node>,
            effectiveConnections: List<Connection>
        ): List<Long>? {
            val inDegree = mutableMapOf<Long, Int>()
            val adj = mutableMapOf<Long, MutableList<Long>>()
            for (node in nodes) {
                inDegree[node.id] = 0
                adj[node.id] = mutableListOf()
            }
            for (conn in effectiveConnections) {
                if (inDegree.containsKey(conn.targetNodeId) && inDegree.containsKey(conn.sourceNodeId)) {
                    adj[conn.sourceNodeId]?.add(conn.targetNodeId)
                    inDegree[conn.targetNodeId] = (inDegree[conn.targetNodeId] ?: 0) + 1
                }
            }
            val queue = ArrayDeque<Long>()
            for (node in nodes) {
                if (inDegree[node.id] == 0) {
                    queue.addLast(node.id)
                }
            }
            val order = mutableListOf<Long>()
            while (queue.isNotEmpty()) {
                val nodeId = queue.removeFirst()
                order.add(nodeId)
                adj[nodeId]?.forEach { neighbor ->
                    val nextDeg = (inDegree[neighbor] ?: 1) - 1
                    inDegree[neighbor] = nextDeg
                    if (nextDeg == 0) queue.addLast(neighbor)
                }
            }
            return if (order.size == nodes.size) order else null
        }

        internal fun findInlineLoopBodyNodeIds(
            loopNodeId: Long,
            actionLower: String,
            effectiveConnections: List<Connection>
        ): Set<Long> {
            val directConnections = effectiveConnections.filter { it.sourceNodeId == loopNodeId }
            val startPorts = if (actionLower == ACTION_WHILE) setOf("item", "iteration") else setOf("item", "index")
            val loopStartConnections = directConnections.filter { it.sourcePortId in startPorts }
                .ifEmpty { directConnections.filter { it.sourcePortId != "output_data" } }
            val postLoopConnections = directConnections.filter { it.sourcePortId == "output_data" }

            val postLoopNodeIds = collectReachable(postLoopConnections.map { it.targetNodeId }, effectiveConnections)
            val bodyNodeIds = mutableSetOf<Long>()
            val queue = ArrayDeque<Long>()
            for (conn in loopStartConnections) {
                if (conn.targetNodeId !in postLoopNodeIds && bodyNodeIds.add(conn.targetNodeId)) {
                    queue.addLast(conn.targetNodeId)
                }
            }
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                for (conn in effectiveConnections) {
                    if (conn.sourceNodeId == cur && conn.targetNodeId !in postLoopNodeIds && bodyNodeIds.add(conn.targetNodeId)) {
                        queue.addLast(conn.targetNodeId)
                    }
                }
            }
            return bodyNodeIds
        }

        internal fun findConditionalBranchNodes(
            conditionalNodeId: Long,
            effectiveConnections: List<Connection>
        ): ConditionalBranchInfo {
            val trueStarts = effectiveConnections
                .filter { it.sourceNodeId == conditionalNodeId && it.sourcePortId == "if_true" }
                .map { it.targetNodeId }
            val falseStarts = effectiveConnections
                .filter { it.sourceNodeId == conditionalNodeId && it.sourcePortId == "if_false" }
                .map { it.targetNodeId }

            val trueReachable = collectReachable(trueStarts, effectiveConnections)
            val falseReachable = collectReachable(falseStarts, effectiveConnections)
            val sharedMerge = trueReachable intersect falseReachable
            return ConditionalBranchInfo(
                trueOnlyNodes = trueReachable - sharedMerge,
                falseOnlyNodes = falseReachable - sharedMerge
            )
        }

        private fun collectReachable(
            startNodeIds: List<Long>,
            connections: List<Connection>
        ): Set<Long> {
            val visited = mutableSetOf<Long>()
            val queue = ArrayDeque<Long>()
            for (id in startNodeIds) {
                if (visited.add(id)) {
                    queue.addLast(id)
                }
            }
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                for (conn in connections) {
                    if (conn.sourceNodeId == cur && visited.add(conn.targetNodeId)) {
                        queue.addLast(conn.targetNodeId)
                    }
                }
            }
            return visited
        }

        private fun countCollectionValue(value: Any?): Int = when (value) {
            null -> 0
            is JsonArray -> value.size
            is Collection<*> -> value.size
            is Iterable<*> -> value.count()
            else -> 1
        }

        private fun parseIntOrNull(value: Any?): Int? = when (value) {
            is Number -> value.toInt()
            is JsonPrimitive -> value.intOrNull ?: value.content.toIntOrNull()
            is String -> value.trim().toIntOrNull()
            else -> null
        }

        private fun parseLongOrNull(value: Any?): Long? = when (value) {
            is Number -> value.toLong()
            is JsonPrimitive -> value.longOrNull ?: value.doubleOrNull?.roundToLong() ?: value.content.toLongOrNull()
            is String -> value.trim().toLongOrNull() ?: value.trim().toDoubleOrNull()?.roundToLong()
            else -> null
        }

        private fun parseBoolean(value: Any?, defaultValue: Boolean): Boolean = when (value) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is JsonPrimitive -> value.booleanOrNull ?: value.content.toBooleanStrictOrNull() ?: defaultValue
            is String -> value.trim().toBooleanStrictOrNull() ?: defaultValue
            else -> defaultValue
        }

        internal fun minConfidence(a: EstimateConfidence, b: EstimateConfidence): EstimateConfidence =
            if (a.ordinal <= b.ordinal) a else b

        internal fun maxConfidence(a: EstimateConfidence, b: EstimateConfidence): EstimateConfidence =
            if (a.ordinal >= b.ordinal) a else b

        private fun safeAdd(a: Long, b: Long): Long {
            val sum = a + b
            return if (a > 0L && b > 0L && sum < 0L) Long.MAX_VALUE else sum.coerceAtLeast(0L)
        }

        private fun safeMultiply(a: Long, b: Long): Long {
            if (a <= 0L || b <= 0L) return 0L
            return if (a > Long.MAX_VALUE / b) Long.MAX_VALUE else a * b
        }

        internal fun collectLoadedPluginEnums(): Map<String, List<String>> {
            val result = mutableMapOf<String, List<String>>()
            for (plugin in PluginLoader.getPlugins()) {
                val manifest = runCatching { plugin.getManifest().getOrNull() }.getOrNull() ?: continue
                for (cap in manifest.capabilities) {
                    for ((_, param) in cap.parameters.orEmpty()) {
                        val enumType = when (val dt = param.type) {
                            is DataType.Enum -> dt
                            is DataType.Array -> dt.items as? DataType.Enum
                            else -> null
                        }
                        if (enumType != null) {
                            result[enumType.className] = enumType.options
                            result[enumType.className.substringAfterLast('.')] = enumType.options
                        }
                    }
                }
                for ((_, setting) in manifest.settings.orEmpty()) {
                    val enumType = when (val dt = setting.type) {
                        is DataType.Enum -> dt
                        is DataType.Array -> dt.items as? DataType.Enum
                        else -> null
                    }
                    if (enumType != null) {
                        result[enumType.className] = enumType.options
                        result[enumType.className.substringAfterLast('.')] = enumType.options
                    }
                }
            }
            return result
        }
    }
}
