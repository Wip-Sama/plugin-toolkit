package org.wip.plugintoolkit.features.settings.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import org.wip.plugintoolkit.shared.components.verticalFadingEdges
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import org.wip.plugintoolkit.core.notification.NotificationRecord
import org.wip.plugintoolkit.core.notification.NotificationType
import org.wip.plugintoolkit.features.settings.viewmodel.NotificationViewModel
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.history_clear_all
import plugintoolkit.composeapp.generated.resources.history_empty
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import plugintoolkit.composeapp.generated.resources.*

@Composable
fun NotificationHistoryView(viewModel: NotificationViewModel = koinViewModel()) {
    val history by viewModel.history.collectAsState()

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = ToolkitTheme.spacing.medium), horizontalArrangement = Arrangement.End
        ) {
            Button(
                onClick = { viewModel.clearHistory() },
                enabled = history.isNotEmpty(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                )
            ) {
                Icon(Icons.Default.DeleteSweep, contentDescription = null)
                Spacer(Modifier.width(ToolkitTheme.spacing.small))
                Text(stringResource(Res.string.history_clear_all))
            }
        }

        if (history.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(Res.string.history_empty),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            val lazyListState = rememberLazyListState()
            LazyColumn(
                state = lazyListState,
                modifier = Modifier
                    .fillMaxSize()
                    .verticalFadingEdges(
                        lazyListState = lazyListState,
                        topFadeLength = ToolkitTheme.spacing.medium,
                        bottomFadeLength = ToolkitTheme.spacing.medium
                    ),
                verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.small)
            ) {
                items(history, key = { it.id }) { record ->
                    NotificationItem(
                        record = record, onDelete = { viewModel.removeHistoryItem(record.id) })
                }
            }
        }
    }
}

@Composable
private fun NotificationItem(
    record: NotificationRecord, onDelete: () -> Unit
) {
    val typeColor = when (record.type) {
        NotificationType.Info -> MaterialTheme.colorScheme.primary
        NotificationType.Warning -> ToolkitTheme.colors.warning
        NotificationType.Error -> MaterialTheme.colorScheme.error
    }

    val typeIcon = when (record.type) {
        NotificationType.Info -> Icons.Default.Info
        NotificationType.Warning -> Icons.Default.Warning
        NotificationType.Error -> Icons.Default.Error
    }

    Card(
        modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        )
    ) {
        Row(
            modifier = Modifier.padding(ToolkitTheme.spacing.mediumSmall), verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.size(ToolkitTheme.dimensions.progressBoxSize)
                    .background(typeColor.copy(alpha = ToolkitTheme.opacity.textFieldContainer), shape = MaterialTheme.shapes.small),
                contentAlignment = Alignment.Center
            ) {
                Icon(typeIcon, contentDescription = null, tint = typeColor)
            }

            Spacer(Modifier.width(ToolkitTheme.spacing.medium))

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = record.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = formatTimestamp(record.timestamp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = record.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(Res.string.action_delete),
                    modifier = Modifier.size(ToolkitTheme.dimensions.iconMediumSmall),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = ToolkitTheme.opacity.disabled)
                )
            }
        }
    }
}

private fun formatTimestamp(timestamp: Long): String {
    val instant = Instant.fromEpochMilliseconds(timestamp)
    val localDateTime = instant.toLocalDateTime(TimeZone.currentSystemDefault())
    val monthStr = localDateTime.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }
    val dayStr = localDateTime.dayOfMonth.toString().padStart(2, '0')
    val hourStr = localDateTime.hour.toString().padStart(2, '0')
    val minStr = localDateTime.minute.toString().padStart(2, '0')
    val secStr = localDateTime.second.toString().padStart(2, '0')
    return "$monthStr $dayStr, $hourStr:$minStr:$secStr"
}
