package dev.insight.callgraph

import dev.insight.enrichment.Domain
import dev.insight.enrichment.EdgeFilter
import dev.insight.enrichment.Enrichment
import dev.insight.enrichment.Flow
import dev.insight.enrichment.SectionBy
import dev.insight.enrichment.SymbolFacts
import dev.insight.graph.CallGraph
import dev.insight.graph.DetailGraph
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind

/*
 * The decisions, texts and index arithmetic behind the Application Graph panel, without Swing, PSI or services, so they
 * can be tested directly. [ProjectGraphPanel] only reads controls, calls these functions and applies the results.
 */

internal const val PROJECT_GRAPH_HINT = "Click a node for Side by side. Enter expands a group or opens a symbol's source."

internal enum class SearchMode(
    val label: String,
) {
    HIGHLIGHT("Highlight"),
    FILTER("Filter"),
    ;

    override fun toString() = label
}

internal enum class ChangesMode(
    val label: String,
) {
    OFF("Off"),
    HIGHLIGHT("Highlight"),
    CHANGED_ONLY("Changed only"),
    ;

    override fun toString() = label
}

/** What the panel does when the changes mode is picked. */
internal enum class ChangesTransition { CLEAR, RERENDER, REFRESH }

/** Off clears the comparison, a comparison already made for the shown graph is reused, anything else compares again. */
internal fun changesTransition(
    mode: ChangesMode?,
    diffMatchesGraph: Boolean,
): ChangesTransition =
    when {
        mode == ChangesMode.OFF -> ChangesTransition.CLEAR
        diffMatchesGraph -> ChangesTransition.RERENDER
        else -> ChangesTransition.REFRESH
    }

/** The collapsed-section hint: the name of the active mode, empty while the changes are off. */
internal fun changesHint(mode: ChangesMode?): String = if (mode == null || mode == ChangesMode.OFF) "" else mode.toString()

/** The diff while the changes are on and it was computed for the graph that is shown. */
internal fun activeDiff(
    diff: DiffResult?,
    mode: ChangesMode?,
    shown: CallGraph?,
): DiffResult? = diff?.takeIf { mode != ChangesMode.OFF && it.graph != null && it.graph === shown }

/** Changed-only needs at least one changed symbol; without any, the full graph stays visible. */
internal fun isChangedOnly(
    mode: ChangesMode?,
    active: DiffResult?,
): Boolean = mode == ChangesMode.CHANGED_ONLY && active?.changed?.isNotEmpty() == true

/** The search filter and the changed-only set both narrow the graph; with both, only nodes in both stay. */
internal fun combineNodeFilters(
    filter: Set<Int>?,
    affected: Set<Int>?,
): Set<Int>? = if (filter != null && affected != null) filter.intersect(affected) else filter ?: affected

internal fun changesStatusText(diff: DiffResult): String =
    when {
        diff.files.isEmpty() -> "No changes vs ${diff.base}"
        diff.changed.isEmpty() -> "${changesHeadline(diff)}no changed symbols, showing the full graph"
        else -> "${changesHeadline(diff)}${diff.changed.size} changed symbol(s), ${diff.neighborhood.size} with callers and callees"
    }

private fun changesHeadline(diff: DiffResult) = "${diff.files.size} file(s) vs ${diff.base}: +${diff.added} −${diff.removed} · "

internal fun changesFailureText(failure: Exception): String = "Changes unavailable: ${failure.message ?: failure.javaClass.simpleName}"

/** The active filter descriptions, joined for the section hint and the summary line under the controls. */
internal class FilterSummary(
    val active: List<String>,
) {
    val isEmpty: Boolean get() = active.isEmpty()
    val hint: String get() = active.joinToString(" · ")
    val text: String get() = if (isEmpty) "" else "Active filters: $hint"
}

