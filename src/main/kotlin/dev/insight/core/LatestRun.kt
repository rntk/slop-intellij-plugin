package dev.insight.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Work of which only the latest run counts, such as scoring for the question now asked. The job and the progress belong to
 * the [Run], so replacing or abandoning it drops both at once and nothing an older run does later can show.
 *
 * Confined to one thread, to which the scope given to [Run.launch] must dispatch.
 */
internal class LatestRun {
    private var latest: Run? = null

    /** How many of how many are done in the latest run; null when there is none or it does not count. */
    val progress: Pair<Int, Int>? get() = latest?.progress

    /** False between [begin] and [Run.launch], and once the run was stopped or finished. */
    val isRunning: Boolean get() = latest?.job?.isActive == true

    /** Abandons the previous run for a new one, whose work starts with [Run.launch]. */
    fun begin(progress: Pair<Int, Int>? = null): Run {
        abandon()
        return Run(progress).also { latest = it }
    }

    /** Cancels the run and forgets it: it is no longer current, so its own cleanup must leave the shared state alone. */
    fun abandon() {
        val abandoned = latest
        // Forgotten first, as cancelling may resume the run at once.
        latest = null
        abandoned?.job?.cancel()
    }

    /** Cancels the run but keeps it current, so that it can say it was stopped and [Run.finish]; false when none was running. */
    fun stop(): Boolean {
        if (!isRunning) return false
        latest?.job?.cancel()
        return true
    }

    inner class Run internal constructor(
        /** Shown as [LatestRun.progress] only while this run is current. */
        var progress: Pair<Int, Int>?,
    ) {
        internal var job: Job? = null
            private set

        /** False once this run finished, was abandoned, or was replaced. */
        val isCurrent: Boolean get() = latest === this

        /** Starts the work of this run, unless it was already replaced. [block] should end with [finish]. */
        fun launch(
            scope: CoroutineScope,
            block: suspend CoroutineScope.() -> Unit,
        ) {
            check(job == null) { "The run was already launched" }
            if (!isCurrent) return
            // Lazy, so that the job is known before any of the work runs, even when the scope runs it at once.
            val launched = scope.launch(start = CoroutineStart.LAZY, block = block)
            job = launched
            // A job cancelled before it started never enters the block, so the block cannot finish the run.
            launched.invokeOnCompletion { finish() }
            launched.start()
        }

        /** Ends this run and clears its progress; false, changing nothing, when it is no longer current. */
        fun finish(): Boolean {
            if (!isCurrent) return false
            latest = null
            return true
        }
    }
}
