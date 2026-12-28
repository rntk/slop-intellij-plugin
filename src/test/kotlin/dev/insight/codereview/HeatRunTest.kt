package dev.insight.codereview

import dev.insight.decisions.DecisionFn
import dev.insight.model.CodeFile
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.Prompts
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.ContinuationInterceptor

class HeatRunTest {
    private val fileA = CodeFile("A.txt", "/root/A.txt", "alpha\nbeta\ngamma\ndelta")
    private val fileB = CodeFile("B.txt", "/root/B.txt", "retry once\nretry twice\nretry again")

    private fun CoroutineScope.heatRun(
        labels: HeatLabels = HEATMAP_LABELS,
        extractUnits: suspend (HeatScopeRequest) -> List<DeepTopicSource> = { request ->
            request.files.flatMap { deepTopicExtraction(it, null, null, null).units }
        },
        decisions: suspend () -> DecisionFn?,
    ) = HeatRun(labels, { this }, coroutineContext[ContinuationInterceptor]!!, decisions, extractUnits)

    private suspend fun HeatRun.load(vararg files: CodeFile): Boolean {
        val request = begin(files.toList(), "Scope", null, null, null)!!
        val loaded = CompletableDeferred<Boolean>()
        extract(request, onExtracted = { loaded.complete(true) }, onFailed = { loaded.complete(false) })
        return loaded.await()
    }

    private suspend fun HeatRun.score(ask: HeatAsk) {
        start(ask, onScores = {}, onChanged = {})
        while (isRunning) yield()
    }

    @Test fun `scores order the files, answer hits and export, and are cached per query`() =
        runBlockingWithTimeout {
            var requested = 0
            val run = heatRun { retryDecisions { requested += it } }
            assertTrue(run.load(fileA, fileB))
            assertNull(run.nextHit(1, 50))
            assertEquals(HEATMAP_LABELS.nothingAsked, run.notice)
            assertNull(run.export(50))

            run.score(heatmapAsk("Where are  retries?", Prompts.BUNDLED)!!)
            assertEquals(listOf("B.txt", "A.txt"), run.orderedFiles(byScore = true).map { it.filePath })
            assertEquals(listOf("A.txt", "B.txt"), run.orderedFiles(byScore = false).map { it.filePath })
            val hit = run.nextHit(1, 50)!!
            assertEquals("B.txt", hit.filePath)
            run.currentHit = hit.key
            assertEquals("Scope · 1 of 2 blocks ≥ 50% · hit 1", run.status(50))
            assertEquals("Where are retries?", run.export(50)!!.second.query)

            run.score(heatmapAsk("Where are retries?", Prompts.BUNDLED)!!)
            assertEquals(2, requested)
            assertEquals(hit.key, run.currentHit)
            assertTrue(run.reset())
            assertTrue(run.scores().isEmpty())
            assertNull(run.currentHit)
        }

    @Test fun `an edited prompt scores the same query anew`() =
        runBlockingWithTimeout {
            var requested = 0
            val run = heatRun { retryDecisions { requested += it } }
            run.load(fileA, fileB)
            val edited = Prompts(PromptCustomization.EMPTY.withText(CodeHeatmapPrompts.QUESTION, "Does it match `query`?"))
            assertEquals("retries", heatmapAsk("retries", Prompts.BUNDLED)!!.key)
            run.score(heatmapAsk("retries", Prompts.BUNDLED)!!)
            run.score(heatmapAsk("retries", edited)!!)
            assertEquals(4, requested)
            assertEquals("retries", run.export(50)!!.second.query)
            run.score(heatmapAsk("retries", Prompts.BUNDLED)!!)
            assertEquals("The first answers are still cached", 4, requested)
        }

    @Test fun `failed requests are reported per block and asked again`() =
        runBlockingWithTimeout {
            var fail = true
            val run = heatRun { if (fail) ({ error("timeout") }) else retryDecisions() }
            run.load(fileA, fileB)
            run.score(heatmapAsk("retries", Prompts.BUNDLED)!!)
            assertEquals(2, run.failures.size)
            assertTrue(run.status(50), "2 failed" in run.status(50) && "ask again to retry" in run.status(50))

            fail = false
            run.score(heatmapAsk("retries", Prompts.BUNDLED)!!)
            assertTrue(run.failures.isEmpty())
            assertEquals(2, run.scores().size)
        }

