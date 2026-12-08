package dev.insight.review.ui

import kotlin.math.max
import kotlin.math.min

/** Where an Atoms source card sits horizontally on screen. */
internal data class AtomCardSpan(
    val x: Int,
    val width: Int,
)

/**
 * The horizontal span of an Atoms source card whose margin column spans [columnWidth] pixels from [columnLeft] in a
 * view [viewWidth] pixels wide.
 *
 * The card keeps its right edge at the column's, beside the document, and is at least the column's width. On its own
 * it grows left towards [wanted] only into free space, keeping [margin] from the view's edge, so it never covers the
 * document. A width the reader [chosen] by dragging its edge is honored even when it reaches over the document; it
 * stays between [minWidth] and the view's width.
 */
internal fun atomCardSpan(
    columnLeft: Int,
    columnWidth: Int,
    viewWidth: Int,
    wanted: Int,
    chosen: Int?,
    margin: Int,
    minWidth: Int,
): AtomCardSpan {
    val columnRight = columnLeft + columnWidth
    val most = max(1, viewWidth - 2 * margin)
    if (chosen == null) {
        val free = columnRight - margin
        val width = max(columnWidth, min(wanted, free))
        return AtomCardSpan(columnRight - width, width)
    }
    val width = chosen.coerceAtMost(most).coerceAtLeast(min(minWidth, most))
    val x = max(columnRight - width, min(columnLeft, margin)).coerceAtMost(viewWidth - margin - width)
    return AtomCardSpan(x, width)
}

/** The tallest an Atoms source card gets in a view [viewHeight] pixels tall: all of it but [margin] at either end. */
internal fun atomCardMaxHeight(
    viewHeight: Int,
    margin: Int,
    minHeight: Int,
): Int = max(minHeight, viewHeight - 2 * margin)

