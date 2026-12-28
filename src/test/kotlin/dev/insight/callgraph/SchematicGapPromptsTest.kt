package dev.insight.callgraph

import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.llm.FinishReason
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.Prompts
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SchematicGapPromptsTest {
    @Test
    fun `edits and disabled tools reach the request`() =
        runBlockingWithTimeout {
            val pipeline = SchematicGapPrompts.PIPELINE
            val prompts =
                Prompts(
                    PromptCustomization.EMPTY
                        .withText(SchematicGapPrompts.SYSTEM, "Rules")
                        .withText(SchematicGapPrompts.INPUT, "Explain: {{input}}")
                        .withToolEnabled(pipeline, pipeline.tools.single { it.name == "search_file" }, false),
                )
            val requests = mutableListOf<CompletionRequest>()
            SchematicGapWorkflow(prompts = prompts) { request ->
                requests.add(request)
                Completion("Sets x.", finishReason = FinishReason.COMPLETE)
            }.summarize(GapSource("a.kt", listOf("val x = 1"), "facts"), GapUnit(0, 0))
            val request = requests.single()
            assertEquals("Rules", request.messages.first().content)
            assertTrue(
                request.messages
                    .last()
                    .content
                    .startsWith("Explain: <target file=\"a.kt\""),
            )
            assertEquals(listOf("read_file"), request.tools.map { it.name })
        }
}
