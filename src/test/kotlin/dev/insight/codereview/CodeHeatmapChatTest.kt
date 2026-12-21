package dev.insight.codereview

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolCallEvent
import dev.insight.llm.Completion
import dev.insight.llm.LlmRole
import dev.insight.llm.LlmTool
import dev.insight.llm.LlmToolCall
import dev.insight.review.RadarSymbolKind
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeHeatmapChatTest {
    private val longText = (1..120).joinToString("\n") { "val line$it = $it" }
    private val focusBlock =
        HeatBlock(
            filePath = "src/demo/Service.kt",
            absolutePath = "/p/src/demo/Service.kt",
            name = "retryRequest",
            kind = RadarSymbolKind.FUNCTION,
            lines = 60..65,
            code = (60..65).joinToString("\n") { "val line$it = $it" },
        )
    private val siblingBlock =
        HeatBlock(
            filePath = "src/demo/Service.kt",
            absolutePath = "/p/src/demo/Service.kt",
            name = "helper",
            kind = RadarSymbolKind.FUNCTION,
            lines = 95..100,
            code = (95..100).joinToString("\n") { "val line$it = $it" },
        )
    private val heatFile = HeatFile("src/demo/Service.kt", "/p/src/demo/Service.kt", longText, listOf(focusBlock, siblingBlock))

    @Test fun `prompt includes query, relevance score, metadata, sibling blocks, and marked snippet`() {
        val target =
            HeatChatTarget(
                block = focusBlock,
                file = heatFile,
                query = "Where are retries handled?",
                score = 0.88,
                failure = null,
                threshold = 0.50,
                scopeLabel = "src/demo",
                scopeFileCount = 3,
                fileScores = mapOf(focusBlock.id to 0.88, siblingBlock.id to 0.12),
            )
        val prompt = heatChatPrompt(target)
        assertTrue(prompt.contains("heatmap_query: Where are retries handled?"))
        assertTrue(prompt.contains("relevance_score: 88% (0.88) — at or above threshold 50%"))
        assertTrue(prompt.contains("file: src/demo/Service.kt"))
        assertTrue(prompt.contains("declaration: retryRequest"))
        assertTrue(prompt.contains("kind: function"))
        assertTrue(prompt.contains("lines: 60-65"))
        assertTrue(prompt.contains("file_lines: 120"))
        assertTrue(prompt.contains("scope: src/demo (3 files)"))
        assertTrue(prompt.contains("Other blocks in src/demo/Service.kt:"))
        assertTrue(prompt.contains("helper (L95–100) — 12%"))
        assertTrue(prompt.contains("File head (lines 1-30):"))
        assertTrue(prompt.contains("   1 | val line1 = 1"))
        assertTrue(prompt.contains("Snippet (lines 35-90, focused block marked with \">\"):"))
        assertTrue(prompt.contains("> 60 | val line60 = 60"))
        assertTrue(prompt.contains("> 65 | val line65 = 65"))
        assertTrue(prompt.contains("  35 | val line35 = 35"))
        assertTrue(prompt.contains("call read_file with path \"src/demo/Service.kt\""))
        assertTrue(
            "Stable data precedes volatile query, score and siblings",
            prompt.indexOf("> 60 | val line60") < prompt.indexOf("heatmap_query:"),
        )
        assertTrue(prompt.indexOf("heatmap_query:") < prompt.indexOf("relevance_score:"))
        assertTrue(prompt.indexOf("relevance_score:") < prompt.indexOf("Other blocks in"))
    }

    @Test fun `prompt handles low score below threshold, unscored, and failed states`() {
        val lowPrompt =
            heatChatPrompt(
                HeatChatTarget(
                    block = focusBlock,
                    file = heatFile,
                    query = "Where are retries handled?",
                    score = 0.08,
                    failure = null,
                    threshold = 0.50,
                ),
            )
        assertTrue(lowPrompt.contains("relevance_score: 8% (0.08) — below threshold 50%"))

        val unscoredPrompt =
            heatChatPrompt(
                HeatChatTarget(
                    block = focusBlock,
                    file = heatFile,
                    query = null,
                    score = null,
                    failure = null,
                    threshold = 0.50,
                ),
            )
        assertTrue(unscoredPrompt.contains("heatmap_query: (none — not scored yet)"))
        assertTrue(unscoredPrompt.contains("relevance_score: not scored"))

        val failedPrompt =
            heatChatPrompt(
                HeatChatTarget(
                    block = focusBlock,
                    file = heatFile,
                    query = "retries",
                    score = null,
                    failure = "timeout",
                    threshold = 0.50,
                ),
            )
        assertTrue(failedPrompt.contains("relevance_score: failed: timeout"))
    }

    @Test fun `prompt omits read_file hint when full file fits and truncates within small budget`() {
        val shortText = "fun a() {\n    retry()\n}"
        val shortBlock = HeatBlock("A.kt", "/p/A.kt", "a", RadarSymbolKind.FUNCTION, 1..3, shortText)
        val shortFile = HeatFile("A.kt", "/p/A.kt", shortText, listOf(shortBlock))
        val fullPrompt =
            heatChatPrompt(
                HeatChatTarget(shortBlock, shortFile, "retry", 0.9, null, 0.5),
            )
        assertFalse(fullPrompt.contains("call read_file"))
        assertTrue(fullPrompt.contains(">  1 | fun a() {"))

        val truncatedPrompt =
            heatChatPrompt(
                HeatChatTarget(focusBlock, heatFile, "retry", 0.9, null, 0.5),
                maxSourceChars = 350,
            )
        assertTrue(truncatedPrompt.contains("call read_file with path \"src/demo/Service.kt\""))
    }

    @Test fun `welcome and dock labels reflect block, query, and score`() {
        val scoredTarget = HeatChatTarget(focusBlock, heatFile, "Where are retries?", 0.91, null, 0.5)
        val welcome = heatChatWelcome(scoredTarget)
        assertTrue(welcome.contains("retryRequest"))
        assertTrue(welcome.contains("src/demo/Service.kt:L60–65"))
        assertTrue(welcome.contains("scored 91% for \"Where are retries?\""))

        val labels = heatChatText(scoredTarget)
        assertEquals("Chat · retryRequest", labels.title)
        assertTrue(labels.placeholder.contains("retryRequest"))
        assertEquals("91%", heatChatScoreLabel(0.91, null))
        assertEquals("Failed", heatChatScoreLabel(null, "error"))
        assertEquals("Not scored", heatChatScoreLabel(null, null))
    }

    @Test fun `backend passes query and score in system prompt and runs read_file and list_files tools`() =
        runBlockingWithTimeout {
            val target = HeatChatTarget(focusBlock, heatFile, "Where are retries?", 0.85, null, 0.5)
            val seenSystemPrompts = mutableListOf<String>()
            val toolCalls = mutableListOf<ToolCallEvent>()
            var turn = 0

            val readTool =
                object : ChatTool {
                    override val definition = LlmTool("read_file", "Read lines", JsonObject())

                    override suspend fun call(arguments: JsonObject): String = "121 | fun extraRetryHelper() = true"
                }
            val listTool =
                object : ChatTool {
                    override val definition = LlmTool("list_files", "List files", JsonObject())

                    override suspend fun call(arguments: JsonObject): String = "src/demo/Service.kt\nsrc/demo/RetryPolicy.kt"
                }

            val backend =
                codeHeatmapChatBackend(
                    target = target,
                    complete = { request ->
                        seenSystemPrompts += request.messages.first { it.role == LlmRole.SYSTEM }.content
                        turn++
                        when (turn) {
                            1 ->
                                Completion(
                                    "",
                                    toolCalls =
                                        listOf(
                                            LlmToolCall(
                                                "c1",
                                                "read_file",
                                                JsonParser.parseString("""{"path":"src/demo/Service.kt","start_line":121}""").asJsonObject,
                                            ),
                                            LlmToolCall(
                                                "c2",
                                                "list_files",
                                                JsonObject(),
                                            ),
                                        ),
                                )
                            else ->
                                Completion("retryRequest scored 85% because it implements the retry loop.")
                        }
                    },
                    tools = listOf(readTool, listTool),
                )

            val reply =
                backend.reply(listOf(ChatMessage(ChatRole.USER, "Why did this score 85%?"))) { event ->
                    toolCalls += event
                }

            assertEquals("retryRequest scored 85% because it implements the retry loop.", reply)
            assertEquals(2, toolCalls.size)
            assertEquals("read_file", toolCalls[0].name)
            assertEquals("list_files", toolCalls[1].name)
            assertTrue(seenSystemPrompts.first().contains("heatmap_query: Where are retries?"))
            assertTrue(seenSystemPrompts.first().contains("relevance_score: 85%"))
        }
}
