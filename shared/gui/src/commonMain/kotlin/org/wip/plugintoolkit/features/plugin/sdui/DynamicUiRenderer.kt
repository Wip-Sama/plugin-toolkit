package org.wip.plugintoolkit.features.plugin.sdui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.wip.plugintoolkit.api.sdui.AccordionNode
import org.wip.plugintoolkit.api.sdui.AlertBannerNode
import org.wip.plugintoolkit.api.sdui.AlignmentRole
import org.wip.plugintoolkit.api.sdui.BadgeNode
import org.wip.plugintoolkit.api.sdui.BoardNode
import org.wip.plugintoolkit.api.sdui.BoxNode
import org.wip.plugintoolkit.api.sdui.BreadcrumbsNode
import org.wip.plugintoolkit.api.sdui.ButtonGroupNode
import org.wip.plugintoolkit.api.sdui.ButtonNode
import org.wip.plugintoolkit.api.sdui.CardNode
import org.wip.plugintoolkit.api.sdui.CheckboxNode
import org.wip.plugintoolkit.api.sdui.ChipGroupNode
import org.wip.plugintoolkit.api.sdui.CodeBlockNode
import org.wip.plugintoolkit.api.sdui.ColorPickerNode
import org.wip.plugintoolkit.api.sdui.ColumnNode
import org.wip.plugintoolkit.api.sdui.DatePickerNode
import org.wip.plugintoolkit.api.sdui.DialogNode
import org.wip.plugintoolkit.api.sdui.DividerNode
import org.wip.plugintoolkit.api.sdui.DropdownNode
import org.wip.plugintoolkit.api.sdui.EmptyStateNode
import org.wip.plugintoolkit.api.sdui.ErrorBoundaryNode
import org.wip.plugintoolkit.api.sdui.FabMenuNode
import org.wip.plugintoolkit.api.sdui.FabNode
import org.wip.plugintoolkit.api.sdui.FilePickerNode
import org.wip.plugintoolkit.api.sdui.FloatingAnchor
import org.wip.plugintoolkit.api.sdui.FloatingPanelNode
import org.wip.plugintoolkit.api.sdui.FloatingToolbarNode
import org.wip.plugintoolkit.api.sdui.FlowRowNode
import org.wip.plugintoolkit.api.sdui.GridNode
import org.wip.plugintoolkit.api.sdui.IconButtonNode
import org.wip.plugintoolkit.api.sdui.IconNode
import org.wip.plugintoolkit.api.sdui.ImageCompareNode
import org.wip.plugintoolkit.api.sdui.ImageNode
import org.wip.plugintoolkit.api.sdui.KeyValueListNode
import org.wip.plugintoolkit.api.sdui.ListItemNode
import org.wip.plugintoolkit.api.sdui.LoadingIndicatorNode
import org.wip.plugintoolkit.api.sdui.MarkdownTextNode
import org.wip.plugintoolkit.api.sdui.MediaPlayerNode
import org.wip.plugintoolkit.api.sdui.MenuNode
import org.wip.plugintoolkit.api.sdui.MultiSelectDropdownNode
import org.wip.plugintoolkit.api.sdui.NumberInputNode
import org.wip.plugintoolkit.api.sdui.PaginationNode
import org.wip.plugintoolkit.api.sdui.ProgressBarNode
import org.wip.plugintoolkit.api.sdui.RadioGroupNode
import org.wip.plugintoolkit.api.sdui.RangeSliderNode
import org.wip.plugintoolkit.api.sdui.RowNode
import org.wip.plugintoolkit.api.sdui.ScaffoldNode
import org.wip.plugintoolkit.api.sdui.ScrollableColumnNode
import org.wip.plugintoolkit.api.sdui.ScrollableRowNode
import org.wip.plugintoolkit.api.sdui.SearchBarNode
import org.wip.plugintoolkit.api.sdui.ShapeRole
import org.wip.plugintoolkit.api.sdui.SideSheetNode
import org.wip.plugintoolkit.api.sdui.SidebarNode
import org.wip.plugintoolkit.api.sdui.SliderNode
import org.wip.plugintoolkit.api.sdui.SpacerNode
import org.wip.plugintoolkit.api.sdui.SpacingSize
import org.wip.plugintoolkit.api.sdui.SplitButtonNode
import org.wip.plugintoolkit.api.sdui.SplitPaneNode
import org.wip.plugintoolkit.api.sdui.StepperNode
import org.wip.plugintoolkit.api.sdui.TableNode
import org.wip.plugintoolkit.api.sdui.TabsNode
import org.wip.plugintoolkit.api.sdui.TextInputNode
import org.wip.plugintoolkit.api.sdui.TextNode
import org.wip.plugintoolkit.api.sdui.TimePickerNode
import org.wip.plugintoolkit.api.sdui.ToggleNode
import org.wip.plugintoolkit.api.sdui.TreeViewNode
import org.wip.plugintoolkit.api.sdui.TypographyRole
import org.wip.plugintoolkit.api.sdui.UiEvent
import org.wip.plugintoolkit.api.sdui.UiModifier
import org.wip.plugintoolkit.api.sdui.UiNode
import org.wip.plugintoolkit.api.sdui.UnknownNode
import org.wip.plugintoolkit.core.theme.ToolkitTheme
import org.wip.plugintoolkit.core.utils.PlatformContextMenuArea
import org.wip.plugintoolkit.core.utils.PlatformContextMenuItem
import org.wip.plugintoolkit.shared.components.ToolkitTooltipBox
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.sdui_unsupported_node

