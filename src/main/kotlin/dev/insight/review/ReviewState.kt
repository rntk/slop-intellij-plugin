package dev.insight.review

import dev.insight.agent.ToolInputException
import dev.insight.model.ReviewSource
import dev.insight.model.SummaryKind
import dev.insight.review.atoms.AtomSummaryCache
import dev.insight.review.atoms.AtomTopicCache
import dev.insight.review.safety.SafetyResultCache

/** The words of a review state's errors: "diff" or "code" phrasing of the same checks. */
internal class ReviewStateMessages(
    /** Why a tool waits: "The diff is refreshing. …" */
    val refreshing: String,
    /** Why a tool on an older revision fails: "The diff changed. …" */
    val changed: String,
    /** How many paths a note takes: "Use 1 to 30 included file paths." */
    val notePaths: String,
    /** Why a note's path is rejected: "x is not a file included in this diff." */
    val unknownFile: (String) -> String,
)

internal enum class ReviewSummaryTarget { ORDINARY, TOPICS, GROUPING }

/**
 * EDT-owned state of a review: canvas notes and source blocks, summaries, topics and their summaries, the
 * reviewed marks and generated result cache. Every tool is checked against the same [revision] as its evidence;
 * a subclass owns the snapshot and moves to a new revision with [applyRevision].
 */
