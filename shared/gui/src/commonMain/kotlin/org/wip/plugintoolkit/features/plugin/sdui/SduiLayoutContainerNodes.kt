package org.wip.plugintoolkit.features.plugin.sdui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDragHandle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.api.sdui.BoxNode
import org.wip.plugintoolkit.api.sdui.CardNode
import org.wip.plugintoolkit.api.sdui.ColumnNode
import org.wip.plugintoolkit.api.sdui.FlowRowNode
import org.wip.plugintoolkit.api.sdui.RowNode
import org.wip.plugintoolkit.api.sdui.ScrollableRowNode
import org.wip.plugintoolkit.api.sdui.SpacerNode
import org.wip.plugintoolkit.api.sdui.SpacingSize
import org.wip.plugintoolkit.api.sdui.SplitPaneNode
import org.wip.plugintoolkit.api.sdui.TabsNode
import org.wip.plugintoolkit.api.sdui.UiEvent
import org.wip.plugintoolkit.api.sdui.UiNode
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.core.utils.PlatformHorizontalScrollbar
import org.wip.plugintoolkit.core.utils.PlatformUtils
import org.wip.plugintoolkit.shared.components.PaneAttachmentEdge
import org.wip.plugintoolkit.shared.components.ToolkitResizableCollapsiblePane
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.sdui_resize_pane

/**
 * Vertical column layout renderer, delegating to reorderable column support when requested.
 */
@Composable
internal fun RenderColumnNode(
    node: ColumnNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    val spacingDp = resolveContainerSpacing(node.spacing, node.children, isVertical = true)
    val horizontalAlignment = node.modifier.alignment?.toHorizontalAlignment() ?: Alignment.Start
    if (node.reorderable) {
        RenderReorderableColumnNode(
            nodeId = node.id,
            children = node.children,
            spacing = spacingDp,
            horizontalAlignment = horizontalAlignment,
            scrollable = false,
            onEvent = onEvent,
            modifier = modifier
        )
    } else {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(spacingDp),
            horizontalAlignment = horizontalAlignment
        ) {
            RenderColumnChildren(
                children = node.children,
                onEvent = onEvent,
                allowWeight = !LocalInVerticalScroll.current
            )
        }
    }
}

/**
 * Horizontal row layout renderer honoring per-child weight and vertical alignment modifiers.
 */
@Composable
internal fun RenderRowNode(
    node: RowNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(
            resolveContainerSpacing(node.spacing, node.children, isVertical = false)
        ),
        verticalAlignment = node.modifier.alignment?.toVerticalAlignment() ?: Alignment.CenterVertically
    ) {
        node.children.forEach { child ->
            key(child.id) {
                var childModifier: Modifier = Modifier
                child.modifier.weight?.let { weight ->
                    if (weight > 0f) {
                        childModifier = childModifier.weight(weight)
                    }
                }
                child.modifier.alignment?.let { align ->
                    childModifier = childModifier.align(align.toVerticalAlignment())
                }
                SafeUiNodeRenderer(node = child, onEvent = onEvent, modifier = childModifier)
            }
        }
    }
}

/**
 * Layered box container renderer honoring per-child box alignment modifiers.
 */
@Composable
internal fun RenderBoxNode(
    node: BoxNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier,
        contentAlignment = node.modifier.alignment?.toBoxAlignment() ?: Alignment.TopStart
    ) {
        node.children.forEach { child ->
            key(child.id) {
                var childModifier: Modifier = Modifier
                child.modifier.alignment?.let { align ->
                    childModifier = childModifier.align(align.toBoxAlignment())
                }
                SafeUiNodeRenderer(node = child, onEvent = onEvent, modifier = childModifier)
            }
        }
    }
}

/**
 * Wrapping horizontal flow row container renderer.
 */
