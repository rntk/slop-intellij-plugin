package dev.insight.review.wall

import dev.insight.review.WallBlock

/*
 * Which of a wall's files are loaded onto it, and which blocks it shows, as plain functions of the wall's content and its previous
 * state, so [WallView.show] only applies the result to its views.
 */

/** The paths a wall lists from [allPaths]: all of them, or only the unviewed ones when [onlyUnviewed]. */
internal fun wallListedPaths(
    allPaths: List<String>,
    onlyUnviewed: Boolean,
    isViewed: (String) -> Boolean,
): List<String> = if (onlyUnviewed) allPaths.filterNot(isViewed) else allPaths

/**
 * The paths loaded after a wall that listed [previousAll], had [loaded] loaded and [shownCount] blocks shown, receives [incoming].
 * A new scope, or a first non-empty content, starts over with the first [chunk] paths; a wall that had every file loaded keeps
 * loading every file while they fit in a [chunk]; otherwise [loaded] is kept, minus paths no longer listed.
 */
internal fun wallLoadedPaths(
    incoming: List<String>,
    previousAll: List<String>,
    loaded: Set<String>,
    shownCount: Int,
    scopeChanged: Boolean,
    chunk: Int,
): LinkedHashSet<String> {
    val wasEmpty = previousAll.isEmpty() && shownCount == 0
    val hadAllLoaded = previousAll.isNotEmpty() && loaded.size >= previousAll.size && shownCount == previousAll.size
    val incomingSet = incoming.toSet()
    val next = if (scopeChanged) LinkedHashSet() else loaded.filterTo(LinkedHashSet()) { it in incomingSet }
    when {
        scopeChanged || (wasEmpty && incoming.isNotEmpty()) -> next += selectInitialWallPaths(incoming, chunk)
        hadAllLoaded && incoming.size <= chunk -> next += incoming
        next.isEmpty() && incoming.isNotEmpty() -> next += selectInitialWallPaths(incoming, chunk)
    }
    return next
}

/**
 * The blocks a wall shows for its [listed] paths that are [loaded], in order, from [content]. Paths in [expandedLinePaths] show
 * all their lines; [expansions] caches each such path's raw block and its expansion, so an unchanged block isn't expanded again.
 */
internal fun wallShownBlocks(
    content: WallContent,
    listed: List<String>,
    loaded: Set<String>,
    expandedLinePaths: Set<String>,
    expansions: MutableMap<String, Pair<WallBlock, WallBlock>>,
): List<WallBlock> {
    val byPath = if (content.blockFor == null) content.blocks.associateBy { it.path } else emptyMap()
    return listed.filter { it in loaded }.mapNotNull { path ->
        val raw = content.blockFor?.invoke(path) ?: byPath[path] ?: return@mapNotNull null
        if (path in expandedLinePaths && raw.loadMore != null) {
            val cached = expansions[path]
            if (cached != null && cached.first == raw) {
                cached.second
            } else {
                wallLoadMoreLines(raw).also { expansions[path] = raw to it }
            }
        } else {
            raw
        }
    }
}
