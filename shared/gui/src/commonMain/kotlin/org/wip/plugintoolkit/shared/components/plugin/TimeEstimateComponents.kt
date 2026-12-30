package org.wip.plugintoolkit.shared.components.plugin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import co.touchlab.kermit.Logger
import kotlin.math.roundToInt
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.api.Capability
import org.wip.plugintoolkit.api.ParameterMetadata
import org.wip.plugintoolkit.api.PluginManifest
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.core.utils.FormatUtils
import org.wip.plugintoolkit.features.flows.model.Flow
import org.wip.plugintoolkit.features.flows.ui.FlowParameter
import org.wip.plugintoolkit.features.flows.ui.ParameterType
import org.wip.plugintoolkit.features.job.logic.TimeEstimationService
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.EstimateConfidence
import org.wip.plugintoolkit.features.job.model.EstimateSource
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.TimeEstimate
import org.wip.plugintoolkit.features.plugin.utils.SettingsUtils
import org.wip.plugintoolkit.features.settings.logic.SettingsRepository
import org.wip.plugintoolkit.shared.components.ToolkitChip
import org.wip.plugintoolkit.shared.components.ToolkitChipStyle
import org.wip.plugintoolkit.shared.components.ToolkitTooltipBox
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.estimate_banner_title
import plugintoolkit.composeapp.generated.resources.estimate_baseline_tooltip
import plugintoolkit.composeapp.generated.resources.estimate_baseline_tooltip_range
import plugintoolkit.composeapp.generated.resources.estimate_confidence_high
import plugintoolkit.composeapp.generated.resources.estimate_confidence_low
import plugintoolkit.composeapp.generated.resources.estimate_confidence_medium
import plugintoolkit.composeapp.generated.resources.estimate_duration_approx
import plugintoolkit.composeapp.generated.resources.estimate_duration_range
import plugintoolkit.composeapp.generated.resources.estimate_samples_count
import plugintoolkit.composeapp.generated.resources.estimate_samples_count_singular
import plugintoolkit.composeapp.generated.resources.estimate_source_deterministic
import plugintoolkit.composeapp.generated.resources.estimate_source_flow_composite
import plugintoolkit.composeapp.generated.resources.estimate_source_flow_history
import plugintoolkit.composeapp.generated.resources.estimate_source_target_fallback
import plugintoolkit.composeapp.generated.resources.job_eta_paused
import plugintoolkit.composeapp.generated.resources.job_eta_remaining

/** Debounce window applied before firing pre-run statistical time estimation off the EDT. */
internal const val PRE_RUN_ESTIMATE_DEBOUNCE_MS: Long = 250L

/** Lighter debounce window applied to baseline flow estimate pills during list/editor changes. */
internal const val BASELINE_ESTIMATE_DEBOUNCE_MS: Long = 150L

/** Interval between local UI ticks for active elapsed time and live ETA countdown. */
internal const val LIVE_ETA_TICK_INTERVAL_MS: Long = 1000L

private const val PERCENT_SCALE: Double = 100.0
private const val SINGLE_SAMPLE_COUNT: Int = 1

internal const val PRE_RUN_ESTIMATE_BANNER_TAG: String = "pre_run_estimate_banner"
internal const val ESTIMATE_BASELINE_PILL_TAG: String = "estimate_baseline_pill"
internal const val LIVE_ETA_TEXT_TAG: String = "live_eta_text"
internal const val PREDICTED_VS_ACTUAL_TILE_TAG: String = "predicted_vs_actual_tile"

/**
 * Structured display strings produced from a [TimeEstimate] for localized UI rendering.
 */
internal data class EstimateDisplayParts(
    val expected: String,
    val lower: String?,
    val upper: String?,
    val hasDistinctRange: Boolean,
    val confidence: EstimateConfidence,
    val source: EstimateSource,
    val sampleCount: Int
)

/**
 * Structured comparison data between a job's predicted total duration and actual duration.
 */
internal data class PredictedVsActualDisplay(
    val predicted: String,
    val actual: String,
    val deltaPercent: Int,
    val signedDeltaText: String
)

/**
 * Formats a usable [TimeEstimate] into compact duration parts using [FormatUtils.formatDuration].
 * Returns `null` when the estimate carries no usable expected duration.
 */