/**
 * Tracks whether the current composition subtree is already inside a vertical scroll container.
 */
internal val LocalInVerticalScroll = compositionLocalOf { false }

/**
 * Tracks whether SDUI root CompositionLocals (desktop touch target density) have been applied.
 */
private val LocalInSduiRoot = compositionLocalOf { false }

/**
 * Tracks compact spatial board containers where plugin-specified micro spacing must be preserved.
 */
internal val LocalInCompactSduiSurface = compositionLocalOf { false }

/**
 * Tracks dense action toolbars / trailing strips where icon buttons should use compact sizing.
 */
internal val LocalInDenseActionBar = compositionLocalOf { false }

/**
 * Tracks single-line chrome bars (topBar / bottomBar) so title text truncates cleanly.
 */
internal val LocalInSingleLineHeader = compositionLocalOf { false }

/**
 * Root boundary renderer that enforces Material 3 desktop interactive density and delegates to [RenderUiNode].
 */
@Composable
fun SafeUiNodeRenderer(
    node: UiNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    if (LocalInSduiRoot.current) {
        val nextDepth = LocalSduiNodeDepth.current + 1
        CompositionLocalProvider(LocalSduiNodeDepth provides nextDepth) {
            RenderUiNode(node = node, onEvent = onEvent, modifier = modifier)
        }
    } else {
        val textInputFocusTracker = remember { SduiTextInputFocusTracker() }
        val shortcutRegistry = remember { SduiShortcutRegistry() }
        val rootFocusRequester = remember { FocusRequester() }
        val focusManager = LocalFocusManager.current

        LaunchedEffect(Unit) {
            runCatching { rootFocusRequester.requestFocus() }
        }

        val wrappedOnEvent: (UiEvent) -> Unit = remember(onEvent, textInputFocusTracker, rootFocusRequester, focusManager) {
            { event ->
                if (event !is UiEvent.TextChanged && textInputFocusTracker.isTyping) {
                    focusManager.clearFocus()
                    runCatching { rootFocusRequester.requestFocus() }
                }
                onEvent(event)
            }
        }

        CompositionLocalProvider(
            LocalInSduiRoot provides true,
            LocalMinimumInteractiveComponentSize provides ToolkitTheme.dimensions.desktopTouchTargetSize,
            LocalSduiTextInputFocusTracker provides textInputFocusTracker,
            LocalSduiShortcutRegistry provides shortcutRegistry,
            LocalSduiNodeDepth provides 0
        ) {
            RenderUiNode(
                node = node,
                onEvent = wrappedOnEvent,
                modifier = modifier
                    .focusRequester(rootFocusRequester)
                    .sduiRootShortcutHost(
                        registry = shortcutRegistry,
                        tracker = textInputFocusTracker,
                        onEvent = wrappedOnEvent
                    )
            )
        }
    }
}

