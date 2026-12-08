package dev.insight.callgraph

import dev.insight.enrichment.ApplicationFlow
import dev.insight.enrichment.ApplicationFlowResult
import dev.insight.enrichment.FlowGraph
import dev.insight.entrypoints.EntryPoint
import dev.insight.graph.RelationKind

// Pure texts and decisions of the view, kept free of Swing.

internal const val DISCOVERED_SOURCE_LABEL = "Source: discovered entrypoints"

internal fun flowCountLabel(flows: Int) = "$flows ${if (flows == 1) "flow" else "flows"}"

/** "title · path:line", how an entrypoint is named in choices. */
internal fun entryPointLabel(entry: EntryPoint) = "${entry.title} · ${entry.path}:${entry.line}"

/** The label of the flow source: a manually chosen [entry] or the discovered entrypoints. */
internal fun sourceLabelText(entry: EntryPoint?) = entry?.let { "Source: ${entryPointLabel(it)}" } ?: DISCOVERED_SOURCE_LABEL

internal fun sourceHintText(entry: EntryPoint?) = entry?.let { "Source: ${it.title}" }.orEmpty()

/** An entry of the entrypoint filter; [entry] null stands for all of them. */
internal fun entryChoiceLabel(
    entry: EntryPoint?,
    flows: Int,
) = (entry?.title ?: "All entrypoints") + " (${flowCountLabel(flows)})"

/** The line under an entrypoint's heading in the flow list. */
internal fun entryDetails(
    entry: EntryPoint,
    flows: Int,
) = "${entry.kind} · ${entry.path}:${entry.line} · ${flowCountLabel(flows)}" +
    entry.description
        .takeIf { it.isNotBlank() }
        ?.let { " · $it" }
        .orEmpty()

/** What the list says instead of flows: [hasSplit] is false before any split. */
internal fun emptyFlowsNote(hasSplit: Boolean) =
    if (hasSplit) {
        "No flows were found for the current entrypoints."
    } else {
        "Choose an entrypoint here or find entrypoints in the Entry Points tab, then click Split flows. " +
            "Each entrypoint is split into logical flows, and every flow gets its own small graph."
    }

internal fun unmatchedNote(unmatched: List<EntryPoint>) =
    "Not found in the graph, so not split: " + unmatched.joinToString("; ") { "${it.title} (${it.path}:${it.line})" }

/** The status line before a split exists, or while one is not running. */
internal fun unsplitStatus(selectedEntries: Int) =
    if (selectedEntries == 0) {
        "Choose an entrypoint here or find them in the Entry Points tab."
    } else {
        "$selectedEntries entrypoints selected · click Split flows."
    }

/** The status line for a finished split; [codeChanged] and [entriesChanged] say why it is out of date. */
internal fun splitStatus(
    result: ApplicationFlowResult,
    codeChanged: Boolean,
    entriesChanged: Boolean,
): String {
    val stale =
        listOfNotNull(
            "the code changed".takeIf { codeChanged },
            "the entrypoints changed".takeIf { entriesChanged },
        )
    return "${result.flows.size} flows from ${result.flows.distinctBy { it.entry }.size} entrypoints" +
        (if (result.unmatched.isNotEmpty()) " · ${result.unmatched.size} entrypoints not in the graph" else "") +
        (if (result.failures > 0) " · ${result.failures} incomplete or unavailable model batches" else "") +
        (if (stale.isNotEmpty()) " · out of date: ${stale.joinToString(" and ")}; click Split flows to update" else "")
}

/** The line describing the function [id] selected in the graph of [flow]; [flows] are all flows of the split. */
internal fun flowSelectionText(
    drawn: FlowGraph,
    id: Int,
    flow: ApplicationFlow,
    flows: List<ApplicationFlow>,
): String {
    val node = drawn.graph.nodes[id]
    val calls = drawn.graph.edges.count { it.caller == id && it.kind == RelationKind.CALL }
    val callers = drawn.graph.edges.count { it.callee == id && it.kind == RelationKind.CALL }
    val source = drawn.sources[id]
    val separate = source != flow.root && flows.any { it.root == source }
    return "${node.name} · ${node.container.ifEmpty { node.location }} · in ${flow.title} · " +
        "$callers callers and $calls calls in this flow" +
        if (separate) " · separate entrypoint" else ""
}
