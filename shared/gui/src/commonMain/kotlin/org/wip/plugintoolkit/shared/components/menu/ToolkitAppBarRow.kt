package org.wip.plugintoolkit.shared.components.menu

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.CheckableDropdownMenuItem
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorPosition
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.shared.components.ToolkitTooltipBox
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.nav_more_options

/**
 * DSL scope for declaring actions inside [ToolkitAppBarRow].
 */
interface ToolkitAppBarRowScope {
    fun clickableItem(
        onClick: () -> Unit,
        icon: @Composable () -> Unit,
        label: String,
        enabled: Boolean = true
    )

    fun toggleableItem(
        checked: Boolean,
        onCheckedChange: (Boolean) -> Unit,
        icon: @Composable () -> Unit,
        label: String,
        enabled: Boolean = true
    )
}

private sealed interface ToolkitAppBarItem {
    val icon: @Composable () -> Unit
    val label: String
    val enabled: Boolean

    data class Clickable(
        val onClick: () -> Unit,
        override val icon: @Composable () -> Unit,
        override val label: String,
        override val enabled: Boolean
    ) : ToolkitAppBarItem

    data class Toggleable(
        val checked: Boolean,
        val onCheckedChange: (Boolean) -> Unit,
        override val icon: @Composable () -> Unit,
        override val label: String,
        override val enabled: Boolean
    ) : ToolkitAppBarItem
}

private class ToolkitAppBarRowScopeImpl : ToolkitAppBarRowScope {
    val items = mutableListOf<ToolkitAppBarItem>()

    override fun clickableItem(
        onClick: () -> Unit,
        icon: @Composable () -> Unit,
        label: String,
        enabled: Boolean
    ) {
        items.add(ToolkitAppBarItem.Clickable(onClick, icon, label, enabled))
    }

    override fun toggleableItem(
        checked: Boolean,
        onCheckedChange: (Boolean) -> Unit,
        icon: @Composable () -> Unit,
        label: String,
        enabled: Boolean
    ) {
        items.add(ToolkitAppBarItem.Toggleable(checked, onCheckedChange, icon, label, enabled))
    }
}

/**
 * Desktop app-bar action row with a native Material 3 Expressive overflow menu
 * ([DropdownMenuPopup] + [DropdownMenuGroup] + positional [MenuDefaults.itemShape]).
 *
 * Replaces Material 3's `AppBarRow` where its built-in overflow popup still renders the
 * legacy baseline `DropdownMenu`.
 */
@Composable
fun ToolkitAppBarRow(
    modifier: Modifier = Modifier,
    maxItemCount: Int = Int.MAX_VALUE,
    content: ToolkitAppBarRowScope.() -> Unit
) {
    val scope = ToolkitAppBarRowScopeImpl().apply(content)
    val allItems = scope.items

    val hasOverflow = allItems.size > maxItemCount
    val visibleCount = if (hasOverflow) (maxItemCount - 1).coerceAtLeast(0) else allItems.size
    val visibleItems = allItems.take(visibleCount)
    val overflowItems = if (hasOverflow) allItems.drop(visibleCount) else emptyList()

    var overflowExpanded by remember { mutableStateOf(false) }

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically
    ) {
        visibleItems.forEach { item ->
            ToolkitTooltipBox(tooltip = item.label) {
                when (item) {
                    is ToolkitAppBarItem.Clickable -> {
                        IconButton(
                            onClick = item.onClick,
                            enabled = item.enabled
                        ) {
                            item.icon()
                        }
                    }

                    is ToolkitAppBarItem.Toggleable -> {
                        IconToggleButton(
                            checked = item.checked,
                            onCheckedChange = item.onCheckedChange,
                            enabled = item.enabled
                        ) {
                            item.icon()
                        }
                    }
                }
            }
        }

        if (overflowItems.isNotEmpty()) {
            val overflowLabel = stringResource(Res.string.nav_more_options)
            Box {
                ToolkitTooltipBox(tooltip = overflowLabel) {
                    IconButton(onClick = { overflowExpanded = !overflowExpanded }) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = overflowLabel
                        )
                    }
                }

                DropdownMenuPopup(
                    expanded = overflowExpanded,
                    onDismissRequest = { overflowExpanded = false },
                    modifier = Modifier
                        .widthIn(min = ToolkitTheme.dimensions.menuMinWidth)
                        .verticalScroll(rememberScrollState()),
                    popupPositionProvider = MenuDefaults.rememberDropdownMenuPopupPositionProvider(
                        MenuAnchorPosition.Below
                    )
                ) {
                    DropdownMenuGroup(
                        shapes = MenuDefaults.groupShape(index = 0, count = 1),
                        containerColor = MenuDefaults.groupStandardContainerColor,
                        tonalElevation = ToolkitTheme.spacing.none,
                        shadowElevation = ToolkitTheme.dimensions.menuElevation
                    ) {
                        overflowItems.forEachIndexed { index, item ->
                            val itemShapes = MenuDefaults.itemShape(index = index, count = overflowItems.size)
                            when (item) {
                                is ToolkitAppBarItem.Clickable -> {
                                    DropdownMenuItem(
                                        onClick = {
                                            overflowExpanded = false
                                            item.onClick()
                                        },
                                        text = {
                                            Text(
                                                text = item.label,
                                                style = MaterialTheme.typography.bodyMedium
                                            )
                                        },
                                        shape = itemShapes.shape,
                                        leadingIcon = item.icon,
                                        enabled = item.enabled
                                    )
                                }

                                is ToolkitAppBarItem.Toggleable -> {
                                    CheckableDropdownMenuItem(
                                        checked = item.checked,
                                        onCheckedChange = { checked ->
                                            overflowExpanded = false
                                            item.onCheckedChange(checked)
                                        },
                                        text = {
                                            Text(
                                                text = item.label,
                                                style = MaterialTheme.typography.bodyMedium
                                            )
                                        },
                                        shapes = itemShapes,
                                        leadingIcon = item.icon,
                                        checkedLeadingIcon = {
                                            Icon(
                                                imageVector = Icons.Filled.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(MenuDefaults.LeadingIconSize)
                                            )
                                        },
                                        enabled = item.enabled,
                                        colors = MenuDefaults.selectableItemColors()
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
