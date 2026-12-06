package dev.insight.review.errors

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
    private val words = query.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() && it != "-" }
    private val include = words.filterNot { it.startsWith("-") }.joinToString(" ")
    private val exclude = words.filter { it.startsWith("-") }.map { it.drop(1).lowercase() }

    val isEmpty: Boolean get() = words.isEmpty() || fields.isEmpty()

    val needsSource: Boolean get() = !isEmpty && ConstructSearchField.SOURCE in fields

    /** Whether [range] in [file] matches; [sourceLines] gives the 0-based lines of the file side the range lives on. */
    fun matches(
        file: FileErrorHandling,
        range: ErrorHandlingRange,
        sourceLines: List<String>? = null,
    ): Boolean {
        if (isEmpty) return true
        val text =
            buildString {
                for (field in fields) {
                    when (field) {
                        ConstructSearchField.CONSTRUCT -> append(range.kind.label).append(' ').append(range.label)
                        ConstructSearchField.CODE -> append(range.summary)
                        ConstructSearchField.SOURCE ->
                            sourceLines?.let { lines ->
                                val from = (range.startLine - 1).coerceIn(0, lines.size)
                                val to = range.endLine.coerceIn(from, lines.size)
                                lines.subList(from, to).joinToString("\n", transform = String::trim).let(::append)
                            }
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

/** Splits [text] into lines the way [ConstructSearch.matches] expects, or null when there is no text. */
fun searchSourceLines(text: String?): List<String>? = text?.replace("\r\n", "\n")?.replace('\r', '\n')?.split('\n')
