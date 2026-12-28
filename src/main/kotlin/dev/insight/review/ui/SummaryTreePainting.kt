package dev.insight.review.ui

import com.intellij.ui.ColorUtil
import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.geom.CubicCurve2D
import java.awt.geom.RoundRectangle2D

/** Draws [edges] between the [shown] bounds of their parts, dimmed where they lead to a [reviewed] one; [bend] is each curve's reach. */
internal fun paintSummaryTreeEdges(
    graphics: Graphics2D,
    edges: List<SummaryTreeEdge>,
    shown: Map<String, Rectangle>,
    reviewed: Set<String>,
    bend: Int,
) {
    val branch = JBUI.CurrentTheme.Link.Foreground.ENABLED
    val dimmed = ColorUtil.withAlpha(branch, 0.3)
    edges.forEach { (parent, child, alpha) ->
        val from = shown[parent] ?: return@forEach
        val to = shown[child] ?: return@forEach
        val color = if (child in reviewed) dimmed else branch
        graphics.color = if (alpha >= 1.0) color else ColorUtil.withAlpha(color, alpha.coerceIn(0.0, 1.0) * (color.alpha / 255.0))
        val x = (from.x + from.width).toDouble()
        val y = from.centerY
        graphics.draw(
            CubicCurve2D.Double(x, y, x + bend, y, to.x - bend.toDouble(), to.centerY, to.x.toDouble(), to.centerY),
        )
    }
}

/** Draws the focus frame just inside the [active] part. */
internal fun paintSummaryTreeFrame(
    graphics: Graphics2D,
    active: Rectangle,
    stroke: Float,
    arc: Double,
) {
    graphics.color = JBUI.CurrentTheme.Focus.focusColor()
    graphics.stroke = BasicStroke(stroke)
    graphics.draw(
        RoundRectangle2D.Double(
            active.x + stroke / 2.0,
            active.y + stroke / 2.0,
            active.width - stroke.toDouble(),
            active.height - stroke.toDouble(),
            arc,
            arc,
        ),
    )
}
