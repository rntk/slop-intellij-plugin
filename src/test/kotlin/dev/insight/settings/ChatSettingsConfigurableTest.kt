package dev.insight.settings

import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.ui.DialogPanel
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.core.ApiRequestLimits
import dev.insight.decisions.DecisionBackend
import dev.insight.llm.LlmProvider
import dev.insight.settings.ChatSettings.Companion.GOOGLE_DECISIONS_CREDENTIAL
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.junit.Assert.assertThrows
import java.awt.Component
import java.awt.Container
import java.awt.event.KeyEvent
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPasswordField
import javax.swing.JTextField

@Suppress("ktlint:standard:function-naming")
class ChatSettingsConfigurableTest : BasePlatformTestCase() {
    private lateinit var settings: ChatSettings
    private lateinit var originalState: ChatSettings.State
    private val credentials = mutableSetOf<String>()
    private val originalKeys = mutableMapOf<String, String?>()
    private var originalDecisionsKey: String? = null
    private lateinit var configurable: ChatSettingsConfigurable
    private lateinit var panel: DialogPanel
    private val editor get() = configurable.modelEditor!!

    private fun model(
        id: String,
        name: String,
        provider: LlmProvider,
        model: String,
        url: String = "",
    ) = ChatSettings.ModelState().apply {
        this.id = id
        this.name = name
        this.provider = provider
        this.model = model
        serverUrl = url
    }

    private fun key(id: String) = settings.apiKey("Model $id API key")

    private fun remember(credential: String) {
        if (credentials.add(credential)) originalKeys[credential] = settings.apiKey(credential)
    }

    override fun setUp() {
        super.setUp()
        settings = ChatSettings.getInstance()
        originalState = settings.state
        originalDecisionsKey = settings.decisionsApiKey
        listOf("local", "cloud").forEach { remember("Model $it API key") }
        remember(GOOGLE_DECISIONS_CREDENTIAL)
        settings.loadState(
            ChatSettings.State().apply {
                modelList =
                    mutableListOf(
                        model("local", "Local", LlmProvider.LLAMA_CPP, "local-model", "http://localhost:8080"),
                        model("cloud", "Cloud", LlmProvider.OPENAI, "cloud-model"),
                    )
                defaultModelId = "local"
            },
        )
        settings.setApiKey("Model local API key", "local-key")
        settings.setApiKey("Model cloud API key", "cloud-key")
        settings.decisionsApiKey = null
        settings.setApiKey(GOOGLE_DECISIONS_CREDENTIAL, null)
        configurable = ChatSettingsConfigurable()
        panel = configurable.createComponent() as DialogPanel
        configurable.reset()
    }

    override fun tearDown() {
        try {
            configurable.disposeUIResources()
            settings.state.models.forEach { remember(it.credentialName) }
            settings.loadState(originalState)
            credentials.forEach { settings.setApiKey(it, originalKeys[it]) }
            settings.decisionsApiKey = originalDecisionsKey
        } finally {
            super.tearDown()
        }
    }

    private fun descendants(component: Component = panel): List<Component> =
        listOf(component) +
            (component as? Container)?.components.orEmpty().flatMap { descendants(it) }

    private fun concurrencyField(label: String) =
        descendants()
            .filterIsInstance<JLabel>()
            .single { it.text == label }
            .labelFor as JTextField

    // The Decisions group precedes the models, so its labels come first.
    private fun labeledField(label: String) =
        descendants()
            .filterIsInstance<JLabel>()
            .first { it.text == label }
            .labelFor as JTextField

    private fun show(name: String) = editor.select(editor.models.items.indexOfFirst { it.name == name })

    fun `test the stored models show with the default selected`() {
        assertEquals(listOf("Local", "Cloud"), editor.models.items.map { it.name })
        assertEquals("local", editor.defaultModelId)
        assertEquals("local-model", editor.model.text)
        assertEquals("local-key", String(editor.apiKey.password))
        show("Cloud")
        assertEquals(LlmProvider.OPENAI, editor.provider.selectedItem)
        assertEquals("cloud-key", String(editor.apiKey.password))
        assertFalse(configurable.isModified)
    }

    fun `test settings mnemonics point to their fields`() {
        val labels = descendants().filterIsInstance<JLabel>()
        val decisionsUrl = labels.first { it.text == "Server URL:" }
        assertEquals(KeyEvent.VK_U, decisionsUrl.displayedMnemonic)
        assertTrue(decisionsUrl.labelFor is JTextField)
        val modelName = labels.single { it.labelFor === editor.name }
        assertEquals(KeyEvent.VK_N, modelName.displayedMnemonic)
    }

