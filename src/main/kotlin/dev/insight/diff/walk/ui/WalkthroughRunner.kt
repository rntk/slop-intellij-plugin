package dev.insight.diff.walk.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.core.withFractionProgress
import dev.insight.diff.ReviewSnapshot
import dev.insight.diff.walk.WalkHunk
import dev.insight.diff.walk.WalkPhase
import dev.insight.diff.walk.WalkProgress
import dev.insight.diff.walk.WalkScope
import dev.insight.diff.walk.Walkthrough
import dev.insight.diff.walk.WalkthroughWorkflow
import dev.insight.diff.walk.scopedTo
import dev.insight.llm.CompletionFn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

private val LOG = logger<WalkthroughRunner>()

/** Runs work under a progress indicator with a title, giving it where to report a text and, when known, the fraction done. */
internal typealias WalkProgressIndicator =
    suspend (title: String, work: suspend (report: (text: String, fraction: Double?) -> Unit) -> Unit) -> Unit

/**
 * Builds a review's walkthroughs one at a time, off the EDT, and holds the status its page shows. Its state is EDT-owned, and
 * [scope] must run there too; [changed] runs there after every change of [progress] and every saved walkthrough. Results land
 * only while the run is still the review's own and the run's `current` check (same revision, tab open) holds.
 */
internal class WalkthroughRunner(
    private val scope: CoroutineScope,
    /** Where updates of the workflow are published. */
    private val ui: CoroutineContext,
    private val indicator: WalkProgressIndicator,
    private val changed: () -> Unit,
) {
    private var job: Job? = null

    /** The run in progress, else null. */
    val running: Job? get() = job?.takeIf { it.isActive }

    /** The scope key of the run in progress or that set [message]; null for the whole change. */
    var runKey: String? = null
        private set

    var progress: String? = null
        private set

    var message: String? = null
        private set

    /**
     * Walks [snapshot], already split into [hunks], with an optional reviewer [focus]; with a [walkScope] the run is scoped to
     * that pick. Call it only while no run is [running]. [completion] and [workflow] are called inside the run; [completion]
     * throws an [IllegalArgumentException] without a configured model, and then every hunk is listed as not linked. [save]
     * receives every walkthrough on the EDT and tells whether it was kept.
     */
    fun start(
        snapshot: ReviewSnapshot,
        hunks: List<WalkHunk>,
        focus: String?,
        walkScope: WalkScope?,
        current: () -> Boolean,
        completion: suspend () -> CompletionFn,
        workflow: suspend (CompletionFn) -> WalkthroughWorkflow,
        save: (Walkthrough) -> Boolean,
    ): Job {
        check(running == null) { "A walkthrough is already running" }
        runKey = walkScope?.key
        message = null
        progress = "Starting…"
        val launched =
            scope.launch(start = CoroutineStart.LAZY) {
                val run = coroutineContext[Job]

                fun live() = job === run && current()
                try {
                    val complete =
                        try {
                            completion()
                        } catch (e: IllegalArgumentException) {
                            if (live()) {
                                message = "No assistant is configured (${e.message}). Every change is listed as not linked; " +
                                    "set up a model in Settings, then build the walkthrough."
                                save(Walkthrough(hunks).ensureEveryHunkShown().let { walk -> walkScope?.let(walk::scopedTo) ?: walk })
                            }
                            return@launch
                        }
                    val walk = workflow(complete)
                    indicator(walkScope?.let { "Walking through ${it.label}" } ?: "Building diff walkthrough") { report ->
                        withContext(Dispatchers.Default) {
                            walk.run(
                                snapshot,
                                focus,
                                walkScope,
                                splitHunks = hunks,
                                onUpdate = { walkthrough ->
                                    withContext(ui) {
                                        if (live() && save(walkthrough)) changed()
                                    }
                                },
                                onProgress = { reached ->
                                    val text = walkProgressText(reached)
                                    report(text, walkProgressFraction(reached))
                                    withContext(ui) {
                                        if (live()) {
                                            progress = text
                                            changed()
                                        }
                                    }
                                },
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Walkthrough failed", e)
                    if (live()) message = "The walkthrough failed: ${e.message ?: e.javaClass.simpleName}"
                } finally {
                    if (live()) {
                        progress = null
                        job = null
                        changed()
                    }
                }
            }
        job = launched
        launched.start()
        changed()
        return launched
    }

    /** Stops the run in progress, which still saves what it found so far. */
    fun stop() {
        job?.cancel()
    }

    /** Stops any run and forgets its status, as when the diff changes. */
    fun reset() {
        job?.cancel()
        job = null
        progress = null
        message = null
    }

    /** Forgets what the last run under [key] ended with, unless a run is in progress. */
    fun clearMessage(key: String?) {
        if (runKey == key && running == null) message = null
    }
}

/** A [WalkthroughRunner] that shows its runs as background tasks of [project]. */
internal fun projectWalkthroughRunner(
    project: Project,
    scope: CoroutineScope,
    changed: () -> Unit,
) = WalkthroughRunner(
    scope,
    Dispatchers.EDT,
    indicator = { title, work -> withBackgroundProgress(project, title, cancellable = true) { withFractionProgress(run = work) } },
    changed,
)

/** How far a run is, or null while that is unknown. */
internal fun walkProgressFraction(progress: WalkProgress): Double? =
    when (progress.phase) {
        WalkPhase.WALKING -> if (progress.total > 0) progress.handled.toDouble() / progress.total else null
        WalkPhase.DONE -> 1.0
        WalkPhase.TRIAGE, WalkPhase.VERIFYING -> null
    }

/** The report of a scheduled run once it ended, from the [walkthrough] it left, if any, and the runner's [message]. */
internal fun walkthroughReply(
    walkthrough: Walkthrough?,
    message: String?,
): String {
    if (walkthrough == null) return message ?: "The walkthrough did not run."
    val coverage = walkthrough.coverage()
    return buildString {
        message?.let { append(it).append("\n\n") }
        append(if (walkthrough.complete) "Built the walkthrough: " else "The walkthrough stopped early: ")
        append("${walkStoryCount(walkthrough)} steps; ${walkCoverageText(coverage)}.")
        walkthrough.warnings.forEach { append("\n- ").append(it) }
        append("\n\nOpen the Walkthrough view to follow each step from its root through what it leads to.")
    }
}
