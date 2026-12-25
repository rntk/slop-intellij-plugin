package dev.insight.codereview

import dev.insight.diff.MetricTrendResult
import dev.insight.diff.SemanticSlot
import dev.insight.model.CodeFile
import dev.insight.model.CodeSnapshot
import dev.insight.model.ReviewSource
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewDiskCache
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

    /**
     * The file objects in this revision's trees rather than [CodeSnapshot.files]: an equal-content refresh replaces the
     * snapshot's objects but keeps these, so topics generated again count symbols on the same objects as Charts.
     */
    override val snapshotFiles: List<CodeFile> get() = chartFiles

    /** The file objects in this revision's trees, which Charts and the topic radars read for their lazy symbol counts. */
    internal var chartFiles: List<CodeFile> = emptyList()
        private set

    override fun hasFile(path: String): Boolean = path in snapshot.byPath

    override fun resolveSource(range: ReviewSourceRange): ReviewSourceBlock = resolveCodeSource(snapshot, range)

    /** The shared count for the Metrics pages; it needs PSI, so the workspace delivers it to the slot. */
    internal val semantic = SemanticSlot { snapshot.files }

    internal override fun show(key: CanvasTabKey) {
        if (key is CanvasTabKey.MetricPage) semantic.retryFailed()
        super.show(key)
    }

    /** Commit-range metric trend state for the Trend page. */
    internal var metricTrend: MetricTrendResult = MetricTrendResult.Idle
        private set

    internal fun setMetricTrend(result: MetricTrendResult) {
        metricTrend = result
    }

    /** Moves to [next], the panel's snapshot; summaries and topics of unchanged files are kept. */
    fun update(next: CodeSnapshot) {
        // Equal-content reloads can leave the rendered trees holding an older deferred reader.
        val previous = chartFiles
        val filesChanged =
            next.files.size != previous.size ||
                next.files.indices.any { index ->
                    val file = next.files[index]
                    val old = previous[index]
                    old.invalidated || file != old || file.fileTypeName != old.fileTypeName
                }
        if (filesChanged || next.scope != snapshot.scope || revision == 0) {
            val old = snapshot.byPath
            val fresh = next.byPath

            fun changed(path: String) = fresh[path] == null || fresh[path]?.fingerprint != old[path]?.fingerprint
            // The scope alone picks the cache slot; summaries and topics are never reset by a refresh.
            chartFiles = next.files
            applyRevision(next.files, next.reviewCacheContext, reset = false, ::changed)
        }
        snapshot = next
        refreshing = false
    }
}

internal val CodeSnapshot.reviewCacheContext: List<Any>
    get() = scope.filePaths?.let { listOf("files", it) } ?: listOf(scope.path, scope.entry, scope.excludes)
