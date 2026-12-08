package dev.insight.review.ui

import dev.insight.review.SummarySource
import dev.insight.review.atoms.AtomDocument
import dev.insight.review.atoms.AtomKind
import dev.insight.review.atoms.AtomUnit

/*
 * What the Atoms view shows of a summary sentence's evidence, as plain row math so it is testable without Swing: which rows
 * a sentence stands for, and the windows of rows around them that its source card shows.
 */

/** Rows of context shown above and below cited rows. */
internal const val ATOM_SNIPPET_CONTEXT = 2

/** What one summary sentence of an atom unit stands for: its cited rows, or the whole unit's rows when it cites none. */
internal data class AtomSentenceRows(
    val path: String,
    val kind: AtomKind,
    /** 1-based inclusive rows, sorted and merged: patch rows for hunks, file lines otherwise. */
    val rows: List<IntRange>,
    /** Whether [rows] are the whole unit because the sentence cites no rows of its own (or there is no summary yet). */
    val wholeUnit: Boolean,
    /** Rows context may reach: a hunk's own rows, so a snippet never runs into the next hunk; any line of a source file. */
    val bounds: IntRange = 1..Int.MAX_VALUE,
)

/** The evidence rows of [unit]'s atoms, without the gaps between them. */
internal fun unitRows(unit: AtomUnit): List<IntRange> = mergeRows(unit.atoms.map { it.rows })

/**
 * The rows sentence [segment] of [unit]'s summary in [document] cites, kept inside the unit's evidence. A connector sentence
 * without row citations, a null [segment] (the unit itself, or its missing summary) and citations outside the unit fall
 * back to the whole unit.
 */
internal fun atomSentenceRows(
    document: AtomDocument,
    unit: AtomUnit,
    segment: Int?,
): AtomSentenceRows {
    val cited =
        segment
            ?.let {
                document.summaries
                    .summary(unit.id)
                    ?.segments
                    ?.getOrNull(it)
            }?.sources
            ?.filterIsInstance<SummarySource.Rows>()
            ?.flatMap { unit.clip(minOf(it.first, it.last), maxOf(it.first, it.last)) }
            ?.map { it.first..it.last }
            .orEmpty()
    return if (cited.isEmpty()) {
        AtomSentenceRows(unit.path, unit.kind, unitRows(unit), wholeUnit = true, contextBounds(unit))
    } else {
        AtomSentenceRows(unit.path, unit.kind, mergeRows(cited), wholeUnit = false, contextBounds(unit))
    }
}

/** [rows] sorted, with overlapping or touching ranges merged and empty ones dropped. */
internal fun mergeRows(rows: List<IntRange>): List<IntRange> {
    val result = mutableListOf<IntRange>()
    for (range in rows.filterNot { it.isEmpty() }.sortedBy { it.first }) {
        val last = result.lastOrNull()
        if (last != null && range.first <= last.last + 1) {
            result[result.lastIndex] = last.first..maxOf(last.last, range.last)
        } else {
            result += range
        }
    }
    return result
}

/**
 * The windows a snippet shows for [rows]: each padded by [context] rows, clamped to 1..[total] and [bounds], and merged when they
 * overlap or touch, so a reader never sees the same row twice. Empty when there are no rows or nothing to show.
 */
internal fun snippetWindows(
    rows: List<IntRange>,
    context: Int,
    total: Int,
    bounds: IntRange = 1..Int.MAX_VALUE,
): List<IntRange> {
    if (total <= 0) return emptyList()
    val low = maxOf(1, bounds.first)
    val high = minOf(total, bounds.last)
    val padded =
        rows.filterNot { it.isEmpty() }.mapNotNull { range ->
            val first = maxOf(range.first - context, low)
            val last = minOf(range.last + context, high)
            if (first > last) null else first..last
        }
    return mergeRows(padded)
}

/** Every row in [rows], for highlighting. */
internal fun rowSet(rows: List<IntRange>): Set<Int> = rows.flatMapTo(hashSetOf()) { it }

/** Digits of the largest line number of a file of [lines] lines, so slices of it share one gutter width. */
internal fun lineDigits(lines: Int): Int = maxOf(lines, 1).toString().length

/** Lines of [text] as split on line breaks, a final break ending the last line rather than starting another. */
internal fun textLines(text: String): List<String> =
    text
        .replace("\r\n", "\n")
        .split('\n')
        .let { if (it.size > 1 && it.last().isEmpty()) it.dropLast(1) else it }

/** "Lines 3–7, 12" or "Rows 3–7" for [rows], for a source card's heading. */
internal fun rowsLabel(
    rows: List<IntRange>,
    kind: AtomKind,
): String {
    val noun = if (kind == AtomKind.HUNK) "Diff rows" else "Lines"
    return "$noun " + rows.joinToString(", ") { if (it.first == it.last) "${it.first}" else "${it.first}–${it.last}" }
}

/** A unit's heading in the wall: its label, and for source units where it is. */
internal fun unitTitle(unit: AtomUnit): String =
    when (unit.kind) {
        AtomKind.HUNK -> unit.label
        AtomKind.FILE, AtomKind.REST -> "Lines ${unit.rows.first}–${unit.rows.last}"
        AtomKind.DECLARATION -> "${unit.label} · lines ${unit.rows.first}–${unit.rows.last}"
    }