/**
 * Shared Material 3 TooltipBox wrapper for icon controls and chrome toggles.
 */
@Composable
internal fun SduiTooltipBox(
    tooltip: String?,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    ToolkitTooltipBox(tooltip = tooltip, modifier = modifier, content = content)
}

/**
 * Resolves container item spacing while enforcing Material 3 grid minimums unless inside a compact spatial widget.
 */
@Composable
internal fun resolveContainerSpacing(
    requested: SpacingSize,
    children: List<UiNode>,
    isVertical: Boolean
): Dp {
    if (children.size <= 1) return ToolkitTheme.spacing.none
    val requestedDp = requested.toDp()
    if (LocalInCompactSduiSurface.current) return requestedDp

    val isPureInlineText = children.all { it is TextNode || it is BadgeNode }
    val hasBlockChildren = isVertical && children.any {
        it is CardNode ||
            it is TextInputNode ||
            it is DropdownNode ||
            it is RadioGroupNode ||
            it is NumberInputNode ||
            it is SearchBarNode ||
            it is AccordionNode ||
            it is CodeBlockNode ||
            it is TableNode ||
            it is KeyValueListNode ||
            it is MarkdownTextNode ||
            it is MultiSelectDropdownNode ||
            it is RangeSliderNode ||
            it is FlowRowNode ||
            it is TreeViewNode ||
            it is FilePickerNode ||
            it is ColorPickerNode ||
            it is BreadcrumbsNode ||
            it is PaginationNode ||
            it is StepperNode ||
            it is AlertBannerNode ||
            it is SplitPaneNode ||
            it is TabsNode ||
            it is GridNode
    }
    val minimumEnforced = when {
        isPureInlineText -> ToolkitTheme.spacing.xs
        hasBlockChildren -> ToolkitTheme.dimensions.sduiCompactSpacing
        else -> ToolkitTheme.spacing.sm
    }
    return maxOf(requestedDp, minimumEnforced)
}

/**
 * Applies desktop form width normalization when a field does not specify explicit sizing constraints.
 */
@Composable
internal fun Modifier.withFormWidthConstraint(uiModifier: UiModifier): Modifier {
    val hasExplicitWidth = uiModifier.widthDp != null ||
        uiModifier.fillMaxWidth != null ||
        uiModifier.maxWidthDp != null
    return if (hasExplicitWidth) {
        this
    } else {
        widthIn(max = ToolkitTheme.dimensions.sduiFormMaxWidth).fillMaxWidth()
    }
}

/**
 * Shared tonal color palette for SDUI outlined text inputs.
 */
@Composable
internal fun sduiOutlinedTextFieldColors() = OutlinedTextFieldDefaults.colors(
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
    focusedBorderColor = MaterialTheme.colorScheme.primary
)

/**
 * Recursive dynamic UI component dispatcher.
 * Delegates node-family rendering to cohesive internal files:
 * - [SduiLayoutContainerNodes.kt] (columns, rows, boxes, flow rows, cards, tabs, split panes, spacers)
 * - [SduiChromeAndOverlayNodes.kt] (scaffolds, floating panels, sidebars, dialogs, banners, empty/error states)
 * - [SduiBasicInputNodes.kt] (buttons, icon buttons, text inputs, toggles, sliders, dropdowns, checkboxes, chips)
 * - [SduiDataAndMediaNodes.kt] (text, badges, icons, images, progress bars, loading indicators, list items)
 */
