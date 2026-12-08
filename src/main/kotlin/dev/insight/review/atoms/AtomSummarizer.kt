package dev.insight.review.atoms

import com.google.gson.JsonArray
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
import dev.insight.review.ReviewSummaryCodec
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

/** The system prompt of atom summary requests. */
internal val ATOM_SUMMARY_SYSTEM: String = PromptTemplates.load("atom-summary-system.md") + "\n\n" + CODE_AS_DATA

/**
 * Writes one or two cited sentences per [AtomUnit]. Units go in batches bounded by [AtomSummaryOptions.batchChars] and
 * [AtomSummaryOptions.unitsPerRequest], [AtomSummaryOptions.concurrency] at a time. Every sentence must cite rows of its
 * unit's shown evidence: invalid citations are dropped, sentences left without one are discarded, and a unit with no cited
 * sentence is asked again, with the reason, up to [AtomSummaryOptions.attempts] times. A truncated answer splits its
 * batch in halves; context-limit and API errors end the run; other failures leave the batch for the next attempt.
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

    /** A unit's evidence as shown to the model: rows up to [lastRow], within [AtomSummaryOptions.unitChars]. */
    private class Shown(
        val unit: AtomUnit,
        val parts: List<Pair<ReviewAtom, String>>,
        val lastRow: Int,
        val cut: Boolean,
    ) {
        val chars = parts.sumOf { it.second.length }
    }

    private fun shown(unit: AtomUnit): Shown {
        var budget = options.unitChars
        var lastRow = unit.rows.first - 1
        var cut = false
        val parts = mutableListOf<Pair<ReviewAtom, String>>()
        for (atom in unit.atoms) {
            if (cut) break
            val lines = StringBuilder()
            for ((row, line) in atom.lines) {
                val numbered = "$row|$line"
                if (budget - numbered.length - 1 < 0 && lastRow >= unit.rows.first) {
                    cut = true
                    break
                }
                if (lines.isNotEmpty()) lines.append('\n')
                lines.append(numbered.take(budget.coerceAtLeast(200)))
                budget -= numbered.length + 1
                lastRow = row
            }
            if (lines.isNotEmpty()) parts += atom to lines.toString()
        }
        return Shown(unit, parts, lastRow, cut)
    }

    private fun batches(units: List<Shown>): List<List<Shown>> {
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

    private suspend fun request(
        batch: List<Shown>,
        feedback: MutableMap<String, String>,
        requests: AtomicInteger,
    ): Map<String, Summary> {
        val user =
            JsonObject()
                .apply {
                    add("required_output_ids", JsonArray().apply { batch.indices.forEach { add(it + 1) } })
                    add(
                        "units",
                        JsonArray().apply {
                            batch.forEachIndexed {
                                index,
                                shown,
                                ->
                                add(item(index + 1, shown, feedback[shown.unit.id]))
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
                ATOM_SUMMARY_SYSTEM,
                user,
                schema(batch.size),
                maxTokens = 1_024 + 256 * batch.size,
                retryTruncated = batch.size == 1,
            )
        val decoded = decodeAtomSummaries(answer, batch.map { it.unit to it.lastRow })
        batch.forEachIndexed { index, shown ->
            val id = shown.unit.id
            when {
                index + 1 in decoded.summaries -> feedback.remove(id)
                else ->
                    feedback[id] =
                        decoded.problems[index + 1] ?: "Missing summary for id ${index + 1}; answer every required_output_id."
            }
        }
        return decoded.summaries.mapKeys { (position, _) -> batch[position - 1].unit.id }
    }

    private fun item(
        position: Int,
        shown: Shown,
        rejected: String?,
    ) = JsonObject().apply {
        val unit = shown.unit
        addProperty("id", position)
        addProperty("kind", unit.kind.wire)
        addProperty("path", unit.path)
        rejected?.let { addProperty("previous_answer_rejected", it) }
        add(
            "parts",
            JsonArray().apply {
                shown.parts.forEach { (atom, evidence) ->
                    add(
                        JsonObject().apply {
                            addProperty(if (atom.kind == AtomKind.HUNK) "section" else "name", atom.label)
                            if (atom.header.isNotEmpty()) addProperty("hunk_header", atom.header)
                            addProperty("evidence", evidence)
                        },
                    )
                }
            },
        )
        if (shown.cut) addProperty("evidence_cut", "Rows after ${shown.lastRow} are not shown; summarize and cite only the shown rows.")
    }

    private fun schema(count: Int): JsonObject =
        JsonSchemas
            .obj(
                "summaries" to
                    JsonSchemas.array(
                        JsonSchemas.obj(
                            "id" to JsonSchemas.integer().apply { add("enum", JsonArray().apply { (1..count).forEach { add(it) } }) },
                            "sentences" to
                                JsonSchemas.array(
                                    JsonSchemas.obj("text" to JsonSchemas.string(), "rows" to JsonSchemas.array(JsonSchemas.string())),
                                    minItems = 1,
                                ),
                        ),
                        minItems = count,
                        maxItems = count,
                    ),
            )
}

/** Accepted summaries and reasons for rejected ones, by 1-based request position. */
internal data class DecodedAtomSummaries(
    val summaries: Map<Int, Summary>,
    val problems: Map<Int, String>,
)

/**
 * Reads `{"summaries":[{"id":N,"sentences":[{"text":"…","rows":["12-14"]}]}]}` for [units], each with the last row the
 * model saw. Rows outside a unit's evidence, beyond its last shown row, or in gaps between its atoms are dropped; a
 * sentence left uncited is discarded, and a unit with no cited sentence or answered twice is rejected.
 */
internal fun decodeAtomSummaries(
    answer: JsonObject,
    units: List<Pair<AtomUnit, Int>>,
): DecodedAtomSummaries {
    val entries = answer.get("summaries")?.takeIf { it.isJsonArray }?.asJsonArray ?: return DecodedAtomSummaries(emptyMap(), emptyMap())
    val result = HashMap<Int, Summary>()
    val problems = HashMap<Int, String>()
    val seen = HashSet<Int>()
    val duplicates = HashSet<Int>()
    for (element in entries) {
        val entry = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
        val id =
            entry
                .get("id")
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.asDouble
                ?.takeIf { it % 1.0 == 0.0 && it >= 1 && it <= units.size }
                ?.toInt() ?: continue
        if (!seen.add(id)) {
            duplicates += id
            continue
        }
        val (unit, lastRow) = units[id - 1]
        val lines = ReviewSummaryCodec.Citations.Lines(unit.rows.first..minOf(unit.rows.last, lastRow))
        val dropped = mutableListOf<String>()
        val segments =
            entry
                .get("sentences")
                ?.takeIf { it.isJsonArray }
                ?.asJsonArray
                ?.mapNotNull { item ->
                    val sentence = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                    val text =
                        sentence
                            .get("text")
                            ?.takeIf { it.isJsonPrimitive }
                            ?.asString
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?: return@mapNotNull null
                    val cited =
                        sentence
                            .get("rows")
                            ?.takeIf { it.isJsonArray }
                            ?.asJsonArray
                            ?.mapNotNull { it.takeIf { it.isJsonPrimitive }?.asString }
                            .orEmpty()
                    val sources =
                        cited
                            .flatMap(lines::parse)
                            .filterIsInstance<SummarySource.Rows>()
                            .flatMap { unit.clip(it.first, it.last) }
                            .distinct()
                    if (sources.isEmpty()) {
                        dropped += "\"${text.clipLine(60)}\" cites ${if (cited.isEmpty()) "nothing" else cited.joinToString()}"
                        return@mapNotNull null
                    }
                    SummarySegment(if (text.last() in ".!?") text else "$text.", sources)
                }.orEmpty()
        val summary = Summary.of(segments)
        if (summary == null) {
            problems[id] =
                "Every sentence must cite rows of this unit's own shown evidence (${lines.rows.first}-${lines.rows.last})" +
                if (dropped.isEmpty()) ", but no sentence was given." else ", but ${dropped.joinToString("; ")}."
            continue
        }
        result[id] = summary
    }
    duplicates.forEach {
        result.remove(it)
        problems[it] = "The unit was answered more than once; answer it exactly once."
    }
    return DecodedAtomSummaries(result, problems)
}

/**
 * Estimates the completion requests [AtomSummarizer] needs for [units] under [options], accounting for both
 * [AtomSummaryOptions.unitsPerRequest] and [AtomSummaryOptions.batchChars] / [AtomSummaryOptions.unitChars].
 */
fun estimateUnitSummaryRequests(
    units: List<AtomUnit>,
    options: AtomSummaryOptions = AtomSummaryOptions(),
): Int = countBatches(units.map { shownEvidenceChars(it.atoms, it.rows.first, options.unitChars) }, options)

/**
 * Estimates the completion requests [AtomSummarizer] needs for unmerged [atoms] under [options], treating each atom
 * as its own unit as a conservative upper bound before merging.
 */
fun estimateAtomSummaryRequests(
    atoms: List<ReviewAtom>,
    options: AtomSummaryOptions = AtomSummaryOptions(),
): Int = countBatches(atoms.map { shownEvidenceChars(listOf(it), it.rows.first, options.unitChars) }, options)

private fun shownEvidenceChars(
    atoms: List<ReviewAtom>,
    firstRow: Int,
    unitChars: Int,
): Int {
    var budget = unitChars
    var lastRow = firstRow - 1
    var total = 0
    for (atom in atoms) {
        var partChars = 0
        for ((row, line) in atom.lines) {
            val numberedLength = row.toString().length + 1 + line.length
            if (budget - numberedLength - 1 < 0 && lastRow >= firstRow) return total + partChars
            if (partChars > 0) partChars += 1
            partChars += minOf(numberedLength, budget.coerceAtLeast(200))
            budget -= numberedLength + 1
            lastRow = row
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