/** The rows a snippet of [unit] may show as context; see [AtomSentenceRows.bounds]. */
internal fun contextBounds(unit: AtomUnit): IntRange = if (unit.kind == AtomKind.HUNK) unit.rows else 1..Int.MAX_VALUE

/** Pre-indexed line offsets for a source file, built once per snapshot so hover slices don't split the whole file. */
internal class TextLineIndex(
    private val text: String,
) {
    private val lineStarts: IntArray

    val lineCount: Int get() = lineStarts.size

    init {
        if (text.isEmpty()) {
            lineStarts = IntArray(0)
        } else {
            var cap = 64
            var starts = IntArray(cap)
            var count = 0
            var pos = 0
            while (pos < text.length) {
                if (count == cap) {
                    cap *= 2
                    starts = starts.copyOf(cap)
                }
                starts[count++] = pos
                val nl = text.indexOf('\n', pos)
                if (nl < 0) break
                pos = nl + 1
            }
            lineStarts = starts.copyOf(count)
        }
    }

    /** 0-based line without its trailing line break (`\n` or `\r\n`). */
    fun line(index: Int): String {
        val start = lineStarts[index]
        var end =
            if (index + 1 < lineStarts.size) {
                lineStarts[index + 1] - 1
            } else if (text.endsWith('\n')) {
                text.length - 1
            } else {
                text.length
            }
        if (end > start && text[end - 1] == '\r') end--
        return text.substring(start, end)
    }

    /** 1-based inclusive [window] of lines joined with `\n`, clamped to `1..lineCount`. */
    fun slice(window: IntRange): String {
        val from = (window.first - 1).coerceIn(0, lineCount)
        val to = window.last.coerceIn(from, lineCount)
        if (from >= to) return ""
        return buildString {
            for (index in from until to) {
                if (index > from) append('\n')
                append(line(index))
            }
        }
    }
}

internal enum class PatchLineKind { CONTEXT, ADDED, REMOVED, HUNK, NOTE }

/**
 * Pre-indexed row offsets, kinds, old/new line numbers and nearest hunk header for a unified patch, built once per
 * snapshot so sentence hover parses only the cited window.
 */
internal class PatchLineIndex(
    val patch: String,
) {
    private val lineStarts: IntArray
    private val hunkRows: IntArray
    private val oldNumbers: IntArray
    private val newNumbers: IntArray
    private val kinds: ByteArray

    val lineCount: Int get() = lineStarts.size

    init {
        var cap = 64
        var starts = IntArray(cap)
        var hunks = IntArray(cap)
        var olds = IntArray(cap)
        var news = IntArray(cap)
        var kindBytes = ByteArray(cap)
        var count = 0

        var start = 0
        var old = 0
        var new = 0
        var inHunk = false
        var lastHunkRow = -1

        while (start < patch.length) {
            if (count == cap) {
                cap *= 2
                starts = starts.copyOf(cap)
                hunks = hunks.copyOf(cap)
                olds = olds.copyOf(cap)
                news = news.copyOf(cap)
                kindBytes = kindBytes.copyOf(cap)
            }
            val end = patch.indexOf('\n', start).let { if (it < 0) patch.length else it }
            starts[count] = start
            val hunk =
                if (patch.startsWith("@@ -", start)) {
                    HUNK.find(patch.substring(start, end))
                } else {
                    null
                }
            if (hunk != null) {
                old = hunk.groupValues[1].toInt()
                new = hunk.groupValues[2].toInt()
                inHunk = true
                lastHunkRow = count
                kindBytes[count] = PatchLineKind.HUNK.ordinal.toByte()
                olds[count] = -1
                news[count] = -1
            } else {
                val first = if (start < end) patch[start] else '\u0000'
                when {
                    !inHunk || first == '[' || first == '\\' -> {
                        kindBytes[count] = PatchLineKind.NOTE.ordinal.toByte()
                        olds[count] = -1
                        news[count] = -1
                    }
                    first == '+' -> {
                        kindBytes[count] = PatchLineKind.ADDED.ordinal.toByte()
                        olds[count] = -1
                        news[count] = new++
                    }
                    first == '-' -> {
                        kindBytes[count] = PatchLineKind.REMOVED.ordinal.toByte()
                        olds[count] = old++
                        news[count] = -1
                    }
                    else -> {
                        kindBytes[count] = PatchLineKind.CONTEXT.ordinal.toByte()
                        olds[count] = old++
                        news[count] = new++
                    }
                }
            }
            hunks[count] = lastHunkRow
            count++
            start = end + 1
        }
        lineStarts = starts.copyOf(count)
        hunkRows = hunks.copyOf(count)
        oldNumbers = olds.copyOf(count)
        newNumbers = news.copyOf(count)
        kinds = kindBytes.copyOf(count)
    }

    fun rawLine(index: Int): String {
        val start = lineStarts[index]
        val end =
            if (index + 1 < lineStarts.size) {
                lineStarts[index + 1] - 1
            } else if (patch.endsWith('\n')) {
                patch.length - 1
            } else {
                patch.length
            }
        return patch.substring(start, end)
    }

    fun kind(index: Int): PatchLineKind = PatchLineKind.entries[kinds[index].toInt()]

    fun oldLine(index: Int): Int? = oldNumbers[index].takeIf { it >= 0 }

    fun newLine(index: Int): Int? = newNumbers[index].takeIf { it >= 0 }

    fun hunkRowAt(index: Int): Int = if (index in hunkRows.indices) hunkRows[index] else -1

    companion object {
        private val HUNK = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@""")
    }
}
