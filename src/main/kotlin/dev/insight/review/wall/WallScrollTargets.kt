package dev.insight.review.wall

import kotlin.math.roundToInt

/*
 * Where the wall scrolls to for a hunk or a row, and which cards it colours first, as plain functions of the cards' places.
 */

/** An unfolded file of the skim column as hunk stepping sees it, in pixels of the page's view. */
internal class WallHunkFile(
    val path: String,
    /** Where each hunk header has to scroll to, ascending. */
    val hunkTops: List<Int>,
    /** Where the rows end and the footer for the cut lines starts. */
    val footerTop: Int,
    val bottom: Int,
    /** Whether the footer can load lines, which may hold a nearer hunk. */
    val canLoadMore: Boolean,
)

/** The next hunk's top, if any, and the file whose cut lines must be loaded first as they may hold a nearer one. */
internal data class WallHunkStep(
    val top: Int?,
    val expand: String?,
)

/** The step from [current] to the next hunk of [files], or to the previous one when not [forward]. */
internal fun wallHunkStep(
    files: List<WallHunkFile>,
    current: Int,
    forward: Boolean,
): WallHunkStep {
    val candidate = wallNextTop(files.flatMap { it.hunkTops }, current, forward)
    val expand =
        if (forward) {
            files.firstOrNull { it.canLoadMore && it.bottom > current + 1 && (candidate == null || it.footerTop <= candidate) }
        } else {
            files.lastOrNull { it.canLoadMore && it.footerTop < current - 1 && (candidate == null || it.footerTop >= candidate) }
        }
    return WallHunkStep(candidate, expand?.path)
}

/**
 * The body scroll (at 100%) that centres row [row] of a compact card in the room its [cap] leaves under the header and the [pinned]
 * part of its [summary], for a card holding [contentHeight].
 */
internal fun wallRevealBodyScroll(
    row: Int,
    metrics: WallMetrics,
    cap: Int,
    contentHeight: Int,
    summary: Int,
    pinned: Int,
): Int {
    val bodyHeight = cap - metrics.headerHeight - 2 * metrics.padding - pinned
    val targetY = summary - pinned + row * metrics.lineHeight
    val desired = (targetY - bodyHeight / 2 + metrics.lineHeight / 2).coerceAtLeast(0)
    return wallBodyScroll(0, desired, contentHeight, cap)
}

/**
 * The view position that centres row [row] of a whole [card] (at 100%), under its [summary], in a viewport [viewportHeight] high
 * once the wall, which starts at [wallTop] in the view, is at [zoom]; never above the card's top less [gap].
 */
internal fun wallRevealCardY(
    row: Int,
    metrics: WallMetrics,
    card: WallRect,
    summary: Int,
    zoom: Double,
    wallTop: Int,
    viewportHeight: Int,
    gap: Int,
): Int {
    val rowCenterY =
        wallTop + (
            card.y + metrics.headerHeight + metrics.padding + summary +
                row * metrics.lineHeight + metrics.lineHeight / 2.0
        ) * zoom
    val minY = (wallTop + card.y * zoom - gap).roundToInt().coerceAtLeast(0)
    return maxOf(minY, (rowCenterY - viewportHeight / 2.0).roundToInt())
}

/**
 * The view position that shows the skim column's row at [rowY] a third down the viewport, or lower when the [sticky] header and
 * summary need the room; never above [fileTop], where the file itself starts.
 */
internal fun wallRevealSkimY(
    rowY: Int,
    fileTop: Int,
    sticky: Int,
    viewportHeight: Int,
    gap: Int,
): Int = maxOf(fileTop, rowY - maxOf(sticky + gap, viewportHeight / 3))

/**
 * [cards] in the order their colours are worked out: the active one, those in [viewport], then the rest, each group from the
 * viewport's centre outwards. Without a viewport they keep their order.
 */
internal fun <T> wallHighlightOrder(
    cards: List<T>,
    viewport: WallRect?,
    isActive: (T) -> Boolean,
    bounds: (T) -> WallRect,
): List<T> {
    if (viewport == null || cards.size <= 1) return cards
    val cx = viewport.x + viewport.width / 2.0
    val cy = viewport.y + viewport.height / 2.0

    fun intersects(r: WallRect) =
        r.width > 0 &&
            r.height > 0 &&
            r.x.toLong() < viewport.x.toLong() + viewport.width &&
            r.x.toLong() + r.width > viewport.x.toLong() &&
            r.y.toLong() < viewport.y.toLong() + viewport.height &&
            r.y.toLong() + r.height > viewport.y.toLong()
    return cards.sortedWith(
        compareBy<T> { !isActive(it) }
            .thenBy { !intersects(bounds(it)) }
            .thenBy {
                val r = bounds(it)
                val dx = (r.x + r.width / 2.0) - cx
                val dy = (r.y + r.height / 2.0) - cy
                dx * dx + dy * dy
            },
    )
}
