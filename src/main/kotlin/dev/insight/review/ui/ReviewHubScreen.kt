package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.tabs.JBTabs
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.ReviewCanvasFile
import dev.insight.review.ReviewCanvasOwner
import dev.insight.review.ReviewVocabulary
import dev.insight.review.openReviewCanvas
import dev.insight.ui.CardChrome
import dev.insight.ui.UiMotion
import dev.insight.ui.keyboardReachable
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JLayeredPane
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.roundToInt

/**
 * A review panel's hub in the editor area, "Diff Review: Views": the review tabs strip, where each tab shows its scope and
 * the tiles of its views (see [ReviewTab]), with a "+" button in the tabs row to add a new tab. The tool window's stripe
 * button and the Open Diff/Code Review actions open this page; the side panel itself holds only the selected tab's chat.
 * Below the tabs, a Tools section opens the pages that do not depend on a tab's scope: the Report viewer, the saved canvas
 * sessions, and the API logs.
 */
internal class ReviewHubScreen(
    private val project: Project,
    private val vocabulary: ReviewVocabulary,
    /** Opens the Report viewer on the selected tab's canvas, adding a tab when there is none. */
    openReportViewer: () -> Unit,
    /** Adds a review tab for the whole source. */
    newTab: () -> Unit,
) : Disposable {
    private var disposed = false
    private var tabsView: JBTabs? = null
    private val tabsHost =
        object : JLayeredPane() {
            override fun getPreferredSize(): Dimension =
                tabsView?.component?.preferredSize ?: super.getPreferredSize()

            override fun getMinimumSize(): Dimension =
                tabsView?.component?.minimumSize ?: super.getMinimumSize()

            override fun doLayout() {
                val tabs = tabsView ?: return
                val comp = tabs.component
                comp.setBounds(0, 0, width, height)
                comp.doLayout()
                val btnSize = newTabButton.preferredSize
                val lastLabelRect =
                    tabs.tabs
                        .mapNotNull { tabs.getTabLabel(it) }
                        .filter { it.isVisible && it.width > 0 && it.parent != null }
                        .map { SwingUtilities.convertRectangle(it.parent, it.bounds, comp) }
                        .maxByOrNull { it.x + it.width }
                val x =
                    if (lastLabelRect != null) {
                        (lastLabelRect.x + lastLabelRect.width + JBUI.scale(4))
                            .coerceAtMost((width - btnSize.width).coerceAtLeast(0))
                    } else {
                        JBUI.scale(4)
                    }
                val y =
                    if (lastLabelRect != null) {
                        lastLabelRect.y + ((lastLabelRect.height - btnSize.height) / 2).coerceAtLeast(0)
                    } else {
                        JBUI.scale(4)
                    }
                newTabButton.setBounds(x, y, btnSize.width, btnSize.height)
            }
        }

    internal val newTabButton =
        JButton(AllIcons.General.Add).apply {
            name = "review-hub-new-tab"
            toolTipText = vocabulary.newTabTooltip
            accessibleContext.accessibleName = vocabulary.newTabTooltip
            putClientProperty("JButton.buttonType", "toolBarButton")
            isContentAreaFilled = false
            isBorderPainted = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            preferredSize = JBUI.size(24, 24)
            keyboardReachable()
            addActionListener { newTab() }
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

    /** The selected tab's summary of the whole source; hidden until there is one. */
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

    /** Shows [text], the selected tab's ready summary of the whole source; null or blank hides it. */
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

    /** The tiles of the pages that do not depend on a tab's scope; internal for tests. */
    internal val toolsGrid =
        ReviewTileGrid(
            listOf(
                ReviewTile(
                    REPORT_VIEWER_TOOL,
                    "Report viewer",
                    "Read Markdown or text files and agent reports with smart clickable project paths, line links, and context picker support",
                    openReportViewer,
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
                ) { WorkbenchToolPages.getInstance(project).openApiLogs() },
            ),
        )

    private val toolsSection =
        JPanel(VerticalLayout(JBUI.scale(6))).apply {
            name = "review-hub-tools"
            border = JBUI.Borders.emptyTop(16)
            add(JLabel("Tools").apply { font = JBFont.label().asBold().biggerOn(2f) })
            add(
                JLabel("Not tied to a tab's scope").apply {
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
            add(tabsHost, BorderLayout.CENTER)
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

    /** Puts the review tabs strip, [tabs], on the page; it has one parent, so the panel hands it over once. */
    fun showTabs(tabs: JBTabs) {
        tabsView = tabs
        tabsHost.removeAll()
        tabsHost.add(tabs.component, JLayeredPane.DEFAULT_LAYER as Any)
        tabsHost.add(newTabButton, JLayeredPane.PALETTE_LAYER as Any)
        tabsHost.revalidate()
        tabsHost.repaint()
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