@Composable
internal fun RenderFlowRowNode(
    node: FlowRowNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(node.horizontalSpacing.toDp()),
        verticalArrangement = Arrangement.spacedBy(node.verticalSpacing.toDp()),
        maxItemsInEachRow = node.maxItemsInEachRow ?: Int.MAX_VALUE
    ) {
        node.children.forEach { child ->
            key(child.id) {
                SafeUiNodeRenderer(node = child, onEvent = onEvent)
            }
        }
    }
}

/**
 * Tonal or outlined Material 3 card container renderer with optional title header.
 */
@Composable
internal fun RenderCardNode(
    node: CardNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    val (containerColor, contentColor) = node.surfaceRole?.toContainerPair()
        ?: (MaterialTheme.colorScheme.surfaceContainer to MaterialTheme.colorScheme.onSurface)
    val cardBorder = if (node.outlined) {
        BorderStroke(
            ToolkitTheme.dimensions.borderUnselected,
            MaterialTheme.colorScheme.outlineVariant
        )
    } else {
        null
    }
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor
        ),
        border = cardBorder,
        shape = ToolkitTheme.shapes.large
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(ToolkitTheme.spacing.md),
            verticalArrangement = Arrangement.spacedBy(ToolkitTheme.dimensions.sduiCompactSpacing)
        ) {
            node.title?.let { titleText ->
                Text(
                    text = titleText,
                    style = ToolkitTheme.typography.titleMedium,
                    color = contentColor
                )
            }
            RenderColumnChildren(children = node.children, onEvent = onEvent, allowWeight = false)
        }
    }
}

/**
 * Tab container renderer supporting icons, badges, and view switching.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RenderTabs(
    node: TabsNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    val selectedIndex = node.tabs.indexOfFirst { it.key == node.selectedTabKey }.coerceAtLeast(0)
    BoxWithConstraints(modifier = modifier) {
        val hasBoundedHeight = constraints.hasBoundedHeight
        Column(
            modifier = if (hasBoundedHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.md)
        ) {
            SecondaryScrollableTabRow(
                selectedTabIndex = selectedIndex,
                containerColor = ToolkitTheme.colors.transparent,
                contentColor = MaterialTheme.colorScheme.primary,
                edgePadding = ToolkitTheme.spacing.none,
                divider = {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = ToolkitTheme.opacity.divider)
                    )
                },
                indicator = {
                    TabRowDefaults.SecondaryIndicator(
                        modifier = Modifier.tabIndicatorOffset(selectedIndex),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            ) {
                node.tabs.forEachIndexed { index, tab ->
                    val isSelected = index == selectedIndex
                    Tab(
                        selected = isSelected,
                        onClick = { onEvent(UiEvent.TabSelected(node.id, tab.key)) },
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        text = {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.sm),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                tab.iconName?.let { iconName ->
                                    Icon(
                                        imageVector = SduiIconRegistry.resolve(iconName),
                                        contentDescription = tab.label,
                                        tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(ToolkitTheme.dimensions.iconSmall)
                                    )
                                }
                                Text(
                                    text = tab.label,
                                    style = ToolkitTheme.typography.labelLarge,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                tab.badgeText?.let { badge ->
                                    Surface(
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.primaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerHighest
                                        },
                                        shape = ToolkitTheme.shapes.pill
                                    ) {
                                        Text(
                                            text = badge,
                                            style = ToolkitTheme.typography.labelSmall,
                                            color = if (isSelected) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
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
                        }
                    )
                }
            }
            val contentModifier = if (hasBoundedHeight) {
                Modifier.weight(1f).fillMaxWidth()
            } else {
                Modifier.fillMaxWidth()
            }
            SafeUiNodeRenderer(node = node.content, onEvent = onEvent, modifier = contentModifier)
        }
    }
}

private fun UiNode.isNestedSplitPane(): Boolean = when (this) {
    is SplitPaneNode -> true
    is BoxNode -> children.singleOrNull()?.isNestedSplitPane() == true
    else -> false
}

/**
 * Skippable pane wrapper hoisted out of [RenderSplitPane] so dragging the resize handle
 * re-measures pane weights without recomposing heavy child SDUI subtrees on every pointer frame.
 * Nested [SplitPaneNode]s render directly without an extra enclosing container so multi-pane
 * workspaces do not get wrapped in a redundant group frame.
 */
