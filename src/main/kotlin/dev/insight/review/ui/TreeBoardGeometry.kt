package dev.insight.review.ui

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.insight.review.LineChartMetric
import dev.insight.review.ReviewLineChart
import dev.insight.review.TreeBoardNode
import dev.insight.review.TreeBrief
import dev.insight.review.WrappedSummaryLine
import dev.insight.review.wrapSummaryText
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Rectangle
import java.util.Locale
import kotlin.math.roundToInt

/** Rows of the tree in world coordinates: where each starts, how tall it is, and the summary blocks beneath files. */
internal class RowLayout(
    val tops: DoubleArray,
    val heights: DoubleArray,
    val totalHeight: Double,
    val summaries: Map<Int, WrappedSummaryBlock>,
)

internal data class WrappedSummaryBlock(
    val lines: List<WrappedSummaryLine>,
    val lineHeight: Double,
    val blockWidth: Double,
    val blockHeight: Double,
)

/** Between the briefs of a row that has two. */
internal const val TREE_BRIEF_SEPARATOR = "   ·   "

internal fun treeNumber(value: Long) = String.format(Locale.US, "%,d", value)

internal fun treeFileCount(files: Int) = "${treeNumber(files.toLong())} ${if (files == 1) "file" else "files"}"

/**
 * Sizes and positions of everything in the tree's rows. World coordinates ignore pan and zoom; screen bounds apply them.
 * Measured widths and the row layout are cached until [invalidateWidths] or [invalidateLayout].
 */