internal fun filterSummary(
    hideTests: Boolean,
    hideUtilities: Boolean,
    edges: EdgeFilter?,
    flowName: String?,
): FilterSummary =
    FilterSummary(
        listOfNotNull(
            "tests hidden".takeIf { hideTests },
            "utilities hidden".takeIf { hideUtilities },
            edges?.toString().orEmpty().takeIf { edges != EdgeFilter.ALL },
            flowName?.let { "Flow: $it" },
        ),
    )

/** Flow choices are the "none" entry followed by [flows]; this is the index of the one with [flowId], else 0. */
internal fun flowChoiceIndex(
    flows: List<Flow>,
    flowId: String?,
): Int = flows.indexOfFirst { it.id == flowId } + 1

/** Replacement text for a section-by entry that needs enrichment which has not run yet; null keeps the default text. */
internal fun sectionChoiceLabel(
    value: Any?,
    index: Int,
    enriched: Boolean,
): String? = "$value (needs Enrich)".takeIf { index >= 0 && (value as? SectionBy)?.enriched == true && !enriched }

/** The position of [selected] in [items], else of [fallback]; -1 when neither is listed. */
internal fun selectionIndex(
    items: List<Int>,
    selected: Int?,
    fallback: Int? = null,
): Int =
    selected?.let(items::indexOf)?.takeIf { it >= 0 }
        ?: fallback?.let(items::indexOf)
        ?: -1

/**
 * The index to step to from [current] (-1 when nothing is selected, which enters at the first item going forward and
 * at the last going back). Flow steps stop at the ends; matches wrap around.
 */
internal fun stepIndex(
    size: Int,
    current: Int,
    delta: Int,
    wrap: Boolean,
): Int =
    when {
        current < 0 -> if (delta > 0) 0 else size - 1
        wrap -> Math.floorMod(current + delta, size)
        else -> (current + delta).coerceIn(0, size - 1)
    }

/** The node a displayed id stands for exactly, rather than a group folding it; null when it is folded or hidden. */
internal fun DetailGraph.shownExactly(source: Int): Int? = shownId(source)?.takeIf { sources.getOrNull(it) == source }

internal fun matchCountText(
    active: Boolean,
    matches: Int,
    index: Int,
): String =
    when {
        !active -> ""
        matches == 0 -> "No matches"
        index >= 0 -> "${index + 1} of $matches"
        matches == 1 -> "1 match"
        else -> "$matches matches"
    }

internal fun searchHint(
    filtering: Boolean,
    countText: String,
): String = if (filtering) "filtering · $countText" else countText

internal fun graphStatusText(
    shown: CallGraph,
    base: CallGraph,
): String {
    val files = base.nodes.count { it.kind == SymbolKind.FILE }
    return "${shown.nodes.size} nodes shown · ${shown.edges.size} relationships · ${base.nodes.size - files} symbols in $files files"
}

internal fun enrichedStatusText(enrichment: Enrichment): String {
    val stats = enrichment.stats
    return "Enriched ${enrichment.nodes.size} symbols, ${enrichment.edges.size} calls, " +
        "${enrichment.flows.size} flows, ${enrichment.domains.size} areas " +
        "in ${stats.durationMillis / 1000}s " +
        "(${stats.cacheHits} cached, ${stats.failures} failed)"
}

/**
 * The selection line for the displayed node [id]: kind and name, incoming relationships, outgoing ones by kind, the
 * members a group folds and its model judgments. Containment is not a relationship here.
 */
internal fun selectionText(
    graph: CallGraph?,
    id: Int?,
    onlyView: Boolean,
    annotation: (Int) -> String?,
): String {
    val node = id?.let { graph?.nodes?.getOrNull(it) }
    if (graph == null || node == null) return PROJECT_GRAPH_HINT
    val outgoing = linkedMapOf<RelationKind, Int>()
    var incoming = 0
    for (edge in graph.edges) {
        if (edge.kind == RelationKind.CONTAINS) continue
        if (edge.callee == node.id) incoming++
        if (edge.caller == node.id) outgoing[edge.kind] = outgoing.getOrDefault(edge.kind, 0) + 1
    }
    val inside = if (node.hidden > 0) " · ${node.hidden} inside, Enter to ${if (onlyView) "show in full graph" else "expand"}" else ""
    val judgments = annotation(node.id)?.let { " · $it" }.orEmpty()
    return "${node.kind.name.lowercase()} ${node.name} · $incoming incoming · " +
        outgoing.entries.joinToString { "${it.value} ${it.key.name.lowercase()}" } + inside + judgments
}

