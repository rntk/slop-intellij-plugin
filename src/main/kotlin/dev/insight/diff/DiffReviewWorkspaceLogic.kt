package dev.insight.diff

import dev.insight.review.ui.ReviewTileStat
import dev.insight.review.ui.countStat
import dev.insight.review.ui.pluralCount
import dev.insight.review.ui.tileCount

/** The added and deleted line tiles; nothing until the words have been counted. */
internal fun diffLineStats(counted: WordChanges?): List<ReviewTileStat> =
    counted
        ?.lines
        ?.let { listOf(ReviewTileStat("+${tileCount(it.added)}", "added"), ReviewTileStat("−${tileCount(it.deleted)}", "deleted")) }
        .orEmpty()

/** The Source tile's stats: the changed files and, when any are included, the untracked ones among them. */
internal fun diffSourceStats(files: List<ReviewFile>): List<ReviewTileStat> {
    val untracked = files.count { it.status == "untracked" }
    return listOfNotNull(
        countStat(files.size, "file"),
        untracked.takeIf { it > 0 }?.let { countStat(it, "untracked included", "untracked included") },
    )
}

/** The scope line above the review's tiles: the changed files, the comparison and, when set, the chat's focus. */
internal fun diffScopeLabel(
    changedFiles: Int,
    comparisonSummary: String,
    focusLabel: String?,
): String = "Scope: All changes · ${pluralCount(changedFiles, "file")} · $comparisonSummary" + (focusLabel?.let { " · Focus: $it" } ?: "")

/** The scope line's tooltip: the comparison and its repository. */
internal fun diffScopeTooltip(
    comparisonSummary: String,
    repository: String?,
): String = comparisonSummary + "\n" + repository.orEmpty()
