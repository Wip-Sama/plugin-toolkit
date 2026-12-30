package org.wip.plugintoolkit.features.plugin.sdui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.api.sdui.BadgeNode
import org.wip.plugintoolkit.api.sdui.ControlSize
import org.wip.plugintoolkit.api.sdui.IconNode
import org.wip.plugintoolkit.api.sdui.ImageNode
import org.wip.plugintoolkit.api.sdui.ImageScale
import org.wip.plugintoolkit.api.sdui.ListItemNode
import org.wip.plugintoolkit.api.sdui.LoadingIndicatorNode
import org.wip.plugintoolkit.api.sdui.ProgressBarNode
import org.wip.plugintoolkit.api.sdui.ProgressBarStyle
import org.wip.plugintoolkit.api.sdui.TextNode
import org.wip.plugintoolkit.api.sdui.UiEvent
import org.wip.plugintoolkit.api.sdui.UiNode
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.shared.components.ToolkitCircularProgressIndicator
import org.wip.plugintoolkit.shared.components.ToolkitLinearProgressIndicator
import org.wip.plugintoolkit.shared.components.ToolkitLoadingIndicator
import org.wip.plugintoolkit.shared.components.ToolkitStatusBadge
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.sdui_image_zoom_open
import plugintoolkit.composeapp.generated.resources.sdui_loading_default

/**
 * Text display node respecting single-line header bars and optional selection containers.
 */
@Composable
internal fun RenderTextNode(
    node: TextNode,
    modifier: Modifier = Modifier
) {
    val singleLineHeader = LocalInSingleLineHeader.current
    val resolvedMaxLines = when {
        singleLineHeader -> 1
        node.maxLines != null -> node.maxLines!!.coerceAtLeast(1)
        else -> Int.MAX_VALUE
    }
    val resolvedOverflow = if (singleLineHeader || node.overflowEllipsis) {
        TextOverflow.Ellipsis
    } else {
        TextOverflow.Clip
    }
    val textColor = node.color?.toComposeColor() ?: MaterialTheme.colorScheme.onSurface
    if (node.selectable) {
        SelectionContainer(modifier = modifier) {
            Text(
                text = node.text,
                style = node.role.toTextStyle(),
                color = textColor,
                maxLines = resolvedMaxLines,
                overflow = resolvedOverflow,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Text)
            )
        }
    } else {
        Text(
            text = node.text,
            style = node.role.toTextStyle(),
            color = textColor,
            maxLines = resolvedMaxLines,
            overflow = resolvedOverflow,
            modifier = modifier
        )
    }
}

/**
 * Compact semantic status badge renderer.
 */
@Composable
internal fun RenderBadgeNode(
    node: BadgeNode,
    modifier: Modifier = Modifier
) {
    ToolkitStatusBadge(
        text = node.text,
        color = node.color.toComposeColor(),
        modifier = modifier
    )
}

/**
 * Vector icon node resolved through [SduiIconRegistry].
 */
@Composable
internal fun RenderIconNode(
    node: IconNode,
    modifier: Modifier = Modifier
) {
    val iconSize = when (node.size) {
        ControlSize.SMALL -> ToolkitTheme.dimensions.iconSmall
        ControlSize.MEDIUM -> ToolkitTheme.dimensions.iconMedium
        ControlSize.LARGE -> ToolkitTheme.dimensions.iconLarge
    }
    val tintColor = node.tint?.toComposeColor() ?: LocalContentColor.current
    Icon(
        imageVector = SduiIconRegistry.resolve(node.name),
        contentDescription = node.name,
        tint = tintColor,
        modifier = modifier.size(iconSize)
    )
}

/**
 * Interactive image renderer supporting aspect scaling, selection highlight, badges, and click actions.
 */
