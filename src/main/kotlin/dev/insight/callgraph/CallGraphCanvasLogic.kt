package dev.insight.callgraph

import com.intellij.openapi.util.text.StringUtil
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.Emphasis
import dev.insight.graph.FileGraphHighlight
import dev.insight.graph.GraphDecorations
import java.awt.Dimension
import java.awt.Point
import java.awt.Rectangle
import java.awt.geom.CubicCurve2D
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * What the call graph canvas dims and what it keeps at full strength. [matches] are search matches (they replace the
 * file highlight and the spotlight), [selected] the selected node.
 */
internal class CanvasEmphasis(
    val matches: Set<Int>?,
    val selected: Int?,
    val highlight: FileGraphHighlight,
    val decorations: GraphDecorations,
) {
    fun nodeMuted(
        id: Int,
        focus: Set<Int>?,
    ): Boolean {
        matches?.let { return id !in it && id != selected }
        val spotlight = decorations.spotlight
        if (focus == null && spotlight == null) return false
        return (focus == null || id !in focus) && (spotlight == null || (id !in spotlight && id != selected))
    }

    /**
     * Without a spotlight, edges are muted outside the file highlight as before. With one, only
     * [GraphDecorations.spotlightEdges] and, if a file is highlighted too, that file's highlighted edges stay opaque.
     */
    fun edgeMuted(
        edge: CallGraphEdge,
        focus: Set<Int>?,
    ): Boolean =
        if (matches != null) {
            selected != edge.caller && selected != edge.callee
        } else if (decorations.spotlight != null) {
            !isSpotlit(edge) && !(focus != null && isHighlighted(edge))
        } else {
            focus != null && !isHighlighted(edge)
        }

    /** Paint order of edges: muted first, then plain, then highlighted or spotlit ones on top. */
    fun edgeRank(
        edge: CallGraphEdge,
        focus: Set<Int>?,
    ) = when {
        edgeMuted(edge, focus) -> 0
        isHighlighted(edge) || isSpotlit(edge) -> 2
        else -> 1
    }

    fun isSpotlit(edge: CallGraphEdge) = decorations.spotlight != null && edge in decorations.spotlightEdges

    fun isFaint(id: Int): Boolean {
        if (decorations.nodes[id]?.emphasis != Emphasis.FAINT) return false
        return id != selected &&
            matches?.contains(id) != true &&
            id !in highlight.owned &&
            id !in highlight.related &&
            decorations.spotlight?.contains(id) != true
    }

    fun isHighlighted(edge: CallGraphEdge) =
        selected == edge.caller ||
            selected == edge.callee ||
            edge.caller in highlight.owned ||
            edge.callee in highlight.owned

    /**
     * Nodes kept at full opacity while a file is highlighted: the file's own nodes, their direct neighbours,
     * and the selection with its neighbours. Returns null when nothing is highlighted and nothing is muted.
     */
    fun focus(edges: Collection<CallGraphEdge>?): Set<Int>? {
        if (highlight.owned.isEmpty()) return null
        val focus = HashSet(highlight.owned).apply { addAll(highlight.related) }
        selected?.let { id ->
            focus += id
            edges?.forEach {
                if (it.caller == id) {
                    focus += it.callee
                } else if (it.callee == id) {
                    focus += it.caller
                }
            }
        }
        return focus
    }
}

/** The curve of a call edge between two node boxes; [bend] is how far it swings out. Calls to the right leave the right side. */
internal fun edgeCurve(
    from: Rectangle,
    to: Rectangle,
    bend: Double,
): CubicCurve2D.Double =
    when {
        from == to ->
            CubicCurve2D.Double(
                from.maxX,
                from.centerY - 6,
                from.maxX + bend,
                from.y - bend / 2,
                from.maxX + bend,
                from.maxY + bend / 2,
                from.maxX,
                from.centerY + 6,
            )
        from.x < to.x -> {
            val dx = max(bend, (to.x - from.maxX) / 2)
            CubicCurve2D.Double(
                from.maxX,
                from.centerY,
                from.maxX + dx,
                from.centerY,
                to.x - dx,
                to.centerY,
                to.x.toDouble(),
                to.centerY,
            )
        }
        from.x == to.x ->
            CubicCurve2D.Double(
                from.maxX,
                from.centerY,
                from.maxX + bend,
                from.centerY,
                to.maxX + bend,
                to.centerY,
                to.maxX,
                to.centerY,
            )
        // Calls back towards the root, for example recursion through several functions.
        else ->
            CubicCurve2D.Double(
                from.centerX,
                from.maxY,
                from.centerX,
                from.maxY + bend,
                to.centerX,
                to.maxY + bend,
                to.centerX,
                to.maxY,
            )
    }

/** The view position that keeps [anchor] (a point of the scaled content) stationary on screen when the zoom goes from [old] to [next]. */
internal fun zoomedViewPosition(
    anchor: Point,
    position: Point,
    old: Double,
    next: Double,
) = Point(
    (anchor.x * next / old - (anchor.x - position.x)).roundToInt(),
    (anchor.y * next / old - (anchor.y - position.y)).roundToInt(),
)

/** [position] limited so the viewport of size [extent] stays within content of [size]. */
internal fun clampedViewPosition(
    position: Point,
    size: Dimension,
    extent: Dimension,
) = Point(
    position.x.coerceIn(0, max(0, size.width - extent.width)),
    position.y.coerceIn(0, max(0, size.height - extent.height)),
)

/** The preferred size of a layout of [size] at [zoom]. */
internal fun scaledSize(
    size: Dimension?,
    zoom: Double,
) = size?.let { Dimension((it.width * zoom).toInt(), (it.height * zoom).toInt()) } ?: Dimension(0, 0)

/** The box [box] drawn at [zoom], in component coordinates. */
internal fun scaledBox(
    box: Rectangle,
    zoom: Double,
) = Rectangle((box.x * zoom).toInt(), (box.y * zoom).toInt(), (box.width * zoom).toInt(), (box.height * zoom).toInt())

/** The tooltip of a node: its facts, then the non blank lines of the decoration's [extra] text. */
internal fun nodeTooltipHtml(
    node: CallGraphNode,
    extra: String?,
): String {
    val lines =
        listOf(
            "<b>${StringUtil.escapeXmlEntities(node.name)}</b>",
            StringUtil.escapeXmlEntities(node.container),
            StringUtil.escapeXmlEntities(node.location),
            node.kind.name.lowercase(),
            if (node.inProject) "" else "Library code",
        ) +
            extra
                ?.lines()
                .orEmpty()
                .filter { it.isNotBlank() }
                .map { StringUtil.escapeXmlEntities(it) }
    return lines.filter { it.isNotEmpty() }.joinToString("<br>", "<html>", "</html>") { it }
}
