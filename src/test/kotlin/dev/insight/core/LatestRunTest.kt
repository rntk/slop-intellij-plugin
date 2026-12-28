package dev.insight.core

import dev.insight.testing.QueueDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LatestRunTest {
    private val runs = LatestRun()
    private val immediate = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After fun cancelScope() = immediate.cancel()

    @Test fun `a new run cancels the old one and replaces its progress`() {
        val old = runs.begin(1 to 2)
        var oldJob: Job? = null
        old.launch(immediate) {
            oldJob = coroutineContext[Job]
            awaitCancellation()
        }
        assertTrue(runs.isRunning)

        val new = runs.begin(0 to 5)
        assertTrue(oldJob!!.isCancelled)
        assertFalse(old.isCurrent)
        assertTrue(new.isCurrent)
        assertFalse("not launched yet", runs.isRunning)

        old.progress = 2 to 2
        assertEquals(0 to 5, runs.progress)
        new.progress = 3 to 5
        assertEquals(3 to 5, runs.progress)
        assertNull("progress does not carry over", runs.begin().progress)
        assertNull(runs.progress)
    }

    @Test fun `an old run that finishes late leaves the new one alone`() {
        val release = CompletableDeferred<Unit>()
        var oldFinished: Boolean? = null
        val old = runs.begin(0 to 1)
        old.launch(immediate) {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { release.await() }
                oldFinished = old.finish()
            }
        }
        val new = runs.begin(0 to 2)
        new.launch(immediate) { awaitCancellation() }

        release.complete(Unit)
        assertEquals(false, oldFinished)
        assertTrue(new.isCurrent)
        assertTrue(runs.isRunning)
        assertEquals(0 to 2, runs.progress)
    }

    @Test fun `a stopped run is still current and finishes itself`() {
        val seen = mutableListOf<Any?>()
        val run = runs.begin(1 to 3)
        run.launch(immediate) {
            try {
                awaitCancellation()
            } finally {
                seen.addAll(listOf(run.isCurrent, runs.isRunning, runs.progress, run.finish(), run.finish()))
            }
        }
        assertTrue(runs.stop())
        assertEquals(listOf(true, false, 1 to 3, true, false), seen)
        assertNull(runs.progress)
        assertFalse("nothing is left to stop", runs.stop())
    }

    @Test fun `an abandoned run is not current even while it is being cancelled`() {
        var finished: Boolean? = null
        val run = runs.begin(1 to 3)
        run.launch(immediate) {
            try {
                awaitCancellation()
            } finally {
                finished = run.finish()
            }
        }
        // What an owner calls when it is disposed.
        runs.abandon()
        assertEquals(false, finished)
        assertFalse(runs.isRunning)
        assertNull(runs.progress)
        runs.abandon()
    }

    @Test fun `a run that completes inside launch leaves nothing behind`() {
        var runningInside = false
        val run = runs.begin(0 to 1)
        run.launch(immediate) {
            runningInside = runs.isRunning
            run.finish()
        }
        assertTrue("the job is known before the work runs", runningInside)
        assertFalse(runs.isRunning)
        assertFalse(run.isCurrent)
        assertNull(runs.progress)
    }

    /** Launches a run that should only clean up; adds what its [LatestRun.Run.finish] gave to [finished]. */
    private fun LatestRun.Run.launchCancelled(
        scope: CoroutineScope,
        finished: MutableList<Boolean>,
    ) = launch(scope) {
        try {
            ensureActive()
            error("must not work")
        } finally {
            finished += finish()
        }
    }

    @Test fun `a run stopped before its work began still finishes itself`() {
        val queue = QueueDispatcher()
        val finished = mutableListOf<Boolean>()
        val run = runs.begin(0 to 1)
        run.launchCancelled(CoroutineScope(Job() + queue), finished)
        assertTrue(runs.isRunning)
        assertTrue(runs.stop())
        assertTrue("it can still say it was stopped", run.isCurrent)
        assertEquals(emptyList<Boolean>(), finished)
        queue.runAll()
        assertEquals(listOf(true), finished)
        assertFalse(run.isCurrent)
        assertNull(runs.progress)
    }

    @Test fun `a run replaced before its work began leaves the new one alone`() {
        val queue = QueueDispatcher()
        val scope = CoroutineScope(SupervisorJob() + queue)
        val finished = mutableListOf<Boolean>()
        runs.begin(0 to 1).launchCancelled(scope, finished)
        val new = runs.begin(0 to 2)
        new.launch(scope) { awaitCancellation() }
        queue.runAll()
        assertEquals(listOf(false), finished)
        assertTrue(new.isCurrent)
        assertEquals(0 to 2, runs.progress)
        scope.cancel()
        queue.runAll()
    }

    @Test fun `a run launched into a cancelled scope finishes at once`() {
        immediate.cancel()
        val finished = mutableListOf<Boolean>()
        runs.begin(0 to 1).launchCancelled(immediate, finished)
        assertEquals(listOf(true), finished)
        assertFalse(runs.isRunning)
        assertNull(runs.progress)
    }

    @Test fun `a run whose block does not finish it is finished once it completes`() {
        val run = runs.begin(0 to 1)
        run.launch(immediate) {}
        assertFalse(run.isCurrent)
        assertNull(runs.progress)
    }

    @Test fun `a run replaced before its launch never starts`() {
        val old = runs.begin()
        val new = runs.begin(0 to 1)
        old.launch(immediate) { error("must not run") }
        assertTrue(new.isCurrent)
        assertFalse(runs.isRunning)
    }
}
