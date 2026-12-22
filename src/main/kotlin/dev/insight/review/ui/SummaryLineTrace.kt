package dev.insight.review.ui

import dev.insight.review.PatchSource
import dev.insight.review.SummaryNode
import dev.insight.review.SummarySource
import dev.insight.review.contentLineCount
import dev.insight.review.linesBetween

/** The side of a diff a line opens on; a source file has only [AFTER]. */
enum class LineSide { BEFORE, AFTER }

/**
 * A line of a file's evidence: a source line, or a line of a diff with the side and 1-based [number] it opens at. [marker] is
 * `+`, `-` or a space for a [diff] line; [hunk] separates lines that are not adjacent in the file.
 */
data class EvidenceLine(
    val side: LineSide,
    val number: Int,
    val text: String,
    val marker: Char = ' ',
    val hunk: Int = 0,
    val diff: Boolean = false,
) {
    /** Lines worth pointing at: changed lines of a diff, non-blank lines of a source. */
    val candidate: Boolean get() = if (diff) marker != ' ' else text.isNotBlank()
}

/** A block of consecutive lines a summary cites. */
data class LineMatch(
    val lines: List<EvidenceLine>,
)

/**
 * What a segment of a file's summary cites in the file: [blocks] holds the lines of each citation, [lines] all of them.
 */
data class LineTrace(
    val identity: String,
    val path: String,
    val query: String,
    val blocks: List<LineMatch>,
    val lines: List<EvidenceLine>,
) {
    val related: List<LineMatch> get() = blocks
    val best: LineMatch? get() = related.firstOrNull()
    val before: List<Int> get() = lines.filter { it.side == LineSide.BEFORE }.map { it.number }
    val after: List<Int> get() = lines.filter { it.side == LineSide.AFTER }.map { it.number }

    /** "Foo.kt:12–14" or "Foo.kt:12–14, removed 9–10", for the status line. */
    val label: String get() {
        val name = path.substringAfterLast('/')
        val parts =
            listOfNotNull(
                after.takeIf { it.isNotEmpty() }?.let { span(it) },
                before.takeIf { it.isNotEmpty() }?.let { "removed ${span(it)}" },
            )
        return if (parts.isEmpty()) name else "$name:${parts.joinToString(", ")}"
    }

    private fun span(lines: List<Int>) = if (lines.min() == lines.max()) "${lines.min()}" else "${lines.min()}–${lines.max()}"
}

private val HUNK = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@""")

/** The lines of every hunk of [patch]; headers and "\ No newline" notes are not lines of the file. */
internal fun patchLines(
    patch: String,
    inPatch: Boolean = false,
): List<EvidenceLine> = indexedPatchLines(patch, inPatch).map { it.second }

/** Each patch row and the evidence line it opens at. */
private fun indexedPatchLines(
    patch: String,
    inPatch: Boolean,
): List<Pair<Int, EvidenceLine>> {
    val lines = mutableListOf<Pair<Int, EvidenceLine>>()
    var old = 0
    var new = 0
    var hunk = -1
    for ((index, line) in patch.replace("\r\n", "\n").split('\n').withIndex()) {
        val header = HUNK.find(line)
        if (header != null) {
            old = header.groupValues[1].toInt()
            new = header.groupValues[2].toInt()
            hunk++
            continue
        }
        if (hunk < 0 || line.startsWith("\\")) continue
        val marker = line.firstOrNull()?.takeIf { it == '+' || it == '-' } ?: ' '
        val text = if (line.isEmpty()) "" else line.substring(1)
        val (side, number) =
            when (marker) {
                '+' -> LineSide.AFTER to new++
                '-' -> LineSide.BEFORE to old++
                else -> LineSide.AFTER to new++.also { old++ }
            }
        val evidence =
            if (inPatch) {
                EvidenceLine(LineSide.AFTER, index + 1, text, marker, hunk, diff = true)
            } else {
                EvidenceLine(side, number, text, marker, hunk, diff = true)
            }
        lines += (index + 1) to evidence
    }
    // A trailing newline leaves an empty context line that is not in the file.
    if (lines.lastOrNull()?.second?.let { it.marker == ' ' && it.text.isEmpty() } == true) lines.removeLast()
    return lines
}

/**
 * Resolve each citation against the same evidence. Source rows are file line numbers. Diff rows are patch line numbers
 * even when the evidence opens on one side of the diff.
 */
internal fun citedLineBlocks(
    node: SummaryNode,
    rows: List<SummarySource.Rows>,
): List<LineMatch> {
    if (rows.isEmpty()) return emptyList()
    val file = node.file ?: return emptyList()
    file.text?.let { text ->
        val total = contentLineCount(text)
        val available = node.lines ?: 1..total
        val cited =
            rows
                .map { maxOf(it.first, available.first, 1)..minOf(it.last, available.last, total) }
                .filterNot { it.isEmpty() }
        if (cited.isEmpty()) return emptyList()
        // One scan covers every citation; only the rows between the first and the last cited one are copied.
        val offset = cited.minOf { it.first }
        val lines = linesBetween(text, offset, cited.maxOf { it.last })
        return cited.map { range -> LineMatch(range.map { EvidenceLine(LineSide.AFTER, it, lines[it - offset]) }) }
    }
    val diff = file as? PatchSource ?: return emptyList()
    val lines = indexedPatchLines(diff.patch, inPatch = diff.before == null || diff.after == null)
    return rows.mapNotNull { row ->
        val match = lines.binarySearchBy(row.first) { it.first }
        val start = if (match >= 0) match else -match - 1
        val evidence =
            lines
                .subList(start, lines.size)
                .asSequence()
                .takeWhile { it.first <= row.last }
                .map { it.second }
                .toList()
        evidence.takeIf { it.isNotEmpty() }?.let(::LineMatch)
    }
}
