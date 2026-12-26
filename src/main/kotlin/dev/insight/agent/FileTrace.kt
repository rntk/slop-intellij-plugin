package dev.insight.agent

import com.google.gson.JsonObject
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.llm.CompletionRequest
import dev.insight.llm.LlmRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import java.util.Locale
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Immutable review evidence or current project content captured when a tool reads it. */
internal data class TraceFile(
    val path: String,
    val source: String? = null,
    val patch: String? = null,
    val before: String? = null,
    val after: String? = null,
    val project: String? = null,
)

internal data class TraceKey(
    val path: String,
    val kind: String,
)

/** One version of a file as a tool or review supplied it; only its measurements are sure to be on the heap. */
internal data class TraceDocument(
    val key: TraceKey,
    val content: CapturedText,
) {
    constructor(key: TraceKey, text: String) : this(key, CapturedText.of(text))

    /** Read back from disk when it was spilled; prefer [length] and [starts] where they are enough. */
    val text: String get() = content.text
    val length: Int get() = content.length
    val starts: IntArray get() = content.starts
}

internal data class TraceRequest(
    val number: Int,
    val state: String,
    val evidence: Map<TraceKey, List<IntRange>>,
    val unparsed: Int,
)

internal data class TraceSnapshot(
    val documents: Map<TraceKey, TraceDocument>,
    val requests: List<TraceRequest>,
    val reads: Map<String, List<String>>,
)

/** Turn-local and coroutine-scoped: concurrent summary/topic requests cannot leak into another chat. */
internal class FileTraceContext(
    val trace: FileTrace,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<FileTraceContext>
}

internal class FileTrace(
    val question: String,
    private val texts: CapturedTextPool? = null,
    private val changed: suspend () -> Unit = {},
) {
    private val documents = linkedMapOf<TraceKey, TraceDocument>()
    private val requests = mutableListOf<TraceRequest>()
    private val reads = linkedMapOf<String, MutableList<String>>()

    /** Bumped whenever a document is added or replaced; [changedAt] records the version that last touched each path. */
    private var version = 0
    private val changedAt = hashMapOf<String, Int>()

    /** Evidence found in each message of the previous request, reused while the documents it consulted are unchanged. */
    private var parsed: Map<Pair<LlmRole, String>, MessageEvidence> = hashMapOf()

    fun register(files: List<TraceFile>) {
        // Capturing hashes and may write each text, so it happens before taking the lock the EDT needs for a snapshot.
        val captured =
            files.flatMap { file ->
                listOf(
                    "Source" to file.source,
                    "Diff" to file.patch,
                    "Before" to file.before,
                    "After" to file.after,
                    "Project" to file.project,
                ).mapNotNull { (kind, text) -> text?.let { TraceKey(file.path, kind) to (texts?.share(it) ?: CapturedText.of(it)) } }
            }
        synchronized(this) { captured.forEach { (key, content) -> add(key, content) } }
    }

    private fun add(
        base: TraceKey,
        content: CapturedText,
    ) {
        val versions =
            if (base.kind == "Project") {
                documents.values.filter { it.key.path == base.path && it.key.kind.startsWith("Project") }
            } else {
                emptyList()
            }
        val key =
            versions.firstOrNull { it.content == content }?.key
                ?: if (versions.isEmpty()) base else base.copy(kind = "Project ${versions.size + 1}")
        if (documents[key]?.content != content) {
            documents[key] = TraceDocument(key, content)
            changedAt[base.path] = ++version
        }
    }

    @Synchronized fun snapshot() = TraceSnapshot(documents.toMap(), requests.toList(), reads.mapValues { it.value.toList() })

    /** Recorded before execution, so a stopped read remains visible even without a tool-result callback. */
    @Synchronized fun requestTool(
        name: String,
        arguments: JsonObject,
    ) {
        for (path in readPaths(name, arguments)) {
            reads.getOrPut(path) { mutableListOf() } +=
                "$name($arguments) — requested (no result yet)"
        }
    }

    @Synchronized fun tool(event: ToolCallEvent) {
        val call = "${event.name}(${event.arguments})"
        val paths =
            readPaths(event.name, event.arguments) +
                if (!event.failed && event.name == "search_text") {
                    event.result
                        .lineSequence()
                        .mapNotNull { projectSearchLine.matchEntire(it)?.groupValues?.get(1) }
                        .toList()
                } else {
                    emptyList()
                }
        for (path in paths.distinct()) {
            val entries = reads.getOrPut(path) { mutableListOf() }
            val pending = entries.indexOf("$call — requested (no result yet)")
            val result =
                call + if (event.failed) " — ${event.result}" else " — returned (coverage counts only subsequent accepted requests)"
            if (pending < 0) entries += result else entries[pending] = result
        }
    }

    private fun readPaths(
        name: String,
        arguments: JsonObject,
    ): List<String> {
        if (name in setOf("read_file", "point_to_code", "show_diff_source", "show_code_source")) {
            return listOfNotNull(arguments.string("path"))
        }
        val field =
            when (name) {
                "read_code" -> "ranges"
                "read_diff_files" -> "paths"
                else -> return emptyList()
            }
        val array = arguments.get(field)?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        return array
            .mapNotNull {
                if (name == "read_code") {
                    it.takeIf { it.isJsonObject }?.asJsonObject?.string("path")
                } else {
                    it.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                }
            }.distinct()
    }

    @Synchronized fun finish() {
        // The trace outlives its turn in the chat's trace list; the parse cache would pin every message string it saw.
        parsed = hashMapOf()
        for (entries in reads.values) {
            for (index in entries.indices) {
                entries[index] = entries[index].replace(" — requested (no result yet)", " — requested; no result before the turn ended")
            }
        }
    }

    suspend fun complete(
        request: CompletionRequest,
        complete: CompletionFn,
    ): Completion {
        // Extracting may read spilled documents back from disk, so it must not hold the lock the EDT needs.
        val state = synchronized(this) { ExtractionState(documents.toMap(), version, changedAt.toMap(), parsed) }
        val extracted = extractEvidence(request.messages, state)
        val record =
            synchronized(this) {
                // Replaced meanwhile by a concurrent request, or released by finish().
                if (parsed === state.parsed) parsed = extracted.parsed
                TraceRequest(requests.size + 1, "Sending", extracted.evidence, extracted.unparsed).also { requests += it }
            }
        changed()
        try {
            val result = complete(request)
            update(record, "Accepted")
            return result
        } catch (error: Throwable) {
            update(record, if (error is CancellationException) "Cancelled" else "Failed")
            throw error
        }
    }

    private suspend fun update(
        record: TraceRequest,
        state: String,
    ) {
        synchronized(this) { requests[record.number - 1] = record.copy(state = state) }
        changed()
    }
}

