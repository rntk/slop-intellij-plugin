package dev.insight.core

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.logger
import com.intellij.util.concurrency.AppExecutorUtil
import java.io.IOException
import java.io.UncheckedIOException
import java.net.URI
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.TreeMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/** One HTTP attempt: the raw request and the response (or failure) it got. Retries are separate exchanges. */
data class ApiExchange(
    val id: Long,
    val api: String,
    val startedAt: Instant,
    val method: String,
    val url: String,
    val attempt: Int,
    val requestHeaders: Map<String, String>,
    val requestBody: String,
    val durationMs: Long? = null,
    val status: Int? = null,
    val responseHeaders: Map<String, String> = emptyMap(),
    val responseBody: String? = null,
    /** Transport failure, cancellation, or a response the client could not use. */
    val error: String? = null,
) {
    val pending get() = durationMs == null
    val failed get() = error != null || (status != null && status !in 200..299)
}

/**
 * Records raw API traffic for debugging: request and response bodies, paired per HTTP attempt.
 * Keeps the newest [maxEntries] in memory and appends completed exchanges to [file] as JSON lines,
 * reading them back on first use of [entries], so a log that is never shown stays unread. Recording a call only counts the
 * file, and once the last listener goes, [releaseExecutor] drops the history again.
 * Sensitive request and response headers (credentials, API keys, cookies) and URL query strings or user-info are
 * never recorded.
 * Thread-safe; listeners run on the recording thread.
 */
