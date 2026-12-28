package org.wip.plugintoolkit.shared.components.plugin

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import org.wip.plugintoolkit.shared.components.PaneAttachmentEdge
import org.wip.plugintoolkit.shared.components.ResizablePaneDragPhysics
import org.wip.plugintoolkit.shared.components.ResizablePaneDragSnapshot
import org.wip.plugintoolkit.shared.components.ToolkitPaneResizeHandle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.UnfoldLess
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import org.wip.plugintoolkit.shared.components.ToolkitLinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import kotlin.time.Clock
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.core.utils.PlatformUtils
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.model.JobType
import org.wip.plugintoolkit.features.job.ui.StatusBadge
import org.wip.plugintoolkit.features.shortcuts.model.ShortcutActionId
import org.wip.plugintoolkit.features.shortcuts.ui.LocalShortcutManager
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.action_clear
import plugintoolkit.composeapp.generated.resources.action_collapse_terminal
import plugintoolkit.composeapp.generated.resources.action_copy_logs
import plugintoolkit.composeapp.generated.resources.action_delete
import plugintoolkit.composeapp.generated.resources.action_expand_terminal
import plugintoolkit.composeapp.generated.resources.action_export
import plugintoolkit.composeapp.generated.resources.action_force_cancel
import plugintoolkit.composeapp.generated.resources.action_pause
import plugintoolkit.composeapp.generated.resources.action_reprocess
import plugintoolkit.composeapp.generated.resources.action_restart
import plugintoolkit.composeapp.generated.resources.action_resume
import plugintoolkit.composeapp.generated.resources.action_toggle_details
import plugintoolkit.composeapp.generated.resources.dialog_cancel
import plugintoolkit.composeapp.generated.resources.flow_console_logs_title
import plugintoolkit.composeapp.generated.resources.flow_files_stored_toast
import org.wip.plugintoolkit.features.settings.logic.SettingsPersistence
import plugintoolkit.composeapp.generated.resources.flow_output_results_title
import plugintoolkit.composeapp.generated.resources.flow_run_id_label
import plugintoolkit.composeapp.generated.resources.flow_triggered_label
import plugintoolkit.composeapp.generated.resources.job_capability_breakdown_title
import org.wip.plugintoolkit.api.ProgressDisplayMode
import org.wip.plugintoolkit.core.utils.FormatUtils
import plugintoolkit.composeapp.generated.resources.job_secondary_progress_label
import plugintoolkit.composeapp.generated.resources.job_completed_at_label
import plugintoolkit.composeapp.generated.resources.job_copy_logs_success_toast
import plugintoolkit.composeapp.generated.resources.job_duration_label
import plugintoolkit.composeapp.generated.resources.job_execution_result_title
import plugintoolkit.composeapp.generated.resources.job_export_success_toast
import plugintoolkit.composeapp.generated.resources.job_peak_memory_label
import plugintoolkit.composeapp.generated.resources.job_started_at_label
import plugintoolkit.composeapp.generated.resources.job_total_memory_label
import plugintoolkit.composeapp.generated.resources.plugin_executing_progress
import plugintoolkit.composeapp.generated.resources.plugin_execution_id_format
import plugintoolkit.composeapp.generated.resources.setting_auto_scroll

/**
 * Header section of a job result card displaying job identification, type, status, and control icons.
 */
@Composable
internal fun JobResultCardHeader(
    job: BackgroundJob,
    expanded: Boolean,
    hasDetails: Boolean,
    onToggleExpand: () -> Unit,
    onDelete: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                imageVector = Icons.Default.History,
                contentDescription = null,
                modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall),
                tint = MaterialTheme.colorScheme.outline
            )
            Spacer(modifier = Modifier.width(ToolkitTheme.spacing.small))

            val title = if (job.type == JobType.Flow) {
                stringResource(Res.string.flow_run_id_label, job.id.takeLast(12))
            } else {
                stringResource(Res.string.plugin_execution_id_format, job.id)
            }

            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(Res.string.flow_triggered_label, job.enqueuedAt.toString()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusBadge(job.status)
            Spacer(modifier = Modifier.width(ToolkitTheme.spacing.small))

            if (onDelete != null) {
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(ToolkitTheme.dimensions.iconMedium)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(Res.string.action_delete),
                        modifier = Modifier.size(ToolkitTheme.dimensions.circularProgressSize),
                        tint = MaterialTheme.colorScheme.outline
                    )
                }
            }

            if (hasDetails) {
                IconButton(
                    onClick = onToggleExpand,
                    modifier = Modifier.size(ToolkitTheme.dimensions.iconMedium)
                ) {
                    Icon(
                        imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                        contentDescription = stringResource(Res.string.action_toggle_details),
                        modifier = Modifier.size(ToolkitTheme.dimensions.iconMediumLarge),
                        tint = MaterialTheme.colorScheme.outline
                    )
                }
            }
        }
    }
}

