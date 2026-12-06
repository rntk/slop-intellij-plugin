package dev.insight.settings

import dev.insight.llm.LlmProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSettingsValidationTest {
    private val local = ModelDraft(id = "local", name = "Local", model = "m")

    private fun draft(
        llm: String = "4",
        decisions: String = "4",
        decisionsContext: String = "0",
        url: String = "",
        key: String = "",
        default: String = "local",
        models: List<ModelDraft> = listOf(local),
    ) = ChatSettingsDraft(llm, decisions, decisionsContext, url, key, default, models)

    @Test
    fun `valid defaults pass`() {
        assertEquals(emptyList<String>(), validateChatSettings(draft()))
    }

    @Test
    fun `limits must be positive and context non negative`() {
        val problems = validateChatSettings(draft(llm = "0", decisions = "abc", decisionsContext = "-1"))
        assertEquals(3, problems.size)
        assertTrue(problems.any { it.contains("LLM requests") })
        assertTrue(problems.any { it.contains("Decisions requests") })
        assertTrue(problems.any { it.contains("Context window") })
    }

    @Test
    fun `decisions url and key are validated as a pair`() {
        assertNull(decisionsPairError("", ""))
        assertNull(decisionsPairError("localhost:8000", "key"))
        assertNull(decisionsPairError("https://decisions.example", "key"))
        assertNotNull(decisionsPairError("http://remote.example", "key"))
        assertNull(decisionsPairError("http://remote.example", ""))
        // The key alone looks fine against the default endpoint and the URL alone looks fine without a key.
        assertTrue(validateChatSettings(draft(url = "http://remote.example", key = "secret")).any { "non-HTTPS" in it })
        assertNotNull(decisionsPairError("ftp://decisions.example", ""))
    }

    @Test
    fun `there must be a default model among the models`() {
        assertTrue(validateChatSettings(draft(models = emptyList())).single().contains("at least one model"))
        assertTrue(validateChatSettings(draft(default = "gone")).single().contains("default model"))
    }

    @Test
    fun `models need unique names`() {
        assertTrue(validateChatSettings(draft(models = listOf(local.copy(name = " ")))).single().contains("Name is required"))
        val twins = listOf(local, local.copy(id = "other", name = "local"))
        assertEquals(2, validateChatSettings(draft(models = twins)).count { "used by another model" in it })
    }

    @Test
    fun `the default model needs model endpoint and key while others may lack a key`() {
        val deepSeek = ModelDraft(id = "ds", name = "DeepSeek", provider = LlmProvider.DEEPSEEK, model = "chat")
        assertEquals(emptyList<String>(), validateChatSettings(draft(models = listOf(local, deepSeek))))
        val problems = validateChatSettings(draft(default = "ds", models = listOf(local, deepSeek.copy(model = ""))))
        assertTrue(problems.any { "DeepSeek: Model is required" in it })
        assertTrue(problems.any { "API key is required" in it })
        // A model ID is required of every cloud model, default or not.
        assertTrue(validateChatSettings(draft(models = listOf(local, deepSeek.copy(model = "")))).single().contains("Model is required"))
        val remote =
            ModelDraft(
                id = "o",
                name = "OpenAI",
                provider = LlmProvider.OPENAI,
                serverUrl = "http://remote.example",
                model = "m",
                apiKey = "k",
            )
        assertTrue(validateChatSettings(draft(default = "o", models = listOf(remote))).any { "non-HTTPS" in it })
        val badUrl = remote.copy(serverUrl = "ftp://x")
        assertEquals(1, validateChatSettings(draft(default = "o", models = listOf(badUrl))).size)
        assertEquals(1, validateChatSettings(draft(models = listOf(local, badUrl))).size)
    }

    @Test
    fun `numeric options are checked for every model`() {
        val bad =
            ModelDraft(
                id = "a",
                name = "Claude",
                provider = LlmProvider.ANTHROPIC,
                model = "c",
                contextWindowTokens = "5000",
                maxOutputTokens = "10000",
            )
        assertTrue(validateChatSettings(draft(models = listOf(local, bad))).single().contains("larger than max output tokens"))
        assertNotNull(providerTimeoutError("9"))
        assertNotNull(providerRetriesError("101"))
        assertNotNull(providerOutputError("-1"))
        assertNull(providerTimeoutError("10"))
        // Anthropic zero output means the provider default, which must still fit in the context window.
        assertNotNull(providerContextError(LlmProvider.ANTHROPIC, "9000", "0"))
        assertNull(providerContextError(LlmProvider.OPENAI, "9000", "0"))
    }
}
