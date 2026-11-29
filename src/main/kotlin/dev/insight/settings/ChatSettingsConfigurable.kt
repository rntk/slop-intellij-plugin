package dev.insight.settings

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.layout.selectedValueIs
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.ide.progress.TaskCancellation
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import dev.insight.InsightBundle
import dev.insight.decisions.DEFAULT_DECISIONS_URL
import dev.insight.llm.LlmConfiguration
import dev.insight.llm.LlmProvider
import javax.swing.JPasswordField
import javax.swing.JTextField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

private val LOG = logger<ChatSettingsConfigurable>()

class ChatSettingsConfigurable internal constructor(
    private val runCredentialOperation: (String, () -> Unit) -> Unit,
) : BoundConfigurable(InsightBundle.message("configurable.insight.chat.display.name")) {
    constructor() : this(::withCredentialProgress)

    private val settings = ChatSettings.getInstance()
    private val storedApiKeys = mutableMapOf<LlmProvider, String>()
    private val apiKeys = mutableMapOf<LlmProvider, String>()
    private val apiKeyFields = mutableMapOf<LlmProvider, JPasswordField>()
    private var storedDecisionsApiKey = ""
    private var decisionsApiKey = ""
    private var decisionsApiKeyField: JPasswordField? = null
    private var credentialLoadError: String? = null

    override fun createPanel(): DialogPanel {
        storedApiKeys.clear()
        apiKeys.clear()
        apiKeyFields.clear()
        decisionsApiKeyField = null
        val state = settings.state
        // Load before exposing editable fields, but keep the credential store off the EDT.
        credentialLoadError = null
        try {
            runCredentialOperation("Loading API keys") {
                storedDecisionsApiKey = settings.decisionsApiKey.orEmpty()
                for (provider in LlmProvider.entries) {
                    storedApiKeys[provider] = settings.apiKey(provider).orEmpty()
                }
            }
        } catch (failure: Exception) {
            storedApiKeys.clear()
            storedDecisionsApiKey = ""
            val message = if (failure is ProcessCanceledException || failure is CancellationException) {
                LOG.info("API key loading was cancelled", failure)
                "API key loading was cancelled. Close and reopen settings to retry."
            } else {
                LOG.warn("Could not load API keys", failure)
                "Could not load API keys. Close and reopen settings to retry."
            }
            credentialLoadError = message
            return panel { row { label(message) } }
        }
        decisionsApiKey = storedDecisionsApiKey
        apiKeys.putAll(storedApiKeys)
        return panel {
            group("API Concurrency") {
                row("Max concurrent LLM requests:") {
                    intTextField(1..Int.MAX_VALUE)
                        .bindIntText({ state.maxConcurrentLlmRequests }, { state.maxConcurrentLlmRequests = it })
                        .comment("Shared by all providers, chats, and analyses across projects in this IDE. Individual jobs may use fewer requests.")
                        .validationOnApply {
                            if (it.text.toIntOrNull()?.let { value -> value > 0 } == true) null
                            else error("Concurrent request limit must be a positive integer")
                        }
                }
                row("Max concurrent Decisions requests:") {
                    intTextField(1..Int.MAX_VALUE)
                        .bindIntText({ state.maxConcurrentDecisionRequests }, { state.maxConcurrentDecisionRequests = it })
                        .comment("Separate limit for the Decisions API across projects. Changes apply immediately; running requests finish normally.")
                        .validationOnApply {
                            if (it.text.toIntOrNull()?.let { value -> value > 0 } == true) null
                            else error("Concurrent request limit must be a positive integer")
                        }
                }
            }
            group("Decisions API") {
                row("Context window (tokens):") {
                    intTextField(0..Int.MAX_VALUE)
                        .bindIntText({ state.decisionsContextWindowTokens }, { state.decisionsContextWindowTokens = it })
                        .validationOnApply {
                            if (it.text.toIntOrNull()?.let { value -> value >= 0 } == true) null
                            else error("Context window must be a non-negative integer")
                        }
                        .comment("Input limit supported by your server. 0 keeps existing budgets. Estimated at four serialized characters per token; the server enforces the actual limit. Applies to new jobs.")
                }
                row("Server URL:") {
                    textField()
                        .bindText({ state.decisionsUrl.orEmpty() }, { state.decisionsUrl = it.trim() })
                        .columns(COLUMNS_LARGE)
                        .comment("host:port or URL. Leave empty to use $DEFAULT_DECISIONS_URL.")
                        .validationOnApply { field ->
                            runCatching { ChatSettings.decisionsClient(field.text, null) }.exceptionOrNull()?.message?.let { error(it) }
                        }
                }
                row("API key:") {
                    decisionsApiKeyField = passwordField()
                        .bindText({ decisionsApiKey }, { decisionsApiKey = it })
                        .columns(COLUMNS_LARGE)
                        .comment("Optional for local servers. Stored in the IDE password safe.")
                        .validationOnApply { field ->
                            runCatching { ChatSettings.decisionsClient("", String(field.password)) }.exceptionOrNull()?.message?.let { error(it) }
                        }
                        .component
                }
            }
            lateinit var selection: ComboBox<LlmProvider>
            row("Current provider:") {
                selection = comboBox(LlmProvider.entries)
                    .bindItem({ state.provider }, { state.provider = it ?: LlmProvider.LLAMA_CPP })
                    .comment("Used by chat, entry point discovery, enrichment, and flow analysis. Each provider keeps its own settings.")
                    .component
            }
            for (provider in LlmProvider.entries) {
                val options = state.options(provider)
                lateinit var urlField: JTextField
                lateinit var outputTokensField: JTextField
                group(provider.displayName) {
                    row("Server URL:") {
                        urlField = textField()
                            .bindText({ options.serverUrl.orEmpty() }, { options.serverUrl = it.trim() })
                            .columns(COLUMNS_LARGE)
                            .comment("Leave empty to use ${provider.defaultBaseUrl}.")
                            .validationOnApply { field ->
                                if (selection.selectedItem != provider) null else {
                                    val failure = runCatching {
                                        LlmConfiguration(provider, serverUrl = field.text).endpoint
                                    }.exceptionOrNull()?.message
                                    failure?.let { error(it) }
                                }
                            }.component
                    }
                    row("Model:") {
                        textField()
                            .bindText({ options.model.orEmpty() }, { options.model = it.trim() })
                            .columns(COLUMNS_LARGE)
                            .comment(if (provider == LlmProvider.LLAMA_CPP) "Optional; uses the server's loaded model when empty." else "Enter the model ID supported by your provider.")
                            .validationOnApply {
                                if (selection.selectedItem == provider && provider != LlmProvider.LLAMA_CPP && it.text.isBlank())
                                    error("Model is required") else null
                            }
                    }
                    row("API key:") {
                        apiKeyFields[provider] = passwordField()
                            .bindText({ apiKeys.getValue(provider) }, { apiKeys[provider] = it })
                            .columns(COLUMNS_LARGE)
                            .comment((if (provider == LlmProvider.LLAMA_CPP) "Optional. " else "Required. ") +
                                "Stored in the IDE password safe; sent only over HTTPS or to localhost.")
                            .validationOnApply { field ->
                                if (selection.selectedItem != provider) null else {
                                    val failure = runCatching {
                                        LlmConfiguration(provider, serverUrl = urlField.text, model = "validation")
                                            .createClient(String(field.password))
                                    }.exceptionOrNull()?.message
                                    failure?.let { error(it) }
                                }
                            }
                            .component
                    }
                    row("Context window (tokens):") {
                        intTextField(0..Int.MAX_VALUE)
                            .bindIntText({ options.contextWindowTokens }, { options.contextWindowTokens = it })
                            .validationOnApply { field ->
                                val context = field.text.toIntOrNull()
                                val output = outputTokensField.text.toIntOrNull()?.let {
                                    if (it == 0 && provider == LlmProvider.ANTHROPIC) dev.insight.llm.DEFAULT_OUTPUT_TOKENS else it
                                }
                                if (context == null || context < 0) error("Context window must be a non-negative integer")
                                else if (output != null && context > 0 && context <= output)
                                    error("Context window must be larger than max output tokens") else null
                            }
                            .comment("Total input + output supported by this model/server. 0 keeps existing budgets. Input is estimated at four serialized characters per token; output tokens are reserved. Applies to new chats and jobs.")
                    }
                    row("Max output tokens:") {
                        outputTokensField = intTextField(0..Int.MAX_VALUE)
                            .bindIntText({ options.maxOutputTokens }, { options.maxOutputTokens = it })
                            .comment("Default for requests without an explicit token budget, including chat. 0 uses the provider default (10000 for Anthropic). Analysis requests keep their own budgets.").component
                    }
                    row("Request timeout (seconds):") {
                        intTextField(10..86400).bindIntText({ options.requestTimeoutSeconds }, { options.requestTimeoutSeconds = it })
                    }
                    row("Max retries:") {
                        intTextField(0..100).bindIntText({ options.maxRetries }, { options.maxRetries = it })
                    }
                    if (provider == LlmProvider.LLAMA_CPP || provider == LlmProvider.ANTHROPIC) {
                        row {
                            val caching = checkBox("Cache prompt").bindSelected({ options.cachePrompt }, { options.cachePrompt = it })
                            if (provider == LlmProvider.ANTHROPIC) caching.comment(
                                "Caches the system policy and tool definitions for five minutes. Cache writes and reads use Anthropic's cache pricing."
                            )
                        }
                    }
                    if (provider == LlmProvider.OPENAI || provider == LlmProvider.ANTHROPIC) {
                        row("Service tier:") {
                            comboBox(if (provider == LlmProvider.OPENAI) listOf("", "auto", "default", "flex", "priority")
                                else listOf("", "auto", "standard_only"))
                                .bindItem({ options.serviceTier.orEmpty() }, { options.serviceTier = it.orEmpty() })
                                .comment("Leave empty to use the provider default.")
                        }
                    }
                    if (provider == LlmProvider.OPENAI) {
                        row("Prompt cache key:") {
                            textField().bindText({ options.promptCacheKey.orEmpty() }, { options.promptCacheKey = it.trim() })
                                .columns(COLUMNS_LARGE).comment("Optional; groups requests that share a prompt prefix.")
                        }
                    }
                }.visibleIf(selection.selectedValueIs(provider))
            }
        }
    }

    override fun apply() {
        credentialLoadError?.let { throw ConfigurationException(it) }
        val keysToSave = apiKeyFields.mapValues { String(it.value.password).trim() }.filter { (provider, key) ->
            key != storedApiKeys[provider]
        }
        val decisionsKey = decisionsApiKeyField?.let { String(it.password).trim() } ?: decisionsApiKey.trim()
        val saveDecisionsKey = decisionsKey != storedDecisionsApiKey
        val savedKeys = mutableMapOf<LlmProvider, String>()
        var savedDecisionsKey = false
        try {
            if (keysToSave.isNotEmpty() || saveDecisionsKey) {
                runCredentialOperation("Saving API keys") {
                    keysToSave.forEach { (provider, key) ->
                        settings.setApiKey(provider, key)
                        savedKeys[provider] = key
                    }
                    if (saveDecisionsKey) {
                        settings.decisionsApiKey = decisionsKey
                        savedDecisionsKey = true
                    }
                }
            }
        } catch (failure: Exception) {
            // Keep controls modified for retry, tracking writes that succeeded before committing non-secret state.
            storedApiKeys.putAll(savedKeys)
            if (savedDecisionsKey) storedDecisionsApiKey = decisionsKey
            apiKeys.clear()
            apiKeys.putAll(storedApiKeys)
            decisionsApiKey = storedDecisionsApiKey
            if (failure is ProcessCanceledException) throw failure
            if (failure is CancellationException) throw failure
            throw ConfigurationException("Could not save API keys: ${failure.message ?: failure.javaClass.simpleName}")
        }
        storedApiKeys.putAll(savedKeys)
        if (savedDecisionsKey) storedDecisionsApiKey = decisionsKey
        super.apply()
        apiKeys.replaceAll { _, value -> value.trim() }
        decisionsApiKey = decisionsKey
        settings.updateRequestLimits()
    }

    // Don't keep plaintext keys around after the dialog closes.
    override fun disposeUIResources() {
        super.disposeUIResources()
        storedApiKeys.clear()
        apiKeys.clear()
        apiKeyFields.clear()
        storedDecisionsApiKey = ""
        decisionsApiKey = ""
        decisionsApiKeyField = null
        credentialLoadError = null
    }
}

internal fun withCredentialProgress(title: String, operation: () -> Unit) {
    runWithModalProgressBlocking(ModalTaskOwner.guess(), title, TaskCancellation.cancellable()) {
        withContext(Dispatchers.IO) { operation() }
    }
}
