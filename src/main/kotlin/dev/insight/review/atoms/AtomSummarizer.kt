package dev.insight.review.atoms

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.llm.CompletionRequest
import dev.insight.llm.DEFAULT_OUTPUT_TOKENS
import dev.insight.llm.FinishReason
import dev.insight.llm.JsonSchemas
import dev.insight.llm.LlmApiException
import dev.insight.llm.LlmContextLimitException
import dev.insight.llm.LlmMessage
import dev.insight.llm.LlmTruncatedException
import dev.insight.llm.clipLine
import dev.insight.llm.completeJson
import dev.insight.llm.forEachConcurrently
import dev.insight.llm.packBatches
import dev.insight.prompts.Prompts
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

private val LOG = logger<AtomSummarizer>()

/** Batching and retry limits of atom summary requests. */
data class AtomSummaryOptions(
    /** Evidence characters per request, so many small units share one request. */
    val batchChars: Int = 12_000,
    val unitsPerRequest: Int = 10,
    /** Evidence characters shown of one unit; later rows are left out and cannot be cited. */
    val unitChars: Int = 6_000,
    val concurrency: Int = 2,
    /** Requests per unit before it is given up. */
    val attempts: Int = 3,
)

/** How a summarize call ended: units given up, requests made, and the last request failure when some units are missing. */
data class AtomSummaryRun(
    val failed: List<String>,
    val requests: Int,
    val error: String?,
)

/**
 * Writes brief summaries per [AtomUnit]. Diff units are summarized one joined unit at a time as plain text with
 * deterministic citations to each atom's changed rows, avoiding IDs and LLM-generated line numbers. Source code units
 * are batched with [AtomSummaryOptions.batchChars] and [AtomSummaryOptions.unitsPerRequest],
 * [AtomSummaryOptions.concurrency] at a time, with schema-constrained line citations normalized deterministically. A unit
 * without an accepted summary is asked again, with the reason, up to [AtomSummaryOptions.attempts] times. Truncated code
 * batches split in halves; context-limit and API errors end the run; other failures leave the batch for the next attempt.
 */
