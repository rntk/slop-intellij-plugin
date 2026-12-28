package dev.insight.settings.prompts

import com.intellij.icons.AllIcons
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.tree.TreeUtil
import dev.insight.InsightBundle
import dev.insight.prompts.PromptPipeline
import dev.insight.ui.accessibleAs
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

/** The pipelines of [model] by group, with marks for customized ones and for texts that need attention. */
internal class PromptTree(
    private val model: PromptSettingsModel,
) : Tree(DefaultTreeModel(DefaultMutableTreeNode())) {
    init {
        isRootVisible = false
        setShowsRootHandles(true)
        getSelectionModel().selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        emptyText.text = InsightBundle.message("settings.prompts.tree.empty")
        accessibleAs(InsightBundle.message("settings.prompts.tree"))
        // A plain assignment would write the protected field of JTree, unnoticed by its UI.
        setCellRenderer(Renderer())
        filter("")
    }

    val selectedPipeline: PromptPipeline?
        get() = (selectionPath?.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? PromptPipeline

    /** Lists the pipelines that match [query]. Keeps the selection, or else selects the first match. */
    fun filter(query: String) {
        val selected = selectedPipeline
        val root = DefaultMutableTreeNode()
        val matches = model.catalog.pipelines.filter { it.matches(query) }
        for ((group, pipelines) in matches.groupBy { it.group }) {
            root.add(DefaultMutableTreeNode(group).apply { pipelines.forEach { add(DefaultMutableTreeNode(it)) } })
        }
        (getModel() as DefaultTreeModel).setRoot(root)
        TreeUtil.expandAll(this)
        val nodes = pipelineNodes()
        (nodes.firstOrNull { it.userObject == selected } ?: nodes.firstOrNull())?.let(::selectNode)
    }

    fun select(pipeline: PromptPipeline) {
        pipelineNodes().firstOrNull { it.userObject == pipeline }?.let(::selectNode)
    }

    /** Marks can change the width of any row, since pipelines share parts. */
    fun marksChanged() = pipelineNodes().forEach((getModel() as DefaultTreeModel)::nodeChanged)

    private fun selectNode(node: DefaultMutableTreeNode) {
        val path = TreePath(node.path)
        selectionPath = path
        scrollPathToVisible(path)
    }

    private fun pipelineNodes(): List<DefaultMutableTreeNode> =
        TreeUtil.treeNodeTraverser(getModel().root as DefaultMutableTreeNode).filterIsInstance<DefaultMutableTreeNode>().filter {
            it.userObject is PromptPipeline
        }

    private inner class Renderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(
            tree: JTree,
            value: Any?,
            selected: Boolean,
            expanded: Boolean,
            leaf: Boolean,
            row: Int,
            hasFocus: Boolean,
        ) {
            val pipeline =
                when (val content = (value as? DefaultMutableTreeNode)?.userObject) {
                    is PromptPipeline -> content
                    else -> return append(content?.toString().orEmpty(), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                }
            append(pipeline.title)
            append("  ${apiLabel(pipeline.api)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            // An icon on the left would indent only the marked rows.
            isIconOnTheRight = true
            if (model.hasProblems(pipeline)) {
                icon = AllIcons.General.Error
                append(InsightBundle.message("settings.prompts.tree.invalid"), SimpleTextAttributes.ERROR_ATTRIBUTES)
            } else if (model.defaultChanged(pipeline)) {
                icon = AllIcons.General.Warning
                append(InsightBundle.message("settings.prompts.tree.default.changed"), SimpleTextAttributes.GRAYED_ATTRIBUTES)
            } else if (model.isCustomized(pipeline)) {
                append(InsightBundle.message("settings.prompts.tree.customized"), SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
    }
}
