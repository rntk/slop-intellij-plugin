package dev.insight.review.wall

import java.awt.Dimension
import java.awt.Point

/** The wall header's "only unviewed" switch: its text and tooltip for the current filter. */
internal fun wallUnviewedLink(onlyUnviewed: Boolean): Pair<String, String> =
    if (onlyUnviewed) {
        "Show viewed" to "Show viewed files on the wall again"
    } else {
        "Only unviewed" to "Show only unviewed files on the wall"
    }

/** The wall header's mark-all switch: its text and tooltip, which undo the marks when [allViewed] already. */
internal fun wallMarkAllViewedLink(allViewed: Boolean): Pair<String, String> =
    if (allViewed) {
        "Mark all unviewed" to "Mark all files on this wall as unviewed"
    } else {
        "Mark all viewed" to "Mark all files on this wall as viewed"
    }

/** Whether every one of [paths] is viewed; false when there are none. */
internal fun wallAllViewed(
    paths: List<String>,
    isViewed: (String) -> Boolean,
): Boolean = paths.isNotEmpty() && paths.all(isViewed)

/** The scroll position nearest ([x], [y]) that keeps a [viewWidth] × [viewHeight] view filled by a smaller viewport. */
internal fun wallClampScroll(
    x: Int,
    y: Int,
    viewWidth: Int,
    viewHeight: Int,
    viewportWidth: Int,
    viewportHeight: Int,
): Point =
    Point(
        x.coerceIn(0, (viewWidth - viewportWidth).coerceAtLeast(0)),
        y.coerceIn(0, (viewHeight - viewportHeight).coerceAtLeast(0)),
    )

/**
 * The size a card turned compact fits: the page's [available] room, else the viewport's height, and the wider of the two
 * widths. Null before either has a height.
 */
internal fun wallCompactViewportSize(
    available: Dimension?,
    viewport: Dimension?,
): Dimension? {
    val height = (available?.height ?: viewport?.height)?.takeIf { it > 0 } ?: return null
    return Dimension(maxOf(available?.width ?: 0, viewport?.width ?: 0), height)
}
