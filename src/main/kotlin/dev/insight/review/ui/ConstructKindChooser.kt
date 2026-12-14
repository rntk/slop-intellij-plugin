package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.CheckboxTree
import com.intellij.ui.CheckboxTreeBase
import com.intellij.ui.CheckboxTreeListener
import com.intellij.ui.CheckedTreeNode
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.tree.TreeUtil
import dev.insight.review.errors.CategoryCheckState
import dev.insight.review.errors.ConstructCategory
import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.categoryCheckState
import dev.insight.review.errors.constructCategoryLabel
import dev.insight.review.errors.constructKindLabel
import dev.insight.review.errors.constructSelectionSummary
import dev.insight.review.errors.withCategory
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.SwingConstants

/**
 * Toolbar button that opens a checkbox tree of construct categories and kinds with scan counts. Category rows are
 * tri-state and toggle all their kinds. [onChange] fires once per user change with the new selection.
 */
internal class ConstructKindChooser(
    initial: Set<ErrorHandlingKind> = ErrorHandlingKind.DEFAULT_SELECTION,
    private val onChange: (Set<ErrorHandlingKind>) -> Unit,
) {
    var selection: Set<ErrorHandlingKind> = initial
        private set

    /** Occurrence counts per kind from the current scan; null while no scan is ready. */
    internal var counts: Map<ErrorHandlingKind, Int>? = null
        private set
    private var popup: JBPopup? = null
    private var liveTree: CheckboxTree? = null

    val button: JButton =
        JButton("Kinds: " + constructSelectionSummary(initial), AllIcons.General.ChevronDown).apply {
            name = "error-handling-kind-filter"
            horizontalTextPosition = SwingConstants.LEADING
            toolTipText = "Choose which constructs to show: error handling, control flow, resources, concurrency, comments"
            accessibleContext.accessibleName = "Constructs to show"
            addActionListener { showPopup() }
        }

    /** Replaces the selection without opening the popup, notifying [onChange] when it differs. */
    fun setSelection(kinds: Set<ErrorHandlingKind>) {
        if (kinds == selection) return
        selection = kinds.toSet()
        syncNodes()
        onChange(selection)
    }

    /** Updates the per-kind counts shown in the popup and button tooltip. */
    fun updateCounts(next: Map<ErrorHandlingKind, Int>?) {
        counts = next
        liveTree?.repaint()
        updateButton()
    }

    /** Builds the checkbox tree reflecting the current selection; exposed for tests. */
    internal fun createTree(): CheckboxTree {
        val root = CheckedTreeNode("root")
        for (category in ConstructCategory.entries) {
            val categoryNode = CheckedTreeNode(category)
            for (kind in category.kinds) categoryNode.add(CheckedTreeNode(kind))
            root.add(categoryNode)
        }
        // Propagation is handled here so one click yields one selection change.
        val policy = CheckboxTreeBase.CheckPolicy(false, false, false, false)
        val tree =
            CheckboxTree(Renderer(), root, policy).apply {
                name = "error-handling-kind-tree"
                isRootVisible = false
                showsRootHandles = true
                accessibleContext.accessibleName = "Construct kinds"
            }
        tree.addCheckboxTreeListener(
            object : CheckboxTreeListener {
                override fun nodeStateChanged(node: CheckedTreeNode) {
                    val next =
                        when (val obj = node.userObject) {
                            is ConstructCategory -> withCategory(selection, obj, node.isChecked)
                            is ErrorHandlingKind -> if (node.isChecked) selection + obj else selection - obj
                            else -> return
                        }
                    setSelection(next)
                }
            },
        )
        liveTree = tree
        syncNodes()
        TreeUtil.expandAll(tree)
        return tree
    }

    fun showPopup() {
        popup?.takeIf { it.isVisible }?.cancel()
        val tree = createTree()
        val content =
            JPanel(BorderLayout()).apply {
                add(JBScrollPane(tree).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
                add(
                    JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(10), JBUI.scale(4))).apply {
                        add(ActionLink("All") { setSelection(ErrorHandlingKind.entries.toSet()) })
                        add(ActionLink("None") { setSelection(emptySet()) })
                        add(ActionLink("Default") { setSelection(ErrorHandlingKind.DEFAULT_SELECTION) })
                    },
                    BorderLayout.SOUTH,
                )
            }
        popup =
            JBPopupFactory
                .getInstance()
                .createComponentPopupBuilder(content, tree)
                .setRequestFocus(true)
                .setFocusable(true)
                .setResizable(true)
                .setCancelOnClickOutside(true)
                .createPopup()
                .also { it.showUnderneathOf(button) }
    }

    fun dispose() {
        popup?.cancel()
        popup = null
        liveTree = null
    }

    /** Mirrors [selection] into the live tree's node flags without firing tree events. */
    private fun syncNodes() {
        updateButton()
        val tree = liveTree ?: return
        val root = tree.model.root as? CheckedTreeNode ?: return
        for (i in 0 until root.childCount) {
            val categoryNode = root.getChildAt(i) as? CheckedTreeNode ?: continue
            val category = categoryNode.userObject as? ConstructCategory ?: continue
            categoryNode.isChecked = categoryCheckState(category, selection) == CategoryCheckState.CHECKED
            for (j in 0 until categoryNode.childCount) {
                val kindNode = categoryNode.getChildAt(j) as? CheckedTreeNode ?: continue
                kindNode.isChecked = kindNode.userObject in selection
            }
        }
        tree.repaint()
    }

    private fun updateButton() {
        button.text = "Kinds: " + constructSelectionSummary(selection)
        val shown = counts?.let { c -> selection.sumOf { c[it] ?: 0 } }
        button.toolTipText = "Choose which constructs to show" + (shown?.let { " ($it occurrences selected)" } ?: "")
    }

    private inner class Renderer : CheckboxTree.CheckboxTreeCellRenderer() {
        override fun customizeRenderer(
            tree: JTree,
            value: Any?,
            selected: Boolean,
            expanded: Boolean,
            leaf: Boolean,
            row: Int,
            hasFocus: Boolean,
        ) {
            val node = value as? CheckedTreeNode ?: return
            val c = counts.orEmpty()
            when (val obj = node.userObject) {
                is ConstructCategory ->
                    textRenderer.append(
                        if (counts == null) obj.label else constructCategoryLabel(obj, c),
                        SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES,
                    )
                is ErrorHandlingKind -> {
                    textRenderer.icon = iconForKind(obj)
                    val empty = counts != null && (c[obj] ?: 0) == 0
                    textRenderer.append(
                        if (counts == null) obj.label else constructKindLabel(obj, c),
                        if (empty) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES,
                    )
                }
            }
        }
    }
}

