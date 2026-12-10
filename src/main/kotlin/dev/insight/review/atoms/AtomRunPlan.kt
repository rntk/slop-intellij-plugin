package dev.insight.review.atoms

import dev.insight.review.ReviewAtoms
import dev.insight.review.ReviewSource

/**
 * What an Atoms run over [files] works from: the [previous] summaries the workflow may reuse, the [planned] units of
 * unchanged files it resumes, and the [unplanned] files whose atoms must be extracted. A regeneration ([fresh]) plans
 * nothing and extracts every file. The plan also tracks, per file, how many summaries the cache already holds, so each
 * batch persists only the files it changed.
 */
internal class AtomRunPlan<F : ReviewSource> private constructor(
    val files: List<F>,
    val fresh: Boolean,
    val previous: AtomSummaries?,
    val planned: AtomSummaries?,
    val unplanned: List<F>,
) {
    private val paths = files.mapTo(LinkedHashSet()) { it.path }
    private val savedCounts: MutableMap<String, Int>

    init {
        val unplannedPaths = unplanned.mapTo(HashSet()) { it.path }
        val plannedCounts = planned?.summaryCountsByFile().orEmpty()
        savedCounts = (paths - unplannedPaths).associateWithTo(HashMap()) { plannedCounts[it] ?: 0 }
    }

    /** Planned units still without a summary. */
    val missing: List<AtomUnit> get() = planned?.missing().orEmpty()

    val plannedUnits: List<AtomUnit> get() = planned?.units.orEmpty()

    /** Whether extraction found no [atoms] and no planned unit lacks a summary, so the model has nothing to do. */
    fun isIdle(atoms: List<ReviewAtom>): Boolean = atoms.isEmpty() && missing.isEmpty()

    /** The batch an idle run saves so changed files without atoms are recorded as summarized; null when none changed. */
    fun idleBatch(): AtomSummaries? = if (unplanned.isEmpty()) null else planned ?: AtomSummaries(emptyList())

    /** Requests the workflow will make for [atoms] plus the planned units still missing a summary. */
    fun estimateRequests(
        atoms: List<ReviewAtom>,
        withDecisions: Boolean,
    ): Int = estimateAtomRunRequests(atoms, withDecisions) + estimateUnitSummaryRequests(missing)

    /**
     * Whether [summaries] is held back: a regeneration keeps the old summaries shown until the new plan has a summary,
     * so a stop or failure before the first batch loses nothing.
     */
    fun holdsBack(summaries: AtomSummaries): Boolean = fresh && summaries.count == 0 && summaries.units.isNotEmpty()

    /** The paths whose summary count in [summaries] differs from what was last [saved]. */
    fun changedFiles(summaries: AtomSummaries): Set<String> {
        val counts = summaries.summaryCountsByFile()
        return paths.filterTo(LinkedHashSet()) { savedCounts[it] != (counts[it] ?: 0) }
    }

    /** Records that [summaries] was persisted for [changed]. */
    fun saved(
        summaries: AtomSummaries,
        changed: Set<String>,
    ) {
        val counts = summaries.summaryCountsByFile()
        changed.forEach { savedCounts[it] = counts[it] ?: 0 }
    }

    companion object {
        /** Plans a run over [files] from [stored], whose summaries must already be restored; [fresh] regenerates all. */
        fun <F : ReviewSource> of(
            files: List<F>,
            stored: ReviewAtoms,
            fresh: Boolean,
        ): AtomRunPlan<F> =
            if (fresh) {
                AtomRunPlan(files, fresh = true, previous = null, planned = null, unplanned = files)
            } else {
                AtomRunPlan(
                    files,
                    fresh = false,
                    previous = stored.summaries,
                    planned = stored.shownFor(files),
                    unplanned = files.filter { stored.fingerprints[it.path] != it.fingerprint },
                )
            }
    }
}

/** The status a finished run leaves: its error, else its first warning and how many more; null when clean. */
internal fun atomRunOutcomeMessage(result: AtomSummaryResult): String? =
    result.error?.let { "Some atoms are still missing: $it" }
        ?: result.warnings.firstOrNull()?.let { warning ->
            if (result.warnings.size > 1) "$warning (+${result.warnings.size - 1} more)" else warning
        }
