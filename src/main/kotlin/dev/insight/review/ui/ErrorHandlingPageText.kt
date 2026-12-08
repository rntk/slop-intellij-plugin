package dev.insight.review.ui

import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.ErrorHandlingReport

/** Counts for the asked question within the current kind and diff filter. */
internal data class ErrorAskStats(
    val ranked: Int,
    val matching: Int,
    val unranked: Int,
)

/** Status line of the Ask tab from the ranking state: [progress] is done to total while ranking, null otherwise. */
internal fun errorRankingStatus(
    progress: Pair<Int, Int>?,
    question: String?,
    stats: ErrorAskStats?,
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
        parts += "${failures.size} failed (${failures.last()}); ask again to retry"
    }
    notice?.let { parts += it }
    if (question == null && parts.isEmpty()) parts += "Ask a yes/no question to keep only the cases it fits."
    return parts.joinToString(" · ")
}

private fun plural(
    count: Int,
    singular: String,
    plural: String,
) = if (count == 1) singular else plural

/** Header line above the construct tree summarizing what the current filters leave. */
internal fun errorSummaryText(
    totalOccurrences: Int,
    fileCount: Int,
    matchesQuestion: Boolean,
    ignoredFiles: Int,
    searchActive: Boolean,
    unsupportedFiles: Int,
): String {
    val ignoredNote = if (ignoredFiles > 0) " · $ignoredFiles ${plural(ignoredFiles, "file", "files")} ignored" else ""
    val searchNote = if (searchActive) " · search on" else ""
    val unsupportedNote = if (unsupportedFiles > 0) " · $unsupportedFiles unsupported" else ""
    return "Constructs · $totalOccurrences ${plural(totalOccurrences, "occurrence", "occurrences")} in " +
        "$fileCount ${plural(fileCount, "file", "files")}" +
        (if (matchesQuestion) " match the question" else "") + ignoredNote + searchNote + unsupportedNote
}

/** Why the construct tree is empty. The ignore and search checks are lazy because they rescan the report. */
internal fun errorTreeEmptyText(
    reportHasNoRanges: Boolean,
    ignoreActive: Boolean,
    allHiddenByIgnore: () -> Boolean,
    searchActive: Boolean,
    searchLeavesNothing: () -> Boolean,
    noKindsSelected: Boolean,
    asking: Boolean,
    hasQuestion: Boolean,
    ranking: Boolean,
    thresholdPercent: Int,
    changedOnly: Boolean,
): String =
    when {
        reportHasNoRanges -> "No constructs found in scope"
        ignoreActive && allHiddenByIgnore() -> "All construct occurrences are hidden by the ignore list"
        searchActive && searchLeavesNothing() -> "No occurrences match the search"
        noKindsSelected -> "No constructs selected; choose some with the constructs button"
        asking && !hasQuestion -> "Ask a question above to filter occurrences"
        asking && ranking -> "Ranking occurrences…"
        asking -> "No ranked occurrences at or above $thresholdPercent%"
        changedOnly -> "No selected constructs on changed lines"
        else -> "No occurrences of the selected constructs"
    }

/** Keeps the occurrences whose [scores] reach [threshold]; unranked occurrences and files left empty are dropped. */
internal fun filterReportByScore(
    report: ErrorHandlingReport,
    scores: Map<Pair<String, ErrorHandlingRange>, Double>,
    threshold: Double,
): ErrorHandlingReport =
    ErrorHandlingReport(
        report.files.mapNotNull { file ->
            val matching = file.ranges.filter { range -> scores[file.path to range]?.let { it >= threshold } == true }
            if (matching.isEmpty()) null else file.copy(ranges = matching)
        },
        report.totalFilesScanned,
        report.unsupportedFiles,
    )
