package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
import com.intellij.ui.ColorUtil
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JButton
import kotlin.math.roundToInt

/**
 * The icon button that opens a chat about one part of the Atoms page. It always shows when the part [AtomChatMarker.talked]
 * or is open; otherwise only when [revealed], as on hover, or focused. A dot marks an earlier conversation, and the button
 * takes the link colour while its chat is shown. It paints at [scale], with the document's zoom.
 */
internal class AtomChatButton(
    private val marker: () -> AtomChatMarker,
    private val what: String,
    onClick: () -> Unit,
) : JButton() {
    var scale = 1.0
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }

    /** Shown although the part has no chat yet, as while the pointer is over its row. */
    var revealed = false
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }

    private var pressedOver = false

    init {
        isOpaque = false
        isBorderPainted = false
        isContentAreaFilled = false
        isFocusPainted = false
        isRolloverEnabled = true
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        getAccessibleContext().accessibleName = InsightBundle.message("atoms.chat.accessible", what)
        addActionListener { onClick() }
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    pressedOver = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    pressedOver = false
                    repaint()
                }
            },
        )
        javax.swing.ToolTipManager
            .sharedInstance()
            .registerComponent(this)
    }

    /** Whether the button paints now; a hidden one lets clicks through to the row under it. */
    val shown: Boolean
        get() = marker().let { it.talked || it.open || it.busy } || revealed || hasFocus() || pressedOver

    override fun contains(
        x: Int,
        y: Int,
    ): Boolean = shown && super.contains(x, y)

    override fun getToolTipText(event: MouseEvent?): String = atomChatTooltip(what, marker())

    override fun getPreferredSize(): Dimension = Dimension(side(), side())

    private fun side() = (JBUI.scale(SIZE) * scale).roundToInt().coerceAtLeast(1)

    override fun paintComponent(g: Graphics) {
        if (!shown) return
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            UISettings.setupAntialiasing(g2)
            val state = marker()
            val side = minOf(width, height)
            val x0 = (width - side) / 2
            val y0 = (height - side) / 2
            val arc = (JBUI.scale(6) * scale).roundToInt().coerceAtLeast(2)
            val link = JBUI.CurrentTheme.Link.Foreground.ENABLED
            if (state.open || pressedOver || hasFocus()) {
                g2.color =
                    if (state.open) {
                        ColorUtil.withAlpha(link, 0.18)
                    } else {
                        JBUI.CurrentTheme.ActionButton.hoverBackground()
                    }
                g2.fillRoundRect(x0, y0, side, side, arc, arc)
                if (state.open || hasFocus()) {
                    g2.color = if (hasFocus()) JBUI.CurrentTheme.Focus.focusColor() else ColorUtil.withAlpha(link, 0.7)
                    g2.drawRoundRect(x0, y0, side - 1, side - 1, arc, arc)
                }
            }
            val icon = AllIcons.Toolwindows.ToolWindowMessages
            val iconScale = side * ICON_SHARE / icon.iconWidth
            val faint = !(state.talked || state.open || state.busy || pressedOver || hasFocus())
            val inner = g2.create() as Graphics2D
            try {
                if (faint) inner.composite = java.awt.AlphaComposite.getInstance(java.awt.AlphaComposite.SRC_OVER, FAINT_ALPHA)
                inner.translate(x0 + (side - icon.iconWidth * iconScale) / 2, y0 + (side - icon.iconHeight * iconScale) / 2)
                inner.scale(iconScale, iconScale)
                icon.paintIcon(this, inner, 0, 0)
            } finally {
                inner.dispose()
            }
            if ((state.talked || state.busy) && !state.open) {
                val dot = (side * DOT_SHARE).roundToInt().coerceAtLeast(3)
                g2.color = if (state.busy) JBUI.CurrentTheme.Focus.focusColor() else link
                g2.fillOval(x0 + side - dot, y0, dot, dot)
            }
        } finally {
            g2.dispose()
        }
    }

    internal companion object {
        const val SIZE = 20
        private const val ICON_SHARE = 0.72
        private const val DOT_SHARE = 0.32
        private const val FAINT_ALPHA = 0.55f
    }
}
