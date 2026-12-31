package dev.insight.review.safety

import dev.insight.model.ChunkOptions
import dev.insight.model.PatchSource
import dev.insight.model.ReviewSource
import dev.insight.model.chunkSource
import dev.insight.model.evidenceText
import dev.insight.model.normalizeLineSeparators
import dev.insight.model.sourceLines
import dev.insight.review.LineSide
import dev.insight.review.patchLines

/** One row range of a file's evidence, small enough for a request. The units of a file cover every row exactly once. */
class SafetyUnit(
    val evidence: SafetyEvidence,
    val rows: IntRange,
) {
    val path: String get() = evidence.file.path
    val lines: List<String> get() = evidence.rows.subList(rows.first - 1, rows.last)
}

/**
 * The rows of [file] that LLM scans and yes/no checks read, and how they map to file lines: the source in a code review,
 * the unified patch in a diff review, so removed lines are checked too. Reads the text, so create it off the EDT.
 */
class SafetyEvidence private constructor(
    val file: ReviewSource,
    val text: String,
) {
    val rows: List<String> = sourceLines(text)
    val isPatch: Boolean = file is PatchSource

    /** The file line each patch row shows; headers show none. */
    private val patchRows: Map<Int, PatchRow> =
        if (!isPatch) {
            emptyMap()
        } else {
            patchLines(text, inPatch = true).zip(patchLines(text)).associate { (row, line) ->
                row.number to PatchRow(line.side, line.number, line.marker != ' ')
            }
        }

    /**
     * Why there is nothing to check in the rows, or null. For example the note that stands for the diff of a binary file:
     * sending it would look like full coverage.
     */
    val unusable: String? get() =
        if (isPatch && location(1..rows.size) == null) {
            "the diff shows no lines. ${rows.first { it.isNotBlank() }.take(200)}"
        } else {
            null
        }

    fun units(options: ChunkOptions = ChunkOptions()): List<SafetyUnit> {
        if (rows.isEmpty()) return emptyList()
        val ranges = chunkSource(text, options).map { it.lines }.ifEmpty { listOf(1..rows.size) }
        return ranges.map { SafetyUnit(this, it) }
    }

    /**
     * The file lines that [range] shows. Rows of a patch may show both sides: the after side wins unless only removed
     * lines are cited. Null when no row of the range shows a file line.
     */
    fun location(range: IntRange): SafetyLocation? {
        val valid = maxOf(range.first, 1)..minOf(range.last, rows.size)
        if (valid.isEmpty()) return null
        if (!isPatch) return SafetyLocation(file.path, valid)
        val cited = valid.mapNotNull(patchRows::get)
        val changed = cited.filter { it.changed }.ifEmpty { cited }
        val shown = changed.filter { it.side == LineSide.AFTER }.ifEmpty { changed }
        if (shown.isEmpty()) return null
        return SafetyLocation(file.path, shown.minOf { it.line }..shown.maxOf { it.line }, shown.first().side)
    }

    /** Whether [range] has a line the diff added or removed; null in a code review. */
    fun touchesChange(range: IntRange): Boolean? = if (isPatch) range.any { patchRows[it]?.changed == true } else null

    fun excerpt(range: IntRange): String = (maxOf(range.first, 1)..minOf(range.last, rows.size)).joinToString("\n") { rows[it - 1] }

    private class PatchRow(
        val side: LineSide,
        val line: Int,
        val changed: Boolean,
    )

    companion object {
        /** Null when [file] has no text to check. A changed or unreadable deferred source throws [IllegalStateException]. */
        fun of(file: ReviewSource): SafetyEvidence? {
            val text = file.evidenceText?.takeIf { it.isNotBlank() } ?: return null
            return SafetyEvidence(file, normalizeLineSeparators(text))
        }
    }
}
