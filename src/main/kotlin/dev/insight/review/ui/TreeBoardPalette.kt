package dev.insight.review.ui

import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.util.ui.UIUtil
import java.awt.Color
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.geom.RoundRectangle2D

/**
 * Surface colors for the Tree canvas. The canvas is a recessed layer and its cards (Topic/Group rail, file summaries,
 * the floating summary card) are raised above it, so cards read as objects instead of outlines on a same-colored page.
 * Colors derive from the current theme's list background, so they follow theme switches.
 */
internal object TreeBoardPalette {
    private fun isDark(base: Color) = ColorUtil.isDark(base)

    /** The recessed canvas behind the tree, grid, and cards. */
    val canvas: Color =
        JBColor.lazy {
            val base = UIUtil.getListBackground()
            if (isDark(base)) ColorUtil.mix(base, Color.BLACK, 0.22) else ColorUtil.mix(base, Color(0x8A94A6), 0.10)
        }

    /** The raised card surface. */
    val card: Color = JBColor.lazy { UIUtil.getListBackground() }

    /** A slightly distinct strip for card headers. */
    val cardHeader: Color = JBColor.lazy { ColorUtil.mix(UIUtil.getListBackground(), UIUtil.getLabelForeground(), 0.05) }

    /** A quiet outline: the surface difference separates cards, the outline only finishes the edge. */
    val cardBorder: Color = JBColor.lazy { ColorUtil.withAlpha(JBColor.border(), 0.6) }

    /** Dots of the canvas grid: texture, not structure. */
    val gridDot: Color = JBColor.lazy { ColorUtil.withAlpha(JBColor.border(), 0.16) }

    /** Links out of the selected file, and links into it. */
    val outgoing: Color = JBColor(Color(0x087D76), Color(0x65C9BD))
    val incoming: Color = JBColor(Color(0x7050AA), Color(0xBD9BFD))

    fun alpha(
        color: Color,
        alpha: Int,
    ) = Color(color.red, color.green, color.blue, alpha.coerceIn(0, 255))

    /** A card fill tinted with its family [accent], so a family reads beyond its edge stripe. */
    fun tinted(
        base: Color,
        accent: Color?,
    ): Color = if (accent == null) base else ColorUtil.mix(base, accent, 0.09)

    /** Paints a soft drop shadow under [bounds] in layered, fading outlines. */
    fun paintShadow(
        g: Graphics2D,
        bounds: Rectangle,
        arc: Double,
        spread: Int,
    ) {
        if (spread <= 0) return
        val dark = isDark(UIUtil.getListBackground())
        val peak = if (dark) 0.34f else 0.16f
        val old = g.color
        for (i in spread downTo 1) {
            val fade = (1f - (i - 1).toFloat() / spread)
            val alpha = (peak * fade * fade / spread * 2.2f).coerceIn(0f, 1f)
            g.color = Color(0, 0, 0, (alpha * 255).toInt())
            // Shadow sits slightly lower than the card, as if lit from above.
            g.fill(
                RoundRectangle2D.Double(
                    (bounds.x - i).toDouble(),
                    (bounds.y - i + spread / 2).toDouble(),
                    (bounds.width + 2 * i).toDouble(),
                    (bounds.height + 2 * i).toDouble(),
                    arc + 2 * i,
                    arc + 2 * i,
                ),
            )
        }
        g.color = old
    }
}
