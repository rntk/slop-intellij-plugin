package dev.insight.review.ui

import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatProfile
import dev.insight.codereview.codeFile
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.Prompts
import dev.insight.review.constructs.ConstructAnswerPrompts
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.FileConstructs
import dev.insight.review.constructs.buildBatchChatCase
import dev.insight.review.constructs.constructBatchChatPrompt
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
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
import kotlin.coroutines.EmptyCoroutineContext

class ConstructAnswersRunnerTest {
    private val file = codeFile("src/A.kt", "fun a() {\n    check(true)\n    return\n}")
    private val ranges =
        listOf(ConstructRange(2, 2, ConstructKind.ASSERTION, "check", ""), ConstructRange(3, 3, ConstructKind.RETURN, "return", ""))
    private val cases = ranges.map { buildBatchChatCase(FileConstructs(file.path, file.absolutePath, ranges), it, file, isDiff = false) }
    private val first = cases[0]
    private val second = cases[1]

    private val events = mutableListOf<String>()
    private val listener =
        object : ConstructAnswersListener {
            override fun caseStarted(caseId: String) {
                events += "started"
            }

            override fun toolCalled(
                caseId: String,
                note: String,
            ) {
                events += note
            }

            override fun caseFinished(caseId: String) {
                events += "finished"
            }

            override fun runEnded() {
                events += "ended"
            }
        }

    private var prompts = Prompts.BUNDLED

    /** Questions sent to the LLM, one entry per request. */
    private val asked = mutableListOf<String>()

    private fun answering(answer: suspend (question: String) -> String): CompletionFn =
        { request ->
            val question = request.messages.last().content
            asked += question
            Completion(answer(question), model = "Test")
        }

    /** Runs [test] with everything, including the runner's work, on the test thread. */
    private fun withRunner(
        complete: CompletionFn?,
        test: suspend (ConstructAnswersRunner) -> Unit,
    ) = runBlockingWithTimeout {
        val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
        val runner =
            ConstructAnswersRunner(
                null,
                { scope },
                { complete },
                { prompts },
                { emptyList() },
                { ChatBudget.of(ChatProfile.FOCUSED) },
                { null },
                listener,
                EmptyCoroutineContext,
            )
        try {
            test(runner)
        } finally {
            runner.dispose()
            scope.cancel()
        }
    }

    private suspend fun waitUntil(condition: () -> Boolean) {
        while (!condition()) yield()
    }

    @Test fun `edited prompts ask again, and the default ones find their answers`() =
        withRunner(answering { "Answer to $it" }) { runner ->
            runner.ask("Safe?", cases)
            waitUntil { !runner.isRunning }
            prompts = Prompts(PromptCustomization.EMPTY.withText(ConstructAnswerPrompts.QUESTION, "Briefly: {{question}}"))
            assertEquals(2, runner.answers.size)
            runner.askOne("Safe?", first)
            waitUntil { !runner.isRunning }
            assertEquals(mapOf(first.id to "Answer to Briefly: Safe?"), runner.answers.mapValues { it.value.markdown })
            assertEquals(listOf("Safe?"), runner.questions)

            prompts = Prompts.BUNDLED
            runner.ask("Safe?", cases)
            assertFalse(runner.isRunning)
            assertEquals(setOf("Answer to Safe?"), runner.answers.values.mapTo(HashSet()) { it.markdown })
            assertEquals(listOf("Safe?", "Safe?", "Briefly: Safe?"), asked)
        }

    @Test fun `asking about a running case again replaces its request when prompts change`() =
        withRunner(answering { if (it == "Safe?") awaitCancellation() else "Answer to $it" }) { runner ->
            runner.ask("Safe?", listOf(first))
            assertFalse(runner.askOne("Safe?", first))
            waitUntil { asked.isNotEmpty() }
            assertFalse(runner.askOne("Safe?", first))

            prompts = Prompts(PromptCustomization.EMPTY.withText(ConstructAnswerPrompts.QUESTION, "Briefly: {{question}}"))
            assertTrue(runner.askOne("Safe?", first))
            waitUntil { !runner.isRunning }
            assertEquals(listOf("Safe?", "Briefly: Safe?"), asked)
            assertEquals("Answer to Briefly: Safe?", runner.answers[first.id]?.markdown)
        }

