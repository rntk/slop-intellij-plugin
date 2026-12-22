package dev.insight.review.ui

import com.intellij.util.ui.JBUI
import dev.insight.review.TreeBoardNode
import dev.insight.review.TreeConnectionSite
import java.awt.BasicStroke
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import kotlin.math.ceil
import kotlin.math.roundToInt

/** One link drawn from [from] to [to]: out of a row, along a lane at [bend], and back to the other row. */
internal data class ConnectionRoute(
    val from: String,
    val to: String,
    val outgoing: Boolean,
    val x1: Double,
    val y1: Double,
    val bend: Double,
    val x2: Double,
    val y2: Double,
) {
    fun distanceSq(point: Point): Double {
        val x = point.x.toDouble()
        val y = point.y.toDouble()
        return minOf(
            Line2D.ptSegDistSq(x1, y1, bend, y1, x, y),
            Line2D.ptSegDistSq(bend, y1, bend, y2, x, y),
            Line2D.ptSegDistSq(bend, y2, x2, y2, x, y),
        )
    }
}

/** The selected file's code connections: how each link runs beside the tree, which one is under the pointer, and their drawing. */
internal class TreeBoardConnections(
    private val state: TreeBoardState,
    private val geometry: TreeBoardGeometry,
    private val fontMetrics: (Font) -> FontMetrics,
) {
    private val board get() = state.board
    private val viewport get() = state.viewport

    private var cachedRoutes: List<ConnectionRoute>? = null
    private var rowRightAtZoom: Pair<Double, Int>? = null

    /** The link under the pointer. */
    var hovered: ConnectionRoute? = null

    fun invalidateRoutes() {
        cachedRoutes = null
        hovered = null
    }

    fun invalidateWidths() {
        rowRightAtZoom = null
        invalidateRoutes()
    }

    fun routes(): List<ConnectionRoute> {
        cachedRoutes?.let { return it }
        val bold = fontMetrics(geometry.scaledFont(true))
        val plain = fontMetrics(geometry.scaledFont(false))
        val links = geometry.visibleConnections().sortedBy { (from, to) -> kotlin.math.abs(from - to) }
        if (links.isEmpty()) return emptyList<ConnectionRoute>().also { cachedRoutes = it }
        val selected = board.indexOf(state.connectionSelection?.path)
        val layout = geometry.rowLayout()

        // Links start after a row's briefs and expanded summary block so their lines never cross the text.
        fun rowRight(node: TreeBoardNode): Int {
            val briefRight = geometry.briefRightUnpanned(node, bold, plain)
            val headerRight =
                if (briefRight != null) {
                    briefRight.roundToInt() + (JBUI.scale(6) * viewport.zoom).roundToInt()
                } else {
                    (geometry.nodeContentStartWorldX(node.depth) * viewport.zoom).roundToInt() +
                        geometry.rowContentScreenWidth(node, bold, plain)
                }
            val summaryRight =
                layout.summaries[node.index]?.let { block ->
                    val blockRight = geometry.nodeContentStartWorldX(node.depth) + geometry.summaryIndent + block.blockWidth
                    (blockRight * viewport.zoom).roundToInt()
                } ?: 0
            return maxOf(headerRight, summaryRight)
        }
        val right =
            rowRightAtZoom?.takeIf { it.first == viewport.zoom }?.second
                ?: board.nodes.maxOf(::rowRight).also { rowRightAtZoom = viewport.zoom to it }
        return links
            .mapIndexed { index, (from, to) ->
                val outgoing = from == selected
                val offset = JBUI.scale(4) * viewport.zoom * if (outgoing) 1 else -1
                val y1 = viewport.worldToScreenY(geometry.rowCenterWorld(from)) + offset
                val y2 = viewport.worldToScreenY(geometry.rowCenterWorld(to)) + offset
                val x1 = rowRight(board.nodes[from]) + viewport.panX
                val x2 = rowRight(board.nodes[to]) + viewport.panX
                val bend = right + viewport.panX + geometry.connectionLaneOffset(index) * viewport.zoom
                ConnectionRoute(board.nodes[from].entry.path, board.nodes[to].entry.path, outgoing, x1, y1, bend, x2, y2)
            }.also { cachedRoutes = it }
    }

    fun at(point: Point): ConnectionRoute? {
        if (state.connectionSelection?.connections == null) return null
        val radius = JBUI.scale(7)
        var best = (radius * radius).toDouble()
        var nearest: ConnectionRoute? = null
        for (route in routes().asReversed()) {
            val distance = route.distanceSq(point)
            if (distance < best) {
                nearest = route
                best = distance
            }
        }
        return nearest
    }

    fun siteFor(route: ConnectionRoute): TreeConnectionSite? {
        val links = state.connectionSelection?.connections ?: return null
        return if (route.outgoing) links.outgoing[route.to] else links.incoming[route.from]
    }

    fun target(route: ConnectionRoute): TreeConnectionTarget? = siteFor(route)?.let { target(route, it) }

    /** The link window anchors on the row at the link's far end, the file other than the selected one. */
    fun target(
        route: ConnectionRoute,
        site: TreeConnectionSite,
    ) = TreeConnectionTarget(route.from, route.to, site, if (route.outgoing) route.to else route.from)

    /** The linked row's screen bounds, stretched right to its link lane so the window never covers the link. */
    fun anchorBounds(link: TreeConnectionTarget): Rectangle? {
        val node = board.nodes.getOrNull(board.indexOf(link.linkedPath)) ?: return null
        val row = geometry.rowScreenBounds(node)
        val route = routes().firstOrNull { it.from == link.from && it.to == link.to } ?: return row
        val right = maxOf(row.x + row.width, ceil(route.bend).toInt() + JBUI.scale(4))
        return Rectangle(row.x, row.y, right - row.x, row.height)
    }

    /** Draws the links on a canvas [height] tall; the hovered one, and the [shown] pair the link window shows, on top and bolder. */
    fun paint(
        g: Graphics2D,
        height: Int,
        shown: Pair<String, String>?,
    ) {
        val links = routes()
        val arrow = (JBUI.scale(6) * viewport.zoom).coerceAtLeast(3.0)

        fun draw(
            route: ConnectionRoute,
            highlighted: Boolean,
        ) {
            val (_, _, outgoing, x1, y1, bend, x2, y2) = route
            if (maxOf(y1, y2) < 0 || minOf(y1, y2) > height) return
            val weight = JBUI.scale(if (highlighted) 4 else 2)
            val strokeWidth = (weight * viewport.zoom).toFloat().coerceAtLeast(weight.toFloat())
            val solid = BasicStroke(strokeWidth, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            val dashed =
                BasicStroke(
                    strokeWidth,
                    BasicStroke.CAP_BUTT,
                    BasicStroke.JOIN_ROUND,
                    1f,
                    floatArrayOf(strokeWidth * 3, strokeWidth * 2),
                    0f,
                )
            g.color = if (outgoing) TreeBoardPalette.outgoing else TreeBoardPalette.incoming
            g.stroke = if (outgoing) solid else dashed
            g.draw(
                Path2D.Double().apply {
                    moveTo(x1, y1)
                    lineTo(bend, y1)
                    lineTo(bend, y2)
                    lineTo(x2, y2)
                },
            )
            g.stroke = solid
            g.drawLine(x2.roundToInt(), y2.roundToInt(), (x2 + arrow).roundToInt(), (y2 - arrow / 2).roundToInt())
            g.drawLine(x2.roundToInt(), y2.roundToInt(), (x2 + arrow).roundToInt(), (y2 + arrow / 2).roundToInt())
        }

        fun highlighted(route: ConnectionRoute) = route == hovered || (route.from to route.to) == shown
        for (route in links) if (!highlighted(route)) draw(route, false)
        for (route in links) if (highlighted(route)) draw(route, true)
    }
}
