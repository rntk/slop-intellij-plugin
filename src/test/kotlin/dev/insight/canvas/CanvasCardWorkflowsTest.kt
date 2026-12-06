package dev.insight.canvas

import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasCardWorkflowsTest {
    @Test
    fun `a summary cannot publish after its source is replaced`() =
        runBlockingWithTimeout {
            val model = CanvasSessionModel(CanvasSession.new("Root.kt"))
            var source = rootSource("val old = 1")
            val response = CompletableDeferred<String>()
            val requests = mutableListOf<CanvasCardSummaryRequest>()
            val workflows =
                CanvasCardWorkflows(
                    CANVAS_ROOT,
                    model,
                    this,
                    source = { source },
                    summarize = { request ->
                        requests += request
                        response.await()
                    },
                    findUsages = { error("No usage search expected") },
                    context = Dispatchers.Unconfined,
                )

            workflows.requestSummary("Kotlin") {}
            workflows.requestSummary("Kotlin") {}
            assertTrue(workflows.summarizing)
            assertEquals("val old = 1", requests.single().input.text)

            source = rootSource("val updated = 2")
            response.complete("The old declaration.")
            assertFalse(workflows.summarizing)
            assertNull(model.card(CANVAS_ROOT)?.summary)
        }

    @Test
    fun `reset cancels a usage search and allows another to publish`() =
        runBlockingWithTimeout {
            val model = CanvasSessionModel(CanvasSession.new("Root.kt"))
            val source = rootSource("val item = 1")
            val oldResponse = CompletableDeferred<CanvasUsageSearch>()
            val results = mutableListOf<CanvasUsageSearch>()
            var finishes = 0
            val workflows =
                CanvasCardWorkflows(
                    CANVAS_ROOT,
                    model,
                    this,
                    source = { source },
                    summarize = { error("No summary request expected") },
                    findUsages = { target ->
                        if (target == 1) oldResponse.await() else CanvasUsageSearch(target, "item", emptyList(), false)
                    },
                    context = Dispatchers.Unconfined,
                )

            workflows.searchUsages(1, { results += it.getOrThrow() }, { finishes++ })
            assertTrue(workflows.searchingUsages)
            workflows.reset()
            workflows.searchUsages(2, { results += it.getOrThrow() }, { finishes++ })
            oldResponse.complete(CanvasUsageSearch(1, "outdated", emptyList(), false))

            assertTrue(workflows.usagesLoaded)
            assertEquals(listOf(2), results.map { it.target })
            assertEquals(1, finishes)
        }

    private fun rootSource(text: String) = CanvasSource(text, emptyList(), 0, "Root.kt", null)
}
