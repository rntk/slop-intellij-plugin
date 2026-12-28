package dev.insight.codereview

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.ui.ListSpeedSearch
import com.intellij.ui.PopupHandler
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ReviewDestination
import dev.insight.context.prepareContextPicker
import dev.insight.model.SkippedFile
import dev.insight.ui.accessibleAs
import dev.insight.ui.followRowFocus
import dev.insight.ui.paintFocusRing
import dev.insight.ui.paintRowFocus
import java.awt.BorderLayout
import java.awt.Graphics
import java.awt.Point
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * The files last given to [show] as left out of the review, with the reason: a line that says how many and folds out their
 * list, hidden while there are none. The count and a right-click's file come from those same files, not from the review's
 * current snapshot, so they always match the rows. A right-click offers a listed file as context.
 */
internal class SkippedFilesPanel(
    private val project: Project,
    private val destinations: () -> Map<ReviewDestination, () -> Unit>,
) : JPanel(BorderLayout()) {
    private val rows = DefaultListModel<String>()

    /** The files last passed to [show]; the rows, the count and the context menu all follow them. */
    private var listed: List<SkippedFile> = emptyList()
    private val list =
        object : JBList<String>(rows) {
            override fun paintComponent(g: Graphics) {
                super.paintComponent(g)
                paintRowFocus(g)
            }
        }.apply {
            emptyText.text = "No skipped files"
            accessibleAs("Skipped files")
            followRowFocus()
        }
    private val scroll =
        JBScrollPane(list).apply {
            preferredSize = JBUI.size(200, 90)
            isVisible = false
        }
    private val toggle =
        object : JButton() {
            // Without a painted border the look and feel shows no focus.
            override fun paintComponent(g: Graphics) {
                super.paintComponent(g)
                paintFocusRing(g, this, 4)
            }
        }.apply {
            isBorderPainted = false
            isContentAreaFilled = false
            horizontalAlignment = SwingConstants.LEFT
            toolTipText = "Files left out of the review, with the reason"
            addActionListener {
                scroll.isVisible = !scroll.isVisible
                updateToggle()
                revalidate()
            }
        }

    init {
        add(toggle, BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)
        isVisible = false
        ListSpeedSearch.installOn(list)
        PopupHandler.installPopupMenu(
            list,
            DefaultActionGroup(
                object : DumbAwareAction(InsightBundle.message("action.Insight.PickContext.text")) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT

                    private fun selected() = skippedFileAtRow(listed, listedRows(), list.selectedIndex)

                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabledAndVisible = selected() != null
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        val file = selected() ?: return
                        val anchor =
                            list.getCellBounds(list.selectedIndex, list.selectedIndex)?.let {
                                RelativePoint(list, Point(it.x + minOf(it.width, JBUI.scale(24)), it.y + it.height))
                            } ?: RelativePoint.getCenterOf(list)
                        prepareContextPicker(project, list, anchor) {
                            skippedFilePick(
                                project,
                                file,
                                ContextData().also { data ->
                                    data.put(ContextKeys.REVIEW_DESTINATIONS, destinations())
                                },
                            )
                        }
                    }
                },
            ),
            "Insight.CodeReviewSkipped",
        )
        // A right-click picks the row under the pointer first, as the tree does.
        list.addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = select(e)

                override fun mouseReleased(e: MouseEvent) = select(e)

                private fun select(e: MouseEvent) {
                    if (!e.isPopupTrigger) return
                    val index = list.locationToIndex(e.point)
                    if (index >= 0 && list.getCellBounds(index, index)?.contains(e.point) == true) list.selectedIndex = index
                }
            },
        )
    }

    /**
     * Lists [files] and counts them, replacing what was shown before. While the scope is only listed there are none, which
     * hides the panel.
     */
    fun show(files: List<SkippedFile>) {
        listed = files
        rows.clear()
        skippedListing(files, files.size, MAX_LISTED_SKIPPED).forEach(rows::addElement)
        isVisible = files.isNotEmpty()
        updateToggle()
    }

    private fun listedRows(): List<String> = (0 until rows.size()).map(rows::get)

    private fun updateToggle() {
        toggle.text = skippedToggleText(listed.size)
        toggle.icon = if (scroll.isVisible) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight
    }

    private companion object {
        const val MAX_LISTED_SKIPPED = 500
    }
}
