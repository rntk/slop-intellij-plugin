package dev.insight.apilog

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import dev.insight.core.ApiExchange
import dev.insight.core.ApiTrafficLog
import java.io.StringReader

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

/**
 * A one-line hint of what was asked, so related requests are easy to spot in a long list. Streams the body and skips
 * everything but message roles and contents and question names, so tool schemas and other large parts of a request
 * are never built into a JSON tree.
 */
internal fun exchangeSummary(exchange: ApiExchange): String {
    val text = runCatching { requestSummary(exchange.requestBody) }.getOrNull() ?: return ""
    return text.replace(WHITESPACE, " ").let { if (it.length > 120) it.take(119) + "…" else it }
}

private fun requestSummary(body: String): String {
    JsonReader(StringReader(body)).use { reader ->
        reader.isLenient = true
        if (reader.peek() != JsonToken.BEGIN_OBJECT) return ""
        var messages: String? = null
        var questions: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "messages" -> messages = reader.messagesSummary()
                "questions" -> questions = reader.questionNames()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        if (reader.peek() != JsonToken.END_DOCUMENT) return ""
        return when {
            messages != null -> messages
            questions != null -> "questions: $questions"
            else -> ""
        }
    }
}

/** "N msgs · role: content" of the last object message, or null when the value is not an array. */
private fun JsonReader.messagesSummary(): String? {
    if (peek() != JsonToken.BEGIN_ARRAY) return null.also { skipValue() }
    var count = 0
    var last: Pair<String, String>? = null
    beginArray()
    while (hasNext()) {
        count++
        if (peek() != JsonToken.BEGIN_OBJECT) {
            skipValue()
            continue
        }
        var role = ""
        var content = ""
        beginObject()
        while (hasNext()) {
            when (nextName()) {
                "role" -> role = primitiveOrEmpty()
                "content" -> content = primitiveOrEmpty()
                else -> skipValue()
            }
        }
        endObject()
        last = role to content
    }
    endArray()
    return "$count msgs" + (last?.let { (role, content) -> " · $role: $content" } ?: "")
}

/** The comma-separated keys of an object value, or null when the value is not an object. */
private fun JsonReader.questionNames(): String? {
    if (peek() != JsonToken.BEGIN_OBJECT) return null.also { skipValue() }
    val names = mutableListOf<String>()
    beginObject()
    while (hasNext()) {
        names += nextName()
        skipValue()
    }
    endObject()
    return names.joinToString(", ")
}

private fun JsonReader.primitiveOrEmpty(): String =
    when (peek()) {
        JsonToken.STRING, JsonToken.NUMBER -> nextString()
        JsonToken.BOOLEAN -> nextBoolean().toString()
        else -> "".also { skipValue() }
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
