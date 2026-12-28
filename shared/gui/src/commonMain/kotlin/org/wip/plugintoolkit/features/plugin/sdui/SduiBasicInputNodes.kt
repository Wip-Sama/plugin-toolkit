package org.wip.plugintoolkit.features.plugin.sdui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorPosition
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SelectableDropdownMenuItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import kotlinx.coroutines.flow.distinctUntilChanged
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.api.sdui.ButtonNode
import org.wip.plugintoolkit.api.sdui.CheckboxNode
import org.wip.plugintoolkit.api.sdui.ChipGroupNode
import org.wip.plugintoolkit.api.sdui.DropdownNode
import org.wip.plugintoolkit.api.sdui.IconButtonNode
import org.wip.plugintoolkit.api.sdui.SliderNode
import org.wip.plugintoolkit.api.sdui.TextInputNode
import org.wip.plugintoolkit.api.sdui.ToggleNode
import org.wip.plugintoolkit.api.sdui.UiEvent
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.sdui_hide_secret
import plugintoolkit.composeapp.generated.resources.sdui_show_secret

/**
 * Primary, tonal, and outlined action button renderer supporting optional leading icons.
 */
@Composable
internal fun RenderButtonNode(
    node: ButtonNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    val compactSurface = LocalInCompactSduiSurface.current
    val buttonPadding = PaddingValues(
        horizontal = if (compactSurface) ToolkitTheme.dimensions.sduiCompactSpacing else ToolkitTheme.spacing.md,
        vertical = ToolkitTheme.spacing.sm
    )
    val buttonModifier = modifier
        .then(
            if (compactSurface) Modifier else Modifier.heightIn(min = ToolkitTheme.dimensions.standardButtonHeight)
        )
        .then(if (node.modifier.enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)

    when {
        node.isTonal && !node.isDestructive -> {
            FilledTonalButton(
                onClick = { onEvent(UiEvent.Click(node.id, node.action)) },
                enabled = node.modifier.enabled,
                shape = ToolkitTheme.shapes.pill,
                contentPadding = buttonPadding,
                modifier = buttonModifier
            ) {
                RenderButtonLabel(label = node.label, iconName = node.iconName)
            }
        }

        node.isPrimary -> {
            Button(
                onClick = { onEvent(UiEvent.Click(node.id, node.action)) },
                enabled = node.modifier.enabled,
                shape = ToolkitTheme.shapes.pill,
                contentPadding = buttonPadding,
                modifier = buttonModifier,
                colors = if (node.isDestructive) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                }
            ) {
                RenderButtonLabel(label = node.label, iconName = node.iconName)
            }
        }

        else -> {
            OutlinedButton(
                onClick = { onEvent(UiEvent.Click(node.id, node.action)) },
                enabled = node.modifier.enabled,
                shape = ToolkitTheme.shapes.pill,
                contentPadding = buttonPadding,
                border = BorderStroke(
                    ToolkitTheme.dimensions.borderUnselected,
                    if (node.isDestructive) {
                        MaterialTheme.colorScheme.error.copy(alpha = ToolkitTheme.opacity.borderLow)
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    }
                ),
                modifier = buttonModifier,
                colors = if (node.isDestructive) {
                    ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.outlinedButtonColors()
                }
            ) {
                RenderButtonLabel(label = node.label, iconName = node.iconName)
            }
        }
    }
}

/**
 * Compact icon action button wrapped with Material 3 hover/focus tooltip.
 */
