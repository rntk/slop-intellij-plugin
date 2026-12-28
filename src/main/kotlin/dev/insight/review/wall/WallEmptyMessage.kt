package dev.insight.review.wall

import com.intellij.ide.ui.UISettings
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.ui.CardChrome
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D

/** Paints [message] in a box near the top centre of an empty wall [width] × [height] big. */
internal fun paintWallMessage(
    g: Graphics,
    message: String,
    width: Int,
    height: Int,
) {
    val g2 = g.create() as Graphics2D
    try {
        UISettings.setupAntialiasing(g2)
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.font = JBFont.label()
        val fm = g2.fontMetrics
        val padX = JBUI.scale(20)
        val padY = JBUI.scale(14)
        val textW = fm.stringWidth(message)
        val boxW = (textW + padX * 2).coerceAtMost((width - JBUI.scale(32)).coerceAtLeast(textW + padX))
        val boxH = fm.height + padY * 2
        val x = ((width - boxW) / 2).coerceAtLeast(JBUI.scale(16))
        val y = ((height - boxH) / 3).coerceAtLeast(JBUI.scale(16))
        val arc = JBUI.scale(CardChrome.CORNER_ARC).toFloat()
        g2.color = CardChrome.ELEVATED_BACKGROUND
        g2.fill(RoundRectangle2D.Float(x.toFloat(), y.toFloat(), boxW.toFloat(), boxH.toFloat(), arc, arc))
        g2.color = CardChrome.BORDER_COLOR
        g2.draw(RoundRectangle2D.Float(x.toFloat(), y.toFloat(), boxW.toFloat(), boxH.toFloat(), arc, arc))
        g2.color = UIUtil.getContextHelpForeground()
        g2.drawString(message, x + padX, y + padY + fm.ascent)
    } finally {
        g2.dispose()
    }
}
