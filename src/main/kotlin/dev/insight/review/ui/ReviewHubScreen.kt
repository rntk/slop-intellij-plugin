package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.ReviewCanvasFile
import dev.insight.review.ReviewCanvasOwner
import dev.insight.review.ReviewVocabulary
import dev.insight.review.openReviewCanvas
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants

/**
 * A review panel's hub in the editor area, "Diff Review: Views": the review tabs strip, where each tab shows its scope and
 * the tiles of its views (see [ReviewTab]), with a New tab button above it. The tool window's stripe button and the Open
 * Diff/Code Review actions open this page; the side panel itself holds only the selected tab's chat.
 */
internal class ReviewHubScreen(
    private val project: Project,
    private val vocabulary: ReviewVocabulary,
    /** Adds a review tab for the whole source. */
    newTab: () -> Unit,
) : Disposable {
    private var disposed = false
    private val tabsHost = JPanel(BorderLayout())

    internal val newTabButton =
        JButton("New tab").apply {
            name = "review-hub-new-tab"
            toolTipText = vocabulary.newTabTooltip
            addActionListener { newTab() }
        }

    private val overviewText =
        JBTextArea().apply {
            name = "review-hub-summary-text"
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            isOpaque = false
            border = JBUI.Borders.empty(2, 0)
            font = JBFont.label()
        }

    /** The selected tab's summary of the whole source, beside the New tab button; hidden until there is one. */
    internal val overview =
        JBScrollPane(overviewText).apply {
            name = "review-hub-summary"
            border = null
            isOpaque = false
            viewport.isOpaque = false
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            preferredSize = JBUI.size(100, 72)
            isVisible = false
        }

    /** Shows [text], the selected tab's ready summary of the whole source; null or blank hides it. */
    fun showOverview(text: String?) {
        val shown = text?.trim()?.takeIf { it.isNotEmpty() }
        if (overviewText.text != (shown ?: "")) {
            overviewText.text = shown ?: ""
            overviewText.caretPosition = 0
        }
        if (overview.isVisible != (shown != null)) {
            overview.isVisible = shown != null
            page.revalidate()
            page.repaint()
        }
    }

    /** The page shown in the editor; internal for tests. */
    internal val page: JComponent =
        JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(20, 28)
            add(
                JPanel(VerticalLayout(JBUI.scale(10))).apply {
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
                    add(
                        JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
                            add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(newTabButton) }, BorderLayout.WEST)
                            add(overview, BorderLayout.CENTER)
                        },
                    )
                },
                BorderLayout.NORTH,
            )
            add(tabsHost, BorderLayout.CENTER)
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
    fun showTabs(tabs: JComponent) {
        tabsHost.removeAll()
        tabsHost.add(tabs, BorderLayout.CENTER)
        tabsHost.revalidate()
    }

    /** Shows the hub; [focus] moves the keyboard focus to it. */
    fun open(focus: Boolean = true) {
        if (!disposed) openReviewCanvas(project, file, focus)
    }

    override fun dispose() {
        disposed = true
        FileEditorManager.getInstance(project).closeFile(file)
        file.setValid(false)
    }
}