@Composable
fun RenderUiNode(
    node: UiNode,
    onEvent: (UiEvent) -> Unit,
    modifier: Modifier = Modifier
) {
    if (!node.modifier.visible) return

    // Sidebars manage their own collapse-aware animated width from node.modifier.widthDp.
    val modifierSpec = if (node is SidebarNode) node.modifier.copy(widthDp = null) else node.modifier
    val appliedModifier = modifier
        .applyUiModifier(modifierSpec)
        .sduiShortcuts(
            nodeId = node.id,
            shortcuts = modifierSpec.shortcuts,
            enabled = modifierSpec.enabled,
            onEvent = onEvent
        )
        .sduiDropTarget(
            nodeId = node.id,
            dropTarget = modifierSpec.dropTarget,
            enabled = modifierSpec.enabled,
            clipRounded = modifierSpec.clipRounded,
            onEvent = onEvent
        )

    val contextMenuEntries = remember(node.id, modifierSpec.contextMenu, onEvent) {
        modifierSpec.contextMenu
            .filter { it.enabled }
            .map { item ->
                PlatformContextMenuItem(label = item.label) {
                    onEvent(UiEvent.Click(node.id, item.action ?: item.key))
                }
            }
    }
    val effectiveTooltip = when {
        node is DialogNode -> null
        node is IconButtonNode && (!node.tooltip.isNullOrBlank() || !modifierSpec.tooltip.isNullOrBlank()) -> null
        else -> modifierSpec.tooltip
    }

    PlatformContextMenuArea(items = contextMenuEntries, enabled = modifierSpec.enabled) {
        SduiTooltipBox(tooltip = effectiveTooltip) {
            when (node) {
                // Layout & Containers
                is ColumnNode -> RenderColumnNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is RowNode -> RenderRowNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is BoxNode -> RenderBoxNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is FlowRowNode -> RenderFlowRowNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is CardNode -> RenderCardNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is ScrollableColumnNode -> RenderScrollableColumnNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is ScrollableRowNode -> RenderScrollableRow(node = node, onEvent = onEvent, modifier = appliedModifier)
                is GridNode -> RenderGridNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is SplitPaneNode -> RenderSplitPane(node = node, onEvent = onEvent, modifier = appliedModifier)
                is TabsNode -> RenderTabs(node = node, onEvent = onEvent, modifier = appliedModifier)
                is SpacerNode -> RenderSpacer(node = node, modifier = appliedModifier)
                is DividerNode -> HorizontalDivider(
                    modifier = appliedModifier,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = ToolkitTheme.opacity.divider)
                )

                // Chrome & Overlays
                is ScaffoldNode -> RenderScaffold(node = node, onEvent = onEvent, modifier = appliedModifier)
                is FloatingPanelNode -> RenderFloatingPanel(node = node, onEvent = onEvent, modifier = appliedModifier)
                is SidebarNode -> RenderSidebar(node = node, onEvent = onEvent, modifier = appliedModifier)
                is DialogNode -> RenderDialog(node = node, onEvent = onEvent)
                is AlertBannerNode -> RenderAlertBanner(node = node, onEvent = onEvent, modifier = appliedModifier)
                is EmptyStateNode -> RenderEmptyState(node = node, onEvent = onEvent, modifier = appliedModifier)
                is ErrorBoundaryNode -> RenderErrorBoundaryNode(node = node, modifier = appliedModifier)
                is SideSheetNode -> RenderSideSheetNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is FloatingToolbarNode -> RenderFloatingToolbarNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is FabNode -> RenderFabNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is FabMenuNode -> RenderFabMenuNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is MenuNode -> RenderMenuNode(node = node, onEvent = onEvent, modifier = appliedModifier)

                // Basic Inputs & Actions
                is ButtonNode -> RenderButtonNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is ButtonGroupNode -> RenderButtonGroupNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is SplitButtonNode -> RenderSplitButtonNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is IconButtonNode -> RenderIconButton(node = node, onEvent = onEvent, modifier = appliedModifier)
                is TextInputNode -> RenderTextInput(node = node, onEvent = onEvent, modifier = appliedModifier)
                is ToggleNode -> RenderToggleNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is SliderNode -> RenderSliderNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is RangeSliderNode -> RenderRangeSliderNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is DropdownNode -> RenderDropdown(node = node, onEvent = onEvent, modifier = appliedModifier)
                is MultiSelectDropdownNode -> RenderMultiSelectDropdownNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is CheckboxNode -> RenderCheckbox(node = node, onEvent = onEvent, modifier = appliedModifier)
                is ChipGroupNode -> RenderChipGroup(node = node, onEvent = onEvent, modifier = appliedModifier)
                is RadioGroupNode -> RenderRadioGroup(node = node, onEvent = onEvent, modifier = appliedModifier)
                is NumberInputNode -> RenderNumberInput(node = node, onEvent = onEvent, modifier = appliedModifier)
                is SearchBarNode -> RenderSearchBar(node = node, onEvent = onEvent, modifier = appliedModifier)
                is FilePickerNode -> RenderFilePickerNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is ColorPickerNode -> RenderColorPickerNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is DatePickerNode -> RenderDatePickerNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is TimePickerNode -> RenderTimePickerNode(node = node, onEvent = onEvent, modifier = appliedModifier)

                // Data, Rich Controls & Media
                is TextNode -> RenderTextNode(node = node, modifier = appliedModifier)
                is BadgeNode -> RenderBadgeNode(node = node, modifier = appliedModifier)
                is IconNode -> RenderIconNode(node = node, modifier = appliedModifier)
                is ImageNode -> RenderImageNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is ImageCompareNode -> RenderImageCompareNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is MediaPlayerNode -> RenderMediaPlayerNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is ProgressBarNode -> RenderProgressBar(node = node, modifier = appliedModifier)
                is LoadingIndicatorNode -> RenderLoadingIndicator(node = node, modifier = appliedModifier)
                is ListItemNode -> RenderListItem(node = node, onEvent = onEvent, modifier = appliedModifier)
                is AccordionNode -> RenderAccordion(node = node, onEvent = onEvent, modifier = appliedModifier)
                is CodeBlockNode -> RenderCodeBlock(node = node, modifier = appliedModifier)
                is TableNode -> RenderTableNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is KeyValueListNode -> RenderKeyValueListNode(node = node, modifier = appliedModifier)
                is MarkdownTextNode -> RenderMarkdownTextNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is TreeViewNode -> RenderTreeViewNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is BreadcrumbsNode -> RenderBreadcrumbsNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is PaginationNode -> RenderPaginationNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is StepperNode -> RenderStepperNode(node = node, onEvent = onEvent, modifier = appliedModifier)
                is BoardNode -> BoardNodeRenderer(node = node, onEvent = onEvent, modifier = appliedModifier)
                is UnknownNode -> Surface(
                    modifier = appliedModifier,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = ToolkitTheme.shapes.small
                ) {
                    Text(
                        text = stringResource(Res.string.sdui_unsupported_node, node.rawType),
                        style = ToolkitTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(ToolkitTheme.spacing.xs)
                    )
                }
            }
        }
    }
}

