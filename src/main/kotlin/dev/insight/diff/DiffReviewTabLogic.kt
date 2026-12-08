package dev.insight.diff

import dev.insight.review.ui.ReviewTileStat
import dev.insight.review.ui.countStat
import dev.insight.review.ui.tileCount

/**
 * Whether a change to [affectedPaths] touches a tab: any change when they are unknown (null), else only a non-empty set that
 * meets the tab's [scopePaths] (all files when null) or the absolute paths of its [files].
 */
internal fun diffAffectedBy(
    affectedPaths: Set<String>?,
    scopePaths: Set<String>?,
    files: List<ReviewFile>,
): Boolean {
    if (affectedPaths == null) return true
    if (affectedPaths.isEmpty()) return false
    return scopePaths == null || scopePaths.any { it in affectedPaths } || files.any { it.absolutePath in affectedPaths }
}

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

/** The scope line above the tab: the scope, the comparison and, when set, the focus. */
internal fun diffScopeLabel(
    scopePaths: Set<String>?,
    changedFiles: Int,
    comparisonSummary: String,
    focusLabel: String?,
): String {
    val scope =
        if (scopePaths == null) {
            "Scope: All changes · $changedFiles files"
        } else {
            "Scope: ${scopePaths.size} files · $changedFiles currently changed"
        }
    return "$scope · $comparisonSummary" + (focusLabel?.let { " · Focus: $it" } ?: "")
}

/** The scope line's tooltip: the comparison, its repository and the scoped files. */
internal fun diffScopeTooltip(
    comparisonSummary: String,
    repository: String?,
    scopePaths: Set<String>?,
): String =
    comparisonSummary + "\n" + repository.orEmpty() + "\n" +
        (scopePaths?.sorted()?.joinToString("\n") ?: "Follows all files in the selected diff.")