    fun `test context windows validate reset and keep separate model drafts`() {
        val decisions = labeledField("Context window (tokens):")
        decisions.text = "8192"
        editor.contextWindow.text = "32768"
        show("Cloud")
        editor.contextWindow.text = "128000"
        show("Local")
        assertEquals("32768", editor.contextWindow.text)
        assertTrue(configurable.isModified)
        configurable.reset()
        assertEquals("0", decisions.text)
        assertEquals("0", editor.contextWindow.text)
        assertFalse(configurable.isModified)

        decisions.text = "8192"
        show("Cloud")
        editor.contextWindow.text = "10000"
        assertApplyRejected("larger than max output tokens")
        editor.contextWindow.text = "128000"
        show("Local")
        editor.contextWindow.text = "32768"
        configurable.apply()
        assertEquals(8192, settings.state.decisionsContextWindowTokens)
        assertEquals(32768, settings.state.configuration().contextWindowTokens)
        assertEquals(128000, settings.state.configuration("cloud").contextWindowTokens)
        assertEquals((32768 - 10000) * 4, configuredContextChars())
        runBlockingWithTimeout(ChatModelSelection("cloud")) {
            assertEquals((128000 - 10000) * 4, withContext(kotlinx.coroutines.Dispatchers.Default) { configuredContextChars() })
        }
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
        assertEquals("local-key", key("local"))
        assertFalse(configurable.isModified)

        key.text = ""
        configurable.apply()
        assertNull(settings.decisionsApiKey)
    }

