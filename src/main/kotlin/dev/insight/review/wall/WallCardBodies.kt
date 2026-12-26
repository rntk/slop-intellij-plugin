package dev.insight.review.wall

/** How much of each card's body a wall shows, by path and kept across rebuilds: whole, compact and scrolled, or folded away. */
internal class WallCardBodies {
    private val caps = mutableMapOf<String, Int>()
    private val expanded = mutableSetOf<String>()
    private val foldedPaths = mutableSetOf<String>()

    /** Compact blocks by path, with the height (at 100%) each is capped at. */
    val compact: Map<String, Int> get() = caps

    /** Blocks the skim column shows as their header alone. */
    val folded: Set<String> get() = foldedPaths

    /** How far (at 100%) each compact block's body is scrolled. */
    val scrolls = mutableMapOf<String, Int>()

    /** Horizontal body offsets at 100%, independent of the fixed headers. */
    val horizontalScrolls = mutableMapOf<String, Int>()

    fun clear() {
        caps.clear()
        expanded.clear()
        scrolls.clear()
        horizontalScrolls.clear()
        foldedPaths.clear()
    }

    fun retain(paths: Set<String>) {
        foldedPaths.retainAll(paths)
        caps.keys.retainAll(paths)
        expanded.retainAll(paths)
        scrolls.keys.retainAll(paths)
        horizontalScrolls.keys.retainAll(paths)
    }

    /** Whether the reader turned compact off for [path], which a pack must not make compact again. */
    fun isExpanded(path: String): Boolean = path in expanded

    /** Makes a card joining the wall compact when its [contentHeight] exceeds [cap], unless it already has a cap or was expanded. */
    fun capJoined(
        path: String,
        contentHeight: Int,
        cap: Int,
    ) {
        if (path !in caps && path !in expanded && contentHeight > cap) caps[path] = cap
    }

    /** Makes a card compact or whole for a pack with [cap], keeping its scroll inside the new cap, unless the reader expanded it. */
    fun fit(
        path: String,
        contentHeight: Int,
        cap: Int,
    ) {
        if (path in expanded) return
        if (contentHeight > cap) {
            caps[path] = cap
            scrolls[path]?.let { scrolls[path] = wallBodyScroll(it, 0, contentHeight, cap) }
        } else {
            caps.remove(path)
            scrolls.remove(path)
        }
    }

    /** Turns compact off for [path] at the reader's wish; false when it was not compact. */
    fun expand(path: String): Boolean {
        if (caps.remove(path) == null) return false
        expanded += path
        return true
    }

    /** Turns compact on for [path] at the reader's wish, from the top of its body. */
    fun compact(
        path: String,
        cap: Int,
    ) {
        caps[path] = cap
        expanded -= path
        scrolls.remove(path)
    }

    /** Scrolls the body at [path] to [offset] at its left edge. */
    fun reveal(
        path: String,
        offset: Int,
    ) {
        scrolls[path] = offset
        horizontalScrolls.remove(path)
    }

    fun toggleFold(path: String) {
        if (!foldedPaths.remove(path)) foldedPaths += path
    }

    /** Folds every one of [paths], or unfolds all when each is folded already. */
    fun toggleFoldAll(paths: List<String>) {
        if (foldedPaths.containsAll(paths)) foldedPaths.clear() else foldedPaths.addAll(paths)
    }

    fun unfold(paths: Collection<String>) {
        foldedPaths.removeAll(paths.toSet())
    }

    /** Unfolds [path]; false when it was not folded. */
    fun unfold(path: String): Boolean = foldedPaths.remove(path)
}
