package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.ui.JBSplitter
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.ReviewCanvasFile
import dev.insight.review.ReviewCanvasOwner
import dev.insight.review.openReviewCanvas
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants

/** The id of the one review tool window, which holds the chats of the diff and the code review. */
internal const val REVIEW_TOOL_WINDOW = "Code Review"

/**
 * The review's Start page in the editor area, "Review: Start", where a reader picks the flow to work in: the diff to review on
 * the left, the code scope on the right, and the [ReviewToolsSection] below. Each column is a panel's [ReviewStartScreen],
 * whose Start button opens the hub of that review. The review tool window's stripe button opens this page.
 */
@Service(Service.Level.PROJECT)
internal class ReviewLauncher(
    private val project: Project,
) : Disposable {
    /** The flows the page offers, in column order. */
    enum class Side(
        val missing: String,
    ) {
        DIFF("Diff review is not available"),
        CODE("Code review is not available"),
    }

    private var disposed = false
    private val columns = linkedMapOf<Side, ReviewStartScreen>()
    private val reportViewers = mutableMapOf<Side, () -> Unit>()

    /** Chat activations of the review tool window in progress; showing the window for them must not open this page. */
    internal var chatActivations = 0

    private val splitter =
        JBSplitter(false, "insight.review.launcher.split", 0.5f).apply {
            setHonorComponentsMinimumSize(false)
            dividerWidth = JBUI.scale(8)
        }

    private val tools =
        ReviewToolsSection(
            project,
            this,
            openReportViewer = { (reportViewers[Side.CODE] ?: reportViewers[Side.DIFF])?.invoke() },
            compact = true,
        )

    /** The page shown in the editor; internal for tests. */
    internal val page: JComponent =
        JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            isFocusable = false
            accessibleContext.accessibleName = "Review Start"
            border = JBUI.Borders.empty(4, 6)
            add(splitter, BorderLayout.CENTER)
            add(tools.component, BorderLayout.SOUTH)
        }

    /** The tools of this page; internal for tests. */
    internal val toolTiles get() = tools.tiles

    val file =
        ReviewCanvasFile(
            object : ReviewCanvasOwner {
                override val canvas: JComponent get() = page
                override val isDisposed: Boolean get() = disposed
                override val canvasTitle: String = "Review"
                override val preferredFocusedComponent: JComponent?
                    get() = columns[Side.DIFF]?.continueButton ?: columns[Side.CODE]?.continueButton

                override fun canvasSelected() = Unit
            },
        ).apply { renameReview("Start") }

    init {
        layoutColumns()
    }

    /** Shows [start] as the [side] column until it is detached; [openReportViewer] opens the Report viewer on its review. */
    fun attach(
        side: Side,
        start: ReviewStartScreen,
        openReportViewer: () -> Unit,
    ) {
        columns[side] = start
        reportViewers[side] = openReportViewer
        layoutColumns()
    }

    /** Removes the [side] column, if [start] still shows there. */
    fun detach(
        side: Side,
        start: ReviewStartScreen,
    ) {
        if (columns[side] !== start) return
        columns.remove(side)
        reportViewers.remove(side)
        layoutColumns()
        if (columns.isEmpty()) close()
    }

    private fun layoutColumns() {
        fun column(side: Side) =
            columns[side]?.page ?: JLabel(side.missing, SwingConstants.CENTER).apply { foreground = UIUtil.getContextHelpForeground() }
        splitter.firstComponent = column(Side.DIFF)
        splitter.secondComponent = column(Side.CODE)
        splitter.revalidate()
        splitter.repaint()
    }

    /** Shows the Start page; [focus] moves the keyboard focus to it. */
    fun open(focus: Boolean = true) {
        if (!disposed && !project.isDisposed) openReviewCanvas(project, file, focus)
    }

    /** Closes the Start page, once a flow is chosen. */
    fun close() {
        if (!project.isDisposed) FileEditorManager.getInstance(project).closeFile(file)
    }

    override fun dispose() {
        disposed = true
        close()
        file.setValid(false)
    }

    companion object {
        fun getInstance(project: Project): ReviewLauncher = project.service()
    }
}
