package dev.insight.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.chat.LlmChatBackend
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.llm.FinishReason
import dev.insight.llm.LlmMessage
import dev.insight.llm.LlmTool
import dev.insight.llm.LlmToolCall
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolRegistryTest {
    private fun args(json: String) = JsonParser.parseString(json).asJsonObject

    private class NamedTool(
        name: String,
        description: String,
    ) : ChatTool {
        var calls = 0
        override val definition = LlmTool(name, description, JsonParser.parseString("""{"type":"object"}""").asJsonObject)

        override suspend fun call(arguments: JsonObject): String {
            calls++
            return "${definition.name} ran"
        }
    }

    private val readFile = NamedTool("read_file", "Read numbered lines of a project file.")
    private val searchText = NamedTool("search_text", "Search project files for text.")
    private val openCard = NamedTool("open_card", "Open a card on the canvas. Changes the canvas.")
    private val showCard = NamedTool("show_card", "Scroll to an open card and highlight it.")
    private val registry =
        ToolRegistry()
            .register("reading project files", readFile, searchText)
            .register("showing code on the canvas", openCard, showCard)

    private fun ToolSet.search(json: String) = runBlockingWithTimeout { get(SEARCH_TOOLS)!!.call(args(json)) }

    @Test fun `search ranks names above descriptions, matches word forms and skips excluded tools`() {
        assertEquals(listOf("open_card", "show_card"), registry.search("opening cards").map { it.definition.name })
        assertEquals(listOf("show_card"), registry.search("highlighted card", exclude = setOf("open_card")).map { it.definition.name })
        assertEquals(setOf("show_card", "read_file"), registry.search("show_card, read_file", limit = 2).map { it.definition.name }.toSet())
        assertEquals(4, registry.search("").size)
        assertTrue(registry.search("compile").isEmpty())
    }

    @Test fun `exact name queries never fill unused results with related tools`() {
        assertEquals(listOf(showCard), registry.search("show_card"))
        assertEquals(listOf(showCard), registry.search(" show_card, "))
        assertEquals(listOf(readFile, showCard), registry.search("show_card, read_file"))
        assertTrue(registry.search("show_card", exclude = setOf("show_card")).isEmpty())
        assertTrue(registry.search("the tools").isEmpty())
    }

    @Test fun `descriptive search filters weak matches from a shared topic`() {
        val related = ToolRegistry().register("navigation: opening and highlighting cards", openCard, showCard)
        assertEquals(listOf(showCard), related.search("highlight a card"))
        assertEquals(listOf(openCard, showCard), related.search("navigation"))
    }

    @Test fun `registered names must be unique`() {
        assertThrows(IllegalArgumentException::class.java) { ToolRegistry().register("a", readFile).register("b", readFile) }
        assertThrows(IllegalArgumentException::class.java) { registry.select("missing") }
    }

    @Test fun `search_tools loads only tools the turn does not have and lists the remaining topics`() {
        val tools = ToolSet(registry.select("read_file", "search_text"), registry)
        assertEquals(setOf("read_file", "search_text", SEARCH_TOOLS), tools.names)
        val description = tools[SEARCH_TOOLS]!!.definition.description
        assertTrue(description, "showing code on the canvas" in description && "reading project files" !in description)

        // read_file is active already, so a search naming it does not offer it again.
        val result = tools.search("""{"query":"read_file highlight"}""")
        assertEquals("Loaded 1 tool; call it directly:\n- show_card: Scroll to an open card and highlight it.", result)
        assertSame(showCard, tools["show_card"])
        assertTrue(tools.search("""{"query":"read file"}""").startsWith("No tool you don't already have matches 'read file'."))
        assertTrue(tools.search("{}").contains("open_card"))
        assertEquals("No more tools to load; you already have every tool.", tools.search("{}"))
    }

    @Test fun `a set offers no search when the registry holds nothing new, and initial tools shadow registered ones`() {
        assertEquals(setOf("read_file", "search_text", "open_card", "show_card"), ToolSet(registry.tools, registry).names)
        val local = NamedTool("read_file", "A local reader.")
        val tools = ToolSet(listOf(local), registry)
        tools.search("""{"query":"read"}""")
        assertSame(local, tools["read_file"])
        assertThrows(IllegalArgumentException::class.java) { ToolSet(listOf(readFile, readFile)) }
    }

    @Test fun `the runner advertises loaded tools from the next request and loads a registered tool called early`() =
        runBlockingWithTimeout {
            val requests = mutableListOf<CompletionRequest>()
            val script =
                ArrayDeque(
                    listOf(
                        Completion(
                            "",
                            toolCalls = listOf(LlmToolCall("1", SEARCH_TOOLS, args("""{"query":"open a card"}"""))),
                            finishReason = FinishReason.TOOL_CALLS,
                        ),
                        Completion(
                            "",
                            toolCalls = listOf(LlmToolCall("2", "open_card", JsonObject()), LlmToolCall("3", "show_card", JsonObject())),
                            finishReason = FinishReason.TOOL_CALLS,
                        ),
                        Completion("Done."),
                    ),
                )
            val events = mutableListOf<ToolCallEvent>()
            val result =
                ToolChatRunner({
                    requests += it
                    script.removeFirst()
                }, registry.select("read_file"), registry = registry)
                    .run(listOf(LlmMessage.user("Show it"))) { events += it }

            assertEquals("Done.", result.reply)
            assertEquals(
                listOf(
                    listOf("read_file", SEARCH_TOOLS),
                    listOf("read_file", SEARCH_TOOLS, "open_card", "show_card"),
                    listOf("read_file", SEARCH_TOOLS, "open_card", "show_card"),
                ),
                requests.map { request -> request.tools.map { it.name } },
            )
            assertEquals(listOf("open_card ran", "show_card ran"), events.filterNot { it.failed }.drop(1).map { it.result })

            // A call to a registered tool the turn has not loaded fails once, then works with its schema advertised.
            val early =
                ArrayDeque(
                    listOf(
                        Completion(
                            "",
                            toolCalls = listOf(LlmToolCall("1", "show_card", JsonObject())),
                            finishReason = FinishReason.TOOL_CALLS,
                        ),
                        Completion(
                            "",
                            toolCalls = listOf(LlmToolCall("2", "show_card", JsonObject())),
                            finishReason = FinishReason.TOOL_CALLS,
                        ),
                        Completion("Done."),
                    ),
                )
            val calls = mutableListOf<ToolCallEvent>()
            requests.clear()
            ToolChatRunner({
                requests += it
                early.removeFirst()
            }, emptyList(), registry = registry).run(listOf(LlmMessage.user("Hi"))) {
                calls +=
                    it
            }
            assertTrue(calls[0].failed && "It is loaded now" in calls[0].result)
            assertEquals("show_card ran", calls[1].result)
            assertEquals(listOf(SEARCH_TOOLS, "show_card"), requests[1].tools.map { it.name })
        }

    @Test fun `preloaded tools follow search_tools in load order without changing its description`() {
        val initial = registry.select("read_file")
        val fresh = ToolSet(initial, registry)
        val carried = ToolSet(initial, registry, preloaded = listOf("show_card", "missing", "read_file", "open_card"))
        // Unknown names are ignored and an initial tool is not loaded twice.
        assertEquals(listOf("read_file", SEARCH_TOOLS, "show_card", "open_card"), carried.definitions.map { it.name })
        assertEquals(fresh[SEARCH_TOOLS]!!.definition, carried[SEARCH_TOOLS]!!.definition)
        // search_tools still never offers a tool the turn already has.
        assertEquals(
            "Loaded 1 tool; call it directly:\n- search_text: Search project files for text.",
            carried.search("""{"query":"show_card, search_text"}"""),
        )
    }

    @Test fun `tools loaded in one turn are advertised from the start of the next`() =
        runBlockingWithTimeout {
            val requests = mutableListOf<CompletionRequest>()
            val script =
                ArrayDeque(
                    listOf(
                        Completion(
                            "",
                            toolCalls = listOf(LlmToolCall("1", SEARCH_TOOLS, args("""{"query":"show_card"}"""))),
                            finishReason = FinishReason.TOOL_CALLS,
                        ),
                        Completion("First."),
                        Completion(
                            "",
                            toolCalls = listOf(LlmToolCall("2", "open_card", JsonObject())),
                            finishReason = FinishReason.TOOL_CALLS,
                        ),
                        Completion("Second."),
                        Completion("Third."),
                    ),
                )
            val complete: suspend (CompletionRequest) -> Completion = {
                requests += it
                script.removeFirst()
            }
            val events = mutableListOf<ToolCallEvent>()
            val runner = ToolChatRunner(complete, registry.select("read_file"), registry = registry)
            runner.run(listOf(LlmMessage.user("One"))) { events += it }
            assertEquals(listOf("show_card"), events.single().loaded)
            // The same runner keeps the loaded tool; open_card, called before it was advertised, is loaded too.
            runner.run(listOf(LlmMessage.user("Two"))) { events += it }
            assertEquals(listOf("open_card"), events.last().loaded)
            assertEquals(listOf("show_card", "open_card"), loadedTools(events))
            // A new runner for the next turn of the same conversation starts from the events of the earlier turns.
            ToolChatRunner(complete, registry.select("read_file"), registry = registry, preloaded = loadedTools(events))
                .run(listOf(LlmMessage.user("Three")))
            val lists = requests.map { request -> request.tools.map { it.name } }
            assertEquals(listOf("read_file", SEARCH_TOOLS), lists[0])
            assertEquals(listOf("read_file", SEARCH_TOOLS, "show_card"), lists[2])
            assertEquals(listOf("read_file", SEARCH_TOOLS, "show_card", "open_card"), lists[4])
            // Every list extends the one before it, and search_tools reads the same throughout.
            lists.zipWithNext().forEach { (a, b) -> assertEquals(a, b.take(a.size)) }
            assertEquals(1, requests.map { r -> r.tools.single { it.name == SEARCH_TOOLS } }.distinct().size)
            assertTrue(requests.all { it.cacheConversation })
        }

    @Test fun `a chat backend starts each turn with the tools earlier turns loaded`() =
        runBlockingWithTimeout {
            var sent: CompletionRequest? = null
            val backend =
                LlmChatBackend({
                    sent = it
                    Completion("Answer")
                }, registry.select("read_file"), "System", registry = registry)
            val loading = ToolCallEvent(SEARCH_TOOLS, JsonObject(), "Loaded", false, loaded = listOf("open_card"))
            backend.reply(
                listOf(
                    ChatMessage(ChatRole.USER, "Open it"),
                    ChatMessage(ChatRole.TOOL, "search_tools()", toolCall = loading),
                    ChatMessage(ChatRole.ASSISTANT, "Opened"),
                    ChatMessage(ChatRole.USER, "Again"),
                ),
            )
            assertEquals(listOf("read_file", SEARCH_TOOLS, "open_card"), sent!!.tools.map { it.name })
        }

    @Test fun `tools loaded by search cannot execute in the same batch`() =
        runBlockingWithTimeout {
            assertUnadvertisedBatch(
                listOf(
                    LlmToolCall("search", SEARCH_TOOLS, args("""{"query":"open_card"}""")),
                    LlmToolCall("early", "open_card", JsonObject()),
                ),
                failedCalls = 1,
            )
        }

    @Test fun `repeated early calls cannot execute until their schema is advertised`() =
        runBlockingWithTimeout {
            assertUnadvertisedBatch(
                listOf(
                    LlmToolCall("early1", "open_card", JsonObject()),
                    LlmToolCall("early2", "open_card", JsonObject()),
                ),
                failedCalls = 2,
            )
        }

    private suspend fun assertUnadvertisedBatch(
        batch: List<LlmToolCall>,
        failedCalls: Int,
    ) {
        val requests = mutableListOf<CompletionRequest>()
        val script =
            ArrayDeque(
                listOf(
                    Completion("", toolCalls = batch, finishReason = FinishReason.TOOL_CALLS),
                    Completion(
                        "",
                        toolCalls = listOf(LlmToolCall("retry", "open_card", JsonObject())),
                        finishReason = FinishReason.TOOL_CALLS,
                    ),
                    Completion("Done."),
                ),
            )
        val events = mutableListOf<ToolCallEvent>()
        ToolChatRunner({ request ->
            requests += request
            // No canvas mutation may occur until the completion receiving the schema has responded.
            if (requests.size <= 2) assertEquals(0, openCard.calls)
            script.removeFirst()
        }, emptyList(), registry = registry).run(listOf(LlmMessage.user("Open a card"))) { events += it }

        assertEquals(listOf(SEARCH_TOOLS), requests.first().tools.map { it.name })
        assertEquals(listOf(SEARCH_TOOLS, "open_card"), requests[1].tools.map { it.name })
        assertEquals(failedCalls, events.count { it.failed })
        assertTrue(events.filter { it.failed }.all { "not advertised" in it.result })
        assertEquals(1, openCard.calls)
        assertEquals("open_card ran", events.last().result)
    }
}
