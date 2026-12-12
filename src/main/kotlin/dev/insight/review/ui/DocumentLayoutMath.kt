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

/**
 * A rail card over the elements [sections] that needs at least [height] document pixels, from its first element's top
 * to its last one's bottom, including [trailing] extra pixels past the last element when the card extends beyond it.
 */
internal class CardNeed(
    val sections: IntRange,
    val height: Int,
    val trailing: Int = 0,
)

/**
 * Extra pixels for each section so that every card in [needs] spans at least its height. [heights] are the sections'
 * heights and [gap] the space between neighbours, which a card spans too. Inner cards are met first, and their growth
 * counts towards the cards around them; a card's shortfall is shared evenly by the sections it covers.
 */
internal fun sectionStretch(
    heights: List<Int>,
    gap: Int,
    needs: List<CardNeed>,
): List<Int> = spanStretch(heights, List(maxOf(0, heights.size - 1)) { gap }, needs)

/**
 * Extra pixels for each element in [heights] so that every card in [needs] spans at least its height, where `gaps[i]`
 * is the distance between element `i` and element `i + 1`. Inner cards are met first, and their growth counts towards
 * the cards around them; a card's shortfall is shared evenly by the elements it covers.
 */
internal fun spanStretch(
    heights: List<Int>,
    gaps: List<Int>,
    needs: List<CardNeed>,
): List<Int> {
    val extra = IntArray(heights.size)
    for (need in needs.sortedBy { it.sections.last - it.sections.first }) {
        val range = need.sections.first.coerceAtLeast(0)..need.sections.last.coerceAtMost(heights.lastIndex)
        if (range.isEmpty()) continue
        val between = (range.first until range.last).sumOf { gaps[it] }
        val span = range.sumOf { heights[it] + extra[it] } + between + need.trailing
        val missing = need.height - span
        if (missing <= 0) continue
        val count = range.last - range.first + 1
        for ((offset, index) in range.withIndex()) {
            // The remainder goes to the last sections, so the shares add up to exactly what is missing.
            extra[index] += missing / count + if (offset >= count - missing % count) 1 else 0
        }
    }
    return extra.toList()
}