class AtomSummarizer(
    private val complete: CompletionFn,
    private val prompts: Prompts,
    private val options: AtomSummaryOptions = AtomSummaryOptions(),
) {
    /**
     * Summarizes [units]; [save] receives each batch's summaries by unit id as soon as they are accepted, and
     * [onProgress] the number of units summarized so far, both serialized across concurrent requests.
     */
    suspend fun summarize(
        units: List<AtomUnit>,
        onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
        save: suspend (Map<String, Summary>) -> Unit,
    ): AtomSummaryRun {
        val done = HashSet<String>()
        val tries = HashMap<String, Int>()
        val feedback = ConcurrentHashMap<String, String>()
        val requests = AtomicInteger()
        val mutex = Mutex()
        var error: String? = null
        onProgress(0, units.size)
        while (true) {
            val round = units.filter { it.id !in done && (tries[it.id] ?: 0) < options.attempts }
            if (round.isEmpty()) break
            round.forEach { tries.merge(it.id, 1, Int::plus) }

            suspend fun process(batch: List<Shown>) {
                val result =
                    try {
                        request(batch, feedback, requests)
                    } catch (e: LlmTruncatedException) {
                        if (batch.size > 1) {
                            LOG.debug("Atom summary output truncated; retrying in halves", e)
                            for (half in batch.chunked((batch.size + 1) / 2)) process(half)
                            return
                        }
                        LOG.warn("Atom summary request failed", e)
                        mutex.withLock { error = e.message ?: e.javaClass.simpleName }
                        emptyMap()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: LlmContextLimitException) {
                        throw e
                    } catch (e: LlmApiException) {
                        throw e
                    } catch (e: Exception) {
                        LOG.warn("Atom summary request failed", e)
                        mutex.withLock { error = e.message ?: e.javaClass.simpleName }
                        emptyMap()
                    }
                if (result.isNotEmpty()) {
                    mutex.withLock {
                        save(result)
                        done += result.keys
                        onProgress(done.size, units.size)
                    }
                }
            }
            forEachConcurrently(batches(round.map { shown(it, options.unitChars) }), options.concurrency) { process(it) }
        }
        val failed = units.filter { it.id !in done }.map { it.id }
        val failure =
            if (failed.isEmpty()) {
                null
            } else {
                error ?: failed.firstNotNullOfOrNull { feedback[it] } ?: "No valid summary was returned."
            }
        return AtomSummaryRun(failed, requests.get(), failure)
    }

    private fun batches(units: List<Shown>): List<List<Shown>> =
        units.filter { it.unit.dialect == ReviewDialect.DIFF }.map { listOf(it) } +
            packBatches(units.filter { it.unit.dialect == ReviewDialect.CODE }, options.unitsPerRequest, options.batchChars) { it.chars }

    private suspend fun request(
        batch: List<Shown>,
        feedback: MutableMap<String, String>,
        requests: AtomicInteger,
    ): Map<String, Summary> =
        if (batch.first().unit.dialect == ReviewDialect.DIFF) {
            requestDiff(batch.single(), feedback, requests)
        } else {
            requestCode(batch, feedback, requests)
        }

    private suspend fun requestDiff(
        shown: Shown,
        feedback: MutableMap<String, String>,
        requests: AtomicInteger,
    ): Map<String, Summary> {
        val completion = completeDiff(summaryMessages(listOf(shown), feedback, prompts), requests)
        if (completion.finishReason == FinishReason.TRUNCATED && completion.content.isBlank()) {
            throw LlmTruncatedException("LLM output was truncated before the diff summary was written")
        }
        val id = shown.unit.id
        val summary = decodeDiffSummary(completion.content, shown.unit, shown.shownRows)
        if (summary == null) {
            feedback[id] = "The previous answer was empty; return a brief plain-text summary of the diff."
            return emptyMap()
        }
        feedback.remove(id)
        return mapOf(id to summary)
    }

    private suspend fun completeDiff(
        messages: List<LlmMessage>,
        requests: AtomicInteger,
    ): Completion {
        var budget = DEFAULT_OUTPUT_TOKENS
        for (attempt in 0 until 2) {
            val completion =
                try {
                    requests.incrementAndGet()
                    complete(CompletionRequest(messages, temperature = 0.2, maxTokens = budget, fitOutputToContext = true))
                } catch (e: LlmTruncatedException) {
                    if (attempt == 0) {
                        budget *= 2
                        continue
                    }
                    throw e
                }
            if (completion.finishReason == FinishReason.TRUNCATED && completion.content.isBlank() && attempt == 0) {
                budget *= 2
                continue
            }
            return completion
        }
        error("Unreachable")
    }

    private suspend fun requestCode(
        batch: List<Shown>,
        feedback: MutableMap<String, String>,
        requests: AtomicInteger,
    ): Map<String, Summary> {
        val (system, user) = summaryMessages(batch, feedback, prompts)
        val answer =
            completeJson(
                {
                    requests.incrementAndGet()
                    complete(it)
                },
                system.content,
                user.content,
                schema(batch),
                maxTokens = 1_024 + 256 * batch.size,
                retryTruncated = batch.size == 1,
            )
        val decoded =
            decodeAtomSummaries(
                answer,
                batch.mapIndexed { index, shown -> unitKey(index) to (shown.unit to shown.shownRows) },
            )
        val accepted = HashMap<String, Summary>()
        batch.forEachIndexed { index, shown ->
            val key = unitKey(index)
            val id = shown.unit.id
            val summary = decoded.summaries[key]
            if (summary != null) {
                feedback.remove(id)
                accepted[id] = summary
            } else {
                feedback[id] = decoded.problems[key] ?: "The previous answer had no summary for this unit; include one under its key."
            }
        }
        return accepted
    }

    private fun schema(batch: List<Shown>): JsonObject {
        val properties =
            batch.mapIndexed { index, shown ->
                val sentence =
                    JsonSchemas.obj(
                        "text" to JsonSchemas.string(minLength = 1),
                        "from" to JsonSchemas.integer(minimum = shown.firstRow, maximum = shown.lastRow),
                        "to" to JsonSchemas.integer(minimum = shown.firstRow, maximum = shown.lastRow),
                        additionalProperties = false,
                    )
                unitKey(index) to JsonSchemas.array(sentence, minItems = 1, maxItems = 2)
            }
        return JsonSchemas.obj(*properties.toTypedArray(), additionalProperties = false)
    }
}

private fun unitKey(index: Int): String = "u${index + 1}"

/** The messages asking for summaries of [units], all of one dialect; several diff units take a request each. */
internal fun atomSummaryMessages(
    units: List<AtomUnit>,
    prompts: Prompts,
    options: AtomSummaryOptions = AtomSummaryOptions(),
): List<LlmMessage> = summaryMessages(units.map { shown(it, options.unitChars) }, emptyMap(), prompts)

