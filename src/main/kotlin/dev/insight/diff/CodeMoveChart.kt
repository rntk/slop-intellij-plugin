package dev.insight.diff

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.accessibleAs
import dev.insight.ui.focusOnPress
import dev.insight.ui.installContextKeys
import dev.insight.ui.itemAnnouncement
import dev.insight.ui.itemNavigation
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Line2D
import javax.swing.AbstractAction
import javax.swing.Icon
import javax.swing.KeyStroke
import kotlin.math.abs
import kotlin.math.roundToInt

/** What a Context request on the moves chart is about: one file, or a move of code from a file to another. */
internal sealed interface MoveContext {
    data class File(
        val path: String,
    ) : MoveContext

    data class Move(
        val selection: MoveSelection,
        /** The block pointed at; null where only the files are, as on a line of the chart. */
        val block: MovedBlock? = null,
    ) : MoveContext
}

/**
 * Files that lost code on the left, the files that received it on the right; a line's width is the number of moved
 * lines. With a [focus] file, only that file fans out to its destinations, to the code that stayed and to the code
 * removed without reappearing elsewhere, each placed by its share of the file. Clicking a line or a destination selects
 * that move, so its diffs can be shown beside the chart. With Tab the chart takes keyboard focus: the arrow keys move between
 * the files and then the lines, and Enter or Space does what a click on the current one does.
 */
