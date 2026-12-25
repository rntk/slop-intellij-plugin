package dev.insight.review

import dev.insight.model.ReviewSource

/**
 * Which rows the Tree board shows and which files its actions reach, kept out of Swing: focus on a file's links,
 * Show only unviewed, folding (separate while focused, so leaving focus restores the reader's folds), the cursor's
 * fallback when its row disappears, and the files a folder's Viewed action marks. The panel paints [board] and calls
 * [rebuild] after a change.
 */
internal class TreeBoardScope(
    private val chart: ReviewLineChart,
    collapsed: Set<String> = emptySet(),
    showOnlyUnviewed: Boolean = false,
    viewed: Set<String> = emptySet(),
    focusFiles: Set<String>? = null,
    /** Sibling file order while the topic or group cards are shown; read on every rebuild. */
    private val fileOrder: () -> Map<String, Int> = { emptyMap() },
) {
    /** A fold change: the cursor row to keep, which is the folded directory when the cursor was beneath it. */
    data class FoldChange(
        val cursor: String?,
    )

    /** Folded directories outside focus, kept for the reader. */
    var collapsed: Set<String> = collapsed
        private set
    private var focusCollapsed: Set<String> = emptySet()

    /** The focused file and its linked files, or null outside focus. */
    var focusFiles: Set<String>? = focusFiles
        private set
    val focused: Boolean get() = focusFiles != null
    val activeCollapsed: Set<String> get() = if (focused) focusCollapsed else collapsed

    var showOnlyUnviewed: Boolean = showOnlyUnviewed
        private set
    var viewed: Set<String> = viewed
        private set
    private val viewedDirectories = HashMap<String, Boolean>()

    /** The chart's files that have a row of their own. */
    private val chartFiles: Set<String> by lazy {
        chart.files(chart.root.path).mapNotNullTo(HashSet()) { it.path.takeIf { path -> chart.entry(path) != null } }
    }

    private fun scopeFiles(): Set<String>? = if (showOnlyUnviewed) (focusFiles ?: chartFiles) - viewed else focusFiles

    /** The files [board] keeps, or null when it keeps every file. */
    var visibleFiles: Set<String>? = scopeFiles()
        private set

    private var built: ReviewTreeBoard? = null

    /** Built on first use, so [fileOrder] may read state its owner initializes later. */
    val board: ReviewTreeBoard get() = built ?: build().also { built = it }

    private fun build() = ReviewTreeBoard(chart, activeCollapsed, visibleFiles, fileOrder(), summarizeFilteredFiles = showOnlyUnviewed)

    /** The board with every folder unfolded, for measuring the widest row. */
    fun unfoldedBoard(): ReviewTreeBoard = ReviewTreeBoard(chart, visibleFiles = visibleFiles, summarizeFilteredFiles = showOnlyUnviewed)

    /** Rebuilds [board] from the current state; true when the shown files changed. */
    fun rebuild(): Boolean {
        val previous = visibleFiles
        visibleFiles = scopeFiles()
        val scopeChanged = previous != visibleFiles
        if (scopeChanged) viewedDirectories.clear()
        built = build()
        return scopeChanged
    }

    /** Enters focus on [files] with every folder unfolded, or leaves focus with null; call [rebuild] after. */
    fun focus(files: Set<String>?) {
        focusFiles = files
        focusCollapsed = emptySet()
    }

    fun showOnlyUnviewed(enabled: Boolean) {
        showOnlyUnviewed = enabled
    }

    /** Takes the current viewed marks; true when the shown rows depend on them and [rebuild] is needed. */
    fun viewed(paths: Set<String>): Boolean {
        if (paths == viewed) return false
        viewed = paths
        viewedDirectories.clear()
        return showOnlyUnviewed
    }

    /**
     * The row index for [path]. Without unviewed filtering a vanished row falls back to the first row; with it, the
     * nearest shown ancestor takes the cursor, since marking a file viewed removes its row.
     */
    fun cursorIndexFor(path: String?): Int {
        if (path == null) return -1
        var index = board.indexOf(path)
        if (showOnlyUnviewed) {
            var ancestor: String = path
            while (index < 0 && '/' in ancestor) {
                ancestor = ancestor.substringBeforeLast('/')
                index = board.indexOf(ancestor)
            }
        }
        return if (index >= 0 || board.nodes.isEmpty()) index else 0
    }

    /** Folds or unfolds [path]; null when it is not a foldable row. */
    fun toggleCollapsed(
        path: String,
        cursor: String?,
    ): FoldChange? {
        val node = board.nodes.getOrNull(board.indexOf(path)) ?: return null
        if (!node.collapsible) return null
        val next = if (node.collapsed) cursor else board.cursorAfterCollapse(cursor, path)
        setActiveCollapsed(if (path in activeCollapsed) activeCollapsed - path else activeCollapsed + path)
        return FoldChange(next)
    }

    /**
     * Folds every directory, moving the cursor to its top-level directory. With unviewed filtering, folds of directories
     * that are hidden now are kept so they stay folded once their files show again.
     */
    fun foldAll(cursor: String?): FoldChange? {
        val all = board.allCollapsiblePaths()
        val next = if (showOnlyUnviewed) all + (activeCollapsed - chart.root.path) else all
        if (next == activeCollapsed) return null
        val nextCursor =
            cursor?.let { path ->
                all.firstOrNull { path == it || (it.isNotEmpty() && ReviewLineChart.isBeneath(path, it)) } ?: path
            }
        setActiveCollapsed(next)
        return FoldChange(nextCursor)
    }

    fun unfoldAll(cursor: String?): FoldChange? {
        if (activeCollapsed.isEmpty()) return null
        setActiveCollapsed(emptySet())
        return FoldChange(cursor)
    }

    private fun setActiveCollapsed(paths: Set<String>) {
        if (focused) focusCollapsed = paths else collapsed = paths
    }

    /**
     * The files a Viewed action on [entry] marks: the file itself, or every file of the folder within focus, including
     * those beneath folded directories and those hidden because they are already viewed.
     */
    fun viewedTargets(entry: ReviewLineChart.Entry): List<String> = if (!entry.directory) listOf(entry.path) else folderFiles(entry.path)

    private fun folderFiles(folder: String): List<String> {
        val focus = focusFiles
        return chart.files(folder).mapNotNull { source ->
            source.path.takeIf { it in chartFiles && (focus == null || it in focus) }
        }
    }

    /**
     * Whether [entry] shows as viewed. A folder is viewed when all its [viewedTargets] are; with unviewed filtering every
     * shown folder still holds an unviewed file, so it is not.
     */
    fun isViewed(entry: ReviewLineChart.Entry): Boolean =
        if (!entry.directory) {
            entry.path in viewed
        } else if (viewed.isEmpty() || showOnlyUnviewed) {
            false
        } else {
            viewedDirectories.getOrPut(entry.path) {
                val paths = folderFiles(entry.path)
                paths.isNotEmpty() && paths.all { it in viewed }
            }
        }

    /** Whether unviewed filtering left no file to show. */
    val noUnviewedFiles: Boolean get() =
        showOnlyUnviewed &&
            board.nodes
                .first()
                .entry.files == 0

    /** How many of [files] have no row for a reason other than a fold, such as the current tab or unviewed filtering. */
    fun hiddenOutsideFolds(files: Collection<String>): Int =
        files.count { path ->
            board.indexOf(path) < 0 &&
                activeCollapsed.none { folded ->
                    path == folded || (folded.isNotEmpty() && ReviewLineChart.isBeneath(path, folded))
                }
        }

    /** The files of [path] that the board shows. */
    fun visibleSources(path: String): List<ReviewSource> = chart.files(path).filter { visibleFiles?.contains(it.path) ?: true }
}
