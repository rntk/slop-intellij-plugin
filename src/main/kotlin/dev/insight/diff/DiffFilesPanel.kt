package dev.insight.diff

import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.review.ui.showReviewFileLoading
import java.awt.BorderLayout
import javax.swing.JLabel
import javax.swing.JPanel

/**
 * The changed files beside the untracked files to include, above the status line and the selection's action, on the Start
 * page below the diff.
 */
internal class DiffFilesPanel(
    private val changed: ChangedFilesTree,
    private val untracked: UntrackedFilesTree,
    status: JLabel,
    private val onRefresh: () -> Unit,
) : JPanel(BorderLayout(0, JBUI.scale(2))) {
    private val untrackedBlock =
        JPanel(BorderLayout(0, JBUI.scale(2))).apply {
            minimumSize = JBUI.size(200, 160)
            border = JBUI.Borders.emptyLeft(4)
            add(
                JLabel("Untracked · include in review").apply {
                    font = JBFont.label().asBold()
                    toolTipText = "Selection only includes a file in this review; it does not stage it in version control."
                },
                BorderLayout.NORTH,
            )
            add(JBScrollPane(untracked), BorderLayout.CENTER)
        }

    init {
        minimumSize = JBUI.size(280, 160)
        val files =
            JPanel(BorderLayout(0, JBUI.scale(2))).apply {
                minimumSize = JBUI.size(280, 160)
                add(JLabel("Tracked changes").apply { font = JBFont.label().asBold() }, BorderLayout.NORTH)
                add(JBScrollPane(changed), BorderLayout.CENTER)
            }
        add(
            OnePixelSplitter(false, 0.65f).apply {
                // Apply the proportion at layout time, including when the Start page first gets its editor size.
                firstComponent = files
                secondComponent = untrackedBlock
                setHonorComponentsMinimumSize(true)
            },
            BorderLayout.CENTER,
        )
        add(status, BorderLayout.SOUTH)
        showLoading(false)
    }

    fun showLoading(loading: Boolean) {
        changed.showReviewFileLoading(loading, InsightBundle.message("review.files.empty.tracked"), onRefresh)
        untracked.showReviewFileLoading(loading, InsightBundle.message("review.files.empty.untracked"), onRefresh)
    }

    /** Shows the files of [snapshot]; only a [workingTree] comparison has untracked files, of which [included] are checked. */
    fun showFiles(
        snapshot: ReviewSnapshot,
        workingTree: Boolean,
        included: Set<String>,
    ) {
        changed.showFiles(snapshot.files)
        untrackedBlock.isVisible = workingTree
        untracked.showFiles(snapshot.untracked, included)
    }
}
