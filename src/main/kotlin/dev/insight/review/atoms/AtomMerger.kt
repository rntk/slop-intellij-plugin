package dev.insight.review.atoms

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
import dev.insight.llm.LlmContextLimitException
import dev.insight.llm.forEachConcurrently
import dev.insight.llm.packBatches
import dev.insight.prompts.Prompts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Collections
import java.util.IdentityHashMap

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
    /** Decision requests in flight at once. */
    val concurrency: Int = 4,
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
    private val prompts: Prompts,
    private val options: AtomMergeOptions = AtomMergeOptions(),
) {
    suspend fun merge(
        atoms: List<ReviewAtom>,
        onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
    ): AtomMergeResult {
        val plan = mergePlan(atoms, options)
        if (decide == null || plan.candidates.isEmpty()) return AtomMergeResult(plan.apply(emptySet(), options), 0, emptyList())
        val decisions = Decisions(decide, plan.candidates.size, onProgress)
        onProgress(0, plan.candidates.size)
        forEachConcurrently(mergeBatches(plan.candidates, options), options.concurrency) { decisions.ask(it) }
        return AtomMergeResult(plan.apply(decisions.approved, options), decisions.requests, decisions.warnings())
    }

    /** Asks [decide] about batches of candidates, collecting the approved ones, request count and failures. */
    private inner class Decisions(
        private val decide: DecisionFn,
        private val total: Int,
        private val onProgress: suspend (done: Int, total: Int) -> Unit,
    ) {
        // Batches are asked concurrently; the counters below are guarded by this, and progress is reported in order under it.
        private val lock = Mutex()
        val approved = HashSet<MergeCandidate>()
        var requests = 0
            private set
        private var done = 0
        private var failures = 0
        private var lastError: String? = null
        private var skipped = 0

        /** Asks about [batch] in one request, halving it on a context-limit failure; beyond the request limit it is skipped. */
        suspend fun ask(batch: List<MergeCandidate>) {
            val allowed =
                lock.withLock {
                    if (requests >= options.maxRequests) {
                        skipped += batch.size
                        false
                    } else {
                        requests++
                        true
                    }
                }
            if (!allowed) return
            try {
                val response = decide.invoke(atomMergeRequest(batch, prompts, options))
                val accepted =
                    batch.filterIndexed { index, _ ->
                        val noul = (response.answers[mergeRef(index)] as? DecisionAnswer.Noul)?.noul
                        noul != null && noul >= options.threshold
                    }
                lock.withLock { approved += accepted }
            } catch (e: CancellationException) {
                throw e
            } catch (e: LlmContextLimitException) {
                if (batch.size > 1) {
                    batch.chunked((batch.size + 1) / 2).forEach { ask(it) }
                    return
                }
                lock.withLock { fail(e) }
            } catch (e: Exception) {
                lock.withLock { fail(e) }
                LOG.warn("Atom merge decisions failed", e)
            }
            lock.withLock {
                done += batch.size
                onProgress(done.coerceAtMost(total), total)
            }
        }

        /** Call under [lock]. */
        private fun fail(e: Exception) {
            failures++
            lastError = e.message ?: e.javaClass.simpleName
        }

        fun warnings(): List<String> =
            listOfNotNull(
                "Merge decisions failed for $failures requests ($lastError); those atoms stay separate.".takeIf { failures > 0 },
                "$skipped atom pairs stayed separate beyond the decisions request limit.".takeIf { skipped > 0 },
            )
    }
}

private fun mergeRef(index: Int) = "merge_${index + 1}"

/** The request asking about each of [candidates], in the words for its kind of review. */
internal fun atomMergeRequest(
    candidates: List<MergeCandidate>,
    prompts: Prompts,
    options: AtomMergeOptions = AtomMergeOptions(),
): DecisionRequest {
    val questions =
        candidates.withIndex().associate { (index, candidate) ->
            val merging = AtomMergePipeline.of(candidate.left.first().dialect)
            mergeRef(index) to DecisionQuestion.Noul(merging.question(prompts, mergeRef(index)))
        }
    return DecisionRequest(mergeState(candidates, options), questions)
}

