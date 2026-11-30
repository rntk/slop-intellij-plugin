package dev.insight.settings

import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.ui.DialogPanel
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.llm.LlmProvider
import dev.insight.core.ApiRequestLimits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.awt.Component
import java.awt.Container
import javax.swing.JComboBox
import javax.swing.JPasswordField
import javax.swing.JLabel
import javax.swing.JTextField

class ChatSettingsConfigurableTest : BasePlatformTestCase() {
    private lateinit var settings: ChatSettings
    private lateinit var originalState: ChatSettings.State
    private lateinit var originalKeys: Map<LlmProvider, String?>
    private var originalDecisionsKey: String? = null
    private lateinit var configurable: ChatSettingsConfigurable
    private lateinit var panel: DialogPanel

    override fun setUp() {
        super.setUp()
        settings = ChatSettings.getInstance()
        originalState = settings.state
        originalKeys = LlmProvider.entries.associateWith(settings::apiKey)
        originalDecisionsKey = settings.decisionsApiKey
        settings.loadState(ChatSettings.State().apply {
            serverUrl = "http://localhost:8080"
            model = "local-model"
            openAi.model = "cloud-model"
        })
        for (provider in LlmProvider.entries) settings.setApiKey(provider, null)
        settings.setApiKey(LlmProvider.LLAMA_CPP, "local-key")
        settings.setApiKey(LlmProvider.OPENAI, "cloud-key")
        settings.decisionsApiKey = null
        configurable = ChatSettingsConfigurable()
        panel = configurable.createComponent() as DialogPanel
        configurable.reset()
    }

    override fun tearDown() {
        try {
            configurable.disposeUIResources()
            settings.loadState(originalState)
            originalKeys.forEach { (provider, key) -> settings.setApiKey(provider, key) }
            settings.decisionsApiKey = originalDecisionsKey
        } finally { super.tearDown() }
    }

    private fun descendants(component: Component = panel): List<Component> = listOf(component) +
        (component as? Container)?.components.orEmpty().flatMap { descendants(it) }

    private fun providerChoice() = descendants().filterIsInstance<JComboBox<*>>()
        .single { it.getItemAt(0) is LlmProvider }

    private fun field(value: String) = descendants().filterIsInstance<JTextField>().single { it.text == value }

    private fun concurrencyField(label: String) = descendants().filterIsInstance<JLabel>()
        .single { it.text == label }.labelFor as JTextField

    // The Decisions group precedes the provider groups, so its "API key:" label comes first.
    private fun labeledField(label: String) = descendants().filterIsInstance<JLabel>()
        .first { it.text == label }.labelFor as JTextField

    fun `test context windows validate reset and keep separate provider drafts`() {
        val windows = descendants().filterIsInstance<JLabel>().filter { it.text == "Context window (tokens):" }
            .map { it.labelFor as JTextField }
        val decisions = windows.first()
        val local = windows[1]
        val openAi = windows[2]
        decisions.text = "8192"
        local.text = "32768"
        providerChoice().selectedItem = LlmProvider.OPENAI
        openAi.text = "128000"
        assertTrue(configurable.isModified)
        configurable.reset()
        assertTrue(windows.all { it.text == "0" })
        assertFalse(configurable.isModified)

        decisions.text = "-1"
        assertFalse(panel.validateAll().isEmpty())
        decisions.text = "8192"
        local.text = "10000"
        assertTrue(panel.validateAll().any { it.message.contains("larger than max output tokens") })
        local.text = "32768"
        providerChoice().selectedItem = LlmProvider.OPENAI
        openAi.text = "128000"
        assertTrue(panel.validateAll().isEmpty())
        configurable.apply()
        assertEquals(8192, settings.state.decisionsContextWindowTokens)
        assertEquals(32768, settings.state.contextWindowTokens)
        assertEquals(128000, settings.state.openAi.contextWindowTokens)
        assertEquals((128000 - 10000) * 4, configuredContextChars())
        assertFalse(configurable.isModified)
    }

