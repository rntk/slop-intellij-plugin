package dev.insight.apilog

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.core.ApiExchange
import dev.insight.core.ApiTrafficLog

internal enum class ApiLogPart(
    val title: String,
) {
    EXCHANGE("Request and response"),
    REQUEST("Request"),
    RESPONSE("Response"),
}

internal data class PreparedExchangeView(
    val structured: JsonElement,
    val rawText: String,
)

/** How the outcome of an exchange is shown in the list. */
internal enum class ExchangeOutcomeStyle { PENDING, FAILED, OK }

internal data class ExchangeOutcome(
    val text: String,
    val style: ExchangeOutcomeStyle,
)

internal fun exchangeOutcome(exchange: ApiExchange): ExchangeOutcome =
    when {
        exchange.pending -> ExchangeOutcome("…", ExchangeOutcomeStyle.PENDING)
        exchange.failed -> ExchangeOutcome(exchange.status?.toString() ?: "ERR", ExchangeOutcomeStyle.FAILED)
        else -> ExchangeOutcome(exchange.status.toString(), ExchangeOutcomeStyle.OK)
    }

internal fun formatDuration(ms: Long) = if (ms < 1000) "$ms ms" else "%.1f s".format(ms / 1000.0)

internal fun formatSize(body: String) = body.length.let { if (it < 1024) "$it B" else "%.1f KB".format(it / 1024.0) }

/** The text the tree's speed search matches for a node. */
internal fun speedSearchText(
    exchange: ApiExchange,
    part: ApiLogPart,
    summaryOf: (ApiExchange) -> String = ::exchangeSummary,
): String =
    when (part) {
        ApiLogPart.EXCHANGE -> "#${exchange.id} ${exchange.status ?: "ERR"} ${summaryOf(exchange)}"
        ApiLogPart.REQUEST -> "Request ${exchange.method}"
        ApiLogPart.RESPONSE -> "Response ${exchange.status ?: exchange.error.orEmpty()}"
    }

/** The grey detail after "Response" in the tree: status, size and error, whichever exist. */
internal fun responseDetail(exchange: ApiExchange): String =
    listOfNotNull(exchange.status?.let { "HTTP $it" }, exchange.responseBody?.let(::formatSize), exchange.error)
        .joinToString(" · ")

internal fun requestCountLabel(
    total: Int,
    failed: Int,
) = "$total requests" + if (failed > 0) ", $failed failed" else ""

/** A one-line hint of what was asked, so related requests are easy to spot in a long list. */
internal fun exchangeSummary(exchange: ApiExchange): String {
    val request = runCatching { JsonParser.parseString(exchange.requestBody).asJsonObject }.getOrNull() ?: return ""
    val messages = request.getAsJsonArray("messages")
    val questions = request.getAsJsonObject("questions")
    val text =
        when {
            messages != null -> {
                val last = messages.lastOrNull { it.isJsonObject }?.asJsonObject
                "${messages.size()} msgs" + (last?.let { " · ${it.string("role")}: ${it.string("content")}" } ?: "")
            }
            questions != null -> "questions: ${questions.keySet().joinToString(", ")}"
            else -> ""
        }
    return text.replace(WHITESPACE, " ").let { if (it.length > 120) it.take(119) + "…" else it }
}

private val WHITESPACE = Regex("\\s+")

/**
 * Remembers [exchangeSummary] per exchange so painting and speed search, which ask on every pass, parse each request
 * body once. Entries are keyed by id and checked against the body instance, so a cleared log that reuses an id is not
 * served a stale summary. Not thread-safe.
 */
internal class ExchangeSummaryCache(
    private val summarize: (ApiExchange) -> String = ::exchangeSummary,
) : (ApiExchange) -> String {
    private val entries = HashMap<Long, Pair<String, String>>()

    val size get() = entries.size

    override fun invoke(exchange: ApiExchange): String {
        entries[exchange.id]?.takeIf { it.first === exchange.requestBody }?.let { return it.second }
        return summarize(exchange).also { entries[exchange.id] = exchange.requestBody to it }
    }

    /** Drops summaries of exchanges no longer in [current]. */
    fun retain(current: Collection<ApiExchange>) {
        val ids = current.mapTo(HashSet()) { it.id }
        entries.keys.retainAll(ids)
    }
}

private fun JsonObject.string(name: String) = get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

/** Builds both the structured JSON subtree and pretty-printed raw text for a selected log node off the EDT. */
internal fun prepareExchangeView(
    exchange: ApiExchange,
    part: ApiLogPart,
): PreparedExchangeView {
    val json = ApiTrafficLog.toJson(exchange)
    val structured: JsonElement =
        when (part) {
            ApiLogPart.EXCHANGE -> json
            ApiLogPart.REQUEST -> json.getAsJsonObject("request")
            ApiLogPart.RESPONSE ->
                JsonObject().apply {
                    json.get("response")?.let { add("response", it) }
                    exchange.error?.let { addProperty("error", it) }
                }
        }
    val rawText =
        when (part) {
            ApiLogPart.EXCHANGE -> ApiTrafficLog.toText(exchange)
            ApiLogPart.REQUEST ->
                buildString {
                    appendLine("${exchange.method} ${exchange.url}")
                    exchange.requestHeaders.forEach { (name, value) -> appendLine("$name: $value") }
                    appendLine()
                    append(ApiTrafficLog.pretty(exchange.requestBody))
                }
            ApiLogPart.RESPONSE ->
                buildString {
                    exchange.status?.let { appendLine("HTTP $it") }
                    exchange.responseHeaders.forEach { (name, value) -> appendLine("$name: $value") }
                    exchange.error?.let { appendLine("Error: $it") }
                    appendLine()
                    append(ApiTrafficLog.pretty(exchange.responseBody))
                }
        }
    return PreparedExchangeView(structured, rawText)
}
