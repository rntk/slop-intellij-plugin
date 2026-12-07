package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.util.ui.JBFont
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewVocabulary
import dev.insight.review.SummaryKind
import dev.insight.review.SummaryNode
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.text.JTextComponent

/**
 * The summary tree read left to right, like the topic hierarchy: the root folder in the first column, its folders and groups
 * in the next, each card as tall as the rows beneath it, and the changed files as leaves with their summary beside them.
 * A folded folder takes a single row and shows its own summary, whose cited parts can be traced as in the outline.
 */
internal class ChangeSummaryHierarchyPanel(
    private val card: SummariesCard,
    private val state: ChangeSummariesViewState,
    availableWidth: Int,
    zoom: Double,
    private val actions: ChangeSummaryActions,
    vocabulary: ReviewVocabulary = ReviewVocabulary.DIFF,
) : HierarchyColumnsPanel(availableWidth, zoom, vocabulary) {
    private val summaries = card.summaries
    private val wordWeights = SummaryWordWeights(summaries)
    private val tree = summaries.tree
    private val projection = SummaryReadingProjection(summaries, state)

    /** The selected node is outlined with every file or part beneath it. */
    private val active: Set<String> =
        tree
            .byIdentity(state.selected)
            ?.let { selected ->
                val ids = hashSetOf<String>()
                val pending = ArrayDeque(listOf(selected))
                while (pending.isNotEmpty()) {
                    pending.removeFirst().let {
                        ids += it.identity
                        it.children.mapTo(pending, tree::get)
                    }
                }
                ids
            }.orEmpty()
    private val sources = tree.nodes.mapNotNull { it.file }.associateBy { it.path }
    private val visibleSources = projection.fileNodes.associate { it.path to requireNotNull(it.file) }

    private fun previewNode(
        component: JComponent,
        node: SummaryNode,
    ) {
        val shown = node.files.mapNotNull(visibleSources::get)
        val files = shown.ifEmpty { node.files.filter(state::isUnviewed).mapNotNull(sources::get) }
        preview(component, files)
    }

    private val trace = state.resultTrace
    private val marks = traceMarks(tree, trace)

    /** The first match of each related node, by identity; a trace's related list is recomputed on every read. */
    private val relatedMatches: Map<String, SummaryMatch> =
        HashMap<String, SummaryMatch>().also { found ->
            trace?.related?.forEach { found.putIfAbsent(it.identity, it) }
        }

    override fun summaryFont() = super.summaryFont().forSummaryText()

    init {
        val root = projection.hierarchy().root
        cardWidth = measureCardWidth(tree.nodes.map(::title))
        when {
            summaries.total == 0 -> showEmpty(vocabulary.noFiles)
            root == null -> showEmpty(state.emptyFilterMessage(), name = "no-matches")
            else -> finish(place(root, 0, 0, null) + scaled(ROW_GAP))
        }
    }

    /** Lays out [entry] with its top-left at column [column] and row [y], and returns its height. */
    private fun place(
        entry: SummaryHierarchyEntry,
        column: Int,
        y: Int,
        family: String?,
    ): Int = if (!isFolderBranch(entry.node)) fileRow(entry.node, column, y, family) else branch(entry, column, y, family)

    private fun branch(
        entry: SummaryHierarchyEntry,
        column: Int,
        y: Int,
        family: String?,
    ): Int {
        val node = entry.node
        val collapsed = entry.folded
        val toggle =
            toggle("toggle:${node.identity}", collapsed, "Show subfolders and files", "Fold subfolders and files") {
                actions.toggle(node.identity)
            }
        val mark = marks[node.identity]
        val component =
            branchCard(
                "node:${node.identity}",
                title(node),
                family,
                column,
                node.files.size,
                node.identity == state.selected,
                node.location,
                toggle,
                icon(node),
                mark = mark,
                badge = badge(node),
                levelLabel = "Level ${column + 1}",
                openDiff = actions.directoryAction(node),
                summarize = actions.fillLink(node, font(JBFont.small())),
                select = { actions.select(node.identity) },
                review = actions.review?.control(node, summaryFont()),
                explain = actions.explainAction(node),
                explainEnabled = card.canRun,
            )
        previewNode(component, node)
        actions.installEntryMenu(component, node)
        val height =
            if (collapsed) {
                val summary = summaries.text(node.id)
                val note =
                    note(
                        "summary:${node.identity}",
                        summary ?: folded(node),
                        summary != null,
                        column + 1,
                        y,
                        mark,
                        if (state.tagsCloud) wordWeights[node.id] else emptyMap(),
                    )
                summary?.let { actions.installTextLinks(note, node, it) }
                actions.review?.decorate(note, node)
                summary?.let {
                    installWordTracing(
                        note,
                        node.identity,
                        it,
                        state,
                        actions.trace,
                        actions.searchSelection,
                        actions.searchTab,
                        actions.follow,
                    ) {
                        actions.toggle(node.identity)
                    }
                }
                previewNode(note, node)
                actions.installEntryMenu(note, node)
                maxOf(component.preferredSize.height, note.preferredSize.height)
            } else {
                val gap = scaled(ROW_GAP)
                var childY = y
                // Each top-level folder keeps one hue down its columns; the root stays neutral.
                for (child in entry.children) {
                    childY += place(child, column + 1, childY, family ?: child.node.identity) + gap
                }
                if (entry.remainingChildren > 0) {
                    childY += moreLink(entry.remainingChildren, column + 1, childY, ::showMore) + gap
                }
                maxOf(childY - gap - y, component.preferredSize.height)
            }
        add(component.apply { setBounds(column * step, y, cardWidth, height) })
        anchors[node.identity] = component
        return height
    }

    private fun fileRow(
        node: SummaryNode,
        column: Int,
        y: Int,
        family: String?,
    ): Int {
        val file = node.file ?: return 0
        val summary = summaries.text(node.id)
        val mark = marks[node.identity]
        val leaf =
            fileCard(
                file,
                node.label,
                family,
                column,
                node.identity in active,
                { actions.openNode(node) },
                actions.showNode?.let { show -> { show(node) } },
                mark,
                badge(node),
                select = { actions.select(node.identity) },
                name = "file:${file.path}",
                tooltip = file.path,
                levelLabel = "Level ${column + 1}",
                openWholeFile = actions.wholeFileAction(node),
                summarize = actions.fillLink(node, font(JBFont.small())),
                explain = actions.explainAction(node),
                explainEnabled = card.canRun,
                review = actions.review?.control(node, summaryFont()),
            )
        val note =
            note(
                "summary:${node.identity}",
                summary ?: missing(),
                summary != null,
                column + 1,
                y,
                mark,
                if (state.tagsCloud) wordWeights[node.id] else emptyMap(),
            )
        if (summary != null) actions.installTextLinks(note, node, summary)
        actions.review?.decorate(note, node)
        if (summary != null &&
            state.traced(node)
        ) {
            installWordTracing(note, node.identity, summary, state, actions.trace, actions.searchSelection, follow = actions.follow)
        }
        previewNode(leaf, node)
        previewNode(note, node)
        actions.installEntryMenu(leaf, node)
        actions.installEntryMenu(note, node)
        val height = maxOf(leaf.preferredSize.height, note.preferredSize.height)
        add(leaf.apply { setBounds(column * step, y, cardWidth, height) })
        anchors[node.identity] = leaf
        return height
    }

    private fun showMore() {
        state.showMoreRows()
        actions.refresh()
    }

    private fun badge(node: SummaryNode): String? = relatedMatches[node.identity]?.let { matchBadge(it, requireNotNull(trace)) }

    private fun missing() = if (card.running) "Summarizing…" else "No summary yet"

    /** A folded folder without a summary yet lists the entries it hides. */
    private fun folded(node: SummaryNode): String {
        val children = tree.shownChildren(node)
        return missing() + " · " + children.take(FOLDED_NAMES).joinToString(", ", transform = ::title) +
            if (children.size > FOLDED_NAMES) ", +${children.size - FOLDED_NAMES} more" else ""
    }

    /** A file name, a folder name with a trailing slash, a group's range, a part's lines, or the root's label. */
    private fun title(node: SummaryNode): String = summaryNodeTitle(node, tree)

    private fun icon(node: SummaryNode): Icon = summaryNodeIcon(node)
}

