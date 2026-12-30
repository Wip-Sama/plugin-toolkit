package org.wip.plugintoolkit.features.plugin.sdui

import org.wip.plugintoolkit.api.sdui.AccordionNode
import org.wip.plugintoolkit.api.sdui.AlertBannerNode
import org.wip.plugintoolkit.api.sdui.AssetReference
import org.wip.plugintoolkit.api.sdui.BadgeNode
import org.wip.plugintoolkit.api.sdui.BoardLayer
import org.wip.plugintoolkit.api.sdui.BoardNode
import org.wip.plugintoolkit.api.sdui.BoxNode
import org.wip.plugintoolkit.api.sdui.BreadcrumbsNode
import org.wip.plugintoolkit.api.sdui.ButtonGroupNode
import org.wip.plugintoolkit.api.sdui.ButtonNode
import org.wip.plugintoolkit.api.sdui.CardNode
import org.wip.plugintoolkit.api.sdui.CodeBlockNode
import org.wip.plugintoolkit.api.sdui.ColorPickerNode
import org.wip.plugintoolkit.api.sdui.ColumnNode
import org.wip.plugintoolkit.api.sdui.DatePickerNode
import org.wip.plugintoolkit.api.sdui.DialogNode
import org.wip.plugintoolkit.api.sdui.EmptyStateNode
import org.wip.plugintoolkit.api.sdui.ErrorBoundaryNode
import org.wip.plugintoolkit.api.sdui.FabMenuNode
import org.wip.plugintoolkit.api.sdui.FabNode
import org.wip.plugintoolkit.api.sdui.FilePickerNode
import org.wip.plugintoolkit.api.sdui.FloatingPanelNode
import org.wip.plugintoolkit.api.sdui.FloatingToolbarNode
import org.wip.plugintoolkit.api.sdui.FlowRowNode
import org.wip.plugintoolkit.api.sdui.GridNode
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
import org.wip.plugintoolkit.api.sdui.SideSheetNode
import org.wip.plugintoolkit.api.sdui.SidebarNode
import org.wip.plugintoolkit.api.sdui.SliderNode
import org.wip.plugintoolkit.api.sdui.SplitButtonNode
import org.wip.plugintoolkit.api.sdui.SplitPaneNode
import org.wip.plugintoolkit.api.sdui.StepperNode
import org.wip.plugintoolkit.api.sdui.TableNode
import org.wip.plugintoolkit.api.sdui.TabsNode
import org.wip.plugintoolkit.api.sdui.TextInputNode
import org.wip.plugintoolkit.api.sdui.TextNode
import org.wip.plugintoolkit.api.sdui.TimePickerNode
import org.wip.plugintoolkit.api.sdui.TreeNodeItem
import org.wip.plugintoolkit.api.sdui.TreeViewNode
import org.wip.plugintoolkit.api.sdui.UiNode
import org.wip.plugintoolkit.api.sdui.UiNodeTree

/**
 * Pure non-composable AST sanitizer that runs on background dispatchers before an immutable
 * UiNodeTree snapshot is emitted to the Compose Recomposer.
 *
 * Guarantees crash-resilience by enforcing nesting limits, detecting ID collisions that
 * would crash Compose's key(node.id) runtime with an IllegalArgumentException, capping
 * collection/text sizes against resource DoS, validating asset URI schemes, and enforcing
 * layout/component invariant ranges.
 */
object UiAstSanitizer {
    const val DEFAULT_MAX_DEPTH = 32
    const val DEFAULT_MAX_NODES = 4000
    const val DEFAULT_MAX_TREE_DEPTH = 32
    const val DEFAULT_MAX_TREE_ITEMS = 4000
    const val DEFAULT_MAX_TABLE_COLUMNS = 100
    const val DEFAULT_MAX_TABLE_ROWS = 10_000
    const val DEFAULT_MAX_TABLE_CELLS = 100_000
    const val DEFAULT_MAX_BOARD_LAYERS = 2_000
    const val DEFAULT_MAX_BOARD_PATH_POINTS = 10_000
    const val DEFAULT_MAX_BOARD_TOTAL_PATH_POINTS = 100_000
    const val DEFAULT_MAX_TEXT_LENGTH = 100_000
    const val DEFAULT_MAX_COLLECTION_ITEMS = 4_000
    const val DEFAULT_MAX_URI_LENGTH = 8_192
    const val DEFAULT_MAX_DATA_URI_LENGTH = 5 * 1024 * 1024