/** [feedback] says by unit id why the previous answer was rejected. */
private fun summaryMessages(
    batch: List<Shown>,
    feedback: Map<String, String>,
    prompts: Prompts,
): List<LlmMessage> {
    val dialect = batch.first().unit.dialect
    val evidence =
        when (dialect) {
            ReviewDialect.DIFF -> batch.single().let { diffEvidence(it, feedback[it.unit.id]) }
            ReviewDialect.CODE -> codeEvidence(batch, feedback)
        }
    val pipeline = AtomSummaryPipeline.of(dialect)
    return listOf(LlmMessage.system(pipeline.system(prompts)), LlmMessage.user(pipeline.input(prompts)(evidence)))
}

private fun diffEvidence(
    shown: Shown,
    rejected: String?,
): String =
    buildString {
        append("File: ").append(shown.unit.path)
        var lastLabel: String? = null
        for ((atom, evidence) in shown.parts) {
            append("\n\n")
            if (atom.label.isNotEmpty() && atom.label != lastLabel) {
                append("Section: ").append(atom.label).append('\n')
                lastLabel = atom.label
            }
            append(evidence)
        }
        if (shown.cut) append("\n\n[Remaining lines omitted; summarize only the shown diff.]")
        rejected?.let { append("\n\nPrevious answer rejected: ").append(it) }
    }

private fun codeEvidence(
    batch: List<Shown>,
    feedback: Map<String, String>,
): String {
    val units =
        JsonObject().apply {
            batch.forEachIndexed { index, shown -> add(unitKey(index), codeItem(shown, feedback[shown.unit.id])) }
        }
    return JsonObject().apply { add("units", units) }.toString()
}

private fun codeItem(
    shown: Shown,
    rejected: String?,
) = JsonObject().apply {
    addProperty("path", shown.unit.path)
    add(
        "parts",
        JsonArray().apply {
            shown.parts.forEach { (atom, evidence) ->
                add(
                    JsonObject().apply {
                        addProperty(atom.dialect.partLabelKey, atom.label)
                        addProperty("evidence", evidence)
                    },
                )
            }
        },
    )
    if (shown.cut) addProperty("evidence_cut", "Lines after ${shown.lastRow} are not shown; summarize only the shown lines.")
    rejected?.let { addProperty("previous_answer_rejected", it) }
}

/**
 * The lines of [atom] shown to the model. For a diff hunk with a `@@ ... @@` header line and at least one body line,
 * the header line is stripped deterministically so tokens and citations focus on the diff body.
 */
internal fun shownLines(atom: ReviewAtom): List<Pair<Int, String>> {
    val all = atom.lines
    if (atom.kind == AtomKind.HUNK && atom.header.isNotEmpty() && all.size > 1 && all.first().second == atom.header) {
        return all.drop(1)
    }
    return all
}

/** Accepted summaries and reasons for rejected ones, by unit key (`"u1"`, `"u2"`, ...). */
internal data class DecodedAtomSummaries(
    val summaries: Map<String, Summary>,
    val problems: Map<String, String>,
)

/**
 * Reads `{"u1":[{"text":"…","from":12,"to":18}], ...}` for [units], each with its key and shown row range.
 * Reversed ranges are normalized, partially overlapping ranges are clipped to the unit's shown rows, diff hunk
 * citations are narrowed to changed (`+`/`-`) rows when present inside the cited range, and a single-sentence summary
 * with absent bounds defaults to the unit's shown rows. Bounds that are present but not integers reject the sentence.
 * Rows that were not shown to the model, such as stripped hunk headers, are never cited.
 */
