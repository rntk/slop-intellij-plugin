package dev.insight.review.wall

import dev.insight.ui.UiMotion
import java.awt.Dimension
import java.awt.Point
import java.awt.Toolkit
import javax.swing.Timer
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** The part of a page in view, in screen pixels: the scrolled [content] behind it and where the zoomed wall starts in that. */
internal class WallViewport(
    val position: Point,
    val size: Dimension,
    val content: Dimension,
    val offset: Point,
)

/** The page a [WallCamera] moves. Everything is read live, since zooming the wall resizes the page's content. */
internal interface WallCameraPage {
    val isShowing: Boolean

    /** The page's viewport as it is now, or null while the wall is in none. */
    fun viewport(): WallViewport?

    /** Scrolls the viewport to exactly [position]. */
    fun moveTo(position: Point)

    /** Measures and lays out the wall again, so [viewport] tells its new size. */
    fun relayout()

    fun repaint()
}

/** Starts the camera's timers on the UI thread; calling the result stops the timer, and a tick already queued with it. */
internal fun interface WallTimers {
    fun start(
        delayMs: Int,
        repeats: Boolean,
        tick: () -> Unit,
    ): () -> Unit
}

internal val SWING_TIMERS: WallTimers =
    WallTimers { delayMs, repeats, tick ->
        val timer = Timer(delayMs) { tick() }
        timer.isRepeats = repeats
        timer.start()
        timer::stop
    }

/**
 * The zoom of a wall and the way its page scrolls: zooms around a point, eases to a card and back to the overview, and keeps every
 * position inside the page. Knows nothing of the cards; those are given as rectangles at 100%.
 */
