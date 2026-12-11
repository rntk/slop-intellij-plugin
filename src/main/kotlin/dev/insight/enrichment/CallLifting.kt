package dev.insight.enrichment

import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind

/**
 * The analyzer attributes a call to its nearest declaration, which may be a local variable or parameter
 * (`val panel = Panel(project)` yields `panel → Panel`). Flows reason about functions, so such
 * CALL edges are re-attributed to the nearest enclosing declaration that is not a local, following CONTAINS edges.
 * Calls that become self-calls are dropped.
 */
fun liftCalls(graph: CallGraph): CallGraph {
    val parent = HashMap<Int, Int>()
    graph.edges.forEach { if (it.kind == RelationKind.CONTAINS && it.caller != it.callee) parent.putIfAbsent(it.callee, it.caller) }

    fun owner(id: Int): Int {
        var current = id
        val seen = hashSetOf(current)
        while (graph.nodes.getOrNull(current)?.kind in LOCALS) current = parent[current]?.takeIf(seen::add) ?: return current
        return current
    }
    val edges =
        graph.edges.mapNotNullTo(LinkedHashSet<CallGraphEdge>()) { edge ->
            if (edge.kind != RelationKind.CALL) edge else edge.copy(caller = owner(edge.caller)).takeIf { it.caller != it.callee }
        }
    return graph.copy(edges = edges)
}

private val LOCALS = setOf(SymbolKind.VARIABLE, SymbolKind.PARAMETER)
