package dev.insight.codereview

import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.prompts.Prompts
import dev.insight.review.ReviewPipeline
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

class CodePipelineRunnerTest {
    private val state =
        CodeReviewState().apply {
            update(codeSnapshot(codeFile("src/a.kt", "fun a() = 1\n"), codeFile("src/b.kt", "fun b() = 2\n")))
        }
    private val events = mutableListOf<String>()
    private var confirmed = true

    private val host =
        object : CodePipelineHost {
            override fun captureContext() = FakeCodeReviewContext(state)

            override suspend fun confirm(
                requests: Int,
                what: String,
            ): Boolean {
                events += "confirm $requests $what"
                return confirmed
            }

            override fun pipelineStarted() {
                events += "started"
            }

            override fun pipelineEnded() {
                events += "ended"
            }
        }

    private fun runner(complete: CompletionFn) =
        CodePipelineRunner(
            state,
            completion = { complete },
            host,
            summaryContextChars = { 64_000 },
            topicContextChars = { { 48_000 } },
            ui = EmptyCoroutineContext,
            prompts = { Prompts.BUNDLED },
        )

    private val topic: CompletionFn = { Completion("""{"topic":"Storage > Loading"}""") }

    @Test
    fun `a topics run labels every file between start and end`() =
        runBlockingWithTimeout {
            assertNull(runner(topic).run(ReviewPipeline.TOPICS))
            assertTrue(state.topics.complete)
            assertEquals(listOf("confirm 2 topics", "started", "ended"), events)
        }

    @Test
    fun `summaries and then topic summaries are filled`() =
        runBlockingWithTimeout {
            val model = SummaryModel()
            assertNull(runner(model::complete).run(ReviewPipeline.SUMMARIES))
            assertTrue(state.summaries.complete)
            runner(topic).run(ReviewPipeline.TOPICS)
            assertNull(runner(model::complete).run(ReviewPipeline.TOPIC_SUMMARIES))
            assertTrue(state.topicSummaries.complete)
            assertEquals(
                listOf("summaries", "topics", "topic summaries"),
                events.filter { it.startsWith("confirm") }.map { it.split(" ", limit = 3).last() },
            )
        }

    @Test
    fun `a declined run asks the model nothing and holds nothing`() =
        runBlockingWithTimeout {
            confirmed = false
            val runner = runner { error("Unexpected request") }
            assertNull(runner.run(ReviewPipeline.TOPICS))
            assertNull(runner.run(ReviewPipeline.SUMMARIES))
            assertTrue("started" !in events)
        }

    @Test
    fun `an incomplete run reports what is missing`() =
        runBlockingWithTimeout {
            assertNotNull(runner { Completion("no topic") }.run(ReviewPipeline.TOPICS))
            assertEquals("ended", events.last())
        }

    @Test
    fun `a cancelled run still ends`() =
        runBlockingWithTimeout {
            val asked = CompletableDeferred<Unit>()
            val runner =
                runner {
                    asked.complete(Unit)
                    awaitCancellation()
                }
            val job = launch { runner.run(ReviewPipeline.TOPICS) }
            asked.await()
            job.cancelAndJoin()
            assertEquals(listOf("started", "ended"), events.drop(1))
        }

    @Test
    fun `pipelines of other reviews are rejected`() {
        assertThrows(IllegalStateException::class.java) {
            runBlockingWithTimeout { runner(topic).run(ReviewPipeline.GROUPING) }
        }
        assertTrue(events.isEmpty())
    }
}
