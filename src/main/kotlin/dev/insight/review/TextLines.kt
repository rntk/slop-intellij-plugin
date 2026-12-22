package dev.insight.review

/** The number of rows `text.lines()` would have, without splitting: a final line break starts another, empty row. */
internal fun splitLineCount(
    text: String,
    bareCr: Boolean = true,
): Int {
    var count = 1
    var at = lineBreak(text, 0, bareCr)
    while (at >= 0) {
        count++
        at = lineBreak(text, afterBreak(text, at), bareCr)
    }
    return count
}

/** Like [splitLineCount], but a final line break starts no row; an empty text is still one row. */
internal fun contentLineCount(
    text: String,
    bareCr: Boolean = true,
): Int {
    val endsInBreak = text.endsWith('\n') || (bareCr && text.endsWith('\r'))
    return splitLineCount(text, bareCr) - if (endsInBreak) 1 else 0
}

/**
 * Rows [first] to [last] (1-based, inclusive) of `text.lines()`, leaving out rows the text does not have. Only the returned
 * rows are copied, and the scan stops after [last]. A `\r` without `\n` ends a row only with [bareCr]; git does not count it.
 */
internal fun linesBetween(
    text: String,
    first: Int,
    last: Int,
    bareCr: Boolean = true,
): List<String> {
    val rows = ArrayList<String>()
    var start = 0
    var row = 1
    while (row <= last) {
        val at = lineBreak(text, start, bareCr)
        if (row >= first) rows += text.substring(start, if (at < 0) text.length else at)
        if (at < 0) break
        start = afterBreak(text, at)
        row++
    }
    return rows
}

/** The offset of the next `\n`, `\r\n` or, with [bareCr], `\r` at or after [from]; -1 without one. */
private fun lineBreak(
    text: String,
    from: Int,
    bareCr: Boolean,
): Int {
    for (index in from until text.length) {
        when (text[index]) {
            '\n' -> return index
            '\r' -> if (bareCr || (index + 1 < text.length && text[index + 1] == '\n')) return index
        }
    }
    return -1
}

private fun afterBreak(
    text: String,
    at: Int,
): Int = if (text[at] == '\r' && at + 1 < text.length && text[at + 1] == '\n') at + 2 else at + 1
