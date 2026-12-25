package dev.insight.model

/**
 * Limits for splitting a large source file into parts. A file of at most [singleChars] characters is read whole. Parts hold
 * [minChars]..[maxChars] characters and at most [maxLines] lines; a part of [minLines] lines also counts as big enough, so
 * files of many short lines still split into whole parts. A file with a line over [minifiedLineChars] characters, or an
 * average line over [minifiedAverageChars] (once it is at least [minifiedLineChars] long), is treated as minified.
 */
data class ChunkOptions(
    val singleChars: Int = 12_000,
    val maxChars: Int = 10_000,
    val minChars: Int = 4_000,
    val maxLines: Int = 400,
    val minLines: Int = 160,
    val minifiedLineChars: Int = 5_000,
    val minifiedAverageChars: Int = 300,
) {
    init {
        require(minChars in 1..maxChars) { "minChars must be between 1 and maxChars" }
        require(minLines in 1..maxLines) { "minLines must be between 1 and maxLines" }
    }
}
