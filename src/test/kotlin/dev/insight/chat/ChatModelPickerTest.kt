package dev.insight.chat

import dev.insight.llm.LlmProvider
import dev.insight.settings.ChatSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatModelPickerTest {
    private val state =
        ChatSettings.State().apply {
            modelList =
                mutableListOf("a" to "Fast", "b" to "Deep")
                    .map { (id, name) ->
                        ChatSettings.ModelState().apply {
                            this.id = id
                            this.name = name
                            provider = LlmProvider.ANTHROPIC
                            model = id
                        }
                    }.toMutableList()
            defaultModelId = "b"
        }

    @Test
    fun `choices offer the default every model and the settings`() {
        val choices = chatModelChoices(state, null)
        assertEquals(listOf("Default (Deep)", "Fast", "Deep", "Configure models…"), choices.map { it.label })
        assertEquals(listOf(true, false, false, false), choices.map { it.selected })
        assertEquals(listOf(false, false, false, true), choices.map { it.opensSettings })
    }

    @Test
    fun `an explicit model is checked and a removed one falls back to the default`() {
        assertEquals(listOf(false, true, false, false), chatModelChoices(state, "a").map { it.selected })
        assertEquals(listOf(true, false, false, false), chatModelChoices(state, "gone").map { it.selected })
    }

    @Test
    fun `a follow label names the null choice and only configured ids count`() {
        val choices = chatModelChoices(state, null, followLabel = "Same as orchestrator")
        assertEquals(listOf("Same as orchestrator", "Fast", "Deep", "Configure models…"), choices.map { it.label })
        assertEquals("a", configuredModelId(state, "a"))
        assertEquals(null, configuredModelId(state, "gone"))
        assertEquals(null, configuredModelId(state, null))
    }

    @Test
    fun `replies are headed by the model that wrote them`() {
        assertEquals("Insight", chatReplyLabel(null))
        assertEquals("Insight · Fast", chatReplyLabel("Fast"))
    }
}