    @Test fun `injected budget and fallback model are used for each run`() =
        runBlockingWithTimeout {
            val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
            var budget = ChatBudget.of(ChatProfile.FOCUSED).copy(pinnedChars = 3)
            var label = "Injected model"
            val prompts = mutableListOf<String>()
            val complete: CompletionFn = { request ->
                prompts += request.messages.first().content
                Completion("Fine")
            }
            val runner =
                ConstructAnswersRunner(
                    null,
                    { scope },
                    { complete },
                    { Prompts.BUNDLED },
                    { emptyList() },
                    { budget },
                    { label },
                    listener,
                    EmptyCoroutineContext,
                )
            try {
                runner.ask("First?", listOf(first))
                waitUntil { !runner.isRunning }
                assertEquals(constructBatchChatPrompt(first, Prompts.BUNDLED, 3), prompts.single())
                assertEquals("Injected model", runner.answers[first.id]?.model)

                budget = budget.copy(pinnedChars = 8)
                label = "Another model"
                runner.ask("Second?", listOf(first))
                waitUntil { !runner.isRunning }
                assertEquals(constructBatchChatPrompt(first, Prompts.BUNDLED, 8), prompts.last())
                assertEquals("Another model", runner.answers[first.id]?.model)
            } finally {
                runner.dispose()
                scope.cancel()
            }
        }

    @Test fun `every case is asked once and only cases without an answer are asked later`() =
        withRunner(answering { "Fine" }) { runner ->
            runner.ask("Why?", listOf(first))
            assertTrue(runner.isRunning)
            assertTrue(runner.isPending(first.id))
            assertEquals(0 to 1, runner.progress)
            waitUntil { !runner.isRunning }
            assertEquals(listOf("started", "finished", "ended"), events)
            assertEquals("Fine", runner.answers[first.id]?.markdown)
            assertFalse(runner.isPending(first.id) || runner.isAsking(first.id))

            runner.ask("Why?", cases)
            assertFalse(runner.isPending(first.id))
            waitUntil { !runner.isRunning }
            assertEquals(2, asked.size)
            assertEquals(cases.map { it.id }.toSet(), runner.answers.keys)
            assertEquals(listOf("Why?"), runner.questions)

            runner.ask("Why?", cases)
            assertFalse(runner.isRunning)
        }

    @Test fun `a missing scan, no cases and a missing model are reported`() =
        withRunner(null) { runner ->
            runner.ask("Why?", null)
            assertEquals("Wait for the scan to finish, then get answers.", runner.notice)
            runner.ask("Why?", emptyList())
            assertEquals("No construct occurrences in the current filter.", runner.notice)
            assertEquals(emptyList<String>(), events)

            runner.ask("Why?", cases)
            assertNull(runner.notice)
            waitUntil { !runner.isRunning }
            assertEquals("No LLM model is configured. Set one up in Insight Chat settings.", runner.notice)
            assertFalse(runner.isPending(first.id))
            assertEquals(listOf("ended"), events)
        }

    @Test fun `a new question replaces the running one without its end or its answers showing`() =
        withRunner(answering { if (it == "Old?") awaitCancellation() else "New answer" }) { runner ->
            runner.ask("Old?", cases)
            waitUntil { asked.size == 2 }
            assertTrue(runner.isAsking(first.id))
            events.clear()
            runner.ask("New?", listOf(first))
            assertFalse(runner.isAsking(first.id) || runner.isAsking(second.id))
            waitUntil { !runner.isRunning }
            assertEquals(listOf("started", "finished", "ended"), events)
            assertEquals("New answer", runner.answers[first.id]?.markdown)
            assertEquals(setOf(first.id), runner.answers.keys)
            assertNull(runner.notice)
        }

