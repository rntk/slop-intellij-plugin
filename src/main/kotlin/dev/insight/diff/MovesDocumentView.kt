package dev.insight.diff

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.util.Disposer
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.insight.InsightBundle
import dev.insight.model.ReviewFile
import dev.insight.review.ui.FILLS_VIEWPORT
import dev.insight.review.ui.PillButton
import dev.insight.review.ui.PillCheckBox
import dev.insight.review.ui.PillComboBox
import dev.insight.review.ui.ToolbarIconButton
import dev.insight.review.ui.pillToolbarRow
import dev.insight.ui.accessibleAs
import dev.insight.ui.keepFocusWithin
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.SwingConstants

/** What the moves document asks of its host. */
internal class MovesDocumentActions(
    /** Opens the diff of the file at a path. */
    val open: (String) -> Unit,
    /** Shows the Context menu or picker of a file or a move; null leaves them out. */
    val context: ContextRequest<MoveContext>? = null,
    /** Tells whether a file is marked as viewed; asked whenever that is shown, null leaves the filter out. */
    val isViewed: () -> ((String) -> Boolean)? = { null },
    /** Marks files as viewed or not, and then calls [MovesDocumentView.viewedChanged]; null leaves the switches out. */
    val setViewed: ((List<String>, Boolean) -> Unit)? = null,
    val onlyUnviewed: () -> Boolean = { false },
    val setOnlyUnviewed: (Boolean) -> Unit = {},
    /** The Decisions API's checks of the comparison's moves, shared with the chart. */
    val checks: MoveChecks? = null,
    /** Asks the Decisions API about these moves; the answers arrive in [checks]. Null leaves the Verify button out. */
    val verify: ((List<MoveSelection>) -> Unit)? = null,
    /** Removes the view from its host; null leaves the button out. */
    val close: (() -> Unit)? = null,
)

/**
 * The Moves "Document" view: a control bar above two documents read side by side, the selected file on the left
 * and related files on the right ([MovesDocumentPanel]). Call [show] with each new comparison; the [state] keeps the
 * reader's place across calls, and across views when the host builds a new one.
 */
