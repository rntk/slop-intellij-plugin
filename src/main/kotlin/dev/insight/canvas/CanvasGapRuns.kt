package dev.insight.canvas

import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.callgraph.GapSource
import dev.insight.callgraph.GapUnit
import dev.insight.callgraph.SchematicGapWorkflow
import dev.insight.core.withCountProgress
import dev.insight.settings.configuredPrompts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

internal typealias GapSummarizer = suspend (GapSource, GapUnit) -> String?

/** Runs a batch of gaps under a progress titled by its first argument. */
internal typealias GapProgress =
    suspend (String, suspend (onProgress: suspend (Int, Int) -> Unit) -> CanvasGapSummaries.Result) -> CanvasGapSummaries.Result

/**
 * The gap summaries being written, one run per card, each saved in [model] as it arrives. [read] gives the code around a
 * gap of a card, and [summarizer] a summarizer for one run. [onStatus] shows how a run goes, and [onFinished] follows each
 * run, however it ended. Confined to [context].
 */
internal class CanvasGapRuns(
    private val scope: CoroutineScope,
    private val model: CanvasSessionModel,
    private val source: (cardId: String) -> CanvasSource?,
    private val read: suspend (cardId: String, unit: GapUnit) -> GapSource,
    private val summarizer: suspend () -> GapSummarizer,
    private val progress: GapProgress,
    private val onStatus: (String) -> Unit,
    private val onFinished: () -> Unit,
    private val context: CoroutineContext = Dispatchers.EDT,
) {
    private val jobs = HashMap<String, Job>()

    fun running(cardId: String): Boolean = jobs[cardId]?.isActive == true

    /**
     * Summarizes, one at a time, the gaps of [cardId]'s source without a current summary;
     * each summary is saved as it arrives. A replaced source (the card expanded or closed) ends the run.
     */
    fun start(cardId: String) {
        if (running(cardId)) return
        val source = source(cardId) ?: return
        val card = model.card(cardId) ?: return
        val units = source.unsummarizedGaps(card.gapSummaries)
        if (units.isEmpty()) {
            onStatus("Every gap of this source is summarized.")
            return
        }
        // Lazy, so that the job is known before any of the work runs.
        val job = scope.launch(context, start = CoroutineStart.LAZY) { summarize(cardId, card.title, source, units) }
        jobs[cardId] = job
        job.start()
    }

    private suspend fun CoroutineScope.summarize(
        cardId: String,
        name: String,
        source: CanvasSource,
        units: List<GapUnit>,
    ) {
        try {
            val summaries =
                CanvasGapSummaries(
                    read = { read(cardId, it) },
                    summarize = summarizer(),
                    isCurrent = { source(cardId) === source },
                    publish = { model.addGapSummary(cardId, it) },
                    onFailure = { LOG.warn("Canvas gap summary of $name failed", it) },
                )
            val result =
                progress("Summarizing gaps of $name") { onProgress ->
                    summaries
                        .run(source, units) { completed, total ->
                            onProgress(completed, total)
                            onStatus("Summarizing gaps of $name: ${completed + 1} / $total…")
                        }.also { onProgress(units.size, units.size) }
                }
            onStatus(
                if (result.failed == 0) {
                    ""
                } else {
                    "${result.failed} of ${units.size} gaps of $name could not be summarized: ${result.problem}"
                },
            )
        } catch (e: CancellationException) {
            onStatus("")
            throw e
        } catch (e: Throwable) {
            if (e is ControlFlowException) throw e
            LOG.warn("Canvas gap summary of $name failed", e)
            onStatus("Could not summarize gaps of $name: ${e.reason}")
        } finally {
            if (jobs[cardId] === coroutineContext.job) jobs.remove(cardId)
            onFinished()
        }
    }

    fun cancel(cardId: String) {
        jobs.remove(cardId)?.cancel()
    }

    fun cancelAll() {
        val running = jobs.values.toList()
        // Forgotten first, as cancelling may resume a run at once.
        jobs.clear()
        running.forEach(Job::cancel)
    }

    private companion object {
        val LOG = logger<CanvasGapRuns>()
    }
}

/** Summarizes gaps with the model of [services], off the UI thread. */
internal suspend fun canvasGapSummarizer(services: CanvasSessionServices): GapSummarizer {
    val complete = withContext(Dispatchers.IO) { services.complete() }
    val workflow = SchematicGapWorkflow(services.maxContextChars(), configuredPrompts(), complete)
    return { input, unit -> withContext(Dispatchers.Default) { workflow.summarize(input, unit) } }
}

/** Shows a gap run as a background task of [project] that counts its gaps. */
internal fun canvasGapProgress(project: Project): GapProgress =
    { title, run -> withBackgroundProgress(project, title) { withCountProgress(title, "gaps", run) } }
