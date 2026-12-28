package dev.insight.canvas

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.SEARCH_TOOLS
import dev.insight.agent.objectTool
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.llm.CompletionRequest
import dev.insight.llm.FinishReason
import dev.insight.llm.LlmToolCall
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.Prompts
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasPromptsTest {
    private val actions =
        object : StubCanvasActions() {
            override val session = CanvasSession.new("src/Main.kt", title = "Main", now = 0)
        }

    private val projectTools = listOf("list_files", "read_file", "search_text").map { objectTool(it, "Fake.", JsonObject()) { "" } }

    private fun PromptCustomization.without(
        pipeline: PromptPipeline,
        vararg names: String,
    ) = names.fold(this) { edits, name -> edits.withToolEnabled(pipeline, pipeline.tools.single { it.name == name }, false) }

    private fun call(
        name: String,
        arguments: String,
    ) = LlmToolCall(name, name, JsonParser.parseString(arguments).asJsonObject)

    /** Tries to load [wanted] from the registry, then makes [then], then answers. */
    private fun scripted(
        requests: MutableList<CompletionRequest>,
        wanted: String,
        then: LlmToolCall? = null,
    ): CompletionFn =
        { request ->
            requests += request
            when (requests.size) {
                1 -> Completion("", toolCalls = listOf(call(SEARCH_TOOLS, """{"query":"$wanted","max_results":10}""")))
                2 -> then?.let { Completion("", toolCalls = listOf(it)) } ?: Completion("Done.")
                else -> Completion("Done.")
            }
        }

    private suspend fun ChatBackend.ask() = reply(listOf(ChatMessage(ChatRole.USER, "Why?")))

    private fun names(request: CompletionRequest) = request.tools.map { it.name }

    @Test
    fun `card chat edits reach the request, and disabled tools cannot be loaded either`() =
        runBlockingWithTimeout {
            val pipeline = CanvasChatPrompts.PIPELINE
            val prompts =
                Prompts(
                    PromptCustomization.EMPTY
                        .withText(CanvasChatPrompts.SYSTEM, "Rules")
                        .withText(CanvasChatPrompts.QUESTION, "Briefly: {{question}}")
                        .without(pipeline, "read_card", "find_usages", "search_text"),
                )
            val requests = mutableListOf<CompletionRequest>()
            canvasCardChatBackend(scripted(requests, "find_usages canvas_overview"), actions, CANVAS_ROOT, projectTools, prompts).ask()
            val first = requests.first()
            assertEquals("Rules", first.messages.first().content)
            assertTrue(
                first.messages
                    .last()
                    .content
                    .startsWith("Briefly: Why?\n\nCanvas file"),
            )
            assertEquals(listOf("list_files", "read_file", "list_symbols", "open_symbol", SEARCH_TOOLS), names(first))
            assertTrue("canvas_overview" in names(requests.last()))
            assertFalse("find_usages" in names(requests.last()))
        }

    @Test
    fun `assistant and helper each take their own edits and tools`() =
        runBlockingWithTimeout {
            val prompts =
                Prompts(
                    PromptCustomization.EMPTY
                        .withText(CanvasAssistantPrompts.SYSTEM, "Plan")
                        .withText(CanvasAssistantPrompts.QUESTION, "Briefly: {{question}}")
                        .without(CanvasAssistantPrompts.PIPELINE, "focus_card", "read_card")
                        .withText(CanvasDelegatePrompts.SYSTEM, "Research")
                        .withText(CanvasDelegatePrompts.TASK, "Task: {{input}}")
                        .without(CanvasDelegatePrompts.PIPELINE, "search_text"),
                )
            val requests = mutableListOf<CompletionRequest>()
            val helper = mutableListOf<CompletionRequest>()
            CanvasAssistantBackend(
                scripted(requests, "read_card canvas_overview", call("delegate_task", """{"task":"Find save"}""")),
                { projectTools },
                actions,
                { CanvasViewState(focusedCardId = CANVAS_ROOT) },
                prompts,
                subagent = { helper.add(it).let { Completion("src/Store.kt:3", finishReason = FinishReason.COMPLETE) } },
            ).ask()
            val first = requests.first()
            assertEquals("Plan", first.messages.first().content)
            assertTrue(
                first.messages
                    .last()
                    .content
                    .startsWith("Briefly: Why?\n\nBoard"),
            )
            assertEquals(listOf("open_file", "ask_card_chat", "delegate_task", SEARCH_TOOLS), names(first))
            assertTrue("canvas_overview" in names(requests.last()))
            assertFalse("read_card" in names(requests.last()))
            assertEquals(listOf("Research", "Task: Find save"), helper.single().messages.map { it.content })
            assertEquals(listOf("list_files", "read_file"), names(helper.single()))
        }

    @Test
    fun `a disabled delegate_task is not offered`() =
        runBlockingWithTimeout {
            val prompts = Prompts(PromptCustomization.EMPTY.without(CanvasAssistantPrompts.PIPELINE, "delegate_task"))
            val tools = canvasAssistantTools(actions, { CanvasViewState() }, projectTools, prompts, subagent = { Completion("x") })
            assertFalse((tools.initial + tools.registry.tools).any { it.definition.name == "delegate_task" })
        }

    private val input = CanvasSummaryInput(CardKind.SYMBOL, "save", "src/Store.kt", 0, "fun save() {}", "FUNCTION")

    @Test
    fun `card summary edits and disabled tools reach the request`() =
        runBlockingWithTimeout {
            val prompts =
                Prompts(
                    PromptCustomization.EMPTY
                        .withText(CanvasSummaryPrompts.SYSTEM, "Short. {{instruction}} {{context}}")
                        .withText(CanvasSummaryPrompts.SYMBOL, "Say what the {{kind}} does.")
                        .withText(CanvasSummaryPrompts.CONTEXT, "Look around.")
                        .withText(CanvasSummaryPrompts.INPUT, "Code: {{input}}")
                        .without(CanvasSummaryPrompts.CARD_PIPELINE, "search_text"),
                )
            val requests = mutableListOf<CompletionRequest>()
            CanvasSummarizer(
                { requests.add(it).let { Completion("Saves.", finishReason = FinishReason.COMPLETE) } },
                prompts,
                tools = projectTools,
            ).summarize(input)
            val request = requests.single()
            assertEquals("Short. Say what the function does. Look around. ", request.messages.first().content)
            assertTrue(
                request.messages
                    .last()
                    .content
                    .startsWith("Code: Kind: function\n"),
            )
            assertEquals(listOf("list_files", "read_file"), names(request))
        }

    @Test
    fun `card summary and preview only suggest enabled tools`() =
        runBlockingWithTimeout {
            val pipeline = CanvasSummaryPrompts.CARD_PIPELINE
            val longInput = input.copy(text = "save()\n".repeat(CANVAS_SUMMARY_TEXT_LIMIT))
            for (disabled in listOf(emptyList(), listOf("read_file"), listOf("search_text"), listOf("read_file", "search_text"))) {
                val prompts = Prompts(PromptCustomization.EMPTY.without(pipeline, *disabled.toTypedArray()))
                val requests = mutableListOf<CompletionRequest>()
                CanvasSummarizer(
                    { requests.add(it).let { Completion("Saves.", finishReason = FinishReason.COMPLETE) } },
                    prompts,
                    tools = projectTools,
                ).summarize(longInput)

                val request = requests.single()
                val (system, user) = request.messages
                assertEquals(listOf("list_files", "read_file", "search_text") - disabled.toSet(), names(request))
                assertEquals("read_file" !in disabled, system.content.contains("read_file"))
                assertEquals("search_text" !in disabled, system.content.contains("search_text"))
                assertTrue(user.content.contains("[The code continues beyond line"))
                assertEquals("read_file" !in disabled, user.content.contains("use read_file to read more"))
                val preview = pipeline.preview(prompts)
                assertEquals(system.content, preview.blocks.first().text)
            }
        }
}
