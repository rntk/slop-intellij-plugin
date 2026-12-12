package dev.insight.codereview

import dev.insight.diff.MetricTrendResult
import dev.insight.diff.SemanticSlot
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSourceBlock
import dev.insight.review.ReviewSourceRange
import dev.insight.review.ReviewState
import dev.insight.review.ReviewStateMessages
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedMarkStore
import dev.insight.review.buildSummaryTree
import dev.insight.review.buildTopicSummaryTree

/** The summary tree of code files: folders and files, with the parts of large files beneath them. */
internal fun codeSummaryTree(files: List<CodeFile>): ReviewSummaryTree =
    buildSummaryTree(files, rootLabel = ReviewVocabulary.CODE.rootName, chunks = ::codeChunks)

internal fun codeTopicSummaryTree(topics: ReviewTopics): ReviewSummaryTree = buildTopicSummaryTree(topics, chunks = ::codeChunks)

private fun codeChunks(source: ReviewSource) = (source as? CodeFile)?.chunks.orEmpty()

internal const val CODE_CHANGED = "The files changed. Start a new request to review the current code."

/**
 * EDT-owned state of the code review. Every tool is checked against the same revision as its evidence. Notes and
 * source blocks belong to file contents: an edit drops those of the edited file. Summaries and topics are kept by
 * content-hash keys, so they survive edits elsewhere, refreshes and scope changes; only Regenerate clears them.
 */
class CodeReviewState(
    cache: ReviewDiskCache? = null,
    marks: ReviewedMarkStore? = null,
) : ReviewState<CodeFile>(
        "code",
        cache,
        marks,
        ::codeSummaryTree,
        ::codeTopicSummaryTree,
        ReviewStateMessages(
            refreshing = "The code is refreshing. Retry after refresh completes.",
            changed = CODE_CHANGED,
            notePaths = "Use 1 to 30 file paths in scope.",
            unknownFile = { "$it is not a file in this review's scope." },
        ),
    ) {
    var snapshot = CodeSnapshot.empty()
        private set
    override val snapshotFiles: List<CodeFile> get() = snapshot.files

    override fun hasFile(path: String): Boolean = path in snapshot.byPath

    override fun resolveSource(range: ReviewSourceRange): ReviewSourceBlock = resolveCodeSource(snapshot, range)

    /** The Metrics card's count; it needs PSI, so the workspace delivers it to the slot. */
    internal val semantic = SemanticSlot { snapshot.files }

    internal override fun show(key: CanvasTabKey) {
        if (key == CanvasTabKey.Semantic) semantic.retryFailed()
        super.show(key)
    }

    /** Commit-range metric trend state for the Trend view of the Metrics card. */
    internal var metricTrend: MetricTrendResult = MetricTrendResult.Idle
        private set

    internal fun setMetricTrend(result: MetricTrendResult) {
        metricTrend = result
    }

    /** Moves to [next], the panel's snapshot; summaries and topics of unchanged files are kept. */
    fun update(next: CodeSnapshot) {
        if (next.files != snapshot.files || next.scope != snapshot.scope || revision == 0) {
            val old = snapshot.byPath
            val fresh = next.byPath

            fun changed(path: String) = fresh[path] == null || fresh[path]?.fingerprint != old[path]?.fingerprint
            // The scope alone picks the cache slot; summaries and topics are never reset by a refresh.
            applyRevision(next.files, next.reviewCacheContext, reset = false, ::changed)
        }
        snapshot = next
        refreshing = false
    }
}

internal val CodeSnapshot.reviewCacheContext: List<Any>
    get() = scope.filePaths?.let { listOf("files", it) } ?: listOf(scope.path, scope.entry, scope.excludes)
