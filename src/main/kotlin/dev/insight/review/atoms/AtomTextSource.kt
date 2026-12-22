package dev.insight.review.atoms

import dev.insight.codereview.CodeFile
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource

/**
 * Reads evidence rows from the captured text a file already keeps, so atoms need no copy of it. A [CodeFile] may read its
 * text from disk, and throws when that text is no longer available.
 */
internal class AtomTextSource private constructor(
    private val read: (IntRange) -> String,
) {
    /** The 1-based inclusive [rows], one per line, exactly as [evidenceLines] splits them. */
    fun text(rows: IntRange): String = read(rows)

    companion object {
        /** Null when rows cannot be sliced from [file] as [evidenceLines] numbers them; atoms then keep their text. */
        fun of(file: ReviewSource): AtomTextSource? =
            when (file) {
                is CodeFile -> of(file, file.text)
                is PatchSource -> of(file, file.patch)
                else -> null
            }

        /** Uses [text] already read from [file], avoiding a second read of a deferred or spilled [CodeFile]. */
        fun of(
            file: ReviewSource,
            text: String,
        ): AtomTextSource? =
            when (file) {
                is CodeFile -> if ('\r' in text) null else AtomTextSource(file::lines)
                is PatchSource -> if ('\r' in text) null else patch(text)
                else -> null
            }

        /** Keeps only [patch] itself, which the review holds anyway, not the file with both its sides. */
        private fun patch(patch: String): AtomTextSource {
            val end = if (patch.endsWith('\n')) patch.length - 1 else patch.length
            val starts = IntArray(patch.substring(0, end).count { it == '\n' } + 1)
            var row = 1
            for (index in 0 until end) if (patch[index] == '\n') starts[row++] = index + 1
            return AtomTextSource { rows ->
                patch.substring(starts[rows.first - 1], if (rows.last < starts.size) starts[rows.last] - 1 else end)
            }
        }
    }
}
