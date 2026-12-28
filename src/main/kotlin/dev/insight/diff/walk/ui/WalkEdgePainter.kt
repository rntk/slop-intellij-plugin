package dev.insight.diff.walk.ui

import com.intellij.util.ui.JBUI
import dev.insight.diff.walk.LinkDirection
import java.awt.BasicStroke
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.geom.Path2D
import java.awt.geom.Point2D
import kotlin.math.abs
import kotlin.math.atan2

/** Paints what joins the cards: a note's dashed line to its root, and the labelled arrows. */
internal class WalkEdgePainter(
    frame: WalkPaintFrame,
) {
    private val walkthrough = frame.walkthrough
    private val board = frame.board
    private val metrics = frame.metrics
    private val smallFont = frame.smallFont
    private val zoom = frame.zoom
    private val hover = frame.hover
    private val hits = frame.hits

    fun paintNoteConnectors(
        g2: Graphics2D,
        placed: Map<String, Rectangle>,
    ) {
        g2.color = WALK_NOTE_BORDER
        g2.stroke = BasicStroke(JBUI.scale(1).toFloat(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 1f, floatArrayOf(3f, 3f), 0f)
        board.cards.filter { it.kind == WalkCard.Kind.HUNK && it.parent?.startsWith("note:") == true }.forEach { card ->
            val note = placed[card.parent] ?: return@forEach
            val root = placed[card.id] ?: return@forEach
            g2.drawLine(note.centerX.toInt(), note.y + note.height, root.centerX.toInt(), root.y)
        }
    }

    private fun anchorY(rect: Rectangle): Int = rect.y + metrics.pad + metrics.title / 2

    fun paintEdge(
        g2: Graphics2D,
        edge: WalkEdge,
        placed: Map<String, Rectangle>,
    ) {
        val a = placed[edge.from] ?: return
        val b = placed[edge.to] ?: return
        val fromRef = board.card(edge.from)?.ref ?: return
        val toRef = board.card(edge.to)?.ref ?: return
        val links = walkthrough.linksTouching(fromRef).filter { it.other(fromRef) == toRef }
        val relation = edge.group?.relation ?: links.firstOrNull()?.relation
        val color = relation?.let(::walkRelationColor) ?: WALK_STEP_EDGE
        val weak = links.isNotEmpty() && links.all { it.weak }
        val stacked = a.x == b.x
        val (start, end) =
            when {
                stacked -> Point2D.Double(a.maxX, anchorY(a).toDouble()) to Point2D.Double(b.maxX, anchorY(b).toDouble())
                b.x >= a.x + a.width ->
                    Point2D.Double((a.x + a.width).toDouble(), anchorY(a).toDouble()) to
                        Point2D.Double(b.x.toDouble(), anchorY(b).toDouble())
                b.x + b.width <= a.x ->
                    Point2D.Double(a.x.toDouble(), anchorY(a).toDouble()) to
                        Point2D.Double((b.x + b.width).toDouble(), anchorY(b).toDouble())
                b.y >= a.y -> Point2D.Double(a.centerX, (a.y + a.height).toDouble()) to Point2D.Double(b.centerX, b.y.toDouble())
                else -> Point2D.Double(a.centerX, a.y.toDouble()) to Point2D.Double(b.centerX, (b.y + b.height).toDouble())
            }
        val horizontal = abs(end.x - start.x) >= abs(end.y - start.y) / 4
        val bend = if (horizontal) (end.x - start.x) / 2 else 0.0
        val vbend = if (horizontal) 0.0 else (end.y - start.y) / 2
        val stackedBend = (abs(end.y - start.y) / 4).coerceIn(JBUI.scale(36).toDouble(), JBUI.scale(120).toDouble())
        val c1 = if (stacked) Point2D.Double(start.x + stackedBend, start.y) else Point2D.Double(start.x + bend, start.y + vbend)
        val c2 = if (stacked) Point2D.Double(end.x + stackedBend, end.y) else Point2D.Double(end.x - bend, end.y - vbend)
        val points = (0..SEGMENTS).map { i -> walkBezier(start, c1, c2, end, i.toDouble() / SEGMENTS) }
        val hovered = (hover as? WalkHit.Edge)?.edge == edge
        val width =
            JBUI
                .scale(
                    if (hovered) {
                        3
                    } else if (board.focused == edge.from || board.focused == edge.to) {
                        2
                    } else {
                        1
                    },
                ).toFloat() + 0.5f
        g2.color = color
        g2.stroke =
            if (weak || edge.group == null && links.isEmpty()) {
                BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 1f, floatArrayOf(6f, 5f), 0f)
            } else {
                BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            }
        val path =
            Path2D.Double().apply {
                moveTo(start.x, start.y)
                curveTo(c1.x, c1.y, c2.x, c2.y, end.x, end.y)
            }
        g2.draw(path)
        g2.stroke = BasicStroke(width)
        val arrowAtTo = links.any { !it.relation.symmetric && it.from == fromRef }
        val arrowAtFrom = links.any { !it.relation.symmetric && it.from == toRef }
        if (arrowAtTo) arrow(g2, points[SEGMENTS - 1], end)
        if (arrowAtFrom) arrow(g2, points[1], start)
        val label =
            edge.group?.label ?: links.firstOrNull()?.let { link ->
                WalkGroupKey(
                    link.relation,
                    if (link.relation.symmetric) {
                        LinkDirection.SYMMETRIC
                    } else if (link.from ==
                        fromRef
                    ) {
                        LinkDirection.OUTGOING
                    } else {
                        LinkDirection.INCOMING
                    },
                ).label
            } ?: "in step"
        if (smallFont.size2D * zoom >= WALK_MIN_TEXT_SIZE) {
            val mid = points[SEGMENTS / 2]
            g2.font = smallFont
            val fm = g2.fontMetrics
            // Only the relation: the reason is in the opened card's caption and the arrow's tooltip.
            val w = fm.stringWidth(label) + JBUI.scale(8)
            val h = fm.height
            val box = Rectangle((mid.x - w / 2).toInt(), (mid.y - h / 2).toInt(), w, h)
            g2.color = WALK_CANVAS_BACKGROUND
            g2.fillRoundRect(box.x, box.y, box.width, box.height, h, h)
            g2.color = color
            g2.drawString(label, box.x + JBUI.scale(4), box.y + fm.ascent)
        }
        val xs = points.map { it.x }
        val ys = points.map { it.y }
        val bounds =
            Rectangle(
                xs.min().toInt() - 6,
                ys.min().toInt() - 6,
                (xs.max() - xs.min()).toInt() + 12,
                (ys.max() - ys.min()).toInt() + 12,
            )
        hits += WalkHit.Edge(edge, points, bounds)
    }

    private fun arrow(
        g2: Graphics2D,
        from: Point2D.Double,
        to: Point2D.Double,
    ) {
        val angle = atan2(to.y - from.y, to.x - from.x)
        val size = JBUI.scale(8).toDouble()
        val head =
            Path2D.Double().apply {
                moveTo(to.x, to.y)
                lineTo(to.x - size * Math.cos(angle - 0.45), to.y - size * Math.sin(angle - 0.45))
                lineTo(to.x - size * Math.cos(angle + 0.45), to.y - size * Math.sin(angle + 0.45))
                closePath()
            }
        g2.fill(head)
    }

    private companion object {
        const val SEGMENTS = 24
    }
}
