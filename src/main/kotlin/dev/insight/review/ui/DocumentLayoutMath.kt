package dev.insight.review.ui

/** [text] broken at spaces into lines no wider than [width]; a word longer than that keeps its own line. */
internal fun wrapWords(
    text: String,
    width: Int,
    measure: (String) -> Int,
): List<String> {
    val lines = mutableListOf<String>()
    var line = ""
    for (word in text.split(' ').filter { it.isNotEmpty() }) {
        val candidate = if (line.isEmpty()) word else "$line $word"
        if (line.isNotEmpty() && measure(candidate) > width) {
            lines += line
            line = word
        } else {
            line = candidate
        }
    }
    if (line.isNotEmpty() || lines.isEmpty()) lines += line
    return lines
}

/**
 * Screen y of a note of [noteHeight] whose files span [top] to [bottom] on screen: it sticks to the top of the
 * view while its files continue, then leaves with them.
 */
internal fun stickyNoteY(
    top: Double,
    bottom: Double,
    noteHeight: Int,
): Double = maxOf(top, minOf(0.0, bottom - noteHeight))

/** "1 file" or "3 files": what a rail card or its summary spans. */
internal fun pluralCount(
    count: Int,
    singular: String,
    plural: String = singular + "s",
): String = if (count == 1) "1 $singular" else "$count $plural"
