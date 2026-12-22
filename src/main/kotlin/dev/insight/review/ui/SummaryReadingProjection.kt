package dev.insight.review.ui

import dev.insight.review.PatchSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.SummaryKind
import dev.insight.review.SummaryNode

/** Cards a hierarchy places at first and adds per "show more"; each one is a live component tree. */
internal const val HIERARCHY_PAGE_ROWS = 500

/** The entries shared by the reading layouts, using the tree's display identities and aliases. */
internal class SummaryReadingProjection(
    private val summaries: ReviewSummaries,
    private val state: ChangeSummariesViewState,
) {
    private val tree = summaries.tree
    private val shown: Set<String>?

    init {
        state.update(tree)
        shown = state.shownNodes(summaries)
    }

    private fun shows(node: SummaryNode) = shown?.contains(node.identity) ?: true

    private fun visibleChildren(node: SummaryNode) = tree.shownChildren(node).filter(::shows)

    val fileNodes = tree.fileNodes.filter { it.file != null && shows(it) }

    private inner class Branch(
        val node: SummaryNode,
    ) {
        val children: List<Branch> by lazy {
            if (isFolderBranch(node) && state.isOpen(node, summaries)) {
                visibleChildren(node).map { Branch(it) }
            } else {
                emptyList()
            }
        }

        fun readingOrder(): Sequence<SummaryNode> =
            sequence {
                yield(node)
                for (child in children) yieldAll(child.readingOrder())
            }
    }

    fun hierarchy(): SummaryHierarchyPage {
        val scope =
            listOf(
                tree.root.identity,
                state.selectedLevel,
                state.fuzzy.trim(),
                state.showOnlyUnviewed,
                state.crumbs.lastOrNull()?.let { it.identity to it.query },
            )
        var rowsLeft = state.rowBudget(scope)
        if (summaries.total == 0 || !shows(tree.root)) return SummaryHierarchyPage(null, null)

        val root = Branch(tree.root)
        val revealed =
            state.reveal?.let { target ->
                root.readingOrder().indexOfFirst { it.identity == target }.takeIf { it >= 0 }
            }
        if (revealed != null) {
            state.ensureRows(revealed + 1)
            rowsLeft = state.rowBudget(scope)
        }

        fun page(branch: Branch): SummaryHierarchyEntry {
            rowsLeft--
            val children = mutableListOf<SummaryHierarchyEntry>()
            for (child in branch.children) {
                if (rowsLeft == 0) break
                children += page(child)
            }
            return SummaryHierarchyEntry(branch.node, children, branch.children.size - children.size)
        }
        return SummaryHierarchyPage(page(root), revealed)
    }

    fun document(): SummaryDocumentPage {
        val indexByPath = fileNodes.withIndex().associate { (index, node) -> node.path to index }
        val revealed =
            tree.byIdentity(state.reveal)?.let { node ->
                node.files.mapNotNull(indexByPath::get).minOrNull() ?: indexByPath[node.path]
            }
        val limit = documentPage(state.documentFiles, revealed)
        state.documentFiles = limit
        val loaded = minOf(limit, fileNodes.size)
        val folderDepth = state.railDepth(tree)
        val depth = documentRailDepth(tree, folderDepth)
        val rail = mutableListOf<SummaryRailEntry>()

        fun collect(
            node: SummaryNode,
            level: Int,
            family: String?,
        ) {
            if (!isFolderBranch(node) || level >= folderDepth || !shows(node)) return
            val shownFiles = node.files.mapNotNull(indexByPath::get)
            val first = shownFiles.minOrNull() ?: return
            if (first >= loaded) return
            // The card reports all matching files even while its height is limited to the loaded page.
            rail += SummaryRailEntry(node, family, level, first..shownFiles.max())
            for (child in visibleChildren(node)) collect(child, level + 1, family ?: child.identity)
        }
        if (loaded > 0) collect(tree.root, 0, null)
        if (depth > folderDepth) {
            fileNodes.take(loaded).forEachIndexed { index, node ->
                val family =
                    generateSequence(node) {
                        tree.shownParent(it)?.takeUnless { parent -> parent.kind == SummaryKind.ROOT }
                    }.last().identity
                rail += SummaryRailEntry(node, family, folderDepth, index..index)
            }
        }
        return SummaryDocumentPage(indexByPath, rail, depth, loaded, revealed)
    }
}

internal data class SummaryHierarchyPage(
    val root: SummaryHierarchyEntry?,
    val revealedIndex: Int?,
)

internal data class SummaryHierarchyEntry(
    val node: SummaryNode,
    val children: List<SummaryHierarchyEntry>,
    val remainingChildren: Int,
) {
    val folded: Boolean get() = children.isEmpty() && remainingChildren == 0
}

internal data class SummaryDocumentPage(
    val indexByPath: Map<String, Int>,
    val rail: List<SummaryRailEntry>,
    val depth: Int,
    val loaded: Int,
    val revealedIndex: Int?,
)

internal data class SummaryRailEntry(
    val node: SummaryNode,
    val family: String?,
    val level: Int,
    val files: IntRange,
)

internal fun documentRailDepth(
    tree: ReviewSummaryTree,
    folderDepth: Int,
): Int =
    folderDepth +
        if (tree.nodes.any { it.kind == SummaryKind.FILE && it.file !is PatchSource }) 1 else 0
