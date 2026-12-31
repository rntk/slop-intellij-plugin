package dev.insight.diff

import dev.insight.callgraph.LineChange
import dev.insight.diff.walk.WalkHunk
import dev.insight.diff.walk.Walkthrough
import dev.insight.diff.walk.walkHunks
import dev.insight.diff.walk.walkViewedKeys
import dev.insight.model.ReviewFile
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewSourceBlock
import dev.insight.review.ReviewSourceRange
import dev.insight.review.ReviewState
import dev.insight.review.ReviewStateMessages
import dev.insight.review.ReviewedMarkStore
import dev.insight.review.SnapshotBound
import dev.insight.review.buildSummaryTree
import dev.insight.review.buildTopicSummaryTree
import dev.insight.review.diffCardKey

internal const val DIFF_CHANGED = "The diff changed. Start a new request to review the current snapshot."

internal val ReviewFile.diffKey get() = diffCardKey(path)

data class UntrackedFile(
    val path: String,
    val absolutePath: String,
)

data class ReviewSnapshot(
    val files: List<ReviewFile>,
    val untracked: List<UntrackedFile>,
    val comparison: ReviewComparison = ReviewComparison(),
    val commits: ComparisonCommits = ComparisonCommits.EMPTY,
)

/** EDT-owned state. Every tool is checked against the same revision as its evidence. */
class DiffReviewState(
    cache: ReviewDiskCache? = null,
    marks: ReviewedMarkStore? = null,
) : ReviewState<ReviewFile>(
        "diff",
        cache,
        marks,
        { buildSummaryTree(it) },
        { buildTopicSummaryTree(it) },
        ReviewStateMessages(
            refreshing = "The diff is refreshing. Retry after refresh completes.",
            changed = DIFF_CHANGED,
            notePaths = "Use 1 to 30 included file paths.",
            unknownFile = { "$it is not a file included in this diff." },
        ),
    ) {
    var snapshot = ReviewSnapshot(emptyList(), emptyList())
        private set
    override val snapshotFiles: List<ReviewFile> get() = snapshot.files

    override fun resolveSource(range: ReviewSourceRange): ReviewSourceBlock = resolveSourceBlock(snapshot, range)

    private val diffCards = linkedMapOf<String, ReviewFile>()
    val diffs: List<ReviewFile> get() = diffCards.values.toList()

    /** The Words page's views, which share counts from the current snapshot. */
    internal val wordsModel = DiffWordsModel()

    /** All-files words when already counted for the current snapshot, else null; it never counts, so a hub tile may read it. */
    internal val countedWords: WordChanges? get() = wordsModel.countedAllWords

    internal val wordsWanted: Boolean get() = isShown(CanvasTabKey.WordChanges) || isShown(CanvasTabKey.DiffOverview)

    internal fun selectWordScope(scope: dev.insight.review.WordScope): Boolean = wordsModel.selectScope(scope)

    /** The semantic changes count; it needs PSI, so the workspace delivers it to the slot. */
    internal val semantic = SemanticSlot { snapshot.files }

    internal override fun show(key: CanvasTabKey) {
        if (key is CanvasTabKey.MetricPage || key == CanvasTabKey.WordConstructs) semantic.retryFailed()
        super.show(key)
    }

    /** Whether the semantic count is wanted by a visible card. */
    internal val semanticWanted: Boolean get() =
        pages.visibleMetricPages.isNotEmpty() || isShown(CanvasTabKey.WordConstructs)

    /** Commit-range metric trend state for the Trend page. */
    internal var metricTrend: MetricTrendResult = MetricTrendResult.Idle
        private set

    internal fun setMetricTrend(result: MetricTrendResult) {
        metricTrend = result
    }

    /** The moved-code chart's moves, computed off the EDT by the workspace when a move page is shown. */
    private val found = SnapshotBound<CodeMoves> { snapshot.files }

    /** Whether the moves are wanted by a visible move page. */
    internal val movesWanted: Boolean get() = pages.visibleMovePages.isNotEmpty()

    /** [moves] when already found for the current snapshot, else null; it never searches, so the EDT and hub tiles stay quick. */
    internal val foundMoves: CodeMoves? get() = found.current

    /** Keeps [result] unless the snapshot changed since [files] were searched. */
    internal fun setMoves(
        files: List<ReviewFile>,
        result: CodeMoves,
    ): Boolean = found.set(files, result)

    private var walked: Walkthrough? = null
    private var walkedRevision = -1

    /** The latest walkthrough of the current snapshot, from a run or a missing model; null before one, or once the diff changed. */
    internal val walkthrough: Walkthrough? get() = walked?.takeIf { walkedRevision == revision }

    internal override fun isDone(pipeline: ReviewPipeline): Boolean =
        if (pipeline == ReviewPipeline.WALKTHROUGH) walkthrough?.complete == true else super.isDone(pipeline)

    private val deepTopicsInput = SnapshotBound<DiffDeepTopicsEvidence> { snapshot.files }

    /** What Deep topics classifies, converted once per snapshot rather than on every canvas render. */
    internal val deepTopicsEvidence: DiffDeepTopicsEvidence get() = deepTopicsInput.getOrPut { diffDeepTopicsEvidence(snapshot.files) }

    private val preview = SnapshotBound<Walkthrough> { snapshot.files }

    /** [walkthrough], else every hunk of the snapshot pending, split once per snapshot, so the page can show them before a run. */
    internal val walkthroughOrPending: Walkthrough get() =
        walkthrough
            ?: preview.getOrPut { Walkthrough.pending(walkHunks(snapshot.files)) }

    /** Keeps [result] unless the diff changed since the run captured [revision]. */
    internal fun setWalkthrough(
        revision: Int,
        result: Walkthrough,
    ): Boolean {
        if (revision != this.revision) return false
        walked = result
        walkedRevision = revision
        return true
    }

    private val scoped = LinkedHashMap<String, Walkthrough>()
    private var scopedRevision = -1

    /** The key of the scoped walkthrough the page shows, or null for the walkthrough of the whole change. */
    internal var walkSelection: String? = null
        get() = field?.takeIf { it in scopedWalkthroughs }

    /** The scoped walkthroughs of the current snapshot by [WalkScope.key], in the order they were picked; reset when the diff changes. */
    internal val scopedWalkthroughs: Map<String, Walkthrough> get() = if (scopedRevision == revision) scoped else emptyMap()

    /** Keeps the scoped [result], under its scope's key, unless the diff changed since the run captured [revision]. */
    internal fun setScopedWalkthrough(
        revision: Int,
        result: Walkthrough,
    ): Boolean {
        val key = result.scope?.key ?: return false
        if (revision != this.revision) return false
        if (scopedRevision != revision) {
            scoped.clear()
            scopedRevision = revision
        }
        scoped[key] = result
        return true
    }

    internal fun removeScopedWalkthrough(key: String) {
        if (scopedRevision == revision) scoped.remove(key)
    }

    /** The walkthrough the page shows: the selected scoped one, else [walkthroughOrPending]. */
    internal val shownWalkthrough: Walkthrough get() = walkSelection?.let(scopedWalkthroughs::get) ?: walkthroughOrPending

    /** Viewed marks of single hunks by [walkViewedKeys], for files not viewed as a whole. */
    private var viewedHunks: Set<String> = emptySet()
    private val hunkKeys = SnapshotBound<Map<String, String>> { snapshot.files }

    private fun hunkKey(id: String): String? = hunkKeys.getOrPut { walkViewedKeys(walkthroughOrPending.hunks) }[id]

    /** Whether the reader viewed [hunk], on its own or with its whole file. */
    internal fun isHunkViewed(hunk: WalkHunk): Boolean =
        reviewed.isReviewed(hunk.path) || viewedHunks.isNotEmpty() && hunkKey(hunk.id) in viewedHunks

    /**
     * Marks single hunks. A file is viewed once all its hunks are; unmarking a hunk of a viewed file leaves its other hunks
     * viewed on their own.
     */
    internal fun setHunksViewed(
        ids: List<String>,
        value: Boolean,
    ) {
        val targets = ids.toSet()
        val byPath = walkthroughOrPending.hunks.groupBy { it.path }
        val touched = byPath.filterValues { hunks -> hunks.any { it.id in targets } }
        val marked = touched.values.flatten().filter { it.id in targets }
        if (value) {
            markHunks(marked, true)
            super.setReviewedPaths(touched.filter { (_, hunks) -> hunks.all(::isHunkViewed) }.keys.toList(), true)
        } else {
            val whole = touched.filterKeys(reviewed::isReviewed)
            markHunks(whole.values.flatten(), true)
            super.setReviewedPaths(whole.keys.toList(), false)
            markHunks(marked, false)
        }
    }

    private fun markHunks(
        hunks: List<WalkHunk>,
        value: Boolean,
    ) {
        val keys = hunks.mapNotNull { hunkKey(it.id) }
        if (keys.isEmpty()) return
        viewedHunks = if (value) viewedHunks + keys else viewedHunks - keys.toSet()
        saveMarks(keys, value)
    }

    override fun setReviewedPaths(
        paths: List<String>,
        value: Boolean,
    ) {
        super.setReviewedPaths(paths, value)
        if (!value && viewedHunks.isNotEmpty()) {
            val unmarked = paths.toSet()
            markHunks(walkthroughOrPending.hunks.filter { it.path in unmarked }, false)
        }
    }

    fun update(loaded: ReviewSnapshot) {
        // An equal reload keeps the current instances, so identity-keyed caches (metrics, words, moves) stay valid.
        val next =
            when {
                loaded == snapshot -> snapshot
                loaded.files == snapshot.files -> loaded.copy(files = snapshot.files)
                else -> loaded
            }
        val comparisonChanged = next.comparison != snapshot.comparison
        val requestChanged = next.comparison.request != snapshot.comparison.request
        val updated = revision
        // Moving refs invalidate captured tool metadata; only a new request discards unchanged file evidence.
        if (next.files != snapshot.files || comparisonChanged || revision == 0) {
            val old = snapshot.files.associateBy { it.path }
            val fresh = next.files.associateBy { it.path }

            fun changed(path: String) = fresh[path] == null || fresh[path]?.contentFingerprint != old[path]?.contentFingerprint
            diffCards.entries.removeIf { (path, _) -> requestChanged || changed(path) }
            diffCards.replaceAll { path, _ -> fresh.getValue(path) }
            applyRevision(next.files, next.comparison.request, reset = requestChanged, ::changed)
        }
        snapshot = next
        if (revision != updated) viewedHunks = savedMarks() ?: if (requestChanged) emptySet() else viewedHunks
        dropStale()
        wordsModel.updateFiles(next.files)
        refreshing = false
    }

    /** Releases values of an older snapshot, so a changed diff doesn't keep the previous changeset's files reachable. */
    private fun dropStale() {
        found.dropStale()
        deepTopicsInput.dropStale()
        preview.dropStale()
        hunkKeys.dropStale()
        semantic.dropStale()
        if (walkedRevision != revision) walked = null
        if (scopedRevision != revision) scoped.clear()
    }

    fun showDiff(path: String): ReviewFile? {
        val file = snapshot.files.firstOrNull { it.path == path } ?: return null
        diffCards[path] = file
        return file
    }

    fun removeDiff(path: String) {
        diffCards.remove(path)
    }

    override fun clearNotes() {
        super.clearNotes()
        diffCards.clear()
        wordsModel.reset()
    }
}

