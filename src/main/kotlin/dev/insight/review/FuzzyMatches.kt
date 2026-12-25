package dev.insight.review

import dev.insight.core.WHITESPACE_RUN

/**
 * A quick, naive fuzzy match: every word of [query] must be in [text], as a substring, as the letters of one of its words
 * in order (`chsum` for `ChangeSummary`), or, from four letters on, with one letter wrong, missing or extra.
 */
internal fun fuzzyMatches(
    query: String,
    text: String,
): Boolean {
    val haystack = text.lowercase()
    val words by lazy { SummaryWord.split(haystack).map { it.text } }
    return query.lowercase().split(WHITESPACE_RUN).filter { it.isNotEmpty() }.all { token ->
        token in haystack || words.any { word -> abbreviates(token, word) || token.length >= 4 && nearlyStarts(token, word) }
    }
}

/** [token]'s letters appear in order in [word], starting with its first letter. */
private fun abbreviates(
    token: String,
    word: String,
): Boolean {
    if (token.length < 2 || word.isEmpty() || token[0] != word[0]) return false
    var at = 0
    for (char in word) if (char == token[at] && ++at == token.length) return true
    return false
}

/** [word] starts with [token] but for one letter changed, dropped or added. */
private fun nearlyStarts(
    token: String,
    word: String,
): Boolean =
    (token.length - 1..token.length + 1).any { length -> length <= word.length && editDistance(token, word.substring(0, length)) <= 1 }

private fun editDistance(
    a: String,
    b: String,
): Int {
    var previous = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        val current = IntArray(b.length + 1).also { it[0] = i }
        for (j in 1..b.length) current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        previous = current
    }
    return previous[b.length]
}
