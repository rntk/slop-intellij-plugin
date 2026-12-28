package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import dev.insight.review.constructs.ConstructDirectoryNode
import dev.insight.review.constructs.ConstructFileNode
import dev.insight.review.constructs.ConstructRange
import java.awt.Color
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode

/** Draws the rows of [ConstructBrowseTree]. */
internal class ConstructTreeRenderer(
    private val isDiff: () -> Boolean,
    private val isScoring: (Pair<String, ConstructRange>) -> Boolean,
    private val scoringFailure: (Pair<String, ConstructRange>) -> String?,
) : ColoredTreeCellRenderer() {
    override fun customizeCellRenderer(
        tree: JTree,
        value: Any?,
        selected: Boolean,
        expanded: Boolean,
        leaf: Boolean,
        row: Int,
        hasFocus: Boolean,
    ) {
        val node = value as? DefaultMutableTreeNode ?: return
        when (val obj = node.userObject) {
            is ConstructDirectoryNode -> {
                icon = AllIcons.Nodes.Folder
                append(obj.label, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                append("  ${obj.rangeCount}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
            is ConstructFileNode -> {
                icon = FileTypeManager.getInstance().getFileTypeByFileName(obj.label).icon
                append(obj.label, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                append("  ${obj.rangeCount}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
            is ConstructRangeItem -> {
                icon = iconForKind(obj.range.kind)
                val key = obj.file.path to obj.range
                val scoreFailure = scoringFailure(key)
                when {
                    obj.score != null -> append("${(obj.score * 100).toInt()}%  ", SCORE_ATTRIBUTES)
                    isScoring(key) -> append("scoring…  ", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                    scoreFailure != null -> {
                        append("score failed  ", SimpleTextAttributes.ERROR_ATTRIBUTES)
                        toolTipText = scoreFailure
                    }
                }
                if (obj.showPath) append("${obj.file.path.substringAfterLast('/')}:", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                append(formatLineSpan(obj.range), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                append(" [${obj.range.label}]", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                if (isDiff() && obj.range.inDiff) {
                    append(" [diff]", DIFF_TAG_ATTRIBUTES)
                }
                if (obj.range.summary.isNotEmpty()) {
                    append("  ${obj.range.summary}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
            }
        }
    }

    private companion object {
        private val SCORE_ATTRIBUTES =
            SimpleTextAttributes(
                SimpleTextAttributes.STYLE_BOLD,
                JBColor(Color(0x1E, 0x5A, 0xA8), Color(0x6F, 0xA8, 0xE8)),
            )

        private val DIFF_TAG_ATTRIBUTES =
            SimpleTextAttributes(
                SimpleTextAttributes.STYLE_BOLD,
                JBColor(Color(0x2E, 0x7D, 0x32), Color(0x6A, 0xBF, 0x69)),
            )
    }
}

/** `L3`, or `L3–7` for a range over several lines. */
internal fun formatLineSpan(range: ConstructRange): String =
    if (range.startLine == range.endLine) "L${range.startLine}" else "L${range.startLine}–${range.endLine}"