internal class WallCamera(
    private val page: WallCameraPage,
    private val timers: WallTimers = SWING_TIMERS,
    private val nanoTime: () -> Long = System::nanoTime,
    private val reducedMotion: () -> Boolean = UiMotion::isReducedMotionEnabled,
    /** Called when [zoom] has changed, before the page is laid out for it. */
    private val onZoomed: () -> Unit,
) {
    var zoom = 1.0
        private set

    /** Set once the reader zooms, so a later pack keeps their zoom. */
    var zoomTouched = false
        private set

    /** The zoom and view position from before card focus, restored by Escape. */
    private var overview: Pair<Double, Point>? = null

    /** Whether the reader is reading one card, and can go back to the overview. */
    val focusing: Boolean get() = overview != null

    private var stopClickZoom: (() -> Unit)? = null
    private var stopEasing: (() -> Unit)? = null
    private var onAnimationDone: (() -> Unit)? = null

    /** Starts over at [zoom] without a card focus, as for a new layout or one restored with its own zoom. */
    fun reset(
        zoom: Double = 1.0,
        touched: Boolean = false,
    ) {
        overview = null
        zoomTouched = touched
        setZoom(zoom)
    }

    /** Picks a zoom for a freshly packed wall of [extent] in [available] room, unless the reader chose one. */
    fun autoZoom(
        extent: WallRect,
        available: Dimension,
    ) {
        if (!zoomTouched) setZoom(wallInitialZoom(extent, available.width, available.height))
    }

    private fun setZoom(value: Double) {
        if (value == zoom) return
        zoom = value
        onZoomed()
    }

    /** The part of the wall in view at 100%, or null before the viewport has a size. */
    fun logicalViewport(): WallRect? {
        val viewport = page.viewport() ?: return null
        val size = viewport.size
        if (size.width <= 0 || size.height <= 0) return null
        val x = floor((viewport.position.x - viewport.offset.x) / zoom).toInt()
        val y = floor((viewport.position.y - viewport.offset.y) / zoom).toInt()
        val w = ceil(size.width / zoom).toInt().coerceAtLeast(1)
        val h = ceil(size.height / zoom).toInt().coerceAtLeast(1)
        return WallRect(x, y, w, h)
    }

    /** Scrolls to the position nearest ([x], [y]) inside the page, leaving a running animation alone. */
    fun scrollTo(
        x: Int,
        y: Int,
    ) {
        val viewport = page.viewport() ?: return
        val content = viewport.content
        page.moveTo(wallClampScroll(x, y, content.width, content.height, viewport.size.width, viewport.size.height))
    }

    fun scrollBy(
        dx: Int,
        dy: Int,
    ) {
        stopAnimation()
        val at = page.viewport()?.position ?: return
        scrollTo(at.x + dx, at.y + dy)
    }

    /** Paints the wall at [value] and scrolls to ([x], [y]) once the page has measured it again. */
    private fun place(
        value: Double,
        x: Int,
        y: Int,
    ) {
        setZoom(value)
        page.relayout()
        scrollTo(x, y)
        page.repaint()
    }

    /** Zooms to [target], keeping the content under [anchor] (in the viewport; its centre by default) where it is. */
    fun zoomTo(
        target: Double,
        anchor: Point? = null,
    ) {
        stopAnimation()
        val next = wallClampZoom(target)
        zoomTouched = true
        val viewport = page.viewport() ?: return place(next, 0, 0)
        val at = anchor ?: Point(viewport.size.width / 2, viewport.size.height / 2)
        val offset = viewport.offset
        val position = viewport.position
        place(
            next,
            wallZoomAround(position.x.toDouble(), at.x.toDouble(), offset.x.toDouble(), zoom, next).roundToInt(),
            wallZoomAround(position.y.toDouble(), at.y.toDouble(), offset.y.toDouble(), zoom, next).roundToInt(),
        )
    }

    /** Zooms by [factor] around [anchor], as [zoomTo] does. */
    fun zoomBy(
        factor: Double,
        anchor: Point? = null,
    ) = zoomTo(wallZoomBy(zoom, factor), anchor)

    /** Shows a wall of [extent] whole, from its top-left corner. */
    fun fit(extent: WallRect) {
        val viewport = page.viewport() ?: return
        val offset = viewport.offset
        easeTo(wallFitZoom(extent, viewport.size.width - offset.x, viewport.size.height - offset.y), Point(0, 0))
    }

    /** Remembers the overview to go back to, unless a card already has the focus. */
    fun beginFocus() {
        if (overview != null) return
        overview = zoom to (page.viewport() ?: return).position
    }

    /** Eases back to the overview from before [beginFocus]; false when no card had the focus. */
    fun leaveFocus(): Boolean {
        val (zoom, position) = overview ?: return false
        overview = null
        animate(zoom, position)
        return true
    }

    /** Drops the overview without moving there. */
    fun forgetFocus() {
        overview = null
    }

    /**
     * The zoom and view position for reading the card at [rect] in the leftmost [width] of [viewport] with [margin] around it; with
     * [fitHeight] its whole height fits too.
     */
    fun cardFocus(
        viewport: WallViewport,
        rect: WallRect,
        width: Int,
        margin: Int,
        fitHeight: Boolean,
    ): Pair<Double, Point> {
        val height = viewport.size.height
        val target =
            wallFocusZoom(
                rect.width,
                width,
                zoom,
                margin,
                blockHeight = rect.height.takeIf { fitHeight },
                viewportHeight = height,
            )
        return target to wallFocusPosition(rect, target, viewport.offset.x, viewport.offset.y, width, height, margin)
    }

    /** Eases to a zoom the reader asked for, which later packs keep. */
    fun easeTo(
        target: Double,
        position: Point,
    ) {
        zoomTouched = true
        animate(target, position)
    }

    /** Eases the scroll to ([x], [y]) at the current zoom. */
    fun easeScrollTo(
        x: Int,
        y: Int,
    ) = animate(zoom, Point(x, y))

    /** Runs [action] once the reader has had time for a second click, unless the camera is moved or stopped first. */
    fun afterClick(action: () -> Unit) {
        val delay = (Toolkit.getDefaultToolkit().getDesktopProperty("awt.multiClickInterval") as? Int) ?: 500
        stopClickZoom =
            timers.start(delay, false) {
                stopClickZoom = null
                action()
            }
    }

    /** Eases the zoom and scroll to [target] and [position] over a moment; at once when not on screen. */
    private fun animate(
        target: Double,
        position: Point,
    ) {
        stopAnimation()
        val from = page.viewport()?.position
        if (from == null || !page.isShowing) {
            place(target, position.x, position.y)
            return
        }
        val fromZoom = zoom
        val started = nanoTime()
        stopEasing =
            timers.start(FRAME_MS, true) {
                val t = if (reducedMotion()) 1.0 else ((nanoTime() - started) / 1e6 / ANIMATION_MS).coerceAtMost(1.0)
                val eased = UiMotion.easeOutCubic(t)
                place(
                    fromZoom + (target - fromZoom) * eased,
                    (from.x + (position.x - from.x) * eased).roundToInt(),
                    (from.y + (position.y - from.y) * eased).roundToInt(),
                )
                if (t >= 1.0) {
                    val done = onAnimationDone
                    stopAnimation()
                    done?.invoke()
                }
            }
    }

    /** Runs [action] when the running animation ends by itself, or now when there is none. */
    fun whenSettled(action: () -> Unit) {
        if (stopEasing != null) onAnimationDone = action else action()
    }

    /** Stops where the wall is now, dropping a waiting click and what [whenSettled] was to run. */
    fun stopAnimation() {
        stopClickZoom?.invoke()
        stopClickZoom = null
        stopEasing?.invoke()
        stopEasing = null
        onAnimationDone = null
    }

    private companion object {
        const val FRAME_MS = 15
        const val ANIMATION_MS = 180.0
    }
}
