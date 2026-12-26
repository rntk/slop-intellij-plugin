package dev.insight.review.wall

import dev.insight.review.WallBlock
import dev.insight.review.WallScope

/** What changed when a [WallContentState] received new content. */
internal class WallContentUpdate(
    /** The paths the wall lists now, and those it listed before. */
    val listed: List<String>,
    val previouslyListed: List<String>,
    /** Every path of the content, listed or filtered out. */
    val all: Set<String>,
    val scopeChanged: Boolean,
    val wasEmpty: Boolean,
) {
    val listedSet: Set<String> = listed.toSet()
}

/**
 * Which files a wall holds: the content it was given last, the paths of that it lists, those loaded onto it a [chunk] at a time,
 * and the blocks shown for them. A filtered-out file stays known as loaded, so it returns when the filter lets it.
 */
internal class WallContentState(
    private val chunk: Int,
) {
    var content: WallContent? = null
        private set
    private var scope: WallScope? = null

    /** Every path the wall lists, loaded or not. */
    var listed: List<String> = emptyList()
        private set
    private val loaded = linkedSetOf<String>()
    private val hiddenLoaded = mutableSetOf<String>()

    /** The blocks on the wall, including those of filtered-out files that are still leaving it. */
    var shown: List<WallBlock> = emptyList()
        private set

    /** How many listed files have a block. */
    var listedShownCount = 0
        private set
    val remainingCount: Int get() = (listed.size - listedShownCount).coerceAtLeast(0)

    /** Files loaded before a filter took them off the wall. */
    val hiddenLoadedPaths: Set<String> get() = hiddenLoaded

    /** Paths whose remaining cut lines have been materialized on demand. */
    private val expandedLinePaths = mutableSetOf<String>()
    private val expandedLineBlocks = mutableMapOf<String, Pair<WallBlock, WallBlock>>()

    fun isLoaded(path: String): Boolean = path in loaded

    /** Takes in [incoming] and works out which files are loaded; [blocks], [list] and [show] then follow it. */
    fun receive(
        incoming: WallContent,
        onlyUnviewed: Boolean,
        isViewed: (String) -> Boolean,
    ): WallContentUpdate {
        content = incoming
        val update =
            WallContentUpdate(
                listed = wallListedPaths(incoming.allPaths, onlyUnviewed, isViewed),
                previouslyListed = listed,
                all = incoming.allPaths.toSet(),
                scopeChanged = incoming.scope != scope,
                wasEmpty = listed.isEmpty() && shown.isEmpty(),
            )
        if (update.scopeChanged) hiddenLoaded.clear()
        hiddenLoaded.retainAll(update.all)
        val next = wallLoadedPaths(update.listed, listed, loaded, listedShownCount, update.scopeChanged, chunk)
        if (onlyUnviewed) hiddenLoaded += loaded.filter { it in update.all && it !in update.listedSet }
        next += hiddenLoaded.filter { it in update.listedSet }
        hiddenLoaded.removeAll(update.listedSet)
        if (update.scopeChanged) {
            expandedLinePaths.clear()
            expandedLineBlocks.clear()
        } else {
            expandedLinePaths.retainAll(update.all)
            expandedLineBlocks.keys.retainAll(update.all)
        }
        loaded.clear()
        loaded.addAll(next)
        return update
    }

    /** The blocks of the loaded files [update] lists, with their extra lines where the reader asked for those. */
    fun blocks(update: WallContentUpdate): List<WallBlock> =
        content?.let { wallShownBlocks(it, update.listed, loaded, expandedLinePaths, expandedLineBlocks) }.orEmpty()

    /** Lists the files of [update], of which [shownCount] have a block. */
    fun list(
        update: WallContentUpdate,
        shownCount: Int,
    ) {
        listed = update.listed
        listedShownCount = shownCount
    }

    fun show(blocks: List<WallBlock>) {
        scope = content?.scope
        shown = blocks
    }

    /** Loads the next [count] listed files, returning how many there were. */
    fun loadNext(count: Int): Int {
        val next = selectNextWallPaths(listed, loaded, count)
        loaded.addAll(next)
        return next.size
    }

    /** Loads [path]; false when it already was. */
    fun load(path: String): Boolean = loaded.add(path)

    /** Fills the first chunk again from every file of the content, as after a filter that had left fewer. */
    fun refill() {
        val all = content?.allPaths.orEmpty()
        val needed = (minOf(chunk, all.size) - loaded.size).coerceAtLeast(0)
        if (needed > 0) loaded.addAll(selectNextWallPaths(all, loaded, needed))
    }

    /** Has the block at [path] show its cut lines from the next [blocks] on; false when it has none left to load. */
    fun expandLines(path: String): Boolean {
        val current = shown.firstOrNull { it.path == path } ?: return false
        if (current.loadMore == null) return false
        val expanded =
            expandedLineBlocks[path]?.takeIf { it.first == current }?.second
                ?: wallLoadMoreLines(current).also { expandedLineBlocks[path] = current to it }
        if (expanded == current) return false
        expandedLinePaths += path
        return true
    }
}