@Composable
internal fun RenderIconButton(
    node: IconButtonNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    val action = node.action ?: node.id
    val isDense = LocalInDenseActionBar.current
    val defaultTint = if (isDense) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
    val tint = node.tint?.toComposeColor() ?: defaultTint
    val buttonModifier = if (isDense) {
        modifier.size(ToolkitTheme.dimensions.denseIconButtonSize)
    } else {
        modifier
    }
    val iconSize = if (isDense) ToolkitTheme.dimensions.denseIconSize else ToolkitTheme.dimensions.iconMedium

    val tooltipText = node.tooltip ?: node.modifier.tooltip
    SduiTooltipBox(tooltip = tooltipText) {
        IconButton(
            onClick = { onEvent(UiEvent.Click(node.id, action)) },
            enabled = node.modifier.enabled,
            modifier = buttonModifier.then(
                if (node.modifier.enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier
            ),
            colors = if (node.isTonal) {
                IconButtonDefaults.filledTonalIconButtonColors()
            } else {
                IconButtonDefaults.iconButtonColors()
            }
        ) {
            Icon(
                imageVector = SduiIconRegistry.resolve(node.iconName),
                contentDescription = tooltipText ?: node.iconName,
                tint = tint,
                modifier = Modifier.size(iconSize)
            )
        }
    }
}

/**
 * Boolean switch toggle control renderer.
 */
@Composable
internal fun RenderToggleNode(
    node: ToggleNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .then(if (node.modifier.enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier),
        horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Switch(
            checked = node.checked,
            enabled = node.modifier.enabled,
            onCheckedChange = { isChecked ->
                onEvent(UiEvent.ToggleChanged(node.id, isChecked))
            }
        )
        node.label?.let { labelText ->
            Text(text = labelText, style = ToolkitTheme.typography.bodyMedium)
        }
    }
}

/**
 * State-based Material 3 slider control renderer.
 */
@Composable
internal fun RenderSliderNode(
    node: SliderNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    val minF = node.min.toFloat()
    val maxF = node.max.toFloat().coerceAtLeast(minF + Float.MIN_VALUE)
    val clampedValue = node.value.toFloat().coerceIn(minF, maxF)
    val sliderState = remember(node.id, minF, maxF, node.steps) {
        SliderState(
            value = clampedValue,
            steps = node.steps.coerceAtLeast(0),
            trackRange = minF..maxF
        )
    }
    LaunchedEffect(clampedValue) {
        if (sliderState.value != clampedValue) {
            sliderState.value = clampedValue
        }
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.xs)
    ) {
        node.label?.let { labelText ->
            Text(text = labelText, style = ToolkitTheme.typography.bodySmall)
        }
        Slider(
            state = sliderState,
            enabled = node.modifier.enabled,
            onValueChange = { newValue ->
                sliderState.value = newValue
                onEvent(UiEvent.ValueChanged(node.id, newValue.toDouble()))
            }
        )
    }
}

/**
 * Text input field implementing state-based [androidx.compose.foundation.text.input.TextFieldState]
 * with revision-tracking synchronization to prevent cursor jumping and asynchronous overwrite races.
 */
@Composable
internal fun RenderTextInput(
    node: TextInputNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    val textFieldState = rememberTextFieldState(initialText = node.text)
    var lastRevision by remember(node.id) { mutableStateOf(node.revision) }
    var lastSyncedText by remember(node.id) { mutableStateOf(node.text) }
    var secretRevealed by remember(node.id) { mutableStateOf(false) }
    val currentOnEvent by rememberUpdatedState(onEvent)

    // When the plugin explicitly increments revision or requests overwrite, apply server text
    LaunchedEffect(node.id, node.revision, node.forceOverwrite, node.text) {
        if (node.revision != lastRevision || node.forceOverwrite) {
            lastRevision = node.revision
            lastSyncedText = node.text
            if (textFieldState.text.toString() != node.text) {
                textFieldState.setTextAndPlaceCursorAtEnd(node.text)
            }
        }
    }

    LaunchedEffect(node.id, textFieldState) {
        snapshotFlow { textFieldState.text.toString() }
            .distinctUntilChanged()
            .collect { newText ->
                if (newText != lastSyncedText) {
                    lastSyncedText = newText
                    currentOnEvent(UiEvent.TextChanged(node.id, newText))
                }
            }
    }

    val fieldModifier = modifier
        .trackSduiTextInputFocus(node.id)
        .withFormWidthConstraint(node.modifier)

    if (node.isSecret) {
        val toggleHint = stringResource(
            if (secretRevealed) Res.string.sdui_hide_secret else Res.string.sdui_show_secret
        )
        OutlinedSecureTextField(
            state = textFieldState,
            enabled = node.modifier.enabled,
            label = node.label?.let { { Text(it, style = ToolkitTheme.typography.labelMedium) } },
            placeholder = node.placeholder?.let { { Text(it, style = ToolkitTheme.typography.bodyMedium) } },
            textObfuscationMode = if (secretRevealed) {
                TextObfuscationMode.Visible
            } else {
                TextObfuscationMode.Hidden
            },
            trailingIcon = {
                SduiTooltipBox(tooltip = toggleHint) {
                    IconButton(
                        onClick = { secretRevealed = !secretRevealed },
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    ) {
                        Icon(
                            imageVector = if (secretRevealed) {
                                Icons.Default.VisibilityOff
                            } else {
                                Icons.Default.Visibility
                            },
                            contentDescription = toggleHint,
                            modifier = Modifier.size(ToolkitTheme.dimensions.denseIconSize)
                        )
                    }
                }
            },
            shape = ToolkitTheme.shapes.medium,
            colors = sduiOutlinedTextFieldColors(),
            modifier = fieldModifier
        )
    } else {
        OutlinedTextField(
            state = textFieldState,
            enabled = node.modifier.enabled,
            label = node.label?.let { { Text(it, style = ToolkitTheme.typography.labelMedium) } },
            placeholder = node.placeholder?.let { { Text(it, style = ToolkitTheme.typography.bodyMedium) } },
            lineLimits = if (node.singleLine) {
                TextFieldLineLimits.SingleLine
            } else {
                TextFieldLineLimits.MultiLine(minHeightInLines = 2)
            },
            shape = ToolkitTheme.shapes.medium,
            colors = sduiOutlinedTextFieldColors(),
            modifier = fieldModifier
        )
    }
}

