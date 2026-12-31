package dev.insight.settings

import com.intellij.util.xmlb.XmlSerializer
import dev.insight.llm.LlmProvider
import org.jdom.Element
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSettingsTest {
    private fun legacyState(): ChatSettings.State {
        val legacy =
            Element("state")
                .addContent(Element("option").setAttribute("name", "serverUrl").setAttribute("value", "http://localhost:8080"))
                .addContent(Element("option").setAttribute("name", "model").setAttribute("value", "local-model"))
                .addContent(Element("option").setAttribute("name", "requestTimeoutSeconds").setAttribute("value", "300"))
        return XmlSerializer.deserialize(legacy, ChatSettings.State::class.java)
    }

    @Test
    fun `test legacy llama settings read as a model`() {
        val state = legacyState()
        assertEquals(LlmProvider.LLAMA_CPP, state.provider)
        assertEquals(listOf("legacy-llama_cpp"), state.models.map { it.id })
        assertEquals("http://localhost:8080", state.configuration().baseUrl)
        assertEquals("local-model", state.configuration().model)
        assertEquals(300, state.configuration().requestTimeoutSeconds)
        assertEquals("LLM server API key", state.defaultModel!!.credentialName)
        assertEquals(4, state.maxConcurrentLlmRequests)
        assertEquals(4, state.maxConcurrentDecisionRequests)
        assertEquals(0, state.configuration().contextWindowTokens)
        assertEquals(0, state.decisionsContextWindowTokens)
    }

    @Test
    fun `test legacy provider profiles migrate to models keeping the selected provider as default`() {
        val state = legacyState()
        state.provider = LlmProvider.OPENAI
        state.openAi.model = "cloud-model"
        state.openAi.serverUrl = "https://gateway.example/v1"
        state.openAi.contextWindowTokens = 128_000
        state.openAi.serviceTier = "flex"
        state.anthropic.model = "claude"
        // DeepSeek has no model and is not selected, so it was never set up.
        val before = state.models
        assertEquals(listOf(LlmProvider.LLAMA_CPP, LlmProvider.OPENAI, LlmProvider.ANTHROPIC), before.map { it.provider })
        assertEquals("cloud-model", state.configuration().model)
        assertEquals("OPENAI API key", state.defaultModel!!.credentialName)

        state.migrate()
        assertTrue(state.modelsMigrated)
        assertEquals(before.map { it.id }, state.models.map { it.id })
        assertEquals("legacy-openai", state.defaultModelId)
        val restored = XmlSerializer.deserialize(XmlSerializer.serialize(state), ChatSettings.State::class.java)
        assertEquals(state.models.map { it.configuration() }, restored.models.map { it.configuration() })
        assertEquals(state.configuration(), restored.configuration())
        assertEquals(128_000, restored.configuration().contextWindowTokens)
        assertEquals("flex", restored.configuration().serviceTier)
        assertEquals("ANTHROPIC API key", restored.model("legacy-anthropic")!!.credentialName)
    }

    @Test
    fun `test several models of one provider survive serialization and resolve by id`() {
        val state = ChatSettings.State()
        state.migrate()

        fun model(
            id: String,
            name: String,
            model: String,
        ) = ChatSettings.ModelState().apply {
            this.id = id
            this.name = name
            provider = LlmProvider.ANTHROPIC
            this.model = model
        }
        state.modelList = mutableListOf(model("a", "Fast", "claude-haiku"), model("b", "Deep", "claude-opus"))
        state.defaultModelId = "b"
        state.maxConcurrentLlmRequests = 3
        val restored = XmlSerializer.deserialize(XmlSerializer.serialize(state), ChatSettings.State::class.java)
        assertEquals(listOf("Fast", "Deep"), restored.models.map { it.label })
        assertEquals("claude-opus", restored.configuration().model)
        assertEquals("claude-haiku", restored.configuration("a").model)
        // An id no longer configured falls back to the default model.
        assertEquals("claude-opus", restored.configuration("gone").model)
        assertEquals("Model a API key", restored.model("a")!!.credentialName)
        assertEquals(3, restored.maxConcurrentLlmRequests)

        restored.modelList = mutableListOf()
        assertTrue(restored.models.isEmpty())
        assertNull(restored.defaultModel)
    }

    @Test
    fun `test nested model edits mark settings modified`() {
        val state = ChatSettings.State()
        state.migrate()
        val before = state.modificationCount
        state.modelList[0].model = "edited-model"
        assertTrue(state.modificationCount > before)
    }

    @Test
    fun `test a client snapshot keeps the options it was taken with`() {
        val settings = ChatSettings()
        settings.loadState(legacyState())
        val create = settings.clientSnapshot("legacy-llama_cpp")
        val invalid = settings.state.models.single()
        invalid.requestTimeoutSeconds = 1
        assertThrows(IllegalArgumentException::class.java) { settings.clientSnapshot("legacy-llama_cpp")() }
        create()
    }

    private fun model(
        id: String,
        credential: String = "",
    ) = ChatSettings.ModelState().also {
        it.id = id
        it.name = id
        it.credential = credential
    }

    @Test
    fun `test removing a model moves the default and frees an unshared credential`() {
        val state = ChatSettings.State()
        state.modelList = mutableListOf(model("a", "shared"), model("b", "shared"), model("c"))
        state.defaultModelId = "a"
        state.modelsMigrated = true

        assertEquals(ChatSettings.ModelRemoval.REMOVED to null, state.removeModel("a"))
        assertEquals(listOf("b", "c"), state.models.map { it.id })
        assertEquals("b", state.defaultModelId)

        assertEquals(ChatSettings.ModelRemoval.REMOVED to "shared", state.removeModel("b"))
        assertEquals("c", state.defaultModelId)
        assertEquals(ChatSettings.ModelRemoval.NOT_FOUND to null, state.removeModel("b"))
        assertEquals(ChatSettings.ModelRemoval.LAST_MODEL to null, state.removeModel("c"))
        assertEquals(listOf("c"), state.models.map { it.id })
    }

    @Test
    fun `test legacy provider fields are detected only after migration and cleared`() {
        val state = legacyState()
        assertFalse(state.hasLegacyProviderFields)
        state.migrate()
        assertTrue(state.hasLegacyProviderFields)
        val migrated = state.models.map { it.configuration() }

        state.clearLegacyProviderFields()
        assertFalse(state.hasLegacyProviderFields)
        assertEquals(migrated, state.models.map { it.configuration() })
    }
}
