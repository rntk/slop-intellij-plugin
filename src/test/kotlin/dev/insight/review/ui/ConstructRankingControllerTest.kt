package dev.insight.review.ui

import dev.insight.codereview.codeFile
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.Prompts
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.ConstructRankingPrompts
import dev.insight.review.constructs.ConstructReport
import dev.insight.review.constructs.FileConstructs
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ConstructRankingControllerTest {
    private val file = codeFile("src/A.kt", "fun a() {\n    check(true)\n    return\n}")
    private val first = ConstructRange(2, 2, ConstructKind.ASSERTION, "check", "")
    private val second = ConstructRange(3, 3, ConstructKind.RETURN, "return", "")
    private val constructs = FileConstructs(file.path, file.absolutePath, listOf(first, second))
    private val scanned = ConstructRankingInput(ConstructReport(listOf(constructs), 1, 0), listOf(file))
    private val firstKey = file.path to first
    private val secondKey = file.path to second

    private var input: ConstructRankingInput? = scanned
    private var prompts = Prompts.BUNDLED
    private var changes = 0

    /** Sites asked about, one entry per request. */
    private val requests = mutableListOf<Int>()

    private val yes = answering { 0.9 }

    private fun answering(score: suspend (question: String) -> Double): DecisionFn =
        { request ->
            requests += request.questions.size
            val question =
                request.questions.values
                    .first()
                    .instructions.asJsonObject["question"]
                    .asString
            val answer = DecisionAnswer.Noul(score(question))
            DecisionResponse("test", request.questions.keys.associateWith { answer }, DecisionUsage(1, 1))
        }

    /** Runs [test] with everything, including the controller's work, on the test thread. */
    private fun withController(
        decide: DecisionFn?,
        test: suspend (ConstructRankingController) -> Unit,
    ) = runBlockingWithTimeout {
        val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
        val controller =
            ConstructRankingController(null, { scope }, { decide }, { prompts }, { input }, changed = { changes++ }, statusChanged = {})
        try {
            test(controller)
        } finally {
            controller.dispose()
            scope.cancel()
        }
    }

    private suspend fun waitUntil(condition: () -> Boolean) {
        while (!condition()) yield()
    }

    private fun ConstructRankingController.status() = status(null, 70)

    @Test fun `ranking scores every occurrence once and ranking again reuses the scores`() =
        withController(yes) { controller ->
            controller.rank("  Is it   guarded? ")
            assertTrue(controller.isRunning)
            waitUntil { !controller.isRunning }
            assertEquals("Is it guarded?", controller.question)
            assertEquals(mapOf(firstKey to 0.9, secondKey to 0.9), controller.scores(scanned))
            assertNull(controller.progress)

            controller.rank("Is it guarded?")
            waitUntil { !controller.isRunning }
            assertEquals(listOf(2), requests)
        }

    @Test fun `edited prompts score again, and the default ones find their scores`() =
        withController(yes) { controller ->
            controller.rank("Is it guarded?")
            waitUntil { !controller.isRunning }
            prompts = Prompts(PromptCustomization.EMPTY.withText(ConstructRankingPrompts.STATE, "Construct sites."))
            // What is shown stays until something is asked again.
            assertEquals(2, controller.scores(scanned).size)
            controller.rankOccurrence("Is it guarded?", constructs, first, file.text)
            assertEquals(emptyMap<Any, Any>(), controller.scores(scanned))
            waitUntil { !controller.isScoring(firstKey) }
            assertEquals(setOf(firstKey), controller.scores(scanned).keys)
            controller.rank("Is it guarded?")
            waitUntil { !controller.isRunning }
            assertEquals(listOf(2, 1, 1), requests)

            prompts = Prompts.BUNDLED
            controller.rank("Is it guarded?")
            waitUntil { !controller.isRunning }
            assertEquals(2, controller.scores(scanned).size)
            assertEquals(listOf(2, 1, 1), requests)
        }

    @Test fun `a blank question keeps the current one and a missing scan is reported`() =
        withController(yes) { controller ->
            controller.rank("   ")
            assertNull(controller.question)
            assertEquals(0, changes)
            assertEquals("Type a question first.", controller.status())

            input = null
            controller.rank("Is it guarded?")
            assertFalse(controller.isRunning)
            assertEquals("Is it guarded?", controller.question)
            assertEquals("Wait for the scan to finish, then rank.", controller.status())
        }

    @Test fun `a new question replaces the running one without a stopped notice`() =
        withController(answering { if (it == "Old?") awaitCancellation() else 0.2 }) { controller ->
            controller.rank("Old?")
            waitUntil { requests.size == 1 }
            controller.rank("New?")
            waitUntil { !controller.isRunning }
            assertEquals("New?", controller.question)
            assertEquals(setOf(0.2), controller.scores(scanned).values.toSet())
            assertFalse(controller.status(), "Stopped" in controller.status())
        }

    @Test fun `stopping says so and refreshes while clearing drops the question silently`() =
        withController(answering { awaitCancellation() }) { controller ->
            assertFalse(controller.stop())
            controller.rank("Old?")
            waitUntil { requests.size == 1 }
            val before = changes
            assertTrue(controller.stop())
            assertFalse(controller.isRunning)
            waitUntil { controller.progress == null }
            assertEquals(before + 1, changes)
            assertTrue(controller.status(), "Stopped." in controller.status())

            controller.rank("Old?")
            waitUntil { requests.size == 2 }
            controller.clear()
            repeat(5) { yield() }
            assertNull(controller.question)
            assertFalse(controller.status(), "Stopped" in controller.status())
            assertEquals(emptyMap<Any, Any>(), controller.scores(scanned))
        }

    @Test fun `stopping a batch before it began says so and refreshes once`() =
        withController(yes) { controller ->
            controller.rank("Old?")
            val before = changes
            assertTrue(controller.stop())
            repeat(5) { yield() }
            assertNull(controller.progress)
            assertEquals(before + 1, changes)
            assertTrue(controller.status(), "Stopped." in controller.status())
            assertTrue(requests.isEmpty())
        }

    @Test fun `an occurrence whose request was cancelled before it began is no longer being scored`() =
        runBlockingWithTimeout {
            val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
            val controller =
                ConstructRankingController(null, { scope }, { yes }, { prompts }, { input }, changed = { changes++ }, statusChanged = {})
            controller.rankOccurrence("Is it guarded?", constructs, first, file.text)
            assertTrue(controller.isScoring(firstKey))
            val before = changes
            scope.cancel()
            repeat(5) { yield() }
            assertFalse(controller.isScoring(firstKey))
            assertEquals("A cancelled request does not refresh", before, changes)
            assertTrue(requests.isEmpty())
            controller.dispose()
        }

    @Test fun `failed cases are counted and a missing Decisions API is reported`() {
        withController({ throw IOException("offline") }) { controller ->
            controller.rank("Is it guarded?")
            waitUntil { !controller.isRunning }
            assertEquals(emptyMap<Any, Any>(), controller.scores(scanned))
            assertTrue(controller.status(), "2 failed (offline)" in controller.status())
        }
        withController(null) { controller ->
            controller.rank("Is it guarded?")
            waitUntil { !controller.isRunning }
            assertTrue(controller.status(), "not configured" in controller.status())
        }
    }

    @Test fun `one occurrence is scored without the others and keeps its failure until it is scored again`() {
        var failing = true
        withController(answering { if (failing) throw IOException("offline") else 0.8 }) { controller ->
            controller.rankOccurrence("Is it guarded?", constructs, second, file.text)
            assertTrue(controller.isScoring(secondKey))
            assertFalse(controller.isScoring(firstKey))
            waitUntil { !controller.isScoring(secondKey) }
            assertEquals("offline", controller.scoringFailure(secondKey))

            failing = false
            controller.rankOccurrence("Is it guarded?", constructs, second, file.text)
            assertNull(controller.scoringFailure(secondKey))
            waitUntil { !controller.isScoring(secondKey) }
            assertEquals(mapOf(secondKey to 0.8), controller.scores(scanned))
            assertEquals(listOf(1, 1), requests)
        }
    }

    @Test fun `a new question drops the occurrences being scored for the old one`() =
        withController(answering { if (it == "Old?") awaitCancellation() else 0.7 }) { controller ->
            controller.rankOccurrence("Old?", constructs, first, file.text)
            waitUntil { requests.size == 1 }
            controller.rankOccurrence("New?", constructs, second, file.text)
            assertFalse(controller.isScoring(firstKey))
            waitUntil { !controller.isScoring(secondKey) }
            assertEquals(mapOf(secondKey to 0.7), controller.scores(scanned))
        }
}