/**
 * Renders child nodes inside a [ColumnScope] honoring weight and horizontal alignment modifiers.
 */
@Composable
internal fun ColumnScope.RenderColumnChildren(
    children: List<UiNode>,
    onEvent: (UiEvent) -> Unit,
    allowWeight: Boolean
) {
    children.forEach { child ->
        key(child.id) {
            var childModifier: Modifier = Modifier
            if (allowWeight) {
                child.modifier.weight?.let { weight ->
                    if (weight > 0f) {
                        childModifier = childModifier.weight(weight)
                    }
                }
            }
            child.modifier.alignment?.let { align ->
                childModifier = childModifier.align(align.toHorizontalAlignment())
            }
            SafeUiNodeRenderer(node = child, onEvent = onEvent, modifier = childModifier)
        }
    }
}

internal fun UiNode.containsScrollableOrWeightedContent(): Boolean {
    if ((modifier.weight ?: 0f) > 0f) return true
    return when (this) {
        is ScrollableColumnNode, is GridNode, is SplitPaneNode, is BoardNode -> true
        is ColumnNode -> children.any { it.containsScrollableOrWeightedContent() }
        is BoxNode -> children.any { it.containsScrollableOrWeightedContent() }
        is RowNode -> children.any { it.containsScrollableOrWeightedContent() }
        is FlowRowNode -> children.any { it.containsScrollableOrWeightedContent() }
        is AccordionNode -> children.any { it.containsScrollableOrWeightedContent() }
        is TabsNode -> content.containsScrollableOrWeightedContent()
        else -> false
    }
}

