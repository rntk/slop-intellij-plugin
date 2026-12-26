package dev.insight.canvas

import kotlin.math.pow
import kotlin.math.roundToInt

/** The range the canvas zooms in, as a factor of 100%. */
internal const val CANVAS_MIN_ZOOM = 0.05
internal const val CANVAS_MAX_ZOOM = 3.0

/** The zoom factor one wheel notch multiplies by while Ctrl or Cmd is held. */
internal const val CANVAS_WHEEL_ZOOM_STEP = 1.15

internal fun clampCanvasZoom(zoom: Double) = zoom.coerceIn(CANVAS_MIN_ZOOM, CANVAS_MAX_ZOOM)

internal fun canvasZoomLabel(zoom: Double) = "${(zoom * 100).roundToInt()}%"

/** The zoom a wheel rotation of [rotation] notches (negative: away from the user, zooming in) leads to from [current]. */
internal fun wheelZoomTarget(
    current: Double,
    rotation: Double,
) = clampCanvasZoom(current * CANVAS_WHEEL_ZOOM_STEP.pow(-rotation))

/** The zoom a step by [factor] from [base] leads to, snapping to 100% when the step crosses it. */
internal fun zoomStepTarget(
    base: Double,
    factor: Double,
): Double {
    val next = clampCanvasZoom(base * factor)
    return if (base != 1.0 && minOf(base, next) < 1.0 && maxOf(base, next) > 1.0) 1.0 else next
}

/**
 * Whether a wheel rotation pushes against an edge of the canvas: the view at ([x], [y]) with an extent of
 * [extentWidth] by [extentHeight] in content of [width] by [height]. Negative rotation goes up or left.
 */
internal fun wheelPushesPastEdge(
    horizontal: Boolean,
    rotation: Double,
    x: Int,
    y: Int,
    extentWidth: Int,
    extentHeight: Int,
    width: Int,
    height: Int,
): Boolean =
    if (horizontal) {
        (rotation < 0 && x <= 0) || (rotation > 0 && x + extentWidth >= width)
    } else {
        (rotation < 0 && y <= 0) || (rotation > 0 && y + extentHeight >= height)
    }

/** How far a wheel rotation scrolls past an edge, in pixels: [unit] per scroll amount, at least one. */
internal fun wheelEdgeDelta(
    rotation: Double,
    scrollAmount: Int,
    unit: Int,
) = (rotation * scrollAmount.coerceAtLeast(1) * unit).roundToInt()

/**
 * How much the canvas grows to show [wanted], a scroll offset: nothing from 0 on, otherwise the missing part plus
 * at least [margin] or the view's [extent], so a steady pan does not relayout on every frame.
 */
internal fun canvasGrowth(
    wanted: Long,
    extent: Int,
    margin: Int,
): Long =
    if (wanted >= 0) {
        0L
    } else {
        (-wanted + maxOf(extent, margin)).coerceAtMost((Int.MAX_VALUE / 4).toLong())
    }

/** [wanted] limited to what a view of [extent] can show without overflowing an Int. */
internal fun clampCanvasScroll(
    wanted: Long,
    extent: Int,
): Long = wanted.coerceIn(0L, (Int.MAX_VALUE - extent).toLong())

/** The width of the breadcrumb trail and whether it shares a row with the controls. */
internal data class CanvasTrailLayout(
    val sameRow: Boolean,
    val width: Int,
)

/**
 * Lays the trail out left of the controls when [minWidth] fits there; otherwise it drops below them and may use the
 * whole [viewWidth] between the [gap]s. The trail is never wider than it wants to be ([preferred]).
 */
internal fun canvasTrailLayout(
    viewWidth: Int,
    controlsWidth: Int,
    preferred: Int,
    gap: Int,
    minWidth: Int,
): CanvasTrailLayout {
    val room = viewWidth - controlsWidth - 3 * gap
    val sameRow = room >= minWidth
    return CanvasTrailLayout(sameRow, minOf(preferred, maxOf(if (sameRow) room else viewWidth - 2 * gap, 0)))
}

/**
 * The zoom that leaves a card the reader was sent to readable from [current]: 100% when zoomed further out, otherwise
 * [current] itself, as a reader already closer should not be pulled back.
 */
internal fun canvasCardFocusZoom(current: Double) = clampCanvasZoom(maxOf(current, 1.0))

/**
 * Where keys scrolling [delta] pixels on one axis take a view at [at]. With [edge], as for Home and End, they go to the
 * canvas's current edge, 0 or [max]; else they step on past it, growing the canvas.
 */
internal fun canvasScrollTarget(
    at: Int,
    delta: Int,
    max: Int,
    edge: Boolean,
): Long =
    when {
        delta == 0 -> at.toLong()
        edge -> if (delta > 0) max.toLong() else 0L
        else -> at.toLong() + delta
    }

/**
 * Where a view starting at [viewStart] and [viewLength] long goes on one axis to show the [length] from [start], moving as
 * little as it can; it shows the end of what is too long for it, unless it comes from beyond the start.
 */
internal fun canvasNearestScroll(
    start: Int,
    length: Int,
    viewStart: Int,
    viewLength: Int,
): Int =
    when {
        start < viewStart -> start
        start + length > viewStart + viewLength -> start + length - viewLength
        else -> viewStart
    }
