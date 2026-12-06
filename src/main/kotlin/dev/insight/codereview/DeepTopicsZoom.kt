package dev.insight.codereview

import kotlin.math.roundToInt

/** A Document view position: its zoom and the scroll offset of its body at that zoom. */
internal data class DeepTopicsViewPoint(
    val zoom: Double,
    val x: Int,
    val y: Int,
)

/**
 * The way back from a jump into a topic. Returning swaps the saved view with the current one, so the same control
 * toggles between the overview and the topic.
 */
internal class DeepTopicsViewReturn {
    private var saved: DeepTopicsViewPoint? = null

    val hasReturnPoint: Boolean get() = saved != null

    fun capture(current: DeepTopicsViewPoint) {
        saved = current
    }

    /** The saved view, leaving [current] as the next way back; null when there is nothing to return to. */
    fun swap(current: DeepTopicsViewPoint): DeepTopicsViewPoint? {
        val target = saved ?: return null
        saved = current
        return target
    }

    fun clear() {
        saved = null
    }
}

internal enum class DeepTopicsKey { UP, DOWN, LEFT, RIGHT, PAGE_UP, PAGE_DOWN, HOME, END }

internal object DeepTopicsZoom {
    const val MIN = 0.25
    const val MAX = 3.0
    const val STEP = 1.2

    /** Jumping into a topic or code block always uses 100% zoom so text stays at a consistent, readable size. */
    const val FOCUS = 1.0

    fun clamp(zoom: Double): Double = zoom.coerceIn(MIN, MAX)

    /**
     * The scroll offset that shows the beginning of rows starting at [top] (leaving [topInset] above for sticky headers)
     * and shows the columns [left] until [right], centering horizontally when they fit or aligning [left] first when they
     * do not, within a [contentWidth] by [contentHeight] view.
     */
    fun focusScroll(
        left: Int,
        top: Int,
        right: Int,
        viewportWidth: Int,
        viewportHeight: Int,
        contentWidth: Int,
        contentHeight: Int,
        topInset: Int = 0,
    ): Pair<Int, Int> {
        val y = top - topInset
        val width = right - left
        val x = if (width >= viewportWidth) left else right - viewportWidth + (viewportWidth - width) / 2
        return x.coerceIn(0, (contentWidth - viewportWidth).coerceAtLeast(0)) to
            y.coerceIn(0, (contentHeight - viewportHeight).coerceAtLeast(0))
    }

    /** Ease-out cubic over 0..1, so a move starts quickly and settles gently. */
    fun ease(t: Double): Double {
        val u = 1 - t.coerceIn(0.0, 1.0)
        return 1 - u * u * u
    }

    /** The scroll offset a navigation [key] moves to from [x], [y], arrows by [step] and pages by most of the viewport. */
    fun keyScroll(
        key: DeepTopicsKey,
        x: Int,
        y: Int,
        step: Int,
        viewportWidth: Int,
        viewportHeight: Int,
        contentWidth: Int,
        contentHeight: Int,
    ): Pair<Int, Int> {
        val page = (viewportHeight * 0.9).roundToInt()
        val (nx, ny) =
            when (key) {
                DeepTopicsKey.UP -> x to y - step
                DeepTopicsKey.DOWN -> x to y + step
                DeepTopicsKey.LEFT -> x - step to y
                DeepTopicsKey.RIGHT -> x + step to y
                DeepTopicsKey.PAGE_UP -> x to y - page
                DeepTopicsKey.PAGE_DOWN -> x to y + page
                DeepTopicsKey.HOME -> 0 to 0
                DeepTopicsKey.END -> x to contentHeight
            }
        return nx.coerceIn(0, (contentWidth - viewportWidth).coerceAtLeast(0)) to
            ny.coerceIn(0, (contentHeight - viewportHeight).coerceAtLeast(0))
    }

    /** The scroll offset that keeps the content under [anchorX], [anchorY] in the viewport in place while zooming [from] to [to]. */
    fun anchoredScroll(
        scrollX: Int,
        scrollY: Int,
        anchorX: Int,
        anchorY: Int,
        from: Double,
        to: Double,
    ): Pair<Int, Int> {
        val ratio = to / from
        return ((scrollX + anchorX) * ratio - anchorX).roundToInt().coerceAtLeast(0) to
            ((scrollY + anchorY) * ratio - anchorY).roundToInt().coerceAtLeast(0)
    }
}
