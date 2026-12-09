package dev.insight.review.atoms

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import dev.insight.llm.CODE_AS_DATA
import dev.insight.llm.CompletionFn
import dev.insight.llm.JsonSchemas
import dev.insight.llm.LlmApiException
import dev.insight.llm.LlmContextLimitException
import dev.insight.llm.LlmTruncatedException
import dev.insight.llm.clipLine
import dev.insight.llm.completeJson
import dev.insight.llm.forEachConcurrently
import dev.insight.prompts.PromptTemplates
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

/** System prompt for summarizing diff hunk units. */
internal val ATOM_SUMMARY_DIFF_SYSTEM: String = PromptTemplates.load("atom-summary-diff-system.md") + "\n\n" + CODE_AS_DATA

/** System prompt for summarizing source code units. */
internal val ATOM_SUMMARY_CODE_SYSTEM: String = PromptTemplates.load("atom-summary-code-system.md") + "\n\n" + CODE_AS_DATA

/**
 * Writes one or two cited sentences per [AtomUnit]. Diff hunks and source code units are batched separately with
 * dedicated prompts, bounded by [AtomSummaryOptions.batchChars] and [AtomSummaryOptions.unitsPerRequest],
 * [AtomSummaryOptions.concurrency] at a time. Citations are constrained by schema and normalized deterministically;
 * a unit with no valid cited sentence is asked again, with the reason, up to [AtomSummaryOptions.attempts] times. A
 * truncated answer splits its batch in halves; context-limit and API errors end the run; other failures leave the batch
 * for the next attempt.
 */
class AtomSummarizer(
    private val complete: CompletionFn,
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
            forEachConcurrently(batches(round.map(::shown)), options.concurrency) { process(it) }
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

    private fun shown(unit: AtomUnit): Shown {
        var budget = options.unitChars
        var firstRow: Int? = null
        var lastRow = unit.rows.first - 1
        var cut = false
        val parts = mutableListOf<Pair<ReviewAtom, String>>()
        for (atom in unit.atoms) {
            if (cut) break
            val lines = StringBuilder()
            for ((row, line) in shownLines(atom)) {
                val numbered = "$row|$line"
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

    private fun batches(units: List<Shown>): List<List<Shown>> {
        val (diffs, code) = units.partition { it.unit.kind == AtomKind.HUNK }
        return batchHomogeneous(diffs) + batchHomogeneous(code)
    }

    private fun batchHomogeneous(units: List<Shown>): List<List<Shown>> {
        val result = mutableListOf<List<Shown>>()
        var current = mutableListOf<Shown>()
        var chars = 0
        for (unit in units) {
            if (current.isNotEmpty() && (current.size >= options.unitsPerRequest || chars + unit.chars > options.batchChars)) {
                result += current
                current = mutableListOf()
                chars = 0
            }
            current += unit
            chars += unit.chars
        }
        if (current.isNotEmpty()) result += current
        return result
    }

    private fun unitKey(index: Int): String = "u${index + 1}"

    private suspend fun request(
        batch: List<Shown>,
        feedback: MutableMap<String, String>,
        requests: AtomicInteger,
    ): Map<String, Summary> {
        val system = if (batch.first().unit.kind == AtomKind.HUNK) ATOM_SUMMARY_DIFF_SYSTEM else ATOM_SUMMARY_CODE_SYSTEM
        val user =
            JsonObject()
                .apply {
                    add(
                        "units",
                        JsonObject().apply {
                            batch.forEachIndexed { index, shown ->
                                add(unitKey(index), item(shown, feedback[shown.unit.id]))
                            }
                        },
                    )
                }.toString()
        val answer =
            completeJson(
                {
                    requests.incrementAndGet()
                    complete(it)
                },
                system,
                user,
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

    private fun item(
        shown: Shown,
        rejected: String?,
    ) = JsonObject().apply {
        val unit = shown.unit
        addProperty("path", unit.path)
        rejected?.let { addProperty("previous_answer_rejected", it) }
        add(
            "parts",
            com.google.gson.JsonArray().apply {
                shown.parts.forEach { (atom, evidence) ->
                    add(
                        JsonObject().apply {
                            addProperty(if (atom.kind == AtomKind.HUNK) "section" else "name", atom.label)
                            addProperty("evidence", evidence)
                        },
                    )
                }
            },
        )
        if (shown.cut) addProperty("evidence_cut", "Lines after ${shown.lastRow} are not shown; summarize only the shown lines.")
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
                rawEntry.isJsonObject -> rawEntry.asJsonObject.get("sentences")?.takeIf { it.isJsonArray }?.asJsonArray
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
                                    if (unit.kind == AtomKind.HUNK) narrowDiffRows(unit, it) else it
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
            .filter { (row, line) -> row in range.first..range.last && (line.startsWith("+") || line.startsWith("-")) }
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
        .map { if (unit.kind == AtomKind.HUNK) narrowDiffRows(unit, it) else it }
        .distinct()

/**
 * Estimates the completion requests [AtomSummarizer] needs for [units] under [options], accounting for diff/code
 * batch partitioning, [AtomSummaryOptions.unitsPerRequest], and [AtomSummaryOptions.batchChars] /
 * [AtomSummaryOptions.unitChars].
 */
fun estimateUnitSummaryRequests(
    units: List<AtomUnit>,
    options: AtomSummaryOptions = AtomSummaryOptions(),
): Int {
    val (diffs, code) = units.partition { it.kind == AtomKind.HUNK }
    return countBatches(diffs.map { shownEvidenceChars(it.atoms, options.unitChars) }, options) +
        countBatches(code.map { shownEvidenceChars(it.atoms, options.unitChars) }, options)
}

/**
 * Estimates the completion requests [AtomSummarizer] needs for unmerged [atoms] under [options], treating each atom
 * as its own unit as a conservative upper bound before merging.
 */
fun estimateAtomSummaryRequests(
    atoms: List<ReviewAtom>,
    options: AtomSummaryOptions = AtomSummaryOptions(),
): Int {
    val (diffs, code) = atoms.partition { it.kind == AtomKind.HUNK }
    return countBatches(diffs.map { shownEvidenceChars(listOf(it), options.unitChars) }, options) +
        countBatches(code.map { shownEvidenceChars(listOf(it), options.unitChars) }, options)
}

private fun shownEvidenceChars(
    atoms: List<ReviewAtom>,
    unitChars: Int,
): Int {
    var budget = unitChars
    var hasLine = false
    var total = 0
    for (atom in atoms) {
        var partChars = 0
        for ((row, line) in shownLines(atom)) {
            val numberedLength = row.toString().length + 1 + line.length
            if (budget - numberedLength - 1 < 0 && hasLine) return total + partChars
            if (partChars > 0) partChars += 1
            partChars += minOf(numberedLength, budget.coerceAtLeast(200))
            budget -= numberedLength + 1
            hasLine = true
        }
        total += partChars
    }
    return total
}

private fun countBatches(
    unitCharCounts: List<Int>,
    options: AtomSummaryOptions,
): Int {
    if (unitCharCounts.isEmpty()) return 0
    var batches = 1
    var count = 0
    var chars = 0
    for (unitChars in unitCharCounts) {
        if (count > 0 && (count >= options.unitsPerRequest || chars + unitChars > options.batchChars)) {
            batches++
            count = 0
            chars = 0
        }
        count++
        chars += unitChars
    }
    return batches
}
