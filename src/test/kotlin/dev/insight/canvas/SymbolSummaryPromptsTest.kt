package dev.insight.canvas

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.llm.CompletionRequest
import dev.insight.llm.FinishReason
import dev.insight.prompts.PromptCustomization
import dev.insight.settings.PromptSettings
import dev.insight.testing.runBlockingWithTimeout

@Suppress("ktlint:standard:function-naming")
class SymbolSummaryPromptsTest : BasePlatformTestCase() {
    override fun tearDown() {
        try {
            PromptSettings.getInstance().update { PromptCustomization.EMPTY }
        } finally {
            super.tearDown()
        }
    }

    fun `test edited prompts reach the request and have their own cached answers`() =
        runBlockingWithTimeout {
            val cache = project.service<SymbolSummaryCache>()
            val source = SymbolSummarySource("src/Prompted.kt", 0, 0, "prompted", "fun prompted() = 1")
            val requests = mutableListOf<CompletionRequest>()
            val complete: () -> CompletionFn = {
                { requests.add(it).let { Completion("Answer ${requests.size}", finishReason = FinishReason.COMPLETE) } }
            }
            assertEquals("Answer 1", cache.summarize(source, complete))

            PromptSettings.getInstance().update { it.withText(CanvasSummaryPrompts.INPUT, "Edited: {{input}}") }
            assertFalse(cache.checked(source.key))
            assertEquals("Answer 2", cache.summarize(source, complete))
            assertTrue(
                requests
                    .last()
                    .messages
                    .last()
                    .content
                    .startsWith("Edited: Kind: declaration"),
            )
            assertEquals("Answer 2", cache.peek(source.key))

            PromptSettings.getInstance().update { PromptCustomization.EMPTY }
            assertEquals("Answer 1", cache.summarize(source, complete))
            assertEquals(2, requests.size)
        }
}