class ApiTrafficLog(
    val api: String,
    val file: Path? = null,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val releaseExecutor: Executor = Executor { AppExecutorUtil.getAppExecutorService().execute(it) },
    private val recordingEnabled: () -> Boolean,
) {
    constructor(api: String, file: Path? = null, maxEntries: Int = DEFAULT_MAX_ENTRIES) :
        this(api, file, maxEntries, recordingEnabled = { true })

    // Lock ordering: ioLock may acquire stateLock, never the reverse.
    private val stateLock = Any()
    private val ioLock = Any()
    private val entries = ArrayList<ApiExchange>()

    /** IDs of completed [entries] not written to [file], which must stay in memory; guarded by [stateLock]. */
    private val unsaved = HashSet<Long>()

    /** Immutable snapshot of [entries] while [loaded]; empty while unloaded; guarded by [stateLock]. */
    private var snapshot: List<ApiExchange> = emptyList()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val ids = AtomicLong()
    private var persisted = 0
    private var clearedThroughId = 0L

    /** Whether the last write failed, so an unwritable log is reported once rather than on every exchange. */
    private var writeFailed = false

    /**
     * Whether [entries] holds the history. Otherwise [file] is the history, and [entries] holds only calls not yet written to it.
     * Written under both [ioLock] and [stateLock].
     */
    @Volatile private var loaded = file == null

    /** Whether [ids] and [persisted] reflect [file], so calls can be recorded without loading the history; written under [ioLock]. */
    @Volatile private var counted = file == null

    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    /** Loads persisted history from disk if not already loaded; call off the EDT before reading [entries] on the UI thread. */
    fun preload() {
        synchronized(stateLock) {
            if (loaded) return
        }
        ensureLoaded()
    }

    fun entries(): List<ApiExchange> {
        synchronized(stateLock) {
            if (loaded) return snapshot
        }
        return ensureLoaded()
    }

    private fun ensureLoaded(): List<ApiExchange> {
        synchronized(ioLock) {
            synchronized(stateLock) {
                if (loaded) return snapshot
            }
            // Appends hold ioLock, so the file is stable while it is read; recording threads only wait for stateLock below.
            val history = file?.let { read(it, maxEntries) }
            return synchronized(stateLock) {
                if (history != null) {
                    // Calls not yet written (pending, or completed but not appended) win over the file.
                    val merged = newest(history.newest + entries)
                    entries.clear()
                    entries += merged
                    unsaved.retainAll(merged.mapTo(HashSet()) { it.id })
                    persisted = history.lines
                    ids.updateAndGet { maxOf(it, history.maxId) }
                }
                snapshot = entries.toList()
                loaded = true
                counted = true
                snapshot
            }
        }
    }

    /** Reads the IDs and line count of [file] without keeping its history, so recording a call does not load it. */
    private fun ensureCounted() {
        if (loaded || counted) return
        synchronized(ioLock) {
            if (loaded || counted) return
            file?.let { path ->
                val history = read(path, keep = 0)
                synchronized(stateLock) {
                    persisted = history.lines
                    ids.updateAndGet { maxOf(it, history.maxId) }
                }
            }
            counted = true
        }
    }

    /**
     * Drops the in-memory history of a file-backed log; [entries] reads it again from [file]. Calls not yet
     * written, whether in flight or because writing failed, stay in memory. Does nothing if a listener has subscribed again.
     * Waits for disk operations, so call it off the EDT.
     */
    private fun releaseIfUnused() {
        if (file == null || !loaded) return
        synchronized(ioLock) {
            if (!loaded) return
            synchronized(stateLock) {
                // subscribe also holds stateLock, so a new listener never loses the history it is about to show.
                if (listeners.isNotEmpty()) return
                entries.retainAll { it.pending || it.id in unsaved }
                snapshot = emptyList()
                loaded = false
            }
            // persisted and ids stayed current while loaded.
            counted = true
        }
    }

    /** The [maxEntries] highest IDs of [exchanges], the last occurrence of an ID winning, in ID order. */
    private fun newest(exchanges: List<ApiExchange>): List<ApiExchange> =
        exchanges
            .associateBy { it.id }
            .values
            .sortedBy { it.id }
            .takeLast(maxEntries)

    internal fun beginIfEnabled(
        request: HttpRequest,
        body: String,
        attempt: Int,
    ): ApiCall? = if (recordingEnabled()) begin(request, body, attempt) else null

    /** Records an in-flight request; complete it with [ApiCall.respond] or [ApiCall.fail]. */
    fun begin(
        request: HttpRequest,
        body: String,
        attempt: Int,
    ): ApiCall {
        ensureCounted()
        val exchange =
            synchronized(stateLock) {
                val exchange =
                    ApiExchange(
                        ids.incrementAndGet(),
                        api,
                        Instant.now(),
                        request.method(),
                        sanitizeUrl(request.uri()),
                        attempt,
                        redact(request.headers()),
                        body,
                    )
                entries += exchange
                if (entries.size > maxEntries) {
                    val evicted = entries.subList(0, entries.size - maxEntries)
                    evicted.forEach { unsaved -= it.id }
                    evicted.clear()
                }
                if (loaded) snapshot = entries.toList()
                exchange
            }
        notifyListeners()
        return ApiCall(this, exchange)
    }

    /**
     * Deletes the backing file (if configured) and clears in-memory history.
     * Throws [IOException] if deleting the backing file fails, leaving history intact.
     */
    fun clear() {
        synchronized(ioLock) {
            file?.let { Files.deleteIfExists(it) }
            writeFailed = false
            synchronized(stateLock) {
                // Keep history unloaded when backed by a file with no listeners so later calls still evict after append.
                loaded = file == null || listeners.isNotEmpty()
                counted = true
                persisted = 0
                clearedThroughId = ids.get()
                entries.clear()
                unsaved.clear()
                snapshot = emptyList()
            }
        }
        notifyListeners()
    }

    /** Adds [listener]; the returned function removes it, and removing the last listener releases the history in the background. */
    fun subscribe(listener: () -> Unit): () -> Unit {
        synchronized(stateLock) { listeners += listener }
        return {
            val release = synchronized(stateLock) { listeners.remove(listener) && listeners.isEmpty() }
            if (release) releaseExecutor.execute(::releaseIfUnused)
        }
    }

    internal fun complete(exchange: ApiExchange) {
        synchronized(stateLock) {
            // Calls started before Clear must not recreate deleted history, even if already evicted.
            if (exchange.id <= clearedThroughId) return
            val index = entries.indexOfFirst { it.id == exchange.id }
            if (index >= 0) {
                entries[index] = exchange
                if (file != null) unsaved += exchange.id
                if (loaded) snapshot = entries.toList()
            }
        }
        file?.let { path ->
            synchronized(ioLock) {
                val compact: Boolean
                val completedInMemory: List<ApiExchange>
                synchronized(stateLock) {
                    if (exchange.id <= clearedThroughId) return
                    compact = persisted >= maxEntries * 2
                    completedInMemory = if (compact) entries.filterNot { it.pending } else emptyList()
                }
                val compactionSnapshot =
                    when {
                        !compact -> null
                        loaded -> completedInMemory
                        // Released: the history is on disk. If it cannot be read, append rather than lose it.
                        else ->
                            read(
                                path,
                                maxEntries,
                            ).takeIf { it.complete }?.let { newest(it.newest + completedInMemory + exchange) }
                    }
                if (append(path, exchange, compactionSnapshot)) {
                    // Compaction either writes every completed in-memory call or supersedes older ones with maxEntries newer calls.
                    val settled =
                        if (compactionSnapshot != null) {
                            completedInMemory.mapTo(hashSetOf(exchange.id)) { it.id }.apply {
                                compactionSnapshot.forEach { add(it.id) }
                            }
                        } else {
                            hashSetOf(exchange.id)
                        }
                    synchronized(stateLock) {
                        unsaved -= settled
                        // Once written or superseded by compaction, a released log reads the calls back from disk.
                        if (!loaded) entries.removeIf { it.id in settled }
                    }
                }
            }
        }
        notifyListeners()
    }

    private fun notifyListeners() = listeners.forEach { it() }

    /** Writes [exchange], or all of [compactionSnapshot] in place of the file; false if that failed. */
    private fun append(
        path: Path,
        exchange: ApiExchange,
        compactionSnapshot: List<ApiExchange>?,
    ): Boolean {
        try {
            Files.createDirectories(path.toAbsolutePath().parent)
            // Compact the file once it holds twice the retained history, so it never grows without bound.
            if (compactionSnapshot != null) {
                replaceAtomically(path, compactionSnapshot)
                persisted = compactionSnapshot.size
            } else {
                Files.writeString(path, toJsonLine(exchange) + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
                persisted++
            }
            writeFailed = false
            return true
        } catch (e: IOException) {
            // Debug logging must never break an API call.
            if (writeFailed) {
                LOG.debug("Could not write API traffic log $path", e)
            } else {
                LOG.warn("Could not write API traffic log $path; further failures are logged at debug level", e)
            }
            writeFailed = true
            return false
        }
    }

    /** Writes [snapshot] to a sibling temp file and moves it over [path], so a crash never leaves a truncated log. */
    private fun replaceAtomically(
        path: Path,
        snapshot: List<ApiExchange>,
    ) {
        val temp = path.resolveSibling("${path.fileName}.tmp")
        try {
            Files.newBufferedWriter(temp).use { writer ->
                for (exchange in snapshot) {
                    writer.write(toJsonLine(exchange))
                    writer.newLine()
                }
            }
            try {
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: IOException) {
            runCatching { Files.deleteIfExists(temp) }
            throw e
        }
    }

    /** What [read] found in the log file: its [keep] highest IDs, its line count, and whether every line could be read from disk. */
    private class History(
        val newest: List<ApiExchange>,
        val lines: Int,
        val maxId: Long,
        val complete: Boolean,
    )

    /** Streams [path] line by line, keeping only the [keep] highest IDs rather than the whole file. */
    private fun read(
        path: Path,
        keep: Int,
    ): History {
        if (!Files.isRegularFile(path)) return History(emptyList(), 0, 0, complete = true)
        val newest = TreeMap<Long, ApiExchange>()
        var lines = 0
        var maxId = 0L
        var complete = true
        try {
            Files.newBufferedReader(path).useLines { sequence ->
                for (line in sequence) {
                    lines++
                    val exchange =
                        try {
                            fromJson(JsonParser.parseString(line).asJsonObject)
                        } catch (e: RuntimeException) {
                            LOG.debug("Skipping unreadable API traffic log line in $path", e)
                            continue
                        }
                    maxId = maxOf(maxId, exchange.id)
                    if (keep > 0) {
                        // Compaction can write a call whose own append follows, so an ID may repeat; it must take one slot only.
                        newest[exchange.id] = exchange
                        if (newest.size > keep) newest.pollFirstEntry()
                    }
                }
            }
        } catch (e: IOException) {
            LOG.warn("Could not read API traffic log $path", e)
            complete = false
        } catch (e: UncheckedIOException) {
            LOG.warn("Could not read API traffic log $path", e)
            complete = false
        }
        return History(newest.values.toList(), lines, maxId, complete)
    }

    companion object {
        private const val DEFAULT_MAX_ENTRIES = 500
        private val LOG = logger<ApiTrafficLog>()
        private val gson = GsonBuilder().disableHtmlEscaping().create()
        private val prettyGson =
            GsonBuilder()
                .disableHtmlEscaping()
                .setPrettyPrinting()
                .serializeNulls()
                .create()

        private val SCHEME_REDACTED_HEADERS = setOf("authorization", "proxy-authorization")
        private val REDACTED_HEADERS =
            setOf(
                "x-api-key",
                "api-key",
                "x-goog-api-key",
                "x-auth-token",
                "cookie",
                "set-cookie",
                "set-cookie2",
            )

        internal fun sanitizeUrl(uri: URI): String {
            if (uri.isOpaque) return uri.toString().substringBefore('?').substringBefore('#')
            val scheme = uri.scheme?.let { "$it:" }.orEmpty()
            if (uri.host != null) {
                val port = if (uri.port != -1) ":${uri.port}" else ""
                return "$scheme//${uri.host}$port${uri.rawPath.orEmpty()}"
            }
            val authority =
                uri.rawAuthority?.substringAfter('@')
                    ?: return uri.toString().substringBefore('?').substringBefore('#')
            return "$scheme//$authority${uri.rawPath.orEmpty()}"
        }

        internal fun redact(headers: HttpHeaders): Map<String, String> =
            headers.map().mapValues { (name, values) ->
                val lower = name.lowercase()
                // Redact API keys, auth tokens, and cookies in both request and response headers.
                // Keep the scheme ("Bearer") for debugging; a value without one is redacted whole.
                if (lower in SCHEME_REDACTED_HEADERS) {
                    values.joinToString(", ") { if (' ' in it.trim()) it.trim().substringBefore(' ') + " <redacted>" else "<redacted>" }
                } else if (lower in REDACTED_HEADERS) {
                    "<redacted>"
                } else {
                    values.joinToString(", ")
                }
            }

        /** Pretty-prints JSON bodies; anything else is returned unchanged. */
        fun pretty(body: String?): String {
            if (body.isNullOrBlank()) return body.orEmpty()
            return runCatching { prettyGson.toJson(JsonParser.parseString(body)) }.getOrDefault(body)
        }

        /** A self-contained JSON record of [exchange], with JSON bodies embedded as JSON. */
        fun toJson(exchange: ApiExchange): JsonObject =
            JsonObject().apply {
                addProperty("id", exchange.id)
                addProperty("api", exchange.api)
                addProperty("startedAt", exchange.startedAt.toString())
                exchange.durationMs?.let { addProperty("durationMs", it) }
                add(
                    "request",
                    JsonObject().apply {
                        addProperty("method", exchange.method)
                        addProperty("url", exchange.url)
                        addProperty("attempt", exchange.attempt)
                        add("headers", gson.toJsonTree(exchange.requestHeaders))
                        add("body", bodyJson(exchange.requestBody))
                    },
                )
                if (exchange.status != null || exchange.responseBody != null) {
                    add(
                        "response",
                        JsonObject().apply {
                            exchange.status?.let { addProperty("status", it) }
                            add("headers", gson.toJsonTree(exchange.responseHeaders))
                            exchange.responseBody?.let { add("body", bodyJson(it)) }
                        },
                    )
                }
                exchange.error?.let { addProperty("error", it) }
            }

        fun toPrettyJson(exchanges: List<ApiExchange>): String =
            prettyGson.toJson(
                com.google.gson
                    .JsonArray()
                    .apply { exchanges.forEach { add(toJson(it)) } },
            )

        /** A readable request/response transcript, convenient to paste into an issue or a coding agent. */
        fun toText(exchange: ApiExchange): String =
            buildString {
                appendLine(
                    "### ${exchange.api} #${exchange.id} — ${exchange.startedAt}" +
                        (exchange.durationMs?.let { " ($it ms)" } ?: " (pending)"),
                )
                appendLine()
                appendLine("REQUEST ${exchange.method} ${exchange.url}" + if (exchange.attempt > 0) " (retry ${exchange.attempt})" else "")
                exchange.requestHeaders.forEach { (name, value) -> appendLine("$name: $value") }
                appendLine("```json")
                appendLine(pretty(exchange.requestBody))
                appendLine("```")
                appendLine()
                appendLine("RESPONSE " + (exchange.status?.toString() ?: "—"))
                exchange.responseHeaders.forEach { (name, value) -> appendLine("$name: $value") }
                exchange.responseBody?.let {
                    appendLine("```json")
                    appendLine(pretty(it))
                    appendLine("```")
                }
                exchange.error?.let { appendLine("ERROR: $it") }
            }

        private fun bodyJson(body: String) =
            runCatching { JsonParser.parseString(body) }
                .getOrNull()
                ?.takeIf { it.isJsonObject || it.isJsonArray } ?: com.google.gson.JsonPrimitive(body)

        private fun toJsonLine(exchange: ApiExchange) = gson.toJson(toJson(exchange))

        private fun fromJson(json: JsonObject): ApiExchange {
            val request = json.getAsJsonObject("request")
            val response = json.getAsJsonObject("response")

            fun JsonObject.headers() = getAsJsonObject("headers")?.entrySet()?.associate { it.key to it.value.asString }.orEmpty()

            fun JsonObject.body() = get("body")?.let { if (it.isJsonPrimitive) it.asString else gson.toJson(it) }
            return ApiExchange(
                id = json["id"].asLong,
                api = json["api"].asString,
                startedAt = Instant.parse(json["startedAt"].asString),
                method = request["method"].asString,
                url = request["url"].asString,
                attempt = request["attempt"]?.asInt ?: 0,
                requestHeaders = request.headers(),
                requestBody = request.body().orEmpty(),
                durationMs = json["durationMs"]?.asLong ?: 0,
                status = response?.get("status")?.asInt,
                responseHeaders = response?.headers().orEmpty(),
                responseBody = response?.body(),
                error = json["error"]?.asString,
            )
        }
    }
}

/** An in-flight exchange started by [ApiTrafficLog.begin]. */
class ApiCall internal constructor(
    private val log: ApiTrafficLog,
    private val exchange: ApiExchange,
) {
    /** Records the response; [error] marks a response the client rejected (for example, malformed JSON). */
    fun respond(
        response: HttpResponse<String>,
        error: Throwable? = null,
    ) = log.complete(
        exchange.copy(
            durationMs = elapsed(),
            status = response.statusCode(),
            responseHeaders = ApiTrafficLog.redact(response.headers()),
            responseBody = response.body(),
            error = error?.let(::describe),
        ),
    )

    fun fail(error: Throwable) = log.complete(exchange.copy(durationMs = elapsed(), error = describe(error)))

    private fun elapsed() =
        java.time.Duration
            .between(exchange.startedAt, Instant.now())
            .toMillis()

    private fun describe(error: Throwable) =
        if (error is CancellationException) "Cancelled" else "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
}
