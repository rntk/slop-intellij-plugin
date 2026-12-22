package dev.insight.review.constructs

import dev.insight.core.WHITESPACE_RUN
import dev.insight.review.ui.fuzzyMatches

/** Parts of an occurrence that the Constructs search box can look in. */
enum class ConstructSearchField(
    val label: String,
    val description: String,
) {
    CONSTRUCT("Construct", "Kind and label, e.g. Try / Catch, catch, throws"),
    CODE("Code line", "The first code line shown in the list"),
    SOURCE("Source", "All source lines the occurrence spans"),
    PATH("Path", "File path"),
    ;

    companion object {
        /** Searched by default: what the list shows. [SOURCE] is opt-in because it matches far more. */
        val DEFAULT: Set<ConstructSearchField> = setOf(CONSTRUCT, CODE, PATH)
    }
}

/**
 * Fuzzy text filter over construct occurrences: every word of [query] must match the text of at least one of the
 * selected [fields] (see [fuzzyMatches]). A word starting with `-` excludes occurrences whose text contains it.
 */
data class ConstructSearch(
    val query: String,
    val fields: Set<ConstructSearchField> = ConstructSearchField.DEFAULT,
) {
    private val words = query.trim().split(WHITESPACE_RUN).filter { it.isNotEmpty() && it != "-" }
    private val include = words.filterNot { it.startsWith("-") }.joinToString(" ")
    private val exclude = words.filter { it.startsWith("-") }.map { it.drop(1).lowercase() }

    val isEmpty: Boolean get() = words.isEmpty() || fields.isEmpty()

    val needsSource: Boolean get() = !isEmpty && ConstructSearchField.SOURCE in fields

    /** Whether [range] in [file] matches; [source] is the text of the file side the range lives on. */
    fun matches(
        file: FileConstructs,
        range: ConstructRange,
        source: SearchSource? = null,
    ): Boolean {
        if (isEmpty) return true
        val text =
            buildString {
                for (field in fields) {
                    when (field) {
                        ConstructSearchField.CONSTRUCT -> append(range.kind.label).append(' ').append(range.label)
                        ConstructSearchField.CODE -> append(range.summary)
                        ConstructSearchField.SOURCE ->
                            source?.appendTrimmedLines(this, range.startLine - 1, range.endLine)
                        ConstructSearchField.PATH -> append(file.path)
                    }
                    append('\n')
                }
            }
        if (exclude.isNotEmpty()) {
            val lower = text.lowercase()
            if (exclude.any { it in lower }) return false
        }
        return include.isEmpty() || fuzzyMatches(include, text)
    }

    companion object {
        val NONE = ConstructSearch("")
    }
}

/**
 * A file side's text for [ConstructSearch.matches]. Lines are located through a line-start index and sliced from the
 * original text, so a search doesn't normalize and split the whole file. Lines end at `\r\n`, `\r` or `\n`.
 */
class SearchSource(
    private val text: String,
) {
    private val lineStarts: IntArray by lazy(LazyThreadSafetyMode.NONE) { lineStartOffsets(text) }

    val lineCount: Int get() = lineStarts.size

    /** Appends 0-based lines [from] until [to], each trimmed, joined by `\n`; out-of-range bounds are clamped. */
    fun appendTrimmedLines(
        out: StringBuilder,
        from: Int,
        to: Int,
    ) {
        val first = from.coerceIn(0, lineCount)
        val last = to.coerceIn(first, lineCount)
        for (line in first until last) {
            if (line > first) out.append('\n')
            var start = lineStarts[line]
            var end = lineEnd(line)
            while (start < end && text[start].isWhitespace()) start++
            while (end > start && text[end - 1].isWhitespace()) end--
            out.append(text, start, end)
        }
    }

    private fun lineEnd(line: Int): Int {
        if (line + 1 >= lineStarts.size) return text.length
        val next = lineStarts[line + 1]
        // Step back over the separator: `\r\n` is two characters, `\r` or `\n` one.
        return if (next >= 2 && text[next - 1] == '\n' && text[next - 2] == '\r') next - 2 else next - 1
    }
}

/** Start offsets of every line of [text]; an empty text still has one line. */
private fun lineStartOffsets(text: String): IntArray {
    var starts = IntArray(16)
    var count = 0
    starts[count++] = 0
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '\r' || c == '\n') {
            if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
            if (count == starts.size) starts = starts.copyOf(count * 2)
            starts[count++] = i + 1
        }
        i++
    }
    return starts.copyOf(count)
}
