package org.wip.plugintoolkit.features.plugin.sdui

import org.wip.plugintoolkit.api.sdui.AccordionNode
import org.wip.plugintoolkit.api.sdui.AlertBannerNode
import org.wip.plugintoolkit.api.sdui.BadgeNode
import org.wip.plugintoolkit.api.sdui.BoardLayer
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
import org.wip.plugintoolkit.api.sdui.SideSheetNode
import org.wip.plugintoolkit.api.sdui.SidebarNode
import org.wip.plugintoolkit.api.sdui.SliderNode
import org.wip.plugintoolkit.api.sdui.SpacerNode
import org.wip.plugintoolkit.api.sdui.SplitButtonNode
import org.wip.plugintoolkit.api.sdui.SplitPaneNode
import org.wip.plugintoolkit.api.sdui.StepperNode
import org.wip.plugintoolkit.api.sdui.TableNode
import org.wip.plugintoolkit.api.sdui.TableRow
import org.wip.plugintoolkit.api.sdui.TabsNode
import org.wip.plugintoolkit.api.sdui.TextInputNode
import org.wip.plugintoolkit.api.sdui.TextNode
import org.wip.plugintoolkit.api.sdui.TimePickerNode
import org.wip.plugintoolkit.api.sdui.ToggleNode
import org.wip.plugintoolkit.api.sdui.TreeNodeItem
import org.wip.plugintoolkit.api.sdui.TreeViewNode
import org.wip.plugintoolkit.api.sdui.UiDropTarget
import org.wip.plugintoolkit.api.sdui.UiModifier
import org.wip.plugintoolkit.api.sdui.UiNode
import org.wip.plugintoolkit.api.sdui.UiNodeTree
import org.wip.plugintoolkit.api.sdui.UnknownNode
import org.wip.plugintoolkit.api.sdui.VectorPathData

/**
 * Defensively copies every `List`, `Map`, and `Set` inside a plugin-supplied [UiNodeTree]
 * so in-place mutations to plugin-owned backing collections cannot violate Compose's stability
 * contract in `compose_stability.conf`.
 */
internal fun UiNodeTree.defensivelyCopyCollections(): UiNodeTree =
    copy(root = root.defensivelyCopyCollections())

internal fun UiModifier.defensivelyCopyCollections(): UiModifier =
    copy(
        shortcuts = shortcuts.toList(),
        contextMenu = contextMenu.toList(),
        dropTarget = dropTarget?.defensivelyCopyCollections()
    )

internal fun UiDropTarget.defensivelyCopyCollections(): UiDropTarget =
    copy(allowedExtensions = allowedExtensions.toList())

internal fun VectorPathData.defensivelyCopyCollections(): VectorPathData =
    copy(points = points.toList())

internal fun BoardLayer.defensivelyCopyCollections(): BoardLayer = when (this) {
    is BoardLayer.PathLayer -> copy(path = path.defensivelyCopyCollections())
    is BoardLayer.ComponentLayer -> copy(content = content.defensivelyCopyCollections())
    is BoardLayer.TextLayer -> this
    is BoardLayer.ImageLayer -> this
    is BoardLayer.ShapeLayer -> this
}

internal fun TableRow.defensivelyCopyCollections(): TableRow =
    copy(cells = cells.toMap())

internal fun TreeNodeItem.defensivelyCopyCollections(): TreeNodeItem =
    copy(children = children.map { it.defensivelyCopyCollections() })

private fun FloatingPanelNode.copyPanel(): FloatingPanelNode =
    copy(
        children = children.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )

private fun SidebarNode.copySidebar(): SidebarNode =
    copy(
        children = children.map { it.defensivelyCopyCollections() },
        sequelChildren = sequelChildren?.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )

/**
 * Recursively copies all collection fields throughout a [UiNode] AST subtree so the Compose
 * runtime exclusively observes host-owned immutable snapshots.
 */