/** Unified evidence with three context lines; deleted lines retain their old-side line numbers. */
internal fun reviewPatch(
    before: String,
    after: String,
    changes: List<LineChange>,
): String {
    val old = if (before.isEmpty()) emptyList() else before.split('\n').let { if (it.last().isEmpty()) it.dropLast(1) else it }
    val new = if (after.isEmpty()) emptyList() else after.split('\n').let { if (it.last().isEmpty()) it.dropLast(1) else it }

    data class Region(
        var a: Int,
        var b: Int,
        var c: Int,
        var d: Int,
    )
    val regions = mutableListOf<Region>()
    // The IDE comparator includes a final empty line after a newline; unified patches do not.
    val normalized =
        changes.map {
            LineChange(
                it.start1.coerceIn(0, old.size),
                it.end1.coerceIn(0, old.size),
                it.start2.coerceIn(0, new.size),
                it.end2.coerceIn(0, new.size),
            )
        }
    normalized.forEach { change ->
        val region =
            Region(
                (change.start1 - 3).coerceAtLeast(0),
                (change.end1 + 3).coerceAtMost(old.size),
                (change.start2 - 3).coerceAtLeast(0),
                (change.end2 + 3).coerceAtMost(new.size),
            )
        val last = regions.lastOrNull()
        if (last != null && region.a <= last.b && region.c <= last.d) {
            last.b = maxOf(last.b, region.b)
            last.d = maxOf(last.d, region.d)
        } else {
            regions += region
        }
    }
    return buildString {
        for (region in regions) {
            append(
                "@@ -${if (region.a == region.b) region.a else region.a + 1},${region.b - region.a} +${if (region.c == region.d) region.c else region.c + 1},${region.d - region.c} @@\n",
            )
            var a = region.a
            var c = region.c
            for (change in normalized.filter {
                it.start1 >= region.a && it.end1 <= region.b && it.start2 >= region.c && it.end2 <= region.d
            }) {
                while (a < change.start1 && c < change.start2) {
                    append(' ').append(old[a++]).append('\n')
                    c++
                }
                while (a < minOf(change.end1, old.size)) append('-').append(old[a++]).append('\n')
                while (c < minOf(change.end2, new.size)) append('+').append(new[c++]).append('\n')
            }
            while (a < region.b && c < region.d) {
                append(' ').append(old[a++]).append('\n')
                c++
            }
        }
        if (before.isNotEmpty() && !before.endsWith('\n')) append("[Before: no newline at end of file]\n")
        if (after.isNotEmpty() && !after.endsWith('\n')) append("[After: no newline at end of file]\n")
    }
}
