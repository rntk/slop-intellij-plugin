package dev.insight.review.ui

import com.intellij.util.ui.JBUI
import java.awt.Dimension
import java.awt.Rectangle
import javax.swing.JComponent

/** Where the zoom HUD goes; [onTop] when it has no free spot and must cover the docked preview. */
internal data class ZoomHudPlacement(
    val x: Int,
    val y: Int,
    val onTop: Boolean,
)

/**
 * Places the zoom HUD of [size] in the bottom-right corner of a [width] × [height] canvas, or left of or above the docked
 * [preview] when that covers the corner.
 */
internal fun zoomHudPlacement(
    width: Int,
    height: Int,
    size: Dimension,
    preview: Rectangle?,
    margin: Int,
    gap: Int,
): ZoomHudPlacement {
    val x = (width - margin - size.width).coerceAtLeast(margin)
    val y = (height - margin - size.height).coerceAtLeast(margin)
    val covered =
        preview != null &&
            preview.x < x + size.width + gap &&
            preview.x + preview.width > x - gap &&
            preview.y < y + size.height + gap &&
            preview.y + preview.height > y - gap
    if (preview == null || !covered) return ZoomHudPlacement(x, y, onTop = false)
    val leftOfPreview = preview.x - gap - size.width
    val abovePreview = preview.y - gap - size.height
    return when {
        leftOfPreview >= margin -> ZoomHudPlacement(leftOfPreview, y, onTop = false)
        abovePreview >= margin -> ZoomHudPlacement(x, abovePreview, onTop = false)
        else -> ZoomHudPlacement(x, y, onTop = true)
    }
}

/** Places the floating focus, status, and zoom HUDs over the edges of the tree [canvas], clear of the docked preview. */
internal class TreeBoardHuds(
    private val canvas: JComponent,
    private val focusChip: JComponent,
    private val statusHud: JComponent,
    private val zoomHud: JComponent,
    private val dockedPreview: () -> JComponent?,
) {
    fun position() {
        val w = canvas.width
        val h = canvas.height
        if (w <= 0 || h <= 0) return
        val margin = JBUI.scale(HUD_MARGIN)

        if (focusChip.isVisible) {
            val pref = focusChip.preferredSize
            val chipW = minOf(pref.width, (w - 2 * margin).coerceAtLeast(JBUI.scale(100)))
            val chipX = ((w - chipW) / 2).coerceAtLeast(margin)
            focusChip.setBounds(chipX, margin, chipW, pref.height)
            focusChip.revalidate()
        }

        val zoomPref = zoomHud.preferredSize
        val zoomPlacement = zoomPlacement(w, h)
        zoomHud.setBounds(zoomPlacement.x, zoomPlacement.y, zoomPref.width, zoomPref.height)
        zoomHud.revalidate()
        if (zoomPlacement.onTop) raise(zoomHud)

        positionStatus(zoomPlacement)
    }

    /** Fits the status HUD beside the zoom HUD, or above it when the row is too narrow for both. */
    fun positionStatus(zoomPlacement: ZoomHudPlacement? = null) {
        val w = canvas.width
        val h = canvas.height
        if (w <= 0 || h <= 0) return
        val margin = JBUI.scale(HUD_MARGIN)
        val gap = JBUI.scale(HUD_GAP)
        val zoom = zoomPlacement ?: zoomPlacement(w, h)
        val zoomPref = zoomHud.preferredSize
        val statusPref = statusHud.preferredSize
        val bottomSy = (h - margin - statusPref.height).coerceAtLeast(margin)
        val zoomOnBottomRow = zoom.y + zoomPref.height > bottomSy - gap
        var statusY = bottomSy
        var statusW = minOf(statusPref.width, (w - 2 * margin).coerceAtLeast(1))
        if (zoomOnBottomRow) {
            val availW = zoom.x - margin - gap
            if (availW >= JBUI.scale(60)) {
                statusW = minOf(statusPref.width, availW)
            } else {
                statusY = (zoom.y - gap - statusPref.height).coerceAtLeast(margin)
            }
        }
        statusHud.setBounds(margin, statusY, statusW, statusPref.height)
        statusHud.revalidate()
        if (dockedPreview()?.bounds?.intersects(statusHud.bounds) == true) raise(statusHud)
    }

    private fun zoomPlacement(
        width: Int,
        height: Int,
    ) = zoomHudPlacement(
        width,
        height,
        zoomHud.preferredSize,
        dockedPreview()?.bounds,
        JBUI.scale(HUD_MARGIN),
        JBUI.scale(HUD_GAP),
    )

    private fun raise(hud: JComponent) {
        if (hud.parent === canvas && canvas.getComponentZOrder(hud) != 0) canvas.setComponentZOrder(hud, 0)
    }

    private companion object {
        const val HUD_MARGIN = 10
        const val HUD_GAP = 8
    }
}
