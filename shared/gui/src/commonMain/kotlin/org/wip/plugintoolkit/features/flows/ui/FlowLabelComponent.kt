package org.wip.plugintoolkit.features.flows.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.features.colorpicker.ui.ColorPickerDialog
import org.wip.plugintoolkit.features.colorpicker.utils.toHex
import org.wip.plugintoolkit.features.flows.model.FlowLabel
import org.wip.plugintoolkit.features.flows.ui.snapToGrid
import org.wip.plugintoolkit.features.flows.ui.toComposeOffset
import org.wip.plugintoolkit.shared.components.plugin.inputs.parseColorString
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.flow_label_color
import plugintoolkit.composeapp.generated.resources.flow_label_confirm
import plugintoolkit.composeapp.generated.resources.flow_label_default_text
import plugintoolkit.composeapp.generated.resources.flow_label_delete
import kotlin.math.roundToInt

private const val LABEL_CORNER_RADIUS_DP = 12
private const val LABEL_BACKGROUND_ALPHA = 0.12f
private const val LABEL_BORDER_ALPHA = 0.6f

@Composable
fun FlowLabelComponent(
    label: FlowLabel,
    stateScale: Float,
    stateOffset: Offset,
    isReadOnly: Boolean,
    onUpdateLabel: (FlowLabel) -> Unit,
    onDeleteLabel: (FlowLabel) -> Unit,
    onDragDelta: (Offset) -> Unit = {},
    onMove: ((Long, Offset) -> Unit)? = null,
    onEndMove: ((Long) -> Unit)? = null,
    isSelected: Boolean = false,
    onSelectLabel: ((Long, Boolean) -> Unit)? = null,
    onPress: ((Long, Boolean) -> Unit)? = null,
    isPaintToolActive: Boolean = false,
    isWashToolActive: Boolean = false,
    isEyedropperActive: Boolean = false,
    onPaintLabel: ((Long) -> Unit)? = null,
    onWashLabel: ((Long) -> Unit)? = null,
    onSampleColor: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val dimensions = ToolkitTheme.dimensions
    val spacing = ToolkitTheme.spacing

    var showColorPicker by remember { mutableStateOf(false) }
    var isEditing by remember { mutableStateOf(false) }
    val textFieldState = rememberTextFieldState(initialText = label.text)
    var isCtrlPressedOnLabel by remember { mutableStateOf(false) }
    var isShiftPressedOnLabel by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }

    val currentOnPress by rememberUpdatedState(onPress ?: onSelectLabel)
    val currentOnMove by rememberUpdatedState(onMove)
    val currentOnEndMove by rememberUpdatedState(onEndMove)
    val currentOnDragDelta by rememberUpdatedState(onDragDelta)
    val currentIsSelected by rememberUpdatedState(isSelected)
    val currentOnSampleColor by rememberUpdatedState(onSampleColor)
    val currentOnPaintLabel by rememberUpdatedState(onPaintLabel)
    val currentOnWashLabel by rememberUpdatedState(onWashLabel)

    LaunchedEffect(label.text, isEditing) {
        if (!isEditing || textFieldState.text.toString() != label.text) {
            textFieldState.setTextAndPlaceCursorAtEnd(label.text)
        }
    }

    LaunchedEffect(isEditing) {
        if (isEditing) {
            focusRequester.requestFocus()
        }
    }

    val confirmEdit = {
        val updatedText = textFieldState.text.toString()
        if (updatedText != label.text) {
            onUpdateLabel(label.copy(text = updatedText))
        }
        isEditing = false
    }

    val lblColor = label.color
    val baseColor = if (!lblColor.isNullOrBlank()) {
        parseColorString(lblColor)
    } else {
        MaterialTheme.colorScheme.primary
    }

    val cornerShape = RoundedCornerShape(LABEL_CORNER_RADIUS_DP.dp)
    val textColor = MaterialTheme.colorScheme.onSurface

    val borderColor = if (isSelected) {
        MaterialTheme.colorScheme.primary
    } else {
        baseColor.copy(alpha = LABEL_BORDER_ALPHA)
    }
    val borderWidth = if (isSelected) {
        dimensions.progressIndicatorStroke
    } else {
        dimensions.borderUnselected
    }

    Box(
        modifier = modifier
            .background(
                color = baseColor.copy(alpha = LABEL_BACKGROUND_ALPHA),
                shape = cornerShape
            )
            .border(
                BorderStroke(
                    width = borderWidth,
                    color = borderColor
                ),
                shape = cornerShape
            )
            .padding(horizontal = spacing.small, vertical = spacing.extraSmall)
            .pointerInput(label.id) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.type == PointerEventType.Press) {
                            isCtrlPressedOnLabel = event.keyboardModifiers.isCtrlPressed
                            isShiftPressedOnLabel = event.keyboardModifiers.isShiftPressed
                        }
                    }
                }
            }
            .pointerInput(label.id, isReadOnly, isPaintToolActive, isWashToolActive, isEyedropperActive) {
                val sampleColor = currentOnSampleColor
                val paintLabel = currentOnPaintLabel
                val washLabel = currentOnWashLabel
                val endMove = currentOnEndMove
                val move = currentOnMove
                val dragDelta = currentOnDragDelta
                if (isEyedropperActive && sampleColor != null) {
                    detectTapGestures(onTap = { sampleColor(label.color ?: "#FFFFFF") })
                } else if (isPaintToolActive && paintLabel != null) {
                    detectTapGestures(onTap = { paintLabel(label.id) })
                } else if (isWashToolActive && washLabel != null) {
                    detectTapGestures(onTap = { washLabel(label.id) })
                } else if (!isReadOnly) {
                    coroutineScope {
                        launch {
                            detectDragGestures(
                                onDragStart = {
                                    currentOnPress?.invoke(label.id, isCtrlPressedOnLabel)
                                },
                                onDragEnd = {
                                    if (endMove != null) {
                                        endMove(label.id)
                                    } else {
                                        val snapDelta = label.position.snapToGrid() - label.position
                                        if (snapDelta != org.wip.plugintoolkit.features.flows.model.Offset.Zero) {
                                            dragDelta(snapDelta.toComposeOffset())
                                        }
                                    }
                                },
                                onDragCancel = {
                                    if (endMove != null) {
                                        endMove(label.id)
                                    } else {
                                        val snapDelta = label.position.snapToGrid() - label.position
                                        if (snapDelta != org.wip.plugintoolkit.features.flows.model.Offset.Zero) {
                                            dragDelta(snapDelta.toComposeOffset())
                                        }
                                    }
                                },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    if (dragAmount != Offset.Zero) {
                                        if (move != null) {
                                            move(label.id, dragAmount)
                                        } else {
                                            dragDelta(dragAmount)
                                        }
                                    }
                                }
                            )
                        }
                        launch {
                            detectTapGestures(
                                onTap = {
                                    if (isShiftPressedOnLabel) {
                                        isEditing = true
                                    } else {
                                        currentOnPress?.invoke(label.id, isCtrlPressedOnLabel)
                                    }
                                }
                            )
                        }
                    }
                }
            }
            .testTag("flow_label_${label.id}")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.extraSmall)
        ) {
            if (isEditing && !isReadOnly) {
                BasicTextField(
                    state = textFieldState,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = textColor,
                        fontSize = label.fontSize.sp
                    ),
                    cursorBrush = SolidColor(textColor),
                    lineLimits = TextFieldLineLimits.MultiLine(),
                    modifier = Modifier
                        .testTag("flow_label_field_${label.id}")
                        .focusRequester(focusRequester)
                        .onKeyEvent { keyEvent ->
                            if (keyEvent.type == KeyEventType.KeyDown) {
                                when (keyEvent.key) {
                                    Key.Enter -> {
                                        if (keyEvent.isShiftPressed) {
                                            false
                                        } else {
                                            confirmEdit()
                                            true
                                        }
                                    }
                                    Key.Escape -> {
                                        textFieldState.setTextAndPlaceCursorAtEnd(label.text)
                                        isEditing = false
                                        true
                                    }
                                    else -> false
                                }
                            } else {
                                false
                            }
                        }
                )

                IconButton(
                    onClick = { confirmEdit() },
                    modifier = Modifier.size(dimensions.iconSmall)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = stringResource(Res.string.flow_label_confirm),
                        tint = baseColor,
                        modifier = Modifier.size(dimensions.iconSmall)
                    )
                }
            } else {
                Text(
                    text = label.text.ifBlank { stringResource(Res.string.flow_label_default_text) },
                    style = MaterialTheme.typography.bodyMedium.copy(
                        color = textColor,
                        fontSize = label.fontSize.sp
                    ),
                    modifier = if (!isReadOnly) {
                        Modifier.pointerInput(Unit) {
                            detectTapGestures(onDoubleTap = { isEditing = true })
                        }
                    } else Modifier
                )
            }

            if (!isReadOnly && !isEditing) {
                IconButton(
                    onClick = { showColorPicker = true },
                    modifier = Modifier.size(dimensions.iconSmall)
                ) {
                    Icon(
                        imageVector = Icons.Default.Palette,
                        contentDescription = stringResource(Res.string.flow_label_color),
                        tint = baseColor,
                        modifier = Modifier.size(dimensions.iconExtraSmall)
                    )
                }

                IconButton(
                    onClick = { onDeleteLabel(label) },
                    modifier = Modifier.size(dimensions.iconSmall)
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = stringResource(Res.string.flow_label_delete),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(dimensions.iconExtraSmall)
                    )
                }
            }
        }
    }

    if (showColorPicker) {
        ColorPickerDialog(
            show = showColorPicker,
            onDismissRequest = { showColorPicker = false },
            onPickedColor = { pickedColor ->
                val hex = pickedColor.toHex(hexPrefix = true, includeAlpha = false)
                onUpdateLabel(label.copy(color = hex))
                showColorPicker = false
            }
        )
    }
}
