package dev.insight.review.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.core.withFractionProgress
import dev.insight.decisions.DecisionFn
import dev.insight.llm.CompletionFn
import dev.insight.review.ReviewAtoms
import dev.insight.review.ReviewSource
import dev.insight.review.atoms.AtomPhase
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomSummaryWorkflow
import dev.insight.review.atoms.ReviewAtom
import dev.insight.review.atoms.estimateAtomRunRequests
import dev.insight.review.atoms.estimateUnitSummaryRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val LOG = logger<AtomsRunner>()

/**
 * Runs the Atoms view's summaries for a review tab: extraction, the model's merges and summaries, off the EDT under a
 * cancellable background progress. Its state is EDT-owned; [changed] runs on the EDT after every change of [running],
 * [progress] or [message] and after every saved batch. Results land only while the run is still the tab's own and the
 * run's `current` check (same revision, tab open) holds.
 */
internal class AtomsRunner(
    private val project: Project,
    private val scope: CoroutineScope,
    private val changed: () -> Unit,
) {
    private var job: Job? = null

    val running: Boolean get() = job?.isActive == true

    var progress: String? = null
        private set

    var message: String? = null
        private set

    /**
     * Starts a run unless one is active. [extract] finds the atoms (it may read PSI in its own read actions); [completion]
     * and [decisions] supply the model, and are called inside the run, never on a blocked EDT; [completion] throws an
     * [IllegalStateException] or [IllegalArgumentException] without a configured model. [confirm] may cancel a large run.
     * [save] receives every incremental store on the EDT.
     */
    fun <F : ReviewSource> start(
        files: List<F>,
        stored: ReviewAtoms,
        current: () -> Boolean,
        extract: suspend (List<F>) -> List<ReviewAtom>,
        completion: suspend () -> CompletionFn,
        decisions: suspend () -> DecisionFn?,
        fresh: Boolean = false,
        confirm: suspend (estimatedRequests: Int) -> Boolean = { true },
        save: (AtomSummaries) -> Unit,
    ): Job? {
        job?.takeIf { it.isActive }?.let { return it }
        message = null
        progress = "Starting…"
        val launched =
            scope.launch(start = CoroutineStart.LAZY) {
                val run = coroutineContext[Job]

                fun live() = job === run && current()

                fun keep(summaries: AtomSummaries) {
                    if (!live()) return
                    save(summaries)
                    changed()
                }
                try {
                    withBackgroundProgress(project, "Summarizing atoms", cancellable = true) {
                        withFractionProgress("Finding atoms…") { report ->
                            if (!fresh && stored.restore(files, ::live)) changed()
                            if (!live()) return@withFractionProgress
                            val previous = stored.summaries.takeUnless { fresh }
                            val planned = if (fresh) null else stored.shownFor(files)
                            val unplanned = if (fresh) files else files.filter { stored.fingerprints[it.path] != it.fingerprint }
                            val unplannedPaths = unplanned.mapTo(HashSet()) { it.path }
                            val paths = files.mapTo(LinkedHashSet()) { it.path }
                            val plannedCounts = planned?.summaryCountsByFile().orEmpty()
                            val savedCounts = (paths - unplannedPaths).associateWithTo(HashMap()) { plannedCounts[it] ?: 0 }

                            val onProgress: suspend (AtomPhase, Int, Int) -> Unit = { phase, done, total ->
                                val text = atomProgressText(phase, done, total)
                                report(text, if (total > 0) done.toDouble() / total else null)
                                withContext(Dispatchers.EDT) {
                                    if (live()) {
                                        progress = text
                                        changed()
                                    }
                                }
                            }
                            val saveBatch: suspend (AtomSummaries) -> Unit = saveBatch@{ summaries ->
                                // Regenerate keeps the old summaries shown until the new plan has a summary, so a stop or
                                // failure before the first batch loses nothing.
                                if (fresh && summaries.count == 0 && summaries.units.isNotEmpty()) return@saveBatch
                                val counts = summaries.summaryCountsByFile()
                                val updated = paths.filterTo(HashSet()) { savedCounts[it] != (counts[it] ?: 0) }
                                if (updated.isNotEmpty()) {
                                    stored.persist(files, summaries.byFile(updated))
                                    updated.forEach { path -> savedCounts[path] = counts[path] ?: 0 }
                                }
                                withContext(Dispatchers.EDT) { keep(summaries) }
                            }
                            val atoms = if (unplanned.isEmpty()) emptyList() else withContext(Dispatchers.Default) { extract(unplanned) }
                            if (!live()) return@withFractionProgress
                            val missing = planned?.missing().orEmpty()
                            if (atoms.isEmpty() && missing.isEmpty()) {
                                if (unplanned.isNotEmpty()) saveBatch(planned ?: AtomSummaries(emptyList()))
                                if (live() && planned?.units.isNullOrEmpty()) message = "No changes or declarations to summarize."
                                return@withFractionProgress
                            }
                            val complete =
                                try {
                                    completion()
                                } catch (e: IllegalStateException) {
                                    if (live()) message = "No assistant is configured (${e.message}); set up a model in Settings."
                                    return@withFractionProgress
                                } catch (e: IllegalArgumentException) {
                                    if (live()) message = "No assistant is configured (${e.message}); set up a model in Settings."
                                    return@withFractionProgress
                                }
                            val decide = if (atoms.isEmpty()) null else decisions()
                            val requests =
                                withContext(Dispatchers.Default) {
                                    estimateAtomRunRequests(atoms, withDecisions = decide != null) + estimateUnitSummaryRequests(missing)
                                }
                            if (requests > 0 && !confirm(requests)) {
                                if (live()) message = "Cancelled before it started."
                                return@withFractionProgress
                            }
                            val workflow = AtomSummaryWorkflow(complete, decide)
                            val result =
                                withContext(Dispatchers.Default) {
                                    workflow.run(atoms, previous, onProgress, saveBatch, planned?.units.orEmpty())
                                }
                            if (!live()) return@withFractionProgress
                            message =
                                result.error?.let { "Some atoms are still missing: $it" }
                                    ?: result.warnings.firstOrNull()?.let { warning ->
                                        if (result.warnings.size > 1) "$warning (+${result.warnings.size - 1} more)" else warning
                                    }
                        }
                    }
                } catch (e: CancellationException) {
                    if (job === run) message = "Stopped."
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Atom summaries failed", e)
                    if (live()) message = "Atom summaries failed: ${e.message ?: e.javaClass.simpleName}"
                } finally {
                    if (job === run) {
                        job = null
                        progress = null
                        changed()
                    }
                }
            }
        job = launched
        launched.start()
        changed()
        return launched
    }

    /** Stops the run in progress; summaries saved so far stay. */
    fun stop() {
        val running = job ?: return
        job = null
        progress = null
        message = "Stopped."
        running.cancel()
        changed()
    }

    /** Stops any run and forgets its status, as when the review's source changes. */
    fun reset() {
        job?.cancel()
        job = null
        progress = null
        message = null
    }
}

/** "Merging related atoms — 3 of 12 pairs", "Summarizing — 4 of 20 units". */
internal fun atomProgressText(
    phase: AtomPhase,
    done: Int,
    total: Int,
): String =
    when (phase) {
        AtomPhase.MERGE -> if (total > 0) "Merging related atoms — $done of $total pairs" else "Merging related atoms"
        AtomPhase.SUMMARIZE -> if (total > 0) "Summarizing — $done of $total units" else "Summarizing"
    }
