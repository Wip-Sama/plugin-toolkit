package org.wip.plugintoolkit.features.plugin.sdui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.api.sdui.AlertBannerNode
import org.wip.plugintoolkit.api.sdui.BoardNode
import org.wip.plugintoolkit.api.sdui.DialogNode
import org.wip.plugintoolkit.api.sdui.EmptyStateNode
import org.wip.plugintoolkit.api.sdui.ErrorBoundaryNode
import org.wip.plugintoolkit.api.sdui.FloatingAnchor
import org.wip.plugintoolkit.api.sdui.FloatingPanelNode
import org.wip.plugintoolkit.api.sdui.ScaffoldNode
import org.wip.plugintoolkit.api.sdui.SemanticColor
import org.wip.plugintoolkit.api.sdui.SidebarAttachPoint
import org.wip.plugintoolkit.api.sdui.SidebarNode
import org.wip.plugintoolkit.api.sdui.SpacingSize
import org.wip.plugintoolkit.api.sdui.SplitPaneNode
import org.wip.plugintoolkit.api.sdui.UiEvent
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.core.utils.PlatformVerticalScrollbar
import org.wip.plugintoolkit.shared.components.PaneAttachmentEdge
import org.wip.plugintoolkit.shared.components.ResizablePaneDragPhysics
import org.wip.plugintoolkit.shared.components.ResizablePaneDragSnapshot
import org.wip.plugintoolkit.shared.components.ToolkitEmptyState
import org.wip.plugintoolkit.shared.components.ToolkitPaneResizeHandle
import org.wip.plugintoolkit.shared.components.sidebar.SequelSidebarMode
import org.wip.plugintoolkit.shared.components.sidebar.ToolkitFloatingSidebar
import org.wip.plugintoolkit.shared.components.sidebar.ToolkitSequelSidebarToggleButton
import org.wip.plugintoolkit.shared.components.sidebar.resolveSequelExpanded
import org.wip.plugintoolkit.shared.components.sidebar.toggleSequelSidebarMode
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.pane_drag_or_click_to_expand
import plugintoolkit.composeapp.generated.resources.pane_drag_to_resize_or_collapse
import plugintoolkit.composeapp.generated.resources.sdui_error_boundary_title
import plugintoolkit.composeapp.generated.resources.sdui_toggle_panel
import plugintoolkit.composeapp.generated.resources.sdui_toggle_sidebar

/**
 * Semantic inline alert banner for warnings, info, and success messages.
 */
