package dev.insight.review.ui

/** Number of equal-width buckets the threshold histogram splits the 0..1 score range into. */
internal const val SCORE_HISTOGRAM_BINS = 20

/** Counts [scores] (0..1, out-of-range values are clamped) per equal-width bucket; the last bucket includes 1.0. */
internal fun scoreHistogram(
    scores: Collection<Double>,
    bins: Int = SCORE_HISTOGRAM_BINS,
): IntArray {
    val counts = IntArray(bins)
    for (score in scores) {
        if (score.isNaN()) continue
        counts[(score.coerceIn(0.0, 1.0) * bins).toInt().coerceAtMost(bins - 1)]++
    }
    return counts
}

/** Whether bucket [bin] holds scores at or above [thresholdPercent], i.e. its upper edge is past the threshold. */
internal fun binReachesThreshold(
    bin: Int,
    bins: Int,
    thresholdPercent: Int,
): Boolean = (bin + 1) * 100.0 / bins > thresholdPercent || (bin == bins - 1 && thresholdPercent >= 100)

/** Number of [scores] at or above [thresholdPercent]. */
internal fun countAtLeast(
    scores: Collection<Double>,
    thresholdPercent: Int,
): Int = scores.count { it * 100.0 >= thresholdPercent - 1e-9 }

/** Bar height in 0..[maxHeight] for [count] against the tallest bucket; any non-empty bucket stays visible. */
internal fun histogramBarHeight(
    count: Int,
    max: Int,
    maxHeight: Int,
): Int {
    if (count <= 0 || max <= 0 || maxHeight <= 0) return 0
    return (maxHeight.toDouble() * count / max).toInt().coerceIn(minOf(2, maxHeight), maxHeight)
}