    fun `test Decisions URL and key validate and participate in Apply and Reset`() {
        val url = labeledField("Server URL:")
        val key = labeledField("API key:") as JPasswordField
        assertEquals("", url.text)
        assertEquals("", String(key.password))
        url.text = "https://decisions.example"
        key.text = "decisions-key"
        assertTrue(configurable.isModified)
        configurable.reset()
        assertEquals("", url.text)
        assertEquals("", String(key.password))
        assertFalse(configurable.isModified)

        url.text = "ftp://decisions.example"
        assertFalse(panel.validateAll().isEmpty())
        url.text = "https://decisions.example"
        key.text = "decisions-key"
        assertTrue(panel.validateAll().isEmpty())
        configurable.apply()
        assertEquals("https://decisions.example", settings.state.decisionsUrl)
        assertEquals("decisions-key", settings.decisionsApiKey)
        assertEquals("local-key", settings.apiKey(LlmProvider.LLAMA_CPP))
        assertFalse(configurable.isModified)

        key.text = ""
        configurable.apply()
        assertNull(settings.decisionsApiKey)
    }

    fun `test concurrency limits validate and participate in Apply and Reset`() {
        val llm = concurrencyField("Max concurrent LLM requests:")
        val decisions = concurrencyField("Max concurrent Decisions requests:")
        llm.text = "2"
        decisions.text = "7"
        assertTrue(configurable.isModified)
        assertEquals(4, settings.state.maxConcurrentLlmRequests)
        configurable.reset()
        assertEquals("4", llm.text)
        assertEquals("4", decisions.text)
        assertFalse(configurable.isModified)

        llm.text = "0"
        decisions.text = "-1"
        assertFalse(panel.validateAll().isEmpty())
        llm.text = "2"
        decisions.text = "7"
        assertTrue(panel.validateAll().isEmpty())
        configurable.apply()
        assertEquals(2, settings.state.maxConcurrentLlmRequests)
        assertEquals(7, settings.state.maxConcurrentDecisionRequests)
        assertFalse(configurable.isModified)
        runBlocking {
            for ((limiter, limit) in listOf(ApiRequestLimits.llm to 2, ApiRequestLimits.decisions to 7)) {
                val gate = CompletableDeferred<Unit>()
                var entered = 0
                val requests = List(limit + 1) {
                    async(start = CoroutineStart.UNDISPATCHED) {
                        limiter.withPermit { entered++; gate.await() }
                    }
                }
                assertEquals(limit, entered)
                gate.complete(Unit)
                requests.forEach { it.await() }
            }
        }
    }

    fun `test credentials participate in Apply Reset and modification tracking`() {
        assertFalse(configurable.isModified)
        val key = field("local-key") as JPasswordField
        key.text = "edited-key"
        assertTrue(configurable.isModified)
        assertEquals("local-key", settings.apiKey(LlmProvider.LLAMA_CPP))
        configurable.reset()
        assertEquals("local-key", String(key.password))
        assertFalse(configurable.isModified)
        key.text = "edited-key"
        configurable.apply()
        assertEquals("edited-key", settings.apiKey(LlmProvider.LLAMA_CPP))
        assertEquals("cloud-key", settings.apiKey(LlmProvider.OPENAI))
        assertFalse(configurable.isModified)
    }

    fun `test switching providers keeps draft values and applies the chosen profile`() {
        val localModel = field("local-model")
        localModel.text = "edited-local"
        providerChoice().selectedItem = LlmProvider.OPENAI
        val cloudModel = field("cloud-model")
        cloudModel.text = "edited-cloud"
        field("cloud-key").text = "edited-cloud-key"
        providerChoice().selectedItem = LlmProvider.LLAMA_CPP
        assertEquals("edited-local", localModel.text)
        assertEquals(LlmProvider.LLAMA_CPP, settings.state.provider)
        providerChoice().selectedItem = LlmProvider.OPENAI
        assertEquals("edited-cloud", cloudModel.text)
        assertTrue(panel.validateAll().isEmpty())
        configurable.apply()
        assertEquals(LlmProvider.OPENAI, settings.state.provider)
        assertEquals("edited-cloud", settings.state.configuration().model)
        assertEquals("edited-local", settings.state.model)
        assertEquals("edited-cloud-key", settings.apiKey(LlmProvider.OPENAI))
    }

    fun `test active provider requires credentials model and secure URL while inactive profiles do not`() {
        assertTrue(panel.validateAll().isEmpty())
        providerChoice().selectedItem = LlmProvider.DEEPSEEK
        assertTrue(panel.validateAll().any { "Model is required" in it.message })
        assertTrue(panel.validateAll().any { "API key is required" in it.message })
        providerChoice().selectedItem = LlmProvider.OPENAI
        assertTrue(panel.validateAll().isEmpty())
        providerChoice().selectedItem = LlmProvider.LLAMA_CPP
        field("http://localhost:8080").text = "http://remote.example"
        assertTrue(panel.validateAll().any { "non-HTTPS" in it.message })
        configurable.reset()
        assertTrue(panel.validateAll().isEmpty())
    }