/**
 * Model judgments for [source], while the enrichment still matches the graph: the label of a file or directory group,
 * otherwise the layer, phase, domain, strong concerns (best first), importance and the number of flows it is in.
 */
internal fun annotationSummary(
    enrichment: Enrichment,
    facts: SymbolFacts?,
    source: Int,
): String? {
    if (facts?.kind == SymbolKind.FILE) return enrichment.groupLabels[facts.path]?.label
    val annotation = enrichment.nodes[source] ?: return null
    val concerns =
        annotation.concerns
            .filterValues { it >= 0.5 }
            .entries
            .sortedByDescending { it.value }
            .joinToString("/") { it.key }
    val flows = enrichment.flows.count { source in it.nodes }
    return listOfNotNull(
        annotation.layer?.choice,
        annotation.phase?.choice,
        annotation.domain?.choice?.takeIf { it != Domain.NONE },
        concerns.takeIf { it.isNotEmpty() },
        annotation.importance?.let { "importance %.1f".format(it.score) },
        flows.takeIf { it > 0 }?.let { "in $it flow(s)" },
    ).joinToString(" · ")
}

/** What a double-click or Enter on a displayed node does. */
internal enum class ActivateAction { OPEN_SOURCE, SHOW_IN_GRAPH, COLLAPSE, EXPAND }

/** Groups expand or collapse in place, or are shown in the full graph from a subset view; other symbols open. */
internal fun activateAction(
    isGroup: Boolean,
    onlyView: Boolean,
    isExpanded: () -> Boolean,
): ActivateAction =
    when {
        !isGroup -> ActivateAction.OPEN_SOURCE
        onlyView -> ActivateAction.SHOW_IN_GRAPH
        isExpanded() -> ActivateAction.COLLAPSE
        else -> ActivateAction.EXPAND
    }

internal enum class MenuAction { SIDE_BY_SIDE, CONTEXT, SHOW_IN_GRAPH, COLLAPSE, EXPAND, EXPAND_ALL, COLLAPSE_INTO }

/** A node menu item; [target] is the hierarchy id the action applies to (the parent group for [MenuAction.COLLAPSE_INTO]). */
internal data class MenuEntry(
    val action: MenuAction,
    val text: String,
    val target: Int,
)

/**
 * The node menu of [source]. [parent] is its hierarchy parent or -1; [nameOf] names a hierarchy id. Subset views have
 * no in-place expansion, so they offer the full graph instead of expand and collapse.
 */
internal fun menuEntries(
    source: Int,
    hasPointer: Boolean,
    isGroup: Boolean,
    isExpanded: Boolean,
    onlyView: Boolean,
    parent: Int,
    nameOf: (Int) -> String,
): List<MenuEntry> =
    buildList {
        add(MenuEntry(MenuAction.SIDE_BY_SIDE, "Side by side", source))
        if (hasPointer) add(MenuEntry(MenuAction.CONTEXT, "Context…", source))
        when {
            onlyView -> add(MenuEntry(MenuAction.SHOW_IN_GRAPH, "Show in full graph", source))
            isGroup -> {
                add(if (isExpanded) MenuEntry(MenuAction.COLLAPSE, "Collapse", source) else MenuEntry(MenuAction.EXPAND, "Expand", source))
                add(MenuEntry(MenuAction.EXPAND_ALL, "Expand all inside", source))
            }
        }
        if (parent >= 0 && !onlyView) add(MenuEntry(MenuAction.COLLAPSE_INTO, "Collapse into ${nameOf(parent)}", parent))
    }
