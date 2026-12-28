package dev.insight.diff

import com.intellij.diff.util.Side
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Pair
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.insight.InsightBundle
import dev.insight.model.ReviewFile
import dev.insight.review.ui.PillCheckBox
import dev.insight.review.ui.highlightLines
import dev.insight.ui.labelListCellRenderer
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.GridLayout
import javax.swing.JLabel
import javax.swing.JPanel

/** The code of a source file that did not move to another file. */
internal enum class SourcePart { STAYED, REMOVED }

/**
 * The code moves chosen in the chart: from [source] to [target], or with no target the source file on its own, opened at
 * the first line of [part] when one is chosen.
 */
internal data class MoveSelection(
    val source: String,
    val target: String?,
    val part: SourcePart? = null,
)

/**
 * The diff of a move's source file above the diff of its destination, each opened at the moved block with the block
 * highlighted, so the code can be compared where it left and where it arrived. With several blocks, one is shown at a time.
 * With [checks] and [verify], a Verify action beside the block asks the Decisions API whether the move is real, and its
 * verdict replaces the action in place.
 */
internal class CodeMoveDetail(
    private val project: Project?,
    internal val selection: MoveSelection,
    private val source: ReviewFile,
    private val target: ReviewFile?,
    private val blocks: List<MovedBlock>,
    /** The one-based line of the source's before side where [selection]'s part begins. */
    private val partLine: Int?,
    /** Opens the diffs of the given paths in their own tabs. */
    open: (List<String>) -> Unit,
    openOnWall: (List<ReviewFile>) -> Unit,
    /** Opens the Document view at the block shown here, or at the source file's moves when no block is shown. */
    openDocument: (source: String, block: MovedBlock?) -> Unit,
    /** The review's session, so the embedded diffs' Context picker offers its wall, canvas, walkthrough and Git actions. */
    private val session: (() -> ReviewDiffSession?)? = null,
    /** The checks of the review's moves, which outlive this panel; null leaves the move without a Verify action. */
    private val checks: MoveChecks? = null,
    /** Asks the Decisions API whether this move's blocks are really moved code; the answer arrives in [checks]. */
    private val verify: (() -> Unit)? = null,
    /** Lets each diff's file be marked as viewed; null leaves the boxes out. */
    private val marks: ViewedMarks? = null,
) : JPanel(BorderLayout()),
    Disposable {
    private val viewers = JPanel(GridLayout(if (target == null) 1 else 2, 1, 0, JBUI.scale(8))).apply { isOpaque = false }
    private val editors = mutableListOf<DiffFileEditor>()
    private val viewedBoxes = mutableMapOf<String, PillCheckBox>()

    /** The side and one-based line each diff opens at. */
    private val targets = mutableMapOf<DiffFileEditor, Pair<Side, Int>>()
    internal val shown: List<DiffFileEditor> get() = editors.toList()
    internal var block: MovedBlock? = null
        private set

    /** The verdict of the currently shown block when a selector picks among several blocks. */
    private val blockVerdict =
        JLabel().apply {
            name = "move-block-verdict"
            font = JBFont.small()
            isVisible = false
        }

    /** The verdict of the move, shown where the Verify action was. */
    private val verdict =
        JLabel().apply {
            name = "move-verdict"
            font = JBFont.small()
        }
    private val verifyLink =
        ActionLink("Verify move") { verify?.invoke() }.apply {
            name = "move-verify"
            font = JBFont.small()
        }
    private var blockPicker: ComboBox<MovedBlock>? = null
    private val unlisten: (() -> Unit)? =
        if (checks != null && verify != null && target != null && blocks.isNotEmpty()) checks.listen(::showCheck) else null

    init {
        isOpaque = false
        add(
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.emptyBottom(6)
                add(
                    JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(2))).apply {
                        isOpaque = false
                        if (blocks.size > 1) {
                            add(
                                ComboBox(blocks.toTypedArray())
                                    .apply {
                                        name = "move-block"
                                        font = JBFont.small()
                                        renderer =
                                            labelListCellRenderer {
                                                val status =
                                                    (checks?.get(selection) as? MoveCheck.Done)
                                                        ?.let { check -> " · ${moveBlockSummary(check, it)}" }
                                                        .orEmpty()
                                                "Block ${blocks.indexOf(it) + 1} of ${blocks.size} · ${describeMoveBlock(it)}$status"
                                            }
                                        toolTipText = "The moved block shown in both diffs"
                                        addActionListener { (selectedItem as? MovedBlock)?.let(::show) }
                                    }.also { blockPicker = it },
                            )
                        } else {
                            add(
                                JLabel(
                                    blocks.singleOrNull()?.let(::describeMoveBlock)
                                        ?: "Where ${source.path}'s code stayed or was removed",
                                ).apply {
                                    font = JBFont.small()
                                    foreground = UIUtil.getContextHelpForeground()
                                },
                            )
                        }
                        if (unlisten != null) {
                            add(blockVerdict)
                            add(verdict)
                            add(verifyLink)
                        }
                    },
                    BorderLayout.CENTER,
                )
                add(
                    JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
                        isOpaque = false
                        add(
                            ActionLink("Open on diffs wall") { openOnWall(listOfNotNull(source, target).distinctBy { it.path }) }.apply {
                                name = "move-open-wall"
                                font = JBFont.small()
                            },
                        )
                        add(
                            ActionLink(InsightBundle.message("diff.moves.openDocument")) { openDocument(source.path, block) }.apply {
                                name = "move-open-document"
                                toolTipText = InsightBundle.message("diff.moves.openDocument.tooltip")
                                font = JBFont.small()
                            },
                        )
                        add(
                            ActionLink("Open in diff tabs") { open(listOfNotNull(source.path, target?.path)) }.apply {
                                name = "move-open-diffs"
                                font = JBFont.small()
                            },
                        )
                    },
                    BorderLayout.EAST,
                )
            },
            BorderLayout.NORTH,
        )
        add(viewers, BorderLayout.CENTER)
        show(blocks.firstOrNull())
    }

    private fun show(block: MovedBlock?) {
        if (block == this.block && editors.isNotEmpty()) return
        this.block = block
        editors.forEach(Disposer::dispose)
        editors.clear()
        targets.clear()
        viewedBoxes.clear()
        viewers.removeAll()
        viewers.add(section("Moved from", source, Side.LEFT, block?.fromLines))
        if (target != null) viewers.add(section("Moved to", target, Side.RIGHT, block?.toLines))
        if (unlisten != null) showCheck()
        viewers.revalidate()
        viewers.repaint()
    }

    /** Scrolls the diffs back to the shown block, or to the chosen part of the source file. */
    fun reveal() {
        editors.forEach { editor -> targets[editor]?.let { editor.scrollTo(it.first, it.second - 1) } }
    }

    /** Files were marked as viewed or not. */
    fun viewedChanged() {
        if (marks != null) viewedBoxes.forEach { (path, box) -> box.isSelected = marks.isViewed(path) }
    }

    private fun viewedBox(
        path: String,
        marks: ViewedMarks,
    ) = PillCheckBox(
        InsightBundle.message("diff.moves.document.viewed"),
        "move-viewed:$path",
        InsightBundle.message("diff.moves.chart.viewed.tooltip", path),
        marks.isViewed(path),
    ).apply {
        font = JBFont.small()
        addActionListener { marks.toggle(path) }
        viewedBoxes[path] = this
    }

    /** The Verify action or the verdict of this move, as [checks] has it now. */
    private fun showCheck() {
        val check = checks?.get(selection)
        blockVerdict.isVisible = false
        verifyLink.isVisible = check != MoveCheck.Checking
        verdict.isVisible = check != null
        verdict.icon = if (check == MoveCheck.Checking) AnimatedIcon.Default.INSTANCE else null
        when (check) {
            null -> {
                verifyLink.text = "Verify move"
                verifyLink.toolTipText =
                    "Ask the Decisions API whether this is the same code relocated rather than similar boilerplate; " +
                    "the match is textual and can pair unrelated code"
            }
            MoveCheck.Checking -> {
                verdict.text = "Verifying…"
                verdict.foreground = UIUtil.getContextHelpForeground()
                verdict.toolTipText = null
            }
            is MoveCheck.Done -> {
                val likely = check.verdicts.values.count { it.likely }
                val current = block?.takeIf { blocks.size > 1 }
                val summary = moveCheckSummary(check)
                val showPerBlock =
                    current != null &&
                        (check.verdicts.isNotEmpty() || (check.oversized.isNotEmpty() && check.oversized.size < check.blocks))
                val tooltip = moveCheckTooltip(check)
                if (showPerBlock) {
                    val itemVerdict = check.verdicts[current]
                    blockVerdict.text = moveBlockSummary(check, current)
                    blockVerdict.foreground =
                        when {
                            itemVerdict == null -> UIUtil.getContextHelpForeground()
                            itemVerdict.likely -> MOVED
                            else -> NOT_MOVED
                        }
                    blockVerdict.toolTipText = tooltip
                    blockVerdict.isVisible = true
                }
                verdict.text = if (showPerBlock) "($summary)" else summary
                verdict.foreground =
                    when {
                        showPerBlock -> UIUtil.getContextHelpForeground()
                        check.verdicts.isEmpty() -> UIUtil.getContextHelpForeground()
                        likely == check.verdicts.size -> MOVED
                        likely == 0 -> NOT_MOVED
                        else -> UIUtil.getLabelForeground()
                    }
                verdict.toolTipText = tooltip
                verifyLink.text = "Check again"
                verifyLink.toolTipText = "Ask the Decisions API again"
            }
            is MoveCheck.Failed -> {
                verdict.text = "Couldn't verify"
                verdict.foreground = NamedColorUtil.getErrorForeground()
                verdict.toolTipText = check.message
                verifyLink.text = "Retry"
                verifyLink.toolTipText = check.message
            }
        }
        blockPicker?.revalidate()
        blockPicker?.repaint()
        revalidate()
        repaint()
    }

    /** One file's diff under a heading, opened at [lines] of [side] with those lines highlighted. */
    private fun section(
        title: String,
        file: ReviewFile,
        side: Side,
        lines: IntRange?,
    ): JPanel {
        // Without the full texts the viewer shows the patch itself on the right, so the lines are found by their row in it.
        val patchOnly = file.before == null || file.after == null
        val shownSide = if (patchOnly) Side.RIGHT else side
        val wanted = lines ?: partLine?.let { it..it }
        val shownLines =
            if (patchOnly) wanted?.let { rowsInPatch(file.patch, side == Side.LEFT, it) }.orEmpty() else wanted?.toList().orEmpty()
        val first = shownLines.firstOrNull()
        val editor =
            DiffFileEditor(file, project, first?.let { Pair.create(shownSide, it - 1) }, session).apply {
                name = "move-diff:${file.path}"
            }
        editors += editor
        first?.let { targets[editor] = Pair.create(shownSide, it) }
        if (project != null && lines != null) editor.editors(shownSide).forEach { highlightLines(project, it, shownLines) }
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.customLine(JBColor.border(), 1)
            add(
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(
                        JLabel("$title · ${file.path}" + (lines?.let { " · lines ${it.first}–${it.last}" } ?: "")).apply {
                            font = JBFont.small().asBold()
                            border = JBUI.Borders.empty(4, 8)
                        },
                        BorderLayout.CENTER,
                    )
                    marks?.let { add(viewedBox(file.path, it), BorderLayout.EAST) }
                },
                BorderLayout.NORTH,
            )
            add(editor, BorderLayout.CENTER)
        }
    }

    override fun dispose() {
        unlisten?.invoke()
        editors.forEach(Disposer::dispose)
        editors.clear()
        targets.clear()
    }
}

/** The colors of verdicts for and against a move. */
internal val MOVED = JBColor(Color(0x2E7D32), Color(0x6FBF73))
internal val NOT_MOVED = JBColor(Color(0xC0392B), Color(0xE8836E))