@Composable
internal fun RenderAlertBanner(
    node: AlertBannerNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    val severityColor = node.severity.toComposeColor()
    val defaultIcon = when (node.severity) {
        SemanticColor.ERROR -> Icons.Default.Error
        SemanticColor.WARNING -> Icons.Default.Warning
        SemanticColor.SUCCESS -> Icons.Default.CheckCircle
        else -> Icons.Default.Info
    }
    val iconVector = node.iconName?.let { SduiIconRegistry.resolve(it) } ?: defaultIcon

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = ToolkitTheme.shapes.medium,
        border = BorderStroke(
            ToolkitTheme.dimensions.borderUnselected,
            severityColor.copy(alpha = ToolkitTheme.opacity.borderLow)
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(severityColor.copy(alpha = ToolkitTheme.opacity.subtleHighlight))
        ) {
            Row(
                modifier = Modifier.padding(
                    horizontal = ToolkitTheme.spacing.md,
                    vertical = ToolkitTheme.dimensions.sduiCompactSpacing
                ),
                horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.dimensions.sduiCompactSpacing),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(ToolkitTheme.dimensions.desktopTouchTargetSize)
                        .clip(CircleShape)
                        .background(severityColor.copy(alpha = ToolkitTheme.opacity.borderLow)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = iconVector,
                        contentDescription = node.severity.name,
                        tint = severityColor,
                        modifier = Modifier.size(ToolkitTheme.dimensions.denseIconSize)
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.xxs)
                ) {
                    val title = node.title
                    if (!title.isNullOrBlank()) {
                        Text(
                            text = title,
                            style = ToolkitTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Text(
                        text = node.message,
                        style = ToolkitTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val actionLabel = node.actionLabel
                if (!actionLabel.isNullOrBlank()) {
                    FilledTonalButton(
                        onClick = { onEvent(UiEvent.Click(node.id, "banner_action")) },
                        shape = ToolkitTheme.shapes.pill,
                        contentPadding = PaddingValues(
                            horizontal = ToolkitTheme.dimensions.sduiCompactSpacing,
                            vertical = ToolkitTheme.spacing.xs
                        ),
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    ) {
                        Text(
                            text = actionLabel,
                            style = ToolkitTheme.typography.labelMedium,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }
    }
}

/**
 * Empty state placeholder when data or queues are empty.
 */
@Composable
internal fun RenderEmptyState(
    node: EmptyStateNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    ToolkitEmptyState(
        title = node.title,
        icon = SduiIconRegistry.resolve(node.iconName),
        modifier = modifier,
        description = node.description,
        actionLabel = node.actionLabel,
        onAction = node.actionLabel?.let {
            { onEvent(UiEvent.Click(node.id, "empty_state_action")) }
        }
    )
}

/**
 * Modal dialog renderer for confirmations and forms.
 */
@Composable
internal fun RenderDialog(
    node: DialogNode,
    onEvent: (UiEvent) -> Unit
) {
    if (!node.isOpen) return

    AlertDialog(
        onDismissRequest = { onEvent(UiEvent.DialogAction(node.id, isConfirmed = false)) },
        shape = ToolkitTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = {
            Text(text = node.title, style = ToolkitTheme.typography.titleLarge)
        },
        text = {
            val dialogScrollState = rememberScrollState()
            val scrollbarReserve = if (dialogScrollState.maxValue > 0) {
                ToolkitTheme.dimensions.sduiScrollbarEndPadding
            } else {
                ToolkitTheme.spacing.none
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = ToolkitTheme.dimensions.sduiFloatingPanelMaxHeight)
            ) {
                CompositionLocalProvider(LocalInVerticalScroll provides true) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(dialogScrollState)
                            .padding(end = scrollbarReserve),
                        verticalArrangement = Arrangement.spacedBy(ToolkitTheme.dimensions.sduiCompactSpacing)
                    ) {
                        RenderColumnChildren(children = node.children, onEvent = onEvent, allowWeight = false)
                    }
                }
                PlatformVerticalScrollbar(
                    scrollState = dialogScrollState,
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onEvent(UiEvent.DialogAction(node.id, isConfirmed = true)) },
                shape = ToolkitTheme.shapes.pill,
                colors = if (node.isDestructive) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                }
            ) {
                Text(text = node.confirmLabel, style = ToolkitTheme.typography.labelLarge)
            }
        },
        dismissButton = node.dismissLabel?.let { label ->
            {
                OutlinedButton(
                    onClick = { onEvent(UiEvent.DialogAction(node.id, isConfirmed = false)) },
                    shape = ToolkitTheme.shapes.pill
                ) {
                    Text(text = label, style = ToolkitTheme.typography.labelLarge)
                }
            }
        }
    )
}

/**
 * Visual error boundary component.
 */
@Composable
internal fun RenderErrorBoundaryNode(
    node: ErrorBoundaryNode,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.errorContainer,
        shape = ToolkitTheme.shapes.medium
    ) {
        Row(
            modifier = Modifier.padding(ToolkitTheme.spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = stringResource(Res.string.sdui_error_boundary_title),
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(ToolkitTheme.dimensions.iconMedium)
            )
            Column(verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.xxs)) {
                Text(
                    text = stringResource(Res.string.sdui_error_boundary_title),
                    style = ToolkitTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error
                )
                Text(
                    text = node.errorMessage,
                    style = ToolkitTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    }
}

/**
 * Application-shell scaffold coordinating top/bottom chrome bars, sidebars, main content,
 * and floating overlay panels.
 */
@Composable
internal fun RenderScaffold(
    node: ScaffoldNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    val chromeShape = ToolkitTheme.shapes.large
    val boardContent = node.content as? BoardNode

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Transparent)
            .padding(ToolkitTheme.spacing.sm)
            .clipToBounds()
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.sm)
        ) {
            node.topBar?.let { top ->
                val barPadding = if (top.modifier.padding == SpacingSize.NONE) {
                    Modifier.padding(horizontal = ToolkitTheme.spacing.md, vertical = ToolkitTheme.spacing.sm)
                } else {
                    Modifier.padding(horizontal = ToolkitTheme.spacing.sm, vertical = ToolkitTheme.spacing.xxs)
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = chromeShape,
                    color = MaterialTheme.colorScheme.surfaceContainer
                ) {
                    CompositionLocalProvider(
                        LocalInSingleLineHeader provides true,
                        LocalInDenseActionBar provides true
                    ) {
                        SafeUiNodeRenderer(
                            node = top,
                            onEvent = onEvent,
                            modifier = Modifier.fillMaxWidth().then(barPadding)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(ToolkitTheme.spacing.sm)
            ) {
                node.leftSidebar?.let { left ->
                    SafeUiNodeRenderer(node = left, onEvent = onEvent, modifier = Modifier.fillMaxHeight())
                }

                Surface(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    shape = chromeShape,
                    color = MaterialTheme.colorScheme.surfaceContainerLowest
                ) {
                    Box(modifier = Modifier.fillMaxSize().clipToBounds()) {
                        val isFullBleedNode = node.content is BoardNode ||
                            node.content is SplitPaneNode ||
                            node.content is ScaffoldNode
                        val contentPadding = when {
                            isFullBleedNode -> ToolkitTheme.spacing.none
                            node.content.modifier.padding == SpacingSize.NONE -> ToolkitTheme.spacing.md
                            else -> ToolkitTheme.spacing.sm
                        }
                        SafeUiNodeRenderer(
                            node = node.content,
                            onEvent = onEvent,
                            modifier = Modifier.fillMaxSize().padding(contentPadding)
                        )

                        // Floating overlay panels stay scoped inside the workspace pane so they
                        // never cover top/bottom bars or sidebars, and clear any active board bars.
                        val topToolbarClearance = if (boardContent?.showToolbar == true) {
                            ToolkitTheme.dimensions.standardButtonHeight + ToolkitTheme.spacing.sm
                        } else {
                            ToolkitTheme.spacing.none
                        }
                        val bottomZoomClearance = if (boardContent?.showZoomControls == true) {
                            ToolkitTheme.dimensions.standardButtonHeight + ToolkitTheme.spacing.sm
                        } else {
                            ToolkitTheme.spacing.none
                        }

                        node.floatingPanels.forEach { panel ->
                            key(panel.id) {
                                val needsTopClearance = panel.anchor == FloatingAnchor.TOP_START ||
                                    panel.anchor == FloatingAnchor.TOP_CENTER ||
                                    panel.anchor == FloatingAnchor.TOP_END
                                val needsBottomClearance = panel.anchor == FloatingAnchor.BOTTOM_END
                                SafeUiNodeRenderer(
                                    node = panel,
                                    onEvent = onEvent,
                                    modifier = Modifier
                                        .align(panel.anchor.toAlignment())
                                        .padding(
                                            start = ToolkitTheme.spacing.md,
                                            top = ToolkitTheme.spacing.md + if (needsTopClearance) topToolbarClearance else ToolkitTheme.spacing.none,
                                            end = ToolkitTheme.spacing.md,
                                            bottom = ToolkitTheme.spacing.md + if (needsBottomClearance) bottomZoomClearance else ToolkitTheme.spacing.none
                                        )
                                )
                            }
                        }
                    }
                }

                node.rightSidebar?.let { right ->
                    SafeUiNodeRenderer(node = right, onEvent = onEvent, modifier = Modifier.fillMaxHeight())
                }
            }

            node.bottomBar?.let { bottom ->
                val barPadding = if (bottom.modifier.padding == SpacingSize.NONE) {
                    Modifier.padding(horizontal = ToolkitTheme.spacing.md, vertical = ToolkitTheme.spacing.sm)
                } else {
                    Modifier.padding(horizontal = ToolkitTheme.spacing.sm, vertical = ToolkitTheme.spacing.xxs)
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = chromeShape,
                    color = MaterialTheme.colorScheme.surfaceContainer
                ) {
                    CompositionLocalProvider(
                        LocalInSingleLineHeader provides true,
                        LocalInDenseActionBar provides true
                    ) {
                        SafeUiNodeRenderer(
                            node = bottom,
                            onEvent = onEvent,
                            modifier = Modifier.fillMaxWidth().then(barPadding)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Collapsible floating overlay panel rendered over scaffold workspaces.
 */
@Composable
internal fun RenderFloatingPanel(
    node: FloatingPanelNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    var isCollapsed by remember(node.id, node.isCollapsed) { mutableStateOf(node.isCollapsed) }
    val widthConstraint = when {
        node.compact -> Modifier
        isCollapsed -> Modifier.widthIn(
            min = ToolkitTheme.dimensions.menuMinWidth,
            max = ToolkitTheme.dimensions.sduiFloatingPanelMaxWidth
        )
        else -> Modifier.widthIn(
            min = ToolkitTheme.dimensions.sduiFloatingPanelMinWidth,
            max = ToolkitTheme.dimensions.sduiFloatingPanelMaxWidth
        )
    }

    Surface(
        modifier = modifier.then(widthConstraint),
        shape = if (node.compact) ToolkitTheme.shapes.pill else ToolkitTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = ToolkitTheme.dimensions.elevationMedium
    ) {
        Column(
            modifier = Modifier.padding(
                horizontal = ToolkitTheme.spacing.md,
                vertical = if (isCollapsed) ToolkitTheme.spacing.sm else ToolkitTheme.spacing.md
            ),
            verticalArrangement = Arrangement.spacedBy(ToolkitTheme.dimensions.sduiCompactSpacing)
        ) {
            val showHeader = node.title != null || node.isCollapsible
            if (showHeader) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ToolkitTheme.shapes.small)
                        .then(
                            if (node.isCollapsible) {
                                Modifier
                                    .clickable { isCollapsed = !isCollapsed }
                                    .pointerHoverIcon(PointerIcon.Hand)
                            } else {
                                Modifier
                            }
                        )
                        .padding(vertical = ToolkitTheme.spacing.xxs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    node.title?.let { titleText ->
                        Text(
                            text = titleText,
                            style = ToolkitTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = ToolkitTheme.spacing.sm)
                        )
                    } ?: Spacer(modifier = Modifier.weight(1f))

                    if (node.isCollapsible) {
                        SduiTooltipBox(tooltip = stringResource(Res.string.sdui_toggle_panel)) {
                            IconButton(
                                onClick = { isCollapsed = !isCollapsed },
                                modifier = Modifier
                                    .size(ToolkitTheme.dimensions.denseIconButtonSize)
                                    .pointerHoverIcon(PointerIcon.Hand)
                            ) {
                                Icon(
                                    imageVector = if (isCollapsed) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowUp,
                                    contentDescription = stringResource(Res.string.sdui_toggle_panel),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(ToolkitTheme.dimensions.denseIconSize)
                                )
                            }
                        }
                    }
                }
            }

            AnimatedVisibility(visible = !isCollapsed) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(ToolkitTheme.dimensions.sduiCompactSpacing)
                ) {
                    if (showHeader) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = ToolkitTheme.opacity.divider)
                        )
                    }
                    val panelScrollState = rememberScrollState()
                    val scrollbarReserve = if (panelScrollState.maxValue > 0) {
                        ToolkitTheme.dimensions.sduiScrollbarEndPadding
                    } else {
                        ToolkitTheme.spacing.none
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = ToolkitTheme.dimensions.sduiFloatingPanelMaxHeight)
                    ) {
                        CompositionLocalProvider(LocalInVerticalScroll provides true) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .verticalScroll(panelScrollState)
                                    .padding(end = scrollbarReserve),
                                verticalArrangement = Arrangement.spacedBy(ToolkitTheme.dimensions.sduiCompactSpacing)
                            ) {
                                RenderColumnChildren(
                                    children = node.children,
                                    onEvent = onEvent,
                                    allowWeight = false
                                )
                            }
                        }
                        PlatformVerticalScrollbar(
                            scrollState = panelScrollState,
                            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                        )
                    }
                }
            }
        }
    }
}

