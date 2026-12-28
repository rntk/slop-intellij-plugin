package dev.insight.review.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.InsightBundle
import dev.insight.core.withFractionProgress
import dev.insight.decisions.DecisionFn
import dev.insight.llm.CompletionFn
import dev.insight.model.ReviewSource
import dev.insight.prompts.Prompts
import dev.insight.review.ReviewAtoms
import dev.insight.review.atoms.AtomPhase
import dev.insight.review.atoms.AtomRunPlan
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomSummaryCache
import dev.insight.review.atoms.AtomSummaryWorkflow
import dev.insight.review.atoms.ReviewAtom
import dev.insight.review.atoms.atomRunOutcomeMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val LOG = logger<AtomsRunner>()

/**
 * Runs the Atoms view's summaries for a review: extraction, the model's merges and summaries, off the EDT under a
 * cancellable background progress. Its state is EDT-owned; [changed] runs on the EDT after every change of [running],
 * [progress] or [message] and after every saved batch. Results land only while the run is still the review's own and the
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
     * Starts a run unless one is active. [extract] finds the atoms (it may read PSI in its own read actions); [prompts]
     * is read once per run; [completion]
     * and [decisions] supply the model, and are called inside the run, never on a blocked EDT; [completion] throws an
     * [IllegalStateException] or [IllegalArgumentException] without a configured model. [confirm] may cancel a large run.
     * [save] receives every incremental store on the EDT.
     */
    fun <F : ReviewSource> start(
        files: List<F>,
        stored: ReviewAtoms,
        cache: AtomSummaryCache? = null,
        current: () -> Boolean,
        extract: suspend (List<F>) -> List<ReviewAtom>,
        prompts: () -> Prompts,
        completion: suspend () -> CompletionFn,
        decisions: suspend () -> DecisionFn?,
        fresh: Boolean = false,
        confirm: suspend (estimatedRequests: Int) -> Boolean = { true },
        save: (AtomSummaries) -> Unit,
    ): Job? {
        job?.takeIf { it.isActive }?.let { return it }
        message = null
        progress = InsightBundle.message("atoms.runner.starting")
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
                    withBackgroundProgress(project, InsightBundle.message("atoms.runner.title"), cancellable = true) {
                        withFractionProgress(InsightBundle.message("atoms.runner.finding")) { report ->
                            if (!fresh && cache != null && cache.restoreInto(stored, files, ::live)) changed()
                            if (!live()) return@withFractionProgress
                            val plan = AtomRunPlan.of(files, stored, fresh)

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
                                if (plan.holdsBack(summaries)) return@saveBatch
                                val updated = plan.changedFiles(summaries)
                                if (updated.isNotEmpty()) {
                                    cache?.save(files, summaries.byFile(updated))
                                    plan.saved(summaries, updated)
                                }
                                withContext(Dispatchers.EDT) { keep(summaries) }
                            }
                            val unplanned = plan.unplanned
                            val atoms = if (unplanned.isEmpty()) emptyList() else withContext(Dispatchers.Default) { extract(unplanned) }
                            if (!live()) return@withFractionProgress
                            if (plan.isIdle(atoms)) {
                                plan.idleBatch()?.let { saveBatch(it) }
                                if (live() && plan.plannedUnits.isEmpty()) message = InsightBundle.message("atoms.runner.empty")
                                return@withFractionProgress
                            }
                            val complete =
                                try {
                                    completion()
                                } catch (e: RuntimeException) {
                                    // CancellationException is an IllegalStateException; let it stop the run.
                                    if (e is CancellationException ||
                                        (e !is IllegalStateException && e !is IllegalArgumentException)
                                    ) {
                                        throw e
                                    }
                                    if (live()) message = InsightBundle.message("atoms.runner.no.assistant", e.message.toString())
                                    return@withFractionProgress
                                }
                            val decide = if (atoms.isEmpty()) null else decisions()
                            val requests = withContext(Dispatchers.Default) { plan.estimateRequests(atoms, withDecisions = decide != null) }
                            if (requests > 0 && !confirm(requests)) {
                                if (live()) message = InsightBundle.message("atoms.runner.cancelled")
                                return@withFractionProgress
                            }
                            val workflow = AtomSummaryWorkflow(complete, decide, prompts())
                            val result =
                                withContext(Dispatchers.Default) {
                                    workflow.run(atoms, plan.previous, onProgress, saveBatch, plan.plannedUnits)
                                }
                            if (!live()) return@withFractionProgress
                            message = atomRunOutcomeMessage(result)
                        }
                    }
                } catch (e: CancellationException) {
                    if (job === run) message = InsightBundle.message("atoms.runner.stopped")
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Atom summaries failed", e)
                    if (live()) message = InsightBundle.message("atoms.runner.failed", e.message ?: e.javaClass.simpleName)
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
        message = InsightBundle.message("atoms.runner.stopped")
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
        AtomPhase.MERGE ->
            if (total >
                0
            ) {
                InsightBundle.message("atoms.runner.merge.progress", done.toString(), total.toString())
            } else {
                InsightBundle.message("atoms.runner.merge")
            }
        AtomPhase.SUMMARIZE ->
            if (total >
                0
            ) {
                InsightBundle.message("atoms.runner.summarize.progress", done.toString(), total.toString())
            } else {
                InsightBundle.message("atoms.runner.summarize")
            }
    }
