package dev.insight.diff.walk.ui

import java.awt.geom.Line2D
import java.awt.geom.Point2D

/** The point at [t] (0 to 1) on the cubic Bezier curve through [p0], [p1], [p2] and [p3]. */
internal fun walkBezier(
    p0: Point2D.Double,
    p1: Point2D.Double,
    p2: Point2D.Double,
    p3: Point2D.Double,
    t: Double,
): Point2D.Double {
    val u = 1 - t
    val a = u * u * u
    val b = 3 * u * u * t
    val c = 3 * u * t * t
    val d = t * t * t
    return Point2D.Double(a * p0.x + b * p1.x + c * p2.x + d * p3.x, a * p0.y + b * p1.y + c * p2.y + d * p3.y)
}

/** The distance from [p] to the polyline through [points]; [Double.MAX_VALUE] when it has no segment. */
internal fun walkDistanceToPolyline(
    points: List<Point2D.Double>,
    p: Point2D.Double,
): Double = points.zipWithNext().minOfOrNull { (a, b) -> Line2D.ptSegDist(a.x, a.y, b.x, b.y, p.x, p.y) } ?: Double.MAX_VALUE

/** [text] cut at its end with an ellipsis so that it is at most [room] wide by [width]. */
internal fun walkFitEnd(
    text: String,
    room: Int,
    width: (String) -> Int,
): String {
    if (width(text) <= room) return text
    var end = text.length
    while (end > 0 && width(text.take(end) + "…") > room) end--
    return text.take(end) + "…"
}

/** [text] cut at its start with an ellipsis so that it is at most [room] wide by [width]. */
internal fun walkFitStart(
    text: String,
    room: Int,
    width: (String) -> Int,
): String {
    if (width(text) <= room) return text
    var start = 0
    while (start < text.length && width("…" + text.drop(start)) > room) start++
    return "…" + text.drop(start)
}

/** The index of the card after ([forward]) or before [current] among [size] cards, wrapping; the first or last when none is current. */
internal fun walkNextCardIndex(
    current: Int,
    size: Int,
    forward: Boolean,
): Int =
    when {
        current < 0 -> if (forward) 0 else size - 1
        forward -> (current + 1) % size
        else -> (current - 1 + size) % size
    }

/** The zoom that fits content of [contentWidth] by [contentHeight] into a view of [viewWidth] by [viewHeight], never above 100%. */
internal fun walkFitZoom(
    contentWidth: Double,
    contentHeight: Double,
    viewWidth: Int,
    viewHeight: Int,
    margin: Int,
    min: Double,
    max: Double,
): Double = minOf((viewWidth - 2.0 * margin) / contentWidth, (viewHeight - 2.0 * margin) / contentHeight, 1.0).coerceIn(min, max)

/** How far a page key moves: the visible extent at [zoom] less one [step], and at least one step. */
internal fun walkPageDistance(
    extent: Int,
    zoom: Double,
    step: Double,
): Double = maxOf(extent / zoom - step, step)
