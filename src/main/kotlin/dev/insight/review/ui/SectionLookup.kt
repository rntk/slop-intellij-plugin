package dev.insight.review.ui

import java.awt.Rectangle

/**
 * The index of the item whose vertical extent, given by [bounds], holds document row [y], or -1; found by binary search.
 * The items must be laid top to bottom without overlap, as the file sections of a document view are.
 */
internal inline fun <T> List<T>.sectionIndexAt(
    y: Double,
    bounds: (T) -> Rectangle,
): Int {
    var low = 0
    var high = size - 1
    while (low <= high) {
        val mid = (low + high) ushr 1
        val area = bounds(this[mid])
        when {
            y < area.y -> high = mid - 1
            y >= area.y + area.height -> low = mid + 1
            else -> return mid
        }
    }
    return -1
}

/** The item whose vertical extent holds [y]; see [sectionIndexAt]. */
internal inline fun <T> List<T>.sectionAt(
    y: Double,
    bounds: (T) -> Rectangle,
): T? = getOrNull(sectionIndexAt(y, bounds))
