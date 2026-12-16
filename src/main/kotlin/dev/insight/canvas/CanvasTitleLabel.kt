package dev.insight.canvas

import com.intellij.ide.ui.UISettings
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import javax.swing.Icon
import javax.swing.JLabel
import javax.swing.SwingUtilities

/**
 * Card names stay readable when the surrounding source shrinks: the font never drops
 * below a readable size. When that is wider than the card, the title shrinks back toward the zoomed size to fit, and
 * only then ends with "…"; the tooltip keeps the whole name.
 *
 * Optional [secondaryText] (such as a muted directory path or location) is painted inline on the same baseline
 * whenever [showSecondary] is true and enough room remains after the full title without crowding or shrinking it.
 */
internal class CanvasTitleLabel(
    text: String,
    icon: Icon?,
) : JLabel(text, icon, LEFT) {
    /** The size the zoom asked for, which the title may shrink to when the readable size does not fit. */
    private var zoomedSize = 0f

    /** Muted secondary text shown inline after the title when there is room. */
    var secondaryText: String = ""
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }

    /** Whether [secondaryText] may be shown (disabled when zoomed out so overview cards stay uncluttered). */
    var showSecondary: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }

    override fun setFont(font: Font?) {
        zoomedSize = font?.size2D ?: 0f
        super.setFont(font?.deriveFont(maxOf(font.size2D, JBUI.scale(14).toFloat())))
    }

    /** The font the title is drawn in at [width]: the label's own font, or a smaller one down to the zoomed size. */
    internal fun fittedFont(width: Int): Font {
        val font = font ?: return super.getFont()
        val room = width - insets.left - insets.right - (icon?.let { it.iconWidth + iconTextGap } ?: 0)
        val needed = getFontMetrics(font).stringWidth(text.orEmpty())
        if (needed <= room || room <= 0 || zoomedSize >= font.size2D) return font
        return font.deriveFont(maxOf(zoomedSize, font.size2D * room / needed))
    }

    private fun secondaryFont(base: Font): Font =
        base.deriveFont(
            Font.PLAIN,
            minOf(base.size2D * SECONDARY_FONT_RATIO, maxOf(zoomedSize * SECONDARY_FONT_RATIO, JBUI.scale(10).toFloat())),
        )

    /**
     * The clipped [secondaryText] to draw beside the title at [width], or null when [showSecondary] is false,
     * [secondaryText] is blank, the title itself had to shrink/truncate, or too little room remains.
     */
    internal fun secondaryShown(width: Int): String? {
        if (!showSecondary || secondaryText.isBlank()) return null
        val font = font ?: return null
        if (fittedFont(width) != font) return null
        val innerWidth = width - insets.left - insets.right
        val iconReserve = icon?.let { it.iconWidth + iconTextGap } ?: 0
        val titleWidth = getFontMetrics(font).stringWidth(text.orEmpty())
        val gap = JBUI.scale(SECONDARY_GAP)
        val remaining = innerWidth - iconReserve - titleWidth - gap
        if (titleWidth > innerWidth - iconReserve || remaining < JBUI.scale(MIN_SECONDARY_WIDTH)) return null
        val secMetrics = getFontMetrics(secondaryFont(font))
        val shown =
            SwingUtilities.layoutCompoundLabel(
                this,
                secMetrics,
                secondaryText,
                null,
                verticalAlignment,
                LEFT,
                verticalTextPosition,
                horizontalTextPosition,
                Rectangle(0, 0, remaining, secMetrics.height.coerceAtLeast(1)),
                Rectangle(),
                Rectangle(),
                0,
            )
        return shown.takeIf { it.isNotEmpty() && it != "..." && it != "…" }
    }

    override fun paintComponent(g: Graphics) {
        val fitted = fittedFont(width)
        val secondary = if (fitted == font) secondaryShown(width) else null
        if (fitted == font && secondary == null) return super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            g2.font = fitted
            val metrics = g2.fontMetrics
            val inner = Rectangle(insets.left, insets.top, width - insets.left - insets.right, height - insets.top - insets.bottom)
            val iconBounds = Rectangle()
            val textBounds = Rectangle()
            val shown =
                SwingUtilities.layoutCompoundLabel(
                    this,
                    metrics,
                    text,
                    icon,
                    verticalAlignment,
                    horizontalAlignment,
                    verticalTextPosition,
                    horizontalTextPosition,
                    inner,
                    iconBounds,
                    textBounds,
                    iconTextGap,
                )
            icon?.paintIcon(this, g2, iconBounds.x, iconBounds.y)
            g2.color = foreground
            val baseline = textBounds.y + metrics.ascent
            g2.drawString(shown, textBounds.x, baseline)
            if (secondary != null) {
                g2.font = secondaryFont(fitted)
                g2.color = UIUtil.getContextHelpForeground()
                g2.drawString(secondary, textBounds.x + textBounds.width + JBUI.scale(SECONDARY_GAP), baseline)
            }
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val SECONDARY_FONT_RATIO = 0.85f
        const val SECONDARY_GAP = 8
        const val MIN_SECONDARY_WIDTH = 48
    }
}