    fun `test Google Decisions backend and credential can be applied and reset independently`() {
        val backend = descendants().filterIsInstance<JLabel>().single { it.text == "Backend:" }.labelFor as JComboBox<*>
        val googleKey = labeledField("Gemini API key:") as JPasswordField
        val systemOneKey = labeledField("API key:") as JPasswordField
        assertEquals(DecisionBackend.SYSTEM_ONE, backend.selectedItem)
        systemOneKey.text = "system-one-key"
        configurable.apply()

        backend.selectedItem = DecisionBackend.GEMINI_DECISION_2
        assertTrue(configurable.isModified)
        assertFalse(panel.validateAll().isEmpty())
        assertThrows(ConfigurationException::class.java) { configurable.apply() }
        assertEquals(DecisionBackend.SYSTEM_ONE, settings.state.decisionsBackend)
        googleKey.text = "gemini-key"
        configurable.reset()
        assertEquals(DecisionBackend.SYSTEM_ONE, backend.selectedItem)
        assertEquals("", String(googleKey.password))

        backend.selectedItem = DecisionBackend.GEMINI_DECISION_1
        googleKey.text = " gemini-key "
        assertTrue(panel.validateAll().isEmpty())
        configurable.apply()
        assertEquals(DecisionBackend.GEMINI_DECISION_1, settings.state.decisionsBackend)
        assertEquals("gemini-key", settings.apiKey(GOOGLE_DECISIONS_CREDENTIAL))
        assertEquals("system-one-key", settings.decisionsApiKey)
        assertFalse(configurable.isModified)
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
        runBlockingWithTimeout {
            for ((limiter, limit) in listOf(ApiRequestLimits.llm to 2, ApiRequestLimits.decisions to 7)) {
                val gate = CompletableDeferred<Unit>()
                var entered = 0
                val requests =
                    List(limit + 1) {
                        async(start = CoroutineStart.UNDISPATCHED) {
                            limiter.withPermit {
                                entered++
                                gate.await()
                            }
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
        editor.apiKey.text = "edited-key"
        assertTrue(configurable.isModified)
        assertEquals("local-key", key("local"))
        configurable.reset()
        assertEquals("local-key", String(editor.apiKey.password))
        assertFalse(configurable.isModified)
        editor.apiKey.text = "edited-key"
        configurable.apply()
        assertEquals("edited-key", key("local"))
        assertEquals("cloud-key", key("cloud"))
        assertFalse(configurable.isModified)
    }

    fun `test several models of one provider are added copied made default and removed`() {
        editor.add(LlmProvider.OPENAI)
        assertEquals("OpenAI", editor.name.text)
        editor.name.text = "Cloud mini"
        editor.model.text = "cloud-mini"
        editor.apiKey.text = "mini-key"
        editor.duplicate()
        assertEquals("Cloud mini copy", editor.name.text)
        assertEquals("mini-key", String(editor.apiKey.password))
        editor.model.text = "cloud-max"
        val copy =
            editor.models.items
                .last()
                .id
        editor.setDefault(copy)
        assertTrue(configurable.isModified)
        configurable.apply()
        val models = settings.state.models
        assertEquals(listOf("Local", "Cloud", "Cloud mini", "Cloud mini copy"), models.map { it.label })
        assertEquals(listOf("cloud-model", "cloud-mini", "cloud-max"), models.filter { it.provider == LlmProvider.OPENAI }.map { it.model })
        assertEquals(copy, settings.state.defaultModel!!.id)
        assertEquals("cloud-max", settings.state.configuration().model)
        models.forEach { remember(it.credentialName) }
        assertEquals("mini-key", key(models[2].id!!))
        assertEquals("mini-key", key(copy))
        assertFalse(configurable.isModified)

        show("Cloud mini copy")
        editor.remove()
        configurable.apply()
        assertEquals(3, settings.state.models.size)
        assertEquals("local", settings.state.defaultModel!!.id)
        assertNull(key(copy))
        assertEquals("mini-key", key(models[2].id!!))
    }

    fun `test the last model cannot be removed`() {
        editor.remove()
        editor.remove()
        assertEquals(1, editor.models.size)
    }

    fun `test the default model requires credentials model and secure URL while others may lack a key`() {
        show("Cloud")
        editor.apiKey.text = ""
        configurable.apply()
        assertNull(key("cloud"))
        editor.setDefault("cloud")
        assertApplyRejected("API key is required", localDefault = true, cloudKey = null)
        editor.apiKey.text = "cloud-key"
        editor.model.text = ""
        assertApplyRejected("Model is required", localDefault = true, cloudKey = null)
        configurable.reset()
        show("Local")
        editor.serverUrl.text = "http://remote.example"
        assertApplyRejected("non-HTTPS", cloudKey = null)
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
        val failing =
            ChatSettingsConfigurable { title, operation ->
                if (title == "Saving API keys" && failSave) throw IllegalStateException("Keychain locked")
                operation()
            }
        try {
            val ui = failing.createComponent() as DialogPanel
            failing.reset()
            val models = failing.modelEditor!!
            val concurrency =
                descendants(ui)
                    .filterIsInstance<JLabel>()
                    .single { it.text == "Max concurrent LLM requests:" }
                    .labelFor as JTextField

            models.model.text = "updated-local-model"
            concurrency.text = "9"
            models.apiKey.text = "updated-local-key"
            assertTrue(failing.isModified)

            try {
                failing.apply()
                fail("Expected ConfigurationException on credential write failure")
            } catch (expected: ConfigurationException) {
                assertTrue(expected.message!!.contains("Keychain locked"))
            }

            assertEquals("local-model", settings.state.configuration().model)
            assertEquals(4, settings.state.maxConcurrentLlmRequests)
            assertEquals("local-key", key("local"))
            assertTrue(failing.isModified)

            failSave = false
            failing.apply()
            assertEquals("updated-local-model", settings.state.configuration().model)
            assertEquals(9, settings.state.maxConcurrentLlmRequests)
            assertEquals("updated-local-key", key("local"))
            assertFalse(failing.isModified)
        } finally {
            failing.disposeUIResources()
        }
    }

    fun `test Apply rejects invalid edits without writing credentials or state`() {
        val cases =
            listOf<Pair<String, () -> Unit>>(
                "LLM requests" to {
                    concurrencyField("Max concurrent LLM requests:").text = "0"
                    editor.apiKey.text = "edited-key"
                },
                "non-HTTPS" to {
                    labeledField("Server URL:").text = "http://remote.example"
                    (labeledField("API key:") as JPasswordField).text = "decisions-key"
                },
                "Local" to { editor.serverUrl.text = "ftp://localhost" },
            )
        for ((expected, edit) in cases) {
            configurable.reset()
            show("Local")
            edit()
            editor.model.text = "edited-model"
            try {
                assertApplyRejected(expected)
            } catch (e: AssertionError) {
                throw AssertionError("case $expected: ${e.message}", e)
            }
        }
    }

    private fun assertApplyRejected(
        expected: String,
        localDefault: Boolean = true,
        cloudKey: String? = "cloud-key",
    ) {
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
        assertEquals(if (localDefault) "local" else "cloud", settings.state.defaultModel!!.id)
        assertEquals("local-model", settings.state.configuration("local").model)
        assertEquals("cloud-model", settings.state.configuration("cloud").model)
        assertEquals("local-key", key("local"))
        assertEquals(cloudKey, key("cloud"))
        assertNull(settings.decisionsApiKey)
        assertTrue(configurable.isModified)
    }
}
