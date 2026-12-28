package dev.insight.review.ui

import dev.insight.review.ReviewPipeline
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

class ReviewPipelineRunnerTest {
    /** Runs wait for [finish], and deferred checks for [flush]. */
    private class FakeHost(
        val scope: CoroutineScope,
    ) : ReviewPipelineHost {
        val events = mutableListOf<String>()
        val done = mutableSetOf<ReviewPipeline>()
        private val deferred = ArrayDeque<() -> Unit>()
        private var result = CompletableDeferred<String?>()
        var ready = true
        var atoms: Job? = null
        val runner = ReviewPipelineRunner(scope, this, later = { deferred += it }, ui = EmptyCoroutineContext)

        override var isDisposed = false
        override val canStart get() = ready && !runner.busy
        override val atomsRunning get() = atoms?.isActive == true

        override fun isDone(pipeline: ReviewPipeline) = pipeline in done

        override fun progressTitle(pipeline: ReviewPipeline) = pipeline.progressTitle("code")

        override suspend fun withProgress(
            title: String,
            work: suspend () -> Unit,
        ) {
            events += title
            work()
        }

        override suspend fun run(pipeline: ReviewPipeline): String? {
            events += "run $pipeline"
            result = CompletableDeferred()
            return result.await()
        }

        override fun startAtoms(): Job? {
            events += "atoms"
            return Job(scope.coroutineContext[Job]).also { atoms = it }
        }

        override fun started() {
            events += "started"
        }

        override fun ended() {
            events += "ended busy=${runner.busy}"
            // As the workspace does on every change.
            runner.runScheduled()
        }

        override fun showIncomplete(
            pipeline: ReviewPipeline,
            report: String,
        ) {
            events += "incomplete $pipeline $report"
        }

        override fun showFailure(
            title: String,
            failure: Exception,
        ) {
            events += "failed ${failure.message}"
        }

        suspend fun settle() = repeat(5) { yield() }

        suspend fun flush() {
            while (deferred.isNotEmpty()) deferred.removeFirst()()
            settle()
        }

        suspend fun finish(report: String? = null) {
            result.complete(report)
            settle()
        }

        suspend fun fail(e: Exception) {
            result.completeExceptionally(e)
            settle()
        }

        fun runs() = events.filter { it.startsWith("run ") || it == "atoms" }
    }

    private fun test(block: suspend FakeHost.() -> Unit) =
        runBlockingWithTimeout {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                FakeHost(scope).block()
            } finally {
                scope.cancel()
            }
        }

    @Test fun `one run at a time, reporting what it left undone before it ends`() =
        test {
            assertNotNull(runner.start(ReviewPipeline.TOPICS))
            assertTrue(runner.busy)
            settle()
            assertNull(runner.start(ReviewPipeline.SUMMARIES))
            finish("2 files left")
            assertFalse(runner.busy)
            assertEquals(
                listOf("started", "Generating code topics", "run TOPICS", "incomplete TOPICS 2 files left", "ended busy=false"),
                events,
            )
        }

    @Test fun `a review that is not ready starts nothing`() =
        test {
            ready = false
            assertNull(runner.start(ReviewPipeline.SUMMARIES))
            assertNull(runner.start(ReviewPipeline.ATOMS))
            settle()
            assertTrue(events.isEmpty())
        }

    @Test fun `scheduled pipelines run in order, skipping finished ones and going on after a failure`() =
        test {
            done += ReviewPipeline.TOPICS
            runner.schedule(listOf(ReviewPipeline.TOPIC_SUMMARIES, ReviewPipeline.TOPICS, ReviewPipeline.SUMMARIES))
            assertTrue("The start is deferred", events.isEmpty())
            flush()
            assertEquals(listOf("run SUMMARIES"), runs())
            fail(IllegalStateException("no model"))
            assertTrue("failed no model" in events)
            flush()
            finish()
            flush()
            assertEquals(listOf("run SUMMARIES", "run TOPIC_SUMMARIES"), runs())
            assertTrue(runner.scheduled.isEmpty())
        }

    @Test fun `a scheduled pipeline waits until the review is ready and the Atoms run ended`() =
        test {
            ready = false
            runner.schedule(listOf(ReviewPipeline.ATOMS, ReviewPipeline.WALKTHROUGH))
            flush()
            assertTrue(events.isEmpty())
            ready = true
            runner.runScheduled()
            flush()
            assertEquals(listOf("atoms"), runs())
            runner.runScheduled()
            flush()
            assertEquals(setOf(ReviewPipeline.WALKTHROUGH), runner.scheduled)
            atoms?.cancel()
            runner.runScheduled()
            flush()
            assertEquals(listOf("atoms", "run WALKTHROUGH"), runs())
        }

    @Test fun `a refresh stops the run and queues it again until it is dropped`() =
        test {
            runner.start(ReviewPipeline.SUMMARIES)
            settle()
            ready = false
            runner.stopForRefresh()
            assertFalse(runner.busy)
            assertEquals(setOf(ReviewPipeline.SUMMARIES), runner.scheduled)
            settle()
            assertEquals("ended busy=false", events.last())
            flush()
            assertEquals(setOf(ReviewPipeline.SUMMARIES), runner.scheduled)
            ready = true
            runner.runScheduled()
            flush()
            assertEquals(listOf("run SUMMARIES", "run SUMMARIES"), runs())

            runner.stopForRefresh()
            runner.dropScheduled()
            settle()
            flush()
            assertEquals(2, runs().size)
        }

    @Test fun `a run stopped before it began still ends, once`() =
        test {
            runner.start(ReviewPipeline.SUMMARIES)
            runner.stopForRefresh()
            assertEquals(listOf("started"), events)
            settle()
            assertEquals(listOf("started", "ended busy=false"), events)
            assertEquals(setOf(ReviewPipeline.SUMMARIES), runner.scheduled)
        }

    @Test fun `a run cancelled from its progress ends silently and is not queued again`() =
        test {
            runner.start(ReviewPipeline.SUMMARIES)
            settle()
            fail(CancellationException("progress"))
            assertEquals("ended busy=false", events.last())
            assertTrue(events.none { it.startsWith("failed") || it.startsWith("incomplete") })
            assertTrue(runner.scheduled.isEmpty())
        }

    @Test fun `a disposed review is told only that its run ended`() =
        test {
            runner.schedule(listOf(ReviewPipeline.SUMMARIES))
            flush()
            runner.schedule(listOf(ReviewPipeline.TOPICS))
            events.clear()
            isDisposed = true
            fail(IllegalStateException("late"))
            flush()
            assertEquals(listOf("ended busy=false"), events)
        }
}
