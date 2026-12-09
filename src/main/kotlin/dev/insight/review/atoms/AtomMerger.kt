package dev.insight.review.atoms

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
import dev.insight.llm.LlmContextLimitException
import kotlinx.coroutines.CancellationException

private val LOG = logger<AtomMerger>()

/** Thresholds for joining neighbouring atoms into one summarized unit. */
data class AtomMergeOptions(
    /** Merge a pair when the decision's probability is at least this. */
    val threshold: Double = 0.6,
    /** Merged units never exceed these, except a single atom that is larger on its own. */
    val maxLines: Int = 80,
    val maxChars: Int = 4_000,
    /** Atoms of at most this [ReviewAtom.weight] join a neighbour without asking. */
    val tinyWeight: Int = 2,
    /** Pair questions per decision request, and characters of each side's text in the state. */
    val pairsPerRequest: Int = 12,
    val pairChars: Int = 1_200,
    /** Upper bound of a request's state; requests with more are split. */
    val stateChars: Int = 24_000,
    /** Decision requests per run; pairs beyond stay separate. */
    val maxRequests: Int = 60,
)

/** Merged units in file and row order, the decision requests made, and why some pairs fell back to staying separate. */
data class AtomMergeResult(
    val units: List<AtomUnit>,
    val requests: Int,
    val warnings: List<String>,
)

/**
 * Joins tightly connected neighbouring atoms of the same file. A deterministic pass first joins tiny and trivial atoms
 * (imports, one-line edits) with the following neighbour, or the previous one at the end of a file. Then, with [decide],
 * each remaining adjacent pair that fits the size cap gets one [DecisionQuestion.Noul]; approved pairs chain left to right
 * while the cap allows. Without [decide], or for batches whose request fails, pairs stay separate. A context-limit failure
 * splits the batch; other failures are logged and reported as warnings.
 */