internal fun decodeAtomSummaries(
    answer: JsonObject,
    units: List<Pair<String, Pair<AtomUnit, IntRange>>>,
): DecodedAtomSummaries {
    val result = HashMap<String, Summary>()
    val problems = HashMap<String, String>()
    for ((key, target) in units) {
        val (unit, shownRows) = target
        val rawEntry = answer.get(key)
        if (rawEntry == null || rawEntry.isJsonNull) continue
        val sentenceArray =
            when {
                rawEntry.isJsonArray -> rawEntry.asJsonArray
                rawEntry.isJsonObject ->
                    rawEntry.asJsonObject
                        .get("sentences")
                        ?.takeIf { it.isJsonArray }
                        ?.asJsonArray
                else -> null
            }
        val items =
            sentenceArray
                ?.mapNotNull { element ->
                    val sentence = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                    val text =
                        sentence
                            .get("text")
                            ?.takeIf { it.isJsonPrimitive }
                            ?.asString
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?: return@mapNotNull null
                    val fromEl = sentence.get("from")?.takeUnless { it.isJsonNull }
                    val toEl = sentence.get("to")?.takeUnless { it.isJsonNull }
                    val from = parseLineNumber(fromEl)
                    val to = parseLineNumber(toEl)
                    val invalid = (fromEl != null && from == null) || (toEl != null && to == null)
                    ParsedSentence(text, from, to, invalid)
                }.orEmpty()
        val dropped = mutableListOf<String>()
        val segments =
            items.mapNotNull { (text, from, to, invalid) ->
                val sources =
                    if (invalid) {
                        dropped += "\"${text.clipLine(60)}\" has non-integer line bounds"
                        return@mapNotNull null
                    } else if (from != null || to != null) {
                        val rawLo = from ?: to!!
                        val rawHi = to ?: from!!
                        val lo = minOf(rawLo, rawHi)
                        val hi = maxOf(rawLo, rawHi)
                        val clippedLo = maxOf(lo, shownRows.first)
                        val clippedHi = minOf(hi, shownRows.last)
                        val clipped =
                            if (clippedLo <= clippedHi) {
                                shownClip(unit, clippedLo, clippedHi, shownRows).map {
                                    if (unit.dialect == ReviewDialect.DIFF) narrowDiffRows(unit, it) else it
                                }
                            } else {
                                emptyList()
                            }
                        if (clipped.isEmpty()) {
                            dropped += "\"${text.clipLine(60)}\" cites $rawLo-$rawHi"
                            return@mapNotNull null
                        }
                        clipped.distinct()
                    } else if (items.size == 1) {
                        defaultSources(unit, shownRows)
                    } else {
                        dropped += "\"${text.clipLine(60)}\" cites nothing"
                        return@mapNotNull null
                    }
                SummarySegment(if (text.last() in ".!?") text else "$text.", sources)
            }
        val summary = Summary.of(segments)
        if (summary == null) {
            problems[key] =
                "Every sentence must cite lines within ${shownRows.first}-${shownRows.last}" +
                if (dropped.isEmpty()) ", but no sentence was given." else ", but ${dropped.joinToString("; ")}."
            continue
        }
        result[key] = summary
    }
    return DecodedAtomSummaries(result, problems)
}

private data class ParsedSentence(
    val text: String,
    val from: Int?,
    val to: Int?,
    val invalid: Boolean,
)

private fun parseLineNumber(element: JsonElement?): Int? {
    val primitive = element?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
    if (primitive.isNumber) {
        val d = primitive.asDouble
        return if (d.isFinite() && d % 1.0 == 0.0 && d >= Int.MIN_VALUE && d <= Int.MAX_VALUE) d.toInt() else null
    }
    if (primitive.isString) return primitive.asString.trim().toIntOrNull()
    return null
}

/** Per atom, the rows of [first]..[last] that were shown to the model: within [shownRows], hunk headers stripped. */
private fun shownClip(
    unit: AtomUnit,
    first: Int,
    last: Int,
    shownRows: IntRange,
): List<SummarySource.Rows> =
    unit.atoms.mapNotNull { atom ->
        val rows = shownLines(atom).map { it.first }.filter { it in first..last && it in shownRows }
        if (rows.isEmpty()) null else SummarySource.Rows(rows.first(), rows.last())
    }

private fun narrowDiffRows(
    unit: AtomUnit,
    range: SummarySource.Rows,
): SummarySource.Rows {
    val changedRows =
        unit.atoms
            .asSequence()
            .flatMap { shownLines(it).asSequence() }
            .filter { (row, line) -> row in range.first..range.last && isChangedPatchRow(line) }
            .map { it.first }
            .toList()
    if (changedRows.isEmpty()) return range
    return SummarySource.Rows(changedRows.first(), changedRows.last())
}

private fun defaultSources(
    unit: AtomUnit,
    shownRows: IntRange,
): List<SummarySource.Rows> =
    unit
        .let { shownClip(it, shownRows.first, shownRows.last, shownRows) }
        .map { if (unit.dialect == ReviewDialect.DIFF) narrowDiffRows(unit, it) else it }
        .distinct()

