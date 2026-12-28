package dev.insight.review.ui

import dev.insight.model.SummaryKind
import dev.insight.review.ReviewVocabulary
import dev.insight.review.TopicEntry
import dev.insight.review.TopicNode
import dev.insight.review.topicReadingSummaries

/**
 * The topic hierarchy read left to right, like the article hierarchy: broad topics in the first column, each card as tall as
 * the rows beneath it, and the changed files as leaves with their summary beside them. A folded topic takes a single row and
 * shows its summary, whose cited parts can be traced as in the summaries outline.
 */
internal class ChangeTopicHierarchyPanel(
    card: TopicsCard,
    private val state: ChangeTopicsViewState,
    availableWidth: Int,
    zoom: Double,
    private val actions: ChangeTopicActions,
    vocabulary: ReviewVocabulary = ReviewVocabulary.DIFF,
) : HierarchyColumnsPanel(availableWidth, zoom, vocabulary) {
    val outline = state.outline(card)
    private val summaries = card.summaries

    /** Topic summaries, else the summary of exactly a topic's files, by reading identity; see [topicReadingSummaries]. */
    private val reading = card.reading
    private val wordWeights = SummaryWordWeights(reading)
    private val readingIds = reading.tree.nodes.associate { it.identity to it.id }
    private val active = outline.nodes.firstOrNull(state::isSelected)?.let { it.first..it.last }
    private val trace = state.tracing?.trace
    private val marks = traceMarks(reading.tree, trace)

    /** The first match of each related node, by identity; a trace's related list is recomputed on every read. */
    private val relatedMatches: Map<String, SummaryMatch> =
        HashMap<String, SummaryMatch>().also { found ->
            trace?.related?.forEach { found.putIfAbsent(it.identity, it) }
        }

    init {
        // A page grows by show more, and starts over with the level or the searches; a jump to a traced entry extends it.
        val scope = listOf(state.level, state.topicFilter.trim(), state.summaryFilter.trim(), state.showOnlyUnviewed)
        state.rowBudget(scope)
        state.reveal?.let { target -> cardsBefore(target)?.let { state.ensureRows(it + 1) } }
        rowLimit = state.rowBudget(scope)
        cardWidth = measureCardWidth(outline.nodes.map { it.name } + outline.files.map { it.path.substringAfterLast('/') })
        if (outline.files.isEmpty()) showEmpty(vocabulary.noFiles) else layoutHierarchy()
    }

    /** The cards placed before [target] in reading order, or null when it is hidden by a fold or the search. */
    private fun cardsBefore(target: String): Int? {
        var count = 0

        fun walk(entries: List<TopicEntry>): Boolean {
            for (entry in entries) {
                when (entry) {
                    is TopicEntry.File -> {
                        if ("file:${outline.files[entry.index].path}" == target) return true
                        count++
                    }
                    is TopicEntry.Topic -> {
                        if (ChangeTopicsViewState.identity(entry.node) == target) return true
                        count++
                        if (!state.isCollapsed(entry.node) && walk(outline.children(entry.node))) return true
                    }
                }
            }
            return false
        }
        if (walk(outline.children(null))) return count
        val pending = outline.pending ?: return null
        count++
        return pending.firstOrNull { "file:${outline.files[it].path}" == target }?.let { count + pending.indexOf(it) }
    }

    private fun layoutHierarchy() {
        val gap = scaled(ROW_GAP)
        var y = 0
        y = placeEntries(outline.children(null), 0, y, null)
        outline.pending?.let { pending ->
            rowsPlaced++
            var childY = y
            for (index in pending) {
                if (rowsLeft <= 0) {
                    childY += moreLink(pending.last - index + 1, 1, childY, ::showMore) + gap
                    break
                }
                childY += fileRow(index, 1, childY, null) + gap
            }
            val placeholder =
                branchCard(
                    "topic:pending",
                    "Awaiting topic",
                    null,
                    0,
                    pending.count(),
                    active = false,
                    tooltip = "Run Topics to classify these files",
                    toggle = null,
                    placeholder = true,
                )
            preview(placeholder, pending.map { outline.files[it] })
            val height = maxOf(childY - gap - y, placeholder.preferredSize.height)
            add(placeholder.apply { setBounds(0, y, cardWidth, height) })
            y += height + gap
        }
        finish(y)
    }

    /** Lays out [entries] one under another from row [y], stopping at the row cap, and returns the row after the last one. */
    private fun placeEntries(
        entries: List<TopicEntry>,
        column: Int,
        y: Int,
        topLevel: String?,
    ): Int {
        val gap = scaled(ROW_GAP)
        var next = y
        for ((index, entry) in entries.withIndex()) {
            if (rowsLeft <= 0) {
                next += moreLink(entries.size - index, column, next, ::showMore) + gap
                break
            }
            next += place(entry, column, next, topLevel) + gap
        }
        return next
    }

    /** Lays out [entry] with its top-left at column [column] and row [y], and returns its height. */
    private fun place(
        entry: TopicEntry,
        column: Int,
        y: Int,
        topLevel: String? = null,
    ): Int =
        when (entry) {
            is TopicEntry.File -> fileRow(entry.index, column, y, topLevel)
            is TopicEntry.Topic -> topicNode(entry.node, column, y)
        }

    private fun topicNode(
        node: TopicNode,
        column: Int,
        y: Int,
    ): Int {
        val collapsed = state.isCollapsed(node)
        val identity = ChangeTopicsViewState.identity(node)
        val unfoldAll = {
            state.unfoldSubtree(node, outline)
            actions.refresh()
        }
        val toggle =
            toggle("toggle:${node.level}:${node.identity}", collapsed, "Show sub-topics and files", "Fold sub-topics and files") {
                state.toggle(node)
                actions.refresh()
            }
        rowsPlaced++
        val mark = marks[identity]
        val component =
            branchCard(
                "topic:${node.level}:${node.identity}",
                node.name,
                node.path.first(),
                column,
                node.size,
                state.isSelected(node),
                node.fullPath,
                toggle,
                mark = mark,
                badge = badge(identity),
                review = readingIds[identity]?.let { actions.review?.control(reading.tree[it], summaryFont()) },
            ) {
                state.select(node)
                actions.refresh()
            }
        val height =
            if (collapsed) {
                val summary = readingIds[identity]?.let(reading::text)
                val note =
                    note(
                        "summary:${node.level}:${node.identity}",
                        summary ?: fileNames(node),
                        summary != null,
                        column + 1,
                        y,
                        mark,
                        weights(identity),
                    )
                summary?.let { actions.installTextLinks(note, identity, it) }
                readingIds[identity]?.let { actions.review?.decorate(note, reading.tree[it]) }
                summary?.let { installWordTracing(note, identity, it, state, actions.trace) }
                preview(note, (node.first..node.last).map { outline.files[it] })
                actions.installEntryMenu(note, identity, unfoldAll = unfoldAll)
                maxOf(component.preferredSize.height, note.preferredSize.height)
            } else {
                val gap = scaled(ROW_GAP)
                var childY = y
                childY = placeEntries(outline.children(node), column + 1, childY, node.path.first())
                maxOf(childY - gap - y, component.preferredSize.height)
            }
        preview(component, (node.first..node.last).map { outline.files[it] })
        actions.installEntryMenu(component, identity, unfoldAll = unfoldAll)
        add(component.apply { setBounds(column * step, y, cardWidth, height) })
        anchors[identity] = component
        return height
    }

    private fun fileRow(
        index: Int,
        column: Int,
        y: Int,
        topLevel: String?,
    ): Int {
        val file = outline.files[index]
        rowsPlaced++
        val identity = "file:${file.path}"
        val node = summaries.tree.scopeNode(file.path, SummaryKind.FILE)
        val summary = summaries.fileTexts[file.path] ?: readingIds[identity]?.let(reading::text)
        val mark = marks[identity]
        val showOnCanvas =
            actions.showNode?.let { show ->
                if (node != null) {
                    { show(node) }
                } else {
                    actions.showDiffCard?.let { showFile -> { showFile(file.path) } }
                }
            }
        val leaf =
            fileCard(
                file,
                file.path.substringAfterLast('/'),
                topLevel,
                column,
                active?.contains(index) == true,
                { node?.let(actions.openNode) ?: actions.openFile(file.path) },
                showOnCanvas,
                mark,
                badge(identity),
                review = readingIds[identity]?.let { actions.review?.control(reading.tree[it], summaryFont()) },
            )
        val note = note("summary:${file.path}", summary ?: "No summary yet", summary != null, column + 1, y, mark, weights(identity))
        if (summary != null) actions.installTextLinks(note, identity, summary)
        readingIds[identity]?.let { actions.review?.decorate(note, reading.tree[it]) }
        if (summary != null) installWordTracing(note, identity, summary, state, actions.trace)
        preview(leaf, listOf(file))
        preview(note, listOf(file))
        actions.installEntryMenu(leaf, identity)
        actions.installEntryMenu(note, identity)
        val height = maxOf(leaf.preferredSize.height, note.preferredSize.height)
        add(leaf.apply { setBounds(column * step, y, cardWidth, height) })
        anchors[identity] = leaf
        return height
    }

    private fun weights(identity: String): Map<String, Double> =
        if (state.tagsCloud) readingIds[identity]?.let { wordWeights[it] }.orEmpty() else emptyMap()

    private fun showMore() {
        state.showMoreRows()
        actions.refresh()
    }

    private fun badge(identity: String): String? = relatedMatches[identity]?.let { matchBadge(it, requireNotNull(trace)) }

    /** A folded topic without a summary lists the files it hides. */
    private fun fileNames(node: TopicNode): String {
        val names = (node.first..node.last).map { outline.files[it].path.substringAfterLast('/') }
        return names.take(FOLDED_NAMES).joinToString(", ") + if (names.size > FOLDED_NAMES) ", +${names.size - FOLDED_NAMES} more" else ""
    }
}
