package dev.insight.review.ui

import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.ConstructReport

/** Counts for the asked question within the current kind and diff filter. */
internal data class ConstructAskStats(
    val ranked: Int,
    val matching: Int,
    val unranked: Int,
)

/** Status line of the rank panel from the ranking state: [progress] is done to total while ranking, null otherwise. */
internal fun constructRankingStatus(
    progress: Pair<Int, Int>?,
    question: String?,
    stats: ConstructAskStats?,
    thresholdPercent: Int,
    failures: Collection<String>,
    notice: String?,
): String {
    val parts = mutableListOf<String>()
    when {
        progress != null && progress.second == 0 -> parts += "Preparing cases…"
        progress != null -> parts += "Ranking ${progress.first} / ${progress.second}…"
    }
    if (question != null && progress?.second != 0 && stats != null) {
        parts += "${stats.matching} of ${stats.ranked} ranked cases ≥ $thresholdPercent%"
        if (stats.unranked > 0 && progress == null) parts += "${stats.unranked} not ranked"
    }
    if (failures.isNotEmpty()) {
        parts += "${failures.size} failed (${failures.last()}); rank again to retry"
    }
    notice?.let { parts += it }
    if (question == null && parts.isEmpty()) parts += "Rank by a yes/no question to keep only the occurrences it fits."
    return parts.joinToString(" · ")
}

private fun plural(
    count: Int,
    singular: String,
    plural: String,
) = if (count == 1) singular else plural

/** Header line: how many occurrences the filters leave, out of all occurrences of the chosen kinds. */
internal fun constructSummaryText(
    shownOccurrences: Int,
    fileCount: Int,
    kindOccurrences: Int,
): String {
    val occurrences =
        if (shownOccurrences == kindOccurrences) {
            "$shownOccurrences ${plural(shownOccurrences, "occurrence", "occurrences")}"
        } else {
            "$shownOccurrences of $kindOccurrences ${plural(kindOccurrences, "occurrence", "occurrences")}"
        }
    return "Constructs · $occurrences · $fileCount ${plural(fileCount, "file", "files")}"
}

/** Tooltip of the header line, explaining files the scan skipped; null when it skipped none. */
internal fun constructSummaryTooltip(unsupportedFiles: Int): String? =
    unsupportedFiles.takeIf { it > 0 }?.let {
        "$it ${plural(it, "file was", "files were")} skipped: no construct support for their language"
    }

/** Label above the occurrence list. */
internal fun constructListCountText(
    shownOccurrences: Int,
    ranked: Boolean,
): String = "$shownOccurrences ${plural(shownOccurrences, "occurrence", "occurrences")}" + if (ranked) " · ranked" else ""

/** Text of the filter-bar button that edits the ignore patterns, e.g. `Paths: 3 ignored`. */
internal fun pathsButtonText(ignorePatterns: Int): String = if (ignorePatterns == 0) "Paths: all" else "Paths: $ignorePatterns ignored"

/** Text of the filter-bar button that edits the rank question, e.g. `Rank: ≥ 70%` while a question filters. */
internal fun rankButtonText(
    question: String?,
    thresholdPercent: Int,
): String = if (question == null) "Rank…" else "Rank: ≥ $thresholdPercent%"

/** Text of the Export button with the number of occurrences it would write. */
internal fun exportButtonText(count: Int): String = if (count == 0) "Export" else "Export $count"

/** Why the construct tree is empty. The ignore and search checks are lazy because they rescan the report. */
internal fun constructTreeEmptyText(
    reportHasNoRanges: Boolean,
    ignoreActive: Boolean,
    allHiddenByIgnore: () -> Boolean,
    searchActive: Boolean,
    searchLeavesNothing: () -> Boolean,
    noKindsSelected: Boolean,
    hasQuestion: Boolean,
    ranking: Boolean,
    thresholdPercent: Int,
    changedOnly: Boolean,
): String =
    when {
        reportHasNoRanges -> "No constructs found in scope"
        ignoreActive && allHiddenByIgnore() -> "All construct occurrences are hidden by the ignored paths"
        searchActive && searchLeavesNothing() -> "No occurrences match the search"
        noKindsSelected -> "No constructs selected; choose some with the Kinds button"
        hasQuestion && ranking -> "Ranking occurrences…"
        hasQuestion -> "No ranked occurrences at or above $thresholdPercent%"
        changedOnly -> "No selected constructs on changed lines"
        else -> "No occurrences of the selected constructs"
    }

/**
 * Keeps the occurrences whose [scores] reach [threshold], plus those [keep] accepts; other unranked occurrences and
 * files left empty are dropped.
 */
internal fun filterReportByScore(
    report: ConstructReport,
    scores: Map<Pair<String, ConstructRange>, Double>,
    threshold: Double,
    keep: (Pair<String, ConstructRange>) -> Boolean = { false },
): ConstructReport =
    ConstructReport(
        report.files.mapNotNull { file ->
            val matching =
                file.ranges.filter { range ->
                    val key = file.path to range
                    scores[key]?.let { it >= threshold } == true || keep(key)
                }
            if (matching.isEmpty()) null else file.copy(ranges = matching)
        },
        report.totalFilesScanned,
        report.unsupportedFiles,
    )