/**
 * The review read as one document with its folder rail, like the topics document: every file in tree order down the
 * middle, its summary in the left margin and the folders and groups on the right, the root outermost. Each rail card spans
 * the diffs of its files, and each top-level folder keeps one hue down its columns.
 */
internal class ChangeSummaryDocumentPanel(
    private val card: SummariesCard,
    private val state: ChangeSummariesViewState,
    width: Int,
    zoom: Double,
    private val actions: ChangeSummaryActions,
    vocabulary: ReviewVocabulary = ReviewVocabulary.DIFF,
    project: com.intellij.openapi.project.Project? = null,
) : DocumentColumnsPanel(zoom, vocabulary, project) {
    private val summaries = card.summaries
    private val wordWeights = SummaryWordWeights(summaries)
    private val tree = summaries.tree
    private val projection = SummaryReadingProjection(summaries, state)
    private val page = projection.document()
    private val nodesByIdentity = tree.nodes.associateBy { it.identity }
    val files: List<ReviewSource> = projection.fileNodes.map { requireNotNull(it.file) }
    private val nodesByPath = projection.fileNodes.associateBy { it.path }

    init {
        val missing = if (card.running) "Summarizing…" else "No summary yet"
        val items =
            page.rail.map { entry ->
                val node = entry.node
                RailItem(
                    key = node.identity,
                    name = "node:${node.identity}",
                    title = if (node.kind == SummaryKind.FILE) node.path else summaryNodeTitle(node, tree),
                    family = entry.family,
                    level = entry.level,
                    levelLabel = "Level ${tree.shownDepth(node.id) + 1}",
                    first = entry.files.first,
                    last = entry.files.last,
                    tooltip = node.location,
                    icon = summaryNodeIcon(node),
                    summary = summaries.text(node.id),
                    missingSummary = missing,
                    summaryLabel =
                        when (node.kind) {
                            SummaryKind.ROOT -> if (files.firstOrNull() is PatchSource) "Change summary" else "Scope summary"
                            SummaryKind.FILE -> "File summary"
                            else -> "Folder summary"
                        },
                )
            }
        layoutDocumentWithEmpty(
            files,
            summaries.fileTexts,
            items,
            page.depth,
            width,
            missing,
            page.loaded,
            emptyMessage = if (summaries.total == 0) vocabulary.noFiles else state.emptyFilterMessage(),
        ) { next ->
            state.documentFiles = next
            actions.refresh()
        }

        // Document cards and margin notes identify the entry they represent.
        fun install(component: java.awt.Component) {
            val name = component.name
            val node =
                when {
                    name?.startsWith("node:") == true -> nodesByIdentity[name.removePrefix("node:")]
                    name?.startsWith("card-summary:") == true -> nodesByIdentity[name.removePrefix("card-summary:")]
                    name?.startsWith("file:") == true -> nodesByPath[name.removePrefix("file:")]
                    name?.startsWith("summary:") == true -> nodesByPath[name.removePrefix("summary:")]
                    else -> null
                }
            if (node != null && component is JComponent) {
                actions.installEntryMenu(component, node)
            } else if (component is java.awt.Container) {
                component.components.forEach(::install)
            }
        }
        components.forEach(::install)
    }

    override fun summaryFont() = super.summaryFont().forSummaryText()

    override fun resultTrace(): SummaryTrace? = state.resultTrace

    override fun openFile(file: ReviewSource) {
        nodesByPath[file.path]?.let(actions.openNode) ?: actions.openFile(file.path)
    }

    override fun showFileAction(file: ReviewSource): (() -> Unit)? {
        val show = actions.showNode
        val node = nodesByPath[file.path]
        return if (show != null && node != null) {
            { show(node) }
        } else {
            actions.showDiffCard?.let { showFile -> { showFile(file.path) } }
        }
    }

    override fun wholeFileAction(file: ReviewSource): (() -> Unit)? = nodesByPath[file.path]?.let(actions::wholeFileAction)

    override fun directoryDiffAction(item: RailItem): (() -> Unit)? = nodesByIdentity[item.key]?.let(actions::directoryAction)

    override fun explainFileAction(file: ReviewSource): (() -> Unit)? = nodesByPath[file.path]?.let(actions::explainAction)

    override fun explainItemAction(item: RailItem): (() -> Unit)? = nodesByIdentity[item.key]?.let(actions::explainAction)

    override val explainEnabled: Boolean get() = card.canRun

    override fun summaryBody(
        identity: String,
        summary: String?,
        missingSummary: String,
        width: Int,
    ): JComponent =
        (
            if (summary != null) {
                summaryText(identity, summary, width)
            } else {
                nodesByIdentity[identity]?.let { actions.fillLink(it, cardFont(JBFont.small())) }
                    ?: super.summaryBody(identity, null, missingSummary, width)
            }
        ).also { area ->
            if (summary != null) nodesByIdentity[identity]?.let { actions.installTextLinks(area as JTextComponent, it, summary) }
            if (summary !=
                null
            ) {
                installWordTracing(
                    area as JTextComponent,
                    identity,
                    summary,
                    state,
                    actions.trace,
                    actions.searchSelection,
                    actions.searchTab.takeIf { nodesByIdentity[identity]?.let(::isFolderBranch) == true },
                    actions.follow,
                )
            }
        }.let { actions.review?.body(identity, it) ?: it }

    private fun summaryText(
        identity: String,
        summary: String,
        width: Int,
    ) = WrappedSummaryText(
        summary,
        width,
        summaryFont(),
        if (state.tagsCloud) nodesByIdentity[identity]?.let { wordWeights[it.id] }.orEmpty() else emptyMap(),
    )

    override fun summaryWordWidth(
        identity: String,
        summary: String,
    ): Int = summaryText(identity, summary, 1).longestWordWidth()

    override fun isSelected(item: RailItem): Boolean = state.selected == item.key

    override fun select(item: RailItem) {
        state.select(item.key)
    }

    override fun selectedFiles(): IntRange? =
        state.selected
            ?.takeIf { it.startsWith("file:") }
            ?.let { page.indexByPath[it.removePrefix("file:")] }
            ?.let { it..it }

    companion object {
        fun railDepth(
            tree: ReviewSummaryTree,
            state: ChangeSummariesViewState,
        ): Int = documentRailDepth(tree, state.railDepth(tree))
    }
}

