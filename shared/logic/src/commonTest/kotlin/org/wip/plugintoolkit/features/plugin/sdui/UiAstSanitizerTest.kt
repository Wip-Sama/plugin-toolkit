package org.wip.plugintoolkit.features.plugin.sdui

import org.wip.plugintoolkit.api.sdui.AccordionNode
import org.wip.plugintoolkit.api.sdui.ActionMenuItem
import org.wip.plugintoolkit.api.sdui.AssetReference
import org.wip.plugintoolkit.api.sdui.BoardLayer
import org.wip.plugintoolkit.api.sdui.BoardNode
import org.wip.plugintoolkit.api.sdui.BoardShapeType
import org.wip.plugintoolkit.api.sdui.BoardViewportConfig
import org.wip.plugintoolkit.api.sdui.BreadcrumbItem
import org.wip.plugintoolkit.api.sdui.BreadcrumbsNode
import org.wip.plugintoolkit.api.sdui.ButtonGroupItem
import org.wip.plugintoolkit.api.sdui.ButtonGroupNode
import org.wip.plugintoolkit.api.sdui.CodeBlockNode
import org.wip.plugintoolkit.api.sdui.ColorPickerNode
import org.wip.plugintoolkit.api.sdui.ColumnNode
import org.wip.plugintoolkit.api.sdui.ErrorBoundaryNode
import org.wip.plugintoolkit.api.sdui.FloatingAnchor
import org.wip.plugintoolkit.api.sdui.FloatingPanelNode
import org.wip.plugintoolkit.api.sdui.FlowRowNode
import org.wip.plugintoolkit.api.sdui.GridNode
import org.wip.plugintoolkit.api.sdui.ImageCompareNode
import org.wip.plugintoolkit.api.sdui.ImageNode
import org.wip.plugintoolkit.api.sdui.KeyValueEntry
import org.wip.plugintoolkit.api.sdui.KeyValueListNode
import org.wip.plugintoolkit.api.sdui.ListItemNode
import org.wip.plugintoolkit.api.sdui.LoadingIndicatorNode
import org.wip.plugintoolkit.api.sdui.MarkdownTextNode
import org.wip.plugintoolkit.api.sdui.MediaPlayerNode
import org.wip.plugintoolkit.api.sdui.MenuNode
import org.wip.plugintoolkit.api.sdui.MultiSelectDropdownNode
import org.wip.plugintoolkit.api.sdui.NormalizedPoint
import org.wip.plugintoolkit.api.sdui.NormalizedSize
import org.wip.plugintoolkit.api.sdui.NumberInputNode
import org.wip.plugintoolkit.api.sdui.PaginationNode
import org.wip.plugintoolkit.api.sdui.RadioGroupNode
import org.wip.plugintoolkit.api.sdui.RadioOptionItem
import org.wip.plugintoolkit.api.sdui.RangeSliderNode
import org.wip.plugintoolkit.api.sdui.RowNode
import org.wip.plugintoolkit.api.sdui.ScaffoldNode
import org.wip.plugintoolkit.api.sdui.ScrollableColumnNode
import org.wip.plugintoolkit.api.sdui.SemanticColor
import org.wip.plugintoolkit.api.sdui.SidebarAttachPoint
import org.wip.plugintoolkit.api.sdui.SidebarNode
import org.wip.plugintoolkit.api.sdui.SliderNode
import org.wip.plugintoolkit.api.sdui.SplitButtonNode
import org.wip.plugintoolkit.api.sdui.StepperItem
import org.wip.plugintoolkit.api.sdui.StepperNode
import org.wip.plugintoolkit.api.sdui.TableColumn
import org.wip.plugintoolkit.api.sdui.TableNode
import org.wip.plugintoolkit.api.sdui.TableRow
import org.wip.plugintoolkit.api.sdui.TextNode
import org.wip.plugintoolkit.api.sdui.TreeNodeItem
import org.wip.plugintoolkit.api.sdui.TreeViewNode
import org.wip.plugintoolkit.api.sdui.UiDropTarget
import org.wip.plugintoolkit.api.sdui.UiModifier
import org.wip.plugintoolkit.api.sdui.UiNodeTree
import org.wip.plugintoolkit.api.sdui.UiShortcut
import org.wip.plugintoolkit.api.sdui.VectorPathData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class UiAstSanitizerTest {

    @Test
    fun testValidTreePassesThrough() {
        val tree = UiNodeTree(
            root = ColumnNode(
                id = "col1",
                children = listOf(
                    TextNode(id = "text1", text = "Hello"),
                    TextNode(id = "text2", text = "World")
                )
            )
        )
        val sanitized = tree.sanitize()
        assertEquals(tree, sanitized)
    }

    @Test
    fun testDuplicateIdCollisionReplacedWithErrorBoundary() {
        val tree = UiNodeTree(
            root = ColumnNode(
                id = "root_col",
                children = listOf(
                    TextNode(id = "duplicate_id", text = "First"),
                    TextNode(id = "duplicate_id", text = "Second")
                )
            )
        )
        val sanitized = tree.sanitize()
        val root = assertIs<ColumnNode>(sanitized.root)
        assertEquals(2, root.children.size)
        assertIs<TextNode>(root.children[0])
        val errorNode = assertIs<ErrorBoundaryNode>(root.children[1])
        assertTrue(errorNode.errorMessage.contains("Duplicate node ID collision"))
    }

    @Test
    fun testMaxDepthExceededReplacedWithErrorBoundary() {
        // Build a chain of 5 nested columns with maxDepth = 3
        val level4 = TextNode(id = "leaf", text = "Leaf")
        val level3 = ColumnNode(id = "col3", children = listOf(level4))
        val level2 = ColumnNode(id = "col2", children = listOf(level3))
        val level1 = ColumnNode(id = "col1", children = listOf(level2))
        val tree = UiNodeTree(root = level1)

        val sanitized = tree.sanitize(maxDepth = 3)
        val root = assertIs<ColumnNode>(sanitized.root)
        val child2 = assertIs<ColumnNode>(root.children.first())
        val child3 = assertIs<ColumnNode>(child2.children.first())
        val errorNode = assertIs<ErrorBoundaryNode>(child3.children.first())
        assertTrue(errorNode.errorMessage.contains("Maximum UI nesting depth of 3 exceeded"))
    }

    @Test
    fun testMaxNodesExceededReplacedWithErrorBoundary() {
        val children = (1..10).map { i -> TextNode(id = "t_$i", text = "Item $i") }
        val tree = UiNodeTree(root = ColumnNode(id = "root", children = children))

        val sanitized = tree.sanitize(maxNodes = 5)
        val root = assertIs<ColumnNode>(sanitized.root)
        assertEquals(10, root.children.size)
        // Nodes up to 5 (root + t_1..t_4) are valid, 6th and beyond become ErrorBoundaryNode
        assertIs<TextNode>(root.children[0])
        assertIs<TextNode>(root.children[1])
        assertIs<TextNode>(root.children[2])
        assertIs<TextNode>(root.children[3])
        val errorNode = assertIs<ErrorBoundaryNode>(root.children[4])
        assertTrue(errorNode.errorMessage.contains("Maximum UI node count of 5 exceeded"))
    }

    @Test
    fun testMalformedSliderRangeReplacedWithErrorBoundary() {
        val tree = UiNodeTree(
            root = SliderNode(
                id = "bad_slider",
                value = 50.0,
                min = 100.0,
                max = 0.0
            )
        )
        val sanitized = tree.sanitize()
        val errorNode = assertIs<ErrorBoundaryNode>(sanitized.root)
        assertTrue(errorNode.errorMessage.contains("Malformed slider range"))
    }

    @Test
    fun testInvalidModifierPropertiesReplacedWithErrorBoundary() {
        val invalidWeightTree = UiNodeTree(
            root = TextNode(
                id = "neg_weight",
                text = "Negative weight",
                modifier = UiModifier(weight = -1.5f)
            )
        )
        val sanitizedWeight = invalidWeightTree.sanitize()
        val errorWeight = assertIs<ErrorBoundaryNode>(sanitizedWeight.root)
        assertTrue(errorWeight.errorMessage.contains("Invalid layout weight"))

        val invalidFillMaxWidthTree = UiNodeTree(
            root = RowNode(
                id = "neg_width",
                children = emptyList(),
                modifier = UiModifier(fillMaxWidth = -0.5f)
            )
        )
        val sanitizedFill = invalidFillMaxWidthTree.sanitize()
        val errorFill = assertIs<ErrorBoundaryNode>(sanitizedFill.root)
        assertTrue(errorFill.errorMessage.contains("Invalid fillMaxWidth"))

        val invalidFillMaxHeightTree = UiNodeTree(
            root = ColumnNode(
                id = "over_height",
                children = emptyList(),
                modifier = UiModifier(fillMaxHeight = 1.5f)
            )
        )
        val sanitizedFillHeight = invalidFillMaxHeightTree.sanitize()
        val errorFillHeight = assertIs<ErrorBoundaryNode>(sanitizedFillHeight.root)
        assertTrue(errorFillHeight.errorMessage.contains("Invalid fillMaxHeight"))

        val invalidAspectRatioTree = UiNodeTree(
            root = TextNode(
                id = "zero_aspect",
                text = "Zero aspect",
                modifier = UiModifier(aspectRatio = 0f)
            )
        )
        val sanitizedAspect = invalidAspectRatioTree.sanitize()
        val errorAspect = assertIs<ErrorBoundaryNode>(sanitizedAspect.root)
        assertTrue(errorAspect.errorMessage.contains("Invalid aspectRatio"))

        val invalidWidthBoundsTree = UiNodeTree(
            root = TextNode(
                id = "bad_bounds",
                text = "Bad width bounds",
                modifier = UiModifier(minWidthDp = 300, maxWidthDp = 100)
            )
        )
        val sanitizedBounds = invalidWidthBoundsTree.sanitize()
        val errorBounds = assertIs<ErrorBoundaryNode>(sanitizedBounds.root)
        assertTrue(errorBounds.errorMessage.contains("minWidthDp"))

        val invalidNegativeHeightTree = UiNodeTree(
            root = TextNode(
                id = "neg_height_dp",
                text = "Negative height",
                modifier = UiModifier(heightDp = -20)
            )
        )
        val sanitizedNegHeight = invalidNegativeHeightTree.sanitize()
        val errorNegHeight = assertIs<ErrorBoundaryNode>(sanitizedNegHeight.root)
        assertTrue(errorNegHeight.errorMessage.contains("Invalid heightDp"))
    }

    @Test
    fun testBlankNodeIdReplacedWithErrorBoundary() {
        val tree = UiNodeTree(
            root = TextNode(
                id = "   ",
                text = "Blank ID"
            )
        )
        val sanitized = tree.sanitize()
        val errorNode = assertIs<ErrorBoundaryNode>(sanitized.root)
        assertTrue(errorNode.errorMessage.contains("Node ID must not be blank"))
    }

    @Test
    fun testValidExtendedModifierPassesThrough() {
        val tree = UiNodeTree(
            root = TextNode(
                id = "styled_node",
                text = "Styled",
                modifier = UiModifier.None
                    .size(120, 48)
                    .widthIn(min = 80, max = 240)
                    .heightIn(min = 32, max = 96)
                    .background(SemanticColor.SURFACE)
                    .border(SemanticColor.OUTLINE)
                    .clipRounded()
            )
        )
        val sanitized = tree.sanitize()
        assertEquals(tree, sanitized)
    }

    @Test
    fun testSanitizeScaffoldWithPanels() {
        val scaffoldTree = UiNodeTree(
            root = ScaffoldNode(
                id = "scaffold_root",
                content = TextNode(id = "main_content", text = "Content"),
                floatingPanels = listOf(
                    FloatingPanelNode(
                        id = "floating_1",
                        anchor = FloatingAnchor.TOP_START,
                        children = listOf(TextNode(id = "float_child", text = "Panel"))
                    )
                ),
                leftSidebar = SidebarNode(
                    id = "sidebar_1",
                    attachPoint = SidebarAttachPoint.LEFT,
                    children = listOf(TextNode(id = "side_child", text = "Sidebar"))
                )
            )
        )
        val sanitized = scaffoldTree.sanitize()
        val root = assertIs<ScaffoldNode>(sanitized.root)
        assertEquals("scaffold_root", root.id)
        assertIs<TextNode>(root.content)
        assertEquals(1, root.floatingPanels.size)
        assertNotNull(root.leftSidebar)
        assertIs<SidebarNode>(root.leftSidebar)
    }

    @Test
    fun testBoardNodeDuplicateLayerIdsReplacedWithErrorBoundary() {
        val tree = UiNodeTree(
            root = BoardNode(
                id = "board_dup",
                layers = listOf(
                    BoardLayer.TextLayer(id = "layer_1", text = "First", position = NormalizedPoint(0.2f, 0.2f)),
                    BoardLayer.ShapeLayer(
                        id = "layer_1",
                        shapeType = BoardShapeType.RECTANGLE,
                        position = NormalizedPoint(0.4f, 0.4f),
                        size = NormalizedSize(0.2f, 0.2f)
                    )
                )
            )
        )
        val sanitized = tree.sanitize()
        val errorNode = assertIs<ErrorBoundaryNode>(sanitized.root)
        assertTrue(errorNode.errorMessage.contains("Invalid or duplicate BoardLayer ID"))
    }

    @Test
    fun testBoardNodeClampsLayerCoordinatesAndSanitizesComponentLayerContent() {
        val tree = UiNodeTree(
            root = BoardNode(
                id = "board_clamp",
                viewportConfig = BoardViewportConfig(
                    minScale = 0.05f,
                    maxScale = 10.0f,
                    initialScale = 8.0f,
                    gridStep = 0.001f
                ),
                layers = listOf(
                    BoardLayer.ImageLayer(
                        id = "img_out_of_bounds",
                        asset = AssetReference.Relative("page.png"),
                        position = NormalizedPoint(-0.5f, 1.5f),
                        size = NormalizedSize(0.0f, 2.0f),
                        opacity = 2.0f
                    ),
                    BoardLayer.ComponentLayer(
                        id = "comp_with_bad_slider",
                        position = NormalizedPoint(0.5f, 0.5f),
                        size = NormalizedSize(0.3f, 0.3f),
                        content = SliderNode(
                            id = "nested_bad_slider",
                            value = 10.0,
                            min = 50.0,
                            max = 5.0
                        )
                    )
                )
            )
        )

        val sanitized = tree.sanitize()
        val board = assertIs<BoardNode>(sanitized.root)
        assertEquals(0.25f, board.viewportConfig.minScale)
        assertEquals(4.0f, board.viewportConfig.maxScale)
        assertEquals(4.0f, board.viewportConfig.initialScale)
        assertEquals(0.01f, board.viewportConfig.gridStep)

        val imgLayer = assertIs<BoardLayer.ImageLayer>(board.layers[0])
        assertEquals(NormalizedPoint(0.0f, 1.0f), imgLayer.position)
        assertEquals(NormalizedSize(0.01f, 1.0f), imgLayer.size)
        assertEquals(1.0f, imgLayer.opacity)

        val compLayer = assertIs<BoardLayer.ComponentLayer>(board.layers[1])
        val nestedError = assertIs<ErrorBoundaryNode>(compLayer.content)
        assertTrue(nestedError.errorMessage.contains("Malformed slider range"))
    }

    @Test
    fun testShortcutAndDropTargetValidation() {
        val validTree = UiNodeTree(
            root = ColumnNode(
                id = "valid_shortcuts_col",
                modifier = UiModifier.fillMaxSize()
                    .shortcut(key = UiShortcut.KEY_DELETE, action = "delete_page", label = "Delete")
                    .onFileDrop(action = "drop_pages", allowedExtensions = listOf("png"), maxFiles = 10),
                children = listOf(TextNode(id = "ok_label", text = "OK"))
            )
        )
        assertEquals(validTree, validTree.sanitize())

        val invalidTree = UiNodeTree(
            root = ColumnNode(
                id = "invalid_root",
                children = listOf(
                    TextNode(
                        id = "bad_shortcut_key",
                        text = "bad",
                        modifier = UiModifier.shortcut(key = "  ", action = "act")
                    ),
                    TextNode(
                        id = "bad_drop_action",
                        text = "bad",
                        modifier = UiModifier.onFileDrop(action = "")
                    ),
                    TextNode(
                        id = "bad_drop_accept",
                        text = "bad",
                        modifier = UiModifier.dropTarget(
                            UiDropTarget(action = "drop", acceptFiles = false, acceptDirectories = false)
                        )
                    ),
                    TextNode(
                        id = "bad_drop_max",
                        text = "bad",
                        modifier = UiModifier.onFileDrop(action = "drop", maxFiles = 0)
                    )
                )
            )
        )

        val sanitized = invalidTree.sanitize()
        val root = assertIs<ColumnNode>(sanitized.root)
        assertTrue(assertIs<ErrorBoundaryNode>(root.children[0]).errorMessage.contains("Invalid UiShortcut"))
        assertTrue(assertIs<ErrorBoundaryNode>(root.children[1]).errorMessage.contains("action must not be blank"))
        assertTrue(assertIs<ErrorBoundaryNode>(root.children[2]).errorMessage.contains("must accept files or directories"))
        assertTrue(assertIs<ErrorBoundaryNode>(root.children[3]).errorMessage.contains("maxFiles"))
    }

    @Test
    fun testExpressiveButtonGroupAndSplitButtonValidation() {
        val validTree = UiNodeTree(
            root = RowNode(
                id = "expr_row",
                children = listOf(
                    ButtonGroupNode(
                        id = "valid_group",
                        items = listOf(ButtonGroupItem(key = "cubari", label = "Cubari"))
                    ),
                    SplitButtonNode(
                        id = "valid_split",
                        label = "Push",
                        primaryAction = "push_all",
                        menuItems = listOf(ActionMenuItem(key = "alt", label = "Alt"))
                    )
                )
            )
        )
        assertEquals(validTree, validTree.sanitize())

        val invalidTree = UiNodeTree(
            root = ColumnNode(
                id = "bad_expr_col",
                children = listOf(
                    ButtonGroupNode(
                        id = "bad_group",
                        items = listOf(ButtonGroupItem(key = "  ", label = "NoKey"))
                    ),
                    SplitButtonNode(
                        id = "bad_split_action",
                        label = "Push",
                        primaryAction = ""
                    ),
                    SplitButtonNode(
                        id = "bad_split_menu",
                        label = "Push",
                        primaryAction = "push",
                        menuItems = listOf(ActionMenuItem(key = "k1", label = "  "))
                    )
                )
            )
        )

        val sanitized = invalidTree.sanitize()
        val root = assertIs<ColumnNode>(sanitized.root)
        assertTrue(assertIs<ErrorBoundaryNode>(root.children[0]).errorMessage.contains("ButtonGroupNode"))
        assertTrue(assertIs<ErrorBoundaryNode>(root.children[1]).errorMessage.contains("SplitButtonNode"))
        assertTrue(assertIs<ErrorBoundaryNode>(root.children[2]).errorMessage.contains("SplitButtonNode"))
    }

    @Test
    fun testFormCodeAndModifierSanitization() {
        val tree = UiNodeTree(
            root = ColumnNode(
                id = "b1_root",
                children = listOf(
                    TextNode(
                        id = "bad_context_menu",
                        text = "Menu",
                        modifier = UiModifier.contextMenu(listOf(ActionMenuItem(key = "", label = "Copy")))
                    ),
                    TextNode(id = "bad_lines", text = "Truncated", maxLines = 0),
                    RadioGroupNode(
                        id = "bad_radio_dup",
                        options = listOf(
                            RadioOptionItem(key = "a", label = "A"),
                            RadioOptionItem(key = "a", label = "Duplicate")
                        )
                    ),
                    NumberInputNode(
                        id = "bad_num",
                        value = 5.0,
                        min = 10.0,
                        max = 2.0,
                        step = 1.0
                    ),
                    CodeBlockNode(id = "bad_code", code = "val x = 1", maxHeightDp = 0),
                    AccordionNode(
                        id = "good_accordion",
                        title = "Section",
                        children = listOf(
                            TextNode(id = "good_accordion", text = "Colliding ID inside accordion")
                        )
                    )
                )
            )
        )

        val sanitized = tree.sanitize()
        val root = assertIs<ColumnNode>(sanitized.root)
        assertTrue(assertIs<ErrorBoundaryNode>(root.children[0]).errorMessage.contains("contextMenu"))
        assertTrue(assertIs<ErrorBoundaryNode>(root.children[1]).errorMessage.contains("maxLines"))
        assertTrue(assertIs<ErrorBoundaryNode>(root.children[2]).errorMessage.contains("RadioGroupNode"))
        assertTrue(assertIs<ErrorBoundaryNode>(root.children[3]).errorMessage.contains("Malformed number input"))
        assertTrue(assertIs<ErrorBoundaryNode>(root.children[4]).errorMessage.contains("CodeBlockNode"))
        val acc = assertIs<AccordionNode>(root.children[5])
        assertTrue(assertIs<ErrorBoundaryNode>(acc.children.single()).errorMessage.contains("Duplicate node ID collision"))
    }

    @Test
    fun testLoadingIndicatorProgressFractionClampedOrCleared() {
        val tree = UiNodeTree(
            root = ColumnNode(
                id = "loading_col",
                children = listOf(
                    LoadingIndicatorNode(id = "l_over", progress = 1.8f),
                    LoadingIndicatorNode(id = "l_nan", progress = Float.NaN)
                )
            )
        )
        val sanitized = tree.sanitize()
        val root = assertIs<ColumnNode>(sanitized.root)
        assertEquals(1.0f, assertIs<LoadingIndicatorNode>(root.children[0]).progress)
        assertEquals(null, assertIs<LoadingIndicatorNode>(root.children[1]).progress)
    }

    @Test
    fun testStructuredDataAndRichControlsValidationAndFlowRowRecursion() {
        val tree = UiNodeTree(
            root = ColumnNode(
                id = "structured_root",
                children = listOf(
                    TableNode(
                        id = "bad_table",
                        columns = listOf(
                            TableColumn(key = "col", title = "Col"),
                            TableColumn(key = "col", title = "Duplicate")
                        ),
                        rows = listOf(TableRow(key = "r1", cells = mapOf("col" to "A")))
                    ),
                    KeyValueListNode(
                        id = "bad_kv",
                        entries = listOf(KeyValueEntry(key = "", label = "Key", value = "Value"))
                    ),
                    MarkdownTextNode(
                        id = "bad_md",
                        markdown = "Hello",
                        maxLines = 0
                    ),
                    RangeSliderNode(
                        id = "bad_range",
                        startValue = 80.0,
                        endValue = 20.0,
                        min = 0.0,
                        max = 100.0
                    ),
                    MultiSelectDropdownNode(
                        id = "valid_multi",
                        options = mapOf("a" to "Alpha", "b" to "Beta"),
                        selectedKeys = setOf("a")
                    ),
                    FlowRowNode(
                        id = "flow_parent",
                        maxItemsInEachRow = 0,
                        children = listOf(
                            TextNode(id = "flow_ok", text = "Tag"),
                            TextNode(id = "flow_ok", text = "Duplicate ID")
                        )
                    )
                )
            )
        )

        val sanitized = tree.sanitize()
        val root = assertIs<ColumnNode>(sanitized.root)
        assertIs<ErrorBoundaryNode>(root.children[0])
        assertIs<ErrorBoundaryNode>(root.children[1])
        assertIs<ErrorBoundaryNode>(root.children[2])
        assertIs<ErrorBoundaryNode>(root.children[3])
        assertIs<MultiSelectDropdownNode>(root.children[4])

        val flow = assertIs<FlowRowNode>(root.children[5])
        assertEquals(1, flow.maxItemsInEachRow)
        assertIs<TextNode>(flow.children[0])
        assertTrue(assertIs<ErrorBoundaryNode>(flow.children[1]).errorMessage.contains("Duplicate node ID collision"))
    }

    @Test
    fun testWorkflowPickerAndScrollAnchorValidation() {
        val tree = UiNodeTree(
            root = ColumnNode(
                id = "wf_root",
                children = listOf(
                    TreeViewNode(
                        id = "bad_tree",
                        items = listOf(
                            TreeNodeItem(
                                key = "dup",
                                label = "Parent",
                                children = listOf(TreeNodeItem(key = "dup", label = "Child"))
                            )
                        )
                    ),
                    ColorPickerNode(id = "bad_color", colorHex = "   "),
                    BreadcrumbsNode(
                        id = "clamped_crumbs",
                        maxVisibleItems = 0,
                        items = listOf(
                            BreadcrumbItem(key = "a", label = "Root"),
                            BreadcrumbItem(key = "b", label = "Sub")
                        )
                    ),
                    PaginationNode(id = "clamped_pages", currentPage = 9, totalPages = 3),
                    StepperNode(
                        id = "bad_stepper",
                        steps = listOf(
                            StepperItem(key = "s1", label = "Step 1"),
                            StepperItem(key = "s1", label = "Dup Step")
                        )
                    ),
                    MenuNode(id = "bad_menu", items = listOf(ActionMenuItem(key = "", label = "Broken"))),
                    ScrollableColumnNode(id = "scroll_neg", scrollToIndex = -4),
                    GridNode(id = "grid_neg", scrollToIndex = -2)
                )
            )
        )

        val sanitized = tree.sanitize()
        val root = assertIs<ColumnNode>(sanitized.root)

        assertIs<ErrorBoundaryNode>(root.children[0])
        assertIs<ErrorBoundaryNode>(root.children[1])
        assertEquals(2, assertIs<BreadcrumbsNode>(root.children[2]).maxVisibleItems)

        val clampedPages = assertIs<PaginationNode>(root.children[3])
        assertEquals(3, clampedPages.currentPage)
        assertEquals(3, clampedPages.totalPages)

        assertIs<ErrorBoundaryNode>(root.children[4])
        assertIs<ErrorBoundaryNode>(root.children[5])
        assertEquals(0, assertIs<ScrollableColumnNode>(root.children[6]).scrollToIndex)
        assertEquals(0, assertIs<GridNode>(root.children[7]).scrollToIndex)
    }

    @Test
    fun testScaffoldDropsRejectedFloatingPanelsAndSanitizesValidPanelChildren() {
        val scaffoldTree = UiNodeTree(
            root = ScaffoldNode(
                id = "scaffold_root",
                content = TextNode(id = "shared_id", text = "Main"),
                floatingPanels = listOf(
                    // Duplicate ID colliding with main content -> must NOT pass through unsanitized
                    FloatingPanelNode(
                        id = "shared_id",
                        anchor = FloatingAnchor.TOP_START,
                        children = listOf(TextNode(id = "p1_child", text = "Dup"))
                    ),
                    // Invalid negative weight modifier -> must NOT pass through unsanitized
                    FloatingPanelNode(
                        id = "bad_weight_panel",
                        anchor = FloatingAnchor.BOTTOM_END,
                        modifier = UiModifier(weight = -5f),
                        children = listOf(TextNode(id = "p2_child", text = "BadMod"))
                    ),
                    // Valid floating panel containing an invalid child -> panel kept, child replaced by ErrorBoundaryNode
                    FloatingPanelNode(
                        id = "valid_panel",
                        anchor = FloatingAnchor.TOP_END,
                        children = listOf(
                            TextNode(id = "ok_panel_child", text = "OK"),
                            SliderNode(id = "bad_panel_child", value = 5.0, min = 10.0, max = 1.0)
                        )
                    )
                )
            )
        )

        val sanitized = scaffoldTree.sanitize()
        val root = assertIs<ScaffoldNode>(sanitized.root)
        assertEquals(1, root.floatingPanels.size)
        val survivingPanel = root.floatingPanels.single()
        assertEquals("valid_panel", survivingPanel.id)
        assertIs<TextNode>(survivingPanel.children[0])
        assertIs<ErrorBoundaryNode>(survivingPanel.children[1])
    }

    @Test
    fun testDeepTreeViewAndExcessiveTreeItemsAreRejectedWithoutStackOverflow() {
        // Build a 120-level deep TreeNodeItem chain (far above DEFAULT_MAX_TREE_DEPTH = 32)
        var deepItem = TreeNodeItem(key = "k_120", label = "Leaf")
        for (i in 119 downTo 1) {
            deepItem = TreeNodeItem(key = "k_$i", label = "Level $i", children = listOf(deepItem))
        }
        val deepTree = UiNodeTree(root = TreeViewNode(id = "deep_tree", items = listOf(deepItem)))
        val sanitizedDeep = deepTree.sanitize()
        val deepError = assertIs<ErrorBoundaryNode>(sanitizedDeep.root)
        assertTrue(deepError.errorMessage.contains("maximum nesting depth", ignoreCase = true))

        // Build > DEFAULT_MAX_TREE_ITEMS items
        val wideItems = (0..UiAstSanitizer.DEFAULT_MAX_TREE_ITEMS).map { i ->
            TreeNodeItem(key = "item_$i", label = "Item $i")
        }
        val wideTree = UiNodeTree(root = TreeViewNode(id = "wide_tree", items = wideItems))
        val sanitizedWide = wideTree.sanitize()
        val wideError = assertIs<ErrorBoundaryNode>(sanitizedWide.root)
        assertTrue(wideError.errorMessage.contains("maximum item count", ignoreCase = true))
    }

    @Test
    fun testTableBoardAndTextLengthCapsRejectOversizedPayloads() {
        val tooManyColumns = (0..UiAstSanitizer.DEFAULT_MAX_TABLE_COLUMNS).map { i ->
            TableColumn(key = "c_$i", title = "Col $i")
        }
        val badTableCols = UiNodeTree(
            root = TableNode(id = "t_cols", columns = tooManyColumns, rows = emptyList())
        ).sanitize()
        assertIs<ErrorBoundaryNode>(badTableCols.root)

        val tooManyPoints = List(UiAstSanitizer.DEFAULT_MAX_BOARD_PATH_POINTS + 1) {
            NormalizedPoint(0.5f, 0.5f)
        }
        val badBoardPath = UiNodeTree(
            root = BoardNode(
                id = "b_points",
                layers = listOf(
                    BoardLayer.PathLayer(
                        id = "path_1",
                        path = VectorPathData(strokeId = "s1", points = tooManyPoints)
                    )
                )
            )
        ).sanitize()
        assertIs<ErrorBoundaryNode>(badBoardPath.root)

        val oversizedText = "x".repeat(UiAstSanitizer.DEFAULT_MAX_TEXT_LENGTH + 1)
        val badTexts = UiNodeTree(
            root = ColumnNode(
                id = "oversized_root",
                children = listOf(
                    TextNode(id = "huge_text", text = oversizedText),
                    CodeBlockNode(id = "huge_code", code = oversizedText),
                    MarkdownTextNode(id = "huge_md", markdown = oversizedText)
                )
            )
        ).sanitize()
        val col = assertIs<ColumnNode>(badTexts.root)
        assertIs<ErrorBoundaryNode>(col.children[0])
        assertIs<ErrorBoundaryNode>(col.children[1])
        assertIs<ErrorBoundaryNode>(col.children[2])
    }

    @Test
    fun testAssetReferenceUriSchemeValidationRejectsUnsafeSchemes() {
        val tree = UiNodeTree(
            root = ColumnNode(
                id = "asset_root",
                children = listOf(
                    ImageNode(id = "img_js", asset = AssetReference.Uri("javascript:alert(1)")),
                    ImageNode(id = "img_ftp", asset = AssetReference.Uri("ftp://evil.example/a.png")),
                    ImageNode(id = "img_smb", asset = AssetReference.Uri("file://attacker.local/share/a.png")),
                    ImageCompareNode(
                        id = "cmp_bad",
                        beforeAsset = AssetReference.Uri("https://cdn.example.com/a.png"),
                        afterAsset = AssetReference.Uri("jar:file:///tmp/x.jar!/a.png")
                    ),
                    MediaPlayerNode(id = "media_bad", asset = AssetReference.Uri("data:audio/wav;no-comma")),
                    ListItemNode(
                        id = "li_bad",
                        title = "Row",
                        leadingAsset = AssetReference.Uri("smb://10.0.0.1/share/icon.png")
                    ),
                    BoardNode(
                        id = "board_bad_bg",
                        backgroundAsset = AssetReference.Uri("vbscript:msgbox(1)")
                    ),
                    // Valid assets that must pass through
                    ImageNode(id = "img_https", asset = AssetReference.Uri("https://cdn.example.com/ok.png")),
                    ImageNode(id = "img_data", asset = AssetReference.Uri("data:image/png;base64,AA==")),
                    ImageNode(id = "img_file_local", asset = AssetReference.Uri("file:///C:/images/ok.png")),
                    ImageNode(id = "img_win_path", asset = AssetReference.Uri("C:\\images\\ok.png"))
                )
            )
        )

        val sanitized = tree.sanitize()
        val col = assertIs<ColumnNode>(sanitized.root)
        assertIs<ErrorBoundaryNode>(col.children[0])
        assertIs<ErrorBoundaryNode>(col.children[1])
        assertIs<ErrorBoundaryNode>(col.children[2])
        assertIs<ErrorBoundaryNode>(col.children[3])
        assertIs<ErrorBoundaryNode>(col.children[4])
        assertIs<ErrorBoundaryNode>(col.children[5])
        assertIs<ErrorBoundaryNode>(col.children[6])

        assertIs<ImageNode>(col.children[7])
        assertIs<ImageNode>(col.children[8])
        assertIs<ImageNode>(col.children[9])
        assertIs<ImageNode>(col.children[10])
    }

    @Test
    fun testAssetReferenceRejectsUncBypassVariantsAndInvalidHttpHosts() {
        val tree = UiNodeTree(
            root = ColumnNode(
                id = "unc_root",
                children = listOf(
                    ImageNode(id = "unc_4slash", asset = AssetReference.Uri("file:////attacker.local/share/a.png")),
                    ImageNode(id = "unc_backslash", asset = AssetReference.Uri("file:///\\\\attacker\\share\\a.png")),
                    ImageNode(id = "unc_single_bs", asset = AssetReference.Uri("file:/\\\\attacker\\share\\a.png")),
                    ImageNode(id = "unc_localhost", asset = AssetReference.Uri("file://localhost//attacker/share/a.png")),
                    ImageNode(id = "unc_encoded", asset = AssetReference.Uri("file:///%5c%5cattacker%5cshare%5ca.png")),
                    ImageNode(id = "win_drive_rel", asset = AssetReference.Uri("C:relative.png")),
                    ImageNode(id = "http_empty_host", asset = AssetReference.Uri("https://:443/a.png")),
                    ImageNode(id = "http_space", asset = AssetReference.Uri("https://cdn.example.com/a b.png")),
                    ImageNode(id = "file_localhost_ok", asset = AssetReference.Uri("file://localhost/tmp/ok.png"))
                )
            )
        )

        val sanitized = tree.sanitize()
        val col = assertIs<ColumnNode>(sanitized.root)
        for (i in 0..7) {
            assertIs<ErrorBoundaryNode>(col.children[i], "Expected child $i to be rejected")
        }
        assertIs<ImageNode>(col.children[8])
    }

    @Test
    fun testInfiniteSliderNanBoardOpacityAndTotalTableCellCap() {
        val infSlider = UiNodeTree(
            root = SliderNode(id = "inf_slider", value = Double.POSITIVE_INFINITY, min = 0.0, max = 10.0)
        ).sanitize()
        assertIs<ErrorBoundaryNode>(infSlider.root)

        val nanBoard = UiNodeTree(
            root = BoardNode(
                id = "nan_board",
                viewportConfig = BoardViewportConfig(artboardAspectRatio = Float.NaN),
                layers = listOf(
                    BoardLayer.ImageLayer(
                        id = "img_nan",
                        asset = AssetReference.Relative("img.png"),
                        position = NormalizedPoint(0.1f, 0.1f),
                        size = NormalizedSize(0.5f, 0.5f),
                        opacity = Float.NaN
                    )
                )
            )
        ).sanitize()
        val board = assertIs<BoardNode>(nanBoard.root)
        assertEquals(null, board.viewportConfig.artboardAspectRatio)
        assertEquals(1.0f, assertIs<BoardLayer.ImageLayer>(board.layers.single()).opacity)

        // 1001 rows x 100 cells = 100,100 > DEFAULT_MAX_TABLE_CELLS (100,000)
        val cols = (0 until 100).map { i -> TableColumn(key = "c$i", title = "C$i") }
        val cellMap = (0 until 100).associate { i -> "c$i" to "v" }
        val rows = (0 until 1001).map { r -> TableRow(key = "r$r", cells = cellMap) }
        val oversizedCellsTable = UiNodeTree(
            root = TableNode(id = "huge_cells_table", columns = cols, rows = rows)
        ).sanitize()
        assertIs<ErrorBoundaryNode>(oversizedCellsTable.root)

        val oversizedText = "a".repeat(UiAstSanitizer.DEFAULT_MAX_TEXT_LENGTH + 1)
        val oversizedTooltip = UiNodeTree(
            root = TextNode(id = "big_tip", text = "ok", modifier = UiModifier(tooltip = oversizedText))
        ).sanitize()
        assertIs<ErrorBoundaryNode>(oversizedTooltip.root)
    }

    @Test
    fun testSyntheticErrorBoundaryIdsAreGloballyUniqueUnderMaxNodesMaxDepthAndKeyValueCap() {
        // Multiple duplicate-ID siblings exceeding maxNodes must produce strictly unique ErrorBoundaryNode IDs
        val dupChildren = (1..8).map { TextNode(id = "same_id", text = "Item") }
        val sanitizedMaxNodes = UiNodeTree(
            root = ColumnNode(id = "root", children = dupChildren)
        ).sanitize(maxNodes = 3)
        val rootCol = assertIs<ColumnNode>(sanitizedMaxNodes.root)
        val nodeIds = listOf(rootCol.id) + rootCol.children.map { it.id }
        assertEquals(nodeIds.size, nodeIds.toSet().size, "All sanitized node IDs must be unique: $nodeIds")

        // Multiple duplicate-ID siblings exceeding maxDepth must also produce strictly unique ErrorBoundaryNode IDs
        val deepSiblings = listOf(
            TextNode(id = "leaf", text = "A"),
            TextNode(id = "leaf", text = "B")
        )
        val sanitizedDepth = UiNodeTree(
            root = ColumnNode(
                id = "d1",
                children = listOf(ColumnNode(id = "d2", children = deepSiblings))
            )
        ).sanitize(maxDepth = 2)
        val d2 = assertIs<ColumnNode>(assertIs<ColumnNode>(sanitizedDepth.root).children.single())
        val depthIds = d2.children.map { it.id }
        assertEquals(2, depthIds.toSet().size, "Depth-exceeded ErrorBoundaryNodes must not share IDs: $depthIds")

        // KeyValueListNode exceeding DEFAULT_MAX_COLLECTION_ITEMS is rejected
        val tooManyEntries = (0..UiAstSanitizer.DEFAULT_MAX_COLLECTION_ITEMS).map { i ->
            KeyValueEntry(key = "k_$i", label = "Label $i", value = "Val $i")
        }
        val oversizedKv = UiNodeTree(
            root = KeyValueListNode(id = "huge_kv", entries = tooManyEntries)
        ).sanitize()
        assertIs<ErrorBoundaryNode>(oversizedKv.root)
    }
}