private fun mergeState(
    candidates: List<MergeCandidate>,
    options: AtomMergeOptions,
) = JsonObject().apply {
    add(
        "pairs",
        JsonArray().apply {
            candidates.forEachIndexed { index, candidate ->
                val first = candidate.left
                val second = candidate.right
                add(
                    JsonObject().apply {
                        addProperty("ref", mergeRef(index))
                        addProperty("path", first.first().path)
                        addProperty("kind", first.first().kind.wire)
                        add("first", mergeSide(first, options))
                        add("second", mergeSide(second, options))
                    },
                )
            }
        },
    )
}

private fun mergeSide(
    atoms: List<ReviewAtom>,
    options: AtomMergeOptions,
) = JsonObject().apply {
    addProperty("label", atoms.joinToString(" + ") { it.label })
    addProperty("rows", "${atoms.first().rows.first}-${atoms.last().rows.last}")
    addProperty("text", clipLines(atoms.joinToString("\n") { it.text }, options.pairChars))
}

/** The first [chars] characters of [text], cut at a line, saying how much is missing. */
private fun clipLines(
    text: String,
    chars: Int,
): String {
    if (text.length <= chars) return text
    val cut = text.lastIndexOf('\n', chars).takeIf { it > 0 } ?: chars
    return text.substring(0, cut) + "\n[cut: ${text.length - cut} more characters]"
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
    val candidates = mergePlan(atoms, options).candidates
    if (candidates.isEmpty()) return 0
    return minOf(mergeBatches(candidates, options).size, options.maxRequests)
}

/** Two neighbouring groups of one file that a decision may join: [left] directly precedes [right]. */
internal class MergeCandidate(
    val left: List<ReviewAtom>,
    val right: List<ReviewAtom>,
)

/** Every file's groups after the deterministic pass, in row order, and the neighbouring pairs that fit the size cap. */
private class MergePlan(
    val files: List<List<List<ReviewAtom>>>,
    val candidates: List<MergeCandidate>,
) {
    /** Units of every file, each [approved] candidate's right group joined onto its left neighbour's chain while the cap allows. */
    fun apply(
        approved: Collection<MergeCandidate>,
        options: AtomMergeOptions,
    ): List<AtomUnit> {
        val joined = Collections.newSetFromMap(IdentityHashMap<List<ReviewAtom>, Boolean>())
        approved.mapTo(joined) { it.right }
        return files.flatMap { groups ->
            val merged = mutableListOf<List<ReviewAtom>>()
            for (group in groups) {
                val last = merged.lastOrNull()
                if (last != null && group in joined && fitsGroups(last + group, options)) {
                    merged[merged.lastIndex] = last + group
                } else {
                    merged += group
                }
            }
            merged.map(AtomUnit::of)
        }
    }
}

private fun mergePlan(
    atoms: List<ReviewAtom>,
    options: AtomMergeOptions,
): MergePlan {
    val files = atoms.groupBy { it.path }.values.map { file -> deterministicGroups(file.sortedBy { it.rows.first }, options) }
    val candidates =
        files.flatMap { groups ->
            groups
                .zipWithNext()
                .filter { (left, right) ->
                    fitsGroups(left + right, options)
                }.map { (left, right) -> MergeCandidate(left, right) }
        }
    return MergePlan(files, candidates)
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
): Boolean = atoms.size <= 1 || (atoms.sumOf { it.rows.count() } <= options.maxLines && atoms.sumOf { it.textLength } <= options.maxChars)

/** Candidates in order, cut so each request holds at most [AtomMergeOptions.pairsPerRequest] and about [AtomMergeOptions.stateChars]. */
private fun mergeBatches(
    candidates: List<MergeCandidate>,
    options: AtomMergeOptions,
): List<List<MergeCandidate>> =
    packBatches(candidates, options.pairsPerRequest, options.stateChars) { candidate ->
        minOf(candidate.left.sumOf { it.textLength }, options.pairChars) +
            minOf(candidate.right.sumOf { it.textLength }, options.pairChars) + 200
    }
