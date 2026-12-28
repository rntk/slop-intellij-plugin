package dev.insight.diff

import com.intellij.icons.AllIcons
import com.intellij.ui.CheckboxTreeBase
import com.intellij.ui.CheckboxTreeHelper
import com.intellij.ui.CheckedTreeNode
import com.intellij.ui.TreeSpeedSearch
import dev.insight.ui.accessibleAs
import dev.insight.ui.followRowFocus
import dev.insight.ui.paintRowFocus
import dev.insight.ui.selectFocusRowFor
import java.awt.Graphics
import java.awt.event.KeyEvent
import javax.swing.JTree
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/** Checkboxes opt files into the review; folder checkboxes apply to their descendants. */
internal class UntrackedFilesTree(
    private val onInclude: (UntrackedFile, Boolean) -> Unit,
) : CheckboxTreeBase(
        object : CheckboxTreeCellRendererBase() {
            override fun customizeRenderer(
                tree: JTree,
                value: Any?,
                selected: Boolean,
                expanded: Boolean,
                leaf: Boolean,
                row: Int,
                hasFocus: Boolean,
            ) {
                val node = value as CheckedTreeNode
                val file = node.userObject as? UntrackedFile
                textRenderer.append(file?.path?.substringAfterLast('/') ?: node.userObject.toString())
                textRenderer.icon = if (file == null) AllIcons.Nodes.Folder else AllIcons.FileTypes.Any_type
                toolTipText = file?.path
            }
        },
        CheckedTreeNode("Untracked"),
        CheckboxTreeHelper.DEFAULT_POLICY,
    ) {
    init {
        name = "Untracked files"
        isRootVisible = false
        showsRootHandles = true
        accessibleAs("Untracked files to include in the review")
        followRowFocus()
        TreeSpeedSearch.installOn(this, true) { path ->
            when (val entry = (path.lastPathComponent as? CheckedTreeNode)?.userObject) {
                is UntrackedFile -> entry.path
                else -> entry?.toString().orEmpty()
            }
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

    /** The untracked files the selection covers: selected files, and the files beneath selected folders; each once, in tree order. */
    fun selectedFiles(): List<UntrackedFile> =
        selectionPaths
            .orEmpty()
            .flatMap { path ->
                (path.lastPathComponent as? CheckedTreeNode)
                    ?.depthFirstEnumeration()
                    ?.toList()
                    .orEmpty()
                    .mapNotNull { (it as? CheckedTreeNode)?.userObject as? UntrackedFile }
            }.distinctBy { it.absolutePath }

    override fun onNodeStateChanged(node: CheckedTreeNode) {
        val file = node.userObject as? UntrackedFile ?: return
        onInclude(file, node.isChecked)
    }

    fun showFiles(
        files: List<UntrackedFile>,
        included: Set<String>,
    ) {
        fun folderPaths(root: CheckedTreeNode) =
            root
                .depthFirstEnumeration()
                .toList()
                .filterIsInstance<CheckedTreeNode>()
                .filter { it.userObject !is UntrackedFile }
                .associateBy { node -> node.path.drop(1).joinToString("/") { (it as CheckedTreeNode).userObject.toString() } }
        val expanded =
            folderPaths(model.root as CheckedTreeNode)
                .filterValues { isExpanded(TreePath(it.path)) }
                .keys
        val root = CheckedTreeNode("Untracked")
        val folders = mutableMapOf("" to root)
        for (file in files.sortedBy { it.path }) {
            var parent = root
            var prefix = ""
            for (folder in file.path.split('/').dropLast(1)) {
                prefix += "$folder/"
                val owner = parent
                parent = folders.getOrPut(prefix) { CheckedTreeNode(folder).also(owner::add) }
            }
            parent.add(CheckedTreeNode(file).apply { isChecked = file.absolutePath in included })
        }
        // The native renderer shows a mixed checkbox when descendants differ.
        for (node in root.depthFirstEnumeration().toList().filterIsInstance<CheckedTreeNode>()) {
            if (node.childCount > 0) node.isChecked = node.children().toList().any { (it as CheckedTreeNode).isChecked }
        }
        model = DefaultTreeModel(root)
        for ((path, node) in folderPaths(root).entries.sortedBy { it.key.count { c -> c == '/' } }) {
            if (node === root ||
                (path in expanded && (node.parent === root || isExpanded(TreePath((node.parent as CheckedTreeNode).path))))
            ) {
                expandPath(TreePath(node.path))
            }
        }
    }
}
