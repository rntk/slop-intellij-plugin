package dev.insight.callgraph

/**
 * One place that uses a symbol: [caller] is the graph id of the declaration containing it, [path] and 1-based [line] the
 * site, and [call] tells a call from another reference (a callback passed on, a registration).
 */
data class CallerSite(
    val caller: Int,
    val path: String? = null,
    val line: Int? = null,
    val call: Boolean = true,
)

/**
 * The direct callers of one symbol. [truncated] tells the search stopped before finding all of them. A non-null
 * [terminal] says why the symbol is not followed further up (such as file-level code or an external declaration);
 * its [sites] are then ignored.
 */
data class CallerLookup(
    val sites: List<CallerSite>,
    val truncated: Boolean = false,
    val terminal: String? = null,
)

/** Why a traced symbol has no callers listed above it. */
enum class TraceStop {
    /** No project code calls or references it: main, a handler, a framework callback, a test. */
    ENTRY,

    /** The search stopped before finding a usable caller. */
    TRUNCATED,

    /** The lookup said it is not followed further, see [CallerTrace.terminals]. */
    TERMINAL,

    /** The trace reached its depth limit here. */
    DEPTH,

    /** The trace ran out of lookups before reaching it. */
    BUDGET,
}

/**
 * Callers of [target], traced upward breadth first: [callers] maps each looked-up symbol to its distinct caller sites,
 * [stops] tells why a symbol is not followed further, [terminals] the lookup's reason for [TraceStop.TERMINAL], and
 * [truncated] the symbols whose search was cut. [lookups] counts the searches made.
 */
data class CallerTrace(
    val target: Int,
    val callers: Map<Int, List<CallerSite>>,
    val stops: Map<Int, TraceStop>,
    val terminals: Map<Int, String> = emptyMap(),
    val truncated: Set<Int> = emptySet(),
    val lookups: Int = 0,
) {
    /** Every symbol in the trace, the target included. */
    val symbols: Set<Int> get() = linkedSetOf(target) + callers.keys + callers.values.flatten().map { it.caller } + stops.keys

    /** Symbols no project code calls, found by the trace. */
    val entries: List<Int> get() = stops.filterValues { it == TraceStop.ENTRY }.keys.filter { it != target }

    /**
     * Up to [max] caller chains, each outermost first and ending with [target]: chains from entry points first, then
     * those cut by a limit; shorter chains first within each group. Each chain follows one caller per step without
     * repeating a symbol.
     */
    fun chains(max: Int): List<List<Int>> {
        require(max >= 0)
        if (max == 0) return emptyList()
        val complete = mutableListOf<List<Int>>()
        val partial = mutableListOf<List<Int>>()
        val above = callers.mapValues { (_, sites) -> sites.map { it.caller }.distinct() }
        val pending = ArrayDeque<List<Int>>()
        pending.addLast(listOf(target))
        val queued = mutableMapOf<Pair<Int, Int?>, Int>()

        // A cycle can make an entry reachable from one prefix but not another ending at the
        // same symbol. Walk back from entries, excluding the prefix, to rank all next steps.
        val roots = entries
        val callees = mutableMapOf<Int, MutableList<Int>>()
        for ((callee, ids) in above) {
            for (caller in ids) callees.getOrPut(caller) { mutableListOf() }.add(callee)
        }

        fun entryDistances(path: List<Int>): Map<Int, Int> {
            if (roots.isEmpty()) return emptyMap()
            val distances = roots.associateWithTo(mutableMapOf()) { 0 }
            val frontier = ArrayDeque(roots)
            while (frontier.isNotEmpty()) {
                val caller = frontier.removeFirst()
                for (callee in callees[caller].orEmpty()) {
                    if (callee in distances || callee in path) continue
                    distances[callee] = distances.getValue(caller) + 1
                    frontier.addLast(callee)
                }
            }
            return distances
        }

        // Breadth first gives shortest paths first in both groups. Once max prefixes at a
        // symbol have equally short routes to an entry, later ones cannot improve the result.
        while (pending.isNotEmpty()) {
            val path = pending.removeFirst()
            val top = path.last()
            val next = above[top].orEmpty().filter { it !in path }
            if (next.isEmpty()) {
                if (path.size == 1) return emptyList()
                if (stops[top] == TraceStop.ENTRY) {
                    complete += path.reversed()
                    if (complete.size == max) return complete
                } else if (partial.size < max) {
                    partial += path.reversed()
                }
                continue
            }
            val distances = entryDistances(path)
            for (caller in next) {
                val key = caller to distances[caller]
                val count = queued[key] ?: 0
                if (count >= max) continue
                queued[key] = count + 1
                pending.addLast(path + caller)
            }
        }
        return complete + partial.take(max - complete.size)
    }
}