@Composable
internal fun RenderImageNode(
    node: ImageNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    val contentScale = when (node.contentScale) {
        ImageScale.FIT -> ContentScale.Fit
        ImageScale.CROP -> ContentScale.Crop
        ImageScale.FILL_BOUNDS -> ContentScale.FillBounds
        ImageScale.INSIDE -> ContentScale.Inside
    }
    var zoomDialogOpen by remember(node.id) { mutableStateOf(false) }
    val isInteractive = node.clickable || node.action != null
    val hasOverlayOrFrame = isInteractive || node.selected || !node.badgeText.isNullOrBlank() || node.zoomable
    val hasBoundedExtent = node.modifier.heightDp != null ||
        node.modifier.fillMaxHeight != null ||
        node.modifier.aspectRatio != null
    val imageFillModifier = if (hasBoundedExtent) Modifier.fillMaxSize() else Modifier.fillMaxWidth()

    if (!hasOverlayOrFrame) {
        PluginAssetImage(
            asset = node.asset,
            contentDescription = node.contentDescription,
            contentScale = contentScale,
            modifier = modifier
        )
        return
    }

    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val borderStroke = when {
        node.selected -> BorderStroke(ToolkitTheme.dimensions.borderSelected, MaterialTheme.colorScheme.primary)
        isHovered && (isInteractive || node.zoomable) -> BorderStroke(
            ToolkitTheme.dimensions.borderUnselected,
            MaterialTheme.colorScheme.primary.copy(alpha = ToolkitTheme.opacity.high)
        )
        isInteractive || node.zoomable -> BorderStroke(
            ToolkitTheme.dimensions.borderUnselected,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = ToolkitTheme.opacity.divider)
        )
        else -> null
    }
    val shape = if (node.modifier.cornerRadius != null || node.modifier.clipRounded) {
        resolveUiModifierShape(node.modifier)
    } else {
        ToolkitTheme.shapes.small
    }

    val onImageClick: (() -> Unit)? = when {
        isInteractive -> { { onEvent(UiEvent.Click(node.id, node.action)) } }
        node.zoomable -> { { zoomDialogOpen = true } }
        else -> null
    }

    Surface(
        modifier = modifier.then(
            if (onImageClick != null) {
                Modifier
                    .clickable(interactionSource = interactionSource, indication = null, onClick = onImageClick)
                    .pointerHoverIcon(PointerIcon.Hand)
            } else {
                Modifier.hoverable(interactionSource = interactionSource)
            }
        ),
        shape = shape,
        border = borderStroke,
        color = MaterialTheme.colorScheme.surfaceContainerLowest
    ) {
        Box {
            PluginAssetImage(
                asset = node.asset,
                contentDescription = node.contentDescription,
                contentScale = contentScale,
                modifier = imageFillModifier
            )
            if (node.zoomable) {
                val zoomLabel = stringResource(Res.string.sdui_image_zoom_open)
                SduiTooltipBox(
                    tooltip = zoomLabel,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(ToolkitTheme.spacing.xs)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(
                            alpha = ToolkitTheme.opacity.almostOpaque
                        ),
                        border = BorderStroke(
                            ToolkitTheme.dimensions.borderUnselected,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = ToolkitTheme.opacity.divider)
                        )
                    ) {
                        IconButton(
                            onClick = { zoomDialogOpen = true },
                            modifier = Modifier
                                .size(ToolkitTheme.dimensions.denseIconButtonSize)
                                .pointerHoverIcon(PointerIcon.Hand)
                        ) {
                            Icon(
                                imageVector = Icons.Default.ZoomIn,
                                contentDescription = zoomLabel,
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                            )
                        }
                    }
                }
            }
            node.badgeText?.takeIf { it.isNotBlank() }?.let { badge ->
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(ToolkitTheme.spacing.xs),
                    shape = ToolkitTheme.shapes.pill,
                    color = if (node.selected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest.copy(
                            alpha = ToolkitTheme.opacity.almostOpaque
                        )
                    },
                    border = BorderStroke(
                        ToolkitTheme.dimensions.borderUnselected,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = ToolkitTheme.opacity.divider)
                    )
                ) {
                    Text(
                        text = badge,
                        style = ToolkitTheme.typography.labelSmall,
                        color = if (node.selected) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(
                            horizontal = ToolkitTheme.spacing.sm,
                            vertical = ToolkitTheme.spacing.xxs
                        )
                    )
                }
            }
        }
    }

    if (zoomDialogOpen && node.zoomable) {
        SduiImageZoomDialog(
            asset = node.asset,
            contentDescription = node.contentDescription,
            onDismiss = { zoomDialogOpen = false }
        )
    }
}

/**
 * Live capability and system progress indicator renderer.
 */
