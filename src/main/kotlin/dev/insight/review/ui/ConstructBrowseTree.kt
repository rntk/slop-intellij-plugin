package dev.insight.review.ui

import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.treeStructure.Tree
import dev.insight.review.constructs.ConstructDirectoryNode
import dev.insight.ui.firstFocus
import dev.insight.ui.installContextKeys
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

/**
 * The occurrence list of the Browse tab: the tree of a [ConstructListing], with the occurrences in list order and which of
 * them is selected.
 */
internal class ConstructBrowseTree(
    /** Another occurrence, or none, is now selected. */
    private val selectionChanged: () -> Unit,
    /** The menu of a row, or null when it has none. */
    private val contextMenu: (TreePath, RelativePoint) -> JPopupMenu?,
    renderer: ConstructTreeRenderer,
) {
    /** The listed occurrences from top to bottom. */
    var items: List<ConstructRangeItem> = emptyList()
        private set
    private var selectedIndex: Int = -1

    /** True while the tree is changed from code, so that its selection events are not the user's. */
    var isSyncing = false
        private set
    private var selectionChangedByPress = false

    private val rootNode = DefaultMutableTreeNode("root")
    private val treeModel = DefaultTreeModel(rootNode)
    val tree =
        Tree(treeModel).apply {
            name = "constructs-tree"
            firstFocus { this }
            ToolTipManager.sharedInstance().registerComponent(this)
            isRootVisible = false
            showsRootHandles = true
            selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
            emptyText.text = "No construct occurrences found"
            cellRenderer = renderer
            addTreeSelectionListener {
                if (isSyncing) return@addTreeSelectionListener
                selectionChangedByPress = true
                activateNode(lastSelectedPathComponent as? DefaultMutableTreeNode)
            }
            installContextKeys(
                this,
                focusedBounds = { selectionPath?.let { getRowForPath(it) }?.takeIf { it >= 0 }?.let { getRowBounds(it) } },
                showMenu = { at -> keyboardMenu(at)?.show(this, at.originalPoint.x, at.originalPoint.y) },
                showPicker = { at -> keyboardMenu(at)?.runContextItem(this, at.originalPoint.x, at.originalPoint.y) },
            )
            addMouseListener(
                object : MouseAdapter() {
                    override fun mousePressed(e: MouseEvent) {
                        selectionChangedByPress = false
                        if (e.isPopupTrigger) showContextMenu(e)
                    }

                    override fun mouseReleased(e: MouseEvent) {
                        if (e.isPopupTrigger) showContextMenu(e)
                    }

                    override fun mouseClicked(e: MouseEvent) {
                        // Clicking the already-selected node fires no selection event; re-scroll to its range anyway.
                        if (!SwingUtilities.isLeftMouseButton(e) || selectionChangedByPress) return
                        val path = getPathForLocation(e.x, e.y) ?: return
                        if (!isPathSelected(path)) return
                        activateNode(path.lastPathComponent as? DefaultMutableTreeNode)
                    }
                },
            )
        }

    fun currentItem(): ConstructRangeItem? = items.getOrNull(selectedIndex)

    fun step(delta: Int) {
        if (items.isEmpty()) return
        val current = if (selectedIndex in items.indices) selectedIndex else 0
        val next = Math.floorMod(current + delta, items.size)
        select(next, syncTree = true)
    }

    /** Takes the rows of [listing]; the tree shows them after [reload]. */
    fun setListing(listing: ConstructListing) {
        rootNode.removeAllChildren()
        for (row in listing.rows) rootNode.add(treeNode(row))
        items = listing.items
    }

    fun reload(emptyMessage: String) {
        isSyncing = true
        try {
            tree.emptyText.text = emptyMessage
            treeModel.reload()
            expandDirectories(rootNode)
        } finally {
            isSyncing = false
        }
    }

    /** Removes every row. The selection is left to [clearSelection]. */
    fun clear(emptyMessage: String) {
        items = emptyList()
        isSyncing = true
        try {
            tree.emptyText.text = emptyMessage
            rootNode.removeAllChildren()
            treeModel.reload()
        } finally {
            isSyncing = false
        }
    }

    /** Selects the occurrence at [index], showing it in the tree when [syncTree]; none when [index] is not listed. */
    fun select(
        index: Int,
        syncTree: Boolean,
    ) {
        if (index !in items.indices) {
            clearSelection()
            return
        }
        selectedIndex = index
        val item = items[index]
        if (syncTree) {
            findTreePath(rootNode, item)?.let { path ->
                isSyncing = true
                try {
                    path.parentPath?.let { tree.expandPath(it) }
                    tree.selectionPath = path
                    tree.scrollPathToVisible(path)
                } finally {
                    isSyncing = false
                }
            }
        }
        selectionChanged()
    }

    fun clearSelection() {
        selectedIndex = -1
        selectionChanged()
    }

    /** Shows the first range at or below [node] (range leaf, file, or directory). */
    private fun activateNode(node: DefaultMutableTreeNode?) {
        if (node == null) return
        val first = firstRangeItem(node) ?: return
        select(first.globalIndex, syncTree = false)
    }

    private fun firstRangeItem(node: DefaultMutableTreeNode): ConstructRangeItem? {
        (node.userObject as? ConstructRangeItem)?.let { return it }
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i) as? DefaultMutableTreeNode ?: continue
            firstRangeItem(child)?.let { return it }
        }
        return null
    }

    private fun findTreePath(
        node: DefaultMutableTreeNode,
        target: ConstructRangeItem,
    ): TreePath? {
        val obj = node.userObject
        if (obj is ConstructRangeItem && obj.globalIndex == target.globalIndex) {
            return TreePath(node.path)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i) as? DefaultMutableTreeNode ?: continue
            findTreePath(child, target)?.let { return it }
        }
        return null
    }

    private fun treeNode(row: ConstructListRow): DefaultMutableTreeNode =
        DefaultMutableTreeNode(row.content).apply { for (child in row.children) add(treeNode(child)) }

    private fun expandDirectories(node: DefaultMutableTreeNode) {
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i) as? DefaultMutableTreeNode ?: continue
            if (child.userObject is ConstructDirectoryNode) {
                tree.expandPath(TreePath(child.path))
                expandDirectories(child)
            }
        }
    }

    /** The menu of the selected tree row, for the menu keys and the Context shortcut. */
    private fun keyboardMenu(at: RelativePoint): JPopupMenu? = tree.selectionPath?.let { contextMenu(it, at) }

    private fun showContextMenu(e: MouseEvent) {
        val path = tree.getPathForLocation(e.x, e.y) ?: return
        tree.selectionPath = path
        contextMenu(path, RelativePoint(tree, e.point))?.show(tree, e.x, e.y)
    }
}
