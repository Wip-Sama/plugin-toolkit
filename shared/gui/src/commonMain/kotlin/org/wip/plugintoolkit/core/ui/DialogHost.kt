package org.wip.plugintoolkit.core.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.core.model.resolve
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.features.plugin.ui.ChangelogView
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.dialog_cancel
import plugintoolkit.composeapp.generated.resources.dialog_confirm
import plugintoolkit.composeapp.generated.resources.dialog_proceed_anyway

@Composable
fun DialogHost(dialogService: DialogService) {
    val state by dialogService.dialogState.collectAsState()

    state?.let { data ->
        when (data) {
            is DialogData.Confirmation -> {
                AlertDialog(
                    onDismissRequest = { dialogService.dismiss() },
                    title = { Text(data.title.resolve()) },
                    text = { Text(data.message.resolve()) },
                    confirmButton = {
                        Button(onClick = {
                            data.onConfirm()
                            dialogService.dismiss()
                        }) { Text(stringResource(Res.string.dialog_confirm)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { dialogService.dismiss() }) { Text(stringResource(Res.string.dialog_cancel)) }
                    }
                )
            }

            is DialogData.Warning -> {
                AlertDialog(
                    onDismissRequest = { dialogService.dismiss() },
                    title = { Text(data.title.resolve()) },
                    text = { Text(data.message.resolve()) },
                    confirmButton = {
                        Button(
                            onClick = {
                                data.onConfirm()
                                dialogService.dismiss()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                        ) { Text(stringResource(Res.string.dialog_proceed_anyway)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { dialogService.dismiss() }) { Text(stringResource(Res.string.dialog_cancel)) }
                    }
                )
            }

            is DialogData.LocationPicker -> {
                Dialog(onDismissRequest = {
                    data.onDismiss()
                    dialogService.dismiss()
                }) {
                    Card(
                        modifier = Modifier.fillMaxWidth(0.8f).padding(ToolkitTheme.spacing.medium),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Column(modifier = Modifier.padding(ToolkitTheme.spacing.medium)) {
                            Text(data.title, style = MaterialTheme.typography.titleLarge)
                            Spacer(modifier = Modifier.height(ToolkitTheme.spacing.medium))
                            data.folders.forEach { folder ->
                                OutlinedButton(
                                    onClick = {
                                        data.onSelected(folder)
                                        dialogService.dismiss()
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                        .padding(vertical = ToolkitTheme.spacing.extraSmall)
                                ) {
                                    Text(folder)
                                }
                            }
                            Spacer(modifier = Modifier.height(ToolkitTheme.spacing.medium))
                            TextButton(
                                onClick = {
                                    data.onDismiss()
                                    dialogService.dismiss()
                                },
                                modifier = Modifier.align(androidx.compose.ui.Alignment.End)
                            ) {
                                Text(stringResource(Res.string.dialog_cancel))
                            }
                        }
                    }
                }
            }

            is DialogData.Changelog -> {
                Dialog(
                    onDismissRequest = { dialogService.dismiss() },
                    properties = DialogProperties(usePlatformDefaultWidth = false)
                ) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth(0.90f)
                            .widthIn(max = ToolkitTheme.dimensions.settingsContentMaxWidth)
                            .fillMaxHeight(0.88f),
                        shape = ToolkitTheme.shapes.extraLarge,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        tonalElevation = ToolkitTheme.dimensions.elevationHigh,
                        border = BorderStroke(
                            width = ToolkitTheme.dimensions.borderThin,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = ToolkitTheme.opacity.divider)
                        )
                    ) {
                        ChangelogView(
                            pluginName = data.pluginName,
                            versions = data.versions,
                            onClose = { dialogService.dismiss() }
                        )
                    }
                }
            }
        }
    }
}
