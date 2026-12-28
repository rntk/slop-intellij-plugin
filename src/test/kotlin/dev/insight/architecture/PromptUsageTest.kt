package dev.insight.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Keeps every model request within the prompt pipelines, so that users can see and edit it. See `flows/prompts.md` for how
 * to declare a pipeline.
 */
class PromptUsageTest {
    private val sources: Map<String, String> by lazy {
        val root = File("src/main/kotlin/dev/insight")
        assertTrue("No sources at ${root.absolutePath}; run from the project directory", root.isDirectory)
        root
            .walk()
            .filter { it.extension == "kt" }
            .associate { it.relativeTo(root).invariantSeparatorsPath to codeOnly(it.readText()) }
            .toSortedMap()
    }

    @Test fun `features read prompt files through their parts only`() =
        assertOnly("Declare a PromptPart and read it from Prompts", Regex("""\bPromptTemplates\b"""), TEMPLATE_USERS)

    @Test fun `features do not pin the bundled prompts`() =
        assertOnly(
            "Take Prompts as a parameter; the bundled ones ignore the user's edits",
            Regex("""\bPrompts\s*\.\s*BUNDLED\b"""),
            BUNDLED_USERS,
        )

    @Test fun `every file that sends a model request takes its prompts from a pipeline`() {
        val bypassing =
            sources
                .filter { (path, code) -> path.substringBefore('/') !in INFRASTRUCTURE && REQUEST.containsMatchIn(code) }
                .filterNot { (_, code) -> PROMPTS.containsMatchIn(code) }
                .keys - REQUEST_HELPERS
        assertEquals("These files send model requests without Prompts", emptySet<String>(), bypassing)
    }

    /** `codeOnly` drops literal text, so a literal prompt leaves an empty argument. */
    @Test fun `system messages are not written in code`() {
        val inline = sources.filterValues { Regex("""\bLlmMessage\s*\.\s*system\(\s*\)""").containsMatchIn(it) }.keys
        assertEquals("Move these prompts to a PromptPart", emptySet<String>(), inline)
    }

    private fun assertOnly(
        advice: String,
        use: Regex,
        allowed: Set<String>,
    ) = assertEquals(
        advice,
        emptySet<String>(),
        sources
            .filter { (path, code) -> !path.startsWith("prompts/") && use.containsMatchIn(code) }
            .keys - allowed,
    )

    private companion object {
        val REQUEST = Regex("""\b(ToolChatRunner|LlmChatBackend|SubagentTool|CompletionRequest|DecisionRequest|completeJson)\(""")
        val PROMPTS = Regex("""\b(Prompts|TopicPrompts|PromptToolPolicy|PromptPipeline)\b""")

        /** Packages that define the request types and loops and are handed finished texts. */
        val INFRASTRUCTURE = setOf("agent", "llm", "decisions")

        /** Helpers whose callers pass texts that already come from a pipeline. */
        val REQUEST_HELPERS = setOf("chat/LlmChatBackend.kt", "review/ReviewSummaryPageReducer.kt")

        /** Highlights placeholders in the settings editor. */
        val TEMPLATE_USERS = setOf("settings/prompts/PromptTextField.kt")

        /** Hashes the default request, so that stored answers keep their keys. */
        val BUNDLED_USERS = setOf("canvas/SymbolSummaries.kt")
    }
}
