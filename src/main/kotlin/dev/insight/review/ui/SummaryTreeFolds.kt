package dev.insight.review.ui

/** Whether folding does anything to this node: a branch hides its children, a file leaf its source or diff. */
internal val SummaryLinkNode.expandable: Boolean get() = file || children.isNotEmpty()

/** Which parts of [root] are unfolded: the reader's level and their folds beyond it, kept in [state] across cards. */
internal class SummaryTreeFolds(
    private val root: SummaryLinkNode,
    private val state: ChangeSummariesViewState,
) {
    /** The nodes with children, each with its depth. */
    private val branches: List<Pair<SummaryLinkNode, Int>> by lazy {
        buildList {
            fun collect(
                node: SummaryLinkNode,
                depth: Int,
            ) {
                if (!node.file && node.children.isNotEmpty()) add(node to depth)
                node.children.forEach { collect(it, depth + 1) }
            }
            collect(root, 0)
        }
    }

    /** How many levels of branches there are to unfold; null without any. */
    val levels: Int? get() = branches.maxOfOrNull { it.second + 1 }

    /** The level the folds add up to, else the last one chosen. */
    fun level(): Int =
        (1..(levels ?: 1)).firstOrNull { level ->
            branches.all { (node, depth) -> !isFolded(node, depth) == (depth < level) }
        } ?: state.treeLevel

    fun isFolded(
        node: SummaryLinkNode,
        depth: Int,
    ): Boolean =
        if (node.file) {
            node.key !in state.treeOpenedFiles
        } else {
            node.key in state.treeFolded || depth >= state.treeLevel && node.key !in state.treeExpanded
        }

    /** Unfolds branches through [level] and folds deeper ones, dropping individual folds. */
    fun showLevel(level: Int) {
        state.treeLevel = level
        state.treeExpanded.clear()
        state.treeFolded.clear()
    }

    /** Unfolds a [folded] node or folds an unfolded one. */
    fun toggle(
        node: SummaryLinkNode,
        folded: Boolean,
    ) {
        if (node.file) {
            if (!state.treeOpenedFiles.add(node.key)) state.treeOpenedFiles.remove(node.key)
        } else if (folded) {
            open(node)
        } else {
            state.treeExpanded.remove(node.key)
            state.treeFolded.add(node.key)
        }
    }

    /** Unfolds everything from [node] down, and with [withSource] the files' sources and diffs. */
    fun unfoldAll(
        node: SummaryLinkNode,
        withSource: Boolean,
    ) {
        if (node.file) {
            if (withSource) state.treeOpenedFiles.add(node.key)
        } else {
            open(node)
        }
        node.children.forEach { unfoldAll(it, withSource) }
    }

    /** Unfolds the routes made of [keys] without showing more of their siblings; returns the first file leaf they reach. */
    fun openRoutes(
        keys: Set<String>,
        withSource: Boolean,
    ): String? {
        fun reveal(
            node: SummaryLinkNode,
            depth: Int,
            hidden: Boolean,
        ) {
            if (node.key !in keys) return
            val childrenHidden = hidden || isFolded(node, depth)
            // A level can implicitly open hidden siblings. Revealing this route must not unfold them too.
            if (childrenHidden) {
                node.children
                    .filter { it.key !in keys && !it.file && it.key !in state.treeExpanded }
                    .forEach { state.treeFolded.add(it.key) }
            }
            if (node.file) {
                if (withSource) state.treeOpenedFiles.add(node.key)
            } else {
                open(node)
            }
            node.children.forEach { reveal(it, depth + 1, childrenHidden) }
        }
        reveal(root, 0, false)

        fun leaf(node: SummaryLinkNode): String? =
            if (node.file && node.key in keys) node.key else node.children.firstNotNullOfOrNull(::leaf)
        return leaf(root)
    }

    private fun open(branch: SummaryLinkNode) {
        state.treeFolded.remove(branch.key)
        state.treeExpanded.add(branch.key)
    }
}
