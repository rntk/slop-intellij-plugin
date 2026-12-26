package dev.insight.canvas

import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.insight.ui.CanvasZoomAnchor
import dev.insight.ui.UiMotion
import dev.insight.ui.layoutZoomContent
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.Component
import java.awt.Container
import java.awt.Font
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import javax.swing.JComponent
import javax.swing.JViewport
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * The reader's view of [surface]: where it is scrolled to and how far it is zoomed, both of which can glide. The surface
 * grows as the view moves past its edges. [onZoomed] follows each change of the zoom.
 */
internal class CanvasViewport(
    private val surface: CanvasSurface,
    private val onZoomed: () -> Unit,
) {
    private val scroll =
        JBScrollPane(surface, ScrollPaneConstants.VERTICAL_SCROLLBAR_ALWAYS, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_ALWAYS)

    /** The scroll pane that shows the surface. */
    val component: JBScrollPane get() = scroll

    /** The part of the surface in view, in its coordinates. */
    val viewRect: Rectangle get() = scroll.viewport.viewRect

    /** The view's top left relative to the surface's origin, which panning may move. */
    val position: Point get() = scroll.viewport.viewPosition.also { it.translate(-surface.origin.x, -surface.origin.y) }
    private val zoom: Double get() = surface.zoom
    private var wheelZoom: Double? = null
    private var wheelAnchor: Point? = null
    private val zoomFrame =
        Timer(16) { wheelZoom?.let { zoomLevelTo(it, wheelAnchor, deferOffscreenEditors = true) } }.apply {
            isRepeats =
                false
        }

    /** While a wheel or glide zoom step runs, the area (content coordinates, before the step) whose editors re-font at once. */
    private var editorZoomArea: Rectangle? = null

    /** Cards whose editors still have the font of an earlier zoom; [editorZoomSync] re-fonts them once zooming pauses. */
    private val staleEditorZoom = LinkedHashSet<CanvasCardView>()
    private val editorZoomSync = Timer(150) { syncEditorZoom() }.apply { isRepeats = false }
    private val scrollMotion = CanvasMotion(VIEW_GLIDE_NANOS)
    private val scrollFrames: Timer =
        Timer(16) {
            val now = System.nanoTime()
            val at = scrollMotion.position("viewport", now)
            scrollTo(at.x + surface.origin.x, at.y + surface.origin.y, animationFrame = true)
            if (!scrollMotion.active(now)) scrollFrames.stop()
        }
    private var zoomFrom = 1.0
    private var zoomTarget = 1.0
    private var zoomStarted = 0L
    private val zoomFrames: Timer =
        Timer(16) {
            val t =
                if (UiMotion.isReducedMotionEnabled()) {
                    1.0
                } else {
                    ((System.nanoTime() - zoomStarted).toDouble() / VIEW_GLIDE_NANOS).coerceIn(0.0, 1.0)
                }
            val eased = UiMotion.easeOutCubic(t)
            zoomLevelTo(if (t >= 1) zoomTarget else zoomFrom + (zoomTarget - zoomFrom) * eased, null, deferOffscreenEditors = true)
            if (t >= 1) zoomFrames.stop()
        }

    init {
        scroll.viewport.scrollMode = JViewport.SIMPLE_SCROLL_MODE
        listOf(scroll.horizontalScrollBar, scroll.verticalScrollBar).forEach { bar ->
            bar.addAdjustmentListener { if (it.valueIsAdjusting) stopGlides() }
        }
    }

    /** Whether the pointer of [e] is over the view, rather than its scroll bars or what lies around it. */
    fun shows(e: MouseEvent): Boolean =
        Rectangle(scroll.viewport.size).contains(SwingUtilities.convertPoint(e.component, e.point, scroll.viewport))

    /** Keeps what is in view scrollable, however the view got there. */
    fun reserveShown() {
        val view = viewRect
        surface.reserve(view.x.toLong() + view.width, view.y.toLong() + view.height)
    }

    /** Glides the view the least distance that brings [target] (canvas coordinates) into it. */
    fun bringIntoView(target: Rectangle) {
        val shown = viewRect
        glideTo(
            canvasNearestScroll(target.x, target.width, shown.x, shown.width),
            canvasNearestScroll(target.y, target.height, shown.y, shown.height),
        )
    }

    /** Where the view's top left goes to centre [card] below the floating bars, or to show its top left if it is larger. */
    fun centred(card: Rectangle): Point {
        val extent = scroll.viewport.extentSize
        val top = JBUI.scale(CANVAS_FLOATING_ROW_SPACE) + zoomScaled(16, zoom)
        return Point(
            if (card.width <= extent.width) card.x + card.width / 2 - extent.width / 2 else card.x - zoomScaled(16, zoom),
            if (card.height <= extent.height - top) card.y + card.height / 2 - (extent.height + top) / 2 else card.y - top,
        )
    }

    /** Scrolls by [dx] and [dy], growing the canvas past its edges; with [edge], goes to its current edges instead. */
    fun scrollBy(
        dx: Int,
        dy: Int,
        edge: Boolean,
    ) {
        stopGlides()
        val at = scroll.viewport.viewPosition
        val maxX = maxOf(0, surface.preferredSize.width - scroll.viewport.width)
        val maxY = maxOf(0, surface.preferredSize.height - scroll.viewport.height)
        scrollTo(canvasScrollTarget(at.x, dx, maxX, edge), canvasScrollTarget(at.y, dy, maxY, edge))
    }

    /** Moves the view's [position] to ([x], [y]). */
    fun scrollToPosition(
        x: Long,
        y: Long,
    ) = scrollTo(x + surface.origin.x, y + surface.origin.y)

    /** Zooms with the wheel around the pointer, once per frame however fast the wheel turns. */
    fun wheelZoom(e: MouseWheelEvent) {
        stopGlides()
        wheelZoom = wheelZoomTarget(wheelZoom ?: zoom, e.preciseWheelRotation)
        wheelAnchor = SwingUtilities.convertPoint(e.component, e.point, scroll.viewport)
        if (!zoomFrame.isRunning) zoomFrame.start()
    }

    fun wheelScroll(e: MouseWheelEvent) {
        stopGlides()
        // At an edge of the canvas, the wheel goes on past it, growing the canvas, rather than stopping there.
        val horizontal = e.isShiftDown
        val rotation = e.preciseWheelRotation
        val at = scroll.viewport.viewPosition
        val extent = scroll.viewport.extentSize
        val size = surface.preferredSize
        val atEdge = wheelPushesPastEdge(horizontal, rotation, at.x, at.y, extent.width, extent.height, size.width, size.height)
        if (atEdge && rotation != 0.0) {
            val delta = wheelEdgeDelta(rotation, e.scrollAmount, zoomScaled(24, zoom))
            if (horizontal) scrollTo(at.x.toLong() + delta, at.y) else scrollTo(at.x, at.y.toLong() + delta)
            return
        }
        scroll.dispatchEvent(SwingUtilities.convertMouseEvent(e.component, e, scroll))
    }

    /**
     * Eases the view's top left to ([x], [y]) so the reader can follow where the canvas went, as the Diffs wall does
     * between files; at once when not on screen. A new destination mid-way continues from where the view is.
     */
    fun glideTo(
        x: Int,
        y: Int,
    ) {
        // Glides stay within the canvas; only the reader's own panning grows it.
        val destination = CanvasPlacement(maxOf(x, 0), maxOf(y, 0))
        if (!scroll.isShowing) return scrollTo(destination.x, destination.y)
        // The glide runs relative to the canvas origin, which the reader may grow on the way.
        val origin = surface.origin
        val at = scroll.viewport.viewPosition
        val now = System.nanoTime()
        scrollMotion.target("viewport", CanvasPlacement(at.x - origin.x, at.y - origin.y), now, false)
        scrollMotion.target("viewport", CanvasPlacement(destination.x - origin.x, destination.y - origin.y), now, true)
        scrollFrames.start()
    }

    /** Zooms to [requested], keeping the content under [anchor] (viewport coordinates; the middle by default) in place. */
    fun zoomTo(
        requested: Double,
        anchor: Point? = null,
    ) {
        zoomFrames.stop()
        zoomLevelTo(requested, anchor)
    }

    /**
     * One step of [zoomTo] that leaves a zoom glide running, so the glide's frames can use it. With
     * [deferOffscreenEditors], only editors on or near the screen re-font now; the rest follow once zooming pauses.
     */
    private fun zoomLevelTo(
        requested: Double,
        anchor: Point?,
        deferOffscreenEditors: Boolean = false,
    ) {
        zoomFrame.stop()
        wheelZoom = null
        wheelAnchor = null
        val next = clampCanvasZoom(requested)
        if (next == zoom) return
        val viewport = scroll.viewport
        val point = anchor ?: Point(viewport.width / 2, viewport.height / 2)
        val previous = viewport.viewPosition
        val ratio = next / zoom
        val tracked = CanvasZoomAnchor(surface, Point(previous.x + point.x, previous.y + point.y))
        scrollFrames.stop()
        surface.resetMotion()
        surface.scaleOrigin(ratio)
        surface.zoom = next
        // What the viewport shows before and after the step, in content coordinates before it.
        editorZoomArea =
            if (deferOffscreenEditors) {
                Rectangle(previous, viewport.size).union(
                    Rectangle(
                        (previous.x + point.x - point.x / ratio).toInt(),
                        (previous.y + point.y - point.y / ratio).toInt(),
                        (viewport.width / ratio).toInt() + 1,
                        (viewport.height / ratio).toInt() + 1,
                    ),
                )
            } else {
                null
            }
        try {
            applyZoom(surface)
        } finally {
            editorZoomArea = null
        }
        if (staleEditorZoom.isEmpty()) editorZoomSync.stop() else editorZoomSync.restart()
        surface.revalidate()
        scroll.validate()
        layoutZoomContent(surface)
        val destination = tracked.resolve(surface, ratio)
        scrollTo(destination.x - point.x, destination.y - point.y)
        surface.repaint()
        onZoomed()
    }

    /** Glides the zoom by [factor] from where an ongoing zoom glide is heading, snapping to 100% when a step crosses it. */
    fun zoomStep(factor: Double) {
        val base = if (zoomFrames.isRunning) zoomTarget else zoom
        glideZoom(zoomStepTarget(base, factor))
    }

    /** Eases the zoom to [requested] around the middle of the view, as [glideTo] does for scrolling; at once off screen. */
    fun glideZoom(requested: Double) {
        val next = clampCanvasZoom(requested)
        if (!scroll.isShowing) return zoomTo(next)
        zoomFrom = zoom
        zoomTarget = next
        zoomStarted = System.nanoTime()
        zoomFrames.start()
    }

    /** Stops the view's scroll and zoom glides, as the reader takes over with the mouse or scroll bars. */
    fun stopGlides() {
        stopScrolling()
        zoomFrames.stop()
    }

    fun stopScrolling() = scrollFrames.stop()

    private fun applyZoom(component: Component) {
        if (component is CanvasSourcePane || component is CanvasDiffPane) return
        if (component is JComponent) (component.getClientProperty(BASE_FONT) as? Font)?.let { component.font = it.zoomed(zoom) }
        (component as? Container)?.components?.forEach(::applyZoom)
        if (component is CanvasCardView) {
            val area = editorZoomArea
            val now = area == null || component.parent !== surface || component.bounds.intersects(area)
            component.applyZoom(editors = now)
            if (now) staleEditorZoom.remove(component) else staleEditorZoom.add(component)
        }
        if (component is CanvasMoreCard) component.applyZoom(zoom)
    }

    /** Re-fonts the editors that [zoomLevelTo] left at an earlier zoom. */
    private fun syncEditorZoom() {
        if (staleEditorZoom.isEmpty()) return
        staleEditorZoom.filter { it.parent === surface }.forEach { it.applyEditorZoom() }
        staleEditorZoom.clear()
        surface.revalidate()
        surface.repaint()
    }

    /** Shows [component] in [base] at the current zoom, now and after each zoom change. */
    fun <T : JComponent> zoomFont(
        component: T,
        base: Font,
    ): T =
        component.apply {
            putClientProperty(BASE_FONT, base)
            font = base.zoomed(zoom)
        }

    /**
     * Shows the canvas from ([x], [y]) on. Before the canvas's left or top edge, the canvas grows there first, so the
     * reader can pan any way without hitting a wall.
     */
    private fun scrollTo(
        x: Number,
        y: Number,
        animationFrame: Boolean = false,
    ) {
        if (!animationFrame) scrollFrames.stop()
        val viewport = scroll.viewport
        var wantedX = x.toLong()
        var wantedY = y.toLong()
        if (wantedX < 0 || wantedY < 0) {
            // Grow in generous steps, so a steady pan does not relayout on every frame.
            val dx = canvasGrowth(wantedX, viewport.width, JBUI.scale(CANVAS_MARGIN))
            val dy = canvasGrowth(wantedY, viewport.height, JBUI.scale(CANVAS_MARGIN))
            surface.growOrigin(dx.toInt(), dy.toInt())
            wantedX += dx
            wantedY += dy
        }
        val left = clampCanvasScroll(wantedX, viewport.width)
        val top = clampCanvasScroll(wantedY, viewport.height)
        surface.reserve(left + viewport.width, top + viewport.height)
        viewport.viewSize = surface.preferredSize
        viewport.viewPosition = Point(left.toInt(), top.toInt())
    }

    fun dispose() {
        zoomFrame.stop()
        editorZoomSync.stop()
        staleEditorZoom.clear()
        stopGlides()
    }

    private companion object {
        /** How long the view takes to glide to a card, line or zoom: long enough to follow, short enough not to wait. */
        const val VIEW_GLIDE_NANOS = 320_000_000L
        const val BASE_FONT = "insight.canvas.baseFont"
    }
}
