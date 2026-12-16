package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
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
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JViewport
import javax.swing.Scrollable
import javax.swing.SwingConstants
import kotlin.math.max
import kotlin.math.min

/** The wording of a review's Start page: what is chosen there, and the titles and hints of its source and files steps. */
internal class ReviewStartText(
    val heading: String,
    val hint: String,
    val source: String,
    val sourceHint: String,
    val files: String,
    val filesHint: String,
)

/**
 * A review panel's column of the shared Start page ([ReviewLauncher]), where the code or diff to review is chosen and its
 * files are browsed before the summaries and the other views. One per panel, shared by its reviews. The column reads as three
 * numbered steps: [controls] choose the source, [files] list what it holds and fill the rest of the column, and the last step,
 * pinned to the bottom, picks the [pipelines] to generate and [proceed]s to run them on the review in the background and open
 * its hub, then closes the Start page.
 */
internal class ReviewStartScreen(
    private val project: Project,
    vocabulary: ReviewVocabulary,
    private val wording: ReviewStartText,
    controls: JComponent,
    files: JComponent,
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

    /** The page's primary action: a default-styled button, so it stands out from the source step's Apply or Load. */
    internal val continueButton =
        object : JButton() {
            override fun getPreferredSize(): Dimension =
                super.getPreferredSize().let { size ->
                    Dimension(max(size.width + JBUI.scale(16), JBUI.scale(MIN_BUTTON_WIDTH)), size.height)
                }
        }.apply {
            name = "review-start-continue"
            icon = AllIcons.Actions.Execute
            font = JBFont.label().asBold()
            putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
            addActionListener {
                proceed(selectedPipelines)
                launcher.close()
            }
        }

    /** What the primary action does with the current choice, beside it. */
    private val continueSummary = wrappedText("", small = true)

    init {
        updatePipelineControls()
    }

    private fun pipelinesChanged() {
        updatePipelineControls()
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
        continueButton.text = if (selected.isEmpty()) "Start review" else "Start review and generate"
        continueButton.toolTipText =
            if (selected.isEmpty()) {
                "Close setup and start the review of the current source"
            } else {
                "Close setup and generate in the background, one after another: " + selected.joinToString(", ") { it.label }
            }
        continueSummary.text =
            when {
                pipelineBoxes.isEmpty() -> "Closes setup. Open review views from the hub when needed."
                selected.isEmpty() -> "Optional: check what to generate right away. Indented steps fill in the summaries of the step above."
                else ->
                    "Generates " + selected.joinToString(" → ") { it.label } +
                        " in the background; finished steps are skipped. Open results from the hub when needed."
            }
    }

    /**
     * The pipeline groups share up to four columns, with dependent options indented beneath their parent.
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

    /**
     * The last step, pinned below the files, gives the pipeline choices the full width above the primary action.
     */
    private fun startSection(): JComponent {
        val options = pipelineOptions()
        val content =
            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                isOpaque = false
                options?.let { add(it, BorderLayout.CENTER) }
                add(
                    JPanel(BorderLayout(JBUI.scale(16), 0)).apply {
                        add(continueSummary, BorderLayout.CENTER)
                        add(
                            JPanel(HorizontalLayout(JBUI.scale(8), SwingConstants.CENTER)).apply {
                                if (options != null) add(toggleAllButton)
                                add(continueButton)
                            },
                            BorderLayout.EAST,
                        )
                    },
                    BorderLayout.SOUTH,
                )
            }
        return StartSection(3, if (options == null) "Start the review" else "Generate and start", hint = null, content = content)
    }

    /** The page shown in the editor; internal for tests. */
    internal val page: JComponent =
        ColumnScrollPane(
            JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(0, 2)
                // The hints sit behind help icons, so the steps around the files take as few lines as possible.
                val header =
                    JPanel(VerticalLayout(JBUI.scale(SECTION_GAP))).apply {
                        isOpaque = false
                        add(titleRow(JLabel(wording.heading).apply { font = JBFont.label().asBold().biggerOn(1f) }, hint = wording.hint))
                        add(StartSection(1, wording.source, wording.sourceHint, controls))
                    }
                // The files take all the remaining height, and never less than a readable list; the start step stays below.
                val filesSection =
                    object : StartSection(2, wording.files, wording.filesHint, files) {
                        override fun getPreferredSize(): Dimension =
                            super.getPreferredSize().let { Dimension(it.width, max(it.height, JBUI.scale(MIN_FILES_HEIGHT))) }
                    }
                add(
                    JPanel(BorderLayout(0, JBUI.scale(SECTION_GAP))).apply {
                        isOpaque = false
                        add(header, BorderLayout.NORTH)
                        add(filesSection, BorderLayout.CENTER)
                        add(startSection(), BorderLayout.SOUTH)
                    },
                    BorderLayout.CENTER,
                )
            },
        ).apply {
            accessibleContext.accessibleName = wording.heading
        }

    init {
        launcher.attach(side, this, openReportViewer)
    }

    /** The shared Start page this column shows on. */
    val file get() = launcher.file

    /** Shows the Start page; [focus] moves the keyboard focus to it. */
    fun open(focus: Boolean = true) {
        if (!disposed) launcher.open(focus)
    }

    override fun dispose() {
        disposed = true
        launcher.detach(side, this)
    }

    private companion object {
        const val MIN_BUTTON_WIDTH = 200
        const val SECTION_GAP = 4
        const val MAX_PIPELINE_COLUMNS = 3
        const val COLUMN_GAP = 12

        /**
         * The least height of the files step: its title and a few rows of each list. Only a window too short for that scrolls the
         * column; otherwise the lists take all the height the other steps leave and scroll on their own.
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

/** One line of [title] components, followed by the [hint] behind a help icon. */
private fun titleRow(
    vararg title: JComponent,
    hint: String?,
): JComponent =
    JPanel(HorizontalLayout(JBUI.scale(6), SwingConstants.CENTER)).apply {
        isOpaque = false
        title.forEach(::add)
        hint?.takeIf { it.isNotBlank() }?.let { add(ContextHelpLabel.create(it).apply { text = "" }) }
    }

/**
 * A numbered step of the Start page: a rounded card in the hub tiles' colors, with one line of the step's badge, title and
 * hint behind a help icon above its [content]. The plain panels inside are made transparent so the card shows through.
 */
private open class StartSection(
    step: Int,
    title: String,
    hint: String?,
    content: JComponent,
) : JPanel(BorderLayout(0, JBUI.scale(4))) {
    init {
        isOpaque = false
        getAccessibleContext().accessibleName = "Step $step: $title"
        border = JBUI.Borders.empty(4, 8, 6, 8)
        add(titleRow(StepBadge(step), JLabel(title).apply { font = JBFont.label().asBold() }, hint = hint), BorderLayout.NORTH)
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
private class ColumnScrollPane(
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
    init {
        border = JBUI.Borders.empty()
        viewport.isOpaque = false
        isOpaque = false
    }
}

/** A step number in a small filled circle, in the color of the page's primary button. */
private class StepBadge(
    private val step: Int,
) : JComponent() {
    init {
        font = JBFont.small().asBold()
    }

    override fun getPreferredSize(): Dimension = getFontMetrics(font).height.let { Dimension(it + JBUI.scale(4), it + JBUI.scale(4)) }

    override fun getMinimumSize(): Dimension = preferredSize

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            UISettings.setupAntialiasing(g2)
            val size = min(width, height)
            val top = (height - size) / 2
            g2.color = BADGE_BACKGROUND
            g2.fillOval(0, top, size, size)
            g2.color = BADGE_FOREGROUND
            g2.font = font
            val metrics = g2.fontMetrics
            val text = step.toString()
            g2.drawString(text, (size - metrics.stringWidth(text)) / 2, top + (size - metrics.height) / 2 + metrics.ascent)
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        val BADGE_BACKGROUND: Color = JBColor.namedColor("Button.default.startBackground", JBColor(0x3574F0, 0x3574F0))
        val BADGE_FOREGROUND: Color = JBColor.namedColor("Button.default.foreground", JBColor(0xFFFFFF, 0xFFFFFF))
    }
}