internal class MovesDocumentView(
    private val project: Project?,
    private val state: MovesDocumentState,
    private val actions: MovesDocumentActions,
) : JPanel(BorderLayout()),
    Disposable {
    /** The documents shown now; null while there is nothing to show. */
    var panel: MovesDocumentPanel? = null
        private set
    private var files: List<ReviewFile> = emptyList()
    private var moves: CodeMoves? = null
    private var visible: CodeMoves? = null
    private var built = false
    private var disposed = false
    private var filterable = false
    private var filterBox: PillCheckBox? = null
    private var updateMarkAll: (() -> Unit)? = null
    private var unlisten: (() -> Unit)? = null

    /** The file asked for with [focusFile], until its moves are shown; it stays while there are none to show. */
    private var requested: String? = null

    init {
        name = "moves-document"
        isOpaque = true
        background = UIUtil.getListBackground()
        putClientProperty(FILLS_VIEWPORT, true)
        // The editor font can change without the look and feel.
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            EditorColorsManager.TOPIC,
            EditorColorsListener {
                ApplicationManager.getApplication().invokeLater({ restyle() }, ModalityState.any())
            },
        )
    }

    override fun updateUI() {
        super.updateUI()
        restyle()
    }

    /** Lays the documents out again with the current fonts and colors, showing the same rows. */
    private fun restyle() {
        // Also called by the superclass constructor, when nothing is built.
        if (built && !disposed) rebuild(keepPlace = true)
    }

    /** Releases the documents while the view is not shown; [show] builds them again where the reader left them. */
    fun release() {
        if (!built) return
        built = false
        clear()
    }

    /** Drops the documents and all that holds on to their comparison; only the reader's [state] stays. */
    private fun clear() {
        releasePanel()
        removeAll()
        filterBox = null
        files = emptyList()
        moves = null
        visible = null
    }

    /** Shows the [moves] between [files], or that they are still being found while [moves] is null. */
    fun show(
        files: List<ReviewFile>,
        moves: CodeMoves?,
    ) {
        if (disposed) return
        val isViewed = actions.isViewed()
        val next = if (moves != null && isViewed != null && actions.onlyUnviewed()) moves.withoutViewed(isViewed) else moves
        // The filter may have been toggled elsewhere without changing what is shown.
        filterBox?.isSelected = actions.onlyUnviewed()
        val same = files == this.files && moves == this.moves && next == visible
        if (built && same && filterable == (isViewed != null)) {
            viewedChanged()
            return
        }
        built = true
        filterable = isViewed != null
        this.files = files
        this.moves = moves
        visible = next
        rebuild()
    }

    /** Shows the current viewed marks in the file headers and controls; [show] applies them to the filter. */
    fun viewedChanged() {
        panel?.viewedChanged()
        updateMarkAll?.invoke()
    }

    private fun rebuild(keepPlace: Boolean = false) =
        keepFocusWithin(this) {
            val old = panel
            releasePanel()
            removeAll()
            val choices = visible?.documentFiles().orEmpty()
            val path = requested ?: state.mainPath
            val current = choices.firstOrNull { it.path == path } ?: if (requested == null) choices.firstOrNull() else null
            if (current != null) requested = null
            // A review still loading, or filtered to nothing for now, may bring the reader's file back.
            if (current != null) {
                val byPath = files.associateBy { it.path }
                state.choose(current.path)
                state.layOut(current, byPath)
                panel = MovesDocumentPanel(project, current, byPath, state, actions)
                if (keepPlace && old != null) panel?.carryPlaces(old)
            }
            add(header(choices, current), BorderLayout.NORTH)
            add(panel ?: message(), BorderLayout.CENTER)
            revalidate()
            repaint()
        }

    /** Keep the requested file on the left, including when it only receives code. */
    fun focusFile(path: String?) {
        if (path == requested) return
        requested = path
        if (built && !disposed) rebuild()
    }

    /** Shows the moves of [block]'s source file, opened at [block]. */
    fun focusMove(block: MovedBlock) {
        requested = null
        state.open(block.from, block)
        if (built && !disposed) rebuild()
    }

    /** Shows [path] at its first move. */
    fun chooseFile(path: String) {
        if (path == state.mainPath && requested == null) return
        requested = null
        state.choose(path)
        rebuild()
    }

    private fun message(): JLabel {
        val all = moves
        val file = requested
        if (file != null && all != null) {
            val hidden = all.involving(file).sources.isNotEmpty()
            val key = if (hidden) "diff.moves.empty.fileUnviewed" else "diff.moves.empty.file"
            return centered(metricNote(InsightBundle.message(key, file), "moves-document-empty-file"))
        }
        val (name, key) =
            when {
                all == null -> "moves-document-loading" to "diff.moves.document.loading"
                all.sources.isEmpty() -> "moves-document-empty" to "diff.moves.document.empty"
                else -> "moves-document-empty-unviewed" to "diff.moves.document.empty.unviewed"
            }
        return centered(metricNote(InsightBundle.message(key), name))
    }

    private fun centered(note: JLabel): JLabel =
        note.apply {
            horizontalAlignment = SwingConstants.CENTER
            border = JBUI.Borders.empty(24)
        }

    private fun header(
        choices: List<DocumentFile>,
        current: DocumentFile?,
    ): JComponent {
        val small = JBFont.small()
        val shown = panel
        val fileChoice =
            choices.takeIf { it.isNotEmpty() }?.let {
                PillComboBox(
                    choices,
                    name = "moves-document-file",
                    prefix = InsightBundle.message("diff.moves.document.file"),
                    tooltip = InsightBundle.message("diff.moves.document.file.tooltip"),
                ).apply {
                    font = small
                    renderer = FileRenderer()
                    // Nothing is chosen while the file asked for has no moves.
                    selectedItem = current
                    accessibleAs(InsightBundle.message("diff.moves.document.file"), toolTipText)
                    addActionListener { (selectedItem as? DocumentFile)?.let { file -> chooseFile(file.path) } }
                }
            }
        val filter =
            if (filterable && moves?.sources?.isNotEmpty() == true) {
                PillCheckBox(
                    InsightBundle.message("diff.moves.document.unviewed"),
                    "moves-document-only-unviewed",
                    InsightBundle.message("diff.moves.document.unviewed.tooltip"),
                    actions.onlyUnviewed(),
                ).apply {
                    font = small
                    addActionListener {
                        actions.setOnlyUnviewed(isSelected)
                        show(files, moves)
                    }
                }
            } else {
                null
            }
        val together =
            shown?.let { panel ->
                PillCheckBox(
                    InsightBundle.message("diff.moves.document.together"),
                    "moves-document-together",
                    InsightBundle.message("diff.moves.document.together.tooltip"),
                    state.scrollTogether,
                ).apply {
                    font = small
                    addActionListener { panel.setScrollTogether(isSelected) }
                }
            }
        filterBox = filter
        val close =
            actions.close?.let { close ->
                InplaceButton(
                    IconButton(
                        InsightBundle.message("diff.moves.document.remove"),
                        AllIcons.Actions.Close,
                        AllIcons.Actions.CloseHovered,
                    ),
                ) { close() }.apply { name = "moves-document-remove" }
            }
        return pillToolbarRow(
            listOfNotNull(fileChoice),
            shown?.let(::moveControls).orEmpty(),
            shown?.let(::checkControls).orEmpty(),
            listOfNotNull(together, filter, shown?.let(::markAllButton)),
            listOfNotNull(shown?.controls()),
            listOfNotNull(close),
        ).apply {
            name = "moves-document-controls"
            // Wraps in a narrow pane instead of being cut off.
            layout = WrapLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(4, 4))
        }
    }

    /** `Mark all viewed` for the files shown on both sides, or `Mark all unviewed` once they all are. */
    private fun markAllButton(panel: MovesDocumentPanel): JComponent? {
        if (panel.markablePaths().isEmpty()) return null
        val button = PillButton("", "moves-document-mark-all") { panel.toggleAllViewed() }.apply { font = JBFont.small() }

        fun update() {
            val key = if (panel.allViewed()) "diff.moves.document.unmark.all" else "diff.moves.document.mark.all"
            button.text = InsightBundle.message(key)
            button.toolTipText = InsightBundle.message("$key.tooltip")
        }
        updateMarkAll = ::update
        update()
        return button
    }

    /** `‹ Move 2 of 7 ›`, kept in step with the selection. */
    private fun moveControls(panel: MovesDocumentPanel): List<JComponent> {
        val count = panel.items.size

        fun text(index: Int?) =
            if (index == null) {
                InsightBundle.message("diff.moves.document.count", count)
            } else {
                InsightBundle.message("diff.moves.document.position", index + 1, count)
            }
        val label =
            object : JLabel("", SwingConstants.CENTER) {
                override fun getPreferredSize(): Dimension {
                    val widest = maxOf(getFontMetrics(font).stringWidth(text(count - 1)), getFontMetrics(font).stringWidth(text(null)))
                    return Dimension(widest + JBUI.scale(8), super.getPreferredSize().height)
                }
            }.apply {
                name = "moves-document-position"
                font = JBFont.small()
            }
        val previous =
            ToolbarIconButton(
                AllIcons.Actions.PreviousOccurence,
                "moves-document-previous",
                InsightBundle.message("diff.moves.document.previous"),
            ) { panel.step(-1) }
        val next =
            ToolbarIconButton(
                AllIcons.Actions.NextOccurence,
                "moves-document-next",
                InsightBundle.message("diff.moves.document.next"),
            ) { panel.step(1) }

        fun update() {
            val index = panel.selectedIndex()
            label.text = text(index)
            label.toolTipText = index?.let { panel.items[it].description }
            previous.isEnabled = index == null || index > 0
            next.isEnabled = index == null || index < count - 1
        }
        panel.onSelectionChange(::update)
        update()
        return listOf(previous, label, next)
    }

    /** `Verify moves` with the verdict of the selected move, kept in step with the selection and the checks. */
    private fun checkControls(panel: MovesDocumentPanel): List<JComponent> {
        val checks = actions.checks ?: return emptyList()
        val verify = actions.verify ?: return emptyList()
        val blocks = panel.items.map { it.block }

        fun check() = MovesDocumentCheck.of(blocks, panel.selectedIndex()?.let(blocks::get), checks::get)
        val verdict =
            JLabel().apply {
                name = "moves-document-verdict"
                font = JBFont.small()
            }
        val button =
            PillButton("", "moves-document-verify") {
                val now = check()
                if (!now.checking) verify(now.toVerify)
            }

        fun update() {
            val now = check()
            verdict.isVisible = now.text != null
            verdict.text = now.text
            verdict.toolTipText = now.tooltip
            verdict.foreground =
                when (now.tone) {
                    CheckTone.MOVED -> MOVED
                    CheckTone.NOT_MOVED -> NOT_MOVED
                    CheckTone.NEUTRAL -> UIUtil.getContextHelpForeground()
                    CheckTone.ERROR -> NamedColorUtil.getErrorForeground()
                }
            // It stays enabled while checking, so it doesn't lose the keyboard focus.
            button.text = now.action
            button.icon = if (now.checking) AnimatedIcon.Default.INSTANCE else null
            button.toolTipText = now.actionTooltip
            verdict.parent?.revalidate()
            verdict.parent?.repaint()
        }
        panel.onSelectionChange(::update)
        unlisten =
            checks.listen {
                panel.checksChanged()
                update()
            }
        update()
        return listOf(button, verdict)
    }

    private fun releasePanel() {
        unlisten?.invoke()
        unlisten = null
        updateMarkAll = null
        panel?.let(Disposer::dispose)
        panel = null
    }

    override fun dispose() {
        disposed = true
        clear()
    }

    /** A file's name; in the list also its folder, the moved line count and the number of related files. */
    private class FileRenderer : ColoredListCellRenderer<DocumentFile>() {
        override fun customizeCellRenderer(
            list: JList<out DocumentFile>,
            value: DocumentFile?,
            index: Int,
            selected: Boolean,
            hasFocus: Boolean,
        ) {
            value ?: return
            append(value.path.substringAfterLast('/'))
            if (index < 0) {
                ipad = JBUI.emptyInsets()
                return
            }
            val folder = value.path.substringBeforeLast('/', "")
            if (folder.isNotEmpty()) append("  $folder", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            val counts = InsightBundle.message("diff.moves.document.file.counts", value.moved, value.related.size)
            append("  ·  $counts", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
    }
}