internal suspend fun tracedFileCompletion(
    files: List<TraceFile>,
    complete: CompletionFn,
): CompletionFn = tracedFileCompletion({ files }, complete)

/**
 * Like the list overload, but [files] is called only while a trace is recording, so an untraced run never reads the
 * source of every file in scope.
 */
internal suspend fun tracedFileCompletion(
    files: () -> List<TraceFile>,
    complete: CompletionFn,
): CompletionFn {
    val trace = currentCoroutineContext()[FileTraceContext]?.trace ?: return complete
    trace.register(files())
    return { request -> trace.complete(request, complete) }
}

internal fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
    val result = mutableListOf<IntRange>()
    for (range in ranges.filterNot { it.isEmpty() }.sortedBy { it.first }) {
        val last = result.lastOrNull()
        if (last != null && range.first <= last.last + 1) {
            result[result.lastIndex] = last.first..maxOf(last.last, range.last)
        } else {
            result += range
        }
    }
    return result
}

/** Intersection size for already merged ranges, without scanning every earlier excerpt for each source line. */
internal fun covered(
    ranges: List<IntRange>,
    range: IntRange,
): Int {
    if (range.isEmpty()) return 0
    var low = 0
    var high = ranges.size
    while (low < high) {
        val middle = (low + high) / 2
        if (ranges[middle].last < range.first) low = middle + 1 else high = middle
    }
    var result = 0
    for (index in low until ranges.size) {
        val item = ranges[index]
        if (item.first > range.last) break
        result += (minOf(item.last, range.last) - maxOf(item.first, range.first) + 1).coerceAtLeast(0)
    }
    return result
}

private fun JsonObject.string(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

internal fun traceCoverage(
    document: TraceDocument,
    ranges: List<IntRange>,
): String {
    val total = document.length - document.content.newlines(0 until document.length)
    if (total == 0) return "N/A (empty content)"
    val count = mergeRanges(ranges).sumOf { range -> range.last - range.first + 1 - document.content.newlines(range) }
    val percent = count * 100.0 / total
    if (count < total && percent > 99.9) return String.format(Locale.ROOT, ">99.9%% (%d/%d)", count, total)
    return String.format(Locale.ROOT, "%.1f%% (%d/%d)", percent, count, total)
}

internal data class TraceLineRange(
    val lines: IntRange,
    val partial: Boolean,
) {
    val label: String get() =
        (if (lines.first == lines.last) "${lines.first}" else "${lines.first}–${lines.last}") +
            if (partial) " (partial)" else ""
}

internal fun traceLineRanges(
    document: TraceDocument,
    ranges: List<IntRange>,
): List<TraceLineRange> {
    val merged = mergeRanges(ranges)
    val full = mutableListOf<IntRange>()
    val partial = mutableListOf<IntRange>()
    for ((index, start) in document.starts.withIndex()) {
        val end =
            document.starts.getOrNull(index + 1)?.minus(1)
                ?: (document.length - if (document.content.endsWithNewline) 1 else 0)
        val length = end - start
        val count = covered(merged, start until end)
        if (length > 0 && count == length) {
            full += (index + 1)..(index + 1)
        } else if (count > 0) {
            partial += (index + 1)..(index + 1)
        }
    }
    return (mergeRanges(full).map { TraceLineRange(it, false) } + mergeRanges(partial).map { TraceLineRange(it, true) })
        .sortedBy { it.lines.first }
}

internal fun traceLines(
    document: TraceDocument,
    ranges: List<IntRange>,
): String {
    val lines = traceLineRanges(document, ranges)

    fun format(partial: Boolean) = lines.filter { it.partial == partial }.joinToString(", ") { it.label.removeSuffix(" (partial)") }
    return listOf(format(false), format(true).takeIf { it.isNotEmpty() }?.let { "partial: $it" }.orEmpty())
        .filter { it.isNotEmpty() }
        .joinToString("; ")
        .ifEmpty { "None" }
}
