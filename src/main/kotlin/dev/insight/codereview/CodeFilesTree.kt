package dev.insight.codereview

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.treeStructure.Tree
import dev.insight.model.CodeFile
import dev.insight.ui.accessibleAs
import dev.insight.ui.followRowFocus
import dev.insight.ui.paintRowFocus
import dev.insight.ui.selectFocusRowFor
import java.awt.Graphics
import java.awt.event.KeyEvent
import java.util.Locale
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * The files in scope on the Start page, loaded or only listed: how they are drawn, what is selected, and what stays
 * expanded and selected when the files are read again. Knows nothing of how they are read.
 */
internal class CodeFilesTree : Tree(DefaultMutableTreeNode("Files")) {
    init {
        isRootVisible = false
        showsRootHandles = true
        accessibleAs("Files in scope")
        followRowFocus()
        TreeSpeedSearch.installOn(this, true) { path ->
            when (val entry = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
                is CodeFile -> entry.path
                is ScopeFileEntry -> entry.path
                is FolderEntry -> entry.path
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
                    toolTipText = null
                    when (val entry = (value as? DefaultMutableTreeNode)?.userObject) {
                        is CodeFile -> {
                            val name = entry.path.substringAfterLast('/')
                            append("$name  [${entry.facts.joinToString(" · ")}]")
                            icon = FileTypeManager.getInstance().getFileTypeByFileName(name).icon ?: AllIcons.FileTypes.Any_type
                            toolTipText = entry.path
                        }
                        is ScopeFileEntry -> {
                            append(entry.name)
                            icon = FileTypeManager.getInstance().getFileTypeByFileName(entry.name).icon ?: AllIcons.FileTypes.Any_type
                            toolTipText = entry.path
                        }
                        is FolderEntry -> {
                            fun fmt(n: Int) = String.format(Locale.US, "%,d", n)
                            when {
                                entry.listedFiles > 0 -> {
                                    val label = if (entry.listedFiles == 1) "file" else "files"
                                    append(entry.name)
                                    append("  [${fmt(entry.listedFiles)} $label]", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                                    toolTipText = "${entry.path} — ${fmt(entry.listedFiles)} $label"
                                }
                                else -> {
                                    append(entry.name)
                                    toolTipText = entry.path
                                }
                            }
                            icon = AllIcons.Nodes.Folder
                        }
                        else -> append(value?.toString().orEmpty())
                    }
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

    /**
     * Shows the files below [root]: folders, then files, by path. Folders start folded; a reload keeps folders as the user
     * left them.
     */
    fun show(root: DefaultMutableTreeNode) {
        val oldRoot = model.root as DefaultMutableTreeNode
        val expanded =
            getExpandedDescendants(TreePath(oldRoot))
                ?.toList()
                .orEmpty()
                .mapNotNull { ((it.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? FolderEntry)?.path }
                .toSet()
        val selection =
            selectedUserObjects()
                .mapNotNull { entry ->
                    when (entry) {
                        is CodeFile -> entry.path
                        is ScopeFileEntry -> entry.path
                        is FolderEntry -> "${entry.path}/"
                        else -> null
                    }
                }.toSet()
        model = DefaultTreeModel(root)
        if (expanded.isNotEmpty() || selection.isNotEmpty()) {
            val selected = mutableListOf<TreePath>()

            fun restore(
                parent: DefaultMutableTreeNode,
                parentPath: TreePath,
            ) {
                for (i in 0 until parent.childCount) {
                    val child = parent.getChildAt(i) as DefaultMutableTreeNode
                    val childPath = parentPath.pathByAddingChild(child)
                    when (val entry = child.userObject) {
                        is FolderEntry -> {
                            if ("${entry.path}/" in selection) selected += childPath
                            if (entry.path in expanded) {
                                expandPath(childPath)
                                restore(child, childPath)
                            }
                        }
                        is CodeFile -> if (entry.path in selection) selected += childPath
                        is ScopeFileEntry -> if (entry.path in selection) selected += childPath
                    }
                }
            }
            restore(root, TreePath(root))
            selectionPaths = selected.toTypedArray()
        }
    }

    /** The project-relative paths of the files in the tree (loaded or listed), sorted. */
    fun listedPaths(): List<String> = listedPaths(model.root as DefaultMutableTreeNode)

    fun selectedFile(): CodeFile? = leadUserObject() as? CodeFile

    fun selectedFolder(): FolderEntry? = leadUserObject() as? FolderEntry

    fun selectedFilePath(): String? =
        when (val entry = leadUserObject()) {
            is CodeFile -> entry.path
            is ScopeFileEntry -> entry.path
            else -> null
        }

    /** The folder and extension of the single selected file, for excluding every file of that type in its folder. */
    fun selectedFileType(): Pair<String, String>? {
        val path = selectedFilePath()?.takeIf { selectionCount == 1 } ?: return null
        return folderAndExtension(path)
    }

    /** Every loaded file beneath the selected nodes; see [loadedPathsBeneath]. */
    fun selectedLoadedPaths(): List<String> = loadedPathsBeneath(selectedNodes())

    /** The selected files and folders with loaded files, as a new tab's fixed scope. */
    fun selectedEntries(): List<String> = loadedEntryPaths(selectedUserObjects())

    /** What the selected nodes stand for: a [CodeFile], [ScopeFileEntry] or [FolderEntry] each. */
    fun selectedUserObjects(): List<Any?> = selectedNodes().map { it.userObject }

    private fun selectedNodes(): List<DefaultMutableTreeNode> =
        selectionPaths.orEmpty().map { it.lastPathComponent as DefaultMutableTreeNode }

    private fun leadUserObject(): Any? = (lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject
}
