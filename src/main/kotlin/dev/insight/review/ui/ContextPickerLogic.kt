package dev.insight.review.ui

import dev.insight.agent.SourceSide
import dev.insight.review.errors.ErrorHandlingSide

/** The text of 1-based, inclusive [lines] in [text]; lines past the end are simply absent. */
internal fun lineExcerpt(
    text: String,
    lines: IntRange,
): String =
    text
        .lineSequence()
        .drop(lines.first - 1)
        .take(lines.last - lines.first + 1)
        .joinToString("\n")

/**
 * Which side of a file an error occurrence's picker scope reads: current source for anything but a patch, and for a patch
 * the before side when the occurrence is on it or the patch has no after side.
 */
internal fun errorOccurrenceSourceSide(
    isPatch: Boolean,
    occurrenceSide: ErrorHandlingSide,
    hasAfter: Boolean,
): SourceSide =
    when {
        !isPatch -> SourceSide.CURRENT
        occurrenceSide == ErrorHandlingSide.BEFORE || !hasAfter -> SourceSide.BEFORE
        else -> SourceSide.AFTER
    }