/** Platform icon for a construct kind, shared by the occurrence tree and the kind chooser. */
internal fun iconForKind(kind: ErrorHandlingKind) =
    when (kind) {
        ErrorHandlingKind.TRY_CATCH -> AllIcons.Nodes.ExceptionClass
        ErrorHandlingKind.THROW_RAISE -> AllIcons.General.Warning
        ErrorHandlingKind.PANIC_RECOVER -> AllIcons.General.Error
        ErrorHandlingKind.ERROR_CHECK -> AllIcons.Actions.Checked
        ErrorHandlingKind.RESULT_OPTION -> AllIcons.Nodes.Type
        ErrorHandlingKind.ASSERTION -> AllIcons.General.InspectionsOK
        ErrorHandlingKind.FALLBACK -> AllIcons.Actions.Undo
        ErrorHandlingKind.CONDITION -> AllIcons.Vcs.Branch
        ErrorHandlingKind.SWITCH -> AllIcons.Nodes.Enum
        ErrorHandlingKind.LOOP -> AllIcons.Actions.Refresh
        ErrorHandlingKind.RETURN -> AllIcons.Actions.StepOut
        ErrorHandlingKind.JUMP -> AllIcons.Actions.TraceOver
        ErrorHandlingKind.RESOURCE_SCOPE -> AllIcons.Actions.MenuOpen
        ErrorHandlingKind.ASYNC_AWAIT -> AllIcons.Actions.StopWatch
        ErrorHandlingKind.SPAWN_LOCK -> AllIcons.Nodes.Locked
        ErrorHandlingKind.COMMENT -> AllIcons.General.Note
        ErrorHandlingKind.DOC_COMMENT -> AllIcons.Toolwindows.Documentation
        ErrorHandlingKind.IMPORTANT -> AllIcons.General.ExclMark
        ErrorHandlingKind.STACKING -> AllIcons.Actions.GroupBy
        ErrorHandlingKind.CUSTOM_PROPERTY -> AllIcons.Nodes.Variable
        ErrorHandlingKind.ID_SELECTOR -> AllIcons.Nodes.Tag
        ErrorHandlingKind.VENDOR_PREFIX -> AllIcons.Nodes.Plugin
        ErrorHandlingKind.ANIMATION -> AllIcons.Actions.Execute
    }
