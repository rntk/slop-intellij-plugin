package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.ui.ContextHelpLabel
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewVocabulary
import dev.insight.settings.PreferenceKeys
import dev.insight.ui.RevealFocusOnTab
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import java.beans.PropertyChangeListener
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JViewport
import javax.swing.Scrollable
import javax.swing.SwingConstants
import kotlin.math.max

/** The title and hint of a review's files on the Start page. */
internal class ReviewStartText(
    val files: String,
    val filesHint: String,
)

/**
 * A review panel's part of the shared Start page ([ReviewLauncher]). The page's left column lists the [sources] of every panel;
 * this is the right column while one of this panel's sources is picked: its files, and the pipelines to generate. Starting
 * [proceed]s with the checked pipelines, which run in the background, and closes the Start page.
 */
internal class ReviewStartScreen(
    private val project: Project,
    vocabulary: ReviewVocabulary,
    wording: ReviewStartText,
    val sources: ReviewStartSources,
    files: JComponent,
    /** What the current source holds, or why it could not be read; the list repeats it beside the source. */
    val status: JLabel,
    /** The pipelines that can be scheduled from this page, in their run order. */
    pipelines: List<ReviewPipeline> = emptyList(),
    /** Opens the Report viewer on the review canvas, from the Start page's Tools. */
    openReportViewer: () -> Unit = {},
    private val proceed: (Set<ReviewPipeline>) -> Unit,
) : Disposable {
    private var disposed = false
    private val launcher = ReviewLauncher.getInstance(project)
    private val side = if (vocabulary === ReviewVocabulary.DIFF) ReviewLauncher.Side.DIFF else ReviewLauncher.Side.CODE
    private val preferences = PropertiesComponent.getInstance(project)
    private val pipelinesKey = PreferenceKeys.startPipelines(vocabulary.canvasTitle)

    /** The checkbox of each pipeline; internal for tests. */
    internal val pipelineBoxes: Map<ReviewPipeline, JCheckBox> =
        ReviewPipeline.parse(preferences.getValue(pipelinesKey)).let { saved ->
            pipelines.associateWith { pipeline ->
                JBCheckBox(pipeline.label, pipeline in saved).apply {
                    name = "review-start-pipeline-${pipeline.name.lowercase()}"
                    isOpaque = false
                    toolTipText = pipeline.tooltip
                    addActionListener { pipelinesChanged() }
                }
            }
        }

    /** The checked pipelines, in run order. */
    val selectedPipelines: Set<ReviewPipeline> get() = pipelineBoxes.filterValues { it.isSelected }.keys
    internal val toggleAllButton =
        JButton().apply {
            name = "review-start-toggle-all"
            addActionListener {
                val select = pipelineBoxes.values.any { !it.isSelected }
                pipelineBoxes.values.forEach { it.isSelected = select }
                pipelinesChanged()
            }
        }

    /** What the primary action does with the current choice. */
    private val summary = wrappedText("", small = true)

    init {
        updatePipelineControls()
    }

    /** Starts the review of the current source with the checked pipelines. */
    fun start() {
        launcher.remember(sources)
        // Closed first: a source that fails to load while the hub opens brings the page back.
        launcher.close()
        proceed(selectedPipelines)
    }

    private fun pipelinesChanged() {
        updatePipelineControls()
        launcher.update()
        preferences.setValue(pipelinesKey, ReviewPipeline.format(selectedPipelines), "")
    }

    private fun updatePipelineControls() {
        pipelineBoxes.forEach { (pipeline, box) ->
            val parent = pipeline.follows ?: return@forEach
            box.isEnabled = pipelineBoxes[parent]?.isSelected == true
            if (!box.isEnabled) box.isSelected = false
            box.toolTipText = if (box.isEnabled) pipeline.tooltip else "Check ${parent.label} to enable this option"
        }
        toggleAllButton.text = if (pipelineBoxes.values.all { it.isSelected }) "Uncheck all" else "Check all"
        val selected = selectedPipelines
        summary.text =
            when {
                pipelineBoxes.isEmpty() -> ""
                selected.isEmpty() -> "Optional: check what to generate as soon as the review starts."
                else -> "Runs in the background once the review starts, one after another; finished steps are skipped."
            }
    }

    /**
     * The pipeline groups share up to three columns, with dependent options indented beneath their parent.
     */
    private fun pipelineOptions(): JComponent? {
        if (pipelineBoxes.isEmpty()) return null

        val offered = pipelineBoxes.keys
        val columns =
            offered
                .filter { it.follows == null || it.follows !in offered }
                .withIndex()
                .groupBy({ it.index.coerceAtMost(MAX_PIPELINE_COLUMNS - 1) }, { it.value })
        return JPanel(HorizontalLayout(JBUI.scale(COLUMN_GAP), SwingConstants.TOP)).apply {
            columns.values.forEach { roots ->
                add(
                    JPanel(VerticalLayout(JBUI.scale(2))).apply {
                        roots.forEach { root ->
                            add(pipelineBoxes.getValue(root))
                            offered.filter { it.follows == root }.forEach { child ->
                                add(
                                    JPanel(BorderLayout()).apply {
                                        border = JBUI.Borders.emptyLeft(CHILD_INDENT)
                                        add(pipelineBoxes.getValue(child))
                                    },
                                )
                            }
                        }
                    },
                )
            }
        }
    }

    /** The analyses, pinned below the files; null when there are none to offer. */
    private fun pipelineSection(): JComponent? {
        val options = pipelineOptions() ?: return null
        val content =
            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                isOpaque = false
                add(options, BorderLayout.CENTER)
                add(
                    JPanel(BorderLayout(JBUI.scale(16), 0)).apply {
                        add(summary, BorderLayout.CENTER)
                        add(toggleAllButton, BorderLayout.EAST)
                    },
                    BorderLayout.SOUTH,
                )
            }
        return StartSection("Generate", hint = null, content = content)
    }

    private val title = JLabel().apply { font = JBFont.label().asBold().biggerOn(1f) }

    private fun header(): JComponent =
        JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyLeft(8)
            add(title, BorderLayout.CENTER)
            add(
                JButton("Refresh", AllIcons.Actions.Refresh).apply {
                    name = "review-start-refresh"
                    toolTipText = "Read the files again"
                    addActionListener { sources.refresh() }
                },
                BorderLayout.EAST,
            )
        }

    /** Why the picked source has no files to show; internal for tests. */
    internal val notice = wrappedText("", small = false).apply { border = JBUI.Borders.empty(8) }
    private val filesOrNotice =
        JPanel(CardLayout()).apply {
            add(files, FILES_CARD)
            add(notice, NOTICE_CARD)
        }

    /** The files and analyses, beside the list of sources; internal for tests. */
    internal val page: JComponent =
        ColumnScrollPane(
            JPanel(BorderLayout(0, JBUI.scale(SECTION_GAP))).apply {
                border = JBUI.Borders.empty(4, 8, 4, 2)
                // The files take all the remaining height, and never less than a readable list.
                val filesSection =
                    object : StartSection(wording.files, wording.filesHint, filesOrNotice) {
                        override fun getPreferredSize(): Dimension =
                            super.getPreferredSize().let { Dimension(it.width, max(it.height, JBUI.scale(MIN_FILES_HEIGHT))) }
                    }
                add(header(), BorderLayout.NORTH)
                add(filesSection, BorderLayout.CENTER)
                pipelineSection()?.let { add(it, BorderLayout.SOUTH) }
            },
        ).apply { accessibleContext.accessibleName = "Files and analyses" }

    private val statusListener = PropertyChangeListener { launcher.update() }

    init {
        launcher.attach(side, this, openReportViewer)
        status.addPropertyChangeListener("text", statusListener)
    }

    /** The shared Start page. */
    val file get() = launcher.file

    /** Names the picked [source] above its files, or above the [problem] that keeps them from showing. */
    fun show(
        source: ReviewStartSource,
        problem: String?,
    ) {
        title.text = source.title
        notice.text = problem.orEmpty()
        (filesOrNotice.layout as CardLayout).show(filesOrNotice, if (problem == null) FILES_CARD else NOTICE_CARD)
    }

    /** Shows the Start page on this review's current source; [focus] moves the keyboard focus to it. */
    fun open(focus: Boolean = true) {
        if (disposed) return
        launcher.showSources(side)
        launcher.open(focus)
    }

    override fun dispose() {
        disposed = true
        status.removePropertyChangeListener("text", statusListener)
        launcher.detach(side, this)
    }

    private companion object {
        const val FILES_CARD = "files"
        const val NOTICE_CARD = "notice"
        const val SECTION_GAP = 6
        const val MAX_PIPELINE_COLUMNS = 3
        const val COLUMN_GAP = 12

        /**
         * The least height of the files: its title and a few rows of each list. Only a window too short for that scrolls the
         * column; otherwise the lists take all the height the analyses leave and scroll on their own.
         */
        const val MIN_FILES_HEIGHT = 180

        /** About a checkbox's box and gap, so an indented label starts under its parent's label. */
        const val CHILD_INDENT = 22
    }
}

