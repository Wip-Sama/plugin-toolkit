package org.wip.plugintoolkit.shared.components.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.CheckableDropdownMenuItem
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorPosition
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.SelectableDropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.features.navigation.model.Screen
import org.wip.plugintoolkit.features.plugin.ui.lockedClickInterceptor
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.theme_amoled
import plugintoolkit.composeapp.generated.resources.theme_dark
import plugintoolkit.composeapp.generated.resources.theme_light
import plugintoolkit.composeapp.generated.resources.theme_system

/**
 * Splits a flat option list into visually distinct Material 3 Expressive menu groups
 * whenever [gapAfter] returns `true` for a non-trailing item.
 */
internal fun <T> partitionMenuGroups(
    options: List<T>,
    gapAfter: (T) -> Boolean
): List<List<T>> {
    if (options.isEmpty()) return emptyList()
    val groups = mutableListOf<List<T>>()
    var current = mutableListOf<T>()
    options.forEachIndexed { index, option ->
        current.add(option)
        if (gapAfter(option) && index != options.lastIndex) {
            groups.add(current)
            current = mutableListOf()
        }
    }
    if (current.isNotEmpty()) {
        groups.add(current)
    }
    return groups
}

/**
 * Native Material 3 Expressive single-select dropdown menu built on [DropdownMenuPopup],
 * [DropdownMenuGroup], and [SelectableDropdownMenuItem].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun <T> ExpressiveMenu(
    options: List<T>,
    selectedOption: T,
    onOptionSelected: (T) -> Unit,
    labelProvider: @Composable (T) -> String,
    enabled: Boolean = true,
    disabledOptions: Set<T> = emptySet(),
    disabledOptionTargetKey: (T) -> String = { "" },
    hasUnsavedChanges: Boolean = false,
    pluginId: String = "",
    onNavigateToPluginSetting: ((pluginId: String, settingKey: String) -> Unit)? = null,
    gapAfter: (T) -> Boolean = { false }
) {
    var expanded by remember { mutableStateOf(false) }
    val groups = remember(options, gapAfter) { partitionMenuGroups(options, gapAfter) }

    Box {
        Surface(
            modifier = Modifier
                .clip(MaterialTheme.shapes.medium)
                .clickable(enabled = enabled) { expanded = !expanded },
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.medium
        ) {
            Row(
                modifier = Modifier.padding(
                    horizontal = ToolkitTheme.spacing.medium,
                    vertical = ToolkitTheme.spacing.small
                ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = labelProvider(selectedOption),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
            }
        }

        DropdownMenuPopup(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .widthIn(min = ToolkitTheme.dimensions.menuMinWidth)
                .verticalScroll(rememberScrollState()),
            popupPositionProvider = MenuDefaults.rememberDropdownMenuPopupPositionProvider(
                MenuAnchorPosition.Below
            )
        ) {
            groups.forEachIndexed { groupIndex, groupItems ->
                if (groupIndex > 0) {
                    Spacer(Modifier.height(MenuDefaults.GroupSpacing))
                }
                DropdownMenuGroup(
                    shapes = MenuDefaults.groupShape(groupIndex, groups.size),
                    containerColor = MenuDefaults.groupStandardContainerColor,
                    tonalElevation = ToolkitTheme.spacing.none,
                    shadowElevation = ToolkitTheme.dimensions.menuElevation
                ) {
                    groupItems.forEachIndexed { itemIndex, option ->
                        val isDisabled = option in disabledOptions
                        val isSelected = option == selectedOption
                        val itemSettingKey = disabledOptionTargetKey(option)

                        SelectableDropdownMenuItem(
                            selected = isSelected,
                            onClick = {
                                if (!isDisabled) {
                                    onOptionSelected(option)
                                    expanded = false
                                }
                            },
                            text = {
                                Text(
                                    text = labelProvider(option),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            },
                            shapes = MenuDefaults.itemShape(itemIndex, groupItems.size),
                            selectedLeadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(MenuDefaults.LeadingIconSize)
                                )
                            },
                            enabled = !isDisabled,
                            colors = MenuDefaults.selectableItemColors(),
                            modifier = Modifier.then(
                                if (onNavigateToPluginSetting != null) {
                                    Modifier.lockedClickInterceptor(
                                        isLocked = isDisabled,
                                        pluginId = pluginId,
                                        targetSettingKey = itemSettingKey,
                                        hasUnsavedChanges = hasUnsavedChanges,
                                        onNavigateToPluginSetting = { pid, key ->
                                            expanded = false
                                            onNavigateToPluginSetting(pid, key)
                                        }
                                    )
                                } else {
                                    Modifier.lockedClickInterceptor(
                                        isLocked = isDisabled,
                                        targetScreen = if (pluginId.isNotEmpty() || itemSettingKey.isNotEmpty()) {
                                            Screen.PluginManager(
                                                pluginId = pluginId.ifEmpty { null },
                                                scrollToSetting = itemSettingKey.ifEmpty { null }
                                            )
                                        } else null,
                                        hasUnsavedChanges = hasUnsavedChanges
                                    )
                                }
                            )
                        )
                    }
                }
            }
        }
    }
}

/**
 * Native Material 3 Expressive multi-select dropdown menu built on [DropdownMenuPopup],
 * [DropdownMenuGroup], and [CheckableDropdownMenuItem].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun <T> MultiSelectExpressiveMenu(
    options: List<T>,
    selectedOptions: Set<T>,
    onOptionsChange: (Set<T>) -> Unit,
    labelProvider: @Composable (T) -> String,
    displayTextProvider: (T) -> String = { it.toString() },
    placeholder: String = "Select options...",
    enabled: Boolean = true,
    disabledOptions: Set<T> = emptySet(),
    disabledOptionTargetKey: (T) -> String = { "" },
    hasUnsavedChanges: Boolean = false,
    pluginId: String = "",
    onNavigateToPluginSetting: ((pluginId: String, settingKey: String) -> Unit)? = null,
    gapAfter: (T) -> Boolean = { false }
) {
    var expanded by remember { mutableStateOf(false) }
    val groups = remember(options, gapAfter) { partitionMenuGroups(options, gapAfter) }

    Box {
        Surface(
            modifier = Modifier
                .clip(MaterialTheme.shapes.medium)
                .clickable(enabled = enabled) { expanded = !expanded },
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.medium
        ) {
            Row(
                modifier = Modifier.padding(
                    horizontal = ToolkitTheme.spacing.medium,
                    vertical = ToolkitTheme.spacing.small
                ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val displayText = if (selectedOptions.isEmpty()) {
                    placeholder
                } else {
                    options.filter { it in selectedOptions }.joinToString(", ") { displayTextProvider(it) }
                }
                Text(
                    text = displayText,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (selectedOptions.isEmpty()) {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = ToolkitTheme.opacity.disabled)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
            }
        }

        DropdownMenuPopup(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .widthIn(min = ToolkitTheme.dimensions.menuMinWidth)
                .verticalScroll(rememberScrollState()),
            popupPositionProvider = MenuDefaults.rememberDropdownMenuPopupPositionProvider(
                MenuAnchorPosition.Below
            )
        ) {
            groups.forEachIndexed { groupIndex, groupItems ->
                if (groupIndex > 0) {
                    Spacer(Modifier.height(MenuDefaults.GroupSpacing))
                }
                DropdownMenuGroup(
                    shapes = MenuDefaults.groupShape(groupIndex, groups.size),
                    containerColor = MenuDefaults.groupStandardContainerColor,
                    tonalElevation = ToolkitTheme.spacing.none,
                    shadowElevation = ToolkitTheme.dimensions.menuElevation
                ) {
                    groupItems.forEachIndexed { itemIndex, option ->
                        val isDisabled = option in disabledOptions
                        val isSelected = option in selectedOptions
                        val itemSettingKey = disabledOptionTargetKey(option)

                        CheckableDropdownMenuItem(
                            checked = isSelected,
                            onCheckedChange = { checked ->
                                if (!isDisabled) {
                                    val next = if (checked) selectedOptions + option else selectedOptions - option
                                    onOptionsChange(next)
                                }
                            },
                            text = {
                                Text(
                                    text = labelProvider(option),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            },
                            shapes = MenuDefaults.itemShape(itemIndex, groupItems.size),
                            checkedLeadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(MenuDefaults.LeadingIconSize)
                                )
                            },
                            enabled = !isDisabled,
                            colors = MenuDefaults.selectableItemColors(),
                            modifier = Modifier.then(
                                if (onNavigateToPluginSetting != null) {
                                    Modifier.lockedClickInterceptor(
                                        isLocked = isDisabled,
                                        pluginId = pluginId,
                                        targetSettingKey = itemSettingKey,
                                        hasUnsavedChanges = hasUnsavedChanges,
                                        onNavigateToPluginSetting = { pid, key ->
                                            expanded = false
                                            onNavigateToPluginSetting(pid, key)
                                        }
                                    )
                                } else {
                                    Modifier.lockedClickInterceptor(
                                        isLocked = isDisabled,
                                        targetScreen = if (pluginId.isNotEmpty() || itemSettingKey.isNotEmpty()) {
                                            Screen.PluginManager(
                                                pluginId = pluginId.ifEmpty { null },
                                                scrollToSetting = itemSettingKey.ifEmpty { null }
                                            )
                                        } else null,
                                        hasUnsavedChanges = hasUnsavedChanges
                                    )
                                }
                            )
                        )
                    }
                }
            }
        }
    }
}

@Preview
@Composable
private fun ExpressiveMenuPreview() {
    MaterialTheme {
        Box(modifier = Modifier.padding(ToolkitTheme.spacing.extraLarge)) {
            ExpressiveMenu(
                options = listOf(
                    stringResource(Res.string.theme_system),
                    stringResource(Res.string.theme_light),
                    stringResource(Res.string.theme_dark),
                    stringResource(Res.string.theme_amoled)
                ),
                selectedOption = stringResource(Res.string.theme_amoled),
                onOptionSelected = {},
                labelProvider = { it },
                gapAfter = { it == "Light" }
            )
        }
    }
}


