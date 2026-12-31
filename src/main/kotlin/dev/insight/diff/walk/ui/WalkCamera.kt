package dev.insight.diff.walk.ui

import dev.insight.ui.UiMotion
import java.awt.Dimension
import java.awt.Point
import kotlin.math.abs

/**
 * What part of the walkthrough's canvas is in view: the canvas point at the view's top left and the zoom. Moves made for the
 * reader glide. While [focusing] on one card it remembers the overview to go back to.
 */
internal class WalkCamera(
    private val viewport: () -> Dimension,
    private val isShowing: () -> Boolean,
    /** The view moved, or a glide started and wants [frame] calls until it returns false. */
    private val moved: () -> Unit,
    private val zoomChanged: (Double) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    var x = 0.0
        private set
    var y = 0.0
        private set
    var zoom = 1.0
        private set

    private class View(
        val x: Double,
        val y: Double,
        val zoom: Double,
    )

    private class Glide(
        val from: View,
        val to: View,
        val started: Long,
    )

    private var glide: Glide? = null
    private var overview: View? = null

    /** Whether the reader is reading one card, and can go back to the overview. */
    val focusing: Boolean get() = overview != null

    /** Shows the canvas from ([x], [y]) at [zoom] at once. */
    fun place(
        x: Double,
        y: Double,
        zoom: Double = this.zoom,
    ) {
        glide = null
        set(x, y, zoom)
        moved()
    }

    private fun set(
        x: Double,
        y: Double,
        zoom: Double,
    ) {
        this.x = x
        this.y = y
        if (zoom == this.zoom) return
        this.zoom = zoom
        zoomChanged(zoom)
    }

    fun moveBy(
        dx: Double,
        dy: Double,
    ) = place(x + dx, y + dy)

    /** Eases to ([x], [y]) at [zoom]; at once when not on screen. */
    fun glideTo(
        x: Double,
        y: Double,
        zoom: Double = this.zoom,
    ) {
        if (!isShowing()) return place(x, y, zoom)
        glide = Glide(View(this.x, this.y, this.zoom), View(x, y, zoom), nanoTime())
        moved()
    }

    fun stop() {
        glide = null
    }

    /** Where a running glide ends, else where the view is. */
    val targetY: Double get() = glide?.to?.y ?: y

    /** Moves a running glide on; false when there is none. */
    fun frame(): Boolean {
        val glide = glide ?: return false
        val t = if (UiMotion.isReducedMotionEnabled()) 1.0 else ((nanoTime() - glide.started) / GLIDE_NANOS).coerceAtMost(1.0)
        if (t >= 1.0) {
            this.glide = null
            set(glide.to.x, glide.to.y, glide.to.zoom)
            return true
        }
        val eased = UiMotion.easeOutCubic(t)

        fun between(
            from: Double,
            to: Double,
        ) = from + (to - from) * eased
        // Eases what is on screen, so a zoom and a pan end together without swinging past the card.
        val zoom = between(glide.from.zoom, glide.to.zoom)
        set(
            between(glide.from.x * glide.from.zoom, glide.to.x * glide.to.zoom) / zoom,
            between(glide.from.y * glide.from.zoom, glide.to.y * glide.to.zoom) / zoom,
            zoom,
        )
        return true
    }

    /** Zooms to [target], keeping the canvas under [anchor] where it is. */
    fun zoomTo(
        target: Double,
        anchor: Point,
    ) {
        if (abs(target - zoom) < 1e-9) return
        place(x + anchor.x / zoom - anchor.x / target, y + anchor.y / zoom - anchor.y / target, target)
    }

    /** The view of [rect] at [zoom]: centred on each axis where it fits with [margin] around it, else from its start. */
    fun viewOf(
        rect: WalkRect,
        margin: Int,
        zoom: Double = this.zoom,
    ): Pair<Double, Double> {
        val size = viewport()
        val room = margin / zoom

        fun start(
            at: Int,
            extent: Int,
            view: Double,
        ) = if (extent + 2 * room <= view) at + extent / 2 - view / 2 else at - room
        return start(rect.x, rect.width, size.width / zoom) to start(rect.y, rect.height, size.height / zoom)
    }

    /** Remembers the overview to go back to, unless a card already has the focus. */
    fun beginFocus() {
        if (overview == null) overview = View(x, y, zoom)
    }

    /** Eases back to the overview from before [beginFocus]; false when no card had the focus. */
    fun leaveFocus(): Boolean {
        val view = overview ?: return false
        overview = null
        glideTo(view.x, view.y, view.zoom)
        return true
    }

    /** Drops the overview, giving its left, top and zoom, or null when no card had the focus. */
    fun leaveOverview(): Triple<Double, Double, Double>? = overview?.let { Triple(it.x, it.y, it.zoom) }.also { overview = null }

    /** Drops the overview without moving there. */
    fun forgetFocus() {
        overview = null
    }

    private companion object {
        const val GLIDE_NANOS = 220_000_000.0
    }
}
