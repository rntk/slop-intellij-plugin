package dev.insight.agent

import com.google.gson.JsonObject
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptPreview
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptToolPolicy
import dev.insight.prompts.Prompts
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class PromptToolsTest {
    private val names = listOf("read", "find", "finish")
    private val tools = names.map { name -> objectTool(name, "Default $name.", JsonObject()) { "$name ran" } }
    private val undeclared = objectTool("extra", "Extra.", JsonObject()) { "extra ran" }
    private val pipeline =
        PromptPipeline(
            "test",
            "Test",
            "Tests",
            "",
            PromptApi.LLM,
            listOf(PromptPart("test.system", "System", PromptRole.SYSTEM, "project-chat.md")),
            tools.map { it.definition }.asPromptTools(required = setOf("finish")),
        ) { PromptPreview(emptyList()) }

    private fun tool(name: String) = pipeline.tools.single { it.name == name }

    private val policy =
        Prompts(
            PromptCustomization.EMPTY
                .withToolEnabled(pipeline, tool("read"), false)
                .withToolDescription(pipeline, tool("find"), "Edited."),
        ).tools(pipeline)

    @Test
    fun `declares tools from their definitions`() {
        assertEquals(names.map { "Default $it." }, pipeline.tools.map { it.description })
        assertEquals(listOf("finish"), pipeline.tools.filter { it.required }.map { it.name })
        assertThrows(IllegalArgumentException::class.java) { listOf(undeclared.definition).asPromptTools(setOf("missing")) }
        val search = ToolSet(emptyList(), ToolRegistry().register("extra", undeclared)).definitions.single()
        assertThrows(IllegalArgumentException::class.java) { search.asPromptTool() }
    }

    @Test
    fun `a list keeps its order and passes undeclared tools through`() =
        runBlockingWithTimeout {
            val applied = policy.applyTo(listOf(undeclared) + tools)
            assertEquals(listOf("extra", "find", "finish"), applied.map { it.definition.name })
            assertSame(undeclared, applied[0])
            assertSame(tools[2], applied[2])
            assertEquals(tools[1].definition.copy(description = "Edited."), applied[1].definition)
            assertSame("The definition is stable", applied[1].definition, applied[1].definition)
            assertEquals("find ran", applied[1].call(JsonObject()))
        }

    @Test
    fun `a registry keeps topics and never offers disabled tools`() {
        val registry = ToolRegistry().register("reading", tools[0]).register("searching", tools[1], undeclared).register("ending", tools[2])
        val applied = policy.applyTo(registry)
        assertEquals(listOf("find", "extra", "finish"), applied.tools.map { it.definition.name })
        assertEquals(listOf("searching", "ending"), applied.topics())
        assertEquals(listOf("find"), applied.search("edited").map { it.definition.name })
        val set = ToolSet(emptyList(), applied, preloaded = listOf("read", "find"))
        assertEquals(setOf(SEARCH_TOOLS, "find"), set.names)
    }

    @Test
    fun `without customizations nothing is copied`() {
        val registry = ToolRegistry().register("all", tools)
        val default = Prompts.BUNDLED.tools(pipeline)
        assertSame(PromptToolPolicy.DEFAULT, default)
        assertSame(tools, default.applyTo(tools))
        assertSame(registry, default.applyTo(registry))
    }

    @Test
    fun `a subagent takes its prompts and tools from the caller`() =
        runBlockingWithTimeout {
            val requests = mutableListOf<dev.insight.llm.CompletionRequest>()
            SubagentTool(
                { request ->
                    requests += request
                    dev.insight.llm.Completion("Done")
                },
                tools,
                registry = ToolRegistry().register("extra", undeclared),
                systemPrompt = "Edited system",
                toolPolicy = policy,
                userPrompt = { "Task: $it" },
            ).call(JsonObject().apply { addProperty("task", "Look") })
            val request = requests.single()
            assertEquals(listOf("Edited system", "Task: Look"), request.messages.map { it.content })
            assertEquals(listOf("find", "finish", SEARCH_TOOLS), request.tools.map { it.name })
        }
}
