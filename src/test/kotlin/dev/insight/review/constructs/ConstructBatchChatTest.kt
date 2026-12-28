package dev.insight.review.constructs

import com.google.gson.JsonObject
import dev.insight.agent.ChatTool
import dev.insight.agent.SEARCH_TOOLS
import dev.insight.agent.ToolCallEvent
import dev.insight.codereview.codeFile
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.llm.FinishReason
import dev.insight.llm.LlmRole
import dev.insight.llm.LlmTool
import dev.insight.llm.LlmToolCall
import dev.insight.prompts.Prompts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class ConstructBatchChatTest {
    private val textA = (1..20).joinToString("\n") { "val a$it = $it" }
    private val textB = (1..15).joinToString("\n") { "val b$it = $it" }

    private val fileA =
        FileConstructs(
            "src/A.kt",
            "/p/src/A.kt",
            listOf(
                ConstructRange(4, 6, ConstructKind.TRY_CATCH, "catch IOException", "try { read() }"),
                ConstructRange(12, 13, ConstructKind.THROW_RAISE, "throw", "throw IllegalStateException()"),
            ),
        )
    private val fileB =
        FileConstructs(
            "src/B.kt",
            "/p/src/B.kt",
            listOf(
                ConstructRange(8, 9, ConstructKind.ASSERTION, "require", "require(x != null)"),
            ),
        )

    private fun cases(): List<BatchChatCase> =
        listOf(
            buildBatchChatCase(fileA, fileA.ranges[0], codeFile("src/A.kt", textA), isDiff = false),
            buildBatchChatCase(fileA, fileA.ranges[1], codeFile("src/A.kt", textA), isDiff = false),
            buildBatchChatCase(fileB, fileB.ranges[0], codeFile("src/B.kt", textB), isDiff = false),
        )

    @Test
    fun `runner sends one separate request per occurrence with only that case in context`() =
        runBlocking {
            val requests = mutableListOf<CompletionRequest>()
            val runner =
                ConstructBatchChatRunner(
                    complete = { request ->
                        synchronized(requests) { requests += request }
                        val sys = request.messages.first { it.role == LlmRole.SYSTEM }.content
                        val label = if ("src/B.kt" in sys) "B-answer" else "A-answer"
                        Completion(content = label, model = "test-model")
                    },
                    prompts = Prompts.BUNDLED,
                    parallelism = 2,
                )

            val outcomes = mutableListOf<BatchChatCaseOutcome>()
            runner.run("  Is   this safe?  ", cases()) { outcomes += it }

            assertEquals(3, requests.size)
            assertEquals(3, outcomes.size)
            assertTrue(outcomes.all { it is BatchChatCaseOutcome.Answered })

            // Each request contains the normalized user question and only its single occurrence's path/construct.
            for (req in requests) {
                assertEquals(2, req.messages.size)
                assertEquals(LlmRole.SYSTEM, req.messages[0].role)
                assertEquals(LlmRole.USER, req.messages[1].role)
                assertEquals("Is this safe?", req.messages[1].content)
            }
            val bReq = requests.single { "path: src/B.kt" in it.messages[0].content }
            assertFalse("path: src/A.kt" in bReq.messages[0].content)
            assertTrue(">  8 | val b8 = 8" in bReq.messages[0].content)
            assertTrue("lines: 8-9" in bReq.messages[0].content)
        }

    @Test
    fun `partial failure reports Failed for broken case without failing others`() =
        runBlocking {
            val allCases = cases()
            val runner =
                ConstructBatchChatRunner(
                    complete = { request ->
                        val sys = request.messages[0].content
                        if ("path: src/B.kt" in sys) throw IOException("timeout")
                        Completion(content = "Looks fine.", finishReason = FinishReason.TRUNCATED)
                    },
                    prompts = Prompts.BUNDLED,
                    defaultModelLabel = "FallbackModel",
                )

            val outcomes = mutableListOf<BatchChatCaseOutcome>()
            runner.run("Check safety", allCases) { outcomes += it }

            val answered = outcomes.filterIsInstance<BatchChatCaseOutcome.Answered>()
            val failed = outcomes.filterIsInstance<BatchChatCaseOutcome.Failed>()
            assertEquals(2, answered.size)
            assertEquals(1, failed.size)
            assertEquals(allCases[2].id, failed.single().caseId)
            assertEquals("timeout", failed.single().error)
            assertEquals("FallbackModel", answered.first().answer.model)
            assertTrue(
                answered
                    .first()
                    .answer.markdown
                    .contains("[The reply was cut off at the model's output limit.]"),
            )
        }

    @Test
    fun `runner loads project tools on demand and feeds results back`() =
        runBlocking {
            val singleCase = cases().take(1)
            val readTool =
                object : ChatTool {
                    override val definition =
                        LlmTool(
                            name = "read_file",
                            description = "Read a file",
                            parameters = JsonObject(),
                        )

                    override suspend fun call(arguments: JsonObject): String = "1 | fun helper() = throw IllegalStateException()"
                }
            val requests = mutableListOf<CompletionRequest>()
            val toolEvents = mutableListOf<Pair<String, ToolCallEvent>>()
            var round = 0
            val runner =
                ConstructBatchChatRunner(
                    complete = { request ->
                        synchronized(requests) { requests += request }
                        round++
                        when (round) {
                            1 ->
                                Completion(
                                    content = "",
                                    toolCalls =
                                        listOf(
                                            LlmToolCall("search", SEARCH_TOOLS, JsonObject().apply { addProperty("query", "read_file") }),
                                        ),
                                    finishReason = FinishReason.TOOL_CALLS,
                                )
                            2 ->
                                Completion(
                                    content = "",
                                    toolCalls =
                                        listOf(
                                            LlmToolCall("tc-1", "read_file", JsonObject().apply { addProperty("path", "src/Helper.kt") }),
                                        ),
                                    finishReason = FinishReason.TOOL_CALLS,
                                )
                            else -> Completion(content = "Helper throws at src/Helper.kt:1.", model = "ToolModel")
                        }
                    },
                    prompts = Prompts.BUNDLED,
                    tools = listOf(readTool),
                )

            val outcomes = mutableListOf<BatchChatCaseOutcome>()
            runner.run(
                question = "What can fail here?",
                cases = singleCase,
                onToolCall = { id, event -> synchronized(toolEvents) { toolEvents += id to event } },
            ) { outcomes += it }

            assertEquals(3, requests.size)
            assertEquals(listOf(SEARCH_TOOLS), requests[0].tools.map { it.name })
            assertEquals(listOf(SEARCH_TOOLS, "read_file"), requests[1].tools.map { it.name })
            assertEquals(listOf(SEARCH_TOOLS, "read_file"), toolEvents.map { it.second.name })
            assertTrue(toolEvents.all { it.first == singleCase[0].id })
            assertTrue(requests[2].messages.any { it.role == LlmRole.TOOL && "fun helper()" in it.content })
            val answered = outcomes.single() as BatchChatCaseOutcome.Answered
            assertEquals("Helper throws at src/Helper.kt:1.", answered.answer.markdown)
            assertEquals("ToolModel", answered.answer.model)
        }

    @Test
    fun `only cases holding a request slot report that they started`() =
        runBlocking {
            val allCases = cases()
            val started = mutableListOf<String>()
            val firstRequest = CompletableDeferred<Unit>()
            val finishRequests = CompletableDeferred<Unit>()
            val runner =
                ConstructBatchChatRunner(
                    complete = {
                        firstRequest.complete(Unit)
                        finishRequests.await()
                        Completion(content = "Done.")
                    },
                    prompts = Prompts.BUNDLED,
                    parallelism = 1,
                )

            withTimeout(5_000) {
                val job =
                    launch {
                        runner.run("Check?", allCases, onCaseStarted = { started += it }) {}
                    }
                firstRequest.await()
                yield()
                assertEquals(listOf(allCases.first().id), started)
                finishRequests.complete(Unit)
                job.join()
            }
            assertEquals(allCases.map { it.id }, started)
        }

    @Test
    fun `cache identities change when pinned occurrence metadata changes`() {
        val source = codeFile(fileA.path, textA)
        val focus = fileA.ranges.first()
        val neighbor = fileA.ranges.last()
        val initial = buildBatchChatCase(fileA, focus, source, isDiff = true)
        assertNotEquals(initial.id, buildBatchChatCase(fileA, neighbor, source, isDiff = true).id)
        val changed = focus.copy(inDiff = true)
        val variants =
            listOf(
                buildBatchChatCase(fileA, focus, source, isDiff = false),
                buildBatchChatCase(fileA.copy(ranges = listOf(changed, neighbor)), changed, source, isDiff = true),
                buildBatchChatCase(fileA.copy(ranges = listOf(focus)), focus, source, isDiff = true),
                buildBatchChatCase(fileA.copy(ranges = listOf(focus, neighbor.copy(summary = "new detail"))), focus, source, isDiff = true),
            )

        for (variant in variants) {
            assertNotEquals(constructBatchChatPrompt(initial, Prompts.BUNDLED), constructBatchChatPrompt(variant, Prompts.BUNDLED))
            assertNotEquals(initial.id, variant.id)
        }
    }

    @Test
    fun `cancellation propagates instead of being converted to Failed`() =
        runBlocking {
            val runner = ConstructBatchChatRunner(complete = { throw CancellationException("cancelled") }, prompts = Prompts.BUNDLED)
            try {
                runner.run("Check?", cases().take(1)) {}
                fail("Expected CancellationException")
            } catch (_: CancellationException) {
                // Expected
            }
        }

    private fun key(question: String) = BatchChatKey(question, Prompts.BUNDLED)

    @Test
    fun `cache normalizes questions supports removal and evicts oldest`() {
        val cache = ConstructBatchChatCache(maxQuestions = 2)
        cache.record(key("  First   question? "), BatchChatAnswer("c1", "Ans 1"))
        cache.record(key("First question?"), BatchChatAnswer("c2", "Ans 2"))
        assertEquals(setOf("c1", "c2"), cache.answers(key("First question?")).keys)

        cache.remove(key("First question?"), "c1")
        assertEquals(setOf("c2"), cache.answers(key("First question?")).keys)

        cache.record(key("Second?"), BatchChatAnswer("c1", "Ans 3"))
        cache.record(key("Third?"), BatchChatAnswer("c1", "Ans 4"))
        assertFalse("First question?" in cache.questions())
        assertEquals(listOf("Third?", "Second?"), cache.questions())
    }

    @Test
    fun `cache evicts least recently used questions over the char budget but keeps the current one`() {
        val cache = ConstructBatchChatCache(maxQuestions = 20, maxChars = 10)
        cache.record(key("Old?"), BatchChatAnswer("c1", "1234"))
        cache.record(key("Mid?"), BatchChatAnswer("c1", "1234"))
        assertEquals(8L, cache.cachedChars())

        // Touching "Old?" makes "Mid?" the least recently used question.
        cache.answers(key("Old?"))
        cache.record(key("New?"), BatchChatAnswer("c1", "1234"))
        assertEquals(listOf("New?", "Old?"), cache.questions())
        assertEquals(8L, cache.cachedChars())

        // Replacing an answer re-weights it instead of double counting.
        cache.record(key("New?"), BatchChatAnswer("c1", "12"))
        assertEquals(6L, cache.cachedChars())

        // A single oversized question evicts everything else but is itself kept.
        cache.record(key("Big?"), BatchChatAnswer("c1", "x".repeat(50)))
        assertEquals(listOf("Big?"), cache.questions())
        assertEquals(50L, cache.cachedChars())

        cache.remove(key("Big?"), "c1")
        assertEquals(0L, cache.cachedChars())
    }

    @Test
    fun `preview line strips markdown formatting and truncates cleanly`() {
        val md =
            """
            ### **Yes**, `Alpha.kt:12` swallows the exception.
            - Second bullet
            """.trimIndent()
        assertEquals("Yes, Alpha.kt:12 swallows the exception.", batchChatPreviewLine(md))

        val long = "A".repeat(40)
        assertEquals(20, batchChatPreviewLine(long, maxChars = 20).length)
        assertTrue(batchChatPreviewLine(long, maxChars = 20).endsWith("…"))
    }

    @Test
    fun `filter matches file path construct kind or answer text`() {
        val c = cases().first()
        val ans = BatchChatAnswer(c.id, "See helper in Foo.kt:9")
        assertTrue(batchChatMatchesFilter(c, ans, null, "src/A"))
        assertTrue(batchChatMatchesFilter(c, ans, null, "TRY / CATCH"))
        assertTrue(batchChatMatchesFilter(c, ans, null, "Foo.kt"))
        assertFalse(batchChatMatchesFilter(c, ans, null, "unrelated"))
        assertTrue(batchChatMatchesFilter(c, null, "network down", "network"))
    }
}