/**
 * Traces [target]'s callers upward, level by level, until symbols with no callers, [maxDepth] levels, or [maxLookups]
 * calls of [lookup]. Pure: [lookup] is the only way it learns about the code.
 */
suspend fun traceCallers(
    target: Int,
    maxDepth: Int,
    maxLookups: Int,
    lookup: suspend (Int) -> CallerLookup,
): CallerTrace {
    require(maxDepth >= 1 && maxLookups >= 1)
    val callers = LinkedHashMap<Int, List<CallerSite>>()
    val stops = LinkedHashMap<Int, TraceStop>()
    val terminals = HashMap<Int, String>()
    val truncated = LinkedHashSet<Int>()
    val seen = hashSetOf(target)
    var lookups = 0
    var frontier = listOf(target)
    var depth = 0
    while (frontier.isNotEmpty()) {
        if (depth >= maxDepth) {
            frontier.forEach { stops[it] = TraceStop.DEPTH }
            break
        }
        val next = mutableListOf<Int>()
        for (id in frontier) {
            if (lookups >= maxLookups) {
                stops[id] = TraceStop.BUDGET
                continue
            }
            lookups++
            val found = lookup(id)
            if (found.terminal != null) {
                stops[id] = TraceStop.TERMINAL
                terminals[id] = found.terminal
                continue
            }
            if (found.truncated) truncated += id
            val sites = found.sites.filter { it.caller != id }.distinctBy { Triple(it.caller, it.path, it.line) }
            if (sites.isEmpty()) {
                stops[id] = if (found.truncated) TraceStop.TRUNCATED else TraceStop.ENTRY
                continue
            }
            callers[id] = sites
            for (caller in sites.map { it.caller }.distinct()) {
                if (seen.add(caller)) next += caller
            }
        }
        frontier = next
        depth++
    }
    return CallerTrace(target, callers, stops, terminals, truncated, lookups)
}

/**
 * [trace] as an indented caller tree for a model, at most [maxLines] lines: each caller with its id, [describe]d, and
 * the site of its use, marked where the trace stopped. A symbol listed twice says so instead of repeating its callers.
 */
fun renderCallerTrace(
    trace: CallerTrace,
    describe: (Int) -> String,
    maxLines: Int = 80,
): String {
    val lines = mutableListOf<String>()
    var cut = 0
    val expanded = hashSetOf<Int>()

    fun add(line: String) {
        if (lines.size < maxLines) lines += line else cut++
    }

    fun stopNote(id: Int): String =
        when (trace.stops[id]) {
            TraceStop.ENTRY -> " [entry point: no callers in the project]"
            TraceStop.TRUNCATED -> " [search truncated before finding a usable caller]"
            TraceStop.TERMINAL -> " [not followed: ${trace.terminals[id]}]"
            TraceStop.DEPTH -> " [depth limit; trace it to go further]"
            TraceStop.BUDGET -> " [not searched: search limit reached]"
            null -> ""
        } + if (id in trace.truncated && trace.stops[id] != TraceStop.TRUNCATED) " [more callers exist than were searched]" else ""

    fun walk(
        id: Int,
        depth: Int,
        path: Set<Int>,
    ) {
        for (site in trace.callers[id].orEmpty()) {
            val caller = site.caller
            val where = site.path?.let { " — ${if (site.call) "call" else "reference"} at $it${site.line?.let { l -> ":$l" }.orEmpty()}" }
            val head = "  ".repeat(depth) + "← #$caller ${describe(caller)}${where.orEmpty()}"
            when {
                caller in path -> add("$head [loop]")
                caller in expanded && trace.callers[caller] != null -> add("$head [callers listed above]")
                else -> {
                    add(head + stopNote(caller))
                    if (expanded.add(caller)) walk(caller, depth + 1, path + caller)
                }
            }
        }
    }
    add("#${trace.target} ${describe(trace.target)}${stopNote(trace.target)}")
    expanded += trace.target
    walk(trace.target, 1, setOf(trace.target))
    if (cut > 0) lines += "[$cut more lines not shown]"
    return lines.joinToString("\n")
}