/**
 * Progress section showing primary execution progress and sub-capability progresses for active jobs.
 */
@Composable
internal fun JobResultProgressSection(
    job: BackgroundJob,
    progress: JobProgress,
    modifier: Modifier = Modifier
) {
    val isAnimating = isJobProgressAnimating(job.status)
    val linearBarModifier = jobProgressBarModifier(isAnimating)

    Column(modifier = modifier.fillMaxWidth()) {
        // Main Progress Indicator
        ToolkitLinearProgressIndicator(
            progress = if (progress.mainDisplayMode == ProgressDisplayMode.INDETERMINATE && isAnimating) null else progress.mainProgress,
            wavy = isAnimating,
            modifier = linearBarModifier,
            color = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceVariant
        )
        Spacer(modifier = Modifier.height(ToolkitTheme.spacing.extraSmall))

        val mainPct = (progress.mainProgress * 100).toInt().coerceIn(0, 100)
        val mainCurrent = progress.mainCurrent
        val mainTotal = progress.mainTotal
        val mainMessage = progress.mainMessage
        val mainText = when (progress.mainDisplayMode) {
            ProgressDisplayMode.RATIO -> {
                if (mainCurrent != null && mainTotal != null) {
                    val curStr = FormatUtils.formatProgressValue(mainCurrent)
                    val totStr = FormatUtils.formatProgressValue(mainTotal)
                    val unitStr = if (!progress.mainUnit.isNullOrBlank()) " ${progress.mainUnit}" else ""
                    "$curStr / $totStr$unitStr ($mainPct%)"
                } else {
                    stringResource(Res.string.plugin_executing_progress, mainPct)
                }
            }
            ProgressDisplayMode.INDETERMINATE -> {
                mainMessage ?: stringResource(Res.string.plugin_executing_progress, mainPct)
            }
            ProgressDisplayMode.PERCENTAGE -> {
                stringResource(Res.string.plugin_executing_progress, mainPct)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f, fill = false)) {
                Text(
                    text = mainText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
                if (!mainMessage.isNullOrBlank() && progress.mainDisplayMode != ProgressDisplayMode.INDETERMINATE) {
                    Spacer(modifier = Modifier.height(ToolkitTheme.spacing.extraSmall))
                    Text(
                        text = mainMessage,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            ElapsedTimeText(job = job)
        }

        // Secondary Progress Bar
        val secProgress = progress.secondaryProgress
        val secMessage = progress.secondaryMessage
        val secCurrent = progress.secondaryCurrent
        val secTotal = progress.secondaryTotal
        val hasSecondary = secProgress != null || !secMessage.isNullOrBlank()
        if (hasSecondary) {
            Spacer(modifier = Modifier.height(ToolkitTheme.spacing.small))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = secMessage ?: stringResource(Res.string.job_secondary_progress_label),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    fontWeight = FontWeight.Medium
                )
                if (secProgress != null && progress.secondaryDisplayMode != ProgressDisplayMode.INDETERMINATE) {
                    val secPct = (secProgress * 100).toInt().coerceIn(0, 100)
                    val secText = if (progress.secondaryDisplayMode == ProgressDisplayMode.RATIO && secCurrent != null && secTotal != null) {
                        val curStr = FormatUtils.formatProgressValue(secCurrent)
                        val totStr = FormatUtils.formatProgressValue(secTotal)
                        val unitStr = if (!progress.secondaryUnit.isNullOrBlank()) " ${progress.secondaryUnit}" else ""
                        "$curStr / $totStr$unitStr ($secPct%)"
                    } else {
                        "$secPct%"
                    }
                    Text(
                        text = secText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
            }
            Spacer(modifier = Modifier.height(ToolkitTheme.spacing.extraSmall))
            if (progress.secondaryDisplayMode == ProgressDisplayMode.INDETERMINATE || (secProgress == null && !secMessage.isNullOrBlank())) {
                ToolkitLinearProgressIndicator(
                    progress = if (isAnimating) null else (secProgress ?: 0f),
                    wavy = isAnimating,
                    modifier = linearBarModifier,
                    color = MaterialTheme.colorScheme.tertiary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            } else if (secProgress != null) {
                ToolkitLinearProgressIndicator(
                    progress = secProgress,
                    wavy = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(ToolkitTheme.dimensions.capabilityProgressBarHeight),
                    color = MaterialTheme.colorScheme.tertiary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            }
        }

        // Sub-progresses / capabilities progress
        val allSubKeys = (progress.capabilitiesDetailedProgress.keys + progress.capabilitiesProgress.keys).distinct()
        allSubKeys.forEach { subKey ->
            val detailed = progress.capabilitiesDetailedProgress[subKey]
            val subProg = detailed?.progress ?: progress.capabilitiesProgress[subKey] ?: 0f
            val subPct = (subProg * 100).toInt().coerceIn(0, 100)

            val subCurrent = detailed?.current
            val subTotal = detailed?.total
            val subMsg = detailed?.message
            val subSecProgress = detailed?.secondaryProgress
            val subSecMessage = detailed?.secondaryMessage

            val labelText = if (detailed != null && detailed.displayMode == ProgressDisplayMode.RATIO && subCurrent != null && subTotal != null) {
                val curStr = FormatUtils.formatProgressValue(subCurrent)
                val totStr = FormatUtils.formatProgressValue(subTotal)
                val unitStr = if (!detailed.unit.isNullOrBlank()) " ${detailed.unit}" else ""
                "$subKey ($curStr / $totStr$unitStr - $subPct%)"
            } else {
                "$subKey ($subPct%)"
            }

            Spacer(modifier = Modifier.height(ToolkitTheme.spacing.small))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = labelText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary,
                    fontWeight = FontWeight.Medium
                )
                if (!subMsg.isNullOrBlank()) {
                    Text(
                        text = subMsg,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
            }
            Spacer(modifier = Modifier.height(ToolkitTheme.spacing.extraSmall))
            if (detailed?.displayMode == ProgressDisplayMode.INDETERMINATE) {
                ToolkitLinearProgressIndicator(
                    progress = if (isAnimating) null else subProg,
                    wavy = isAnimating,
                    modifier = linearBarModifier,
                    color = MaterialTheme.colorScheme.secondary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            } else {
                ToolkitLinearProgressIndicator(
                    progress = subProg,
                    wavy = isAnimating,
                    modifier = linearBarModifier,
                    color = MaterialTheme.colorScheme.secondary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            }

            // Sub-item secondary progress if present
            if (subSecProgress != null || !subSecMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(ToolkitTheme.spacing.extraSmall))
                if (!subSecMessage.isNullOrBlank()) {
                    Text(
                        text = subSecMessage,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
                if (subSecProgress != null) {
                    ToolkitLinearProgressIndicator(
                        progress = subSecProgress,
                        wavy = false,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(ToolkitTheme.dimensions.capabilityProgressBarHeight),
                        color = MaterialTheme.colorScheme.tertiary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                }
            }
        }
    }
}

/**
 * Outputs and errors display section for completed, failed, or cancelled jobs.
 */
@Composable
internal fun JobResultOutputsSection(
    job: BackgroundJob,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth()) {
        when (job.status) {
            JobStatus.Completed -> {
                if (job.type == JobType.Flow) {
                    val outputsParsed = remember(job.result) {
                        try {
                            job.result?.let {
                                Json.decodeFromString<Map<String, JsonElement>>(it)
                            } ?: emptyMap()
                        } catch (e: Exception) {
                            emptyMap()
                        }
                    }

                    if (outputsParsed.isNotEmpty()) {
                        Text(
                            text = stringResource(Res.string.flow_output_results_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(ToolkitTheme.spacing.small))
                        SelectionContainer {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.extraSmall),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(
                                        MaterialTheme.colorScheme.surfaceContainerLow,
                                        MaterialTheme.shapes.medium
                                    )
                                    .padding(ToolkitTheme.spacing.medium)
                            ) {
                                outputsParsed.forEach { (portName, element) ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = portName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = when (element) {
                                                is JsonPrimitive -> {
                                                    if (element.isString) element.content else element.toString()
                                                }
                                                else -> element.toString()
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontFamily = ToolkitTheme.codeFontFamily,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(ToolkitTheme.spacing.medium))
                    }
                } else {
                    val jsonResult = remember(job.result) {
                        job.result?.let {
                            try {
                                Json.parseToJsonElement(it)
                            } catch (e: Exception) {
                                JsonNull
                            }
                        } ?: JsonNull
                    }

                    Text(
                        text = stringResource(Res.string.job_execution_result_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(ToolkitTheme.spacing.small))
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        shape = ToolkitTheme.shapes.large,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        SelectionContainer {
                            Text(
                                text = jsonResult.toString(),
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = ToolkitTheme.codeFontFamily,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(ToolkitTheme.spacing.medium)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(ToolkitTheme.spacing.medium))
                }
            }

            JobStatus.Failed, JobStatus.Cancelled -> {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(ToolkitTheme.spacing.medium),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Error,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.width(ToolkitTheme.spacing.medium))
                        Text(
                            text = job.errorMessage ?: job.status.name,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
                Spacer(modifier = Modifier.height(ToolkitTheme.spacing.medium))
            }

            else -> {}
        }
    }
}

/**
 * Calculates the new height in pixels after a drag offset, constrained by min and max bounds.
 */
internal fun calculateResizedLogHeightPx(
    currentHeightPx: Float,
    deltaY: Float,
    minHeightPx: Float,
    maxHeightPx: Float
): Float = (currentHeightPx + deltaY).coerceIn(minHeightPx, maxHeightPx)

/**
 * Calculates toggled terminal height between default and expanded states.
 */
internal fun calculateToggledLogHeight(
    currentHeight: Dp,
    defaultHeight: Dp,
    expandedHeight: Dp
): Dp = if (currentHeight > defaultHeight) defaultHeight else expandedHeight

/**
 * Terminal console output section featuring an expand/collapse toggle and a spring-driven
 * resizable drag handle with two-stage drag-to-collapse and drag-to-open.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun JobResultConsoleSection(
    logs: List<String>,
    listState: LazyListState,
    logHeight: Dp,
    onLogHeightChange: (Dp) -> Unit,
    minLogHeight: Dp,
    maxLogHeight: Dp,
    defaultLogHeight: Dp = ToolkitTheme.dimensions.logTerminalDefaultHeight,
    modifier: Modifier = Modifier
) {
    val uriHandler = LocalUriHandler.current
    val motion = MaterialTheme.motionScheme
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val currentOnLogHeightChange by rememberUpdatedState(onLogHeightChange)
    val collapseThreshold = ToolkitTheme.dimensions.paneVerticalCollapseDragThreshold
    val expandThreshold = ToolkitTheme.dimensions.paneExpandDragThreshold
    val magneticSnap = ToolkitTheme.dimensions.paneMagneticSnapThreshold
    val collapseAnimSpec = remember {
        spring<Float>(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMedium
        )
    }

    var dragSnapshot by remember {
        mutableStateOf(
            ResizablePaneDragSnapshot(
                isExpanded = true,
                visibleSizeDp = logHeight.value,
                lastExpandedSizeDp = logHeight.value
            )
        )
    }
    var isDragging by remember { mutableStateOf(false) }
    val animatedHeightDp = remember { Animatable(logHeight.value) }

    LaunchedEffect(logHeight) {
        if (!isDragging && dragSnapshot.isExpanded && kotlin.math.abs(animatedHeightDp.targetValue - logHeight.value) > 0.5f) {
            dragSnapshot = dragSnapshot.copy(visibleSizeDp = logHeight.value, lastExpandedSizeDp = logHeight.value)
            animatedHeightDp.animateTo(logHeight.value, animationSpec = motion.defaultSpatialSpec())
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(Res.string.flow_console_logs_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val isExpanded = dragSnapshot.isExpanded && logHeight > defaultLogHeight
            val expandedHeight = ToolkitTheme.dimensions.logTerminalExpandedHeight
            IconButton(
                onClick = {
                    val target = if (!dragSnapshot.isExpanded) {
                        defaultLogHeight
                    } else {
                        calculateToggledLogHeight(logHeight, defaultLogHeight, expandedHeight)
                    }
                    dragSnapshot = dragSnapshot.copy(
                        isExpanded = true,
                        visibleSizeDp = target.value,
                        lastExpandedSizeDp = target.value,
                        overDragCollapseDp = 0f,
                        dragOpenProgressDp = 0f
                    )
                    onLogHeightChange(target)
                    scope.launch {
                        animatedHeightDp.animateTo(target.value, animationSpec = motion.defaultSpatialSpec())
                    }
                },
                modifier = Modifier.size(ToolkitTheme.dimensions.iconMedium)
            ) {
                Icon(
                    imageVector = if (isExpanded) Icons.Default.UnfoldLess else Icons.Default.UnfoldMore,
                    contentDescription = stringResource(
                        if (isExpanded) Res.string.action_collapse_terminal else Res.string.action_expand_terminal
                    ),
                    modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall),
                    tint = MaterialTheme.colorScheme.outline
                )
            }
        }
        Spacer(modifier = Modifier.height(ToolkitTheme.spacing.small))

        val renderedHeightDp = animatedHeightDp.value.coerceAtLeast(0f).dp
        if (renderedHeightDp.value > 0.5f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(renderedHeightDp)
                    .clip(ToolkitTheme.shapes.large)
                    .background(
                        MaterialTheme.colorScheme.surfaceContainerLowest,
                        ToolkitTheme.shapes.large
                    )
                    .padding(ToolkitTheme.spacing.medium)
            ) {
                TerminalView(
                    logs = logs,
                    listState = listState,
                    onOpenUrl = { url -> uriHandler.openUri(url) },
                    onOpenFolder = { path -> PlatformUtils.openFolder(path) }
                )
            }
        }

        ToolkitPaneResizeHandle(
            edge = PaneAttachmentEdge.Top,
            isExpanded = dragSnapshot.isExpanded,
            isDragging = isDragging,
            collapseIntentProgress = dragSnapshot.collapseIntentProgress(collapseThreshold.value),
            expandIntentProgress = dragSnapshot.expandIntentProgress(expandThreshold.value),
            tooltip = stringResource(
                if (dragSnapshot.isExpanded) Res.string.action_collapse_terminal else Res.string.action_expand_terminal
            ),
            onClick = {
                val next = ResizablePaneDragPhysics.toggle(
                    state = dragSnapshot,
                    minSizeDp = minLogHeight.value,
                    maxSizeDp = maxLogHeight.value
                )
                dragSnapshot = next
                if (next.isExpanded) {
                    currentOnLogHeightChange(next.visibleSizeDp.dp)
                }
                scope.launch {
                    animatedHeightDp.animateTo(
                        targetValue = next.visibleSizeDp,
                        animationSpec = if (next.isExpanded) motion.defaultSpatialSpec() else collapseAnimSpec
                    )
                }
            },
            onDragStart = {
                isDragging = true
                dragSnapshot = ResizablePaneDragPhysics.onDragStart(dragSnapshot)
            },
            onDragDelta = { _, deltaY ->
                val deltaDp = with(density) { deltaY.toDp().value }
                val next = ResizablePaneDragPhysics.onDragDelta(
                    state = dragSnapshot,
                    expandDeltaDp = deltaDp,
                    minSizeDp = minLogHeight.value,
                    maxSizeDp = maxLogHeight.value,
                    collapseThresholdDp = collapseThreshold.value,
                    expandThresholdDp = expandThreshold.value,
                    collapsible = true
                )
                dragSnapshot = next
                if (next.isExpanded) {
                    currentOnLogHeightChange(next.visibleSizeDp.dp)
                }
                scope.launch { animatedHeightDp.snapTo(next.visibleSizeDp) }
            },
            onDragEnd = { _, velocityY ->
                isDragging = false
                val velocityDp = with(density) { velocityY.toDp().value }
                val settled = ResizablePaneDragPhysics.onDragEnd(
                    state = dragSnapshot,
                    defaultSizeDp = defaultLogHeight.value,
                    minSizeDp = minLogHeight.value,
                    maxSizeDp = maxLogHeight.value,
                    magneticSnapDp = magneticSnap.value,
                    collapseThresholdDp = collapseThreshold.value,
                    expandThresholdDp = expandThreshold.value,
                    collapsible = true,
                    releaseExpandVelocityDpPerSec = velocityDp
                )
                dragSnapshot = settled
                if (settled.isExpanded) {
                    currentOnLogHeightChange(settled.visibleSizeDp.dp)
                }
                scope.launch {
                    animatedHeightDp.animateTo(
                        targetValue = settled.visibleSizeDp,
                        animationSpec = motion.defaultSpatialSpec(),
                        initialVelocity = velocityDp
                    )
                }
            }
        )
    }
}

/**
 * Bottom actions bar allowing users to auto-scroll, copy, export, resume, pause, cancel, and clear jobs.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun JobResultActionsRow(
    job: BackgroundJob,
    logs: List<String>,
    expanded: Boolean,
    autoScroll: Boolean,
    onAutoScrollChange: (Boolean) -> Unit,
    onScrollToBottom: () -> Unit,
    onPause: (() -> Unit)?,
    onResume: (() -> Unit)?,
    onRestart: (() -> Unit)? = null,
    onCancel: ((Boolean) -> Unit)?,
    onClear: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val coroutineScope = rememberCoroutineScope()
    val notificationService: NotificationService = koinInject()
    val clipboardManager = LocalClipboardManager.current
    val shortcutManager = LocalShortcutManager.current

    Row(
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth()
    ) {
        if (expanded) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = autoScroll,
                    onCheckedChange = { isChecked ->
                        onAutoScrollChange(isChecked)
                        if (isChecked && logs.isNotEmpty()) {
                            onScrollToBottom()
                        }
                    }
                )
                Spacer(modifier = Modifier.width(ToolkitTheme.spacing.small))
                Text(
                    text = stringResource(Res.string.setting_auto_scroll),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            Spacer(modifier = Modifier.weight(1f))
        }

        Row(horizontalArrangement = Arrangement.End) {
            if (logs.isNotEmpty()) {
                val copySuccessMsg = stringResource(Res.string.job_copy_logs_success_toast)
                TextButton(
                    onClick = {
                        clipboardManager.setText(AnnotatedString(logs.joinToString("\n")))
                        notificationService.toast(copySuccessMsg)
                    }
                ) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = stringResource(Res.string.action_copy_logs)
                    )
                    Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraSmall))
                    Text(stringResource(Res.string.action_copy_logs))
                }
            }

            val canExport = logs.isNotEmpty() || job.executionMetrics != null || job.result != null
            if (canExport) {
                val exportSuccessMsg = stringResource(Res.string.job_export_success_toast)
                val startedAtLabel = stringResource(Res.string.job_started_at_label)
                val completedAtLabel = stringResource(Res.string.job_completed_at_label)
                val durationLabel = stringResource(Res.string.job_duration_label)
                val memoryLabel = stringResource(Res.string.job_peak_memory_label)
                val totalMemoryLabel = stringResource(Res.string.job_total_memory_label)
                val capBreakdownLabel = stringResource(Res.string.job_capability_breakdown_title)

                TextButton(
                    onClick = {
                        coroutineScope.launch {
                            val dateStr = job.enqueuedAt.toString().take(19).replace(":", "-").replace("T", "_")
                            val baseName = "${job.name}_$dateStr"
                            val reportContent = buildJobExportReport(
                                job = job,
                                logs = logs,
                                startedAtLabel = startedAtLabel,
                                completedAtLabel = completedAtLabel,
                                durationLabel = durationLabel,
                                memoryLabel = memoryLabel,
                                capabilityBreakdownLabel = capBreakdownLabel,
                                totalMemoryLabel = totalMemoryLabel
                            )
                            val savedPath = PlatformUtils.saveFile(baseName, "txt", reportContent.encodeToByteArray())
                            if (savedPath != null) {
                                notificationService.toast(exportSuccessMsg)
                            }
                        }
                    }
                ) {
                    Icon(
                        imageVector = Icons.Default.Download,
                        contentDescription = stringResource(Res.string.action_export)
                    )
                    Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraSmall))
                    Text(stringResource(Res.string.action_export))
                }
            }

            if (job.status == JobStatus.Paused && onResume != null) {
                TextButton(onClick = onResume) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = stringResource(Res.string.action_resume)
                    )
                    Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraSmall))
                    Text(stringResource(Res.string.action_resume))
                }
            }

            if (job.status == JobStatus.Failed && job.resumeState != null && onResume != null) {
                TextButton(onClick = onResume) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(Res.string.action_reprocess)
                    )
                    Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraSmall))
                    Text(stringResource(Res.string.action_reprocess))
                }
            }

            if ((job.status == JobStatus.Completed || job.status == JobStatus.Failed || job.status == JobStatus.Cancelled) && onRestart != null) {
                TextButton(onClick = onRestart) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(Res.string.action_restart)
                    )
                    Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraSmall))
                    Text(stringResource(Res.string.action_restart))
                }
            }

            if (job.isPausable && (job.status == JobStatus.Running || job.status == JobStatus.Queued) && onPause != null) {
                TextButton(onClick = onPause) {
                    Icon(
                        imageVector = Icons.Default.Pause,
                        contentDescription = stringResource(Res.string.action_pause)
                    )
                    Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraSmall))
                    Text(stringResource(Res.string.action_pause))
                }
            }

            if (job.status != JobStatus.Completed && job.status != JobStatus.Cancelled && job.status != JobStatus.Failed && onCancel != null) {
                var isForceCancelPressed by remember { mutableStateOf(false) }
                TextButton(
                    onClick = { onCancel(isForceCancelPressed) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.onPointerEvent(PointerEventType.Press) {
                        val isForce = shortcutManager?.isActionTriggered(
                            ShortcutActionId.JOB_FORCE_CANCEL,
                            it.keyboardModifiers
                        ) ?: false
                        val isSkip = shortcutManager?.isActionTriggered(
                            ShortcutActionId.SKIP_CONFIRMATION,
                            it.keyboardModifiers
                        ) ?: false
                        isForceCancelPressed = isForce || isSkip || (shortcutManager == null && it.keyboardModifiers.isShiftPressed)
                    }
                ) {
                    Icon(
                        imageVector = Icons.Default.Cancel,
                        contentDescription = if (isForceCancelPressed) stringResource(Res.string.action_force_cancel) else stringResource(Res.string.dialog_cancel)
                    )
                    Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraSmall))
                    Text(if (isForceCancelPressed) stringResource(Res.string.action_force_cancel) else stringResource(Res.string.dialog_cancel))
                }
            }

            if ((job.status == JobStatus.Completed || job.status == JobStatus.Cancelled || job.status == JobStatus.Failed) && onClear != null) {
                TextButton(
                    onClick = onClear,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.outline)
                ) {
                    Icon(
                        imageVector = Icons.Default.Cancel,
                        contentDescription = stringResource(Res.string.action_clear)
                    )
                    Spacer(modifier = Modifier.width(ToolkitTheme.spacing.extraSmall))
                    Text(stringResource(Res.string.action_clear))
                }
            }
        }
    }
}

/**
 * Ticker text displaying elapsed runtime duration for running or completed jobs.
 */
@Composable
internal fun ElapsedTimeText(
    job: BackgroundJob,
    modifier: Modifier = Modifier
) {
    var ticker by remember { mutableStateOf(0) }
    LaunchedEffect(job.id, job.status) {
        if (job.status == JobStatus.Running) {
            while (true) {
                delay(1000)
                ticker++
            }
        }
    }
    val displayTime = if (ticker >= 0) {
        val end = job.completedAt ?: Clock.System.now()
        val start = job.startedAt
        if (start != null) (end - start).inWholeMilliseconds else 0L
    } else 0L

    Text(
        text = formatDuration(displayTime),
        style = MaterialTheme.typography.labelSmall,
        modifier = modifier
    )
}