    private val WINDOWS_ABSOLUTE_PATH_REGEX = Regex("^[a-zA-Z]:[\\\\/].+")
    private val URI_SCHEME_REGEX = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):(.*)$", RegexOption.DOT_MATCHES_ALL)
    private val ISO_DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")

    fun sanitize(
        tree: UiNodeTree,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
        maxNodes: Int = DEFAULT_MAX_NODES
    ): UiNodeTree {
        val seenIds = mutableSetOf<String>()
        var nodeCount = 0
        var errorIdCounter = 0

        fun uniqueErrorId(base: String): String {
            var candidate = base
            while (!seenIds.add(candidate)) {
                errorIdCounter++
                candidate = "${base}_$errorIdCounter"
            }
            return candidate
        }

        fun sanitizeNode(node: UiNode, depth: Int): UiNode {
            if (depth > maxDepth) {
                return ErrorBoundaryNode(
                    id = uniqueErrorId("${node.id}_depth_exceeded"),
                    errorMessage = "Maximum UI nesting depth of $maxDepth exceeded",
                    failedNodeType = node::class.simpleName
                )
            }

            if (nodeCount >= maxNodes) {
                return ErrorBoundaryNode(
                    id = uniqueErrorId("${node.id}_node_count_exceeded"),
                    errorMessage = "Maximum UI node count of $maxNodes exceeded",
                    failedNodeType = node::class.simpleName
                )
            }

            nodeCount++

            // Check for blank node IDs
            if (node.id.isBlank()) {
                return ErrorBoundaryNode(
                    id = uniqueErrorId("blank_id_$nodeCount"),
                    errorMessage = "Node ID must not be blank",
                    failedNodeType = node::class.simpleName
                )
            }

            // Check for duplicate node.id collisions
            if (node.id in seenIds) {
                return ErrorBoundaryNode(
                    id = uniqueErrorId("${node.id}_collision_$nodeCount"),
                    errorMessage = "Duplicate node ID collision detected: '${node.id}'",
                    failedNodeType = node::class.simpleName
                )
            }
            seenIds.add(node.id)

            // Validate modifier properties
            val weight = node.modifier.weight
            if (weight != null && (weight <= 0f || weight.isNaN() || weight.isInfinite())) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "Invalid layout weight: $weight (must be > 0.0 and finite)",
                    failedNodeType = node::class.simpleName
                )
            }

            val fillMaxWidth = node.modifier.fillMaxWidth
            if (fillMaxWidth != null && (fillMaxWidth < 0f || fillMaxWidth > 1f || fillMaxWidth.isNaN())) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "Invalid fillMaxWidth: $fillMaxWidth (must be in 0.0..1.0)",
                    failedNodeType = node::class.simpleName
                )
            }

            val fillMaxHeight = node.modifier.fillMaxHeight
            if (fillMaxHeight != null && (fillMaxHeight < 0f || fillMaxHeight > 1f || fillMaxHeight.isNaN())) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "Invalid fillMaxHeight: $fillMaxHeight (must be in 0.0..1.0)",
                    failedNodeType = node::class.simpleName
                )
            }

            val aspectRatio = node.modifier.aspectRatio
            if (aspectRatio != null && (aspectRatio <= 0f || aspectRatio.isNaN() || aspectRatio.isInfinite())) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "Invalid aspectRatio: $aspectRatio (must be > 0.0 and finite)",
                    failedNodeType = node::class.simpleName
                )
            }

            val widthDp = node.modifier.widthDp
            val heightDp = node.modifier.heightDp
            val minWidthDp = node.modifier.minWidthDp
            val maxWidthDp = node.modifier.maxWidthDp
            val minHeightDp = node.modifier.minHeightDp
            val maxHeightDp = node.modifier.maxHeightDp
            if (widthDp != null && widthDp < 0) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "Invalid widthDp: $widthDp (must be >= 0)",
                    failedNodeType = node::class.simpleName
                )
            }
            if (heightDp != null && heightDp < 0) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "Invalid heightDp: $heightDp (must be >= 0)",
                    failedNodeType = node::class.simpleName
                )
            }
            if ((minWidthDp != null && minWidthDp < 0) ||
                (maxWidthDp != null && maxWidthDp < 0) ||
                (minWidthDp != null && maxWidthDp != null && minWidthDp > maxWidthDp)
            ) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "Invalid width bounds: minWidthDp=$minWidthDp, maxWidthDp=$maxWidthDp",
                    failedNodeType = node::class.simpleName
                )
            }
            if ((minHeightDp != null && minHeightDp < 0) ||
                (maxHeightDp != null && maxHeightDp < 0) ||
                (minHeightDp != null && maxHeightDp != null && minHeightDp > maxHeightDp)
            ) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "Invalid height bounds: minHeightDp=$minHeightDp, maxHeightDp=$maxHeightDp",
                    failedNodeType = node::class.simpleName
                )
            }

            for (shortcut in node.modifier.shortcuts) {
                if (shortcut.key.isBlank() || shortcut.action.isBlank()) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid UiShortcut on '${node.id}': key and action must not be blank",
                        failedNodeType = node::class.simpleName
                    )
                }
            }

            node.modifier.dropTarget?.let { dropTarget ->
                if (dropTarget.action.isBlank()) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid UiDropTarget on '${node.id}': action must not be blank",
                        failedNodeType = node::class.simpleName
                    )
                }
                if (!dropTarget.acceptFiles && !dropTarget.acceptDirectories) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid UiDropTarget on '${node.id}': must accept files or directories",
                        failedNodeType = node::class.simpleName
                    )
                }
                val maxFiles = dropTarget.maxFiles
                if (maxFiles != null && maxFiles <= 0) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid UiDropTarget on '${node.id}': maxFiles=$maxFiles must be > 0",
                        failedNodeType = node::class.simpleName
                    )
                }
            }

            for (menuItem in node.modifier.contextMenu) {
                if (menuItem.key.isBlank() || menuItem.label.isBlank()) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid contextMenu item on '${node.id}': key and label must not be blank",
                        failedNodeType = node::class.simpleName
                    )
                }
                if (menuItem.label.length > DEFAULT_MAX_TEXT_LENGTH) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "contextMenu item on '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                        failedNodeType = node::class.simpleName
                    )
                }
            }

            if ((node.modifier.tooltip?.length ?: 0) > DEFAULT_MAX_TEXT_LENGTH) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "Tooltip on '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                    failedNodeType = node::class.simpleName
                )
            }

            // Validate component-specific invariants
            if (node is TextNode) {
                val maxLines = node.maxLines
                if (maxLines != null && maxLines <= 0) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid TextNode '${node.id}': maxLines=$maxLines must be > 0",
                        failedNodeType = "TextNode"
                    )
                }
                if (node.text.length > DEFAULT_MAX_TEXT_LENGTH) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "TextNode '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                        failedNodeType = "TextNode"
                    )
                }
            }

            if (node is TextInputNode && node.text.length > DEFAULT_MAX_TEXT_LENGTH) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "TextInputNode '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                    failedNodeType = "TextInputNode"
                )
            }

            if (node is ButtonNode && node.label.length > DEFAULT_MAX_TEXT_LENGTH) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "ButtonNode '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                    failedNodeType = "ButtonNode"
                )
            }

            if (node is BadgeNode && node.text.length > DEFAULT_MAX_TEXT_LENGTH) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "BadgeNode '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                    failedNodeType = "BadgeNode"
                )
            }

            if (node is AlertBannerNode &&
                (node.message.length > DEFAULT_MAX_TEXT_LENGTH || (node.title?.length ?: 0) > DEFAULT_MAX_TEXT_LENGTH)
            ) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "AlertBannerNode '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                    failedNodeType = "AlertBannerNode"
                )
            }

            if (node is EmptyStateNode &&
                (node.title.length > DEFAULT_MAX_TEXT_LENGTH || (node.description?.length ?: 0) > DEFAULT_MAX_TEXT_LENGTH)
            ) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "EmptyStateNode '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                    failedNodeType = "EmptyStateNode"
                )
            }

            if (node is ImageNode) {
                val assetError = validateAssetReference(node.asset)
                if (assetError != null) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid ImageNode '${node.id}' asset: $assetError",
                        failedNodeType = "ImageNode"
                    )
                }
            }

            if (node is RadioGroupNode) {
                val seenOptionKeys = mutableSetOf<String>()
                for (option in node.options) {
                    if (option.key.isBlank() || option.label.isBlank() || !seenOptionKeys.add(option.key)) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid RadioGroupNode '${node.id}': option keys/labels must be non-blank and unique",
                            failedNodeType = "RadioGroupNode"
                        )
                    }
                }
            }

            if (node is NumberInputNode) {
                val invalidFloat = node.value.isNaN() || node.value.isInfinite() ||
                    node.step.isNaN() || node.step.isInfinite() || node.step <= 0.0 ||
                    (node.min != null && (node.min!!.isNaN() || node.min!!.isInfinite())) ||
                    (node.max != null && (node.max!!.isNaN() || node.max!!.isInfinite())) ||
                    (node.min != null && node.max != null && node.min!! > node.max!!)
                if (invalidFloat) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Malformed number input range on '${node.id}': min=${node.min}, max=${node.max}, step=${node.step}, value=${node.value}",
                        failedNodeType = "NumberInputNode"
                    )
                }
            }

            if (node is CodeBlockNode) {
                val maxHeight = node.maxHeightDp
                if (maxHeight != null && maxHeight <= 0) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid CodeBlockNode '${node.id}': maxHeightDp=$maxHeight must be > 0",
                        failedNodeType = "CodeBlockNode"
                    )
                }
                if (node.code.length > DEFAULT_MAX_TEXT_LENGTH) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "CodeBlockNode '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                        failedNodeType = "CodeBlockNode"
                    )
                }
            }

            if (node is SliderNode) {
                if (node.min.isNaN() || node.min.isInfinite() ||
                    node.max.isNaN() || node.max.isInfinite() ||
                    node.value.isNaN() || node.value.isInfinite() ||
                    node.min >= node.max
                ) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Malformed slider range: min=${node.min}, max=${node.max}, value=${node.value}",
                        failedNodeType = "SliderNode"
                    )
                }
            }

            if (node is ProgressBarNode) {
                val safeP = sanitizeUnitFraction(node.progress)
                val safeSp = sanitizeUnitFraction(node.secondaryProgress)
                if (safeP != node.progress || safeSp != node.secondaryProgress) {
                    return node.copy(progress = safeP, secondaryProgress = safeSp)
                }
            }

            if (node is LoadingIndicatorNode) {
                val safeP = sanitizeUnitFraction(node.progress)
                if (safeP != node.progress) {
                    return node.copy(progress = safeP)
                }
            }

            if (node is ButtonGroupNode) {
                if (node.items.any { it.key.isBlank() || it.label.isBlank() }) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid ButtonGroupNode '${node.id}': item keys and labels must not be blank",
                        failedNodeType = "ButtonGroupNode"
                    )
                }
            }

            if (node is SplitButtonNode) {
                if (node.primaryAction.isBlank() || node.menuItems.any { it.key.isBlank() || it.label.isBlank() }) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid SplitButtonNode '${node.id}': primaryAction and menu item keys/labels must not be blank",
                        failedNodeType = "SplitButtonNode"
                    )
                }
            }

            if (node is TableNode) {
                val maxHeight = node.maxHeightDp
                if (maxHeight != null && maxHeight <= 0) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid TableNode '${node.id}': maxHeightDp=$maxHeight must be > 0",
                        failedNodeType = "TableNode"
                    )
                }
                if (node.columns.size > DEFAULT_MAX_TABLE_COLUMNS) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "TableNode '${node.id}' exceeds maximum column count of $DEFAULT_MAX_TABLE_COLUMNS",
                        failedNodeType = "TableNode"
                    )
                }
                if (node.rows.size > DEFAULT_MAX_TABLE_ROWS) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "TableNode '${node.id}' exceeds maximum row count of $DEFAULT_MAX_TABLE_ROWS",
                        failedNodeType = "TableNode"
                    )
                }
                val seenColumnKeys = mutableSetOf<String>()
                for (column in node.columns) {
                    val invalidWidth = column.weight.isNaN() || column.weight.isInfinite() || column.weight <= 0f ||
                        (column.widthDp != null && column.widthDp!! <= 0)
                    if (column.key.isBlank() || column.title.isBlank() || !seenColumnKeys.add(column.key) || invalidWidth) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid TableNode column '${column.key}' in '${node.id}': keys/titles must be non-blank/unique and dimensions positive",
                            failedNodeType = "TableNode"
                        )
                    }
                    if (column.title.length > DEFAULT_MAX_TEXT_LENGTH) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "TableNode '${node.id}' column title exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                            failedNodeType = "TableNode"
                        )
                    }
                }
                val seenRowKeys = mutableSetOf<String>()
                var totalCells = 0
                for (row in node.rows) {
                    if (row.key.isBlank() || !seenRowKeys.add(row.key)) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid TableNode row '${row.key}' in '${node.id}': row keys must be non-blank and unique",
                            failedNodeType = "TableNode"
                        )
                    }
                    totalCells += row.cells.size
                    if (totalCells > DEFAULT_MAX_TABLE_CELLS) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "TableNode '${node.id}' exceeds maximum cell count of $DEFAULT_MAX_TABLE_CELLS",
                            failedNodeType = "TableNode"
                        )
                    }
                    for (cellValue in row.cells.values) {
                        if (cellValue.length > DEFAULT_MAX_TEXT_LENGTH) {
                            return ErrorBoundaryNode(
                                id = node.id,
                                errorMessage = "TableNode '${node.id}' cell exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                                failedNodeType = "TableNode"
                            )
                        }
                    }
                }
            }

            if (node is KeyValueListNode) {
                if (node.entries.size > DEFAULT_MAX_COLLECTION_ITEMS) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "KeyValueListNode '${node.id}' exceeds maximum entry count of $DEFAULT_MAX_COLLECTION_ITEMS",
                        failedNodeType = "KeyValueListNode"
                    )
                }
                val seenEntryKeys = mutableSetOf<String>()
                for (entry in node.entries) {
                    if (entry.key.isBlank() || entry.label.isBlank() || !seenEntryKeys.add(entry.key)) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid KeyValueListNode entry '${entry.key}' in '${node.id}': keys and labels must be non-blank and unique",
                            failedNodeType = "KeyValueListNode"
                        )
                    }
                    if (entry.label.length > DEFAULT_MAX_TEXT_LENGTH || entry.value.length > DEFAULT_MAX_TEXT_LENGTH) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "KeyValueListNode '${node.id}' entry exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                            failedNodeType = "KeyValueListNode"
                        )
                    }
                }
            }

            if (node is MarkdownTextNode) {
                val maxLines = node.maxLines
                if (maxLines != null && maxLines <= 0) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid MarkdownTextNode '${node.id}': maxLines=$maxLines must be > 0",
                        failedNodeType = "MarkdownTextNode"
                    )
                }
                if (node.markdown.length > DEFAULT_MAX_TEXT_LENGTH) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "MarkdownTextNode '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                        failedNodeType = "MarkdownTextNode"
                    )
                }
            }

            if (node is MultiSelectDropdownNode) {
                if (node.options.keys.any { it.isBlank() }) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid MultiSelectDropdownNode '${node.id}': option keys must not be blank",
                        failedNodeType = "MultiSelectDropdownNode"
                    )
                }
            }

            if (node is RangeSliderNode) {
                val invalidRange = node.min.isNaN() || node.min.isInfinite() ||
                    node.max.isNaN() || node.max.isInfinite() ||
                    node.startValue.isNaN() || node.startValue.isInfinite() ||
                    node.endValue.isNaN() || node.endValue.isInfinite() ||
                    node.min >= node.max ||
                    node.startValue > node.endValue ||
                    node.steps < 0
                if (invalidRange) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Malformed range slider on '${node.id}': min=${node.min}, max=${node.max}, start=${node.startValue}, end=${node.endValue}",
                        failedNodeType = "RangeSliderNode"
                    )
                }
            }

            if (node is TreeViewNode) {
                val maxHeight = node.maxHeightDp
                if (maxHeight != null && maxHeight <= 0) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid TreeViewNode '${node.id}': maxHeightDp=$maxHeight must be > 0",
                        failedNodeType = "TreeViewNode"
                    )
                }
                val treeValidationError = validateTreeItems(
                    rootItems = node.items,
                    nodeId = node.id,
                    maxTreeDepth = minOf(maxDepth, DEFAULT_MAX_TREE_DEPTH),
                    maxTreeItems = DEFAULT_MAX_TREE_ITEMS
                )
                if (treeValidationError != null) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = treeValidationError,
                        failedNodeType = "TreeViewNode"
                    )
                }
            }

            if (node is ColorPickerNode && node.colorHex.isBlank()) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "Invalid ColorPickerNode '${node.id}': colorHex must not be blank",
                    failedNodeType = "ColorPickerNode"
                )
            }

            if (node is BreadcrumbsNode) {
                val seenCrumbKeys = mutableSetOf<String>()
                for (item in node.items) {
                    if (item.key.isBlank() || item.label.isBlank() || !seenCrumbKeys.add(item.key)) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid BreadcrumbsNode item '${item.key}' in '${node.id}': keys and labels must be non-blank and unique",
                            failedNodeType = "BreadcrumbsNode"
                        )
                    }
                }
            }

            if (node is PaginationNode) {
                val safeTotal = node.totalPages.coerceAtLeast(1)
                val safePage = node.currentPage.coerceIn(1, safeTotal)
                val pageSize = node.pageSize
                if (pageSize != null && pageSize <= 0) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid PaginationNode '${node.id}': pageSize=$pageSize must be > 0",
                        failedNodeType = "PaginationNode"
                    )
                }
                if (safeTotal != node.totalPages || safePage != node.currentPage) {
                    return node.copy(currentPage = safePage, totalPages = safeTotal)
                }
            }

            if (node is StepperNode) {
                val seenStepKeys = mutableSetOf<String>()
                for (step in node.steps) {
                    if (step.key.isBlank() || step.label.isBlank() || !seenStepKeys.add(step.key)) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid StepperNode step '${step.key}' in '${node.id}': keys and labels must be non-blank and unique",
                            failedNodeType = "StepperNode"
                        )
                    }
                }
            }

            if (node is MenuNode) {
                for (item in node.items) {
                    if (item.key.isBlank() || item.label.isBlank()) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid MenuNode item '${item.key}' in '${node.id}': key and label must not be blank",
                            failedNodeType = "MenuNode"
                        )
                    }
                }
            }

            if (node is FloatingToolbarNode) {
                for (item in node.items) {
                    if (item.key.isBlank() || item.label.isBlank()) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid FloatingToolbarNode item '${item.key}' in '${node.id}': key and label must not be blank",
                            failedNodeType = "FloatingToolbarNode"
                        )
                    }
                }
                val primary = node.primaryAction
                if (primary != null && (primary.key.isBlank() || primary.label.isBlank())) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid FloatingToolbarNode primaryAction in '${node.id}': key and label must not be blank",
                        failedNodeType = "FloatingToolbarNode"
                    )
                }
            }

            if (node is FabNode && (node.iconName.isBlank() || node.action.isBlank())) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "Invalid FabNode '${node.id}': iconName and action must not be blank",
                    failedNodeType = "FabNode"
                )
            }

            if (node is FabMenuNode) {
                if (node.iconName.isBlank()) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid FabMenuNode '${node.id}': iconName must not be blank",
                        failedNodeType = "FabMenuNode"
                    )
                }
                for (item in node.items) {
                    if (item.key.isBlank() || item.label.isBlank()) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid FabMenuNode item '${item.key}' in '${node.id}': key and label must not be blank",
                            failedNodeType = "FabMenuNode"
                        )
                    }
                }
            }

            if (node is SideSheetNode) {
                if (node.title.isBlank()) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "Invalid SideSheetNode '${node.id}': title must not be blank",
                        failedNodeType = "SideSheetNode"
                    )
                }
                if (node.title.length > DEFAULT_MAX_TEXT_LENGTH) {
                    return ErrorBoundaryNode(
                        id = node.id,
                        errorMessage = "SideSheetNode '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                        failedNodeType = "SideSheetNode"
                    )
                }
            }

            if (node is CardNode && (node.title?.length ?: 0) > DEFAULT_MAX_TEXT_LENGTH) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "CardNode '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                    failedNodeType = "CardNode"
                )
            }

            if (node is DialogNode && node.title.length > DEFAULT_MAX_TEXT_LENGTH) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "DialogNode '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                    failedNodeType = "DialogNode"
                )
            }

            if (node is FloatingPanelNode && (node.title?.length ?: 0) > DEFAULT_MAX_TEXT_LENGTH) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "FloatingPanelNode '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                    failedNodeType = "FloatingPanelNode"
                )
            }

            if (node is AccordionNode &&
                (node.title.length > DEFAULT_MAX_TEXT_LENGTH || (node.subtitle?.length ?: 0) > DEFAULT_MAX_TEXT_LENGTH)
            ) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "AccordionNode '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                    failedNodeType = "AccordionNode"
                )
            }

            if (node is ListItemNode &&
                (node.title.length > DEFAULT_MAX_TEXT_LENGTH || (node.subtitle?.length ?: 0) > DEFAULT_MAX_TEXT_LENGTH)
            ) {
                return ErrorBoundaryNode(
                    id = node.id,
                    errorMessage = "ListItemNode '${node.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                    failedNodeType = "ListItemNode"
                )
            }

            if (node is FilePickerNode && node.defaultFileName.isBlank()) {
                return node.copy(defaultFileName = "export")
            }

            // Recursively sanitize children for container nodes
            return when (node) {
                is ColumnNode -> node.copy(children = node.children.map { sanitizeNode(it, depth + 1) })
                is RowNode -> node.copy(children = node.children.map { sanitizeNode(it, depth + 1) })
                is ScrollableRowNode -> node.copy(children = node.children.map { sanitizeNode(it, depth + 1) })
                is FlowRowNode -> node.copy(
                    maxItemsInEachRow = node.maxItemsInEachRow?.coerceAtLeast(1),
                    children = node.children.map { sanitizeNode(it, depth + 1) }
                )
                is BoxNode -> node.copy(children = node.children.map { sanitizeNode(it, depth + 1) })
                is CardNode -> node.copy(children = node.children.map { sanitizeNode(it, depth + 1) })
                is ScrollableColumnNode -> node.copy(
                    scrollToIndex = node.scrollToIndex?.coerceAtLeast(0),
                    children = node.children.map { sanitizeNode(it, depth + 1) }
                )
                is GridNode -> {
                    val safeColumns = node.columns?.coerceIn(1, 12)
                    val safeMinWidth = if (node.minItemWidthDp.isNaN() || node.minItemWidthDp.isInfinite()) {
                        156f
                    } else {
                        node.minItemWidthDp.coerceIn(72f, 600f)
                    }
                    node.copy(
                        columns = safeColumns,
                        minItemWidthDp = safeMinWidth,
                        scrollToIndex = node.scrollToIndex?.coerceAtLeast(0),
                        children = node.children.map { sanitizeNode(it, depth + 1) }
                    )
                }
                is BreadcrumbsNode -> node.copy(maxVisibleItems = node.maxVisibleItems.coerceAtLeast(2))
                is TabsNode -> node.copy(content = sanitizeNode(node.content, depth + 1))
                is ListItemNode -> {
                    val assetError = node.leadingAsset?.let { validateAssetReference(it) }
                    if (assetError != null) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid ListItemNode '${node.id}' leadingAsset: $assetError",
                            failedNodeType = "ListItemNode"
                        )
                    }
                    node.copy(trailingContent = node.trailingContent.map { sanitizeNode(it, depth + 1) })
                }
                is DialogNode -> node.copy(children = node.children.map { sanitizeNode(it, depth + 1) })
                is SideSheetNode -> node.copy(children = node.children.map { sanitizeNode(it, depth + 1) })
                is DatePickerNode -> node.copy(
                    selectedDateIso = sanitizeIsoDateOrNull(node.selectedDateIso),
                    minDateIso = sanitizeIsoDateOrNull(node.minDateIso),
                    maxDateIso = sanitizeIsoDateOrNull(node.maxDateIso)
                )
                is TimePickerNode -> node.copy(
                    hour = node.hour.coerceIn(0, 23),
                    minute = node.minute.coerceIn(0, 59)
                )
                is ImageCompareNode -> {
                    val beforeError = validateAssetReference(node.beforeAsset)
                    if (beforeError != null) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid ImageCompareNode '${node.id}' beforeAsset: $beforeError",
                            failedNodeType = "ImageCompareNode"
                        )
                    }
                    val afterError = validateAssetReference(node.afterAsset)
                    if (afterError != null) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid ImageCompareNode '${node.id}' afterAsset: $afterError",
                            failedNodeType = "ImageCompareNode"
                        )
                    }
                    val safeSplit = if (node.splitPosition.isNaN() || node.splitPosition.isInfinite()) {
                        0.5f
                    } else {
                        node.splitPosition.coerceIn(0f, 1f)
                    }
                    node.copy(splitPosition = safeSplit)
                }
                is MediaPlayerNode -> {
                    val assetError = validateAssetReference(node.asset)
                    if (assetError != null) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid MediaPlayerNode '${node.id}' asset: $assetError",
                            failedNodeType = "MediaPlayerNode"
                        )
                    }
                    node
                }
                is SplitPaneNode -> {
                    val safeFraction = if (node.splitFraction.isNaN() || node.splitFraction.isInfinite()) {
                        0.35f
                    } else {
                        node.splitFraction.coerceIn(0.05f, 0.95f)
                    }
                    node.copy(
                        first = sanitizeNode(node.first, depth + 1),
                        second = sanitizeNode(node.second, depth + 1),
                        splitFraction = safeFraction
                    )
                }
                is ScaffoldNode -> node.copy(
                    content = sanitizeNode(node.content, depth + 1),
                    leftSidebar = node.leftSidebar?.let { sanitizeNode(it, depth + 1) },
                    rightSidebar = node.rightSidebar?.let { sanitizeNode(it, depth + 1) },
                    topBar = node.topBar?.let { sanitizeNode(it, depth + 1) },
                    bottomBar = node.bottomBar?.let { sanitizeNode(it, depth + 1) },
                    floatingPanels = node.floatingPanels.mapNotNull {
                        sanitizeNode(it, depth + 1) as? FloatingPanelNode
                    }
                )
                is FloatingPanelNode -> node.copy(children = node.children.map { sanitizeNode(it, depth + 1) })
                is SidebarNode -> {
                    val sequelWidth = node.sequelWidthDp
                    if (sequelWidth != null && sequelWidth <= 0) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid SidebarNode '${node.id}': sequelWidthDp=$sequelWidth must be > 0",
                            failedNodeType = "SidebarNode"
                        )
                    }
                    node.copy(
                        children = node.children.map { sanitizeNode(it, depth + 1) },
                        sequelChildren = node.sequelChildren?.map { sanitizeNode(it, depth + 1) }
                    )
                }
                is AccordionNode -> node.copy(children = node.children.map { sanitizeNode(it, depth + 1) })
                is BoardNode -> {
                    val bgError = node.backgroundAsset?.let { validateAssetReference(it) }
                    if (bgError != null) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "Invalid BoardNode '${node.id}' backgroundAsset: $bgError",
                            failedNodeType = "BoardNode"
                        )
                    }
                    if (node.layers.size > DEFAULT_MAX_BOARD_LAYERS) {
                        return ErrorBoundaryNode(
                            id = node.id,
                            errorMessage = "BoardNode '${node.id}' exceeds maximum layer count of $DEFAULT_MAX_BOARD_LAYERS",
                            failedNodeType = "BoardNode"
                        )
                    }
                    val seenLayerIds = mutableSetOf<String>()
                    val sanitizedLayers = mutableListOf<BoardLayer>()
                    var totalPathPoints = 0
                    for (layer in node.layers) {
                        if (layer.id.isBlank() || !seenLayerIds.add(layer.id)) {
                            return ErrorBoundaryNode(
                                id = node.id,
                                errorMessage = "Invalid or duplicate BoardLayer ID '${layer.id}' in BoardNode '${node.id}'",
                                failedNodeType = "BoardNode"
                            )
                        }
                        val sanitizedLayer = when (layer) {
                            is BoardLayer.PathLayer -> {
                                val pointCount = layer.path.points.size
                                if (pointCount > DEFAULT_MAX_BOARD_PATH_POINTS) {
                                    return ErrorBoundaryNode(
                                        id = node.id,
                                        errorMessage = "BoardNode '${node.id}' path layer '${layer.id}' exceeds maximum point count of $DEFAULT_MAX_BOARD_PATH_POINTS",
                                        failedNodeType = "BoardNode"
                                    )
                                }
                                totalPathPoints += pointCount
                                if (totalPathPoints > DEFAULT_MAX_BOARD_TOTAL_PATH_POINTS) {
                                    return ErrorBoundaryNode(
                                        id = node.id,
                                        errorMessage = "BoardNode '${node.id}' exceeds maximum total path point count of $DEFAULT_MAX_BOARD_TOTAL_PATH_POINTS",
                                        failedNodeType = "BoardNode"
                                    )
                                }
                                layer.copy(
                                    path = layer.path.copy(
                                        points = layer.path.points.map { it.coercedInBounds() }
                                    )
                                )
                            }
                            is BoardLayer.TextLayer -> {
                                if (layer.text.length > DEFAULT_MAX_TEXT_LENGTH) {
                                    return ErrorBoundaryNode(
                                        id = node.id,
                                        errorMessage = "BoardNode '${node.id}' text layer '${layer.id}' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH",
                                        failedNodeType = "BoardNode"
                                    )
                                }
                                layer.copy(
                                    position = layer.position.coercedInBounds(),
                                    size = layer.size?.coercedInBounds()
                                )
                            }
                            is BoardLayer.ImageLayer -> {
                                val layerAssetError = validateAssetReference(layer.asset)
                                if (layerAssetError != null) {
                                    return ErrorBoundaryNode(
                                        id = node.id,
                                        errorMessage = "Invalid BoardNode '${node.id}' image layer '${layer.id}' asset: $layerAssetError",
                                        failedNodeType = "BoardNode"
                                    )
                                }
                                layer.copy(
                                    position = layer.position.coercedInBounds(),
                                    size = layer.size.coercedInBounds(),
                                    opacity = sanitizeUnitFraction(layer.opacity) ?: 1f
                                )
                            }
                            is BoardLayer.ShapeLayer -> layer.copy(
                                position = layer.position.coercedInBounds(),
                                size = layer.size.coercedInBounds()
                            )
                            is BoardLayer.ComponentLayer -> layer.copy(
                                position = layer.position.coercedInBounds(),
                                size = layer.size?.coercedInBounds(),
                                content = sanitizeNode(layer.content, depth + 1)
                            )
                        }
                        sanitizedLayers.add(sanitizedLayer)
                    }
                    val vp = node.viewportConfig
                    val safeMinScale = if (vp.minScale.isNaN() || vp.minScale.isInfinite()) 0.25f else vp.minScale.coerceIn(0.25f, 4.0f)
                    val safeMaxScale = if (vp.maxScale.isNaN() || vp.maxScale.isInfinite()) 4.0f else vp.maxScale.coerceIn(safeMinScale, 4.0f)
                    val safeInitialScale = if (vp.initialScale.isNaN() || vp.initialScale.isInfinite()) 1.0f else vp.initialScale.coerceIn(safeMinScale, safeMaxScale)
                    val safeGridStep = if (vp.gridStep.isNaN() || vp.gridStep.isInfinite()) 0.025f else vp.gridStep.coerceIn(0.01f, 0.25f)
                    val safeAspectRatio = vp.artboardAspectRatio?.takeIf { !it.isNaN() && !it.isInfinite() && it > 0f }
                    node.copy(
                        layers = sanitizedLayers,
                        viewportConfig = vp.copy(
                            minScale = safeMinScale,
                            maxScale = safeMaxScale,
                            initialScale = safeInitialScale,
                            gridStep = safeGridStep,
                            artboardAspectRatio = safeAspectRatio
                        )
                    )
                }
                else -> node
            }
        }

        val sanitizedRoot = sanitizeNode(tree.root, depth = 1)
        return tree.copy(root = sanitizedRoot)
    }

    /**
     * Iteratively validates [TreeNodeItem] hierarchies with explicit depth and total item caps
     * so deeply nested trees cannot trigger a [StackOverflowError] or memory exhaustion.
     */
    private fun validateTreeItems(
        rootItems: List<TreeNodeItem>,
        nodeId: String,
        maxTreeDepth: Int,
        maxTreeItems: Int
    ): String? {
        val seenKeys = mutableSetOf<String>()
        var itemCount = 0
        val stack = ArrayDeque<Pair<TreeNodeItem, Int>>()
        for (i in rootItems.indices.reversed()) {
            stack.addLast(rootItems[i] to 1)
        }
        while (stack.isNotEmpty()) {
            val (item, depth) = stack.removeLast()
            if (depth > maxTreeDepth) {
                return "TreeViewNode '$nodeId' exceeds maximum nesting depth of $maxTreeDepth"
            }
            itemCount++
            if (itemCount > maxTreeItems) {
                return "TreeViewNode '$nodeId' exceeds maximum item count of $maxTreeItems"
            }
            if (item.key.isBlank() || item.label.isBlank() || !seenKeys.add(item.key)) {
                return "Invalid or duplicate TreeNodeItem key '${item.key}' in TreeViewNode '$nodeId'"
            }
            if (item.label.length > DEFAULT_MAX_TEXT_LENGTH) {
                return "TreeNodeItem '${item.key}' in TreeViewNode '$nodeId' exceeds maximum text length of $DEFAULT_MAX_TEXT_LENGTH"
            }
            val children = item.children
            for (i in children.indices.reversed()) {
                stack.addLast(children[i] to (depth + 1))
            }
        }
        return null
    }

    /**
     * Validates an [AssetReference] for safe URI schemes, absence of control characters,
     * and bounded lengths. Allows `https`, `http`, local `file:///` / `file://localhost/` / `file:/`,
     * bounded `data:` URIs, and explicit local absolute filesystem paths (gated downstream by `HostFileSystem`).
     */
    internal fun validateAssetReference(asset: AssetReference): String? {
        return when (asset) {
            is AssetReference.Relative -> {
                val path = asset.path
                if (path.isBlank() || path.length > DEFAULT_MAX_URI_LENGTH || hasControlChars(path)) {
                    "Relative asset path is invalid or exceeds length limit"
                } else {
                    null
                }
            }
            is AssetReference.Cached -> {
                val id = asset.assetId
                if (id.isBlank() || id.length > DEFAULT_MAX_URI_LENGTH || hasControlChars(id)) {
                    "Cached asset ID is invalid or exceeds length limit"
                } else {
                    null
                }
            }
            is AssetReference.Uri -> validateAssetUriString(asset.uriString)
        }
    }

    private fun validateAssetUriString(rawUri: String): String? {
        val uri = rawUri.trim()
        if (uri.isEmpty()) return "Asset URI must not be blank"
        if (hasControlChars(uri)) return "Asset URI contains illegal control characters"

        // Local Windows absolute path (e.g. C:\path\file.png) or POSIX absolute path (not UNC //host)
        if (WINDOWS_ABSOLUTE_PATH_REGEX.matches(uri) || (uri.startsWith("/") && !uri.startsWith("//"))) {
            return if (uri.length > DEFAULT_MAX_URI_LENGTH) {
                "Asset path exceeds maximum length of $DEFAULT_MAX_URI_LENGTH"
            } else {
                null
            }
        }

        val schemeMatch = URI_SCHEME_REGEX.matchEntire(uri)
            ?: return "Asset URI must use an allowed scheme (https, http, file, data) or an absolute local path"

        val scheme = schemeMatch.groupValues[1].lowercase()
        val remainder = schemeMatch.groupValues[2]

        return when (scheme) {
            "https", "http" -> {
                if (uri.length > DEFAULT_MAX_URI_LENGTH) {
                    "HTTP(S) asset URI exceeds maximum length of $DEFAULT_MAX_URI_LENGTH"
                } else if (uri.any { it.isWhitespace() }) {
                    "HTTP(S) asset URI must not contain whitespace"
                } else if (!remainder.startsWith("//")) {
                    "HTTP(S) asset URI must include '//' authority"
                } else {
                    val authority = remainder.substring(2).substringBefore('/').substringBefore('?').substringBefore('#')
                    val hostPart = authority.substringAfter('@').substringBefore(':')
                    if (hostPart.isBlank()) "HTTP(S) asset URI is missing host" else null
                }
            }
            "file" -> {
                if (uri.length > DEFAULT_MAX_URI_LENGTH) {
                    "File asset URI exceeds maximum length of $DEFAULT_MAX_URI_LENGTH"
                } else {
                    val localPath = when {
                        remainder.startsWith("///") -> remainder.substring(3)
                        remainder.startsWith("//localhost/", ignoreCase = true) ->
                            remainder.substring("//localhost/".length)
                        remainder.startsWith("/") && !remainder.startsWith("//") -> remainder.substring(1)
                        else -> null
                    }
                    val lowerLocal = localPath?.lowercase()
                    val isUncOrRemote = lowerLocal == null ||
                        lowerLocal.isEmpty() ||
                        lowerLocal.startsWith("/") ||
                        lowerLocal.startsWith("\\") ||
                        lowerLocal.startsWith("%2f") ||
                        lowerLocal.startsWith("%5c") ||
                        lowerLocal.contains("\\\\") ||
                        lowerLocal.contains("%5c%5c")
                    if (isUncOrRemote) {
                        "Remote or UNC file:// asset URIs are not permitted"
                    } else {
                        null
                    }
                }
            }
            "data" -> {
                if (uri.length > DEFAULT_MAX_DATA_URI_LENGTH) {
                    "Inline data: asset URI exceeds maximum length of $DEFAULT_MAX_DATA_URI_LENGTH"
                } else if (',' !in remainder) {
                    "Malformed data: asset URI (missing comma payload separator)"
                } else {
                    null
                }
            }
            else -> "Unsupported or unsafe asset URI scheme '$scheme'"
        }
    }

    private fun hasControlChars(value: String): Boolean {
        return value.any { it.code < 0x20 || it.code == 0x7F }
    }

    private fun sanitizeUnitFraction(value: Float?): Float? {
        if (value == null) return null
        return if (value.isNaN() || value.isInfinite()) null else value.coerceIn(0f, 1f)
    }

    private fun sanitizeIsoDateOrNull(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val trimmed = value.trim()
        if (!ISO_DATE_REGEX.matches(trimmed)) return null
        val month = trimmed.substring(5, 7).toIntOrNull() ?: return null
        val day = trimmed.substring(8, 10).toIntOrNull() ?: return null
        return if (month in 1..12 && day in 1..31) trimmed else null
    }
}

/**
 * Extension function to easily sanitize a [UiNodeTree].
 */
fun UiNodeTree.sanitize(
    maxDepth: Int = UiAstSanitizer.DEFAULT_MAX_DEPTH,
    maxNodes: Int = UiAstSanitizer.DEFAULT_MAX_NODES
): UiNodeTree = UiAstSanitizer.sanitize(this, maxDepth, maxNodes)
