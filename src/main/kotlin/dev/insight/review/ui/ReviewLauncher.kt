package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.settings.PreferenceKeys
import dev.insight.ui.tabInReadingOrder
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.ActionEvent
import java.awt.event.ItemEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.KeyStroke
import javax.swing.Timer

/** The id of the one review tool window, which holds the chats of the diff and the code review. */
internal const val REVIEW_TOOL_WINDOW = "Code Review"

/**
 * The review's Start page in the editor area, "Review: Start". Its left column is one list of the sources of every review, so the
 * picked source decides between a diff and a code review; the right one is the [ReviewStartScreen] of that review, which lists the
 * files of the picked source and the analyses to generate. The review tool window's stripe button opens this page.
 */
@Service(Service.Level.PROJECT)
internal class ReviewLauncher(
    private val project: Project,
) : Disposable {
    /** The reviews the page offers, in the order of their sources. */
    enum class Side(
        val title: String,
    ) {
        DIFF("Changes"),
        CODE("Code"),
    }

    /** One source of the list; its inputs show in [inputs] while it is selected. */
    private class SourceRow(
        val side: Side,
        val screen: ReviewStartScreen,
        val source: ReviewStartSource,
    ) {
        val radio =
            JBRadioButton(source.title).apply {
                name = "review-start-source-${source.id}"
                isOpaque = false
                toolTipText = source.hint
            }
        val note = JLabel().apply { foreground = UIUtil.getContextHelpForeground() }
        val inputs =
            JPanel(BorderLayout()).apply {
                isOpaque = false
                isVisible = false
                border = JBUI.Borders.empty(2, INPUTS_INDENT, 6, 0)
            }
    }

    private var disposed = false

    /** Whether [open] is waiting for the page's editor. */
    private var opening = false
    private val screens = sortedMapOf<Side, ReviewStartScreen>()
    private val reportViewers = mutableMapOf<Side, () -> Unit>()
    private var rows = emptyList<SourceRow>()
    private var current: SourceRow? = null

    /** The id of the source picked in this session; before that, the page follows the remembered one. */
    private var picked: String? = null

    /** Lists the files of the picked source once its inputs rest. */
    private val previewTimer = Timer(PREVIEW_DELAY_MS) { preview() }.apply { isRepeats = false }

    /** Chat activations of the review tool window in progress; showing the window for them must not open this page. */
    internal var chatActivations = 0

    private val sourceList = JPanel(VerticalLayout(JBUI.scale(4))).apply { isOpaque = false }

    private val detailsHost =
        JPanel(BorderLayout()).apply {
            isOpaque = false
            isVisible = false
        }

    /** What to correct before the picked source can be reviewed; internal for tests. */
    internal val problem =
        JLabel().apply {
            name = "review-start-problem"
            foreground = JBColor.namedColor("Label.errorForeground", UIUtil.getErrorForeground())
            isVisible = false
        }

    /** Starts the review of the picked source; internal for tests. */
    internal val startButton =
        JButton().apply {
            name = "review-start"
            icon = AllIcons.Actions.Execute
            font = JBFont.label().asBold()
            putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
            addActionListener { start() }
        }

    private val tools =
        ReviewToolsSection(
            project,
            this,
            openReportViewer = { (reportViewers[Side.CODE] ?: reportViewers[Side.DIFF])?.invoke() },
            compact = true,
        )

    private val columns =
        OnePixelSplitter(false, "insight.review.start.columns", 0.42f).apply {
            isOpaque = false
            firstComponent =
                ColumnScrollPane(
                    JPanel(VerticalLayout(JBUI.scale(12))).apply {
                        isOpaque = false
                        border = JBUI.Borders.empty(16, 16, 12, 12)
                        add(JLabel("What do you want to review?").apply { font = JBFont.label().asBold().biggerOn(5f) })
                        add(sourceList)
                        add(detailsHost)
                        add(problem)
                        // Keeps the button at its own width.
                        add(
                            JPanel(HorizontalLayout(0)).apply {
                                isOpaque = false
                                add(startButton)
                            },
                        )
                    },
                )
        }

    /** The page shown in the editor; internal for tests. */
    internal val page: JComponent =
        JPanel(BorderLayout()).tabInReadingOrder().apply {
            isFocusable = false
            accessibleContext.accessibleName = "Review Start"
            border = JBUI.Borders.empty(4, 6)
            add(columns, BorderLayout.CENTER)
            add(tools.component, BorderLayout.SOUTH)
        }

    /** The tools of this page; internal for tests. */
    internal val toolTiles get() = tools.tiles

    /** The sources to pick by id; internal for tests. */
    internal val sourceButtons: Map<String, JRadioButton> get() = rows.associate { it.source.id to it.radio }

    val file =
        ReviewCanvasFile(
            object : ReviewCanvasOwner {
                override val canvas: JComponent get() = page
                override val isDisposed: Boolean get() = disposed
                override val canvasTitle: String = "Review"
                override val preferredFocusedComponent: JComponent? get() = current?.radio

                override fun canvasSelected() = Unit
            },
        ).apply { renameReview("Start") }

    /** Offers the sources of [start] as the [side] review until it is detached; [openReportViewer] opens the viewer on its review. */
    fun attach(
        side: Side,
        start: ReviewStartScreen,
        openReportViewer: () -> Unit,
    ) {
        screens[side] = start
        reportViewers[side] = openReportViewer
        listSources()
    }

    /** Removes the [side] review, if it is still that of [start]. */
    fun detach(
        side: Side,
        start: ReviewStartScreen,
    ) {
        if (screens[side] !== start) return
        screens.remove(side)
        reportViewers.remove(side)
        listSources()
        if (screens.isEmpty()) close()
    }

    private fun listSources() {
        rows = screens.flatMap { (side, screen) -> screen.sources.options.map { SourceRow(side, screen, it) } }
        current = null
        sourceList.removeAll()
        val group = ButtonGroup()
        for ((side, sideRows) in rows.groupBy { it.side }) {
            sourceList.add(
                JLabel(side.title).apply {
                    font = JBFont.label().asBold()
                    border = JBUI.Borders.emptyTop(8)
                },
            )
            for (row in sideRows) {
                group.add(row.radio)
                listen(row)
                sourceList.add(
                    JPanel(BorderLayout(JBUI.scale(16), 0)).apply {
                        isOpaque = false
                        add(titleCell(row), BorderLayout.WEST)
                        add(row.note, BorderLayout.CENTER)
                        add(row.inputs, BorderLayout.SOUTH)
                    },
                )
            }
        }
        val remembered = PropertiesComponent.getInstance(project).getValue(PreferenceKeys.START_SOURCE)
        (rows.find { it.source.id == picked } ?: rows.find { it.source.id == remembered } ?: rows.firstOrNull())?.let(::select)
        if (rows.isEmpty()) columns.secondComponent = null
        update()
        inputsChanged()
        sourceList.revalidate()
        sourceList.repaint()
    }

    /** As wide as the longest title, so the notes line up in a column of their own. */
    private fun titleCell(row: SourceRow) =
        object : JPanel(BorderLayout()) {
            override fun getPreferredSize(): Dimension =
                Dimension(rows.maxOf { it.radio.preferredSize.width }, row.radio.preferredSize.height)
        }.apply {
            isOpaque = false
            add(row.radio, BorderLayout.CENTER)
        }

    private fun listen(row: SourceRow) {
        row.radio.addItemListener { e -> if (e.stateChange == ItemEvent.SELECTED && row !== current) pick(row) }
        row.radio.addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2 && row === current) start()
                }
            },
        )

        fun onKey(
            key: String,
            action: () -> Unit,
        ) {
            row.radio.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key), "review-start-$key")
            row.radio.actionMap.put(
                "review-start-$key",
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent?) = action()
                },
            )
        }

        fun move(step: Int) {
            val next = rows.getOrNull(rows.indexOf(row) + step) ?: return
            pick(next)
            next.radio.requestFocusInWindow()
        }
        onKey("ENTER") { start() }
        onKey("UP") { move(-1) }
        onKey("DOWN") { move(1) }
    }

    private fun pick(row: SourceRow) {
        picked = row.source.id
        select(row)
        preview()
    }

    /** Shows the inputs of [row], and its review in the right column. */
    private fun select(row: SourceRow) {
        current?.inputs?.isVisible = false
        current = row
        row.radio.isSelected = true
        row.screen.sources.select(row.source)
        if (columns.secondComponent !== row.screen.page) columns.secondComponent = row.screen.page
        row.screen.show(row.source, null)
        row.inputs.add(row.screen.sources.fields, BorderLayout.CENTER)
        // A source without inputs takes no space beneath its row.
        row.inputs.isVisible =
            row.screen.sources.fields.components
                .any { it.isVisible }
        showProblem(null)
        syncDetails(row.screen.sources.details)
        update()
        sourceList.revalidate()
        sourceList.repaint()
    }

    private fun syncDetails(details: JComponent?) {
        val currentChild = detailsHost.components.firstOrNull()
        if (currentChild !== details) {
            detailsHost.removeAll()
            if (details != null) detailsHost.add(details, BorderLayout.CENTER)
        }
        val shouldShow = details != null && details.isVisible
        if (detailsHost.isVisible != shouldShow || currentChild !== details) {
            detailsHost.isVisible = shouldShow
            detailsHost.revalidate()
            detailsHost.repaint()
        }
    }

    /** The inputs of the picked source changed, or what it waited for: lists its files once they rest. */
    fun inputsChanged() {
        if (!disposed) previewTimer.restart()
    }

    /** Lists the files of the picked source; the review stays on its own until [start]. */
    private fun preview() {
        previewTimer.stop()
        val row = current ?: return
        if (project.isDisposed || !FileEditorManager.getInstance(project).isFileOpen(file)) return
        val waiting = row.screen.sources.preview()
        if (waiting == null) showProblem(null)
        row.screen.show(row.source, waiting)
        update()
    }

    /** Picks the source [sources] show after it was changed elsewhere than in this list. */
    fun followSource(sources: ReviewStartSources) {
        val row = current?.takeIf { it.screen.sources === sources && it.source !== sources.shown } ?: return
        rows.find { it.screen === row.screen && it.source === sources.shown }?.let {
            picked = it.source.id
            select(it)
        }
    }

    private fun showProblem(text: String?) {
        problem.text = text.orEmpty()
        problem.isVisible = text != null
    }

    /** Shows what the listed files amount to beside their source, and what starting does. */
    fun update() {
        syncDetails(current?.screen?.sources?.details)
        for (row in rows) {
            val shown = row.source === row.screen.sources.shown
            row.note.text = if (shown) row.screen.status.text else row.source.hint
            row.note.toolTipText = row.note.text
        }
        val screen = current?.screen
        startButton.isEnabled = screen != null
        val selected = screen?.selectedPipelines.orEmpty()
        startButton.text = if (selected.isEmpty()) "Start review" else "Start review and generate"
        startButton.toolTipText =
            if (selected.isEmpty()) {
                "Start the review of the picked source"
            } else {
                "Start the review and generate in the background, one after another: " + selected.joinToString(", ") { it.label }
            }
    }

    /** Applies the picked source; false when it needs a correction, which is shown. */
    private fun apply(): Boolean {
        val screen = current?.screen ?: return false
        val error = screen.sources.apply()
        showProblem(error)
        update()
        return error == null
    }

    /** Starts the review of the picked source. */
    fun start() {
        val screen = current?.screen ?: return
        if (apply()) screen.start()
    }

    /** Picks the current source of the [side] review. */
    fun showSources(side: Side) {
        rows.find { it.side == side && it.source === it.screen.sources.applied }?.let(::pick)
    }

    /** Remembers the current source of [sources] as the one to pick in the next session. */
    fun remember(sources: ReviewStartSources) {
        PropertiesComponent.getInstance(project).setValue(PreferenceKeys.START_SOURCE, sources.applied.id)
        sources.remember()
    }

    /**
     * Shows the Start page; [focus] moves the keyboard focus to it. Opening an editor dispatches events, and both reviews open this
     * page when their tool window is shown. The second call would come while the first is waiting for the editor, and then wait for
     * the first forever, so it is ignored.
     */
    fun open(focus: Boolean = true) {
        if (opening || disposed || project.isDisposed) return
        opening = true
        try {
            openReviewCanvas(project, file, focus)
        } finally {
            opening = false
        }
        inputsChanged()
    }

    /** Closes the Start page, once a review starts. */
    fun close() {
        if (!project.isDisposed) FileEditorManager.getInstance(project).closeFile(file)
    }

    override fun dispose() {
        disposed = true
        previewTimer.stop()
        close()
        file.setValid(false)
    }

    companion object {
        private const val INPUTS_INDENT = 24

        /** Joins the keystrokes of a revision or path into one listing. */
        private const val PREVIEW_DELAY_MS = 500

        fun getInstance(project: Project): ReviewLauncher = project.service()
    }
}
