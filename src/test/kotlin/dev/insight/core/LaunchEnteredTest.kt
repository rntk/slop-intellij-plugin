package dev.insight.core

import dev.insight.testing.QueueDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchEnteredTest {
    private val queue = QueueDispatcher()
    private val queued = CoroutineScope(SupervisorJob() + queue)
    private val immediate = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val events = mutableListOf<String>()
    private var known: Job? = null

    @After fun cancelScopes() {
        queued.cancel()
        immediate.cancel()
    }

    private fun CoroutineScope.start(work: suspend () -> Unit = {}): Job =
        launchEntered({
            events += "known"
            known = it
        }) {
            try {
                assertSame(coroutineContext[Job], known)
                ensureActive()
                events += "work"
                work()
            } finally {
                events += "cleanup"
            }
        }

    @Test fun `a job cancelled before it began only cleans up, once and on its dispatcher`() {
        val job = queued.start()
        job.cancel()
        assertEquals("Nothing runs inside cancel", listOf("known"), events)
        queue.runAll()
        assertEquals(listOf("known", "cleanup"), events)
        assertTrue(job.isCancelled && job.isCompleted)
    }

    @Test fun `a cancelled scope still cleans up`() {
        immediate.cancel()
        assertTrue(immediate.start().isCompleted)
        assertEquals(listOf("known", "cleanup"), events)
    }

    @Test fun `the job is known once, before the work, however the scope runs it`() {
        assertSame(queued.start(), known)
        queue.runAll()
        assertEquals(listOf("known", "work", "cleanup"), events)
        events.clear()
        assertSame(immediate.start(), known)
        assertEquals(listOf("known", "work", "cleanup"), events)
    }

    @Test fun `a job cancelled at work cleans up once`() {
        val job = immediate.start { awaitCancellation() }
        assertEquals(listOf("known", "work"), events)
        job.cancel()
        assertEquals(listOf("known", "work", "cleanup"), events)
    }
}