internal fun UiNode.defensivelyCopyCollections(): UiNode = when (this) {
    is ColumnNode -> copy(
        children = children.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )
    is RowNode -> copy(
        children = children.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )
    is BoxNode -> copy(
        children = children.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )
    is CardNode -> copy(
        children = children.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )
    is ScrollableColumnNode -> copy(
        children = children.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )
    is GridNode -> copy(
        children = children.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )
    is ScaffoldNode -> copy(
        content = content.defensivelyCopyCollections(),
        leftSidebar = leftSidebar?.defensivelyCopyCollections(),
        rightSidebar = rightSidebar?.defensivelyCopyCollections(),
        bottomBar = bottomBar?.defensivelyCopyCollections(),
        floatingPanels = floatingPanels.map { it.copyPanel() },
        topBar = topBar?.defensivelyCopyCollections(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is FloatingPanelNode -> copyPanel()
    is SidebarNode -> copySidebar()
    is TextNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is ButtonNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is ButtonGroupNode -> copy(
        items = items.toList(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is SplitButtonNode -> copy(
        menuItems = menuItems.toList(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is TextInputNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is ToggleNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is SliderNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is DropdownNode -> copy(
        options = options.toMap(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is RadioGroupNode -> copy(
        options = options.toList(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is NumberInputNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is SearchBarNode -> copy(
        suggestions = suggestions.toList(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is ImageNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is IconNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is IconButtonNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is ProgressBarNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is LoadingIndicatorNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is TabsNode -> copy(
        tabs = tabs.toList(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is ListItemNode -> copy(
        trailingContent = trailingContent.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )
    is CheckboxNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is ChipGroupNode -> copy(
        chips = chips.toList(),
        selectedKeys = selectedKeys.toSet(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is AlertBannerNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is EmptyStateNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is DialogNode -> copy(
        children = children.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )
    is SplitPaneNode -> copy(
        first = first.defensivelyCopyCollections(),
        second = second.defensivelyCopyCollections(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is SpacerNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is ScrollableRowNode -> copy(
        children = children.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )
    is BadgeNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is DividerNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is BoardNode -> copy(
        layers = layers.map { it.defensivelyCopyCollections() },
        selectedLayerIds = selectedLayerIds.toSet(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is UnknownNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is AccordionNode -> copy(
        children = children.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )
    is CodeBlockNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is TableNode -> copy(
        columns = columns.toList(),
        rows = rows.map { it.defensivelyCopyCollections() },
        selectedRowKeys = selectedRowKeys.toSet(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is FlowRowNode -> copy(
        children = children.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )
    is KeyValueListNode -> copy(
        entries = entries.toList(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is MarkdownTextNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is MultiSelectDropdownNode -> copy(
        selectedKeys = selectedKeys.toSet(),
        options = options.toMap(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is RangeSliderNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is TreeViewNode -> copy(
        items = items.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )
    is FilePickerNode -> copy(
        paths = paths.toList(),
        allowedExtensions = allowedExtensions.toList(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is ColorPickerNode -> copy(
        presets = presets.toList(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is BreadcrumbsNode -> copy(
        items = items.toList(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is PaginationNode -> copy(
        pageSizeOptions = pageSizeOptions.toList(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is StepperNode -> copy(
        steps = steps.toList(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is MenuNode -> copy(
        items = items.toList(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is FloatingToolbarNode -> copy(
        items = items.toList(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is FabNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is FabMenuNode -> copy(
        items = items.toList(),
        modifier = modifier.defensivelyCopyCollections()
    )
    is SideSheetNode -> copy(
        children = children.map { it.defensivelyCopyCollections() },
        modifier = modifier.defensivelyCopyCollections()
    )
    is DatePickerNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is TimePickerNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is ImageCompareNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is MediaPlayerNode -> copy(modifier = modifier.defensivelyCopyCollections())
    is ErrorBoundaryNode -> copy(modifier = modifier.defensivelyCopyCollections())
}