internal class TreeBoardGeometry(
    private val state: TreeBoardState,
    private val fontMetrics: (Font) -> FontMetrics,
) {
    private val board get() = state.board
    private val viewport get() = state.viewport
    private val briefs get() = state.briefs
    private val metric = state.chart.metric

    private var cachedRowLayout: RowLayout? = null
    private var briefStartByParentAtZoom: Pair<Double, Map<Int?, Double>>? = null
    private var cachedTreeRight: Double? = null
    private var cachedUnfoldedRight: Pair<Any?, Double>? = null

    fun invalidateLayout() {
        cachedRowLayout = null
        invalidateWidths()
    }

    fun invalidateWidths() {
        briefStartByParentAtZoom = null
        cachedTreeRight = null
    }

    val rowHeight get() = JBUI.scale(24).toDouble()
    private val indentStep get() = JBUI.scale(28).toDouble()
    private val connectorStub get() = JBUI.scale(16).toDouble()
    val toggleWidth get() = JBUI.scale(16).toDouble()
    val focusButtonWidth get() = JBUI.scale(22)
    val connectionButtonWidth get() = JBUI.scale(22)
    val briefButtonWidth get() = JBUI.scale(22)
    val summaryButtonWidth get() = JBUI.scale(22)
    val previewButtonWidth get() = JBUI.scale(22)
    val viewedButtonWidth get() = JBUI.scale(22)
    private val briefGap get() = JBUI.scale(12)
    private val summaryMaxWorldWidth get() = JBUI.scale(520).toDouble()
    val summaryPadX get() = JBUI.scale(8).toDouble()
    val summaryPadY get() = JBUI.scale(5).toDouble()
    val summaryTopGap get() = JBUI.scale(2).toDouble()
    private val summaryBottomGap get() = JBUI.scale(6).toDouble()
    val summaryIndent get() = JBUI.scale(4).toDouble()
    val familyDotSpace get() = JBUI.scale(10)

    private fun baseMonospaceFont(): Font {
        val editorFont =
            runCatching {
                EditorColorsManager.getInstance().globalScheme.getFont(EditorFontType.PLAIN)
            }.getOrNull()
        val base = editorFont ?: Font(Font.MONOSPACED, Font.PLAIN, JBFont.label().size)
        return base.deriveFont(JBFont.label().size2D * FONT_RATIO)
    }

    private fun baseSummaryFont(): Font = JBFont.small().let { it.deriveFont(it.size2D * SUMMARY_FONT_SCALE) }

    fun rowTopWorld(index: Int): Double = rowLayout().tops.getOrElse(index) { index * rowHeight }

    fun rowHeaderBottomWorld(index: Int): Double = rowTopWorld(index) + rowHeight

    fun rowBottomWorld(index: Int): Double = rowTopWorld(index) + rowLayout().heights.getOrElse(index) { rowHeight }

    fun rowCenterWorld(index: Int): Double = rowTopWorld(index) + rowHeight / 2.0

    fun columnWorldX(col: Int): Double = col * indentStep + JBUI.scale(6).toDouble()

    fun nodeContentStartWorldX(depth: Int): Double = if (depth == 0) 0.0 else columnWorldX(depth - 1) + connectorStub

    fun rowLayout(): RowLayout {
        cachedRowLayout?.let { return it }
        val count = board.nodes.size
        val tops = DoubleArray(count)
        val heights = DoubleArray(count)
        val summaries = LinkedHashMap<Int, WrappedSummaryBlock>()
        val metrics = fontMetrics(baseSummaryFont())
        val lineHeight = metrics.height.coerceAtLeast(1).toDouble()
        val wrapWidth = (summaryMaxWorldWidth - summaryPadX * 2).roundToInt().coerceAtLeast(80)
        var y = 0.0
        for (i in 0 until count) {
            val node = board.nodes[i]
            tops[i] = y
            val summaryText =
                if (node.entry.kind == ReviewLineChart.Kind.FILE && node.entry.path in state.expandedSummaryPaths) {
                    state.fileSummaries[node.entry.path]
                } else {
                    null
                }
            val wrapped = summaryText?.let { wrapSummaryText(it, wrapWidth, metrics::stringWidth) }.orEmpty()
            val height =
                if (wrapped.isNotEmpty()) {
                    val maxLineWidth = wrapped.maxOf { metrics.stringWidth(it.text) }.toDouble()
                    val blockWidth = maxLineWidth + summaryPadX * 2
                    val blockHeight = wrapped.size * lineHeight + summaryPadY * 2
                    summaries[i] = WrappedSummaryBlock(wrapped, lineHeight, blockWidth, blockHeight)
                    rowHeight + summaryTopGap + blockHeight + summaryBottomGap
                } else {
                    rowHeight
                }
            heights[i] = height
            y += height
        }
        return RowLayout(tops, heights, y, summaries).also { cachedRowLayout = it }
    }

    fun rowIndexAtWorldY(wy: Double): Int {
        val layout = rowLayout()
        val count = layout.tops.size
        if (count == 0 || wy < layout.tops[0]) return -1
        var lo = 0
        var hi = count - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (layout.tops[mid] <= wy) lo = mid + 1 else hi = mid - 1
        }
        val index = hi
        if (index < 0 || index >= count) return -1
        return if (wy < layout.tops[index] + layout.heights[index]) index else -1
    }

    fun visibleRowRange(
        worldTop: Double,
        worldBottom: Double,
    ): IntRange {
        val layout = rowLayout()
        val count = layout.tops.size
        if (count == 0) return IntRange.EMPTY
        var lo = 0
        var hi = count - 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (layout.tops[mid] + layout.heights[mid] <= worldTop) lo = mid + 1 else hi = mid
        }
        val first = lo.coerceIn(0, count - 1)
        lo = first
        hi = count - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (layout.tops[mid] <= worldBottom) lo = mid + 1 else hi = mid - 1
        }
        val last = hi.coerceIn(-1, count - 1)
        return if (first <= last) first..last else IntRange.EMPTY
    }

    fun scaledFont(bold: Boolean): Font {
        val base = baseMonospaceFont()
        val derived = base.deriveFont((base.size2D * viewport.zoom).toFloat().coerceAtLeast(6f))
        return if (bold) derived.deriveFont(derived.style or Font.BOLD) else derived
    }

    fun scaledSummaryFont(): Font {
        val base = baseSummaryFont()
        return base.deriveFont((base.size2D * viewport.zoom).toFloat().coerceAtLeast(6f))
    }

    fun nodeLabel(node: TreeBoardNode): String =
        when {
            node.depth == 0 -> if (node.entry.path.isEmpty()) "${state.rootLabel}/" else "${state.rootLabel} (${node.entry.path})/"
            node.entry.directory -> "${node.entry.label}/"
            else -> node.entry.label
        }

    fun nodeBadge(
        node: TreeBoardNode,
        collapsed: Boolean = node.collapsed,
    ): String = if (collapsed && metric != LineChartMetric.ITEMS) "  (${treeFileCount(node.entry.files)})" else ""

    fun metricColumnChars(): Int = maxOf(METRIC_MIN_CHARS, treeNumber(state.chart.root.value).length + METRIC_LEADER_PADDING)

    fun metricColumnWorldWidth(): Double = metricColumnChars() * fontMetrics(baseMonospaceFont()).charWidth('0').coerceAtLeast(1).toDouble()

    val metricGapWorld: Double get() = JBUI.scale(12).toDouble()

    private val metricPadLeftWorld: Double get() = JBUI.scale(6).toDouble()

    fun metricLaneWorldWidth(): Double = metricColumnWorldWidth() + metricGapWorld + metricPadLeftWorld

    fun hasFamilyDot(node: TreeBoardNode): Boolean =
        node.entry.kind == ReviewLineChart.Kind.FILE && state.railFamily(node.entry.path) != null

    fun rowContentScreenWidth(
        node: TreeBoardNode,
        boldMetrics: FontMetrics,
        plainMetrics: FontMetrics,
    ): Int {
        val labelWidth = boldMetrics.stringWidth(nodeLabel(node))
        val badgeWidth = plainMetrics.stringWidth(nodeBadge(node))
        val toggleScreen = if (node.collapsible) (toggleWidth * viewport.zoom).roundToInt() else 0
        val dotScreen = if (hasFamilyDot(node)) (familyDotSpace * viewport.zoom).roundToInt() else 0
        val padRight = (JBUI.scale(10) * viewport.zoom).roundToInt()
        return toggleScreen + dotScreen + labelWidth + badgeWidth + padRight + buttonScreenWidth(node)
    }

    fun showRowActions(node: TreeBoardNode): Boolean =
        node.index == state.hoveredIndex ||
            node.index == state.cursorIndex ||
            node.entry.path == state.focusSelection?.path ||
            node.entry.path == state.pinnedPreviewPath

    fun hasFocusButton(node: TreeBoardNode): Boolean =
        state.offersFocus &&
            node.depth > 0 &&
            (node.entry.kind == ReviewLineChart.Kind.FILE || node.entry.kind == ReviewLineChart.Kind.DIRECTORY)

    fun hasConnectionButton(node: TreeBoardNode): Boolean = state.offersConnections && node.entry.kind == ReviewLineChart.Kind.FILE

    fun hasBriefButton(node: TreeBoardNode): Boolean = state.offersBriefs && node.entry.kind == ReviewLineChart.Kind.FILE

    fun hasSummaryButton(node: TreeBoardNode): Boolean =
        node.entry.kind == ReviewLineChart.Kind.FILE && node.entry.path in state.fileSummaries

    fun hasPreviewButton(node: TreeBoardNode): Boolean =
        node.entry.kind == ReviewLineChart.Kind.FILE || node.entry.kind == ReviewLineChart.Kind.DIRECTORY

    fun buttonScreenWidth(node: TreeBoardNode): Int {
        var width = 0
        if (state.canMarkViewed(node)) width += (viewedButtonWidth * viewport.zoom).roundToInt()
        if (hasPreviewButton(node)) width += (previewButtonWidth * viewport.zoom).roundToInt()
        if (hasFocusButton(node)) width += (focusButtonWidth * viewport.zoom).roundToInt()
        if (hasConnectionButton(node)) width += (connectionButtonWidth * viewport.zoom).roundToInt()
        if (hasBriefButton(node)) width += (briefButtonWidth * viewport.zoom).roundToInt()
        if (hasSummaryButton(node)) width += (summaryButtonWidth * viewport.zoom).roundToInt()
        return width
    }

    private fun buttonWorldWidth(node: TreeBoardNode): Int {
        var width = 0
        if (state.canMarkViewed(node)) width += viewedButtonWidth
        if (hasPreviewButton(node)) width += previewButtonWidth
        if (hasFocusButton(node)) width += focusButtonWidth
        if (hasConnectionButton(node)) width += connectionButtonWidth
        if (hasBriefButton(node)) width += briefButtonWidth
        if (hasSummaryButton(node)) width += summaryButtonWidth
        return width
    }

    fun connectionButtonBounds(node: TreeBoardNode): Rectangle? {
        if (!hasConnectionButton(node)) return null
        val width = (connectionButtonWidth * viewport.zoom).roundToInt()
        val row = rowScreenBounds(node)
        return Rectangle(row.x + row.width - width, row.y, width, row.height)
    }

    fun focusButtonBounds(node: TreeBoardNode): Rectangle? {
        if (!hasFocusButton(node)) return null
        val width = (focusButtonWidth * viewport.zoom).roundToInt()
        val connWidth = if (hasConnectionButton(node)) (connectionButtonWidth * viewport.zoom).roundToInt() else 0
        val row = rowScreenBounds(node)
        return Rectangle(row.x + row.width - connWidth - width, row.y, width, row.height)
    }

    fun briefButtonBounds(node: TreeBoardNode): Rectangle? {
        if (!hasBriefButton(node)) return null
        val width = (briefButtonWidth * viewport.zoom).roundToInt()
        val connWidth = if (hasConnectionButton(node)) (connectionButtonWidth * viewport.zoom).roundToInt() else 0
        val focusWidth = if (hasFocusButton(node)) (focusButtonWidth * viewport.zoom).roundToInt() else 0
        val row = rowScreenBounds(node)
        return Rectangle(row.x + row.width - connWidth - focusWidth - width, row.y, width, row.height)
    }

    fun summaryButtonBounds(node: TreeBoardNode): Rectangle? {
        if (!hasSummaryButton(node)) return null
        val width = (summaryButtonWidth * viewport.zoom).roundToInt()
        val connWidth = if (hasConnectionButton(node)) (connectionButtonWidth * viewport.zoom).roundToInt() else 0
        val focusWidth = if (hasFocusButton(node)) (focusButtonWidth * viewport.zoom).roundToInt() else 0
        val briefWidth = if (hasBriefButton(node)) (briefButtonWidth * viewport.zoom).roundToInt() else 0
        val row = rowScreenBounds(node)
        return Rectangle(row.x + row.width - connWidth - focusWidth - briefWidth - width, row.y, width, row.height)
    }

    fun previewButtonBounds(node: TreeBoardNode): Rectangle? {
        if (!hasPreviewButton(node)) return null
        val width = (previewButtonWidth * viewport.zoom).roundToInt()
        val viewedWidth = if (state.canMarkViewed(node)) (viewedButtonWidth * viewport.zoom).roundToInt() else 0
        val others = buttonScreenWidth(node) - width - viewedWidth
        val row = rowScreenBounds(node)
        return Rectangle(row.x + row.width - others - width, row.y, width, row.height)
    }

    fun viewedButtonBounds(node: TreeBoardNode): Rectangle? {
        if (!state.canMarkViewed(node)) return null
        val width = (viewedButtonWidth * viewport.zoom).roundToInt()
        val row = rowScreenBounds(node)
        return Rectangle(row.x + row.width - buttonScreenWidth(node), row.y, width, row.height)
    }

    fun summaryBlockScreenBounds(node: TreeBoardNode): Rectangle? {
        val block = rowLayout().summaries[node.index] ?: return null
        val x = viewport.worldToScreenX(nodeContentStartWorldX(node.depth) + summaryIndent).roundToInt()
        val y = viewport.worldToScreenY(rowHeaderBottomWorld(node.index) + summaryTopGap).roundToInt()
        val w = (block.blockWidth * viewport.zoom).roundToInt().coerceAtLeast(16)
        val h = (block.blockHeight * viewport.zoom).roundToInt().coerceAtLeast(12)
        return Rectangle(x, y, w, h)
    }

    /** The one-line briefs beside [path]: the file's own summary, or how it links with the briefed file. */
    fun briefSegments(path: String): List<BriefSegment> {
        val current = briefs ?: return emptyList()

        fun text(
            brief: TreeBrief?,
            pending: String,
        ) = when (brief) {
            null -> null
            TreeBrief.Pending -> pending
            TreeBrief.Failed -> "summary unavailable"
            is TreeBrief.Ready -> brief.text
        }
        if (path == current.path) {
            val file = text(current.file, "summarizing…") ?: return emptyList()
            return listOf(BriefSegment("— ", state.accentColor, file, current.file is TreeBrief.Ready))
        }
        val incoming = current.incoming[path]
        val outgoing = current.outgoing[path]
        return listOfNotNull(
            text(incoming, "…")?.let { BriefSegment("→ ", TreeBoardPalette.incoming, it, incoming is TreeBrief.Ready) },
            text(outgoing, "…")?.let { BriefSegment("← ", TreeBoardPalette.outgoing, it, outgoing is TreeBrief.Ready) },
        )
    }

    private fun rowHeaderRightUnpanned(
        node: TreeBoardNode,
        boldMetrics: FontMetrics,
        plainMetrics: FontMetrics,
    ): Double = nodeContentStartWorldX(node.depth) * viewport.zoom + rowContentScreenWidth(node, boldMetrics, plainMetrics)

    private fun briefStartByParent(
        boldMetrics: FontMetrics,
        plainMetrics: FontMetrics,
    ): Map<Int?, Double> {
        briefStartByParentAtZoom?.takeIf { it.first == viewport.zoom }?.let { return it.second }
        if (briefs == null) return emptyMap<Int?, Double>().also { briefStartByParentAtZoom = viewport.zoom to it }
        val gap = briefGap * viewport.zoom
        val maxByParent = HashMap<Int?, Double>()
        for (node in board.nodes) {
            if (briefSegments(node.entry.path).isEmpty()) continue
            val right = rowHeaderRightUnpanned(node, boldMetrics, plainMetrics)
            val prev = maxByParent[node.parentIndex]
            if (prev == null || right > prev) maxByParent[node.parentIndex] = right
        }
        val starts = maxByParent.mapValues { (_, right) -> right + gap }
        briefStartByParentAtZoom = viewport.zoom to starts
        return starts
    }

    fun briefStartUnpanned(
        node: TreeBoardNode,
        boldMetrics: FontMetrics,
        plainMetrics: FontMetrics,
    ): Double? {
        if (briefSegments(node.entry.path).isEmpty()) return null
        return briefStartByParent(boldMetrics, plainMetrics)[node.parentIndex]
    }

    private fun briefTextWidth(
        segments: List<BriefSegment>,
        metrics: FontMetrics,
    ): Int {
        if (segments.isEmpty()) return 0
        val separator = metrics.stringWidth(TREE_BRIEF_SEPARATOR) * (segments.size - 1)
        return segments.sumOf { metrics.stringWidth(it.prefix) + metrics.stringWidth(it.text) } + separator
    }

    fun briefRightUnpanned(
        node: TreeBoardNode,
        boldMetrics: FontMetrics,
        plainMetrics: FontMetrics,
    ): Double? =
        briefStartUnpanned(node, boldMetrics, plainMetrics)?.let {
            it + briefTextWidth(briefSegments(node.entry.path), plainMetrics)
        }

    fun briefStartScreenX(node: TreeBoardNode): Int? {
        val bold = fontMetrics(scaledFont(bold = true))
        val plain = fontMetrics(scaledFont(bold = false))
        return briefStartUnpanned(node, bold, plain)?.let { (it + viewport.panX).roundToInt() }
    }

    private fun rowHeaderWorldRight(
        node: TreeBoardNode,
        boldMetrics: FontMetrics,
        plainMetrics: FontMetrics,
        folded: Boolean,
    ): Double {
        val left = nodeContentStartWorldX(node.depth)
        val toggle = if (node.collapsible) toggleWidth else 0.0
        val dot = if (hasFamilyDot(node)) familyDotSpace else 0
        val textW = boldMetrics.stringWidth(nodeLabel(node)) + plainMetrics.stringWidth(nodeBadge(node, folded))
        return left + toggle + dot + textW + JBUI.scale(24) + buttonWorldWidth(node)
    }

    /** World right edge of one row's header, briefs, and inline summary, measured with the base fonts. */
    private fun rowRightWorld(
        node: TreeBoardNode,
        boldMetrics: FontMetrics,
        plainMetrics: FontMetrics,
        layout: RowLayout?,
        briefStartWorldByParent: Map<Int?, Double> = emptyMap(),
    ): Double {
        val left = nodeContentStartWorldX(node.depth)
        var right = rowHeaderWorldRight(node, boldMetrics, plainMetrics, node.collapsed || (layout == null && node.collapsible))
        if (layout != null) {
            val segments = briefSegments(node.entry.path)
            if (segments.isNotEmpty()) {
                val briefStart = briefStartWorldByParent[node.parentIndex] ?: (right + briefGap)
                right = maxOf(right, briefStart + briefTextWidth(segments, plainMetrics))
            }
            layout.summaries[node.index]?.let { block -> right = maxOf(right, left + summaryIndent + block.blockWidth) }
        }
        return right
    }

    /**
     * World right edge of the tree: its widest row when every folder is unfolded, so folding doesn't move the
     * cards, or wider while briefs, inline summaries, or link lanes extend the visible rows.
     */
    fun treeRightWorldX(): Double {
        cachedTreeRight?.let { return it }
        val boldMetrics = fontMetrics(baseMonospaceFont().let { it.deriveFont(it.style or Font.BOLD) })
        val plainMetrics = fontMetrics(baseMonospaceFont())
        val layout = rowLayout()
        val briefStartWorldByParent =
            if (briefs == null) {
                emptyMap()
            } else {
                val maxByParent = HashMap<Int?, Double>()
                for (node in board.nodes) {
                    if (briefSegments(node.entry.path).isEmpty()) continue
                    val headerRight = rowHeaderWorldRight(node, boldMetrics, plainMetrics, node.collapsed)
                    val prev = maxByParent[node.parentIndex]
                    if (prev == null || headerRight > prev) maxByParent[node.parentIndex] = headerRight
                }
                maxByParent.mapValues { (_, right) -> right + briefGap }
            }
        var maxRight = board.nodes.maxOfOrNull { rowRightWorld(it, boldMetrics, plainMetrics, layout, briefStartWorldByParent) } ?: 0.0
        val laneCount = visibleConnections().size
        if (laneCount > 0) maxRight += connectionLaneOffset(laneCount - 1)
        val unfoldedKey = state.scope.visibleFiles to state.isRailVisible
        val unfolded =
            cachedUnfoldedRight?.takeIf { it.first == unfoldedKey }?.second
                ?: state.scope
                    .unfoldedBoard()
                    .nodes
                    .maxOfOrNull { rowRightWorld(it, boldMetrics, plainMetrics, null) }
                    .let { it ?: 0.0 }
                    .also { cachedUnfoldedRight = unfoldedKey to it }
        return maxOf(maxRight, unfolded).also { cachedTreeRight = it }
    }

    fun toggleScreenBounds(node: TreeBoardNode): Rectangle {
        val sx = viewport.worldToScreenX(nodeContentStartWorldX(node.depth)).roundToInt()
        val sy = viewport.worldToScreenY(rowTopWorld(node.index)).roundToInt()
        val sw = (toggleWidth * viewport.zoom).roundToInt().coerceAtLeast(8)
        val sh = (rowHeight * viewport.zoom).roundToInt().coerceAtLeast(8)
        return Rectangle(sx - 2, sy, sw + 4, sh)
    }

    fun rowScreenBounds(node: TreeBoardNode): Rectangle {
        val boldMetrics = fontMetrics(scaledFont(bold = true))
        val plainMetrics = fontMetrics(scaledFont(bold = false))
        val sx = viewport.worldToScreenX(nodeContentStartWorldX(node.depth)).roundToInt()
        val sy = viewport.worldToScreenY(rowTopWorld(node.index)).roundToInt()
        val sw = rowContentScreenWidth(node, boldMetrics, plainMetrics).coerceAtLeast(16)
        val sh = (rowHeight * viewport.zoom).roundToInt().coerceAtLeast(8)
        return Rectangle(sx, sy, sw, sh)
    }

    fun nodeAt(
        sx: Int,
        sy: Int,
    ): TreeBoardNode? {
        if (board.nodes.isEmpty()) return null
        val wy = viewport.screenToWorldY(sy.toDouble())
        val index = rowIndexAtWorldY(wy)
        val node = board.nodes.getOrNull(index) ?: return null
        if (wy >= rowHeaderBottomWorld(index)) return null
        val bounds = rowScreenBounds(node)
        val boldMetrics = fontMetrics(scaledFont(bold = true))
        val plainMetrics = fontMetrics(scaledFont(bold = false))
        val briefRight = briefRightUnpanned(node, boldMetrics, plainMetrics)?.let { (it + viewport.panX).roundToInt() }
        val left = minOf(bounds.x - JBUI.scale(6), viewport.worldToScreenX(-(metricColumnWorldWidth() + metricGapWorld)).roundToInt())
        val right = maxOf(bounds.x + bounds.width, briefRight ?: 0) + JBUI.scale(6)
        val padded = Rectangle(left, bounds.y, right - left, bounds.height)
        return if (padded.contains(sx, sy)) node else null
    }

    fun visibleConnections(): List<Pair<Int, Int>> {
        val selection = state.connectionSelection ?: return emptyList()
        val links = selection.connections ?: return emptyList()
        val selected = board.indexOf(selection.path)
        if (selected < 0) return emptyList()
        return links.incoming.keys.mapNotNull { path -> board.indexOf(path).takeIf { it >= 0 }?.let { it to selected } } +
            links.outgoing.keys.mapNotNull { path -> board.indexOf(path).takeIf { it >= 0 }?.let { selected to it } }
    }

    fun connectionLaneOffset(index: Int) = JBUI.scale(24) + index * JBUI.scale(12)

    private companion object {
        const val FONT_RATIO = 1.05f
        const val SUMMARY_FONT_SCALE = 1.1f
        const val METRIC_MIN_CHARS = 10
        const val METRIC_LEADER_PADDING = 4
    }
}