/**
 * A file name, a folder name with a trailing slash, a group's range, a part's lines, or the root's label. With [tree], a folder
 * also names the folders merged into it.
 */
internal fun summaryNodeTitle(
    node: SummaryNode,
    tree: ReviewSummaryTree? = null,
): String =
    when (node.kind) {
        SummaryKind.ROOT -> tree?.rootDirectoryPrefix?.takeIf { it.isNotEmpty() }?.let { "${node.label} · $it/" } ?: node.label
        SummaryKind.FILE, SummaryKind.GROUP, SummaryKind.CHUNK -> node.label
        SummaryKind.DIRECTORY -> "${tree?.shownLabel(node) ?: node.label}/"
    }

internal fun summaryNodeIcon(node: SummaryNode): Icon =
    when (node.kind) {
        SummaryKind.FILE ->
            FileTypeManager.getInstance().getFileTypeByFileName(node.path.substringAfterLast('/')).icon
                ?: AllIcons.FileTypes.Any_type
        SummaryKind.CHUNK -> AllIcons.FileTypes.Text
        SummaryKind.DIRECTORY -> AllIcons.Nodes.Folder
        SummaryKind.GROUP -> AllIcons.Actions.GroupBy
        SummaryKind.ROOT -> AllIcons.Vcs.Changelist
    }
