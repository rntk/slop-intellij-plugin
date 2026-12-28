package dev.insight.review.atoms

import dev.insight.decisions.DecisionFn
import dev.insight.llm.CompletionFn
import dev.insight.prompts.Prompts

/** Every threshold of the atom summaries flow. */
data class AtomOptions(
    val merge: AtomMergeOptions = AtomMergeOptions(),
    val summary: AtomSummaryOptions = AtomSummaryOptions(),
)

/** A phase of [AtomSummaryWorkflow.run], for progress text. */
enum class AtomPhase {
    /** Asking which neighbouring atoms to merge; counts are atom pairs. */
    MERGE,

    /** Writing summaries; counts are units. */
    SUMMARIZE,
}

/** How a run ended: the document to show, the requests made, and warnings or the last failure when units are missing. */
data class AtomSummaryResult(
    val document: AtomDocument,
    val decisionRequests: Int,
    val completionRequests: Int,
    val warnings: List<String>,
    val error: String?,
)

/**
 * Merges extracted atoms into units with [AtomMerger], keeps [previous] summaries of units whose content is unchanged,
 * and writes the rest with [AtomSummarizer]. Extraction ([diffAtoms], [sourceAtoms] or [codeAtoms]) is the caller's.
 */
class AtomSummaryWorkflow(
    complete: CompletionFn,
    decide: DecisionFn?,
    prompts: Prompts,
    private val options: AtomOptions = AtomOptions(),
) {
    private val merger = AtomMerger(decide, prompts, options.merge)
    private val summarizer = AtomSummarizer(complete, prompts, options.summary)

    /**
     * [planned] holds previously merged units from files outside [atoms]. [save] receives the whole store once the merge
     * plan is ready and after every accepted batch. [onProgress] reports the phase with done and total counts.
     */
    suspend fun run(
        atoms: List<ReviewAtom>,
        previous: AtomSummaries? = null,
        onProgress: suspend (phase: AtomPhase, done: Int, total: Int) -> Unit = { _, _, _ -> },
        save: suspend (AtomSummaries) -> Unit = {},
        planned: List<AtomUnit> = emptyList(),
    ): AtomSummaryResult {
        val merged = merger.merge(atoms) { done, total -> onProgress(AtomPhase.MERGE, done, total) }
        return summarize(planned + merged.units, previous, onProgress, save)
            .copy(decisionRequests = merged.requests, warnings = merged.warnings)
    }

    /**
     * Writes missing summaries of already merged [units], such as after a failed run; [previous] is reused by content key.
     * Makes no decision requests and reports no warnings; [run] adds those of its merge.
     */
    suspend fun summarize(
        units: List<AtomUnit>,
        previous: AtomSummaries? = null,
        onProgress: suspend (phase: AtomPhase, done: Int, total: Int) -> Unit = { _, _, _ -> },
        save: suspend (AtomSummaries) -> Unit = {},
    ): AtomSummaryResult {
        var current = previous?.retainedIn(units) ?: AtomSummaries(units)
        save(current)
        val missing = current.missing()
        val reused = current.count
        val run =
            summarizer.summarize(
                missing,
                onProgress = { done, _ -> onProgress(AtomPhase.SUMMARIZE, reused + done, units.size) },
            ) { batch ->
                current = current.with(batch)
                save(current)
            }
        return AtomSummaryResult(AtomDocument(current), decisionRequests = 0, run.requests, warnings = emptyList(), run.error)
    }
}

/**
 * Estimates the total requests (merge decisions when [withDecisions] is true, plus summary completions) that
 * [AtomSummaryWorkflow.run] needs for [atoms] under [options].
 */
fun estimateAtomRunRequests(
    atoms: List<ReviewAtom>,
    withDecisions: Boolean,
    options: AtomOptions = AtomOptions(),
): Int =
    (if (withDecisions) estimateAtomMergeRequests(atoms, options.merge) else 0) +
        estimateUnmergedAtomSummaryRequests(atoms, options.summary)
