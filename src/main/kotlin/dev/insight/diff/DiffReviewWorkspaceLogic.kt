package dev.insight.diff

import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextScopeKind
import dev.insight.diff.walk.WalkScope
import dev.insight.diff.walk.WalkStepKind
import dev.insight.diff.walk.Walkthrough
import dev.insight.diff.walk.scopedTo
import dev.insight.model.ReviewFile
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

/**
 * The scope of a walkthrough of the [hunks] of [path] picked as [context]. Only a pick of lines keeps them as a hint, so a
 * whole hunk or file walks the same however it was picked.
 */
internal fun pickedWalkScope(
    context: CodeContext,
    path: String,
    hunks: List<String>,
): WalkScope {
    val name = path.substringAfterLast('/')
    val label = if (context.kind == ContextScopeKind.FILE_DIFF) context.label else "${context.label} · $name"
    val hint =
        context.lines.takeIf {
            context.kind in setOf(ContextScopeKind.SELECTION, ContextScopeKind.LINE, ContextScopeKind.SYMBOL)
        }
    return WalkScope(label, hunks, path = path, lines = hint, before = context.side == SourceSide.BEFORE && hint != null)
}

/** A first answer for [scope] cut from [whole], the walkthrough of the whole change; null when it is unfinished or links nothing. */
internal fun walkthroughFromWhole(
    whole: Walkthrough?,
    scope: WalkScope,
): Walkthrough? =
    whole
        ?.takeIf { it.complete }
        ?.scopedTo(scope)
        ?.takeIf { walk -> walk.steps.any { it.kind != WalkStepKind.UNLINKED } }
        ?.copy(
            warnings =
                listOf(
                    "Taken from the walkthrough of the whole change, up to ${scope.hops} links from the pick. " +
                        "Rebuild for this part to trace it on its own.",
                ),
        )
