package dev.insight.canvas

import com.google.gson.JsonObject
import dev.insight.agent.CallAllowance
import dev.insight.agent.ToolInputException
import dev.insight.agent.lenientInt
import dev.insight.agent.optionalStringArg
import dev.insight.agent.stringArg
import dev.insight.callgraph.TraceStop
import dev.insight.callgraph.renderCallerTrace
import dev.insight.callgraph.traceCallers
import dev.insight.llm.JsonSchemas

/** Levels trace_callers follows by default, and at most. */
private const val TRACE_DEPTH = 6
private const val TRACE_MAX_DEPTH = 12

/** Caller searches one trace may make; each searches the whole project. */
internal const val TRACE_LOOKUPS = 30

/** Chains trace_callers lists, and opens at most. */
private const val TRACE_CHAINS = 8
private const val TRACE_MAX_OPEN = 3

/**
 * Traces a symbol's callers up to entry points with [traceCallers] over [CanvasGraph.callers], and optionally opens the
 * first chains as cards, each entry point first, counted against [opened].
 */
internal class TraceCallersTool(
    private val canvas: CanvasToolContext,
    private val graph: CanvasGraph,
    private val opened: CallAllowance,
    private val maxLookups: Int = TRACE_LOOKUPS,
) : CanvasTool(
        "trace_callers",
        "Trace who calls a function, level by level across the whole project, up to entry points: functions nothing in " +
            "the project calls (main, handlers, framework callbacks, tests). Returns a caller tree with symbol #ids and " +
            "the chains from entry points down to the function. With open_chains, opens the first chains as cards, " +
            "entry point first, so they can be walked. For a path between two known symbols use call_path.",
        JsonSchemas.obj(
            "id" to JsonSchemas.integer(description = "Symbol id of the function; omit to trace the symbol card names."),
            "card" to canvas.cardParameter,
            "max_depth" to JsonSchemas.integer(description = "Most caller levels (default $TRACE_DEPTH, at most $TRACE_MAX_DEPTH)."),
            "open_chains" to
                JsonSchemas.integer(description = "How many chains to open as cards (default 0, at most $TRACE_MAX_OPEN)."),
            "from_card" to
                JsonSchemas.string(
                    description = "The card opened chains attach to: \"$CANVAS_CURRENT\" (default), \"$CANVAS_ROOT\" or a card id.",
                ),
            required = emptyList(),
            additionalProperties = false,
        ),
    ) {
    override suspend fun call(arguments: JsonObject): String {
        val target =
            arguments.symbolId("id", required = false) ?: run {
                val id = canvas.card(arguments.optionalStringArg("card"))
                val source = canvas.actions.loadSource(id)
                val whole =
                    canvas.actions.session
                        .card(id)
                        ?.wholeFile != false
                source?.node?.takeIf { !whole }
                    ?: throw ToolInputException("${canvas.name(id)} does not show a single symbol; pass id (find_symbols gives ids).")
            }
        val depth = (arguments.lenientInt("max_depth") ?: TRACE_DEPTH).coerceIn(1, TRACE_MAX_DEPTH)
        val open = (arguments.lenientInt("open_chains") ?: 0).coerceIn(0, TRACE_MAX_OPEN)
        val name = { id: Int -> "#$id ${canvas.actions.target(id)?.name ?: ""}".trim() }
        val trace = graph.tracing("Tracing callers of ${name(target)}") { traceCallers(target, depth, maxLookups, graph::callers) }
        val describe = { id: Int -> canvas.actions.target(id)?.label ?: "symbol" }
        val chains = trace.chains(TRACE_CHAINS)
        return buildString {
            append("Callers of ${name(target)}, up to $depth levels (${trace.lookups} searches):\n")
            append(renderCallerTrace(trace, describe)).append('\n')
            if (chains.isEmpty()) {
                if (trace.stops[target] == TraceStop.ENTRY) {
                    append(
                        "No callers found in the project. It may be called through an interface, callback, reflection or framework wiring.",
                    )
                } else {
                    append("No caller chains found. The search did not establish whether this symbol has callers.")
                }
                return@buildString
            }
            append("\nChains, outermost first:\n")
            chains.forEachIndexed { index, chain -> append("${index + 1}. ${chain.joinToString(" → ", transform = name)}\n") }
            if (open == 0) return@buildString
            val start = canvas.card(arguments.optionalStringArg("from_card"))
            var first: CanvasCard? = null
            for ((index, chain) in chains.take(open).withIndex()) {
                val (cards, problem) = canvas.openChain(start, chain, opened, anchorFirst = true)
                if (first == null) first = cards.firstOrNull()
                append("\nChain ${index + 1} ")
                append(if (cards.isEmpty()) "not opened" else "opened: " + cards.joinToString(" → ") { "${it.title} [card ${it.id}]" })
                problem?.let { append("; stopped: $it") }
            }
            first?.let { canvas.actions.show(it.id) }
        }.trimEnd()
    }
}

/** Points the developer at a card, or a line in it, through [CanvasActions.focus]. */
internal class FocusCardTool(
    private val canvas: CanvasToolContext,
) : CanvasTool(
        "focus_card",
        "Move the view to a card and select it, to point the developer at it; with line, scroll its code to that line. " +
            "Changes only the view. Point at code this way instead of quoting it.",
        JsonSchemas.obj(
            "card" to canvas.cardParameter,
            "line" to JsonSchemas.integer(description = "1-based line in the card's file to scroll to."),
            required = listOf("card"),
            additionalProperties = false,
        ),
    ) {
    override suspend fun call(arguments: JsonObject): String {
        val id = canvas.card(arguments.stringArg("card"))
        val line = arguments.lenientInt("line")
        if (line != null && line < 1) throw ToolInputException("line must be 1 or more.")
        canvas.actions.focus(id, line)
        val card = canvas.actions.session.card(id) ?: throw ToolInputException("Card $id was closed.")
        return "Focused card ${card.id}: ${describe(card)}${line?.let { ", line $it" }.orEmpty()}."
    }
}

/** Characters of a card chat's reply that ask_card_chat returns. */
private const val CARD_REPLY_CHARS = 4_000

/** Sends a request to a card's chat through [CanvasActions.askCard] and returns its reply. */
internal class AskCardChatTool(
    private val canvas: CanvasToolContext,
) : CanvasTool(
        "ask_card_chat",
        "Send a request to one card's chat, which works on it with that card and its chain as context and answers in " +
            "that card, where the developer sees it; returns the reply. Use it for questions about one card or the " +
            "path leading to it; for research across files use delegate_task.",
        JsonSchemas.obj(
            "card" to canvas.cardParameter,
            "request" to
                JsonSchemas.string(
                    minLength = 1,
                    description = "The request, written as the developer would ask it, self-contained.",
                ),
            required = listOf("card", "request"),
            additionalProperties = false,
        ),
    ) {
    override suspend fun call(arguments: JsonObject): String {
        val id = canvas.card(arguments.stringArg("card"))
        val reply = canvas.actions.askCard(id, arguments.stringArg("request").trim()).trim()
        if (reply.isEmpty()) return "${canvas.name(id)}'s chat gave no reply."
        return "Reply of ${canvas.name(id).lowercase()}'s chat (shown there):\n" + clip(reply, CARD_REPLY_CHARS)
    }
}
