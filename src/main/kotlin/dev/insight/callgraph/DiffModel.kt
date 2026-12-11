package dev.insight.callgraph

import com.intellij.ui.JBColor
import java.awt.Color

/** A changed region reported by a line comparison: 0-based, end-exclusive lines on the old (1) and new (2) side. */
data class LineChange(
    val start1: Int,
    val end1: Int,
    val start2: Int,
    val end2: Int,
)

/** Lines as git counts them: a trailing newline does not start another line. */
fun lineCount(text: CharSequence): Int {
    if (text.isEmpty()) return 0
    val newlines = text.count { it == '\n' }
    return if (text.last() == '\n') newlines else newlines + 1
}

/** Amber stripe and legend colour for changed symbols. */
val CHANGED_COLOR: Color = JBColor(Color(0xE0A100), Color(0xD9A62E))

/**
 * The 1-based inclusive lines of the text range [startOffset] until [endOffset] in a document of [length] characters,
 * where [lineOf] gives the 0-based line of an offset. Offsets are clamped; an empty document is line 1.
 */
fun lineRangeOf(
    startOffset: Int,
    endOffset: Int,
    length: Int,
    lineOf: (Int) -> Int,
): IntRange {
    if (length == 0) return 1..1
    val start = startOffset.coerceIn(0, length)
    val end = (endOffset - 1).coerceIn(start, maxOf(length, start))
    return (lineOf(start) + 1)..(lineOf(minOf(end, length)) + 1)
}