class AtomMerger(
    private val decide: DecisionFn?,
    private val options: AtomMergeOptions = AtomMergeOptions(),
) {
    suspend fun merge(
        atoms: List<ReviewAtom>,
        onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
    ): AtomMergeResult {
        val files = atoms.groupBy { it.path }.values.map { file -> deterministicGroups(file.sortedBy { it.rows.first }, options) }
        val pairs = mergeablePairs(files, options)
        val approved = HashSet<Pair<Int, Int>>()
        var requests = 0
        val warnings = mutableListOf<String>()
        if (decide != null && pairs.isNotEmpty()) {
            var done = 0
            var failures = 0
            var lastError: String? = null
            var skipped = 0
            onProgress(0, pairs.size)

            suspend fun ask(batch: List<Pair<Int, Int>>) {
                if (requests >= options.maxRequests) {
                    skipped += batch.size
                    return
                }
                requests++
                try {
                    val state = state(batch.map { (file, index) -> files[file][index] to files[file][index + 1] })
                    val questions =
                        batch.indices.associate { index ->
                            val (file, pairIndex) = batch[index]
                            val template = if (files[file][pairIndex].first().kind == AtomKind.HUNK) DIFF_QUESTION else CODE_QUESTION
                            ref(index) to DecisionQuestion.Noul(template.format(ref(index)))
                        }
                    val response = decide.invoke(DecisionRequest(state, questions))
                    batch.forEachIndexed { index, pair ->
                        val noul = (response.answers[ref(index)] as? DecisionAnswer.Noul)?.noul
                        if (noul != null && noul >= options.threshold) approved += pair
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: LlmContextLimitException) {
                    if (batch.size > 1) {
                        batch.chunked((batch.size + 1) / 2).forEach { ask(it) }
                        return
                    }
                    failures++
                    lastError = e.message ?: e.javaClass.simpleName
                } catch (e: Exception) {
                    failures++
                    lastError = e.message ?: e.javaClass.simpleName
                    LOG.warn("Atom merge decisions failed", e)
                }
                done += batch.size
                onProgress(done.coerceAtMost(pairs.size), pairs.size)
            }
            // Sequential so request limits and progress stay simple; each request holds many pairs.
            for (batch in mergeBatches(pairs, files, options)) ask(batch)
            if (failures > 0) warnings += "Merge decisions failed for $failures requests ($lastError); those atoms stay separate."
            if (skipped > 0) warnings += "$skipped atom pairs stayed separate beyond the decisions request limit."
        }
        val units =
            files.withIndex().flatMap { (fileIndex, groups) ->
                val merged = mutableListOf<List<ReviewAtom>>()
                groups.forEachIndexed { index, group ->
                    val last = merged.lastOrNull()
                    if (last != null && Pair(fileIndex, index - 1) in approved && fitsGroups(last + group, options)) {
                        merged[merged.lastIndex] = last + group
                    } else {
                        merged += group
                    }
                }
                merged.map(AtomUnit::of)
            }
        return AtomMergeResult(units, requests, warnings)
    }

    private fun ref(index: Int) = "merge_${index + 1}"

    private fun state(pairs: List<Pair<List<ReviewAtom>, List<ReviewAtom>>>) =
        JsonObject().apply {
            add(
                "pairs",
                JsonArray().apply {
                    pairs.forEachIndexed { index, (first, second) ->
                        add(
                            JsonObject().apply {
                                addProperty("ref", ref(index))
                                addProperty("path", first.first().path)
                                addProperty("kind", first.first().kind.wire)
                                add("first", side(first))
                                add("second", side(second))
                            },
                        )
                    }
                },
            )
        }

    private fun side(atoms: List<ReviewAtom>) =
        JsonObject().apply {
            addProperty("label", atoms.joinToString(" + ") { it.label })
            addProperty("rows", "${atoms.first().rows.first}-${atoms.last().rows.last}")
            addProperty("text", clip(atoms.joinToString("\n") { it.text }, options.pairChars))
        }

    private companion object {
        const val DIFF_QUESTION =
            "Are the two neighbouring diff hunks in the pair with ref `%s` in `pairs` part of one logical change that one short " +
                "summary should cover together? Answer no when they are separate changes that each deserve their own sentence."
        const val CODE_QUESTION =
            "Are the two neighbouring pieces of code in the pair with ref `%s` in `pairs` so tightly connected that one short " +
                "summary should cover both, such as a helper used only by its neighbour or overloads of one operation? Answer no " +
                "when they do separate things that each deserve their own sentence."

        fun clip(
            text: String,
            chars: Int,
        ): String {
            if (text.length <= chars) return text
            val cut = text.lastIndexOf('\n', chars).takeIf { it > 0 } ?: chars
            return text.substring(0, cut) + "\n[cut: ${text.length - cut} more characters]"
        }
    }
}

/**
 * Estimates the decision requests [AtomMerger] needs for [atoms] under [options], accounting for deterministic tiny-atom
 * grouping, size caps, batching limits, and [AtomMergeOptions.maxRequests].
 */
fun estimateAtomMergeRequests(
    atoms: List<ReviewAtom>,
    options: AtomMergeOptions = AtomMergeOptions(),
): Int {
    if (atoms.isEmpty() || options.maxRequests <= 0) return 0
    val files = atoms.groupBy { it.path }.values.map { file -> deterministicGroups(file.sortedBy { it.rows.first }, options) }
    val pairs = mergeablePairs(files, options)
    if (pairs.isEmpty()) return 0
    return minOf(mergeBatches(pairs, files, options).size, options.maxRequests)
}

/** Groups of one file after joining tiny atoms with a neighbour. */
private fun deterministicGroups(
    atoms: List<ReviewAtom>,
    options: AtomMergeOptions,
): List<List<ReviewAtom>> {
    val groups = mutableListOf<List<ReviewAtom>>()
    var carry = emptyList<ReviewAtom>()
    for (atom in atoms) {
        val group = carry + atom
        carry = emptyList()
        if (atom.trivial || atom.weight <= options.tinyWeight) {
            if (fitsGroups(group, options)) {
                carry = group
            } else {
                // The carried atoms cannot join this one; they stay a unit of their own.
                groups += group.dropLast(1)
                carry = listOf(atom)
            }
            continue
        }
        if (fitsGroups(group, options)) {
            groups += group
        } else {
            groups += group.dropLast(1)
            groups += listOf(atom)
        }
    }
    if (carry.isNotEmpty()) {
        val last = groups.lastOrNull()
        if (last != null && fitsGroups(last + carry, options)) groups[groups.lastIndex] = last + carry else groups += carry
    }
    return groups.filter { it.isNotEmpty() }
}

private fun fitsGroups(
    atoms: List<ReviewAtom>,
    options: AtomMergeOptions,
): Boolean =
    atoms.size <= 1 || (atoms.sumOf { it.rows.count() } <= options.maxLines && atoms.sumOf { it.text.length } <= options.maxChars)

private fun mergeablePairs(
    files: List<List<List<ReviewAtom>>>,
    options: AtomMergeOptions,
): List<Pair<Int, Int>> =
    files.withIndex().flatMap { (fileIndex, groups) ->
        (0 until groups.size - 1).filter { fitsGroups(groups[it] + groups[it + 1], options) }.map { Pair(fileIndex, it) }
    }

/** Pairs in order, cut so each request holds at most [AtomMergeOptions.pairsPerRequest] and about [AtomMergeOptions.stateChars]. */
private fun mergeBatches(
    pairs: List<Pair<Int, Int>>,
    files: List<List<List<ReviewAtom>>>,
    options: AtomMergeOptions,
): List<List<Pair<Int, Int>>> {
    val result = mutableListOf<List<Pair<Int, Int>>>()
    var current = mutableListOf<Pair<Int, Int>>()
    var chars = 0
    for (pair in pairs) {
        val (file, index) = pair
        val size =
            minOf(files[file][index].sumOf { it.text.length }, options.pairChars) +
                minOf(files[file][index + 1].sumOf { it.text.length }, options.pairChars) + 200
        if (current.isNotEmpty() && (current.size >= options.pairsPerRequest || chars + size > options.stateChars)) {
            result += current
            current = mutableListOf()
            chars = 0
        }
        current += pair
        chars += size
    }
    if (current.isNotEmpty()) result += current
    return result
}
