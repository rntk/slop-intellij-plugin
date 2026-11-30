package dev.insight.settings

import dev.insight.llm.LlmProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSettingsValidationTest {
    private fun draft(
        llm: String = "4", decisions: String = "4", decisionsContext: String = "0", url: String = "", key: String = "",
        selected: LlmProvider = LlmProvider.LLAMA_CPP, providers: Map<LlmProvider, ProviderDraft> = emptyMap(),
    ) = ChatSettingsDraft(llm, decisions, decisionsContext, url, key, selected,
        LlmProvider.entries.associateWith { providers[it] ?: ProviderDraft(model = "m", apiKey = "k") })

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
    fun `selected provider needs model endpoint and key while inactive ones only need valid numbers`() {
        val blankDeepSeek = ProviderDraft(model = "", apiKey = "")
        assertEquals(emptyList<String>(), validateChatSettings(draft(providers = mapOf(LlmProvider.DEEPSEEK to blankDeepSeek))))
        val problems = validateChatSettings(draft(selected = LlmProvider.DEEPSEEK, providers = mapOf(LlmProvider.DEEPSEEK to blankDeepSeek)))
        assertTrue(problems.any { "Model is required" in it })
        assertTrue(problems.any { "API key is required" in it })
        val remote = ProviderDraft(serverUrl = "http://remote.example", model = "m", apiKey = "k")
        assertTrue(validateChatSettings(draft(selected = LlmProvider.OPENAI, providers = mapOf(LlmProvider.OPENAI to remote))).any { "non-HTTPS" in it })
        val badUrl = ProviderDraft(serverUrl = "ftp://x", model = "m", apiKey = "k")
        assertEquals(1, validateChatSettings(draft(selected = LlmProvider.OPENAI, providers = mapOf(LlmProvider.OPENAI to badUrl))).size)
    }

    @Test
    fun `provider numeric options are checked for inactive providers too`() {
        val bad = ProviderDraft(contextWindowTokens = "5000", maxOutputTokens = "10000")
        assertTrue(validateChatSettings(draft(providers = mapOf(LlmProvider.ANTHROPIC to bad))).single().contains("larger than max output tokens"))
        assertNotNull(providerTimeoutError("9"))
        assertNotNull(providerRetriesError("101"))
        assertNotNull(providerOutputError("-1"))
        assertNull(providerTimeoutError("10"))
        // Anthropic zero output means the provider default, which must still fit in the context window.
        assertNotNull(providerContextError(LlmProvider.ANTHROPIC, "9000", "0"))
        assertNull(providerContextError(LlmProvider.OPENAI, "9000", "0"))
    }
}