internal class CodeMoveChart(
    internal val moves: CodeMoves,
    internal val focus: String?,
    chartWidth: Int,
    /** Shows the diffs of a move, chosen by clicking its line or its destination. */
    private val select: (MoveSelection) -> Unit,
    /** Shows one source file on its own. */
    private val focusSource: (String) -> Unit,
    /** Asks the host for the Context menu or picker of a file or a move, from a right-click or the keyboard. */
    private val onContext: ContextRequest<MoveContext>? = null,
    /** Viewed files get a check mark, and V toggles the file under the pointer or the keyboard; null leaves both out. */
    private val marks: ViewedMarks? = null,
    private val pointerPosition: (CodeMoveChart) -> Point? = { chart ->
        if (chart.isShowing && !GraphicsEnvironment.isHeadless()) chart.mousePosition else null
    },
) : AccessibleCanvas() {
    internal data class Node(
        val label: String,
        val tooltip: String,
        val selection: MoveSelection?,
        val color: Color,
        val left: Boolean,
        val y: Int,
        val bounds: Rectangle,
        val source: String? = null,
    )

    internal data class Link(
        val from: Node,
        val to: Node,
        val selection: MoveSelection,
        val lines: Int,
        val stroke: Float,
        val color: Color,
        val tooltip: String,
    )

    private var initialized = false
    internal lateinit var chartFont: Font
        private set
    private lateinit var metrics: FontMetrics
    private var row = 0
    private var top = 0
    private var leftX = 0
    private var rightX = 0
    private var totalWidth = chartWidth

    /** The width the columns spread over; the chart is wider when its labels need more room. */
    internal var chartWidth: Int = chartWidth
        set(value) {
            if (field == value) return
            field = value
            rebuildLayout()
        }
    private val source = focus?.let { path -> moves.sources.firstOrNull { it.path == path } }
    internal var nodes: List<Node> = emptyList()
        private set
    internal var links: List<Link> = emptyList()
        private set

    /** The move whose diffs are shown; its line is drawn over the others, which fade. */
    internal var selected: MoveSelection? = null
        set(value) {
            field = value
            repaint()
        }
    private val overview: String

    /** The files, then the lines, in the order the keyboard visits them. */
    private var items: List<Any> = emptyList()

    /** Index into [items] of the file or line the keyboard is on, or -1. */
    private var current = -1

    init {
        rebuildLayout()
        overview = "${links.size} moves of code between ${nodes.size} files" + (focus?.let { ", from $it" } ?: "")
        accessibleAs("Code move chart", overview)
        toolTipText = ""
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.button != MouseEvent.BUTTON1) return
                    val node = nodeAt(e)
                    if (node != null) activate(node) else linkAt(e)?.let(::activate)
                }
            },
        )
        if (onContext != null) {
            onContextClick({ point -> (nodeAt(point)?.let(::contextOf) ?: linkAt(point)?.let { contextOf(it.selection) }) }, onContext)
            installContextKeys(
                this,
                { items.getOrNull(current)?.let(::boundsOf) },
                { at -> contextOfItem(items.getOrNull(current))?.let { onContext(it, at, false) } },
                { at -> contextOfItem(items.getOrNull(current))?.let { onContext(it, at, true) } },
            )
        }
        addMouseMotionListener(
            object : MouseAdapter() {
                override fun mouseMoved(e: MouseEvent) {
                    cursor =
                        if (nodeAt(e) == null &&
                            linkAt(e) == null
                        ) {
                            Cursor.getDefaultCursor()
                        } else {
                            Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                        }
                }
            },
        )
        if (items.isNotEmpty()) {
            focusOnPress()
            itemNavigation({ items.size }, { current }, ::moveTo) { index ->
                when (val item = items.getOrNull(index)) {
                    is Node -> activate(item)
                    is Link -> activate(item)
                }
            }
        }
        if (marks != null) {
            getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke("V"), TOGGLE_VIEWED)
            actionMap.put(
                TOGGLE_VIEWED,
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent) {
                        val node = pointerPosition(this@CodeMoveChart)?.let(::nodeAt) ?: items.getOrNull(current) as? Node ?: return
                        pathOf(node)?.let(marks::toggle)
                    }
                },
            )
        }
        initialized = true
    }

    /** The file [node] stands for; null for the code that stayed or was removed. */
    private fun pathOf(node: Node): String? = node.source ?: if (node.left) node.selection?.source else node.selection?.target

    internal fun isViewed(node: Node): Boolean = marks != null && pathOf(node)?.let(marks.isViewed) == true

    override fun updateUI() {
        super.updateUI()
        if (initialized) rebuildLayout()
    }

    private fun rebuildLayout() {
        val base = JBFont.small()
        chartFont = base.deriveFont(base.size2D * FONT_SCALE)
        metrics = getFontMetrics(chartFont)
        row = metrics.height + JBUI.scale(8)
        top = metrics.height + JBUI.scale(16)
        val built = if (source != null) fan(source) else flows()
        nodes = built.first
        links = built.second
        items = nodes + links
        preferredSize = Dimension(totalWidth, top + maxOf(1, nodes.count { it.left }, nodes.count { !it.left }) * row + JBUI.scale(8))
        revalidate()
        repaint()
    }

    /** What a click on [node] does, for the mouse and for Enter and Space alike. */
    private fun activate(node: Node) {
        when {
            node.source != null -> focusSource(node.source)
            node.selection != null -> select(node.selection)
        }
    }

    private fun activate(link: Link) = select(link.selection)

    /** What the Context picker covers for [node]: its file, or for a destination fanned out of the focused file, that move. */
    private fun contextOf(node: Node): MoveContext =
        when {
            node.left -> MoveContext.File(node.source ?: node.selection!!.source)
            source == null -> MoveContext.File(node.selection!!.target!!)
            else -> contextOf(node.selection!!)
        }

    private fun contextOf(selection: MoveSelection): MoveContext =
        if (selection.target == null) MoveContext.File(selection.source) else MoveContext.Move(selection)

    private fun contextOfItem(item: Any?): MoveContext? =
        when (item) {
            is Node -> contextOf(item)
            is Link -> contextOf(item.selection)
            else -> null
        }

    private fun boundsOf(item: Any): Rectangle? =
        when (item) {
            is Node -> item.bounds
            is Link -> Rectangle(leftX, minOf(item.from.y, item.to.y), rightX - leftX, abs(item.to.y - item.from.y) + 1)
            else -> null
        }

    private fun moveTo(index: Int) {
        current = index
        val item = items.getOrNull(index)
        accessibleContext?.accessibleDescription =
            itemAnnouncement(
                overview,
                when (item) {
                    is Node -> "${if (item.left) "before" else "after"} file ${item.label}" + if (isViewed(item)) ", viewed" else ""
                    is Link -> "move ${plain(item.tooltip)}"
                    else -> null
                },
                index,
                items.size,
            )
        when (item) {
            is Node -> scrollRectToVisible(item.bounds)
            is Link ->
                scrollRectToVisible(
                    Rectangle(leftX, minOf(item.from.y, item.to.y), rightX - leftX, abs(item.to.y - item.from.y) + 1),
                )
        }
        repaint()
    }

    /** Every source file with its destinations; clicking a source shows it on its own. */
    private fun flows(): Pair<List<Node>, List<Link>> {
        val destinations =
            moves.sources
                .flatMap { it.targets }
                .groupBy { it.path }
                .map { (path, targets) ->
                    path to targets.sumOf { it.lines }
                }.sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
        val rows = maxOf(moves.sources.size, destinations.size)
        val names = shortNames(moves.sources.map { it.path } + destinations.map { it.first })
        val leftLabels = moves.sources.map { file -> "${names.getValue(file.path)}  ${percent(file.share(file.moved))} moved" }
        val rightLabels = destinations.map { (path, lines) -> "${names.getValue(path)}  $lines lines" }
        totalWidth = placeColumns(leftLabels, rightLabels)
        val left =
            moves.sources.zip(leftLabels).mapIndexed { index, (file, label) ->
                val share = percent(file.share(file.moved))
                node(
                    label,
                    left = true,
                    y = rowY(index, moves.sources.size, rows),
                    color =
                        PALETTE[
                            index %
                                PALETTE.size,
                        ],
                    selection = null,
                    source = file.path,
                    tooltip = "<b>${escape(
                        file.path,
                    )}</b><br>$share of ${file.lines} lines moved to ${files(file.targets.size)} · click to show this file alone",
                )
            }
        // A destination shows the move that brought it the most code.
        val largest =
            moves.sources
                .flatMap { file -> file.targets.map { file.path to it } }
                .groupBy { it.second.path }
                .mapValues { (_, list) -> list.maxBy { it.second.lines }.first }
        val right =
            destinations.mapIndexed { index, (path, lines) ->
                node(
                    rightLabels[index],
                    left = false,
                    y = rowY(index, destinations.size, rows),
                    color = UIUtil.getLabelForeground(),
                    selection = MoveSelection(largest.getValue(path), path),
                    tooltip = "<b>${escape(
                        path,
                    )}</b><br>Received $lines moved lines · click to compare it with the file that gave it the most",
                )
            }
        val byPath = right.associateBy { it.selection?.target }
        val max = moves.sources.flatMap { it.targets }.maxOfOrNull { it.lines } ?: 1
        val links =
            moves.sources.zip(left).flatMap { (file, from) ->
                file.targets.map { target ->
                    val to = byPath.getValue(target.path)
                    Link(
                        from,
                        to,
                        MoveSelection(file.path, target.path),
                        target.lines,
                        stroke(target.lines, max),
                        from.color,
                        "${escape(
                            file.path,
                        )} → ${escape(target.path)}<br>${target.lines} lines · ${percent(file.share(target.lines))} of the file" +
                            blocks(target),
                    )
                }
            }
        return left + right to links
    }

    /** One file fanning out to where its code went, ordered by share. */
    private fun fan(file: FileMoves): Pair<List<Node>, List<Link>> {
        data class Share(
            val label: String,
            val lines: Int,
            val selection: MoveSelection,
            val color: Color,
            val tooltip: String,
        )
        val names = shortNames(listOf(file.path) + file.targets.map { it.path })
        val alone = MoveSelection(file.path, null)
        val stayed = alone.copy(part = SourcePart.STAYED)
        val removed = alone.copy(part = SourcePart.REMOVED)
        val shares =
            file.targets.mapIndexed { index, target ->
                Share(
                    names.getValue(target.path),
                    target.lines,
                    MoveSelection(file.path, target.path),
                    PALETTE[index % PALETTE.size],
                    "${escape(file.path)} → ${escape(target.path)}<br>${target.lines} lines" + blocks(target),
                )
            } +
                listOfNotNull(
                    Share("Stayed", file.stayed, stayed, STAYED, "Lines of the file that the change kept").takeIf { file.stayed > 0 },
                    Share("Removed", file.deleted, removed, REMOVED, "Lines removed or rewritten without reappearing in another file")
                        .takeIf { file.deleted > 0 },
                )
        val sorted = shares.sortedByDescending { it.lines }
        val rows = maxOf(1, sorted.size)
        val originLabel = names.getValue(file.path)
        totalWidth = placeColumns(listOf(originLabel), sorted.map { "${percent(file.share(it.lines))}  ${it.label}" })
        val origin =
            node(
                originLabel,
                left = true,
                y = top + rows * row / 2,
                color = UIUtil.getLabelForeground(),
                selection = alone,
                tooltip = "<b>${escape(file.path)}</b><br>${file.lines} significant lines before the change · click to show its diff",
            )
        val max = sorted.maxOfOrNull { it.lines } ?: 1
        val right =
            sorted.mapIndexed { index, share ->
                node(
                    "${percent(file.share(share.lines))}  ${share.label}",
                    left = false,
                    y = rowY(index, sorted.size, rows),
                    color = share.color,
                    selection = share.selection,
                    tooltip = share.tooltip + "<br>${percent(file.share(share.lines))} of ${file.lines} lines",
                )
            }
        val links =
            sorted.zip(right).map { (share, to) ->
                Link(origin, to, share.selection, share.lines, stroke(share.lines, max), share.color, share.tooltip)
            }
        return listOf(origin) + right to links
    }

    private fun rowY(
        index: Int,
        count: Int,
        rows: Int,
    ): Int = top + ((rows - count) * row) / 2 + index * row + row / 2

    private fun placeColumns(
        leftLabels: List<String>,
        rightLabels: List<String>,
    ): Int {
        val gap = JBUI.scale(8)
        val check = if (marks != null) CHECK.iconWidth + JBUI.scale(CHECK_GAP) else 0
        val defaultLeft = (chartWidth * 0.38).roundToInt()
        val defaultRight = (chartWidth * 0.62).roundToInt()
        val maxLeft = leftLabels.maxOfOrNull(metrics::stringWidth) ?: 0
        leftX = maxOf(defaultLeft, maxLeft + check + gap * 2)
        rightX = leftX + (defaultRight - defaultLeft)
        val maxRight = rightLabels.maxOfOrNull(metrics::stringWidth) ?: 0
        return maxOf(rightX + (chartWidth - defaultRight), rightX + maxRight + check + gap * 2)
    }

    private fun node(
        label: String,
        left: Boolean,
        y: Int,
        color: Color,
        selection: MoveSelection?,
        tooltip: String,
        source: String? = null,
    ): Node {
        val gap = JBUI.scale(8)
        val text = label
        val width = metrics.stringWidth(text)
        val x = if (left) leftX - gap - width else rightX + gap
        return Node(text, tooltip, selection, color, left, y, Rectangle(x, y - metrics.height / 2, width, metrics.height), source)
    }

    private fun stroke(
        lines: Int,
        max: Int,
    ): Float = JBUIScale.scale(1.5f) + JBUIScale.scale(10f) * lines / maxOf(1, max)

    private fun nodeAt(event: MouseEvent) = nodeAt(event.point)

    private fun nodeAt(point: Point) = nodes.firstOrNull { it.bounds.contains(point) }

    private fun linkAt(event: MouseEvent) = linkAt(event.point)

    private fun linkAt(point: Point) =
        links
            .filter {
                Line2D.ptSegDist(
                    leftX.toDouble(),
                    it.from.y.toDouble(),
                    rightX.toDouble(),
                    it.to.y.toDouble(),
                    point.x.toDouble(),
                    point.y.toDouble(),
                ) <=
                    maxOf(JBUI.scale(4).toDouble(), it.stroke / 2.0)
            }.maxByOrNull { it.stroke }

    override fun getToolTipText(event: MouseEvent): String? =
        (nodeAt(event)?.let { it.tooltip + viewedHint(it) } ?: linkAt(event)?.tooltip)?.let { "<html>$it</html>" }

    private fun viewedHint(node: Node): String {
        if (marks == null || pathOf(node) == null) return ""
        val key = if (isViewed(node)) "diff.moves.document.viewed.unmark" else "diff.moves.document.viewed.mark"
        return "<br>" + InsightBundle.message(key)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = UIUtil.getListBackground()
            g2.fillRect(0, 0, width, height)
            g2.font = chartFont
            g2.color = UIUtil.getContextHelpForeground()

            fun centered(
                text: String,
                x: Int,
            ) = g2.drawString(text, x - metrics.stringWidth(text) / 2, metrics.ascent + JBUI.scale(4))
            centered("Before", leftX)
            centered("After", rightX)
            g2.color = ColorUtil.withAlpha(UIUtil.getContextHelpForeground(), 0.3)
            g2.drawLine(leftX, top - JBUI.scale(4), leftX, height - JBUI.scale(4))
            g2.drawLine(rightX, top - JBUI.scale(4), rightX, height - JBUI.scale(4))
            // The selected move is drawn last and opaque; a source file on its own stands for both what stayed and what was removed.
            val chosen = selected

            fun isChosen(link: Link) =
                link.selection == chosen || (chosen?.target == null && chosen?.part == null && link.selection.copy(part = null) == chosen)
            links.sortedWith(compareBy<Link> { isChosen(it) }.thenByDescending { it.stroke }).forEach {
                g2.color =
                    ColorUtil.withAlpha(
                        it.color,
                        when {
                            chosen == null -> 0.7
                            isChosen(it) -> 1.0
                            else -> 0.25
                        },
                    )
                g2.stroke = BasicStroke(it.stroke, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g2.drawLine(leftX, it.from.y, rightX, it.to.y)
            }
            if (hasFocus()) {
                g2.color = JBUI.CurrentTheme.Focus.focusColor()
                g2.stroke = BasicStroke(JBUI.scale(2).toFloat())
                when (val item = items.getOrNull(current)) {
                    is Node -> {
                        val pad = JBUI.scale(2)
                        g2.drawRoundRect(
                            item.bounds.x - pad,
                            item.bounds.y - pad,
                            item.bounds.width + 2 * pad,
                            item.bounds.height + 2 * pad,
                            JBUI.scale(6),
                            JBUI.scale(6),
                        )
                    }
                    is Link -> {
                        val margin = JBUI.scale(3)
                        g2.stroke = BasicStroke(item.stroke + 2 * margin, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                        g2.color = ColorUtil.withAlpha(JBUI.CurrentTheme.Focus.focusColor(), 0.45)
                        g2.drawLine(leftX, item.from.y, rightX, item.to.y)
                    }
                }
            }
            val dot = JBUI.scale(7)
            nodes.forEach {
                g2.color = it.color
                g2.fillOval((if (it.left) leftX else rightX) - dot / 2, it.y - dot / 2, dot, dot)
                g2.drawString(it.label, it.bounds.x, it.bounds.y + metrics.ascent)
                if (isViewed(it)) {
                    val gap = JBUI.scale(CHECK_GAP)
                    val x = if (it.left) it.bounds.x - gap - CHECK.iconWidth else it.bounds.x + it.bounds.width + gap
                    CHECK.paintIcon(this, g2, x, it.y - CHECK.iconHeight / 2)
                }
            }
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val FONT_SCALE = 1.2f
        const val TOGGLE_VIEWED = "move-chart-viewed"
        const val CHECK_GAP = 4
        val CHECK: Icon = AllIcons.Actions.Checked
        val PALETTE = listOf(0x3A2BD9, 0x9B4DE0, 0xE8517A, 0xF28C1F, 0xD9A400, 0x1E8C93).map { JBColor(Color(it), Color(it).brighter()) }
        val STAYED = JBColor(Color(0x7F8C8D), Color(0x9AA5A6))
        val REMOVED = JBColor(Color(0xC0392B), Color(0xE8836E))

        fun percent(share: Double): String = if (share > 0 && share < 0.01) "<1%" else "${(share * 100).roundToInt()}%"

        fun files(count: Int) = if (count == 1) "1 file" else "$count files"

        fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        /** A tooltip as plain text for a screen reader. */
        fun plain(html: String) =
            html
                .replace("<br>", ", ")
                .replace(Regex("<[^>]*>"), "")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&")

        fun blocks(target: MoveTarget): String =
            "<br>" +
                target.blocks.take(8).joinToString("<br>") {
                    "lines ${it.fromLines.first}–${it.fromLines.last} → ${it.toLines.first}–${it.toLines.last}"
                } + if (target.blocks.size > 8) "<br>… ${target.blocks.size - 8} more" else ""

        /** File names, with as many parent directories as it takes to tell equal names apart. */
        fun shortNames(paths: List<String>): Map<String, String> {
            val distinct = paths.distinct()

            fun name(
                path: String,
                depth: Int,
            ) = path.split('/').takeLast(depth).joinToString("/")
            return distinct.associateWith { path ->
                var depth = 1
                while (depth < path.count { it == '/' } + 1 && distinct.any { it != path && name(it, depth) == name(path, depth) }) depth++
                name(path, depth)
            }
        }
    }
}
