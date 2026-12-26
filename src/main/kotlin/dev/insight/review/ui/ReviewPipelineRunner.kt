package dev.insight.review.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewPipelineQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

private val LOG = logger<ReviewPipelineRunner>()

/** The review a [ReviewPipelineRunner] works for; called on the EDT, apart from [withProgress] and [run]. */
internal interface ReviewPipelineHost {
    val isDisposed: Boolean

    /** Whether the review has loaded files and generates nothing at the moment. */
    val canStart: Boolean

    val atomsRunning: Boolean

    fun isDone(pipeline: ReviewPipeline): Boolean

    fun progressTitle(pipeline: ReviewPipeline): String

    /** Runs [work] off the EDT under the IDE progress [title]; cancelling the progress stops it. */
    suspend fun withProgress(
        title: String,
        work: suspend () -> Unit,
    )

    /** Runs [pipeline], never [ReviewPipeline.ATOMS]; returns the report of a run that left work undone, else null. */
    suspend fun run(pipeline: ReviewPipeline): String?

    /** Starts the Atoms page's own run on the whole review; null when it cannot start. */
    fun startAtoms(): Job?

    /** A background run started; not called for Atoms. */
    fun started()

    /** A background run ended, however it did; also called once the review is disposed. */
    fun ended()

    fun showIncomplete(
        pipeline: ReviewPipeline,
        report: String,
    )

    fun showFailure(
        title: String,
        failure: Exception,
    )
}

/**
 * Runs a review's pipelines in the background, one at a time, and the scheduled ones one after another. Its state is confined
 * to the EDT, to which [scope] must dispatch.
 */
internal class ReviewPipelineRunner(
    private val scope: CoroutineScope,
    private val host: ReviewPipelineHost,
    /** Runs an action later on the EDT, after the current event. */
    private val later: (() -> Unit) -> Unit,
    private val ui: CoroutineContext = Dispatchers.EDT,
) {
    /** The pipeline in progress; the review runs one at a time, apart from its chat. */
    private var work: Job? = null

    /** The pipeline [work] runs, if any. */
    private var running: ReviewPipeline? = null

    private val queue = ReviewPipelineQueue()
    private var checkPending = false

    val busy: Boolean get() = work?.isActive == true

    /** The pipelines still waiting to run; see [schedule]. */
    val scheduled: Set<ReviewPipeline> get() = queue.scheduled

    /**
     * Runs [pipeline] now in the background, unless the review cannot start one at the moment. Failures and incomplete runs
     * are reported to the host; cancelling the progress stops the run. Unlike [schedule], it runs even when the pipeline is
     * done, which regenerates its result.
     */
    fun start(pipeline: ReviewPipeline): Job? {
        if (host.isDisposed || busy || !host.canStart) return null
        if (pipeline == ReviewPipeline.ATOMS) return host.startAtoms()
        running = pipeline
        val title = host.progressTitle(pipeline)
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val self = coroutineContext.job
                try {
                    host.withProgress(title) {
                        val report = host.run(pipeline) ?: return@withProgress
                        withContext(ui) {
                            if (!host.isDisposed) host.showIncomplete(pipeline, report)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("$title failed", e)
                    if (!host.isDisposed) host.showFailure(title, e)
                } finally {
                    withContext(NonCancellable + ui) { ended(self) }
                }
            }
        work = job
        job.start()
        if (!host.isDisposed) host.started()
        return job
    }

    private fun ended(job: Job) {
        if (work !== job) return
        work = null
        running = null
        host.ended()
    }

    /**
     * Runs [pipelines] one after another in the background, or Atoms through its own run on the whole review, each once
     * other runs, the canvas, and the Atoms run are idle and the source is loaded. Pipelines with nothing left to generate are skipped
     * rather than regenerated.
     */
    fun schedule(pipelines: Collection<ReviewPipeline>) {
        if (host.isDisposed) return
        queue.schedule(pipelines)
        runScheduled()
    }

    /** Starts the next scheduled pipeline when the review is ready; deferred, so it never starts from within a state notification. */
    fun runScheduled() {
        if (checkPending || host.isDisposed || queue.scheduled.isEmpty()) return
        checkPending = true
        later {
            checkPending = false
            if (host.isDisposed) return@later
            queue.next(host.canStart && !host.atomsRunning, host::isDone)?.let {
                // Nothing to run on: go on with the next pipeline.
                if (start(it) == null) runScheduled()
            }
        }
    }

    /**
     * Stops the background run before a source refresh; the pipeline it interrupts runs again, continuing on the new source.
     */
    fun stopForRefresh() {
        running?.takeIf { busy }?.let { queue.schedule(listOf(it)) }
        running = null
        work?.cancel()
    }

    /** Drops every scheduled pipeline, including one [stopForRefresh] queued again; a run in progress goes on. */
    fun dropScheduled() {
        queue.clear()
    }
}
