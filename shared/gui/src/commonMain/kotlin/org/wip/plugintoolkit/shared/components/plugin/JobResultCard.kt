package org.wip.plugintoolkit.shared.components.plugin

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DividerDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.features.job.model.BackgroundJob
import org.wip.plugintoolkit.features.job.model.JobProgress
import org.wip.plugintoolkit.features.job.model.JobStatus
import org.wip.plugintoolkit.features.job.viewmodel.extractCapturablePredictedTotalMs
import org.wip.plugintoolkit.shared.components.ToolkitCard

private class PredictedTotalHolder(var value: Long? = null)

/**
 * Result card displaying execution details, progress, output, and console logs for background jobs.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun JobResultCard(
    job: BackgroundJob,
    progress: JobProgress,
    logs: List<String>,
    onDelete: (() -> Unit)? = null,
    onCancel: ((Boolean) -> Unit)? = null,
    onPause: (() -> Unit)? = null,
    onResume: (() -> Unit)? = null,
    onRestart: (() -> Unit)? = null,
    onClear: (() -> Unit)? = null,
    predictedTotalMs: Long? = null,
    modifier: Modifier = Modifier
) {
    val predictedTotalHolder = remember(job.id) { PredictedTotalHolder() }
    val capturableNow = extractCapturablePredictedTotalMs(job.status, progress)
    if (predictedTotalHolder.value == null && capturableNow != null) {
        predictedTotalHolder.value = capturableNow
    }
    val resolvedPredictedTotalMs = predictedTotalMs ?: predictedTotalHolder.value

    var expanded by remember { mutableStateOf(false) }
    val defaultLogHeight = ToolkitTheme.dimensions.logTerminalDefaultHeight
    val minLogHeight = ToolkitTheme.dimensions.logTerminalMinHeight
    val maxLogHeight = ToolkitTheme.dimensions.logTerminalMaxHeight
    var logHeight by remember { mutableStateOf(defaultLogHeight) }
    val listState = rememberLazyListState()
    var autoScroll by remember { mutableStateOf(true) }
    val coroutineScope = rememberCoroutineScope()

    val isAtBottom by remember(listState) {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val totalItems = layoutInfo.totalItemsCount
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()
            totalItems == 0 || lastVisible == null || lastVisible.index >= totalItems - 1
        }
    }

    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress && !isAtBottom && autoScroll) {
            autoScroll = false
        }
    }

    LaunchedEffect(logs.size) {
        if (autoScroll && logs.isNotEmpty()) {
            listState.scrollToItem(logs.lastIndex)
        }
    }

    val hasDetails = job.status == JobStatus.Completed ||
            job.status == JobStatus.Failed ||
            job.status == JobStatus.Cancelled ||
            job.executionMetrics != null ||
            logs.isNotEmpty()

    val hasActions = onPause != null || onResume != null || onRestart != null || onCancel != null || onClear != null

    ToolkitCard(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(0.dp)
    ) {
        Column(modifier = Modifier.padding(ToolkitTheme.spacing.medium)) {
            // Header Row
            JobResultCardHeader(
                job = job,
                expanded = expanded,
                hasDetails = hasDetails,
                onToggleExpand = { expanded = !expanded },
                onDelete = onDelete
            )

            // Progress bar for running and paused jobs
            if (job.status == JobStatus.Running || job.status == JobStatus.Queued || job.status == JobStatus.PauseRequested || job.status == JobStatus.Paused) {
                Spacer(modifier = Modifier.height(ToolkitTheme.spacing.medium))
                JobResultProgressSection(
                    job = job,
                    progress = progress
                )
            }

            val motion = MaterialTheme.motionScheme
            // Expanded Details Section
            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn(animationSpec = motion.fastEffectsSpec()) +
                        expandVertically(
                            animationSpec = motion.defaultSpatialSpec(),
                            expandFrom = Alignment.Top
                        ),
                exit = fadeOut(animationSpec = motion.fastEffectsSpec()) +
                        shrinkVertically(
                            animationSpec = motion.defaultSpatialSpec(),
                            shrinkTowards = Alignment.Top
                        )
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Spacer(modifier = Modifier.height(ToolkitTheme.spacing.medium))
                    HorizontalDivider(Modifier, DividerDefaults.Thickness, color = MaterialTheme.colorScheme.outlineVariant)
                    Spacer(modifier = Modifier.height(ToolkitTheme.spacing.medium))

                    // Execution Info Section
                    ExecutionInfoSection(
                        job = job,
                        estimatedTotalMs = resolvedPredictedTotalMs
                    )
                    Spacer(modifier = Modifier.height(ToolkitTheme.spacing.medium))

                    // Outputs / Error Section
                    JobResultOutputsSection(job = job)

                    // Console logs if present
                    if (logs.isNotEmpty()) {
                        JobResultConsoleSection(
                            logs = logs,
                            listState = listState,
                            logHeight = logHeight,
                            onLogHeightChange = { logHeight = it },
                            minLogHeight = minLogHeight,
                            maxLogHeight = maxLogHeight,
                            defaultLogHeight = defaultLogHeight
                        )
                    }
                }
            }

            // Action buttons row
            if (hasActions || expanded) {
                Spacer(modifier = Modifier.height(ToolkitTheme.spacing.small))
                JobResultActionsRow(
                    job = job,
                    logs = logs,
                    expanded = expanded,
                    autoScroll = autoScroll,
                    onAutoScrollChange = { autoScroll = it },
                    onScrollToBottom = {
                        if (logs.isNotEmpty()) {
                            coroutineScope.launch {
                                listState.scrollToItem(logs.lastIndex)
                            }
                        }
                    },
                    onPause = onPause,
                    onResume = onResume,
                    onRestart = onRestart,
                    onCancel = onCancel,
                    onClear = onClear
                )
            }
        }
    }
}
