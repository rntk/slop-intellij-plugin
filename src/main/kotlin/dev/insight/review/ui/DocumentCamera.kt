package dev.insight.review.ui

import java.awt.geom.Point2D
import java.awt.geom.Rectangle2D
import kotlin.math.abs
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * What a zoomable document shows: [zoom] screen pixels per document pixel, with the document point [x], [y] at the
 * viewport's top-left corner. Documents are laid out once at 100%; every zoom and scroll is only a change of camera.
 */
internal data class DocumentCamera(
    val zoom: Double,
    val x: Double,
    val y: Double,
) {
    fun toScreen(document: Point2D): Point2D.Double = Point2D.Double((document.x - x) * zoom, (document.y - y) * zoom)

    fun toDocument(screen: Point2D): Point2D.Double = Point2D.Double(x + screen.x / zoom, y + screen.y / zoom)

    fun toScreen(document: Rectangle2D): Rectangle2D.Double =
        Rectangle2D.Double((document.x - x) * zoom, (document.y - y) * zoom, document.width * zoom, document.height * zoom)

    /** The document area a [width] by [height] viewport shows. */
    fun visible(
        width: Double,
        height: Double,
    ): Rectangle2D.Double = Rectangle2D.Double(x, y, width / zoom, height / zoom)

    /** This camera at [next] zoom, keeping the document point under [anchor] (viewport pixels) where it is. */
    fun zoomAround(
        anchor: Point2D,
        next: Double,
    ): DocumentCamera = DocumentCamera(next, x + anchor.x / zoom - anchor.x / next, y + anchor.y / zoom - anchor.y / next)

    fun panBy(
        screenDx: Double,
        screenDy: Double,
    ): DocumentCamera = copy(x = x + screenDx / zoom, y = y + screenDy / zoom)
}

/** The viewport size and document size a camera is clamped and fitted against, in screen and document pixels. */
internal data class CameraFrame(
    val viewportWidth: Double,
    val viewportHeight: Double,
    val contentWidth: Double,
    val contentHeight: Double,
)

internal object DocumentCameras {
    /**
     * Keeps the document from leaving the viewport: a document longer than the viewport fills it, a shorter one stays wholly
     * inside it but is not moved otherwise, so zooming out around the pointer never makes the content jump.
     */
    fun clamp(
        camera: DocumentCamera,
        frame: CameraFrame,
    ): DocumentCamera =
        camera.copy(
            x = clampAxis(camera.x, frame.contentWidth, frame.viewportWidth / camera.zoom),
            y = clampAxis(camera.y, frame.contentHeight, frame.viewportHeight / camera.zoom),
        )

    private fun clampAxis(
        position: Double,
        content: Double,
        visible: Double,
    ): Double = if (content >= visible) position.coerceIn(0.0, content - visible) else position.coerceIn(content - visible, 0.0)

    /**
     * The smallest move of [camera] that shows [target] (document pixels) below [topInset] screen pixels, keeping [margin]
     * around it: the whole target when it fits, else its top-left corner.
     */
    fun reveal(
        camera: DocumentCamera,
        target: Rectangle2D,
        frame: CameraFrame,
        topInset: Double = 0.0,
        margin: Double = 0.0,
    ): DocumentCamera {
        val z = camera.zoom
        val x = revealAxis(camera.x, target.x, target.width, frame.viewportWidth / z, margin / z, 0.0)
        val y = revealAxis(camera.y, target.y, target.height, frame.viewportHeight / z, margin / z, topInset / z)
        return camera.copy(x = x, y = y)
    }

    private fun revealAxis(
        position: Double,
        start: Double,
        length: Double,
        visible: Double,
        margin: Double,
        inset: Double,
    ): Double {
        val room = visible - inset - 2 * margin
        val lowest = start - inset - margin
        // Too long to show whole: its start goes to the start of the free space.
        if (length > room) return lowest
        val highest = start + length + margin - visible
        return position.coerceIn(highest, lowest)
    }

    /** A camera path from [from] to [to] and how long to play it, in milliseconds. */
    class Flight(
        val from: DocumentCamera,
        val to: DocumentCamera,
        val durationMs: Double,
        private val path: (Double) -> DocumentCamera,
    ) {
        /** The camera at [progress] (0..1 of [durationMs]), eased. */
        fun at(progress: Double): DocumentCamera =
            when {
                progress <= 0.0 -> from
                progress >= 1.0 -> to
                else -> path(progress)
            }
    }

