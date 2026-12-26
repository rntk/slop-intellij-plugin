package dev.insight.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.coroutines.CoroutineContext

class KeyedJobTest {
    /** Holds dispatched work until [runAll], like an event queue. */
    private class QueueDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queue += block
        }

        fun runAll() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private val ui = QueueDispatcher()
    private val failures = mutableListOf<Throwable>()
    private val scope = CoroutineScope(SupervisorJob() + ui + CoroutineExceptionHandler { _, e -> failures += e })
    private val started = mutableListOf<Pair<String, CompletableDeferred<Int>>>()
    private val delivered = mutableListOf<Pair<String, Int>>()
    private var onDelivered: (String) -> Unit = {}

    private fun analysis(retryUndelivered: Boolean = true) =
        KeyedJob<String, Int>(
            scope,
            sameKey = { a, b -> a == b },
            compute = { key ->
                val result = CompletableDeferred<Int>()
                started += key to result
                // Ignores cancellation, so a replaced computation still comes back with its late result.
                withContext(NonCancellable) { result.await() }
            },
            deliver = { key, result ->
                delivered += key to result
                onDelivered(key)
            },
            retryUndelivered = retryUndelivered,
            worker = Dispatchers.Unconfined,
        )

    private fun KeyedJob<String, Int>.ask(key: String) {
        request(key)
        ui.runAll()
    }

    private fun finish(
        index: Int,
        result: Int,
    ) {
        started[index].second.complete(result)
        ui.runAll()
    }

    private fun fail(index: Int) {
        started[index].second.completeExceptionally(IllegalStateException("broken"))
        ui.runAll()
    }

    private fun startedKeys() = started.map { it.first }

    @After fun cancelScope() = scope.cancel()

    @Test fun `the same key joins the running job`() {
        val analysis = analysis()
        analysis.ask("a")
        analysis.ask("a")
        assertEquals(listOf("a"), startedKeys())
        finish(0, 1)
        assertEquals(listOf("a" to 1), delivered)
    }

    @Test fun `another key replaces the job, whose late result is dropped`() {
        val analysis = analysis()
        analysis.ask("a")
        analysis.ask("b")
        assertEquals(listOf("a", "b"), startedKeys())
        finish(0, 1)
        assertEquals(emptyList<Any>(), delivered)
        // The late result left the new key pending.
        analysis.ask("b")
        assertEquals(listOf("a", "b"), startedKeys())
        finish(1, 2)
        assertEquals(listOf("b" to 2), delivered)
    }

    @Test fun `a cancelled key delivers nothing and can be asked for again`() {
        val analysis = analysis()
        analysis.ask("a")
        analysis.cancel()
        finish(0, 1)
        assertEquals(emptyList<Any>(), delivered)
        analysis.ask("a")
        finish(1, 2)
        assertEquals(listOf("a" to 2), delivered)
    }

    @Test fun `a job cancelled before it started computes nothing`() {
        val analysis = analysis()
        analysis.request("a")
        analysis.cancel()
        ui.runAll()
        assertEquals(emptyList<String>(), startedKeys())
    }

    @Test fun `delivering may cancel, or ask for the next key`() {
        val analysis = analysis()
        onDelivered = { key ->
            analysis.cancel()
            if (key == "a") analysis.request("b")
        }
        analysis.ask("a")
        finish(0, 1)
        assertEquals(listOf("a", "b"), startedKeys())
        finish(1, 2)
        assertEquals(listOf("a" to 1, "b" to 2), delivered)
    }

    @Test fun `a delivered key is computed again when asked for`() {
        val analysis = analysis(retryUndelivered = false)
        analysis.ask("a")
        finish(0, 1)
        analysis.ask("a")
        assertEquals(listOf("a", "a"), startedKeys())
    }

    @Test fun `a failed key is computed again when asked for`() {
        val analysis = analysis()
        analysis.ask("a")
        fail(0)
        assertEquals(1, failures.size)
        analysis.ask("a")
        finish(1, 2)
        assertEquals(listOf("a" to 2), delivered)
    }

    @Test fun `without retries a failed key waits for another one`() {
        val analysis = analysis(retryUndelivered = false)
        analysis.ask("a")
        fail(0)
        analysis.ask("a")
        assertEquals(listOf("a"), startedKeys())
        analysis.ask("b")
        assertEquals(listOf("a", "b"), startedKeys())
    }
}