/**
 * Decodes a plain-text diff summary [raw] and attaches deterministic row citations from [unit]'s [shownRows],
 * narrowing each atom's range to changed (`+`/`-`) rows when present and excluding stripped `@@` headers.
 */
internal fun decodeDiffSummary(
    raw: String,
    unit: AtomUnit,
    shownRows: IntRange,
): Summary? {
    val unfenced =
        raw.trim().let { trimmed ->
            if (trimmed.startsWith("```") && trimmed.endsWith("```") && trimmed.indexOf('\n') in 3 until trimmed.length - 3) {
                trimmed.substringAfter('\n').substringBeforeLast("```").trim()
            } else {
                trimmed
            }
        }
    val cleaned =
        unfenced
            .lineSequence()
            .map { line ->
                line.trim().let {
                    when {
                        it.startsWith("- ") -> it.drop(2).trimStart()
                        it.startsWith("* ") -> it.drop(2).trimStart()
                        it.startsWith("• ") -> it.drop(2).trimStart()
                        else -> it
                    }
                }
            }.filter { it.isNotEmpty() }
            .joinToString(" ")
            .trim()
    if (cleaned.isEmpty()) return null
    val text = if (cleaned.last() in ".!?") cleaned else "$cleaned."
    val sources = defaultSources(unit, shownRows)
    if (sources.isEmpty()) return null
    return Summary.of(listOf(SummarySegment(text, sources)))
}

/**
 * Estimates the completion requests [AtomSummarizer] needs for [units] under [options], counting one request per diff
 * unit and batching source code units by [AtomSummaryOptions.unitsPerRequest], [AtomSummaryOptions.batchChars], and
 * [AtomSummaryOptions.unitChars].
 */
fun estimateUnitSummaryRequests(
    units: List<AtomUnit>,
    options: AtomSummaryOptions = AtomSummaryOptions(),
): Int =
    units.count { it.dialect == ReviewDialect.DIFF } +
        countBatches(units.filter { it.dialect == ReviewDialect.CODE }, options)

/**
 * Estimates the completion requests [AtomSummarizer] needs for unmerged [atoms] under [options], treating each atom
 * as its own unit as a conservative upper bound before merging.
 */
fun estimateUnmergedAtomSummaryRequests(
    atoms: List<ReviewAtom>,
    options: AtomSummaryOptions = AtomSummaryOptions(),
): Int = estimateUnitSummaryRequests(atoms.map { AtomUnit.of(listOf(it)) }, options)

/** Requests [AtomSummarizer] makes for same-dialect [units], batched exactly as a summarize round does. */
private fun countBatches(
    units: List<AtomUnit>,
    options: AtomSummaryOptions,
): Int = packBatches(units.map { shown(it, options.unitChars) }, options.unitsPerRequest, options.batchChars) { it.chars }.size

/** A unit's evidence as shown to the model: rows in [shownRows], within [AtomSummaryOptions.unitChars]. */
private class Shown(
    val unit: AtomUnit,
    val parts: List<Pair<ReviewAtom, String>>,
    val firstRow: Int,
    val lastRow: Int,
    val cut: Boolean,
) {
    val shownRows: IntRange get() = firstRow..lastRow
    val chars: Int = parts.sumOf { it.second.length }
}

/** The numbered rows of [unit] shown to the model, cut once [unitChars] is spent but always with its first row. */
private fun shown(
    unit: AtomUnit,
    unitChars: Int,
): Shown {
    var budget = unitChars
    var firstRow: Int? = null
    var lastRow = unit.rows.first - 1
    var cut = false
    val parts = mutableListOf<Pair<ReviewAtom, String>>()
    for (atom in unit.atoms) {
        if (cut) break
        val lines = StringBuilder()
        for ((row, line) in shownLines(atom)) {
            val numbered = if (unit.dialect == ReviewDialect.DIFF) line else "$row|$line"
            if (budget - numbered.length - 1 < 0 && firstRow != null) {
                cut = true
                break
            }
            if (lines.isNotEmpty()) lines.append('\n')
            lines.append(numbered.take(budget.coerceAtLeast(200)))
            budget -= numbered.length + 1
            if (firstRow == null) firstRow = row
            lastRow = row
        }
        if (lines.isNotEmpty()) parts += atom to lines.toString()
    }
    val start = firstRow ?: unit.rows.first
    val end = if (firstRow != null) lastRow else start - 1
    return Shown(unit, parts, start, end, cut)
}