/**
 * Resolves the active Compose [Shape] from a [UiModifier]'s semantic corner radius or `clipRounded` flag.
 */
@Composable
internal fun resolveUiModifierShape(uiModifier: UiModifier): Shape = when (uiModifier.cornerRadius) {
    ShapeRole.NONE -> RoundedCornerShape(ToolkitTheme.spacing.none)
    ShapeRole.EXTRA_SMALL -> ToolkitTheme.shapes.extraSmall
    ShapeRole.SMALL -> ToolkitTheme.shapes.small
    ShapeRole.MEDIUM -> ToolkitTheme.shapes.medium
    ShapeRole.LARGE -> ToolkitTheme.shapes.large
    ShapeRole.EXTRA_LARGE -> ToolkitTheme.shapes.extraLarge
    ShapeRole.PILL -> ToolkitTheme.shapes.pill
    null -> if (uiModifier.clipRounded) {
        ToolkitTheme.shapes.medium
    } else {
        RoundedCornerShape(ToolkitTheme.spacing.none)
    }
}

/**
 * Map [SpacingSize] to Material 3 4dp/8dp grid theme tokens.
 */
@Composable
fun SpacingSize.toDp(): Dp = when (this) {
    SpacingSize.NONE -> ToolkitTheme.spacing.none
    SpacingSize.EXTRA_SMALL -> ToolkitTheme.spacing.xs
    SpacingSize.SMALL -> ToolkitTheme.spacing.sm
    SpacingSize.MEDIUM_SMALL -> ToolkitTheme.dimensions.sduiCompactSpacing
    SpacingSize.MEDIUM -> ToolkitTheme.spacing.md
    SpacingSize.LARGE -> ToolkitTheme.spacing.lg
    SpacingSize.EXTRA_LARGE -> ToolkitTheme.spacing.xl
}

/**
 * Map [TypographyRole] to theme TextStyle.
 */
@Composable
fun TypographyRole.toTextStyle(): TextStyle = when (this) {
    TypographyRole.DISPLAY -> ToolkitTheme.typography.displayLarge
    TypographyRole.HEADLINE -> ToolkitTheme.typography.headlineMedium
    TypographyRole.TITLE_LARGE -> ToolkitTheme.typography.titleLarge
    TypographyRole.TITLE_MEDIUM -> ToolkitTheme.typography.titleMedium
    TypographyRole.BODY_LARGE -> ToolkitTheme.typography.bodyLarge
    TypographyRole.BODY_MEDIUM -> ToolkitTheme.typography.bodyMedium
    TypographyRole.BODY_SMALL -> ToolkitTheme.typography.bodySmall
    TypographyRole.LABEL -> ToolkitTheme.typography.labelMedium
}

/**
 * Map [AlignmentRole] to Horizontal alignment.
 */
fun AlignmentRole.toHorizontalAlignment(): Alignment.Horizontal = when (this) {
    AlignmentRole.START, AlignmentRole.TOP_START, AlignmentRole.BOTTOM_START, AlignmentRole.CENTER_START -> Alignment.Start
    AlignmentRole.CENTER, AlignmentRole.TOP_CENTER, AlignmentRole.BOTTOM_CENTER -> Alignment.CenterHorizontally
    AlignmentRole.END, AlignmentRole.TOP_END, AlignmentRole.BOTTOM_END, AlignmentRole.CENTER_END -> Alignment.End
    else -> Alignment.Start
}

/**
 * Map [AlignmentRole] to Vertical alignment.
 */
fun AlignmentRole.toVerticalAlignment(): Alignment.Vertical = when (this) {
    AlignmentRole.TOP, AlignmentRole.TOP_START, AlignmentRole.TOP_CENTER, AlignmentRole.TOP_END -> Alignment.Top
    AlignmentRole.CENTER, AlignmentRole.START, AlignmentRole.END, AlignmentRole.CENTER_START, AlignmentRole.CENTER_END -> Alignment.CenterVertically
    AlignmentRole.BOTTOM, AlignmentRole.BOTTOM_START, AlignmentRole.BOTTOM_CENTER, AlignmentRole.BOTTOM_END -> Alignment.Bottom
}