@Composable
internal fun RenderProgressBar(
    node: ProgressBarNode,
    modifier: Modifier = Modifier
) {
    val progressColor = node.color.toComposeColor()
    val label = node.label
    val statusText = node.statusText
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.xs)
    ) {
        if (!label.isNullOrBlank() || !statusText.isNullOrBlank()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!label.isNullOrBlank()) {
                    Text(
                        text = label,
                        style = ToolkitTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                if (!statusText.isNullOrBlank()) {
                    Text(
                        text = statusText,
                        style = ToolkitTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        val trackColor = progressColor.copy(alpha = ToolkitTheme.opacity.borderLow)
        when (node.style) {
            ProgressBarStyle.MORPHING_INDICATOR, ProgressBarStyle.CONTAINED_INDICATOR -> {
                ToolkitLoadingIndicator(
                    contained = node.style == ProgressBarStyle.CONTAINED_INDICATOR,
                    progress = node.progress,
                    color = progressColor,
                    modifier = Modifier.size(ToolkitTheme.dimensions.loadingIndicatorMediumSize)
                )
            }

            ProgressBarStyle.WAVY -> {
                if (node.isCircular) {
                    ToolkitCircularProgressIndicator(
                        progress = node.progress,
                        wavy = true,
                        color = progressColor,
                        trackColor = trackColor
                    )
                } else {
                    ToolkitLinearProgressIndicator(
                        progress = node.progress,
                        wavy = true,
                        color = progressColor,
                        trackColor = trackColor,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            ProgressBarStyle.STANDARD -> {
                if (node.isCircular) {
                    val progressVal = node.progress
                    if (progressVal != null) {
                        CircularProgressIndicator(
                            progress = { progressVal.coerceIn(0f, 1f) },
                            modifier = Modifier.size(ToolkitTheme.dimensions.iconMedium),
                            color = progressColor,
                            trackColor = trackColor,
                            strokeWidth = ToolkitTheme.dimensions.progressIndicatorStroke
                        )
                    } else {
                        CircularProgressIndicator(
                            modifier = Modifier.size(ToolkitTheme.dimensions.iconMedium),
                            color = progressColor,
                            strokeWidth = ToolkitTheme.dimensions.progressIndicatorStroke
                        )
                    }
                } else {
                    val progressVal = node.progress
                    if (progressVal != null) {
                        LinearProgressIndicator(
                            progress = { progressVal.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(ToolkitTheme.dimensions.capabilityProgressBarHeight),
                            color = progressColor,
                            trackColor = trackColor
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(ToolkitTheme.dimensions.capabilityProgressBarHeight),
                            color = progressColor,
                            trackColor = trackColor
                        )
                    }
                    node.secondaryProgress?.let { secProgress ->
                        LinearProgressIndicator(
                            progress = { secProgress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(ToolkitTheme.dimensions.progressIndicatorStroke),
                            color = MaterialTheme.colorScheme.tertiary,
                            trackColor = MaterialTheme.colorScheme.tertiary.copy(alpha = ToolkitTheme.opacity.subtleHighlight)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Material 3 Expressive morphing [LoadingIndicatorNode] renderer with semantic sizing and optional label.
 */
@Composable
internal fun RenderLoadingIndicator(
    node: LoadingIndicatorNode,
    modifier: Modifier = Modifier
) {
    val indicatorSize = when (node.size) {
        ControlSize.SMALL -> ToolkitTheme.dimensions.loadingIndicatorSmallSize
        ControlSize.MEDIUM -> ToolkitTheme.dimensions.loadingIndicatorMediumSize
        ControlSize.LARGE -> ToolkitTheme.dimensions.loadingIndicatorLargeSize
    }
    val accessibleText = node.label?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.sdui_loading_default)
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.sm)
    ) {
        ToolkitLoadingIndicator(
            contained = node.contained,
            progress = node.progress,
            color = node.color.toComposeColor(),
            modifier = Modifier
                .size(indicatorSize)
                .semantics { contentDescription = accessibleText }
        )
        node.label?.takeIf { it.isNotBlank() }?.let { labelText ->
            Text(
                text = labelText,
                style = ToolkitTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Structured list row renderer with leading controls/icons, protected text width, tonal state,
 * and adaptive trailing action placement so narrow sidebars never crush titles.
 */
@Composable
internal fun RenderListItem(
    node: ListItemNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val containerColor = when {
        node.selected -> MaterialTheme.colorScheme.secondaryContainer
        isHovered -> MaterialTheme.colorScheme.surfaceContainerHigh
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    val titleColor = if (node.selected) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val subtitleColor = if (node.selected) {
        MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = ToolkitTheme.opacity.secondaryText)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val borderStroke = when {
        node.selected -> BorderStroke(
            ToolkitTheme.dimensions.borderThin,
            MaterialTheme.colorScheme.primary.copy(alpha = ToolkitTheme.opacity.high)
        )
        isHovered -> BorderStroke(
            ToolkitTheme.dimensions.borderUnselected,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = ToolkitTheme.opacity.high)
        )
        else -> BorderStroke(
            ToolkitTheme.dimensions.borderUnselected,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = ToolkitTheme.opacity.subtleHighlight)
        )
    }

    val hasRowAction = node.action != null || node.selectable

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (hasRowAction) {
                    Modifier
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null
                        ) {
                            if (node.action != null) {
                                onEvent(UiEvent.Click(node.id, node.action))
                            } else if (node.selectable) {
                                onEvent(UiEvent.ToggleChanged(node.id, !node.selected))
                            }
                        }
                        .pointerHoverIcon(PointerIcon.Hand)
                } else {
                    Modifier.hoverable(interactionSource = interactionSource)
                }
            ),
        color = containerColor,
        shape = ToolkitTheme.shapes.medium,
        border = borderStroke
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = ToolkitTheme.dimensions.sduiCompactSpacing,
                    vertical = ToolkitTheme.spacing.sm
                )
        ) {
            val trailingCount = node.trailingContent.size
            val estimatedTrailingWidth = if (trailingCount > 0) {
                (ToolkitTheme.dimensions.denseIconButtonSize * trailingCount) +
                    (ToolkitTheme.spacing.xs * (trailingCount - 1)) +
                    ToolkitTheme.spacing.sm
            } else {
                ToolkitTheme.spacing.none
            }
            val leadingVisualSize = when {
                node.leadingAsset != null -> ToolkitTheme.dimensions.sduiListThumbnailSize + ToolkitTheme.dimensions.sduiCompactSpacing
                node.leadingIcon != null -> ToolkitTheme.dimensions.iconLarge + ToolkitTheme.dimensions.sduiCompactSpacing
                else -> ToolkitTheme.spacing.none
            }
            val leadingReserve = (if (node.selectable) {
                ToolkitTheme.dimensions.desktopTouchTargetSize + ToolkitTheme.dimensions.sduiCompactSpacing
            } else {
                ToolkitTheme.spacing.none
            }) + leadingVisualSize
            val stackTrailingBelow = trailingCount >= 3 &&
                (maxWidth - leadingReserve - estimatedTrailingWidth) < ToolkitTheme.dimensions.sduiTextColumnMinWidth

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.sm)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.dimensions.sduiCompactSpacing),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (node.selectable) {
                        Checkbox(
                            checked = node.selected,
                            onCheckedChange = { isChecked ->
                                onEvent(UiEvent.ToggleChanged(node.id, isChecked))
                            }
                        )
                    }

                    val leadingAsset = node.leadingAsset
                    if (leadingAsset != null) {
                        Box(
                            modifier = Modifier
                                .size(ToolkitTheme.dimensions.sduiListThumbnailSize)
                                .clip(ToolkitTheme.shapes.small)
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        ) {
                            PluginAssetImage(
                                asset = leadingAsset,
                                contentDescription = node.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    } else {
                        node.leadingIcon?.let { iconName ->
                            Box(
                                modifier = Modifier
                                    .size(ToolkitTheme.dimensions.iconLarge)
                                    .clip(ToolkitTheme.shapes.small)
                                    .background(
                                        if (node.selected) {
                                            MaterialTheme.colorScheme.primaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerHighest
                                        }
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = SduiIconRegistry.resolve(iconName),
                                    contentDescription = node.title,
                                    modifier = Modifier.size(ToolkitTheme.dimensions.iconMediumSmall),
                                    tint = if (node.selected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    }
                                )
                            }
                        }
                    }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .widthIn(min = ToolkitTheme.dimensions.sduiTextColumnMinWidth),
                        verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.xxs)
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.xs),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = node.title,
                                style = ToolkitTheme.typography.titleSmall,
                                color = titleColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            node.badgeText?.let { badge ->
                                val bColor = node.badgeColor?.toComposeColor() ?: MaterialTheme.colorScheme.primary
                                Surface(
                                    color = bColor.copy(alpha = ToolkitTheme.opacity.subtleHighlight),
                                    shape = ToolkitTheme.shapes.pill
                                ) {
                                    Text(
                                        text = badge,
                                        style = ToolkitTheme.typography.labelSmall,
                                        color = bColor,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(
                                            horizontal = ToolkitTheme.spacing.sm,
                                            vertical = ToolkitTheme.spacing.xxs
                                        )
                                    )
                                }
                            }
                        }
                        node.subtitle?.let { sub ->
                            Text(
                                text = sub,
                                style = ToolkitTheme.typography.bodySmall,
                                color = subtitleColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    if (!stackTrailingBelow && node.trailingContent.isNotEmpty()) {
                        ListItemTrailingActions(
                            trailingContent = node.trailingContent,
                            onEvent = onEvent
                        )
                    }
                }

                if (stackTrailingBelow && node.trailingContent.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ListItemTrailingActions(
                            trailingContent = node.trailingContent,
                            onEvent = onEvent
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ListItemTrailingActions(
    trailingContent: List<UiNode>,
    onEvent: (UiEvent) -> Unit
) {
    CompositionLocalProvider(
        LocalMinimumInteractiveComponentSize provides Dp.Unspecified,
        LocalInDenseActionBar provides true
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            trailingContent.forEach { child ->
                key(child.id) {
                    SafeUiNodeRenderer(node = child, onEvent = onEvent)
                }
            }
        }
    }
}