/**
 * Dropdown selector renderer.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RenderDropdown(
    node: DropdownNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = node.options[node.selectedKey] ?: node.selectedKey

    ExposedDropdownMenuBox(
        expanded = expanded && node.modifier.enabled,
        onExpandedChange = {
            if (node.modifier.enabled) {
                expanded = !expanded
            }
        },
        modifier = modifier.withFormWidthConstraint(node.modifier)
    ) {
        OutlinedTextField(
            value = selectedLabel,
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            enabled = node.modifier.enabled,
            label = node.label?.let { { Text(it, style = ToolkitTheme.typography.labelMedium) } },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded && node.modifier.enabled) },
            shape = ToolkitTheme.shapes.medium,
            colors = sduiOutlinedTextFieldColors(),
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, node.modifier.enabled)
                .fillMaxWidth()
                .then(if (node.modifier.enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
        )

        DropdownMenuPopup(
            expanded = expanded && node.modifier.enabled,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .widthIn(min = ToolkitTheme.dimensions.menuMinWidth)
                .verticalScroll(rememberScrollState()),
            popupPositionProvider = MenuDefaults.rememberDropdownMenuPopupPositionProvider(
                MenuAnchorPosition.Below
            )
        ) {
            val entries = node.options.entries.toList()
            DropdownMenuGroup(
                shapes = MenuDefaults.groupShape(index = 0, count = 1),
                containerColor = MenuDefaults.groupStandardContainerColor,
                tonalElevation = ToolkitTheme.spacing.none,
                shadowElevation = ToolkitTheme.dimensions.menuElevation
            ) {
                entries.forEachIndexed { index, (key, label) ->
                    val isSelected = key == node.selectedKey
                    SelectableDropdownMenuItem(
                        selected = isSelected,
                        onClick = {
                            expanded = false
                            onEvent(UiEvent.OptionSelected(node.id, key))
                        },
                        text = { Text(label, style = ToolkitTheme.typography.bodyMedium) },
                        shapes = MenuDefaults.itemShape(index = index, count = entries.size),
                        selectedLeadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = null,
                                modifier = Modifier.size(MenuDefaults.LeadingIconSize)
                            )
                        },
                        colors = MenuDefaults.selectableItemColors()
                    )
                }
            }
        }
    }
}

/**
 * Checkbox control with accompanying label.
 */
@Composable
internal fun RenderCheckbox(
    node: CheckboxNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(ToolkitTheme.shapes.small)
            .clickable(enabled = node.modifier.enabled) {
                onEvent(UiEvent.ToggleChanged(node.id, !node.checked))
            }
            .then(if (node.modifier.enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier),
        horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = node.checked,
            enabled = node.modifier.enabled,
            onCheckedChange = { isChecked ->
                onEvent(UiEvent.ToggleChanged(node.id, isChecked))
            }
        )
        node.label?.let { labelText ->
            Text(text = labelText, style = ToolkitTheme.typography.bodyMedium)
        }
    }
}

/**
 * Wrapping Material 3 chip group filter selector renderer.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RenderChipGroup(
    node: ChipGroupNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.sm),
        verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.sm)
    ) {
        node.chips.forEach { chip ->
            val isSelected = chip.key in node.selectedKeys
            FilterChip(
                selected = isSelected,
                shape = ToolkitTheme.shapes.small,
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    selectedLeadingIconColor = MaterialTheme.colorScheme.onSecondaryContainer
                ),
                onClick = {
                    onEvent(UiEvent.ChipSelected(node.id, chip.key, !isSelected))
                },
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                label = {
                    Text(
                        text = chip.label,
                        style = ToolkitTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false
                    )
                },
                leadingIcon = chip.iconName?.let { iconName ->
                    {
                        Icon(
                            imageVector = SduiIconRegistry.resolve(iconName),
                            contentDescription = chip.label,
                            modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                        )
                    }
                }
            )
        }
    }
}