/** Read-only wrapping text in the context-help color. */
private fun wrappedText(
    text: String,
    small: Boolean,
) = JBTextArea(text).apply {
    isEditable = false
    isFocusable = false
    lineWrap = true
    wrapStyleWord = true
    isOpaque = false
    border = null
    font = if (small) JBFont.small() else JBFont.label()
    foreground = UIUtil.getContextHelpForeground()
}

/** The [title], followed by the [hint] behind a help icon. */
private fun titleRow(
    title: JComponent,
    hint: String?,
): JComponent =
    JPanel(HorizontalLayout(JBUI.scale(6), SwingConstants.CENTER)).apply {
        isOpaque = false
        add(title)
        hint?.takeIf { it.isNotBlank() }?.let { add(ContextHelpLabel.create(it).apply { text = "" }) }
    }

/**
 * A section of the right column: a rounded card in the hub tiles' colors, with one line of its title and
 * hint behind a help icon above its [content]. The plain panels inside are made transparent so the card shows through.
 */
private open class StartSection(
    title: String,
    hint: String?,
    content: JComponent,
) : JPanel(BorderLayout(0, JBUI.scale(4))) {
    init {
        isOpaque = false
        getAccessibleContext().accessibleName = title
        border = JBUI.Borders.empty(4, 8, 6, 8)
        add(titleRow(JLabel(title).apply { font = JBFont.label().asBold() }, hint = hint), BorderLayout.NORTH)
        add(content.also(::clearPanelBackgrounds), BorderLayout.CENTER)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            val arc = JBUI.scale(12).toFloat()
            g2.color = CARD_BACKGROUND
            g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), arc, arc))
            g2.color = JBColor.border()
            g2.stroke = BasicStroke(1f)
            g2.draw(RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc))
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        val CARD_BACKGROUND: Color = JBColor.namedColor("ReviewTile.background", JBColor(0xFFFFFF, 0x313438))

        /** Plain layout panels paint the window background; only they are cleared, so trees and fields keep theirs. */
        fun clearPanelBackgrounds(component: JComponent) {
            if (component is JPanel) component.isOpaque = false
            component.components.filterIsInstance<JComponent>().forEach(::clearPanelBackgrounds)
        }
    }
}