    fun `test cancelling credential loading shows fallback panel and blocks apply`() {
        val cancelled = ChatSettingsConfigurable { _, _ -> throw ProcessCanceledException() }
        try {
            val fallback = cancelled.createComponent() as DialogPanel
            cancelled.reset()
            assertTrue(descendants(fallback).filterIsInstance<JLabel>().any { "cancelled" in it.text.lowercase() })
            assertFalse(cancelled.isModified)
            try {
                cancelled.apply()
                fail("Expected ConfigurationException when credential loading was cancelled")
            } catch (expected: ConfigurationException) {
                assertTrue(expected.message!!.lowercase().contains("cancelled"))
            }
        } finally {
            cancelled.disposeUIResources()
        }
    }

    fun `test failed credential save keeps non-secret state unchanged and preserves edits for retry`() {
        var failSave = true
        val failing = ChatSettingsConfigurable { title, operation ->
            if (title == "Saving API keys" && failSave) throw IllegalStateException("Keychain locked")
            operation()
        }
        try {
            val ui = failing.createComponent() as DialogPanel
            failing.reset()
            val modelField = descendants(ui).filterIsInstance<JTextField>().single { it.text == "local-model" }
            val concurrency = descendants(ui).filterIsInstance<JLabel>()
                .single { it.text == "Max concurrent LLM requests:" }.labelFor as JTextField
            val keyField = descendants(ui).filterIsInstance<JTextField>().single { it.text == "local-key" } as JPasswordField

            modelField.text = "updated-local-model"
            concurrency.text = "9"
            keyField.text = "updated-local-key"
            assertTrue(failing.isModified)

            try {
                failing.apply()
                fail("Expected ConfigurationException on credential write failure")
            } catch (expected: ConfigurationException) {
                assertTrue(expected.message!!.contains("Keychain locked"))
            }

            assertEquals("local-model", settings.state.model)
            assertEquals(4, settings.state.maxConcurrentLlmRequests)
            assertEquals("local-key", settings.apiKey(LlmProvider.LLAMA_CPP))
            assertTrue(failing.isModified)

            failSave = false
            failing.apply()
            assertEquals("updated-local-model", settings.state.model)
            assertEquals(9, settings.state.maxConcurrentLlmRequests)
            assertEquals("updated-local-key", settings.apiKey(LlmProvider.LLAMA_CPP))
            assertFalse(failing.isModified)
        } finally {
            failing.disposeUIResources()
        }
    }

    private fun assertApplyRejected(expected: String) {
        try {
            configurable.apply()
            fail("Expected ConfigurationException containing '$expected'")
        } catch (e: ConfigurationException) {
            assertTrue(e.message!!, e.message!!.contains(expected))
        }
        // Nothing was committed: state, credentials and modification tracking are unchanged.
        assertEquals(4, settings.state.maxConcurrentLlmRequests)
        assertEquals(4, settings.state.maxConcurrentDecisionRequests)
        assertEquals("", settings.state.decisionsUrl.orEmpty())
        assertEquals("local-model", settings.state.model)
        assertEquals("local-key", settings.apiKey(LlmProvider.LLAMA_CPP))
        assertEquals("cloud-key", settings.apiKey(LlmProvider.OPENAI))
        assertNull(settings.decisionsApiKey)
        assertTrue(configurable.isModified)
    }

    fun `test Apply rejects invalid limits without writing credentials or state`() {
        concurrencyField("Max concurrent LLM requests:").text = "0"
        field("local-key").text = "edited-key"
        field("local-model").text = "edited-model"
        assertApplyRejected("LLM requests")
    }

    fun `test Apply rejects an active provider without model and keeps previous configuration`() {
        providerChoice().selectedItem = LlmProvider.DEEPSEEK
        field("local-model").text = "edited-model"
        assertApplyRejected("Model is required")
        assertEquals(LlmProvider.LLAMA_CPP, settings.state.provider)
        assertNull(settings.apiKey(LlmProvider.DEEPSEEK))
    }

    fun `test Apply rejects a Decisions key paired with a non secure URL`() {
        labeledField("Server URL:").text = "http://remote.example"
        (labeledField("API key:") as JPasswordField).text = "decisions-key"
        field("local-model").text = "edited-model"
        assertApplyRejected("non-HTTPS")
    }

    fun `test Apply rejects an invalid provider endpoint`() {
        field("http://localhost:8080").text = "ftp://localhost"
        field("local-model").text = "edited-model"
        assertApplyRejected("llama.cpp")
    }
}
