package dev.insight.canvas

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.IdeGlassPane
import com.intellij.util.ui.JBUI
import java.awt.Component
import java.awt.Cursor
import java.awt.Point
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.SwingUtilities

/**
 * Pans [viewport] with the mouse: by dragging from a press the canvas gives to [start], and by Alt + dragging anywhere on
 * [surface] while [enabled], for which it listens on the glass pane it is attached to.
 */
internal class CanvasPan(
    private val surface: JComponent,
    private val viewport: CanvasViewport,
    private val enabled: () -> Boolean,
) {
    private var dragStart: Point? = null
    private var dragView: Point? = null

    /** Whether the last press on the canvas went on to pan, so that its release is no click. */
    var panned = false
        private set
    private var dragCursorOwner: Component? = null
    private var dragCursor: Cursor? = null

    /** Whether an Alt + drag pan is under way, and whether the click after its release is still to be swallowed. */
    private var altPanning = false
    private var swallowClick = false
    private var glassPane: IdeGlassPane? = null
    private var registration: Disposable? = null

    /** A new press on the canvas, whether or not it may [start] a pan. */
    fun pressed() {
        panned = false
    }

    /** Lets the drag that may follow press [e] pan. */
    fun start(e: MouseEvent) {
        dragStart = e.locationOnScreen
        dragView = viewport.position
    }

    /** Pans to drag [e], once it has left the place of the press. */
    fun drag(e: MouseEvent) {
        val start = dragStart ?: return
        val view = dragView ?: return
        val now = e.locationOnScreen
        if (!panned && start.distance(now) < JBUI.scale(DRAG_THRESHOLD)) return
        if (!panned) {
            panned = true
            showMoveCursor(e.component)
        }
        panBy(view, start, now)
    }

    fun end() {
        altPanning = false
        dragStart = null
        dragView = null
        dragCursorOwner?.cursor = dragCursor
        dragCursorOwner = null
        dragCursor = null
    }

    private fun showMoveCursor(owner: Component) {
        dragCursorOwner = owner
        dragCursor = owner.cursor.takeIf { owner.isCursorSet }
        owner.cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
    }

    /** Pans so the canvas follows the pointer from [start] to [now] (screen), [view] being the view's start relative to the origin. */
    private fun panBy(
        view: Point,
        start: Point,
        now: Point,
    ) = viewport.scrollToPosition(view.x.toLong() + start.x - now.x, view.y.toLong() + start.y - now.y)

    /** Listens for Alt + drags on [pane], the glass pane over the canvas, in place of the last one; null to stop. */
    fun attach(pane: IdeGlassPane?) {
        if (pane === glassPane) return
        detach()
        if (pane == null) return

        val mouse =
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = altPan(e)

                override fun mouseReleased(e: MouseEvent) = altPan(e)

                override fun mouseClicked(e: MouseEvent) = altPan(e)

                override fun mouseEntered(e: MouseEvent) = altPan(e)

                override fun mouseExited(e: MouseEvent) = altPan(e)
            }
        val motion =
            object : MouseAdapter() {
                override fun mouseDragged(e: MouseEvent) = altPan(e)

                override fun mouseMoved(e: MouseEvent) = altPan(e)
            }
        val listening = Disposer.newDisposable()
        glassPane = pane
        registration = listening
        pane.addMousePreprocessor(mouse, listening)
        pane.addMouseMotionPreprocessor(motion, listening)
    }

    /** Stops listening and ends the pan under way. */
    fun detach() {
        registration?.let(Disposer::dispose)
        registration = null
        glassPane = null
        end()
        swallowClick = false
    }

    /**
     * Alt + left drag pans the canvas from anywhere, cards and source text included. It runs ahead of the components
     * under the pointer, so text keeps no selection and editors start no column selection.
     */
    private fun altPan(e: MouseEvent) {
        if (swallowClick) {
            // The click that Swing may send after the release ends the gesture too.
            swallowClick = false
            if (e.id == MouseEvent.MOUSE_CLICKED) {
                e.consume()
                return
            }
        }
        if (!altPanning) {
            if (e.id != MouseEvent.MOUSE_PRESSED || !e.isAltDown || !SwingUtilities.isLeftMouseButton(e)) return
            if (!enabled()) return
            // Glass pane preprocessors receive events in root pane coordinates.
            val component = SwingUtilities.getDeepestComponentAt(e.component, e.x, e.y) ?: return
            if (!SwingUtilities.isDescendingFrom(component, surface) || !viewport.shows(e)) return
            viewport.stopGlides()
            altPanning = true
            start(e)
            showMoveCursor(component)
            e.consume()
            return
        }
        when (e.id) {
            MouseEvent.MOUSE_DRAGGED -> {
                val start = dragStart
                val view = dragView
                if (start != null && view != null) panBy(view, start, e.locationOnScreen)
            }
            MouseEvent.MOUSE_RELEASED ->
                if (SwingUtilities.isLeftMouseButton(e)) {
                    end()
                    swallowClick = true
                }
            MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_CLICKED -> Unit
            else -> return
        }
        e.consume()
    }

    private companion object {
        const val DRAG_THRESHOLD = 3
    }
}