/**
 * A column's content in a scroll pane that follows the viewport's height while it is taller than the content, so the files fill
 * the column, and scrolls once the window is shorter than the content needs. It never scrolls sideways.
 */
internal class ColumnScrollPane(
    content: JPanel,
) : JBScrollPane(
        object : JPanel(BorderLayout()), Scrollable {
            init {
                isOpaque = false
                add(content, BorderLayout.CENTER)
            }

            override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

            override fun getScrollableUnitIncrement(
                visibleRect: Rectangle,
                orientation: Int,
                direction: Int,
            ) = JBUI.scale(16)

            override fun getScrollableBlockIncrement(
                visibleRect: Rectangle,
                orientation: Int,
                direction: Int,
            ) = if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width

            override fun getScrollableTracksViewportWidth() = true

            override fun getScrollableTracksViewportHeight() = (parent as? JViewport)?.let { it.height >= preferredSize.height } ?: false
        },
        VERTICAL_SCROLLBAR_AS_NEEDED,
        HORIZONTAL_SCROLLBAR_NEVER,
    ) {
    private val reveal = RevealFocusOnTab(this)

    init {
        border = JBUI.Borders.empty()
        viewport.isOpaque = false
        isOpaque = false
    }

    override fun addNotify() {
        super.addNotify()
        reveal.attach()
    }

    override fun removeNotify() {
        reveal.detach()
        super.removeNotify()
    }
}
