package dev.insight.review

import dev.insight.agent.ToolInputException
import dev.insight.review.atoms.AtomSummaryCache
import dev.insight.review.atoms.AtomTopicCache
import dev.insight.review.wall.WallScope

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
 * Summaries over the tree of a topic assignment. The tree covers the whole review, so [follow] only notes the new topics
 * and the next read of [value] rebuilds it once, however many files were assigned in between. EDT only.
 */
internal class TopicTreeSummaries(
    topics: ReviewTopics,
    private val tree: (ReviewTopics) -> ReviewSummaryTree,
) {
    private var pending: ReviewTopics? = null

    /** The last built value, possibly over the tree of earlier topics. */
    var built = ReviewSummaries(tree(topics))
        private set

    var value: ReviewSummaries
        get() {
            build()
            return built
        }
        set(next) {
            built = next
            pending = null
        }

    fun follow(topics: ReviewTopics) {
        pending = topics
    }

    /** Moves to the followed topics now, as at the end of a run, so summaries passed up to new topics can be saved. */
    fun build() {
        pending?.let {
            built = built.retainedIn(tree(it))
            pending = null
        }
    }
}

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

    fun setReviewedPaths(
        paths: List<String>,
        value: Boolean,
    ) {
        val keys = reviewed.set(paths, value)
        disk.saveReviewed(keys, value, markStore)
    }

    /** The grouping reading tree: a topic tree under its own root, so a focus can tell which of the two trees it came from. */
    private fun groupingTree(topics: ReviewTopics): ReviewSummaryTree = topicTree(topics).asGrouping()

    /** Saves the topic summaries as last built, so a save during a Topics run does not rebuild their trees. */
    private fun persist() = disk.save(summaries, topics, topicTreeSummaries.built, grouping, groupingTreeSummaries.built)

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

    /** The view pages on the canvas, in the order they were opened; the Wall shows while [wallScope] is set. */
    private val shownPages = linkedSetOf<CanvasTabKey>()

    /** Whether the page of [key] is on the canvas. */
    internal fun isShown(key: CanvasTabKey): Boolean = key in shownPages

    /** Puts the page of [key] on the canvas; a subclass may also reset what the page shows, such as a failed count. */
    internal open fun show(key: CanvasTabKey) {
        shownPages += key
    }

    internal fun hide(key: CanvasTabKey) {
        shownPages -= key
    }

    internal val visibleSummaryPages: Set<CanvasTabKey.SummaryPage> get() = visiblePagesOf(CanvasTabKey.SummaryPage::class.java)

    internal val visibleTopicPages: Set<CanvasTabKey.TopicPage> get() = visiblePagesOf(CanvasTabKey.TopicPage::class.java)

    internal val visibleDeepTopicsPages: Set<CanvasTabKey.DeepTopicsPage> get() = visiblePagesOf(CanvasTabKey.DeepTopicsPage::class.java)

    internal val visibleGroupingPages: Set<CanvasTabKey.GroupingPage> get() = visiblePagesOf(CanvasTabKey.GroupingPage::class.java)

    internal val visibleChartPages: Set<CanvasTabKey.ChartPage> get() = visiblePagesOf(CanvasTabKey.ChartPage::class.java)

    internal val visibleCodeWordPages: Set<CanvasTabKey.CodeWordPage> get() = visiblePagesOf(CanvasTabKey.CodeWordPage::class.java)

    internal val visibleMetricPages: Set<CanvasTabKey.MetricPage> get() = visiblePagesOf(CanvasTabKey.MetricPage::class.java)

    internal fun <K : CanvasTabKey> visiblePagesOf(type: Class<K>): Set<K> =
        shownPages.mapNotNullTo(linkedSetOf()) { if (type.isInstance(it)) type.cast(it) else null }

    /** The scope of the wall while it is on the canvas; see [wallFiles]. */
    var wallScope: WallScope? = null
        private set

    fun showWall(scope: WallScope) {
        wallScope = scope
    }

    /** The wall's files in the current snapshot, in the scope's order; files that left the snapshot drop out. */
    internal val wallFiles: List<S> get() =
        wallScope?.paths?.let { paths ->
            val byPath = snapshotFiles.associateBy { it.path }
            paths.mapNotNull(byPath::get)
        } ?: snapshotFiles

    var topics = ReviewTopics(emptyList())
        private set
    private val topicTreeSummaries = TopicTreeSummaries(topics, topicTree)
    var topicSummaries: ReviewSummaries by topicTreeSummaries::value
        private set
    var grouping = ReviewTopics(emptyList())
        private set
    private val groupingTreeSummaries = TopicTreeSummaries(grouping, ::groupingTree)
    var groupingSummaries: ReviewSummaries by groupingTreeSummaries::value
        private set

    /** The Atoms view's summaries, retained across snapshot changes for files still in the snapshot. */
    val atoms = ReviewAtoms()

    /** The Atoms view's active outline grouping and scope filter. */
    val atomsView = AtomViewState<S>()

    /** Disk cache for per-file atom summaries in this review mode; null in tests without disk storage. */
    internal val atomCache: AtomSummaryCache? = cache?.let { AtomSummaryCache(it, mode) }
    internal val atomTopicCache = cache?.let { AtomTopicCache(it, mode) }

    /** Whether a scheduled pipeline can be skipped because it is complete or unavailable for this review. */
    internal open fun isDone(pipeline: ReviewPipeline): Boolean =
        when (pipeline) {
            ReviewPipeline.SUMMARIES -> summaries.complete
            ReviewPipeline.TOPICS -> topics.complete
            ReviewPipeline.TOPIC_SUMMARIES -> topics.labels.isEmpty() || topicSummaries.complete
            ReviewPipeline.GROUPING -> grouping.complete
            ReviewPipeline.GROUPING_SUMMARIES -> grouping.labels.isEmpty() || groupingSummaries.complete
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
        topics = if (reset) ReviewTopics(next) else topics.retainedIn(next)
        val topicSummaryTree = topicTree(topics)
        topicSummaries = if (reset) ReviewSummaries(topicSummaryTree) else topicSummaries.retainedIn(topicSummaryTree)
        grouping = if (reset) ReviewTopics(next) else grouping.retainedIn(next)
        val groupingSummaryTree = groupingTree(grouping)
        groupingSummaries = if (reset) ReviewSummaries(groupingSummaryTree) else groupingSummaries.retainedIn(groupingSummaryTree)
        // Saved entries are keyed by content, so the slot alone picks them; changed files simply miss their keys.
        disk.load(slot)
        if (reset) reviewed.reset(next)
        disk.restoreReviewed(reviewed, next, markStore)
        summaries = disk.restoreSummaries(ReviewDiskCache.SUMMARIES, summaries)
        topics = disk.restoreTopics(topics)
        topicSummaries = disk.restoreSummaries(ReviewDiskCache.FILLED, topicSummaries.retainedIn(topicTree(topics)))
        grouping = disk.restoreGrouping(grouping)
        groupingSummaries = disk.restoreSummaries(ReviewDiskCache.GROUPING_FILLED, groupingSummaries.retainedIn(groupingTree(grouping)))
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

    fun addNote(
        expected: Int,
        paths: List<String>,
        text: String,
    ): ReviewNote = addNotes(expected, listOf(ReviewNote(paths, text))).single()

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

    fun removeSource(range: ReviewSourceRange) {
        sourceCards.remove(range)
    }

    /** Empties the canvas; summaries and topics are kept for when their cards are shown again. */
    open fun clearNotes() {
        cards.clear()
        sourceCards.clear()
        shownPages.clear()
        wallScope = null
    }

    /** Starts /summaries: an incomplete tree is continued, a complete one is written again. */
    fun startSummaries(expected: Int): ReviewSummaries {
        check(expected)
        if (summaries.complete) clearSummaries()
        if (visibleSummaryPages.isEmpty()) show(CanvasTabKey.SummarySplit)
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
        if (topics.complete) {
            topics = ReviewTopics(snapshotFiles)
            topicSummaries = ReviewSummaries(topicTree(topics))
            disk.forget(ReviewDiskCache.TOPICS, ReviewDiskCache.FILLED)
            persist()
        }
        if (visibleTopicPages.isEmpty()) show(CanvasTabKey.TopicPage.HIERARCHY)
        return topics
    }

    fun assignTopic(
        expected: Int,
        path: String,
        label: String,
    ): ReviewTopics {
        check(expected)
        val previous = topics
        return previous.assign(path, label).also {
            topics = it
            topicTreeSummaries.follow(it)
            disk.saveAssignment(ReviewDiskCache.TOPICS, previous, it, path)
            if (it.complete) {
                topicTreeSummaries.build()
                persist()
            }
        }
    }

    /** Seeds the topic tree with the summaries of the same files and parts before the missing ones are written. */
    fun startTopicSummaries(expected: Int): ReviewSummaries {
        check(expected)
        topicSummaries = seedTopicSummaries(topicSummaries, summaries)
        persist()
        return topicSummaries
    }

    /** Saves topic summaries and shares the file and part summaries among them with the ordinary Summaries tree. */
    fun summarizeTopics(
        expected: Int,
        entries: Map<Int, Summary>,
    ): ReviewSummaries = commitSummaries(expected, ReviewSummaryTarget.TOPICS, listOf(entries), reuseSingleChildren = true)

    /** Starts /grouping: an incomplete result is continued, a complete one is generated again. */
    fun startGrouping(): ReviewTopics {
        if (grouping.complete) {
            grouping = ReviewTopics(snapshotFiles)
            groupingSummaries = ReviewSummaries(groupingTree(grouping))
            disk.forget(ReviewDiskCache.GROUPING, ReviewDiskCache.GROUPING_FILLED)
            persist()
        }
        if (visibleGroupingPages.isEmpty()) show(CanvasTabKey.GroupingPage.HIERARCHY)
        return grouping
    }

    fun assignGrouping(
        expected: Int,
        path: String,
        label: String,
    ): ReviewTopics {
        check(expected)
        val previous = grouping
        return previous.assign(path, label).also {
            grouping = it
            groupingTreeSummaries.follow(it)
            disk.saveAssignment(ReviewDiskCache.GROUPING, previous, it, path)
            if (it.complete) {
                groupingTreeSummaries.build()
                persist()
            }
        }
    }

    /** Seeds the grouping tree with the summaries of the same files and parts before the missing ones are written. */
    fun startGroupingSummaries(expected: Int): ReviewSummaries {
        check(expected)
        groupingSummaries = seedTopicSummaries(groupingSummaries, summaries)
        persist()
        return groupingSummaries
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
            ReviewSummaryTarget.TOPICS -> topicSummaries = updated
            ReviewSummaryTarget.GROUPING -> groupingSummaries = updated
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