    @Test fun `stopping and changing the scope cancel requests in flight`() =
        runBlockingWithTimeout {
            var started = CompletableDeferred<Unit>()
            var stopped = CompletableDeferred<Unit>()
            val run =
                heatRun {
                    {
                        started.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            stopped.complete(Unit)
                        }
                    }
                }
            run.load(fileA)
            run.start(heatmapAsk("retries", Prompts.BUNDLED)!!, onScores = {}, onChanged = {})
            started.await()
            assertTrue(run.stopScoring())
            stopped.await()
            assertFalse(run.isRunning)
            assertEquals("Stopped. Ask again to score the rest.", run.notice)
            assertFalse(run.stopScoring())

            started = CompletableDeferred()
            stopped = CompletableDeferred()
            run.start(heatmapAsk("retries", Prompts.BUNDLED)!!, onScores = {}, onChanged = {})
            started.await()
            assertNotNull(run.begin(listOf(fileB), "Scope", null, null, null))
            stopped.await()
            assertEquals("Stopped because the files changed. Ask again to score the rest.", run.notice)
        }

    @Test fun `scoring cancelled before it began says so and refreshes once`() =
        runBlockingWithTimeout {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val run = scope.heatRun { error("must not be asked") }
            run.load(fileA)
            var changes = 0
            run.start(heatmapAsk("retries", Prompts.BUNDLED)!!, onScores = {}, onChanged = { changes++ })
            assertEquals(1, changes)
            scope.cancel()
            repeat(5) { yield() }
            assertEquals(2, changes)
            assertEquals("Stopped. Ask again to score the rest.", run.notice)
        }

    @Test fun `a failed extraction is shown and can be tried again`() =
        runBlockingWithTimeout {
            var fail = true
            val run =
                heatRun(extractUnits = { request ->
                    if (fail) error("no PSI")
                    request.files.flatMap { deepTopicExtraction(it, null, null, null).units }
                }) { null }
            assertFalse(run.load(fileA))
            assertEquals("Could not extract symbols: no PSI", run.placeholder)
            fail = false
            assertTrue(run.load(fileA))
            assertNull(run.placeholder)
        }

    @Test fun `a superseded extraction that finishes late leaves the newer blocks and calls nothing back`() =
        runBlockingWithTimeout {
            for (failLate in listOf(false, true)) {
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                var finishedLate = false
                val run =
                    heatRun(extractUnits = { request ->
                        if (request.files.single().filePath == "A.txt") {
                            // Ignores that it was cancelled, as blocking extraction would.
                            withContext(NonCancellable) {
                                started.complete(Unit)
                                release.await()
                                finishedLate = true
                                if (failLate) error("late")
                            }
                        }
                        request.files.flatMap { deepTopicExtraction(it, null, null, null).units }
                    }) { null }
                val calls = mutableListOf<String>()
                val old = run.begin(listOf(fileA), "Scope", null, null, null)!!
                run.extract(old, onExtracted = { calls += "extracted" }, onFailed = { calls += "failed" })
                started.await()
                assertTrue(run.load(fileB))
                release.complete(Unit)
                coroutineContext.job.children
                    .toList()
                    .joinAll()

                assertTrue(finishedLate)
                assertEquals(listOf("B.txt"), run.files.map { it.filePath })
                assertNull(run.placeholder)
                assertEquals(emptyList<String>(), calls)
            }
        }

    @Test fun `a match skips the reference itself and gives it to the chat`() =
        runBlockingWithTimeout {
            var requested = 0
            val run = heatRun(CODE_MATCH_LABELS) { retryDecisions { requested += it } }
            run.load(fileA, fileB)
            val reference = CodeMatchReference.fromBlock(run.blocks.first { it.filePath == "A.txt" })
            run.score(codeMatchAsk(reference, "", Prompts.BUNDLED))
            assertEquals(1, requested)
            val block = run.blocks.first { it.filePath == "B.txt" }
            val target = run.chatTarget(block, 50)!!
            assertEquals(reference, target.reference)
            assertEquals(CodeMatchPrompts.DEFAULT_QUERY.default, target.query)
            assertEquals(0.9, target.score!!, 0.0)
        }
}
