package dev.insight.review.ui

import com.intellij.util.ui.JBUI
import dev.insight.review.PreviewPlacement
import dev.insight.review.PreviewSide
import java.awt.Color
import java.awt.Graphics2D
import java.awt.geom.Path2D

/**
 * The notch of [size] on the edge of the window at [placement] that faces the row at [centerY]; null when the row is
 * not at least [inset] inside the window's height.
 */
internal fun previewPointerShape(
    placement: PreviewPlacement,
    centerY: Double,
    size: Double,
    inset: Int,
): Path2D? {
    if (centerY - size < placement.y + inset || centerY + size > placement.bottom - inset) return null
    val right = placement.side == PreviewSide.RIGHT
    val edge = (if (right) placement.x else placement.right).toDouble()
    val tip = if (right) edge - size else edge + size
    return Path2D.Double().apply {
        moveTo(edge, centerY - size)
        lineTo(tip, centerY)
        lineTo(edge, centerY + size)
        closePath()
    }
}

/** A small notch on the docked window's edge, pointing at the row it shows. */
internal fun paintPreviewPointer(
    g: Graphics2D,
    placement: PreviewPlacement,
    centerY: Double,
    color: Color,
) {
    val shape = previewPointerShape(placement, centerY, JBUI.scale(7).toDouble(), JBUI.scale(4)) ?: return
    g.color = color
    g.fill(shape)
}
