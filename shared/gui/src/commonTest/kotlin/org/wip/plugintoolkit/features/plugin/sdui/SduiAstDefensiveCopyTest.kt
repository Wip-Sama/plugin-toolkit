package org.wip.plugintoolkit.features.plugin.sdui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import org.wip.plugintoolkit.api.sdui.ActionMenuItem
import org.wip.plugintoolkit.api.sdui.BoardLayer
import org.wip.plugintoolkit.api.sdui.BoardNode
import org.wip.plugintoolkit.api.sdui.ColumnNode
import org.wip.plugintoolkit.api.sdui.NormalizedPoint
import org.wip.plugintoolkit.api.sdui.SemanticColor
import org.wip.plugintoolkit.api.sdui.TableColumn
import org.wip.plugintoolkit.api.sdui.TableNode
import org.wip.plugintoolkit.api.sdui.TableRow
import org.wip.plugintoolkit.api.sdui.TextNode
import org.wip.plugintoolkit.api.sdui.TreeNodeItem
import org.wip.plugintoolkit.api.sdui.TreeViewNode
import org.wip.plugintoolkit.api.sdui.UiDropTarget
import org.wip.plugintoolkit.api.sdui.UiModifier
import org.wip.plugintoolkit.api.sdui.UiNode
import org.wip.plugintoolkit.api.sdui.UiNodeTree
import org.wip.plugintoolkit.api.sdui.UiShortcut
import org.wip.plugintoolkit.api.sdui.VectorPathData

class SduiAstDefensiveCopyTest {

    @Test
    fun testDefensiveCopyIsolatesPluginMutatedCollections() {
        val mutableChildren = mutableListOf<UiNode>()
        val mutableShortcuts = mutableListOf(UiShortcut(key = "S", action = "save"))
        val mutableContextMenu = mutableListOf(ActionMenuItem(key = "copy", label = "Copy", action = "copy"))
        val mutableExtensions = mutableListOf("png")
        val mutablePoints = mutableListOf(NormalizedPoint(0.1f, 0.2f))
        val mutableLayers = mutableListOf<BoardLayer>(
            BoardLayer.PathLayer(
                id = "layer1",
                path = VectorPathData(strokeId = "s1", points = mutablePoints, color = SemanticColor.PRIMARY)
            )
        )
        val mutableSelectedLayers = mutableSetOf("layer1")
        val mutableCells = mutableMapOf("name" to "Alpha")
        val mutableRows = mutableListOf(TableRow(key = "r1", cells = mutableCells))
        val mutableSelectedRows = mutableSetOf("r1")
        val mutableTreeChildren = mutableListOf(TreeNodeItem(key = "leaf", label = "Leaf"))
        val mutableTreeItems = mutableListOf(TreeNodeItem(key = "root", label = "Root", children = mutableTreeChildren))

        val board = BoardNode(id = "board", layers = mutableLayers, selectedLayerIds = mutableSelectedLayers)
        val table = TableNode(
            id = "table",
            columns = listOf(TableColumn(key = "name", title = "Name")),
            rows = mutableRows,
            selectedRowKeys = mutableSelectedRows
        )
        val tree = TreeViewNode(id = "tree", items = mutableTreeItems)
        mutableChildren.addAll(listOf(board, table, tree))

        val original = UiNodeTree(
            root = ColumnNode(
                id = "col",
                children = mutableChildren,
                modifier = UiModifier(
                    shortcuts = mutableShortcuts,
                    contextMenu = mutableContextMenu,
                    dropTarget = UiDropTarget(action = "drop", allowedExtensions = mutableExtensions)
                )
            )
        )

        val copied = original.defensivelyCopyCollections()

        // Mutate every backing collection in place after host ingestion
        mutableChildren.add(TextNode(id = "injected", text = "bad"))
        mutableShortcuts.clear()
        mutableContextMenu.clear()
        mutableExtensions.add("exe")
        mutablePoints.add(NormalizedPoint(0.9f, 0.9f))
        mutableLayers.clear()
        mutableSelectedLayers.clear()
        mutableCells["name"] = "MUTATED"
        mutableRows.clear()
        mutableSelectedRows.clear()
        mutableTreeChildren.clear()
        mutableTreeItems.clear()

        val copiedRoot = copied.root as ColumnNode
        assertEquals(3, copiedRoot.children.size)
        assertEquals(1, copiedRoot.modifier.shortcuts.size)
        assertEquals(1, copiedRoot.modifier.contextMenu.size)
        assertEquals(listOf("png"), copiedRoot.modifier.dropTarget?.allowedExtensions)

        val copiedBoard = copiedRoot.children[0] as BoardNode
        assertEquals(1, copiedBoard.layers.size)
        assertEquals(setOf("layer1"), copiedBoard.selectedLayerIds)
        val copiedPathLayer = copiedBoard.layers[0] as BoardLayer.PathLayer
        assertEquals(1, copiedPathLayer.path.points.size)

        val copiedTable = copiedRoot.children[1] as TableNode
        assertEquals(1, copiedTable.rows.size)
        assertEquals("Alpha", copiedTable.rows[0].cells["name"])
        assertEquals(setOf("r1"), copiedTable.selectedRowKeys)

        val copiedTree = copiedRoot.children[2] as TreeViewNode
        assertEquals(1, copiedTree.items.size)
        assertEquals(1, copiedTree.items[0].children.size)
        assertFalse(copiedTree.items[0].children.isEmpty())
    }
}
