package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.review.ReviewCanvasFile
import dev.insight.review.ReviewCanvasOwner
import dev.insight.review.ReviewVocabulary
import dev.insight.review.openReviewCanvas
import dev.insight.settings.ChatSettings
import dev.insight.ui.CardChrome
import dev.insight.ui.UiMotion
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.roundToInt

/**
 * A review panel's hub in the editor area, "Diff Review: Views": the review's scope and the tiles of its views (see
 * [ReviewWorkspace]). The tool window's stripe button and the Open Diff/Code Review actions open this page; the side panel itself
 * holds only the review's chat. Below the tiles, a Tools section opens pages that do not depend on the review's source:
 * the Report viewer, the saved canvas sessions, and the API logs.
 */
internal class ReviewHubScreen(
    private val project: Project,
    private val vocabulary: ReviewVocabulary,
    /** Opens the Report viewer on the review canvas. */
    openReportViewer: () -> Unit,
) : Disposable {
    private var disposed = false
    private val settings = ChatSettings.getInstance()

    /** Holds the review's scope line and tiles; see [showReview]. */
    private val reviewHost = JPanel(BorderLayout())

    internal val apiLogsRecordCheckBox =
        JBCheckBox(InsightBundle.message("review.hub.apilog.record"), settings.recordApiTraffic).apply {
            name = "review-hub-api-logs-record"
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR)
            toolTipText = InsightBundle.message("settings.apilog.record.comment")
            addActionListener { settings.recordApiTraffic = isSelected }
        }

    init {
        settings.onRecordApiTrafficChanged(this) { enabled ->
            val sync = {
                if (!disposed && apiLogsRecordCheckBox.isSelected != enabled) {
                    apiLogsRecordCheckBox.isSelected = enabled
                }
            }
            if (SwingUtilities.isEventDispatchThread()) sync() else SwingUtilities.invokeLater(sync)
        }
    }

    private val overviewText =
        JBTextArea().apply {
            name = "review-hub-summary-text"
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            isOpaque = false
            border = JBUI.Borders.empty(8, 12)
            font = JBFont.label().let { it.deriveFont(it.size2D * 1.15f) }
        }

    private val overviewTargetHeight get() = JBUI.scale(92)
    private var overviewAnimStart = 0L
    private var overviewFromHeight = 0
    private var overviewToHeight = 0
    private val overviewTimer =
        Timer(16) {
            val elapsed = (System.nanoTime() - overviewAnimStart).toDouble() / 180_000_000.0
            val t = UiMotion.easeOutCubic(elapsed)
            val h = (overviewFromHeight + (overviewToHeight - overviewFromHeight) * t).roundToInt()
            overview.preferredSize = Dimension(overview.preferredSize.width, h)
            if (elapsed >= 1.0) {
                stopOverviewTimer()
                if (overviewToHeight == 0) overview.isVisible = false
            }
            page.revalidate()
            page.repaint()
        }.apply { isCoalesce = true }

    private fun stopOverviewTimer() {
        if (overviewTimer.isRunning) overviewTimer.stop()
    }

    /** The review's summary of the whole source; hidden until there is one. */
    internal val overview =
        JBScrollPane(overviewText).apply {
            name = "review-hub-summary"
            border = CardChrome.cardBorder(focused = false)
            background = CardChrome.ELEVATED_BACKGROUND
            isOpaque = true
            viewport.isOpaque = false
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            preferredSize = JBUI.size(100, 92)
            isVisible = false
        }

    /** Shows [text], the review's ready summary of the whole source; null or blank hides it. */
    fun showOverview(text: String?) {
        val shown = text?.trim()?.takeIf { it.isNotEmpty() }
        if (overviewText.text != (shown ?: "")) {
            overviewText.text = shown ?: ""
            overviewText.caretPosition = 0
        }
        val wantVisible = shown != null
        val targetH = if (wantVisible) overviewTargetHeight else 0
        if (UiMotion.isReducedMotionEnabled() || !page.isShowing) {
            stopOverviewTimer()
            overview.preferredSize = Dimension(overview.preferredSize.width, overviewTargetHeight)
            if (overview.isVisible != wantVisible) {
                overview.isVisible = wantVisible
                page.revalidate()
                page.repaint()
            }
            return
        }
        if (overview.isVisible == wantVisible && !overviewTimer.isRunning) return
        if (wantVisible && !overview.isVisible) {
            overview.preferredSize = Dimension(overview.preferredSize.width, 0)
            overview.isVisible = true
        }
        overviewFromHeight = overview.preferredSize.height
        overviewToHeight = targetH
        overviewAnimStart = System.nanoTime()
        if (!overviewTimer.isRunning) overviewTimer.start()
    }

    /** The tiles of the pages that do not depend on the review's source; internal for tests. */
    internal val toolsGrid =
        ReviewTileGrid(
            listOf(
                ReviewTile(
                    REPORT_VIEWER_TOOL,
                    "Report viewer",
                    "Read Markdown or text files and agent reports with smart clickable project paths, line links, and context picker support",
                    open = openReportViewer,
                ),
                ReviewTile(
                    CANVAS_SESSIONS_TOOL,
                    "Canvas sessions",
                    "Browse, search, and reopen the saved canvas sessions of this project",
                ) { WorkbenchToolPages.getInstance(project).openCanvasSessions() },
                ReviewTile(
                    API_LOGS_TOOL,
                    "API logs",
                    "Inspect the raw request and response traffic of the LLM and Decisions APIs",
                    footer = apiLogsRecordCheckBox,
                ) { WorkbenchToolPages.getInstance(project).openApiLogs() },
            ),
        )

    private val toolsSection =
        JPanel(VerticalLayout(JBUI.scale(6))).apply {
            name = "review-hub-tools"
            border = JBUI.Borders.emptyTop(16)
            add(JLabel("Tools").apply { font = JBFont.label().asBold().biggerOn(2f) })
            add(
                JLabel("Not tied to the review's source").apply {
                    font = JBFont.label()
                    foreground = UIUtil.getContextHelpForeground()
                },
            )
            add(toolsGrid)
        }

    /** The page shown in the editor; internal for tests. */
    internal val page: JComponent =
        JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(20, 28)
            add(
                object : JPanel(VerticalLayout(JBUI.scale(10))) {
                    override fun doLayout() {
                        super.doLayout()
                        if (overview.isVisible) {
                            overview.setSize((overview.width * 0.8).roundToInt(), overview.height)
                        }
                    }
                }.apply {
                    border = JBUI.Borders.emptyBottom(12)
                    add(JLabel(vocabulary.hubHeading).apply { font = JBFont.label().asBold().biggerOn(4f) })
                    add(
                        JBTextArea(vocabulary.hubHint).apply {
                            isEditable = false
                            isFocusable = false
                            lineWrap = true
                            wrapStyleWord = true
                            isOpaque = false
                            border = null
                            font = JBFont.label()
                            foreground = UIUtil.getContextHelpForeground()
                        },
                    )
                    add(overview)
                },
                BorderLayout.NORTH,
            )
            add(reviewHost, BorderLayout.CENTER)
            add(toolsSection, BorderLayout.SOUTH)
        }

    val file =
        ReviewCanvasFile(
            object : ReviewCanvasOwner {
                override val canvas: JComponent get() = page
                override val isDisposed: Boolean get() = disposed
                override val canvasTitle: String = vocabulary.canvasTitle

                override fun canvasSelected() = Unit
            },
        ).apply { renameReview("Views") }

    /** Puts the review's controls, [review], on the page; a component has one parent, so the panel hands it over once. */
    fun showReview(review: JComponent) {
        reviewHost.removeAll()
        reviewHost.add(review, BorderLayout.CENTER)
        reviewHost.revalidate()
        reviewHost.repaint()
    }

    /** Shows the hub; [focus] moves the keyboard focus to it. */
    fun open(focus: Boolean = true) {
        if (!disposed) openReviewCanvas(project, file, focus)
    }

    override fun dispose() {
        disposed = true
        stopOverviewTimer()
        FileEditorManager.getInstance(project).closeFile(file)
        file.setValid(false)
    }
}

/** The ids of the hub's Tools tiles. */
internal const val REPORT_VIEWER_TOOL = "tool-report-viewer"
internal const val CANVAS_SESSIONS_TOOL = "tool-canvas-sessions"
internal const val API_LOGS_TOOL = "tool-api-logs"