@Composable
private fun SplitPaneContainer(
    paneNode: UiNode,
    onEvent: (UiEvent) -> Unit,
    containerColor: Color,
    modifier: Modifier = Modifier
) {
    if (paneNode.isNestedSplitPane()) {
        SafeUiNodeRenderer(
            node = paneNode,
            onEvent = onEvent,
            modifier = modifier
        )
        return
    }
    val innerPadding = if (paneNode.modifier.padding == SpacingSize.NONE) {
        ToolkitTheme.spacing.md
    } else {
        ToolkitTheme.spacing.sm
    }
    Surface(
        modifier = modifier,
        shape = ToolkitTheme.shapes.large,
        color = containerColor
    ) {
        SafeUiNodeRenderer(
            node = paneNode,
            onEvent = onEvent,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SplitResizeHandle(
    nodeId: String,
    isHorizontal: Boolean,
    totalPx: Float,
    resizeLabel: String,
    onDragStart: () -> Unit,
    onDragDeltaFraction: (Float) -> Unit,
    onDragFinish: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val currentTotalPx by rememberUpdatedState(totalPx)
    val currentOnDragStart by rememberUpdatedState(onDragStart)
    val currentOnDragDelta by rememberUpdatedState(onDragDeltaFraction)
    val currentOnDragFinish by rememberUpdatedState(onDragFinish)

    val handleColor = if (isHovered) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = ToolkitTheme.opacity.divider)
    }
    val pointerIcon = if (isHorizontal) {
        PlatformUtils.horizontalResizePointerIcon()
    } else {
        PlatformUtils.verticalResizePointerIcon()
    }
    Box(
        modifier = (if (isHorizontal) {
            Modifier.fillMaxHeight().width(ToolkitTheme.dimensions.sduiSplitHandleThickness)
        } else {
            Modifier.fillMaxWidth().height(ToolkitTheme.dimensions.sduiSplitHandleThickness)
        })
            .hoverable(interactionSource)
            .pointerHoverIcon(pointerIcon)
            .semantics { contentDescription = resizeLabel }
            .pointerInput(nodeId, isHorizontal) {
                detectDragGestures(
                    onDragStart = { currentOnDragStart() },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        val sizePx = currentTotalPx
                        if (sizePx > 1f) {
                            val delta = if (isHorizontal) dragAmount.x else dragAmount.y
                            currentOnDragDelta(delta / sizePx)
                        }
                    },
                    onDragEnd = { currentOnDragFinish() },
                    onDragCancel = { currentOnDragFinish() }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        if (isHorizontal) {
            VerticalDragHandle(
                interactionSource = interactionSource
            )
        } else {
            Box(
                modifier = Modifier
                    .height(ToolkitTheme.dimensions.sduiSplitHandlePillThickness)
                    .width(ToolkitTheme.dimensions.sduiSplitHandlePillLength)
                    .clip(ToolkitTheme.shapes.pill)
                    .background(handleColor)
            )
        }
    }
}

/**
 * Desktop master-detail layout split pane separating tonal containers with Material 3 gutters,
 * minimum-squish dp bounds, two-stage drag-to-collapse / drag-to-open, and expressive spring settle.
 */
@Composable
internal fun RenderSplitPane(
    node: SplitPaneNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    val resizeLabel = stringResource(Res.string.sdui_resize_pane)
    var isFirstExpanded by remember(node.id) { mutableStateOf(true) }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val totalDp = if (node.isHorizontal) maxWidth else maxHeight
        val minPaneDp = if (node.isHorizontal) {
            minOf(ToolkitTheme.dimensions.sduiSplitMinPaneWidth, totalDp * 0.4f)
        } else {
            minOf(ToolkitTheme.dimensions.sduiSplitMinPaneHeight, totalDp * 0.4f)
        }.coerceAtLeast(ToolkitTheme.spacing.xl)
        val defaultFirstSize = (totalDp * node.splitFraction.coerceIn(0.15f, 0.85f))
            .coerceAtLeast(minPaneDp)

        if (!node.resizable) {
            val fraction1 = node.splitFraction.coerceIn(0.15f, 0.85f)
            val fraction2 = (1f - fraction1).coerceIn(0.15f, 0.85f)
            if (node.isHorizontal) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.md)
                ) {
                    SplitPaneContainer(
                        paneNode = node.first,
                        onEvent = onEvent,
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.weight(fraction1).fillMaxHeight()
                    )
                    SplitPaneContainer(
                        paneNode = node.second,
                        onEvent = onEvent,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                        modifier = Modifier.weight(fraction2).fillMaxHeight()
                    )
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.md)
                ) {
                    SplitPaneContainer(
                        paneNode = node.first,
                        onEvent = onEvent,
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.weight(fraction1).fillMaxWidth()
                    )
                    SplitPaneContainer(
                        paneNode = node.second,
                        onEvent = onEvent,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                        modifier = Modifier.weight(fraction2).fillMaxWidth()
                    )
                }
            }
        } else {
            ToolkitResizableCollapsiblePane(
                edge = if (node.isHorizontal) PaneAttachmentEdge.Start else PaneAttachmentEdge.Top,
                isExpanded = isFirstExpanded,
                onExpandedChange = { expanded ->
                    isFirstExpanded = expanded
                    if (!expanded) {
                        onEvent(UiEvent.ValueChanged(node.id, 0.0))
                    }
                },
                defaultPaneSize = defaultFirstSize,
                minPaneSize = minPaneDp,
                minMainPaneSize = minPaneDp,
                maxPaneFraction = 0.85f,
                collapsible = node.collapsible,
                clickToCollapseWhenExpanded = node.collapsible,
                handleTooltipCollapse = resizeLabel,
                handleTooltipExpand = resizeLabel,
                onLivePaneSizeChanged = { liveSize ->
                    if (totalDp.value > 1f && isFirstExpanded && liveSize.value >= minPaneDp.value - 1f) {
                        val frac = (liveSize.value / totalDp.value).coerceIn(0.1f, 0.9f)
                        onEvent(UiEvent.ValueChanged(node.id, frac.toDouble()))
                    }
                },
                paneContent = {
                    SplitPaneContainer(
                        paneNode = node.first,
                        onEvent = onEvent,
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxSize()
                    )
                },
                mainContent = {
                    SplitPaneContainer(
                        paneNode = node.second,
                        onEvent = onEvent,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            )
        }
    }
}

/**
 * Structural spacing element.
 */
@Composable
internal fun RenderSpacer(
    node: SpacerNode,
    modifier: Modifier = Modifier
) {
    Spacer(modifier = modifier.size(node.size.toDp()))
}

/**
 * Horizontally scrollable row for image strips, horizontal chips, or cards.
 */
@Composable
internal fun RenderScrollableRow(
    node: ScrollableRowNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    val scrollState = rememberScrollState()
    val scrollbarReserve = if (scrollState.maxValue > 0) {
        ToolkitTheme.dimensions.sduiCompactSpacing
    } else {
        ToolkitTheme.spacing.none
    }
    Box(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(scrollState)
                .padding(bottom = scrollbarReserve),
            horizontalArrangement = Arrangement.spacedBy(
                resolveContainerSpacing(node.spacing, node.children, isVertical = false)
            ),
            verticalAlignment = node.modifier.alignment?.toVerticalAlignment() ?: Alignment.CenterVertically
        ) {
            node.children.forEach { child ->
                key(child.id) {
                    SafeUiNodeRenderer(node = child, onEvent = onEvent)
                }
            }
        }
        PlatformHorizontalScrollbar(
            scrollState = scrollState,
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
        )
    }
}
