package dev.insight.review.ui

import kotlin.math.roundToInt

/** A score as a whole percentage, "50%". */
internal fun heatPercent(value: Double) = "${(value * 100).roundToInt()}%"

/** A file header's facts: its block count and, once blocks are scored, the best score, the hits and the unscored blocks. */
internal fun heatFileFacts(
    blockCount: Int,
    scores: List<Double>,
    threshold: Double,
): String {
    val blocks = pluralCount(blockCount, "block")
    if (scores.isEmpty()) return blocks
    val hits = scores.count { it >= threshold }
    return "$blocks · best ${heatPercent(scores.max())} · $hits ≥ ${heatPercent(threshold)}" +
        if (scores.size < blockCount) " · ${blockCount - scores.size} not scored" else ""
}

/** A block's tooltip: its name, lines and its score, failure or lack of one. */
internal fun heatBlockDescription(
    name: String,
    lines: IntRange,
    score: Double?,
    failure: String?,
): String {
    val outcome = score?.let(::heatPercent) ?: failure?.let { "failed: $it" } ?: "not scored"
    return "$name · lines ${lines.first}-${lines.last} · $outcome"
}

/**
 * Every how-manyth of the [tickCount] ruler ticks gets a label: the densest of all, every other or every fourth, that
 * leaves each label [labelWidth] of the [span] between the first and last tick. Null when not even two labels fit.
 */
internal fun heatLabelStride(
    tickCount: Int,
    span: Double,
    labelWidth: Int,
): Int? {
    val labels =
        generateSequence(tickCount) { (it + 1) / 2 }
            .takeWhile { it >= 2 }
            .firstOrNull { span / (it - 1) >= labelWidth }
    return labels?.let { (tickCount - 1) / (it - 1) }
}

/** Where a bar's percentage label of [textWidth] goes: inside the bar when it fits, else after it; null when it would overflow. */
internal fun heatBarLabelX(
    axisStart: Double,
    axisEnd: Double,
    barEnd: Double,
    textWidth: Int,
    pad: Int,
): Pair<Double, Boolean>? {
    val inside = barEnd - axisStart > textWidth + 2 * pad
    val x = if (inside) axisStart + pad else barEnd + pad
    return if (!inside && x + textWidth > axisEnd + pad) null else x to inside
}

/** The Context picker's label for a heatmap block taken as a unit: its kind and name, then its lines, "Function render · lines 10-30". */
internal fun heatBlockPickLabel(
    name: String,
    kindUnit: String?,
    lines: IntRange,
): String {
    val title = if (kindUnit == null) name else "${kindUnit.replaceFirstChar { it.titlecase() }} $name"
    return "$title · lines ${lines.first}-${lines.last}"
}
