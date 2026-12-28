package dev.insight.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.agent.ChatTool
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.llm.LlmRole
import dev.insight.llm.LlmToolCall
import dev.insight.prompts.PromptToolPolicy
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SubagentToolTest {
    private val readFile = objectTool("read_file", "Read a file.", JsonObject()) { "line 1: fun save()" }

    private fun args(json: String) = JsonParser.parseString(json).asJsonObject

    @Test
    fun `runs the task in a fresh conversation with its tools and reports nested calls`() =
        runBlockingWithTimeout {
            val requests = mutableListOf<CompletionRequest>()
            val events = mutableListOf<ToolCallEvent>()
            val tool =
                SubagentTool(
                    { request ->
                        requests += request
                        if (requests.size == 1) {
                            Completion("", toolCalls = listOf(LlmToolCall("a", "read_file", args("""{"path":"src/Store.kt"}"""))))
                        } else {
                            Completion("save is called at src/App.kt:2. " + "x".repeat(50))
                        }
                    },
                    listOf(readFile),
                    "Research it.",
                    PromptToolPolicy.DEFAULT,
                    { it },
                    answerChars = 40,
                    onToolCall = { events += it },
                )
            val answer = tool.call(args("""{"task":"Where is save called?","paths":["src/Store.kt"]}"""))
            assertEquals(
                "Helper's answer (check before relying on it):\nsave is called at src/App.kt:2. xxxxxxxx\n[Answer cut at 40 characters.]",
                answer,
            )
            assertEquals(listOf("delegate_task/read_file"), events.map { it.name })
            val first = requests.first()
            assertEquals(listOf(LlmRole.SYSTEM, LlmRole.USER), first.messages.map { it.role })
            assertEquals("Research it.", first.messages.first().content)
            assertEquals("Where is save called?\n\nStart from: src/Store.kt", first.messages.last().content)
            assertEquals(listOf("read_file"), first.tools.map { it.name })
        }

    @Test
    fun `refuses itself, tool search and blank tasks`() {
        val complete: dev.insight.llm.CompletionFn = { Completion("x") }
        val nested = helper(complete, listOf(readFile))
        assertThrows(IllegalArgumentException::class.java) { helper(complete, listOf(readFile, nested)) }
        assertThrows(IllegalArgumentException::class.java) {
            helper(complete, emptyList(), ToolRegistry().register("files", readFile, nested))
        }
        assertThrows(ToolInputException::class.java) { runBlockingWithTimeout { nested.call(args("""{"task":" "}""")) } }
    }

    private fun helper(
        complete: dev.insight.llm.CompletionFn,
        tools: List<ChatTool>,
        registry: ToolRegistry? = null,
    ) = SubagentTool(complete, tools, "Research it.", PromptToolPolicy.DEFAULT, { it }, registry)
}