abstract class ReviewState<S : ReviewSource> internal constructor(
    mode: String,
    cache: ReviewDiskCache?,
    private val markStore: ReviewedMarkStore?,
    private val summaryTree: (List<S>) -> ReviewSummaryTree,
    private val topicTree: (ReviewTopics) -> ReviewSummaryTree,
    private val messages: ReviewStateMessages,
) {
    private val disk = ReviewCacheSession(cache, mode)

    internal fun isCacheLoaded(context: Any): Boolean = disk.isLoaded(context)

    internal suspend fun preloadCache(context: Any) = disk.preload(context)

    internal fun closeCache() = disk.close()

    val reviewed = ReviewedFiles()

    fun setReviewed(
        node: SummaryNode,
        value: Boolean,
    ) {
        setReviewedPaths(node.files, value)
    }

    open fun setReviewedPaths(
        paths: List<String>,
        value: Boolean,
    ) {
        val keys = reviewed.set(paths, value)
        disk.saveReviewed(keys, value, markStore)
    }

    /** Saves marks finer than a file next to the file marks of this review; their [keys] must not collide with file keys. */
    internal fun saveMarks(
        keys: List<String>,
        value: Boolean,
    ) = disk.saveReviewed(keys, value, markStore)

    /** Every mark saved for this review, or null when it keeps none. */
    internal fun savedMarks(): Set<String>? = disk.savedMarks(markStore)

    /** Saves the topic summaries as last built, so a save during a Topics run does not rebuild their trees. */
    private fun persist() = disk.save(summaries, topics, topicLayer.builtSummaries, grouping, groupingLayer.builtSummaries)

    /** The files of the current snapshot. */
    abstract val snapshotFiles: List<S>

    /** Whether [path] is a file of the current snapshot. */
    protected open fun hasFile(path: String): Boolean = snapshotFiles.any { it.path == path }

    /** The snapshot source of [range], or why it cannot be shown. */
    protected abstract fun resolveSource(range: ReviewSourceRange): ReviewSourceBlock

    var revision = 0
        private set
    var refreshing = true
    private val cards = linkedMapOf<ReviewNoteKey, ReviewNote>()
    val notes: List<ReviewNote> get() = cards.values.toList()
    private val sourceCards = linkedMapOf<ReviewSourceRange, ReviewSourceBlock>()
    val sources: List<ReviewSourceBlock> get() = sourceCards.values.toList()

    /** The summary tree of this revision; summaries of unchanged subtrees survive snapshot changes. */
    var summaries = ReviewSummaries(summaryTree(emptyList()))
        private set

    /** The view pages on the canvas; show one with [show], which a subclass may extend. */
    internal val pages = CanvasPages()

    /** Whether the page of [key] is on the canvas. */
    internal fun isShown(key: CanvasTabKey): Boolean = key in pages

    /** Puts the page of [key] on the canvas; a subclass may also reset what the page shows, such as a failed count. */
    internal open fun show(key: CanvasTabKey) = pages.show(key)

    internal fun hide(key: CanvasTabKey) = pages.hide(key)

    /** The wall's files in the current snapshot, in the scope's order; files that left the snapshot drop out. */
    internal val wallFiles: List<S> get() =
        pages.wallScope?.paths?.let { paths ->
            val byPath = snapshotFiles.associateBy { it.path }
            paths.mapNotNull(byPath::get)
        } ?: snapshotFiles

    private val topicLayer = TopicLayer(disk, ReviewDiskCache.TOPICS, ReviewDiskCache.FILLED, topicTree, ::persist)
    val topics: ReviewTopics get() = topicLayer.topics
    val topicSummaries: ReviewSummaries get() = topicLayer.summaries

    /** Its tree is a topic tree under its own root, so a focus can tell which of the two trees it came from. */
    private val groupingLayer =
        TopicLayer(disk, ReviewDiskCache.GROUPING, ReviewDiskCache.GROUPING_FILLED, { topicTree(it).asGrouping() }, ::persist)
    val grouping: ReviewTopics get() = groupingLayer.topics
    val groupingSummaries: ReviewSummaries get() = groupingLayer.summaries

    /** The Atoms view's summaries, retained across snapshot changes for files still in the snapshot. */
    val atoms = ReviewAtoms()

    /** The Atoms view's active outline grouping and scope filter. */
    val atomsView = AtomViewState<S>()

    /** Disk cache for per-file atom summaries in this review mode; null in tests without disk storage. */
    internal val atomCache: AtomSummaryCache? = cache?.let { AtomSummaryCache(it, mode) }
    internal val atomTopicCache = cache?.let { AtomTopicCache(it, mode) }

    /** Saved LLM safety scans; null in tests without disk storage. */
    internal val safetyCache: SafetyResultCache? = cache?.let(::SafetyResultCache)

    /** Whether a scheduled pipeline can be skipped because it is complete or unavailable for this review. */
    internal open fun isDone(pipeline: ReviewPipeline): Boolean =
        when (pipeline) {
            ReviewPipeline.SUMMARIES -> summaries.complete
            ReviewPipeline.TOPICS -> topics.complete
            ReviewPipeline.TOPIC_SUMMARIES -> topicLayer.summarized
            ReviewPipeline.GROUPING -> grouping.complete
            ReviewPipeline.GROUPING_SUMMARIES -> groupingLayer.summarized
            ReviewPipeline.WALKTHROUGH -> true
            ReviewPipeline.ATOMS -> atoms.isCompleteFor(snapshotFiles)
        }

    /**
     * Moves to a new revision of [next]: drops the notes and source blocks of [changed] paths, keeps the summaries and
     * topics of unchanged files and restores those saved for [slot]. [reset] discards everything, as for a new request.
     */
    protected fun applyRevision(
        next: List<S>,
        slot: Any,
        reset: Boolean,
        changed: (String) -> Boolean,
    ) {
        cards.entries.removeIf { (_, note) -> reset || note.paths.any(changed) }
        sourceCards.entries.removeIf { (range, _) -> reset || changed(range.path) }
        // Keys hold paths and content hashes only, so unchanged files, parts and folders keep their summaries.
        val tree = summaryTree(next)
        summaries = if (reset) ReviewSummaries(tree) else summaries.retainedIn(tree)
        topicLayer.move(next, reset)
        groupingLayer.move(next, reset)
        // Saved entries are keyed by content, so the slot alone picks them; changed files simply miss their keys.
        disk.load(slot)
        if (reset) reviewed.reset(next)
        disk.restoreReviewed(reviewed, next, markStore)
        summaries = disk.restoreSummaries(ReviewDiskCache.SUMMARIES, summaries)
        topicLayer.restore()
        groupingLayer.restore()
        // The Atoms memos are keyed by file-list identity; drop them so they don't keep the previous snapshot alive.
        atoms.dropShown()
        atoms.retainPaths(next.mapTo(hashSetOf()) { it.path })
        atomsView.dropMemo()
        revision++
    }

    fun check(expected: Int) {
        if (refreshing) throw ToolInputException(messages.refreshing)
        if (expected != revision) throw ToolInputException(messages.changed)
    }

    /** Validates every note before adding any, so a rejected batch leaves the canvas unchanged. */
    fun addNotes(
        expected: Int,
        notes: List<ReviewNote>,
    ): List<ReviewNote> {
        check(expected)
        if (notes.isEmpty()) throw ToolInputException("Add at least one note.")
        val added =
            notes.mapIndexed { index, note ->
                val prefix = if (notes.size > 1) "Note ${index + 1}: " else ""
                if (note.paths.isEmpty() || note.paths.size > MAX_NOTE_PATHS) throw ToolInputException("$prefix${messages.notePaths}")
                note.paths.firstOrNull { !hasFile(it) }?.let { throw ToolInputException("$prefix${messages.unknownFile(it)}") }
                if (note.text.isBlank() || note.text.length > MAX_NOTE_CHARS) {
                    throw ToolInputException("${prefix}Use a note of 1–$MAX_NOTE_CHARS characters.")
                }
                if (note.symbol != null && (note.symbol.isBlank() || note.symbol.length > MAX_SYMBOL_CHARS)) {
                    throw ToolInputException("${prefix}Use a symbol of 1–$MAX_SYMBOL_CHARS characters.")
                }
                note.copy(paths = note.paths.distinct().sorted(), text = note.text.trim(), symbol = note.symbol?.trim())
            }
        if ((cards.keys + added.map { it.key }).toSet().size > MAX_NOTES) {
            throw ToolInputException("The canvas has reached its $MAX_NOTES-note limit.")
        }
        added.forEach { cards[it.key] = it }
        return added
    }

    fun removeNote(
        paths: List<String>,
        symbol: String? = null,
    ) {
        cards.remove(ReviewNoteKey(paths.distinct().sorted(), symbol))
    }

    fun showSource(
        expected: Int,
        range: ReviewSourceRange,
    ): ReviewSourceBlock {
        check(expected)
        val block = resolveSource(range)
        if (block.range !in sourceCards && sourceCards.size >= MAX_SOURCES) {
            throw ToolInputException("The canvas has reached its $MAX_SOURCES-source-block limit.")
        }
        sourceCards[block.range] = block
        return block
    }

    /** Empties the canvas; summaries and topics are kept for when their cards are shown again. */
    open fun clearNotes() {
        cards.clear()
        sourceCards.clear()
        pages.clear()
    }

    /** Starts /summaries: an incomplete tree is continued, a complete one is written again. */
    fun startSummaries(expected: Int): ReviewSummaries {
        check(expected)
        if (summaries.complete) clearSummaries()
        if (pages.visibleSummaryPages.isEmpty()) show(CanvasTabKey.SummarySplit)
        return summaries
    }

    fun summarize(
        expected: Int,
        entries: Map<Int, Summary>,
    ): ReviewSummaries = commitSummaries(expected, ReviewSummaryTarget.ORDINARY, listOf(entries), reuseSingleChildren = true)

    fun clearSummaries() {
        summaries = ReviewSummaries(summaries.tree)
        disk.forget(ReviewDiskCache.SUMMARIES)
        persist()
    }

    /** Starts /topics: an incomplete result is continued, a complete one is generated again. */
    fun startTopics(): ReviewTopics {
        topicLayer.start(snapshotFiles)
        if (pages.visibleTopicPages.isEmpty()) show(CanvasTabKey.TopicPage.HIERARCHY)
        return topics
    }

    fun assignTopic(
        expected: Int,
        path: String,
        label: String,
    ): ReviewTopics {
        check(expected)
        return topicLayer.assign(path, label)
    }

    /** Seeds the topic tree with the summaries of the same files and parts before the missing ones are written. */
    fun startTopicSummaries(expected: Int): ReviewSummaries {
        check(expected)
        return topicLayer.seed(summaries)
    }

    /** Saves topic summaries and shares the file and part summaries among them with the ordinary Summaries tree. */
    fun summarizeTopics(
        expected: Int,
        entries: Map<Int, Summary>,
    ): ReviewSummaries = commitSummaries(expected, ReviewSummaryTarget.TOPICS, listOf(entries), reuseSingleChildren = true)

    /** Starts /grouping: an incomplete result is continued, a complete one is generated again. */
    fun startGrouping(): ReviewTopics {
        groupingLayer.start(snapshotFiles)
        if (pages.visibleGroupingPages.isEmpty()) show(CanvasTabKey.GroupingPage.HIERARCHY)
        return grouping
    }

    fun assignGrouping(
        expected: Int,
        path: String,
        label: String,
    ): ReviewTopics {
        check(expected)
        return groupingLayer.assign(path, label)
    }

    /** Seeds the grouping tree with the summaries of the same files and parts before the missing ones are written. */
    fun startGroupingSummaries(expected: Int): ReviewSummaries {
        check(expected)
        return groupingLayer.seed(summaries)
    }

    /** Saves grouping summaries and shares the file and part summaries among them with the ordinary Summaries tree. */
    fun summarizeGrouping(
        expected: Int,
        entries: Map<Int, Summary>,
    ): ReviewSummaries = commitSummaries(expected, ReviewSummaryTarget.GROUPING, listOf(entries), reuseSingleChildren = true)

    /** Binds a targeted run's saves to the active review at launch. Called on the EDT, along with its callbacks. */
    internal fun scopedSummarySave(
        target: ReviewSummaryTarget,
        isClosed: () -> Boolean = { false },
        onSaved: () -> Unit = {},
    ): ScopedSummarySave {
        val expected = revision
        return save@{ updated, ids ->
            if (isClosed() || refreshing || expected != revision) return@save
            val batches = targetedEntries(summariesFor(target), updated, ids)
            if (batches.isNotEmpty()) {
                commitSummaries(expected, target, batches, reuseSingleChildren = false)
            }
            onSaved()
        }
    }

    private fun summariesFor(target: ReviewSummaryTarget): ReviewSummaries =
        when (target) {
            ReviewSummaryTarget.ORDINARY -> summaries
            ReviewSummaryTarget.TOPICS -> topicSummaries
            ReviewSummaryTarget.GROUPING -> groupingSummaries
        }

    private fun commitSummaries(
        expected: Int,
        target: ReviewSummaryTarget,
        batches: List<Map<Int, Summary>>,
        reuseSingleChildren: Boolean,
    ): ReviewSummaries {
        check(expected)
        val updated =
            batches.fold(summariesFor(target)) { current, entries ->
                current.summarize(entries, reuseSingleChildren)
            }
        when (target) {
            ReviewSummaryTarget.ORDINARY -> summaries = updated
            ReviewSummaryTarget.TOPICS -> topicLayer.summaries = updated
            ReviewSummaryTarget.GROUPING -> groupingLayer.summaries = updated
        }
        if (target != ReviewSummaryTarget.ORDINARY) shareTopicFilesIntoSummaries(updated)
        persist()
        return updated
    }

    private fun shareTopicFilesIntoSummaries(sourceSummaries: ReviewSummaries) {
        val topicNodes = sourceSummaries.tree.nodes
        val files = HashMap<String, Summary>()
        val parts = HashMap<String, Summary>()
        for (node in topicNodes) {
            val text = sourceSummaries.summary(node.id) ?: continue
            when (node.kind) {
                SummaryKind.FILE -> files[node.path] = text
                SummaryKind.CHUNK -> parts[node.key] = text
                else -> {}
            }
        }
        val cachedKeys = topicNodes.filter { it.id in sourceSummaries.cachedIds }.mapTo(hashSetOf()) { it.key }
        val cachedFiles =
            topicNodes
                .filter { it.kind == SummaryKind.FILE && it.id in sourceSummaries.cachedIds }
                .mapTo(hashSetOf()) { it.path }
        summaries =
            shareInto(summaries, cached = { node ->
                if (node.kind == SummaryKind.FILE) node.path in cachedFiles else node.key in cachedKeys
            }) { node ->
                when (node.kind) {
                    SummaryKind.FILE -> files[node.path]
                    SummaryKind.CHUNK -> parts[node.key]
                    else -> null
                }
            }
    }

    private companion object {
        const val MAX_NOTES = 200
        const val MAX_SOURCES = 30
    }
}

/**
 * Adds the [shared] texts to the missing nodes of [target]. A node with children is added only when all of them are
 * summarized or added too, so the bottom-up rule holds; batches go children first.
 */
internal fun shareInto(
    target: ReviewSummaries,
    cached: (SummaryNode) -> Boolean = { false },
    shared: (SummaryNode) -> Summary?,
): ReviewSummaries {
    val tree = target.tree
    val added = LinkedHashMap<Int, Summary>()
    // Pre-order: walking backwards visits children before their parents.
    for (node in tree.nodes.asReversed()) {
        if (target.text(node.id) != null) continue
        val text = shared(node) ?: continue
        if (node.children.all { target.text(it) != null || it in added }) added[node.id] = text
    }
    var result = target
    added.entries.chunked(ReviewSummaries.MAX_PER_CALL).forEach { batch ->
        val entries = batch.associate { it.key to it.value }
        result = result.share(entries, entries.keys.filterTo(hashSetOf()) { cached(tree[it]) })
    }
    return result
}
