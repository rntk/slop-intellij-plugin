package dev.insight.review.ui

import com.intellij.util.ui.JBUI
import dev.insight.review.TreeBoardViewport
import java.awt.Cursor
import java.awt.Point
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import javax.swing.JComponent
import javax.swing.SwingUtilities
import kotlin.math.hypot
import kotlin.math.pow

private const val PAN_THRESHOLD_PX = 4.0
private const val ZOOM_WHEEL_BASE = 1.15

/** What the Tree canvas's pointer gestures act on. */
internal interface TreeBoardGestureTarget {
    fun pressed()

    fun hover(point: Point)

    fun exit(point: Point)

    /** Shows the menu for what is under the popup trigger [event]; true when it took the gesture. */
    fun popup(event: MouseEvent): Boolean

    /** A left click that was neither a popup nor a pan; [pointerMoved] when the pointer strayed since the press. */
    fun click(
        event: MouseEvent,
        pointerMoved: Boolean,
    )

    /** The gesture panned the viewport. */
    fun viewportMoved()

    fun zoomTo(
        zoom: Double,
        anchor: Point,
    )
}

/** Turns mouse events on [canvas] into hovers, clicks, popups, pans of [viewport], and zooms. */
internal class TreeBoardGestures(
    private val canvas: JComponent,
    private val viewport: TreeBoardViewport,
    private val target: TreeBoardGestureTarget,
) : MouseAdapter() {
    private var dragStart: Point? = null
    private var dragPanStart: Pair<Double, Double>? = null
    private var dragged = false
    private var popupShown = false
    private var pointerMoved = false

    override fun mouseMoved(e: MouseEvent) = target.hover(e.point)

    override fun mouseExited(e: MouseEvent) = target.exit(e.point)

    override fun mousePressed(e: MouseEvent) {
        target.pressed()
        dragged = false
        pointerMoved = false
        popupShown = showPopup(e)
        if (popupShown) return
        if (SwingUtilities.isLeftMouseButton(e) || SwingUtilities.isMiddleMouseButton(e)) {
            dragStart = e.point
            dragPanStart = viewport.panX to viewport.panY
        }
    }

    override fun mouseDragged(e: MouseEvent) {
        val start = dragStart ?: return
        val panStart = dragPanStart ?: return
        val dx = e.x - start.x
        val dy = e.y - start.y
        pointerMoved = pointerMoved || dx != 0 || dy != 0
        val panTrigger =
            SwingUtilities.isMiddleMouseButton(e) || e.isAltDown || hypot(dx.toDouble(), dy.toDouble()) > PAN_THRESHOLD_PX
        if (!dragged && panTrigger) {
            dragged = true
            canvas.cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
        }
        if (dragged) {
            viewport.panX = panStart.first + dx
            viewport.panY = panStart.second + dy
            target.viewportMoved()
        }
    }

    override fun mouseReleased(e: MouseEvent) {
        val wasDragged = dragged
        pointerMoved = pointerMoved || dragStart?.let { it != e.point } == true
        dragStart = null
        dragPanStart = null
        mouseMoved(e)
        if (!wasDragged && !popupShown) popupShown = showPopup(e)
    }

    override fun mouseClicked(e: MouseEvent) {
        if (!SwingUtilities.isLeftMouseButton(e) || e.isPopupTrigger || popupShown || e.isAltDown || dragged) return
        target.click(e, pointerMoved)
    }

    override fun mouseWheelMoved(e: MouseWheelEvent) {
        if (e.isControlDown || e.isMetaDown) {
            val factor = ZOOM_WHEEL_BASE.pow(-e.preciseWheelRotation)
            target.zoomTo(viewport.zoom * factor, e.point)
        } else if (e.isShiftDown) {
            viewport.panBy(-e.preciseWheelRotation * JBUI.scale(32), 0.0)
            target.viewportMoved()
        } else {
            viewport.panBy(0.0, -e.preciseWheelRotation * JBUI.scale(32))
            target.viewportMoved()
        }
    }

    private fun showPopup(e: MouseEvent): Boolean = e.isPopupTrigger && target.popup(e)
}
