package dev.insight.review.ui

import com.intellij.openapi.project.Project
import dev.insight.context.ContextPick
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.linkedtext.ContextualLinkedTextNavigator
import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.linkTooltip
import dev.insight.linkedtext.openReportFile
import dev.insight.linkedtext.summaryPreferredFile
import dev.insight.linkedtext.summaryRankFiles
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolMention
import dev.insight.model.ReviewSource
import dev.insight.review.ReviewSummaryTree

/** What a review's chat links to: the review's files, summaries and views, read live as the review refreshes. */
internal class ReviewChatScope(
    val files: () -> List<ReviewSource>,
    val summaryTree: () -> ReviewSummaryTree?,
    val destinations: () -> Map<ReviewDestination, () -> Unit>,
    val summaryActions: ContextSummaryActions?,
    val openOnWall: ((List<ReviewSource>, String) -> Unit)?,
    val isDiffReview: Boolean,
)

/**
 * Where links in a review's chat lead: files open in the editor as in any chat, but are ranked and tooltipped by the review's
 * scope, and their Context picker is the review's own, so a changed file offers its diff, summaries and the review's views.
 */
internal fun reviewChatNavigator(
    project: Project,
    scope: ReviewChatScope,
): ContextualLinkedTextNavigator =
    object : ContextualLinkedTextNavigator {
        private fun scopePaths() = scope.files().map { it.path }

        override fun extraFiles(): List<String> = scopePaths()

        override fun contextFiles(): List<String> = scopePaths()

        override fun preferredFile(candidates: List<String>): String? =
            summaryPreferredFile(candidates, null, emptySet(), scopePaths().toSet())

        override fun rankFiles(candidates: List<String>): List<String> =
            summaryRankFiles(candidates, null, emptySet(), scopePaths().toSet())

        override fun linkTooltip(link: ReportLink): String =
            linkTooltip(link, inReviewScope = link.primaryPath in scopePaths().toSet(), isDiffReview = scope.isDiffReview)

        override fun captureContextPick(
            link: ReportLink,
            path: String,
            absolutePath: String?,
        ): (() -> ContextPick?) = captureReviewLinkPick(project, scope, link, path, absolutePath)

        override fun openFile(
            path: String,
            absolutePath: String?,
            lines: IntRange?,
            column: Int?,
        ) {
            openReportFile(project, path, lines, column, absolutePath)
        }

        override fun openDeclaration(
            declaration: SymbolCandidate,
            mention: SymbolMention,
        ) {
            openReportFile(project, declaration.path, declaration.line..declaration.line, declaration.column, declaration.absolutePath)
        }
    }

/** Captures on the EDT the Context picker inputs for [link] resolved to [path], against [scope]'s files, summaries and views. */
internal fun captureReviewLinkPick(
    project: Project,
    scope: ReviewChatScope,
    link: ReportLink,
    path: String,
    absolutePath: String?,
): () -> ContextPick? =
    captureReportLinkContextPick(
        project,
        link.kind,
        path,
        link.lines,
        reviewFiles = scope.files(),
        summaryTree = scope.summaryTree(),
        reviewDestinations = scope.destinations(),
        summaryActions = scope.summaryActions,
        openOnWall = scope.openOnWall,
        openOnCanvas = null,
        absolutePath = absolutePath,
    )
