package dev.insight.diff

import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.treeStructure.Tree
import dev.insight.model.ReviewFile
import dev.insight.review.ui.openFilesOnActivate
import dev.insight.review.ui.selectedFilePaths
import dev.insight.ui.accessibleAs
import dev.insight.ui.followRowFocus
import dev.insight.ui.paintRowFocus
import dev.insight.ui.selectFocusRowFor
import java.awt.Graphics
import java.awt.event.KeyEvent
import javax.swing.JTree
import javax.swing.UIManager
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/** The review's changed files in their folders, folded at first; [onOpen] shows the file a double-click or Enter activates. */
internal class ChangedFilesTree(
    private val onSelection: () -> Unit,
    private val onOpen: (ReviewFile) -> Unit,
) : Tree(DefaultMutableTreeNode("Changes")) {
    init {
        isRootVisible = false
        showsRootHandles = true
        accessibleAs("Tracked changes")
        followRowFocus()
        TreeSpeedSearch.installOn(this, true) { path ->
            when (val entry = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
                is ReviewFile -> entry.path
                else -> entry?.toString().orEmpty()
            }
        }
        cellRenderer =
            object : ColoredTreeCellRenderer() {
                override fun customizeCellRenderer(
                    tree: JTree,
                    value: Any?,
                    selected: Boolean,
                    expanded: Boolean,
                    leaf: Boolean,
                    row: Int,
                    hasFocus: Boolean,
                ) {
                    icon =
                        UIManager.getIcon(
                            when {
                                leaf -> "Tree.leafIcon"
                                expanded -> "Tree.openIcon"
                                else -> "Tree.closedIcon"
                            },
                        )
                    toolTipText = null
                    val file = (value as? DefaultMutableTreeNode)?.userObject as? ReviewFile
                    if (file != null) {
                        append("${file.path.substringAfterLast('/')}  [${file.status}]")
                        toolTipText = file.previousPath?.let { "$it → ${file.path}" } ?: file.path
                    } else {
                        append(value?.toString().orEmpty())
                    }
                }
            }
        addTreeSelectionListener { onSelection() }
        openFilesOnActivate("showDiff") {
            selectedFile()?.let {
                onOpen(it)
                true
            } ?: false
        }
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        paintRowFocus(g)
    }

    override fun processKeyEvent(e: KeyEvent) {
        selectFocusRowFor(e)
        super.processKeyEvent(e)
    }

    fun selectedFile(): ReviewFile? = (lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? ReviewFile

    /** The selected files and folders by path; folder nodes hold only their name, so the path is read from the tree. */
    fun selectedEntries(): List<String> =
        selectionPaths
            .orEmpty()
            .mapNotNull { path ->
                when (val entry = (path.lastPathComponent as DefaultMutableTreeNode).userObject) {
                    is ReviewFile -> entry.path
                    is String -> (path.lastPathComponent as DefaultMutableTreeNode).folderPath()
                    else -> null
                }
            }.distinct()

    /** The paths of the files the selection covers, including those beneath selected folders. */
    fun selectedPaths(): List<String> = selectedFilePaths<ReviewFile>()

    /** Replaces the files, keeping the selected files and the expanded folders that are still there. */
    fun showFiles(files: List<ReviewFile>) {
        fun folders(root: DefaultMutableTreeNode) =
            root
                .preorderEnumeration()
                .toList()
                .filterIsInstance<DefaultMutableTreeNode>()
                .filter { it !== root && it.userObject !is ReviewFile }
        val expanded =
            folders(model.root as DefaultMutableTreeNode)
                .filter { isExpanded(TreePath(it.path)) }
                .mapTo(hashSetOf()) { it.folderPath() }
        val (root, selectedNodes) = buildDiffFileTree(files, selectedPaths().toSet())
        model = DefaultTreeModel(root)
        for (node in folders(root)) {
            val parent = node.parent as DefaultMutableTreeNode
            if (node.folderPath() in expanded && (parent === root || isExpanded(TreePath(parent.path)))) {
                expandPath(TreePath(node.path))
            }
        }
        selectionPaths = selectedNodes.map { TreePath(it.path) }.toTypedArray()
    }

    private fun DefaultMutableTreeNode.folderPath(): String =
        path.drop(1).joinToString("/") { (it as DefaultMutableTreeNode).userObject.toString() }
}
