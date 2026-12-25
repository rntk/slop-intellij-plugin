package dev.insight.review

/** A word of a summary: its position among the summary's words and its character range. */
data class SummaryWord(
    val index: Int,
    val start: Int,
    val end: Int,
    val text: String,
) {
    /** Filler words carry no meaning to search for, so they are neither traced nor highlighted on their own. */
    val meaningful: Boolean get() = text.lowercase() !in STOP_WORDS

    companion object {
        private val WORD = Regex("""[\p{L}\p{N}_]+(?:['’.\-/][\p{L}\p{N}_]+)*""")
        private val STOP_WORDS =
            setOf(
                "a",
                "an",
                "the",
                "and",
                "or",
                "but",
                "nor",
                "of",
                "to",
                "in",
                "on",
                "at",
                "by",
                "for",
                "with",
                "from",
                "into",
                "onto",
                "as",
                "is",
                "are",
                "was",
                "were",
                "be",
                "been",
                "it",
                "its",
                "this",
                "that",
                "these",
                "those",
                "so",
                "than",
                "then",
                "via",
                "per",
                "also",
                "both",
                "each",
                "all",
                "any",
                "which",
                "who",
                "what",
                "when",
                "where",
                "while",
            )

        /** Identifiers such as `ChangeSummaryModel.kt` or `read_diff_files` stay one word; punctuation is not a word. */
        fun split(text: String): List<SummaryWord> =
            WORD
                .findAll(text)
                .mapIndexed {
                    index,
                    match,
                    ->
                    SummaryWord(index, match.range.first, match.range.last + 1, match.value)
                }.toList()
    }
}