/**
 * Map [AlignmentRole] to Box alignment.
 */
fun AlignmentRole.toBoxAlignment(): Alignment = when (this) {
    AlignmentRole.START, AlignmentRole.TOP_START -> Alignment.TopStart
    AlignmentRole.TOP, AlignmentRole.TOP_CENTER -> Alignment.TopCenter
    AlignmentRole.TOP_END -> Alignment.TopEnd
    AlignmentRole.CENTER_START -> Alignment.CenterStart
    AlignmentRole.CENTER -> Alignment.Center
    AlignmentRole.CENTER_END -> Alignment.CenterEnd
    AlignmentRole.BOTTOM_START -> Alignment.BottomStart
    AlignmentRole.BOTTOM, AlignmentRole.BOTTOM_CENTER -> Alignment.BottomCenter
    AlignmentRole.END, AlignmentRole.BOTTOM_END -> Alignment.BottomEnd
}

/**
 * Map [FloatingAnchor] to Compose Box alignment.
 */
fun FloatingAnchor.toAlignment(): Alignment = when (this) {
    FloatingAnchor.TOP_START -> Alignment.TopStart
    FloatingAnchor.TOP_CENTER -> Alignment.TopCenter
    FloatingAnchor.TOP_END -> Alignment.TopEnd
    FloatingAnchor.CENTER_START -> Alignment.CenterStart
    FloatingAnchor.CENTER -> Alignment.Center
    FloatingAnchor.CENTER_END -> Alignment.CenterEnd
    FloatingAnchor.BOTTOM_START -> Alignment.BottomStart
    FloatingAnchor.BOTTOM_CENTER -> Alignment.BottomCenter
    FloatingAnchor.BOTTOM_END -> Alignment.BottomEnd
}

/**
 * Apply layout modifiers defined in [UiModifier].
 */
@Composable
fun Modifier.applyUiModifier(uiModifier: UiModifier): Modifier {
    var mod = this
    uiModifier.fillMaxWidth?.let { factor ->
        mod = mod.fillMaxWidth(factor)
    }
    uiModifier.fillMaxHeight?.let { factor ->
        mod = mod.fillMaxHeight(factor)
    }
    uiModifier.widthDp?.let { width ->
        mod = mod.width(width.dp)
    }
    uiModifier.heightDp?.let { height ->
        mod = mod.height(height.dp)
    }
    val minW = uiModifier.minWidthDp?.dp ?: Dp.Unspecified
    val maxW = uiModifier.maxWidthDp?.dp ?: Dp.Unspecified
    if (minW != Dp.Unspecified || maxW != Dp.Unspecified) {
        mod = mod.widthIn(min = minW, max = maxW)
    }
    val minH = uiModifier.minHeightDp?.dp ?: Dp.Unspecified
    val maxH = uiModifier.maxHeightDp?.dp ?: Dp.Unspecified
    if (minH != Dp.Unspecified || maxH != Dp.Unspecified) {
        mod = mod.heightIn(min = minH, max = maxH)
    }
    uiModifier.aspectRatio?.let { ratio ->
        mod = mod.aspectRatio(ratio)
    }
    val cornerShape = resolveUiModifierShape(uiModifier)
    if (uiModifier.clipRounded || uiModifier.cornerRadius != null) {
        mod = mod.clip(cornerShape)
    }
    uiModifier.backgroundColor?.let { bgColor ->
        mod = mod.background(bgColor.toComposeColor(), cornerShape)
    }
    uiModifier.borderColor?.let { bColor ->
        mod = mod.border(ToolkitTheme.dimensions.borderUnselected, bColor.toComposeColor(), cornerShape)
    }
    if (uiModifier.padding != SpacingSize.NONE) {
        mod = mod.padding(uiModifier.padding.toDp())
    }
    return mod
}
