package dev.insight.agent

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import dev.insight.llm.LlmMessage
import dev.insight.llm.LlmRole
import java.io.StringReader

private val clippedLine = Regex("… \\[\\d+ more characters]$")
private val numberedLine = Regex("^\\s*(\\d+)\\| (.*)$")

/** Rows are split at line feeds only, so a row may contain other line terminators, such as U+2028. */
private val numberedRow = Regex("^(\\d+)\\|(.*)$", RegexOption.DOT_MATCHES_ALL)
private val changedLine = Regex("^([ +\\-])\\s*(\\d+) (.*)$")
private val hunkHeader = Regex("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@.*")
private val projectReadHeader = Regex("^(.+) \\(lines \\d+-\\d+ of \\d+\\)$")
internal val projectSearchLine = Regex("^(.+?):(\\d+): (.*)$")
private val focusedSourceLine = Regex("^(\\d+): (.*)$")

internal class MessageEvidence(
    val found: Map<TraceKey, List<IntRange>>,
    val unparsed: Int,
    val version: Int,
    /** Paths whose documents the message looked up, or null when it depends on every document. */
    val consulted: Set<String>?,
)

/** What [extractEvidence] reads, copied so that it can run without the lock. [parsed] is never modified once published. */
internal class ExtractionState(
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

internal class Extraction(
    val evidence: Map<TraceKey, List<IntRange>>,
    val unparsed: Int,
    val parsed: Map<Pair<LlmRole, String>, MessageEvidence>,
)

/**
 * Only data messages are inspected. Every excerpt must match the captured source at its stated coordinates. Each
 * request resends the whole conversation, so a message's evidence is cached until a document it consulted changes.
 */
internal fun extractEvidence(
    messages: List<LlmMessage>,
    state: ExtractionState,
): Extraction {
    val parser = EvidenceParser(state.documents)
    val total = linkedMapOf<TraceKey, MutableList<IntRange>>()
    var totalUnparsed = 0
    val reused = hashMapOf<Pair<LlmRole, String>, MessageEvidence>()
    for (message in messages) {
        val id = message.role to message.content
        val evidence =
            (reused[id] ?: state.parsed[id])?.takeIf(state::isCurrent)
                ?: parser.evidence(message, state.version)
        reused[id] = evidence
        for ((key, ranges) in evidence.found) total.getOrPut(key) { mutableListOf() } += ranges
        totalUnparsed += evidence.unparsed
    }
    parser.mapPatches(total)
    // Only this request's messages are kept, so the cache never outgrows the conversation.
    return Extraction(total.mapValues { mergeRanges(it.value) }, totalUnparsed, reused)
}

/** Matches the excerpts of messages against [documents]; used for one extraction. */
private class EvidenceParser(
    private val documents: Map<TraceKey, TraceDocument>,
) {
    private var found = linkedMapOf<TraceKey, MutableList<IntRange>>()
    private var unparsed = 0

    /** Paths looked up while parsing one message; null while mapping patches, which is not cached. */
    private var consulted: MutableSet<String>? = null
    private var readsAll = false

    /** Texts consulted by this extraction, so checking many lines of a spilled document reads it back once. */
    private val texts = hashMapOf<TraceKey, String>()

    fun evidence(
        message: LlmMessage,
        version: Int,
    ): MessageEvidence {
        found = linkedMapOf()
        unparsed = 0
        consulted = hashSetOf()
        readsAll = false
        parse(message)
        return MessageEvidence(found, unparsed, version, consulted.takeUnless { readsAll })
    }

    private fun text(document: TraceDocument): String = texts.getOrPut(document.key) { document.text }

    private fun document(key: TraceKey): TraceDocument? {
        consulted?.add(key.path)
        return documents[key]
    }

    private fun add(
        key: TraceKey,
        start: Int,
        shown: String,
    ) {
        val document = document(key) ?: return
        if (start < 0 || start > document.length || !text(document).startsWith(shown, start)) return
        if (shown.isNotEmpty()) found.getOrPut(key) { mutableListOf() } += start until start + shown.length
    }

    private fun line(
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

    private fun projectLine(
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

    private fun visit(value: JsonElement) {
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
            // read_diff_source numbers the lines of one side of the change.
            obj.string("source")?.let { source ->
                val side = sideKey(path, obj.string("side")) ?: return@let
                for (row in source.split('\n')) {
                    val match = numberedRow.matchEntire(row) ?: continue
                    line(side, match.groupValues[1].toIntOrNull() ?: 0, match.groupValues[2])
                }
            }
            obj.string("text")?.let { text ->
                if (obj.has("before_line") || obj.has("after_line")) {
                    // A match of a diff search: its line is a row of the patch, these are the lines of the file.
                    obj.integer("before_line")?.let { line(TraceKey(path, "Before"), it, text, trimmed = true) }
                    obj.integer("after_line")?.let { line(TraceKey(path, "After"), it, text, trimmed = true) }
                } else if (obj.has("line")) {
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

    private fun sideKey(
        path: String,
        side: String?,
    ): TraceKey? =
        when (side) {
            SourceSide.BEFORE.label -> TraceKey(path, "Before")
            SourceSide.AFTER.label -> TraceKey(path, "After")
            else -> null
        }

    private fun parse(message: LlmMessage) {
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

    fun mapPatches(total: LinkedHashMap<TraceKey, MutableList<IntRange>>) {
        consulted = null
        found = total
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
    }
}

private fun JsonObject.string(name: String): String? = get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

private fun JsonObject.integer(name: String): Int? = get(name)?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()