internal fun buildEstimateDisplayParts(estimate: TimeEstimate?): EstimateDisplayParts? {
    if (estimate == null || !estimate.hasEstimate) return null
    val expectedMs = estimate.expectedMs ?: return null
    val lowerMs = estimate.lowerBoundMs
    val upperMs = estimate.upperBoundMs
    val expected = FormatUtils.formatDuration(expectedMs)
    val lower = lowerMs?.let(FormatUtils::formatDuration)
    val upper = upperMs?.let(FormatUtils::formatDuration)
    val hasDistinctRange = lower != null && upper != null && lower != upper
    return EstimateDisplayParts(
        expected = expected,
        lower = lower,
        upper = upper,
        hasDistinctRange = hasDistinctRange,
        confidence = estimate.confidence,
        source = estimate.source,
        sampleCount = estimate.sampleCount
    )
}

/**
 * Returns whether local elapsed / ETA countdown timers should advance for the given [status].
 * Strictly `false` when paused or pause-requested so displayed values freeze cleanly.
 */
internal fun shouldTickLiveTiming(status: JobStatus): Boolean = status == JobStatus.Running

/**
 * Returns the remaining ETA in milliseconds to display for a job.
 *
 * When [status] is [JobStatus.Running], [elapsedSinceUpdateMs] is subtracted (clamped to `>= 0`).
 * For [JobStatus.Paused], [JobStatus.PauseRequested], and all non-running states, the snapshot
 * value is returned unchanged so the displayed ETA freezes cleanly without ticking down.
 */
internal fun resolveDisplayedRemainingEtaMs(
    progressRemainingMs: Long?,
    status: JobStatus,
    elapsedSinceUpdateMs: Long = 0L
): Long? {
    val base = progressRemainingMs?.coerceAtLeast(0L) ?: return null
    return if (shouldTickLiveTiming(status)) {
        (base - elapsedSinceUpdateMs.coerceAtLeast(0L)).coerceAtLeast(0L)
    } else {
        base
    }
}

/**
 * Computes active elapsed runtime for [job] at [now], honoring `accumulatedActiveMs` and
 * `currentSegmentStartedAt` so paused jobs remain frozen without counting idle paused time.
 */
internal fun computeDisplayedElapsedMs(job: BackgroundJob, now: Instant): Long {
    val metricsDuration = job.executionMetrics?.totalDurationMs
    if (
        metricsDuration != null &&
        (job.status == JobStatus.Completed || job.status == JobStatus.Failed || job.status == JobStatus.Cancelled)
    ) {
        return metricsDuration.coerceAtLeast(0L)
    }
    val accumulated = job.accumulatedActiveMs.coerceAtLeast(0L)
    val segmentStart = job.currentSegmentStartedAt
    val startedAt = job.startedAt
    return when {
        segmentStart != null && shouldTickLiveTiming(job.status) ->
            accumulated + (now - segmentStart).inWholeMilliseconds.coerceAtLeast(0L)
        accumulated > 0L -> accumulated
        job.status == JobStatus.Paused || job.status == JobStatus.PauseRequested -> accumulated
        startedAt != null -> {
            val end = job.completedAt ?: now
            (end - startedAt).inWholeMilliseconds.coerceAtLeast(0L)
        }
        else -> 0L
    }
}

/**
 * Builds structured predicted-vs-actual comparison details when both durations are available
 * and [estimatedTotalMs] is strictly positive.
 */
internal fun computePredictedVsActual(
    estimatedTotalMs: Long?,
    actualDurationMs: Long?
): PredictedVsActualDisplay? {
    if (estimatedTotalMs == null || estimatedTotalMs <= 0L) return null
    if (actualDurationMs == null || actualDurationMs < 0L) return null
    val deltaPct = (((actualDurationMs - estimatedTotalMs).toDouble() / estimatedTotalMs.toDouble()) * PERCENT_SCALE)
        .roundToInt()
    return PredictedVsActualDisplay(
        predicted = FormatUtils.formatDuration(estimatedTotalMs),
        actual = FormatUtils.formatDuration(actualDurationMs),
        deltaPercent = deltaPct,
        signedDeltaText = formatSignedDeltaPercent(deltaPct)
    )
}

/**
 * Formats an integer percentage difference with an explicit sign for positive values.
 */
internal fun formatSignedDeltaPercent(deltaPercent: Int): String =
    when {
        deltaPercent > 0 -> "+$deltaPercent%"
        else -> "$deltaPercent%"
    }

/**
 * Converts string-backed capability tester parameter values into typed [JsonElement] values
 * using [SettingsUtils.stringToJson] so estimation matches execution inputs.
 */