    /**
     * The path between two cameras that is easiest to follow. When one screen point holds still during the move (it lies in
     * or near the viewport), the move is a pure zoom around that point, so whatever readers look at grows or shrinks in place.
     * Longer jumps follow van Wijk and Nuij's smooth zoom-and-pan path, zooming out on the way when the target is far, so the
     * way from one place to the other can be seen.
     */
    fun flight(
        from: DocumentCamera,
        to: DocumentCamera,
        viewportWidth: Double,
        viewportHeight: Double,
    ): Flight {
        val z0 = from.zoom
        val z1 = to.zoom
        val sameZoom = abs(z1 / z0 - 1) < 1e-6
        if (!sameZoom) {
            val inv = 1 / z0 - 1 / z1
            val fx = (to.x - from.x) / inv
            val fy = (to.y - from.y) / inv
            val slackX = viewportWidth * STILL_POINT_SLACK
            val slackY = viewportHeight * STILL_POINT_SLACK
            if (fx in -slackX..viewportWidth + slackX && fy in -slackY..viewportHeight + slackY) {
                return Flight(from, to, ZOOM_MS) { t -> zoomStep(from, to, easeOut(t)) }
            }
        } else {
            val distance = kotlin.math.hypot((to.x - from.x) * z0, (to.y - from.y) * z0)
            if (distance <= maxOf(viewportWidth, viewportHeight) * NEAR_PAN_VIEWPORTS) {
                val ms = (PAN_MS + distance / maxOf(viewportHeight, 1.0) * PAN_MS_PER_VIEWPORT).coerceAtMost(MAX_MS)
                return Flight(from, to, ms) { t -> lerp(from, to, easeOut(t)) }
            }
        }
        return vanWijk(from, to, viewportWidth, viewportHeight)
    }

    /** Zoom changes geometrically; position is linear in 1/zoom, which keeps the move's still point still. */
    private fun zoomStep(
        from: DocumentCamera,
        to: DocumentCamera,
        t: Double,
    ): DocumentCamera {
        val z = from.zoom * (to.zoom / from.zoom).pow(t)
        val u = (1 / z - 1 / from.zoom) / (1 / to.zoom - 1 / from.zoom)
        return DocumentCamera(z, from.x + (to.x - from.x) * u, from.y + (to.y - from.y) * u)
    }

    private fun lerp(
        from: DocumentCamera,
        to: DocumentCamera,
        t: Double,
    ) = DocumentCamera(from.zoom + (to.zoom - from.zoom) * t, from.x + (to.x - from.x) * t, from.y + (to.y - from.y) * t)

    /** "Smooth and efficient zooming and panning" (van Wijk and Nuij, 2003) over viewport centers and widths. */
    private fun vanWijk(
        from: DocumentCamera,
        to: DocumentCamera,
        viewportWidth: Double,
        viewportHeight: Double,
    ): Flight {
        val w0 = viewportWidth / from.zoom
        val w1 = viewportWidth / to.zoom
        val ux0 = from.x + w0 / 2
        val uy0 = from.y + viewportHeight / from.zoom / 2
        val ux1 = to.x + w1 / 2
        val uy1 = to.y + viewportHeight / to.zoom / 2
        val dx = ux1 - ux0
        val dy = uy1 - uy0
        val d2 = dx * dx + dy * dy
        val rho = RHO
        val rho2 = rho * rho
        val path: (Double) -> Triple<Double, Double, Double>
        val length: Double
        if (d2 < 1e-9) {
            if (abs(ln(w1 / w0)) < 1e-9) return Flight(from, to, 0.0) { to }
            length = ln(w1 / w0) / rho
            path = { s -> Triple(ux0 + s / length * dx, uy0 + s / length * dy, w0 * exp(rho * s)) }
        } else {
            val d1 = sqrt(d2)
            val b0 = (w1 * w1 - w0 * w0 + rho2 * rho2 * d2) / (2 * w0 * rho2 * d1)
            val b1 = (w1 * w1 - w0 * w0 - rho2 * rho2 * d2) / (2 * w1 * rho2 * d1)
            val r0 = ln(sqrt(b0 * b0 + 1) - b0)
            val r1 = ln(sqrt(b1 * b1 + 1) - b1)
            length = (r1 - r0) / rho
            path = { s ->
                val u = w0 / (rho2 * d1) * (cosh(r0) * tanh(rho * s + r0) - sinh(r0))
                Triple(ux0 + u * dx, uy0 + u * dy, w0 * cosh(r0) / cosh(rho * s + r0))
            }
        }
        val ms = (abs(length) * VAN_WIJK_MS_PER_UNIT).coerceIn(PAN_MS, MAX_MS)
        return Flight(from, to, ms) { t ->
            val (ux, uy, w) = path(easeInOut(t) * length)
            val z = viewportWidth / w
            DocumentCamera(z, ux - w / 2, uy - viewportHeight / z / 2)
        }
    }

    fun easeOut(t: Double): Double = 1 - (1 - t.coerceIn(0.0, 1.0)).pow(3)

    fun easeInOut(t: Double): Double {
        val u = t.coerceIn(0.0, 1.0)
        return if (u < 0.5) 4 * u * u * u else 1 - (-2 * u + 2).pow(3) / 2
    }

    /** A still point this far outside the viewport (as a fraction of its size) still reads as zooming in place. */
    private const val STILL_POINT_SLACK = 0.25

    /** Pans within this many viewports glide straight; longer ones zoom out on the way. */
    private const val NEAR_PAN_VIEWPORTS = 1.5
    private const val RHO = 1.2
    const val ZOOM_MS = 280.0
    private const val PAN_MS = 220.0
    private const val PAN_MS_PER_VIEWPORT = 120.0
    private const val VAN_WIJK_MS_PER_UNIT = 420.0
    private const val MAX_MS = 750.0
}
