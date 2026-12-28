package dev.insight.prompts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptCatalogTest {
    private fun part(
        id: String,
        resource: String = "project-chat.md",
        variables: List<PromptVariable> = emptyList(),
    ) = PromptPart(id, id, PromptRole.SYSTEM, resource, variables)

    private fun pipeline(
        id: String,
        vararg parts: PromptPart,
    ) = PromptPipeline(id, id, "Tests", "", PromptApi.LLM, parts.toList()) { PromptPreview(emptyList()) }

    private fun contributor(pipelines: () -> List<PromptPipeline>) =
        object : PromptContributor {
            override fun pipelines() = pipelines()
        }

    private val good = contributor { listOf(pipeline("a", part("shared"), part("own")), pipeline("b", part("shared"))) }

    @Test
    fun `lists pipelines in order and knows who shares a part`() {
        val catalog = PromptCatalog.of(listOf(good, contributor { listOf(pipeline("c", part("shared"))) }))
        assertEquals(listOf("a", "b", "c"), catalog.pipelines.map { it.id })
        assertEquals(listOf("a", "b", "c"), catalog.pipelinesUsing("shared").map { it.id })
        assertEquals(listOf("a"), catalog.pipelinesUsing("own").map { it.id })
        assertEquals("own", catalog.part("own")?.id)
        assertEquals(null, catalog.pipeline("d"))
    }

    @Test
    fun `a broken contributor contributes nothing and leaves the others alone`() {
        val broken =
            mapOf(
                "Prompt pipeline id 'a' is already in use" to contributor { listOf(pipeline("x", part("x")), pipeline("a", part("y"))) },
                "Prompt pipeline id 'x' is already in use" to contributor { listOf(pipeline("x", part("x")), pipeline("x", part("y"))) },
                "Prompt part id 'shared' of 'x' is already in use by a different part" to
                    contributor { listOf(pipeline("x", part("shared", "visual-code-assistant.md"))) },
                "Missing prompt template: none.md" to contributor { listOf(pipeline("x", part("x", "none.md"))) },
                "The default of prompt part 'x' is invalid: Unknown placeholder {{question}}" to
                    contributor { listOf(pipeline("x", part("x", "chat-question.md"))) },
                "The default of prompt part 'x' does not use [extra]" to
                    contributor { listOf(pipeline("x", part("x", variables = listOf(PromptVariable("extra", "", required = false))))) },
                "Prompt pipeline 'x' has no parts" to contributor { listOf(pipeline("x")) },
                "Prompt pipeline 'x' repeats a part" to contributor { listOf(pipeline("x", part("x"), part("x"))) },
                "Invalid prompt id 'X y': use lowercase words separated by dots or dashes" to
                    contributor { listOf(pipeline("X y", part("x"))) },
                "failed to initialize" to contributor { throw ExceptionInInitializerError("failed to initialize") },
            )
        for ((message, contributor) in broken) {
            val errors = mutableListOf<String?>()
            val last = contributor { listOf(pipeline("z", part("x"))) }
            val catalog = PromptCatalog.of(listOf(good, contributor, last)) { _, error -> errors += error.message }
            assertEquals(listOf(message), errors)
            assertEquals(message, listOf("a", "b", "z"), catalog.pipelines.map { it.id })
            val strict = assertThrows(IllegalStateException::class.java) { PromptCatalog.of(listOf(good, contributor)) }
            assertTrue(strict.message!!, strict.message!!.endsWith(message))
        }
    }
}