internal fun convertCapabilityParametersToJson(
    parameters: Map<String, ParameterMetadata>?,
    values: Map<String, String>
): Map<String, JsonElement> {
    if (parameters.isNullOrEmpty()) return emptyMap()
    val result = LinkedHashMap<String, JsonElement>(parameters.size)
    parameters.forEach { (name, meta) ->
        val rawValue = values[name]
        if (!rawValue.isNullOrBlank()) {
            result[name] = SettingsUtils.stringToJson(rawValue, meta.type)
        }
    }
    return result
}

/**
 * Converts string-backed flow runner parameter values into typed [JsonElement] values
 * keyed by `"${nodeId}_${portId}"` so estimation matches `FlowExecutionService`.
 */
internal fun convertFlowParametersToJson(
    parameters: List<FlowParameter>,
    values: Map<String, String>
): Map<String, JsonElement> {
    if (parameters.isEmpty()) return emptyMap()
    val result = LinkedHashMap<String, JsonElement>()
    parameters.forEach { param ->
        if (param.type == ParameterType.OUTPUT) return@forEach
        val key = "${param.nodeId}_${param.portId}"
        val rawValue = values[key] ?: param.defaultValue
        if (rawValue.isNotBlank()) {
            result[key] = SettingsUtils.stringToJson(rawValue, param.dataType)
        }
    }
    return result
}

/**
 * Computes a debounced, strictly off-EDT pre-run [TimeEstimate] for a capability invocation.
 * Respects `settings.jobs.enableTimeEstimation` and cancels cleanly on recomposition/disposal.
 */
