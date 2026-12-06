package dev.insight.review.errors

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement

/** Maps character offsets in [text] to 1-based line numbers via binary search. */
class LineMapper(
    text: CharSequence,
) {
    private val starts: IntArray
    private val length = text.length

    init {
        val list = ArrayList<Int>(64)
        list.add(0)
        for (i in 0 until text.length) {
            if (text[i] == '\n') list.add(i + 1)
        }
        starts = list.toIntArray()
    }

    /** Returns the 1-based line number containing [offset]. */
    fun line(offset: Int): Int {
        val clamped = offset.coerceIn(0, length)
        val found = starts.binarySearch(clamped)
        return (if (found >= 0) found else -found - 2).coerceAtLeast(0) + 1
    }

    /** Returns the 1-based inclusive `(startLine, endLine)` pair covering [textRange]. */
    fun rangeLines(textRange: TextRange): Pair<Int, Int> {
        val start = line(textRange.startOffset)
        val endOffset = (textRange.endOffset - 1).coerceAtLeast(textRange.startOffset)
        val end = line(endOffset).coerceAtLeast(start)
        return start to end
    }
}

private const val MAX_SUMMARY_CHARS = 90
private val WHITESPACE = Regex("\\s+")

/** Builds an [ErrorHandlingRange] for [element] (or [textRange]) using [lines] and a concise single-line summary. */
fun errorRange(
    element: PsiElement,
    lines: LineMapper,
    kind: ErrorHandlingKind,
    label: String,
    textRange: TextRange = element.textRange,
): ErrorHandlingRange {
    val (startLine, endLine) = lines.rangeLines(textRange)
    val elementStart = element.textRange.startOffset
    val text = element.text
    val shown =
        if (textRange == element.textRange) {
            text
        } else {
            text.substring(
                (textRange.startOffset - elementStart).coerceIn(0, text.length),
                (textRange.endOffset - elementStart).coerceIn(0, text.length),
            )
        }
    val firstLine =
        shown
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
            .replace(WHITESPACE, " ")
    val summary =
        if (firstLine.length <= MAX_SUMMARY_CHARS) {
            firstLine
        } else {
            firstLine.take(MAX_SUMMARY_CHARS - 1).trimEnd() + "…"
        }
    return ErrorHandlingRange(
        startLine = startLine,
        endLine = endLine,
        kind = kind,
        label = label,
        summary = summary,
    )
}

/** Sorts ranges deterministically by `(startLine, endLine, kind)` and removes identical `(startLine, endLine, kind)` duplicates. */
fun deduplicateAndSort(ranges: List<ErrorHandlingRange>): List<ErrorHandlingRange> {
    if (ranges.isEmpty()) return emptyList()
    val seen = LinkedHashSet<Triple<Int, Int, ErrorHandlingKind>>()
    return ranges
        .sortedWith(compareBy<ErrorHandlingRange>({ it.startLine }, { it.endLine }, { it.kind.ordinal }))
        .filter { seen.add(Triple(it.startLine, it.endLine, it.kind)) }
}
