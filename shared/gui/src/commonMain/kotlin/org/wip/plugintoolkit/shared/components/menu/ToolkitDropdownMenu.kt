package org.wip.plugintoolkit.shared.components.menu

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorPosition
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.MenuItemShapes
import androidx.compose.material3.SelectableDropdownMenuItem
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import org.wip.plugintoolkit.core.theme.ToolkitTheme

/**
 * Material 3 Expressive Dropdown Menu container built on native [DropdownMenuPopup]
 * and [DropdownMenuGroup].
 *
 * Uses M3 Expressive defaults:
 * - Symmetric group padding ([MenuDefaults.DropdownMenuGroupContentPadding]) without legacy
 *   `DropdownMenu`'s extra vertical padding
 * - Expressive spring enter/exit transitions and hover-morphing group container shape
 * - Container color: [MenuDefaults.groupStandardContainerColor]
 * - Shadow elevation: [ToolkitTheme.dimensions.menuElevation]
 * - Tonal elevation: 0dp
 * - Bounded maximum height ([maxHeight]) with vertical scrolling so long lists stay within the viewport
 */
@Composable
fun ToolkitDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    minWidth: Dp = ToolkitTheme.dimensions.menuMinWidth,
    maxHeight: Dp = ToolkitTheme.dimensions.menuMaxHeight,
    offset: DpOffset = DpOffset(0.dp, 0.dp),
    properties: PopupProperties = MenuDefaults.DefaultMenuProperties,
    content: @Composable ColumnScope.() -> Unit
) {
    DropdownMenuPopup(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        popupPositionProvider = MenuDefaults.rememberDropdownMenuPopupPositionProvider(
            dropdownMenuAnchorPosition = MenuAnchorPosition.Below,
            offset = offset
        ),
        properties = properties
    ) {
        DropdownMenuGroup(
            shapes = MenuDefaults.groupShape(index = 0, count = 1),
            modifier = Modifier
                .widthIn(min = minWidth)
                .heightIn(max = maxHeight),
            containerColor = MenuDefaults.groupStandardContainerColor,
            tonalElevation = ToolkitTheme.spacing.none,
            shadowElevation = ToolkitTheme.dimensions.menuElevation
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                content = content
            )
        }
    }
}

/**
 * Material 3 Expressive Menu Item for use inside [ToolkitDropdownMenu].
 *
 * Delegates to native M3 Expressive [SelectableDropdownMenuItem] (when selected) or
 * shaped [DropdownMenuItem] with semantic error styling for destructive actions.
 * Defaults to a concentric `12.dp` ([ToolkitTheme.shapes.medium]) corner radius matching
 * the `16.dp` outer [DropdownMenuGroup] container minus `4.dp` group padding; callers
 * rendering indexed lists may pass explicit [shape] or [shapes] (e.g. [MenuDefaults.itemShape]).
 */
@Composable
fun ToolkitDropdownMenuItem(
    text: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    enabled: Boolean = true,
    isSelected: Boolean = false,
    isDestructive: Boolean = false,
    shape: Shape = ToolkitTheme.shapes.medium,
    shapes: MenuItemShapes = MenuDefaults.itemShapes(shape = shape),
    contentPadding: PaddingValues = MenuDefaults.DropdownMenuSelectableItemContentPadding
) {
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = ToolkitTheme.opacity.settingsItemHover)
        isDestructive -> MaterialTheme.colorScheme.error
        isSelected -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }

    val leadingIconColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = ToolkitTheme.opacity.settingsItemHover)
        isDestructive -> MaterialTheme.colorScheme.error
        isSelected -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val styledText: @Composable () -> Unit = {
        CompositionLocalProvider(
            LocalContentColor provides contentColor,
            LocalTextStyle provides MaterialTheme.typography.bodyMedium
        ) {
            text()
        }
    }

    val styledLeading: (@Composable () -> Unit)? = leadingIcon?.let { icon ->
        {
            CompositionLocalProvider(LocalContentColor provides leadingIconColor) {
                icon()
            }
        }
    }

    val styledTrailing: (@Composable () -> Unit)? = trailingIcon?.let { icon ->
        {
            CompositionLocalProvider(LocalContentColor provides contentColor) {
                icon()
            }
        }
    }

    if (isSelected) {
        SelectableDropdownMenuItem(
            selected = true,
            onClick = onClick,
            text = styledText,
            shapes = shapes,
            modifier = modifier,
            leadingIcon = styledLeading,
            selectedLeadingIcon = styledLeading,
            trailingContent = styledTrailing,
            enabled = enabled,
            colors = MenuDefaults.selectableItemColors(),
            contentPadding = contentPadding
        )
    } else {
        DropdownMenuItem(
            onClick = onClick,
            text = styledText,
            shape = shape,
            modifier = modifier,
            leadingIcon = styledLeading,
            trailingContent = styledTrailing,
            enabled = enabled,
            colors = MenuDefaults.itemColors(
                textColor = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                leadingIconColor = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                trailingIconColor = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            ),
            contentPadding = contentPadding
        )
    }
}

/**
 * Divider item designed for use inside [ToolkitDropdownMenu].
 */
@Composable
fun ToolkitDropdownDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier.padding(MenuDefaults.HorizontalDividerPadding),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = ToolkitTheme.opacity.divider)
    )
}
