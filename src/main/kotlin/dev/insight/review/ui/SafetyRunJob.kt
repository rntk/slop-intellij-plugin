package dev.insight.review.ui

import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import dev.insight.core.describeFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

private val LOG = logger<SafetyRunJob>()

internal const val SAFETY_STOPPED = "Stopped before it finished."

/**
 * One kind of check's background run, at most one at a time, and its progress. The work runs in a job of its own, so that
 * cancelling it, here or in the IDE's progress, still lets the results it left behind be stored. EDT only; [scope] dispatches
 * to it.
 */
internal class SafetyRunJob(
    private val scope: CoroutineScope,
    private val withProgress: suspend (String, suspend () -> Unit) -> Unit,
    /** Called after each change of [progress]. */
    private val changed: () -> Unit,
) {
    private var work: Job? = null
    private var stopReason: String? = null

    @Volatile
    private var step = 0 to 0
    private val stepPosted = AtomicBoolean()

    var progress = SafetyProgress()
        private set

    val running: Boolean get() = progress.running

    /** Shows why a run could not start. */
    fun refuse(reason: String) {
        if (running) return
        progress = SafetyProgress(failure = reason)
        changed()
    }

    /**
     * Runs [work] under the IDE progress [title]; it switches threads itself, reports the done and total [unit]s from any
     * thread and returns why it ended early, or null. Then [finish] stores what the work left, however it ended; the run
     * counts as running until that is done.
     */
    fun start(
        title: String,
        unit: String,
        work: suspend (onStep: (Int, Int) -> Unit) -> String?,
        finish: suspend () -> Unit,
    ) {
        check(!running)
        stopReason = null
        step = 0 to 0
        progress = SafetyProgress(running = true, unit = unit)
        var completed = false
        var failure: String? = null
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    withProgress(title) { failure = work(::onStep) }
                    completed = true
                } catch (e: CancellationException) {
                    LOG.debug("$title was cancelled", e)
                } catch (e: Exception) {
                    if (e !is ControlFlowException) {
                        LOG.warn("$title failed", e)
                        failure = describeFailure(e)
                        completed = true
                    }
                }
            }
        this.work = job
        scope.launch {
            job.join()
            try {
                finish()
            } finally {
                val (done, total) = step
                progress =
                    SafetyProgress(
                        unit = unit,
                        done = done,
                        total = total,
                        failure = if (completed) failure else stopReason ?: SAFETY_STOPPED,
                    )
                this@SafetyRunJob.work = null
                changed()
            }
        }
        changed()
    }

    fun stop(reason: String = SAFETY_STOPPED) {
        val running = work?.takeIf { it.isActive || !it.isCompleted } ?: return
        if (stopReason == null) stopReason = reason
        running.cancel()
    }

    private fun onStep(
        done: Int,
        total: Int,
    ) {
        step = done to total
        // One pending update shows the latest step, however many came meanwhile.
        if (!stepPosted.compareAndSet(false, true)) return
        scope.launch {
            stepPosted.set(false)
            if (!progress.running) return@launch
            val (shownDone, shownTotal) = step
            progress = progress.copy(done = shownDone, total = shownTotal)
            changed()
        }
    }
}
