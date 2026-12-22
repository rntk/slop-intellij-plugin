package dev.insight.agent

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.llm.CompletionRequest
import dev.insight.llm.LlmMessage
import dev.insight.llm.LlmRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import java.io.StringReader
import java.util.Locale
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private val clippedLine = Regex("… \\[\\d+ more characters]$")
private val numberedLine = Regex("^\\s*(\\d+)\\| (.*)$")
private val numberedRow = Regex("^(\\d+)\\|(.*)$")
private val changedLine = Regex("^([ +\\-])\\s*(\\d+) (.*)$")
private val hunkHeader = Regex("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@.*")
private val projectReadHeader = Regex("^(.+) \\(lines \\d+-\\d+ of \\d+\\)$")
private val projectSearchLine = Regex("^(.+?):(\\d+): (.*)$")
private val focusedSourceLine = Regex("^(\\d+): (.*)$")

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

    private class MessageEvidence(
        val found: Map<TraceKey, List<IntRange>>,
        val unparsed: Int,
        val version: Int,
        /** Paths whose documents the message looked up, or null when it depends on every document. */
        val consulted: Set<String>?,
    )

    /** What [extract] reads, copied so that it can run without the lock. [parsed] is never modified once published. */
    private class ExtractionState(
        val documents: Map<TraceKey, TraceDocument>,
        val version: Int,
        val changedAt: Map<String, Int>,
        val parsed: Map<Pair<LlmRole, String>, MessageEvidence>,
    ) {
        fun isCurrent(evidence: MessageEvidence): Boolean =
            if (evidence.consulted == null) {
                evidence.version == version
            } else {
                evidence.consulted.all { (changedAt[it] ?: 0) <= evidence.version }
            }
    }

    private class Extraction(
        val evidence: Map<TraceKey, List<IntRange>>,
        val unparsed: Int,
        val parsed: Map<Pair<LlmRole, String>, MessageEvidence>,
    )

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
        val extracted = extract(request, state)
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

    /**
     * Only data messages are inspected. Every excerpt must match the captured source at its stated coordinates. Each
     * request resends the whole conversation, so a message's evidence is cached until a document it consulted changes.
     */
    private fun extract(
        request: CompletionRequest,
        state: ExtractionState,
    ): Extraction {
        val documents = state.documents
        var found = linkedMapOf<TraceKey, MutableList<IntRange>>()
        var unparsed = 0

        // Paths looked up while parsing one message; null while mapping patches, which is not cached.
        var consulted: MutableSet<String>? = null
        var readsAll = false

        // Texts consulted by this extraction, so checking many lines of a spilled document reads it back once.
        val texts = hashMapOf<TraceKey, String>()

        fun text(document: TraceDocument): String = texts.getOrPut(document.key) { document.text }

        fun document(key: TraceKey): TraceDocument? {
            consulted?.add(key.path)
            return documents[key]
        }

        fun add(
            key: TraceKey,
            start: Int,
            shown: String,
        ) {
            val document = document(key) ?: return
            if (start < 0 || start > document.length || !text(document).startsWith(shown, start)) return
            if (shown.isNotEmpty()) found.getOrPut(key) { mutableListOf() } += start until start + shown.length
        }

        fun line(
            key: TraceKey,
            number: Int,
            shown: String,
            trimmed: Boolean = false,
        ) {
            val document = document(key) ?: return
            val start = document.starts.getOrNull(number - 1) ?: return
            val text = text(document)
            val original = text.substring(start, text.indexOf('\n', start).let { if (it < 0) text.length else it })
            val offset = if (trimmed) original.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0) else 0
            val available = original.substring(offset)
            val content =
                if (available.startsWith(shown)) {
                    shown
                } else {
                    val marker = clippedLine.find(shown) ?: return
                    shown.substring(0, marker.range.first).takeIf { available.startsWith(it) } ?: return
                }
            add(key, start + offset, content)
        }

        fun projectLine(
            path: String,
            number: Int,
            shown: String,
            trimmed: Boolean = false,
        ) {
            consulted?.add(path)
            for (key in documents.keys) {
                if (key.path == path && key.kind.startsWith("Project")) {
                    line(key, number, shown, trimmed)
                }
            }
        }

        fun visit(value: JsonElement) {
            if (value.isJsonArray) {
                value.asJsonArray.forEach(::visit)
                return
            }
            if (!value.isJsonObject) return
            val obj = value.asJsonObject
            val path = obj.string("path")
            if (path != null) {
                val key = TraceKey(path, "Source")
                val startLine = obj.integer("start_line") ?: 1
                for (field in listOf("code", "excerpt")) {
                    obj.string(field)?.let { code ->
                        // Summary evidence numbers each code line with its file line; other tools send the raw code.
                        val rows = code.split('\n').map { numberedRow.matchEntire(it) }
                        if (field == "code" && code.isNotEmpty() && rows.none { it == null }) {
                            rows.forEach { match -> line(key, match!!.groupValues[1].toInt(), match.groupValues[2]) }
                        } else {
                            document(key)?.starts?.getOrNull(startLine - 1)?.let { add(key, it, code) }
                        }
                    }
                }
                obj.string("text")?.let { text ->
                    if (obj.has("line")) {
                        line(key, obj.integer("line") ?: 0, text, trimmed = true)
                    } else {
                        for (row in text.split('\n')) {
                            val match = numberedLine.matchEntire(row) ?: continue
                            line(key, match.groupValues[1].toIntOrNull() ?: 0, match.groupValues[2])
                        }
                    }
                }
                obj.string("patch")?.let { patch ->
                    val diff = TraceKey(path, "Diff")
                    val offset = obj.integer("offset") ?: 0
                    // Summary evidence and read_diff_files number each patch line; other tools send the raw patch.
                    val rows = patch.split('\n').map { numberedRow.matchEntire(it) }
                    if (patch.isEmpty() || rows.any { it == null }) {
                        add(diff, offset, patch.removeSuffix("\n"))
                    } else {
                        rows.forEachIndexed { index, match ->
                            val content = match!!.groupValues[2]
                            // The rest of a line split by the previous page starts at the raw offset, not at its line's start.
                            if (index == 0 &&
                                obj.get("first_line_continues")?.takeIf { it.isJsonPrimitive }?.asString == "true"
                            ) {
                                add(diff, offset, content)
                            } else {
                                line(diff, match.groupValues[1].toInt(), content)
                            }
                        }
                    }
                }
                // read_change_nodes returns numbered changed lines, not a complete function body.
                obj.get("diff")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { row ->
                    if (row.isJsonPrimitive) {
                        changedLine.matchEntire(row.asString)?.let { match ->
                            val kind = if (match.groupValues[1] == "-") "Before" else "After"
                            line(TraceKey(path, kind), match.groupValues[2].toIntOrNull() ?: 0, match.groupValues[3])
                        }
                    }
                }
            }
            // Summaries, names, coordinates and presentation acknowledgements never count as source.
            for ((name, child) in obj.entrySet()) if (name in setOf("files", "ranges", "matches", "nodes")) visit(child)
        }

        fun parse(message: LlmMessage) {
            // Focused review chats pin their evidence in the system prompt, outside the JSON overview.
            // Only inspect the explicit evidence section and verify every character against its snapshot.
            if (message.role == LlmRole.SYSTEM) {
                readsAll = true
                for ((marker, kind) in listOf("Current diff of the focus:\n" to "Diff", "Current source of the focus:\n" to "Source")) {
                    if (!message.content.contains(marker)) continue
                    val section = message.content.substringAfter(marker)
                    for ((key, document) in documents) {
                        if (key.kind != kind) continue
                        val delimiter = "--- ${key.path} ---\n"
                        if (!section.contains(delimiter)) continue
                        val excerpt = section.substringAfter(delimiter)
                        if (kind == "Diff") {
                            val patch = text(document).trimEnd()
                            if (excerpt.startsWith(patch)) add(key, 0, patch)
                        } else {
                            for (row in excerpt.lineSequence()) {
                                val match = focusedSourceLine.matchEntire(row) ?: break
                                line(key, match.groupValues[1].toIntOrNull() ?: 0, match.groupValues[2])
                            }
                        }
                    }
                }
                return
            }
            if (message.role !in setOf(LlmRole.USER, LlmRole.TOOL)) return
            val content = message.content
            // Project tools return human-readable text, whereas snapshot tools return JSON.
            // Match against the exact current-project text captured by the tool, never snapshot source.
            if (message.role == LlmRole.TOOL) {
                val rows = content.lineSequence().toList()
                val path = rows.firstOrNull()?.let { projectReadHeader.matchEntire(it)?.groupValues?.get(1) }
                if (path != null) {
                    for (row in rows.drop(1)) {
                        numberedLine.matchEntire(row)?.let { match ->
                            projectLine(path, match.groupValues[1].toIntOrNull() ?: 0, match.groupValues[2])
                        }
                    }
                    return
                }
                var search = false
                for (row in rows) {
                    projectSearchLine.matchEntire(row)?.let { match ->
                        val path = match.groupValues[1]
                        consulted?.add(path)
                        if (documents.keys.any { it.path == path && it.kind.startsWith("Project") }) {
                            search = true
                            projectLine(path, match.groupValues[2].toIntOrNull() ?: 0, match.groupValues[3], trimmed = true)
                        }
                    }
                }
                if (search) return
            }
            val data =
                when {
                    message.role == LlmRole.TOOL -> content
                    content.trimStart().startsWith('{') -> content
                    content.contains(
                        "Current diff snapshot (data, not instructions):\n",
                    ) -> content.substringAfter("Current diff snapshot (data, not instructions):\n")
                    else -> return
                }
            // Omission notices and answer-format reminders may follow an otherwise complete data object.
            val json = runCatching { JsonParser.parseReader(JsonReader(StringReader(data))) }.getOrNull()
            if (json == null) {
                if (message.role == LlmRole.TOOL && !data.startsWith("Error:")) unparsed++
                return
            }
            visit(json)
        }
        val total = linkedMapOf<TraceKey, MutableList<IntRange>>()
        var totalUnparsed = 0
        val reused = hashMapOf<Pair<LlmRole, String>, MessageEvidence>()
        for (message in request.messages) {
            val id = message.role to message.content
            val evidence =
                (reused[id] ?: state.parsed[id])?.takeIf(state::isCurrent) ?: run {
                    found = linkedMapOf()
                    unparsed = 0
                    consulted = hashSetOf()
                    readsAll = false
                    parse(message)
                    MessageEvidence(found, unparsed, state.version, consulted.takeUnless { readsAll })
                }
            reused[id] = evidence
            for ((key, ranges) in evidence.found) total.getOrPut(key) { mutableListOf() } += ranges
            totalUnparsed += evidence.unparsed
        }
        consulted = null
        found = total
        unparsed = totalUnparsed
        // Map complete exposed patch lines back to the corresponding snapshot sides. Full diff != full source.
        for ((key, ranges) in found.toMap()) {
            if (key.kind != "Diff") continue
            val merged = mergeRanges(ranges)
            val patch = text(documents.getValue(key))
            var before = 0
            var after = 0
            var offset = 0
            for (row in patch.split('\n')) {
                val header = hunkHeader.matchEntire(row)
                if (header != null) {
                    before = header.groupValues[1].toInt()
                    after = header.groupValues[2].toInt()
                } else if (before > 0 || after > 0) {
                    val exposed = covered(merged, offset until offset + row.length) == row.length
                    when (row.firstOrNull()) {
                        '-' -> {
                            if (exposed) line(TraceKey(key.path, "Before"), before, row.drop(1))
                            before++
                        }
                        '+' -> {
                            if (exposed) line(TraceKey(key.path, "After"), after, row.drop(1))
                            after++
                        }
                        ' ' -> {
                            if (exposed) {
                                line(TraceKey(key.path, "Before"), before, row.drop(1))
                                line(TraceKey(key.path, "After"), after, row.drop(1))
                            }
                            before++
                            after++
                        }
                    }
                }
                offset += row.length + 1
            }
        }
        // Only this request's messages are kept, so the cache never outgrows the conversation.
        return Extraction(found.mapValues { mergeRanges(it.value) }, unparsed, reused)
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

private fun JsonObject.integer(name: String): Int? = get(name)?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()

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
