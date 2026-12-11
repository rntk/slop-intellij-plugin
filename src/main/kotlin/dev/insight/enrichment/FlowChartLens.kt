package dev.insight.enrichment

import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.FlowCard
import dev.insight.graph.FlowRegionPlan
import dev.insight.graph.FlowSource
import dev.insight.graph.RelationKind
import dev.insight.graph.SourceSite
import dev.insight.graph.SymbolKind

/**
 * The calls the flow chart explores, keyed by ids of [graph], and the cards built from code facts.
 * Every in-project call is retained; PSI-free and unit-testable.
 */
class FlowChartLens(
    private val graph: CallGraph,
) {
    /** Calls the chart shows inside a step, by caller; base methods dispatch to their implementations. */
    val calls: Map<Int, List<CallGraphEdge>>

    /** Direct in-project callers by callee, including base methods of implementations; locals are lifted to their functions. */
    val callers: Map<Int, List<Int>>

    init {
        val lifted = liftCalls(graph)
        val all = flowCalls(lifted)
        calls = all.filterValues { it.isNotEmpty() }
        callers =
            all.values
                .asSequence()
                .flatten()
                .filter { it.caller != it.callee && graph.nodes[it.caller].inProject }
                .groupBy { it.callee }
                .mapValues { (_, edges) -> edges.map { it.caller }.distinct().sorted() }
    }

    /** The calls with [callSites] (and exits) read from source, and cards using [facts]. */
    fun source(
        callSites: Map<Int, List<SourceSite>> = emptyMap(),
        facts: Map<Int, SymbolFacts> = emptyMap(),
        regionPlans: Map<String, List<FlowRegionPlan>> = emptyMap(),
    ): FlowSource =
        FlowSource(
            calls,
            callers,
            callSites,
            regionPlans,
            emptySet(),
            null,
            effectsOf = { emptySet() },
            isEntryPoint = { false },
        ) { card(it, facts[it]) }

    fun card(
        id: Int,
        current: SymbolFacts? = null,
    ): FlowCard {
        val node = graph.nodes[id]
        val meta =
            listOfNotNull(
                "creates".takeIf { node.kind == SymbolKind.CLASS },
                node.location.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
        val tooltip =
            listOfNotNull(
                current?.signature?.takeIf { it.isNotBlank() },
                current?.doc,
            ).joinToString("\n").ifEmpty { null }
        return FlowCard(
            title = title(graph, id, current),
            meta = meta.ifEmpty { null },
            description = current?.doc?.let { summary(it) },
            details = null,
            tooltip = tooltip,
            color = null,
            entryPoint = false,
        )
    }

    companion object {
        /** `Owner.name` without parameters: the class for methods, the module or file for top-level functions. */
        fun title(
            graph: CallGraph,
            id: Int,
            facts: SymbolFacts? = null,
        ): String {
            val node = graph.nodes[id]
            val name = node.name.substringBefore('(')
            if (node.kind == SymbolKind.CLASS) return name.substringBefore('<')
            // Python containers read `Class in package.module`; others are qualified names or paths.
            val owner =
                (facts?.container ?: node.container)
                    .substringBefore(" in ")
                    .substringAfterLast('.')
                    .substringAfterLast('/')
                    .trim()
            return if (owner.isEmpty() || owner == name) name else "$owner.$name"
        }

        /** The first paragraph of a doc comment, as one line. */
        internal fun summary(doc: String): String? =
            doc
                .trim()
                .split(Regex("\\n\\s*\\n"))
                .first()
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifEmpty { null }
    }
}

/**
 * The analyzer attributes a call to its nearest declaration, which may be a local variable or parameter
 * (`val panel = Panel(project)` yields `panel → Panel`). Flows reason about functions, so such
 * CALL edges are re-attributed to the nearest enclosing declaration that is not a local, following CONTAINS edges.
 */
fun liftCalls(graph: CallGraph): CallGraph = graph.copy(edges = liftedEdges(graph).values.toCollection(LinkedHashSet()))

/** Original relationships mapped to lifted relationships. Lifted self-calls are omitted. */
internal fun liftedEdges(graph: CallGraph): Map<CallGraphEdge, CallGraphEdge> {
    val parent = HashMap<Int, Int>()
    graph.edges.forEach { if (it.kind == RelationKind.CONTAINS && it.caller != it.callee) parent.putIfAbsent(it.callee, it.caller) }

    fun owner(id: Int): Int {
        var current = id
        val seen = hashSetOf(current)
        while (graph.nodes.getOrNull(current)?.kind in LOCALS) current = parent[current]?.takeIf(seen::add) ?: return current
        return current
    }
    return graph.edges
        .mapNotNull { edge ->
            val lifted =
                if (edge.kind != RelationKind.CALL) {
                    edge
                } else {
                    edge.copy(caller = owner(edge.caller)).takeIf { it.caller != it.callee }
                }
            lifted?.let { edge to it }
        }.toMap()
}

private val LOCALS = setOf(SymbolKind.VARIABLE, SymbolKind.PARAMETER)

/** In-project CALL edges by caller, plus an INHERITS edge from each base method to its implementations (see [overrides]). */
internal fun flowCalls(
    graph: CallGraph,
    facts: Map<Int, SymbolFacts> = emptyMap(),
): Map<Int, List<CallGraphEdge>> =
    graph.edges
        .filter { it.kind == RelationKind.CALL && it.caller != it.callee }
        .groupBy { it.caller }
        .mergeDispatch(overrides(graph, facts))

/**
 * Implementations of each method, using resolved method inheritance where available.
 * Name matching remains a fallback for languages without method override resolution.
 * A call to an interface or base method can run any of them, so a flow continues into each implementation.
 */
internal fun overrides(
    graph: CallGraph,
    facts: Map<Int, SymbolFacts> = emptyMap(),
): Map<Int, List<Int>> {
    fun resolvesOverrides(id: Int): Boolean {
        val language =
            facts[id]?.language ?: when (graph.nodes[id].filePath?.substringAfterLast('.')) {
                "java" -> "java"
                "kt", "kts" -> "kotlin"
                else -> null
            }
        return language in setOf("java", "kotlin")
    }
    val members = HashMap<Int, MutableList<Int>>()
    val subclasses = HashMap<Int, MutableList<Int>>()
    val methodOverrides = HashMap<Int, MutableList<Int>>()
    for (edge in graph.edges) {
        when (edge.kind) {
            RelationKind.CONTAINS ->
                if (graph.nodes[edge.callee].kind ==
                    SymbolKind.FUNCTION
                ) {
                    members.getOrPut(edge.caller) { mutableListOf() } += edge.callee
                }
            RelationKind.INHERITS ->
                when (graph.nodes[edge.caller].kind) {
                    SymbolKind.CLASS -> subclasses.getOrPut(edge.callee) { mutableListOf() } += edge.caller
                    SymbolKind.FUNCTION -> methodOverrides.getOrPut(edge.callee) { mutableListOf() } += edge.caller
                    else -> {}
                }
            else -> {}
        }
    }
    val result = HashMap<Int, List<Int>>()
    for (method in methodOverrides.keys) {
        val implementations = LinkedHashSet<Int>()
        val queue = ArrayDeque(methodOverrides[method].orEmpty())
        while (queue.isNotEmpty()) {
            queue.removeFirst().let {
                if (it != method && implementations.add(it)) queue += methodOverrides[it].orEmpty()
            }
        }
        if (implementations.isNotEmpty()) result[method] = implementations.toList()
    }
    for ((base, methods) in members) {
        val descendants = LinkedHashSet<Int>()
        val queue = ArrayDeque(subclasses[base].orEmpty())
        while (queue.isNotEmpty()) queue.removeFirst().let { if (descendants.add(it)) queue += subclasses[it].orEmpty() }
        if (descendants.isEmpty()) continue
        for (method in methods) {
            if (resolvesOverrides(method)) continue
            val name = graph.nodes[method].name
            val implementations =
                descendants
                    .flatMap { members[it].orEmpty() }
                    .filter { !resolvesOverrides(it) && graph.nodes[it].name == name }
            if (implementations.isNotEmpty()) result[method] = (result[method].orEmpty() + implementations).distinct()
        }
    }
    return result
}

/** Adds an INHERITS edge from each called base method to its implementations, as if the base method called them. */
private fun Map<Int, List<CallGraphEdge>>.mergeDispatch(overrides: Map<Int, List<Int>>): Map<Int, List<CallGraphEdge>> =
    toMutableMap().apply {
        overrides.forEach { (method, implementations) ->
            merge(method, implementations.map { CallGraphEdge(method, it, RelationKind.INHERITS) }) { a, b -> a + b }
        }
    }
