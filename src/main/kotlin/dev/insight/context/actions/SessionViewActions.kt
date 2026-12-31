package dev.insight.context.actions

import dev.insight.InsightBundle
import dev.insight.context.ContextAction
import dev.insight.context.ContextKeys
import dev.insight.context.ContextRequest
import dev.insight.context.ContextScopeKind
import dev.insight.context.ReviewDestination
import dev.insight.context.ScopedReviewDestination

/** Opens a view of the original review session, whose scope may be wider than the picked code. */
internal abstract class SessionViewAction(
    private val destination: ReviewDestination,
    private val titleKey: String,
    override val order: Int,
) : ContextAction {
    override val id = "review.${destination.name.lowercase()}"
    override val title get() = InsightBundle.message(titleKey)
    override val group = "Review views"

    override fun isAvailable(request: ContextRequest) = request.data[ContextKeys.REVIEW_DESTINATIONS]?.containsKey(destination) == true

    override fun perform(request: ContextRequest) {
        request.data[ContextKeys.REVIEW_DESTINATIONS]?.get(destination)?.invoke()
    }
}

internal class SessionSummariesAction : SessionViewAction(ReviewDestination.SUMMARIES, "context.action.review.summaries", 0)

internal class SessionSummaryHierarchyAction : SessionViewAction(ReviewDestination.HIERARCHY, "context.action.review.hierarchy", 10)

internal class SessionSummaryOutlineAction : SessionViewAction(ReviewDestination.OUTLINE, "context.action.review.outline", 11)

internal class SessionSummaryExplorerAction : SessionViewAction(ReviewDestination.EXPLORER, "context.action.review.explorer", 12)

internal class SessionSummarySplitAction : SessionViewAction(ReviewDestination.SPLIT, "context.action.review.split", 13)

internal class SessionSummaryTreeAction : SessionViewAction(ReviewDestination.TREE, "context.action.review.tree", 14)

internal class SessionSummaryDiffAction : SessionViewAction(ReviewDestination.DIFF, "context.action.review.diff", 15)

internal class SessionSummaryDocumentAction : SessionViewAction(ReviewDestination.DOCUMENT, "context.action.review.document", 16)

internal class SessionTopicsAction : SessionViewAction(ReviewDestination.TOPICS, "context.action.review.topics", 20)

internal class SessionDeepTopicsAction : SessionViewAction(ReviewDestination.DEEP_TOPICS, "context.action.review.deep_topics", 25)

internal class SessionGroupingAction : SessionViewAction(ReviewDestination.GROUPING, "context.action.review.grouping", 30)

internal class SessionAtomsAction : SessionViewAction(ReviewDestination.ATOMS, "context.action.review.atoms", 30)

/** Opens a view of the original review session for only the files of the picked scope. */
internal abstract class ScopedSessionAction(
    private val destination: ReviewDestination,
    private val titleKey: String,
    override val order: Int,
) : ContextAction {
    override val id = "review.${destination.name.lowercase()}.scope"
    override val title get() = InsightBundle.message(titleKey)
    override val group = "Review views"

    private fun ContextRequest.destination() = data[ContextKeys.REVIEW_DESTINATIONS]?.get(destination) as? ScopedReviewDestination

    override fun isAvailable(request: ContextRequest) =
        request.context.files.isNotEmpty() && request.destination()?.covers(request.context) == true

    override fun perform(request: ContextRequest) {
        request.destination()?.open(request.context)
    }
}

/** The review's Atoms view narrowed to the files of the picked scope: a file, its diff, a directory, a topic or a group. */
internal class ScopedAtomsAction : ScopedSessionAction(ReviewDestination.ATOMS, "context.action.review.atoms.scope", 30) {
    override fun isAvailable(request: ContextRequest) = request.context.kind in WHOLE_FILE_SCOPES && super.isAvailable(request)

    private companion object {
        val WHOLE_FILE_SCOPES =
            setOf(ContextScopeKind.CHANGE, ContextScopeKind.FILE_DIFF, ContextScopeKind.FILE, ContextScopeKind.DIRECTORY)
    }
}

internal class SessionSafetyAction : SessionViewAction(ReviewDestination.SAFETY, "context.action.review.safety", 34)

/** The findings of whole files, also for a picked line or symbol: hiding those next to it could read as a clean result. */
internal class ScopedSafetyAction : ScopedSessionAction(ReviewDestination.SAFETY, "context.action.review.safety.scope", 34)

internal class SessionSafetyScanAction : SessionViewAction(ReviewDestination.SAFETY_SCAN, "context.action.review.safety_scan", 35)

/** Starts the LLM scan of the picked files; the results of the others stay. */
internal class ScopedSafetyScanAction : ScopedSessionAction(ReviewDestination.SAFETY_SCAN, "context.action.review.safety_scan.scope", 35)

internal class SessionChartsAction : SessionViewAction(ReviewDestination.CHARTS, "context.action.review.charts", 31)

internal class SessionConstructsAction : SessionViewAction(ReviewDestination.CONSTRUCTS, "context.action.review.constructs", 32)

internal class SessionWalkthroughAction : SessionViewAction(ReviewDestination.WALKTHROUGH, "context.action.review.walkthrough", 80)

internal class SessionWordsAction : SessionViewAction(ReviewDestination.WORDS, "context.action.review.words", 40)

internal class SessionDiffOverviewAction : SessionViewAction(ReviewDestination.DIFF_OVERVIEW, "context.action.review.diff_overview", 50)

internal class SessionMetricsAction : SessionViewAction(ReviewDestination.METRICS, "context.action.review.metrics", 60)

/** A view of the review's moved code, about the picked file when the scope has exactly one. */
internal abstract class SessionMovePageAction(
    private val page: ReviewDestination,
    titleKey: String,
    order: Int,
) : SessionViewAction(page, titleKey, order) {
    override fun perform(request: ContextRequest) {
        val destination = request.data[ContextKeys.REVIEW_DESTINATIONS]?.get(page)
        if (destination is ScopedReviewDestination && destination.covers(request.context)) {
            destination.open(request.context)
        } else {
            destination?.invoke()
        }
    }
}

internal class SessionMovesAction : SessionMovePageAction(ReviewDestination.MOVES, "context.action.review.moves", 70)

internal class SessionMovesDocumentAction :
    SessionMovePageAction(ReviewDestination.MOVES_DOCUMENT, "context.action.review.moves_document", 71)

internal class SessionReportViewerAction : SessionViewAction(ReviewDestination.REPORT_VIEWER, "context.action.review.report_viewer", 90)

/** The review's Code match, scrolled to the picked context with its symbol, line, or selection as the reference when it has one. */
internal class SessionCodeMatchAction : SessionViewAction(ReviewDestination.CODE_MATCH, "context.action.review.code_match", 33) {
    override fun perform(request: ContextRequest) {
        val destination = request.reviewCodeMatch() ?: return super.perform(request)
        if (request.context.kind != ContextScopeKind.SUMMARY && destination.covers(request.context)) {
            destination.open(request.context)
        } else {
            destination()
        }
    }
}
