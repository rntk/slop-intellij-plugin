package dev.insight.chat

import java.awt.event.MouseWheelEvent
import javax.swing.JComponent
import javax.swing.JScrollBar
import javax.swing.JScrollPane
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

/** Whether [bar] has room to scroll at all, whatever its position. */
internal fun scrollBarCanScroll(bar: JScrollBar?): Boolean = bar != null && bar.maximum - bar.minimum > bar.visibleAmount

/**
 * The value [bar] should take for a wheel turn of [rotation] units of [unit] pixels, clamped to its range. A tiny turn still moves
 * by a pixel, and a bar at its edge stays there.
 */
internal fun wheelScrollTarget(
    value: Int,
    minimum: Int,
    maximum: Int,
    visible: Int,
    rotation: Double,
    unit: Int,
): Int {
    val high = (maximum - visible).coerceAtLeast(minimum)
    if (rotation == 0.0) return value.coerceIn(minimum, high)
    val delta =
        (rotation * unit).roundToInt().let {
            if (it != 0) {
                it
            } else if (rotation > 0) {
                1
            } else {
                -1
            }
        }
    return (value + delta).coerceIn(minimum, high)
}

/**
 * Keeps the wheel inside this pane on each axis that scrolls, including once it reaches the end, so the surface behind it (a
 * pannable canvas, say) does not start moving. Axes that do not scroll, and Ctrl/⌘ + wheel (zoom), go on to the parent as usual.
 */
internal fun JScrollPane.containWheel() {
    isWheelScrollingEnabled = false
    addMouseWheelListener { e ->
        val horizontal = e.isShiftDown
        val bar = if (horizontal) horizontalScrollBar else verticalScrollBar
        val never =
            if (horizontal) {
                horizontalScrollBarPolicy == ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            } else {
                verticalScrollBarPolicy ==
                    ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER
            }
        val owns = !e.isControlDown && !e.isMetaDown && !never && scrollBarCanScroll(bar)
        if (owns) {
            e.consume()
            val unit = bar.getUnitIncrement(if (e.preciseWheelRotation < 0) -1 else 1).coerceAtLeast(1) * e.scrollAmount.coerceAtLeast(1)
            bar.value = wheelScrollTarget(bar.value, bar.minimum, bar.maximum, bar.visibleAmount, e.preciseWheelRotation, unit)
        } else {
            parent?.let { it.dispatchEvent(SwingUtilities.convertMouseEvent(this, e, it) as MouseWheelEvent) }
        }
    }
}

/**
 * Keeps every wheel turn over this component (a chat window floating on a canvas, say) away from the surface behind it, even over
 * parts that do not scroll or a pane already at its end. Ctrl/⌘ + wheel (zoom) still goes on to the parent.
 */
internal fun JComponent.absorbWheel() {
    addMouseWheelListener { e ->
        if (e.isControlDown || e.isMetaDown) {
            parent?.let { it.dispatchEvent(SwingUtilities.convertMouseEvent(this, e, it) as MouseWheelEvent) }
        }
        e.consume()
    }
}
