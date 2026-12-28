package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.JBPopupMenu
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.ReviewVocabulary
import dev.insight.ui.CardChrome
import dev.insight.ui.UiMotion
import dev.insight.ui.accessibleAs
import dev.insight.ui.firstFocus
import dev.insight.ui.focusOnBackgroundPress
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.keyboardReachable
import dev.insight.ui.paintFocusRing
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.ScrollPaneConstants
import javax.swing.SwingConstants
import javax.swing.Timer
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener
import kotlin.math.roundToInt

/**
 * A review panel's hub in the editor area, "Diff Review: Views": the review's scope and the tiles of its views (see
 * [ReviewWorkspace]). The Start page's Start buttons and the Open Diff/Code Review actions open this page; the side panel
 * holds only the review's chat. Below the tiles, the [ReviewToolsSection] opens pages that do not depend on the review's source.
 */
internal class ReviewHubScreen(
    private val project: Project,
    private val vocabulary: ReviewVocabulary,
    /** Opens the Report viewer on the review canvas. */
    openReportViewer: () -> Unit,
    /** Removes the notes, cards and views from the canvas; summaries and topics are kept. */
    private val onClearCanvas: () -> Unit = {},
) : Disposable {
    private var disposed = false
    private var actionsMenuOpen = false

    /** Holds the review's scope line and tiles; see [showReview]. */
    private val reviewHost = JPanel(BorderLayout())
    private var reviewTileGrid: ReviewTileGrid? = null

    /** The Tools section below the tiles; the Start page shows one too. */
    private val tools = ReviewToolsSection(project, this, openReportViewer)

    internal val apiLogsRecordCheckBox get() = tools.apiLogsRecordCheckBox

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
                if (overviewToHeight == 0) overviewRow.isVisible = false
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
            accessibleContext.accessibleName = "Review summary"
            overviewText.accessibleContext.accessibleName = "Review summary"
            border = CardChrome.cardBorder(focused = false)
            background = CardChrome.ELEVATED_BACKGROUND
            isOpaque = true
            viewport.isOpaque = false
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            preferredSize = JBUI.size(100, 92)
        }

    private val overviewRow =
        object : JPanel(null) {
            override fun getPreferredSize(): Dimension = overview.preferredSize

            override fun doLayout() {
                overview.setBounds(0, 0, (width * 0.8).roundToInt(), height)
            }
        }.apply {
            isFocusable = false
            isOpaque = false
            isVisible = false
            add(overview)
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
            if (overviewRow.isVisible != wantVisible) {
                overviewRow.isVisible = wantVisible
                page.revalidate()
                page.repaint()
            }
            return
        }
        if (overviewRow.isVisible == wantVisible && !overviewTimer.isRunning) return
        if (wantVisible && !overviewRow.isVisible) {
            overview.preferredSize = Dimension(overview.preferredSize.width, 0)
            overviewRow.isVisible = true
        }
        overviewFromHeight = overview.preferredSize.height
        overviewToHeight = targetH
        overviewAnimStart = System.nanoTime()
        if (!overviewTimer.isRunning) overviewTimer.start()
    }

    /** The tiles of the pages that do not depend on the review's source; internal for tests. */
    internal val toolsGrid get() = tools.grid

    /** Builds the hub header's overflow menu; internal for tests. */
    internal fun actionsMenu(): JPopupMenu =
        JBPopupMenu().apply {
            add(
                JMenuItem("Clear canvas").apply {
                    name = "review-hub-clear-canvas"
                    toolTipText = "Remove the notes, cards and views from the canvas; summaries and topics are kept"
                    addActionListener { onClearCanvas() }
                },
            )
        }

    /** Overflow button beside the hub heading; opens [actionsMenu]. */
    internal val actionsButton: JButton =
        object : JButton(AllIcons.Actions.More) {
            override fun getPreferredSize(): Dimension = JBUI.size(26, 26)

            override fun getMinimumSize(): Dimension = preferredSize

            override fun paintComponent(g: Graphics) {
                val pressed = isEnabled && model.isPressed && model.isArmed
                val hovered = isEnabled && (model.isRollover || actionsMenuOpen)
                if (pressed || hovered) {
                    val g2 = g.create() as Graphics2D
                    try {
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                        val arc = JBUI.scale(6).toDouble()
                        g2.color =
                            if (pressed) {
                                JBUI.CurrentTheme.ActionButton.pressedBackground()
                            } else {
                                JBUI.CurrentTheme.ActionButton.hoverBackground()
                            }
                        g2.fill(RoundRectangle2D.Double(0.0, 0.0, width.toDouble(), height.toDouble(), arc, arc))
                    } finally {
                        g2.dispose()
                    }
                }
                icon?.let { it.paintIcon(this, g, (width - it.iconWidth) / 2, (height - it.iconHeight) / 2) }
                paintFocusRing(g, this, arc = 6)
            }
        }.apply {
            name = "review-hub-actions"
            toolTipText = "More actions"
            accessibleAs("More actions")
            keyboardReachable()
            isOpaque = false
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = false
            isRolloverEnabled = true
            margin = JBUI.emptyInsets()
            border = JBUI.Borders.empty()
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addActionListener {
                if (!isShowing) return@addActionListener
                val menu = actionsMenu()
                menu.addPopupMenuListener(
                    object : PopupMenuListener {
                        override fun popupMenuWillBecomeVisible(e: PopupMenuEvent) {
                            actionsMenuOpen = true
                            repaint()
                        }

                        override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent) {
                            actionsMenuOpen = false
                            repaint()
                        }

                        override fun popupMenuCanceled(e: PopupMenuEvent) {
                            actionsMenuOpen = false
                            repaint()
                        }
                    },
                )
                menu.show(this, 0, height)
            }
        }

    /** The page shown in the editor; internal for tests. */
    internal val page: JComponent =
        JPanel(BorderLayout()).apply {
            isFocusable = false
            accessibleContext.accessibleName = vocabulary.hubHeading
            border = JBUI.Borders.empty(20, 28)
            add(
                JPanel(VerticalLayout(10)).apply {
                    border = JBUI.Borders.emptyBottom(12)
                    add(
                        JPanel(HorizontalLayout(JBUI.scale(6), SwingConstants.CENTER)).apply {
                            isOpaque = false
                            add(JLabel(vocabulary.hubHeading).apply { font = JBFont.label().asBold().biggerOn(4f) })
                            add(actionsButton)
                        },
                    )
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
                            focusOnBackgroundPress(page = { page })
                        },
                    )
                    add(overviewRow)
                },
                BorderLayout.NORTH,
            )
            add(reviewHost, BorderLayout.CENTER)
            add(tools.component, BorderLayout.SOUTH)
            firstFocus { preferredFocusTarget() }
            focusOnBackgroundPress()
        }

    private fun preferredFocusTarget(): JComponent? = reviewTileGrid?.preferredFocusTarget() ?: toolsGrid.preferredFocusTarget()

    val file =
        ReviewCanvasFile(
            object : ReviewCanvasOwner {
                override val canvas: JComponent get() = page
                override val isDisposed: Boolean get() = disposed
                override val canvasTitle: String = vocabulary.canvasTitle
                override val preferredFocusedComponent: JComponent?
                    get() = preferredFocusTarget()

                override fun canvasSelected() = Unit
            },
        ).apply { renameReview("Views") }

    /** Puts the review's controls, [review], on the page; a component has one parent, so the panel hands it over once. */
    fun showReview(review: JComponent) {
        reviewTileGrid?.onMovePastBottom = null
        keepFocusWithin(reviewHost) {
            reviewHost.removeAll()
            reviewHost.add(review, BorderLayout.CENTER)
        }
        reviewTileGrid = UIUtil.findComponentOfType(review, ReviewTileGrid::class.java)
        reviewTileGrid?.onMovePastBottom = { centerX -> toolsGrid.focusColumnNearest(centerX, fromTop = true) }
        toolsGrid.onMovePastTop = { centerX -> reviewTileGrid?.focusColumnNearest(centerX, fromTop = false) ?: false }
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