/**
 * Resizable, collapsible sidebar chrome supporting optional two-column sequel panes.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RenderSidebar(
    node: SidebarNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    var isCollapsed by remember(node.id, node.isCollapsed) { mutableStateOf(node.isCollapsed) }
    val isHorizontal = node.attachPoint == SidebarAttachPoint.LEFT || node.attachPoint == SidebarAttachPoint.RIGHT
    val delegatesScrolling = remember(node.children) { node.children.any { it.containsScrollableOrWeightedContent() } }
    val applySidebarScroll = isHorizontal && !delegatesScrolling && !LocalInVerticalScroll.current

    val sequelNodes = node.sequelChildren.orEmpty()
    val hasSequel = isHorizontal && sequelNodes.isNotEmpty()
    var sequelMode by remember(node.id, node.sequelVisible) {
        mutableStateOf(
            if (node.sequelVisible) SequelSidebarMode.Auto else SequelSidebarMode.ForcedCompact
        )
    }
    val isSequelShown = hasSequel && !isCollapsed && resolveSequelExpanded(
        mode = sequelMode,
        isWideViewport = node.sequelVisible
    )
    val sequelWidth = (node.sequelWidthDp?.dp ?: ToolkitTheme.dimensions.floatingSidebarSequelWidth)
        .coerceIn(ToolkitTheme.dimensions.floatingSidebarMinWidth, ToolkitTheme.dimensions.sduiSidebarMaxWidth)

    val requestedPrimaryWidth = (node.modifier.widthDp?.dp ?: ToolkitTheme.dimensions.sduiSidebarDefaultWidth)
        .coerceIn(ToolkitTheme.dimensions.sduiSidebarMinWidth, ToolkitTheme.dimensions.sduiSidebarMaxWidth)
    val collapsedWidth = ToolkitTheme.dimensions.sidebarCollapsedWidth
    val minExpandedWidth = if (isSequelShown) {
        ToolkitTheme.dimensions.sduiSidebarMinWidth + sequelWidth
    } else {
        ToolkitTheme.dimensions.sduiSidebarMinWidth
    }
    val maxExpandedWidth = if (isSequelShown) {
        ToolkitTheme.dimensions.sduiSidebarMaxWidth + sequelWidth
    } else {
        ToolkitTheme.dimensions.sduiSidebarMaxWidth
    }
    val defaultExpandedWidth = if (isSequelShown) {
        requestedPrimaryWidth + sequelWidth
    } else {
        requestedPrimaryWidth
    }

    val motion = MaterialTheme.motionScheme
    val scope = rememberCoroutineScope()
    var dragSnapshot by remember(node.id) {
        mutableStateOf(
            ResizablePaneDragSnapshot(
                isExpanded = !isCollapsed,
                visibleSizeDp = if (isCollapsed) 0f else defaultExpandedWidth.value,
                lastExpandedSizeDp = defaultExpandedWidth.value
            )
        )
    }
    var isDraggingHandle by remember(node.id) { mutableStateOf(false) }
    val animatedSidebarWidthDp = remember(node.id) {
        Animatable(if (isCollapsed) collapsedWidth.value else defaultExpandedWidth.value)
    }

    LaunchedEffect(isCollapsed, isSequelShown, defaultExpandedWidth) {
        if (!isDraggingHandle) {
            val targetWidth = if (isCollapsed) collapsedWidth.value else defaultExpandedWidth.value
            dragSnapshot = dragSnapshot.copy(
                isExpanded = !isCollapsed,
                visibleSizeDp = if (isCollapsed) 0f else defaultExpandedWidth.value,
                lastExpandedSizeDp = defaultExpandedWidth.value,
                overDragCollapseDp = 0f,
                dragOpenProgressDp = 0f
            )
            animatedSidebarWidthDp.animateTo(
                targetValue = targetWidth,
                animationSpec = motion.defaultSpatialSpec()
            )
        }
    }

    val sidebarBorder = BorderStroke(
        ToolkitTheme.dimensions.borderUnselected,
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = ToolkitTheme.opacity.divider)
    )

    if (isHorizontal) {
        val edge = if (node.attachPoint == SidebarAttachPoint.RIGHT) {
            PaneAttachmentEdge.End
        } else {
            PaneAttachmentEdge.Start
        }
        val density = LocalDensity.current
        val collapseThresholdDp = ToolkitTheme.dimensions.paneCollapseDragThreshold.value
        val expandThresholdDp = ToolkitTheme.dimensions.paneExpandDragThreshold.value
        val magneticSnapDp = ToolkitTheme.dimensions.paneMagneticSnapThreshold.value
        val collapseIntentProgress = if (dragSnapshot.isExpanded && collapseThresholdDp > 0f) {
            (dragSnapshot.overDragCollapseDp / collapseThresholdDp).coerceIn(0f, 1f)
        } else {
            0f
        }
        val expandIntentProgress = if (!dragSnapshot.isExpanded && expandThresholdDp > 0f) {
            (dragSnapshot.dragOpenProgressDp / expandThresholdDp).coerceIn(0f, 1f)
        } else {
            0f
        }

        val resizeHandle: @Composable () -> Unit = {
            ToolkitPaneResizeHandle(
                edge = edge,
                isExpanded = !isCollapsed,
                isDragging = isDraggingHandle,
                collapseIntentProgress = collapseIntentProgress,
                expandIntentProgress = expandIntentProgress,
                tooltip = stringResource(
                    if (isCollapsed) Res.string.pane_drag_or_click_to_expand else Res.string.pane_drag_to_resize_or_collapse
                ),
                testTag = "sdui_sidebar_resize_handle_${node.id}",
                onClick = {
                    val nextCollapsed = !isCollapsed
                    isCollapsed = nextCollapsed
                    val nextTarget = if (nextCollapsed) {
                        collapsedWidth.value
                    } else {
                        dragSnapshot.lastExpandedSizeDp.coerceIn(minExpandedWidth.value, maxExpandedWidth.value)
                    }
                    dragSnapshot = dragSnapshot.copy(
                        isExpanded = !nextCollapsed,
                        visibleSizeDp = if (nextCollapsed) 0f else nextTarget,
                        overDragCollapseDp = 0f,
                        dragOpenProgressDp = 0f,
                        rawCursorSizeDp = if (nextCollapsed) 0f else nextTarget
                    )
                    scope.launch {
                        animatedSidebarWidthDp.animateTo(nextTarget, motion.defaultSpatialSpec())
                    }
                },
                onDragStart = {
                    isDraggingHandle = true
                    dragSnapshot = ResizablePaneDragPhysics.onDragStart(dragSnapshot)
                },
                onDragDelta = { deltaX, _ ->
                    val expandSign = if (edge == PaneAttachmentEdge.Start) 1f else -1f
                    val expandDeltaDp = (deltaX / density.density) * expandSign
                    val updated = ResizablePaneDragPhysics.onDragDelta(
                        state = dragSnapshot,
                        expandDeltaDp = expandDeltaDp,
                        minSizeDp = minExpandedWidth.value,
                        maxSizeDp = maxExpandedWidth.value,
                        collapseThresholdDp = collapseThresholdDp,
                        expandThresholdDp = expandThresholdDp,
                        collapsible = true
                    )
                    dragSnapshot = updated
                    scope.launch {
                        animatedSidebarWidthDp.snapTo(updated.visibleSizeDp.coerceAtLeast(collapsedWidth.value))
                    }
                },
                onDragEnd = { velocityX, _ ->
                    val expandSign = if (edge == PaneAttachmentEdge.Start) 1f else -1f
                    val velocityDp = (velocityX / density.density) * expandSign
                    val settled = ResizablePaneDragPhysics.onDragEnd(
                        state = dragSnapshot,
                        defaultSizeDp = defaultExpandedWidth.value,
                        minSizeDp = minExpandedWidth.value,
                        maxSizeDp = maxExpandedWidth.value,
                        magneticSnapDp = magneticSnapDp,
                        collapseThresholdDp = collapseThresholdDp,
                        expandThresholdDp = expandThresholdDp,
                        collapsible = true,
                        releaseExpandVelocityDpPerSec = velocityDp
                    )
                    dragSnapshot = settled
                    isDraggingHandle = false
                    isCollapsed = !settled.isExpanded
                    val target = if (settled.isExpanded) settled.visibleSizeDp else collapsedWidth.value
                    scope.launch {
                        animatedSidebarWidthDp.animateTo(
                            targetValue = target,
                            animationSpec = motion.defaultSpatialSpec(),
                            initialVelocity = velocityDp
                        )
                    }
                }
            )
        }

        val sidebarContent: @Composable (Modifier) -> Unit = { sidebarModifier ->
            ToolkitFloatingSidebar(
                navigationKey = Unit,
                animateNavigation = false,
                animateSequelWidth = false,
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                sequelContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = ToolkitTheme.shapes.large,
                border = sidebarBorder,
                sequelVisible = isSequelShown,
                sequelWidth = sequelWidth,
                sequelContent = if (hasSequel) {
                    {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(ToolkitTheme.dimensions.sduiCompactSpacing),
                            verticalArrangement = Arrangement.spacedBy(ToolkitTheme.dimensions.sduiCompactSpacing)
                        ) {
                            node.sequelTitle?.takeIf { it.isNotBlank() }?.let { titleText ->
                                Text(
                                    text = titleText,
                                    style = ToolkitTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            val sequelScroll = rememberScrollState()
                            val sequelScrollbarReserve = if (sequelScroll.maxValue > 0) {
                                ToolkitTheme.dimensions.sduiScrollbarEndPadding
                            } else {
                                ToolkitTheme.spacing.none
                            }
                            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                CompositionLocalProvider(LocalInVerticalScroll provides true) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .verticalScroll(sequelScroll)
                                            .padding(end = sequelScrollbarReserve),
                                        verticalArrangement = Arrangement.spacedBy(
                                            resolveContainerSpacing(SpacingSize.SMALL, sequelNodes, isVertical = true)
                                        )
                                    ) {
                                        RenderColumnChildren(
                                            children = sequelNodes,
                                            onEvent = onEvent,
                                            allowWeight = false
                                        )
                                    }
                                }
                                if (sequelScroll.maxValue > 0) {
                                    PlatformVerticalScrollbar(
                                        scrollState = sequelScroll,
                                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                                    )
                                }
                            }
                        }
                    }
                } else null,
                modifier = sidebarModifier
                    .width(animatedSidebarWidthDp.value.coerceAtLeast(collapsedWidth.value).dp)
                    .fillMaxHeight()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(ToolkitTheme.dimensions.sduiCompactSpacing),
                    verticalArrangement = Arrangement.spacedBy(ToolkitTheme.dimensions.sduiCompactSpacing)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        if (!isCollapsed) {
                            node.title?.let { titleText ->
                                Text(
                                    text = titleText,
                                    style = ToolkitTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f).padding(end = ToolkitTheme.spacing.xs)
                                )
                            } ?: Spacer(modifier = Modifier.weight(1f))

                            if (hasSequel) {
                                ToolkitSequelSidebarToggleButton(
                                    isExpanded = isSequelShown,
                                    onToggle = { sequelMode = toggleSequelSidebarMode(isSequelShown) }
                                )
                            }
                        }
                        if (node.isCollapsible) {
                            SduiTooltipBox(tooltip = stringResource(Res.string.sdui_toggle_sidebar)) {
                                IconButton(
                                    onClick = { isCollapsed = !isCollapsed },
                                    modifier = Modifier
                                        .size(ToolkitTheme.dimensions.denseIconButtonSize)
                                        .pointerHoverIcon(PointerIcon.Hand)
                                ) {
                                    Icon(
                                        imageVector = if (isCollapsed) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowUp,
                                        contentDescription = stringResource(Res.string.sdui_toggle_sidebar),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(ToolkitTheme.dimensions.denseIconSize)
                                    )
                                }
                            }
                        }
                    }

                    AnimatedVisibility(
                        visible = !isCollapsed,
                        modifier = Modifier.weight(1f).fillMaxWidth()
                    ) {
                        if (applySidebarScroll) {
                            val sidebarScrollState = rememberScrollState()
                            val scrollbarReserve = if (sidebarScrollState.maxValue > 0) {
                                ToolkitTheme.dimensions.sduiScrollbarEndPadding
                            } else {
                                ToolkitTheme.spacing.none
                            }
                            Box(modifier = Modifier.fillMaxSize()) {
                                CompositionLocalProvider(LocalInVerticalScroll provides true) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .verticalScroll(sidebarScrollState)
                                            .padding(end = scrollbarReserve),
                                        verticalArrangement = Arrangement.spacedBy(
                                            resolveContainerSpacing(SpacingSize.SMALL, node.children, isVertical = true)
                                        )
                                    ) {
                                        RenderColumnChildren(
                                            children = node.children,
                                            onEvent = onEvent,
                                            allowWeight = false
                                        )
                                    }
                                }
                                PlatformVerticalScrollbar(
                                    scrollState = sidebarScrollState,
                                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                                )
                            }
                        } else {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(
                                    resolveContainerSpacing(SpacingSize.SMALL, node.children, isVertical = true)
                                )
                            ) {
                                RenderColumnChildren(
                                    children = node.children,
                                    onEvent = onEvent,
                                    allowWeight = true
                                )
                            }
                        }
                    }
                }
            }
        }

        if (node.isCollapsible) {
            Row(modifier = modifier.fillMaxHeight()) {
                if (edge == PaneAttachmentEdge.End) {
                    resizeHandle()
                    sidebarContent(Modifier)
                } else {
                    sidebarContent(Modifier)
                    resizeHandle()
                }
            }
        } else {
            sidebarContent(modifier)
        }
    } else {
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = ToolkitTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = sidebarBorder
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(ToolkitTheme.dimensions.sduiCompactSpacing),
                verticalArrangement = Arrangement.spacedBy(ToolkitTheme.dimensions.sduiCompactSpacing)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    if (!isCollapsed) {
                        node.title?.let { titleText ->
                            Text(
                                text = titleText,
                                style = ToolkitTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).padding(end = ToolkitTheme.spacing.xs)
                            )
                        } ?: Spacer(modifier = Modifier.weight(1f))
                    }
                    if (node.isCollapsible) {
                        SduiTooltipBox(tooltip = stringResource(Res.string.sdui_toggle_sidebar)) {
                            IconButton(
                                onClick = { isCollapsed = !isCollapsed },
                                modifier = Modifier
                                    .size(ToolkitTheme.dimensions.denseIconButtonSize)
                                    .pointerHoverIcon(PointerIcon.Hand)
                            ) {
                                Icon(
                                    imageVector = if (isCollapsed) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowUp,
                                    contentDescription = stringResource(Res.string.sdui_toggle_sidebar),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(ToolkitTheme.dimensions.denseIconSize)
                                )
                            }
                        }
                    }
                }
                AnimatedVisibility(
                    visible = !isCollapsed,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(
                            resolveContainerSpacing(SpacingSize.SMALL, node.children, isVertical = true)
                        )
                    ) {
                        RenderColumnChildren(
                            children = node.children,
                            onEvent = onEvent,
                            allowWeight = true
                        )
                    }
                }
            }
        }
    }
}
