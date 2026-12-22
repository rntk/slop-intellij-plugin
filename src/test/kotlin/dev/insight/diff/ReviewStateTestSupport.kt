package dev.insight.diff

import dev.insight.review.ReviewNote
import dev.insight.review.ReviewState

/** Adds one note without a symbol, as a batch of one. */
internal fun ReviewState<*>.addNote(
    expected: Int,
    paths: List<String>,
    text: String,
): ReviewNote = addNotes(expected, listOf(ReviewNote(paths, text))).single()
