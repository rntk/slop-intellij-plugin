package dev.insight.review.ui

import dev.insight.codereview.CodePagePrompts
import dev.insight.llm.Completion
import dev.insight.model.CodeFile
import dev.insight.prompts.Prompts
import dev.insight.review.ChartPathSearch
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartSearchRunnerTest {
    private val files = listOf(CodeFile("src/a.kt", "/repo/src/a.kt", "x\n"))
    private val view = ChartsViewState()
    private val presentation = ChartsPresentation(view, diff = false, searchable = true)
    private val reply = CompletableDeferred<Completion>()
    private var revision: Int? = 1
    private var open = true
    private val refreshed = mutableListOf<ChartType>()

    private fun test(
        search: () -> () -> ChartPathSearch = {
            { ChartPathSearch({ reply.await() }, emptyList(), CodePagePrompts.CHART_SEARCH, Prompts.BUNDLED) }
        },
        block: suspend (ChartSearchRunner, CoroutineScope) -> Unit,
    ) = runBlockingWithTimeout {
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        try {
            block(ChartSearchRunner(presentation, ChartSearchActions(scope, search), { revision }, { open }) { refreshed += it }, scope)
        } finally {
            scope.cancel()
        }
    }

    private suspend fun finish() {
        while (view.searchRunning) delay(5)
    }

    @Test fun `a finished search records its files and refreshes the chart`() =
        test { runner, _ ->
            runner.run("handlers", files, 1, ChartType.TREE)
            assertTrue(view.searchRunning)
            assertEquals("Searching…", view.searchStatus)
            reply.complete(Completion("""{"paths": ["src/a.kt"]}"""))
            finish()

            assertEquals(setOf("src/a.kt"), view.searchResult?.files)
            assertEquals(listOf(ChartType.TREE), refreshed)
        }

    @Test fun `a search of a review that changed meanwhile is rejected`() =
        test { runner, _ ->
            runner.run("handlers", files, 1, ChartType.LINES)
            revision = 2
            open = false
            reply.complete(Completion("""{"paths": ["src/a.kt"]}"""))
            finish()

            assertNull(view.searchResult)
            assertEquals("The review changed during the search. Send again to search the current files.", view.searchStatus)
            assertTrue(refreshed.isEmpty())
        }

    @Test fun `a failed search says why`() =
        test { runner, _ ->
            runner.run("handlers", files, 1, ChartType.LINES)
            reply.completeExceptionally(IllegalStateException("No key"))
            finish()

            assertEquals("The search failed: No key", view.searchStatus)
            assertEquals(listOf(ChartType.LINES), refreshed)
        }

    @Test fun `a search that cannot start shows its status at once`() =
        test(search = { error("No model") }) { runner, _ ->
            open = false
            runner.run("handlers", files, 1, ChartType.CIRCLES)

            assertFalse(view.searchRunning)
            assertEquals("The search could not start. See the IDE log.", view.searchStatus)
            assertEquals(listOf(ChartType.CIRCLES), refreshed)
        }

    @Test fun `a search cancelled before it began stops running without a refresh`() =
        test { runner, scope ->
            runner.run("handlers", files, 1, ChartType.LINES)
            scope.cancel()
            repeat(5) { yield() }

            assertFalse(view.searchRunning)
            assertTrue(refreshed.isEmpty())
        }

    @Test fun `a cancelled search stops running without a refresh`() =
        test { runner, scope ->
            runner.run("handlers", files, 1, ChartType.LINES)
            delay(20)
            scope.cancel()
            finish()

            assertTrue(refreshed.isEmpty())
            runner.run("again", files, 1, ChartType.LINES)
            assertFalse(view.searchRunning)
        }
}