@Composable
fun rememberDebouncedCapabilityEstimate(
    pluginId: String,
    capability: Capability,
    parameterValues: Map<String, String>,
    providedSettings: Map<String, JsonElement>,
    timeEstimationService: TimeEstimationService?,
    settingsRepository: SettingsRepository?,
    manifest: PluginManifest? = null
): TimeEstimate? {
    val settingsState = settingsRepository?.settings?.collectAsState()
    val isEnabled = settingsState?.value?.jobs?.enableTimeEstimation ?: true
    var estimate by remember(pluginId, capability.name) { mutableStateOf<TimeEstimate?>(null) }

    LaunchedEffect(pluginId, capability, parameterValues, providedSettings, manifest, isEnabled, timeEstimationService) {
        if (!isEnabled || timeEstimationService == null || pluginId.isBlank()) {
            estimate = null
            return@LaunchedEffect
        }
        delay(PRE_RUN_ESTIMATE_DEBOUNCE_MS)
        estimate = try {
            withContext(Dispatchers.IO) {
                val jsonParams = convertCapabilityParametersToJson(capability.parameters, parameterValues)
                timeEstimationService.estimateCapability(
                    pluginId = pluginId,
                    capability = capability,
                    parameters = jsonParams,
                    manifest = manifest,
                    effectivePluginSettings = providedSettings
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Logger.w(t) { "Failed to compute capability estimate for '$pluginId:${capability.name}'" }
            null
        }
    }
    return if (isEnabled) estimate else null
}

/**
 * Computes a debounced, strictly off-EDT pre-run [TimeEstimate] for a flow invocation.
 * Respects `settings.jobs.enableTimeEstimation` and cancels cleanly on recomposition/disposal.
 */
@Composable
fun rememberDebouncedFlowEstimate(
    flow: Flow?,
    flowParameters: List<FlowParameter>,
    parameterValues: Map<String, String>,
    timeEstimationService: TimeEstimationService?,
    settingsRepository: SettingsRepository?
): TimeEstimate? {
    val settingsState = settingsRepository?.settings?.collectAsState()
    val isEnabled = settingsState?.value?.jobs?.enableTimeEstimation ?: true
    var estimate by remember(flow?.name) { mutableStateOf<TimeEstimate?>(null) }

    LaunchedEffect(flow, flowParameters, parameterValues, isEnabled, timeEstimationService) {
        if (!isEnabled || timeEstimationService == null || flow == null) {
            estimate = null
            return@LaunchedEffect
        }
        delay(PRE_RUN_ESTIMATE_DEBOUNCE_MS)
        estimate = try {
            withContext(Dispatchers.IO) {
                val jsonParams = convertFlowParametersToJson(flowParameters, parameterValues)
                timeEstimationService.estimateFlow(
                    flow = flow,
                    parameters = jsonParams
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Logger.w(t) { "Failed to compute flow estimate for '${flow.name}'" }
            null
        }
    }
    return if (isEnabled) estimate else null
}

/**
 * Computes a lightweight asynchronous off-EDT baseline [TimeEstimate] for a flow card or editor
 * toolbar. Respects `settings.jobs.enableTimeEstimation` and cancels cleanly on disposal.
 */
@Composable
fun rememberFlowBaselineEstimate(
    flow: Flow?,
    timeEstimationService: TimeEstimationService?,
    settingsRepository: SettingsRepository?
): TimeEstimate? {
    val settingsState = settingsRepository?.settings?.collectAsState()
    val isEnabled = settingsState?.value?.jobs?.enableTimeEstimation ?: true
    var estimate by remember(flow?.name) { mutableStateOf<TimeEstimate?>(null) }

    LaunchedEffect(flow, isEnabled, timeEstimationService) {
        if (!isEnabled || timeEstimationService == null || flow == null || flow.name.isBlank()) {
            estimate = null
            return@LaunchedEffect
        }
        delay(BASELINE_ESTIMATE_DEBOUNCE_MS)
        estimate = try {
            withContext(Dispatchers.IO) {
                timeEstimationService.estimateFlow(flow = flow, parameters = emptyMap())
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Logger.w(t) { "Failed to compute baseline estimate for flow '${flow.name}'" }
            null
        }
    }
    return if (isEnabled) estimate else null
}

/**
 * Material 3 Expressive pre-run estimate banner rendered in capability and flow runners.
 * Hidden cleanly when estimation is disabled or no statistical estimate is available.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PreRunEstimateBanner(
    estimate: TimeEstimate?,
    modifier: Modifier = Modifier
) {
    val parts = buildEstimateDisplayParts(estimate) ?: return
    val (containerColor, contentColor) = resolveConfidenceColors(parts.confidence)
    val confidenceText = resolveConfidenceLabel(parts.confidence)
    val sourceText = resolveSourceLabel(parts.source)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag(PRE_RUN_ESTIMATE_BANNER_TAG),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = ToolkitTheme.shapes.large
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ToolkitTheme.spacing.medium, vertical = ToolkitTheme.spacing.small),
            verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.extraSmall)
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.small),
                verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.extraSmall),
                itemVerticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Schedule,
                    contentDescription = null,
                    modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall),
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = stringResource(Res.string.estimate_banner_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = stringResource(Res.string.estimate_duration_approx, parts.expected),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Bold
                )
                if (parts.hasDistinctRange && parts.lower != null && parts.upper != null) {
                    Text(
                        text = stringResource(Res.string.estimate_duration_range, parts.lower, parts.upper),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                ToolkitChip(
                    text = confidenceText,
                    containerColor = containerColor,
                    contentColor = contentColor,
                    style = ToolkitChipStyle.Filled,
                    fontWeight = FontWeight.SemiBold
                )
                val metaLabel = when {
                    sourceText != null -> sourceText
                    parts.sampleCount == SINGLE_SAMPLE_COUNT ->
                        stringResource(Res.string.estimate_samples_count_singular)
                    parts.sampleCount > SINGLE_SAMPLE_COUNT ->
                        stringResource(Res.string.estimate_samples_count, parts.sampleCount)
                    else -> null
                }
                if (metaLabel != null) {
                    Text(
                        text = metaLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
            }

            val warnings = estimate?.warnings.orEmpty()
            if (warnings.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.extraSmall)
                ) {
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = null,
                        modifier = Modifier.size(ToolkitTheme.dimensions.iconExtraSmall),
                        tint = ToolkitTheme.colors.warning
                    )
                    Text(
                        text = warnings.first(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/**
 * Compact baseline estimate pill for [FlowCard] and [FlowEditorTopBar].
 * Displays the expected duration with semantic confidence tinting and a detailed tooltip.
 */
@Composable
fun TimeEstimateBaselinePill(
    estimate: TimeEstimate?,
    modifier: Modifier = Modifier
) {
    val parts = buildEstimateDisplayParts(estimate) ?: return
    val (containerColor, contentColor) = resolveConfidenceColors(parts.confidence)
    val confidenceText = resolveConfidenceLabel(parts.confidence)
    val tooltipText = if (parts.hasDistinctRange && parts.lower != null && parts.upper != null) {
        stringResource(Res.string.estimate_baseline_tooltip_range, parts.expected, parts.lower, parts.upper, confidenceText)
    } else {
        stringResource(Res.string.estimate_baseline_tooltip, parts.expected, confidenceText)
    }

    ToolkitTooltipBox(
        tooltip = tooltipText,
        modifier = modifier.testTag(ESTIMATE_BASELINE_PILL_TAG)
    ) {
        ToolkitChip(
            text = stringResource(Res.string.estimate_duration_approx, parts.expected),
            icon = {
                Icon(
                    imageVector = Icons.Default.Schedule,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(ToolkitTheme.dimensions.iconExtraSmall)
                )
            },
            containerColor = containerColor,
            contentColor = contentColor,
            style = ToolkitChipStyle.Tinted,
            fontWeight = FontWeight.SemiBold
        )
    }
}

/**
 * Live remaining ETA text displayed alongside [ElapsedTimeText] in active job progress sections.
 * Freezes cleanly when the job is [JobStatus.Paused] or [JobStatus.PauseRequested].
 */
@Composable
internal fun LiveEtaText(
    job: BackgroundJob,
    progress: JobProgress,
    modifier: Modifier = Modifier
) {
    val baseRemainingMs = progress.estimatedRemainingMs ?: return
    var elapsedSinceUpdateMs by remember(job.id, baseRemainingMs, job.status) { mutableStateOf(0L) }

    LaunchedEffect(job.id, baseRemainingMs, job.status) {
        elapsedSinceUpdateMs = 0L
        if (shouldTickLiveTiming(job.status)) {
            while (true) {
                delay(LIVE_ETA_TICK_INTERVAL_MS)
                elapsedSinceUpdateMs += LIVE_ETA_TICK_INTERVAL_MS
            }
        }
    }

    val displayedRemainingMs = resolveDisplayedRemainingEtaMs(
        progressRemainingMs = baseRemainingMs,
        status = job.status,
        elapsedSinceUpdateMs = elapsedSinceUpdateMs
    ) ?: return

    val formattedEta = FormatUtils.formatDuration(displayedRemainingMs)
    val isPausedLike = job.status == JobStatus.Paused || job.status == JobStatus.PauseRequested
    val labelText = if (isPausedLike) {
        stringResource(Res.string.job_eta_paused, formattedEta)
    } else {
        stringResource(Res.string.job_eta_remaining, formattedEta)
    }

    val textColor = when (progress.estimateConfidence) {
        EstimateConfidence.HIGH -> ToolkitTheme.colors.success
        EstimateConfidence.LOW -> ToolkitTheme.colors.warning
        EstimateConfidence.MEDIUM -> MaterialTheme.colorScheme.onSurfaceVariant
        EstimateConfidence.NONE, null -> MaterialTheme.colorScheme.outline
    }

    Row(
        modifier = modifier.testTag(LIVE_ETA_TEXT_TAG),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.Schedule,
            contentDescription = null,
            modifier = Modifier.size(ToolkitTheme.dimensions.iconExtraSmall),
            tint = textColor
        )
        Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraExtraSmall))
        Text(
            text = labelText,
            style = MaterialTheme.typography.labelSmall,
            color = textColor,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun resolveConfidenceColors(confidence: EstimateConfidence): Pair<Color, Color> =
    when (confidence) {
        EstimateConfidence.HIGH -> ToolkitTheme.colors.successContainer to ToolkitTheme.colors.onSuccessContainer
        EstimateConfidence.MEDIUM -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        EstimateConfidence.LOW -> ToolkitTheme.colors.warningContainer to ToolkitTheme.colors.onWarningContainer
        EstimateConfidence.NONE -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }

@Composable
private fun resolveConfidenceLabel(confidence: EstimateConfidence): String =
    when (confidence) {
        EstimateConfidence.HIGH -> stringResource(Res.string.estimate_confidence_high)
        EstimateConfidence.MEDIUM -> stringResource(Res.string.estimate_confidence_medium)
        EstimateConfidence.LOW -> stringResource(Res.string.estimate_confidence_low)
        EstimateConfidence.NONE -> stringResource(Res.string.estimate_confidence_low)
    }

@Composable
private fun resolveSourceLabel(source: EstimateSource): String? =
    when (source) {
        EstimateSource.DETERMINISTIC -> stringResource(Res.string.estimate_source_deterministic)
        EstimateSource.FLOW_COMPOSITE -> stringResource(Res.string.estimate_source_flow_composite)
        EstimateSource.FLOW_HISTORY -> stringResource(Res.string.estimate_source_flow_history)
        EstimateSource.TARGET_REGRESSION, EstimateSource.TARGET_MEDIAN -> stringResource(Res.string.estimate_source_target_fallback)
        EstimateSource.EXACT_REGRESSION, EstimateSource.EXACT_MEDIAN, EstimateSource.NONE -> null
    }
