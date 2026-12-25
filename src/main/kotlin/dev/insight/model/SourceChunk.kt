package dev.insight.model

/** One part of a large file: contiguous 1-based [lines] and a [hash] of their text. */
data class SourceChunk(
    val index: Int,
    val lines: IntRange,
    val hash: String,
)