    @Test fun `stopping keeps the answers received so far and reports nothing later`() {
        val gate = CompletableDeferred<Unit>()
        withRunner(answering { if (asked.size == 1) "Fine" else gate.await().let { "Late" } }) { runner ->
            runner.ask("Why?", cases)
            waitUntil { runner.progress == 1 to 2 }
            events.clear()
            runner.stop()
            gate.complete(Unit)
            repeat(5) { yield() }
            assertFalse(runner.isRunning)
            assertEquals(listOf("Fine"), runner.answers.values.map { it.markdown })
            assertEquals("Stopped. Get answers again to answer the remaining occurrences.", runner.notice)
            assertEquals(emptyList<String>(), events)
        }
    }

    @Test fun `cancelling from outside ends the run with the stopped notice`() =
        runBlockingWithTimeout {
            val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
            val runner =
                ConstructAnswersRunner(
                    null,
                    { scope },
                    { answering { awaitCancellation() } },
                    { Prompts.BUNDLED },
                    { emptyList() },
                    { ChatBudget.of(ChatProfile.FOCUSED) },
                    { null },
                    listener,
                    EmptyCoroutineContext,
                )
            runner.ask("Why?", cases)
            waitUntil { asked.size == 2 }
            scope.cancel()
            waitUntil { "ended" in events }
            assertFalse(runner.isAsking(first.id))
            assertEquals("Stopped. Get answers again to answer the remaining occurrences.", runner.notice)
        }

    @Test fun `a run cancelled from outside before it began ends with the stopped notice`() =
        runBlockingWithTimeout {
            val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
            val runner =
                ConstructAnswersRunner(
                    null,
                    { scope },
                    { answering { "Fine" } },
                    { Prompts.BUNDLED },
                    { emptyList() },
                    { ChatBudget.of(ChatProfile.FOCUSED) },
                    { null },
                    listener,
                    EmptyCoroutineContext,
                )
            runner.ask("Why?", cases)
            assertTrue(runner.isPending(first.id))
            scope.cancel()
            repeat(5) { yield() }
            assertEquals(listOf("ended"), events)
            assertFalse(runner.isPending(first.id))
            assertTrue(asked.isEmpty())
            assertEquals("Stopped. Get answers again to answer the remaining occurrences.", runner.notice)
        }

    @Test fun `a failed case can be retried but not during a run`() {
        var failing = true
        withRunner(answering { if (failing) throw IOException("offline") else "Fine" }) { runner ->
            assertFalse("no question yet", runner.retry(first))
            runner.ask("Why?", cases)
            assertFalse(runner.retry(first))
            waitUntil { !runner.isRunning }
            assertTrue(runner.failure(first.id).orEmpty(), "offline" in runner.failure(first.id).orEmpty())

            failing = false
            assertTrue(runner.retry(first))
            assertNull(runner.failure(first.id))
            waitUntil { !runner.isRunning }
            assertEquals(setOf(first.id), runner.answers.keys)
            assertTrue("the other failure stays", runner.failure(second.id) != null)
        }
    }

    @Test fun `asking about one case stops the batch and says how to resume`() {
        val stopped = CompletableDeferred<Unit>()
        withRunner(answering { if (stopped.isCompleted) "Fine" else awaitCancellation() }) { runner ->
            runner.ask("Why?", listOf(first))
            waitUntil { asked.isNotEmpty() }
            stopped.complete(Unit)
            runner.askOne("Why?", second)
            assertEquals("Stopped the batch to ask about one occurrence; Get answers resumes the rest.", runner.notice)
            waitUntil { !runner.isRunning }
            assertEquals(setOf(second.id), runner.answers.keys)

            runner.askOne("Why?", second)
            assertFalse("the answer is cached", runner.isRunning)
            assertNull(runner.notice)
        }
    }

    @Test fun `cases that left the filters lose their state but not their answers`() =
        withRunner(answering { if (asked.size == 1) "Fine" else throw IOException("offline") }) { runner ->
            runner.ask("Why?", cases)
            waitUntil { !runner.isRunning }
            assertTrue(runner.failure(second.id) != null)
            runner.retainCases(emptySet())
            assertNull(runner.failure(second.id))
            assertEquals(setOf(first.id), runner.answers.keys)
        }
}
