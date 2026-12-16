package dev.insight.settings

import com.intellij.BundleBase
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.util.text.TextWithMnemonic
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.ide.progress.TaskCancellation
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.layout.selectedValueMatches
import com.intellij.util.ui.DialogUtil
import dev.insight.InsightBundle
import dev.insight.decisions.DEFAULT_DECISIONS_URL
import dev.insight.decisions.DecisionBackend
import dev.insight.settings.ChatSettings.Companion.GOOGLE_DECISIONS_CREDENTIAL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.swing.AbstractButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPasswordField
import javax.swing.JTextField

private val LOG = logger<ChatSettingsConfigurable>()

internal fun settingsMnemonicLabel(
    text: String,
    field: JComponent? = null,
): JLabel {
    val label = TextWithMnemonic.parse(text)
    return JLabel(label.text).apply {
        displayedMnemonic = label.mnemonicCode
        displayedMnemonicIndex = label.mnemonicIndex
        labelFor = field
    }
}

internal fun AbstractButton.registerSettingsMnemonic() {
    DialogUtil.setTextWithMnemonic(this, BundleBase.replaceMnemonicAmpersand(text))
}

class ChatSettingsConfigurable internal constructor(
    private val runCredentialOperation: (String, () -> Unit) -> Unit,
) : BoundConfigurable(InsightBundle.message("configurable.insight.chat.display.name")) {
    constructor() : this(::withCredentialProgress)

    private val settings = ChatSettings.getInstance()

    /** API keys as stored, by password-safe entry. */
    private val storedApiKeys = mutableMapOf<String, String>()
    private var storedDecisionsApiKey = ""
    private var decisionsApiKey = ""
    private var decisionsApiKeyField: JPasswordField? = null
    private var googleDecisionsApiKeyField: JPasswordField? = null
    private var decisionsBackendField: JComboBox<DecisionBackend>? = null
    private var credentialLoadError: String? = null

    // Components are read on Apply: DialogPanel.apply() does not run validationOnApply callbacks.
    private var llmLimitField: JTextField? = null
    private var decisionsLimitField: JTextField? = null
    private var decisionsContextField: JTextField? = null
    private var decisionsUrlField: JTextField? = null

    /** The models being edited; null before the panel exists or when keys could not be loaded. */
    internal var modelEditor: ModelListEditor? = null
        private set

    private fun clearFields() {
        decisionsApiKeyField = null
        googleDecisionsApiKeyField = null
        decisionsBackendField = null
        decisionsUrlField = null
        llmLimitField = null
        decisionsLimitField = null
        decisionsContextField = null
        modelEditor = null
    }

    override fun createPanel(): DialogPanel {
        storedApiKeys.clear()
        clearFields()
        val state = settings.state
        // Load before exposing editable fields, but keep the credential store off the EDT.
        credentialLoadError = null
        try {
            runCredentialOperation(InsightBundle.message("settings.keys.loading")) {
                storedDecisionsApiKey = settings.decisionsApiKey.orEmpty()
                storedApiKeys[GOOGLE_DECISIONS_CREDENTIAL] = settings.apiKey(GOOGLE_DECISIONS_CREDENTIAL).orEmpty()
                for (model in state.models) storedApiKeys[model.credentialName] = settings.apiKey(model).orEmpty()
            }
        } catch (failure: Exception) {
            storedApiKeys.clear()
            storedDecisionsApiKey = ""
            val message =
                if (failure is ProcessCanceledException || failure is CancellationException) {
                    LOG.info("API key loading was cancelled", failure)
                    InsightBundle.message("settings.keys.load.cancelled")
                } else {
                    LOG.warn("Could not load API keys", failure)
                    InsightBundle.message("settings.keys.load.failed")
                }
            credentialLoadError = message
            return panel { row { label(message) } }
        }
        decisionsApiKey = storedDecisionsApiKey
        val editor = ModelListEditor().also { modelEditor = it }
        editor.reset(storedModels(), storedDefaultId())
        return panel {
            group(InsightBundle.message("settings.group.concurrency")) {
                row(settingsMnemonicLabel(InsightBundle.message("settings.concurrency.llm"))) {
                    llmLimitField =
                        intTextField(1..Int.MAX_VALUE)
                            .bindIntText({ state.maxConcurrentLlmRequests }, { state.maxConcurrentLlmRequests = it })
                            .comment(InsightBundle.message("settings.concurrency.llm.comment"))
                            .validationOnApply { concurrencyLimitError(it.text)?.let { message -> error(message) } }
                            .component
                }
                row(settingsMnemonicLabel(InsightBundle.message("settings.concurrency.decisions"))) {
                    decisionsLimitField =
                        intTextField(1..Int.MAX_VALUE)
                            .bindIntText({ state.maxConcurrentDecisionRequests }, { state.maxConcurrentDecisionRequests = it })
                            .comment(InsightBundle.message("settings.concurrency.decisions.comment"))
                            .validationOnApply { concurrencyLimitError(it.text)?.let { message -> error(message) } }
                            .component
                }
            }
            row {
                checkBox(InsightBundle.message("settings.apilog.record"))
                    .applyToComponent { registerSettingsMnemonic() }
                    .bindSelected(settings::recordApiTraffic)
                    .comment(InsightBundle.message("settings.apilog.record.comment"))
            }
            group(InsightBundle.message("settings.group.decisions")) {
                row(settingsMnemonicLabel(InsightBundle.message("settings.decisions.backend"))) {
                    decisionsBackendField =
                        comboBox(DecisionBackend.entries, SimpleListCellRenderer.create("") { it.settingsLabel })
                            .bindItem({ state.decisionsBackend }, { state.decisionsBackend = it ?: DecisionBackend.SYSTEM_ONE })
                            .component
                }
                val backend = checkNotNull(decisionsBackendField)
                val systemOne = backend.selectedValueMatches { it == DecisionBackend.SYSTEM_ONE }
                val google = backend.selectedValueMatches { it?.googleModel != null }
                row(settingsMnemonicLabel(InsightBundle.message("settings.decisions.context.window"))) {
                    decisionsContextField =
                        intTextField(0..Int.MAX_VALUE)
                            .bindIntText({ state.decisionsContextWindowTokens }, { state.decisionsContextWindowTokens = it })
                            .validationOnApply { decisionsContextError(it.text)?.let { message -> error(message) } }
                            .comment(InsightBundle.message("settings.decisions.context.comment"))
                            .component
                }
                row(settingsMnemonicLabel(InsightBundle.message("settings.decisions.server.url"))) {
                    decisionsUrlField =
                        textField()
                            .bindText({ state.decisionsUrl.orEmpty() }, { state.decisionsUrl = it.trim() })
                            .columns(COLUMNS_LARGE)
                            .comment(InsightBundle.message("settings.decisions.url.comment", DEFAULT_DECISIONS_URL))
                            .validationOnApply { field ->
                                if (selectedDecisionsBackend().googleModel == null) {
                                    decisionsPairError(
                                        field.text,
                                        decisionsApiKeyField?.let { String(it.password) }.orEmpty(),
                                    )?.let { error(it) }
                                } else {
                                    null
                                }
                            }.component
                }.visibleIf(systemOne)
                row(settingsMnemonicLabel(InsightBundle.message("settings.decisions.api.key"))) {
                    decisionsApiKeyField =
                        passwordField()
                            .bindText({ decisionsApiKey }, { decisionsApiKey = it })
                            .columns(COLUMNS_LARGE)
                            .comment(InsightBundle.message("settings.decisions.api.key.comment"))
                            .validationOnApply { field ->
                                if (selectedDecisionsBackend().googleModel == null) {
                                    decisionsPairError(decisionsUrlField?.text.orEmpty(), String(field.password))?.let { error(it) }
                                } else {
                                    null
                                }
                            }.component
                }.visibleIf(systemOne)
                row(settingsMnemonicLabel(InsightBundle.message("settings.decisions.google.api.key"))) {
                    googleDecisionsApiKeyField =
                        passwordField()
                            .bindText({ storedApiKeys[GOOGLE_DECISIONS_CREDENTIAL].orEmpty() }, {})
                            .columns(COLUMNS_LARGE)
                            .comment(InsightBundle.message("settings.decisions.google.api.key.comment"))
                            .validationOnApply { field ->
                                val selected = selectedDecisionsBackend()
                                if (selected.googleModel != null) {
                                    decisionsPairError("", String(field.password), selected)?.let { error(it) }
                                } else {
                                    null
                                }
                            }.component
                }.visibleIf(google)
            }
            group(InsightBundle.message("settings.group.models")) {
                row(settingsMnemonicLabel(InsightBundle.message("settings.default.model"))) {
                    cell(editor.defaultChoice)
                        .comment(InsightBundle.message("settings.default.model.comment"))
                }
                row {
                    cell(editor.component).align(AlignX.FILL)
                }
            }
        }
    }

    /** The stored models as form values, with their stored keys. */
    private fun storedModels(): List<ModelDraft> =
        settings.state.models.map { model ->
            ModelDraft(
                id = model.id.orEmpty(),
                name = model.name.orEmpty(),
                provider = model.provider,
                serverUrl = model.serverUrl.orEmpty(),
                model = model.model.orEmpty(),
                apiKey = storedApiKeys[model.credentialName].orEmpty(),
                contextWindowTokens = model.contextWindowTokens.toString(),
                maxOutputTokens = model.maxOutputTokens.toString(),
                requestTimeoutSeconds = model.requestTimeoutSeconds.toString(),
                maxRetries = model.maxRetries.toString(),
                cachePrompt = model.cachePrompt,
                serviceTier = model.serviceTier.orEmpty(),
                promptCacheKey = model.promptCacheKey.orEmpty(),
                credential = model.credential.orEmpty(),
            )
        }

    private fun storedDefaultId(): String =
        settings.state.defaultModel
            ?.id
            .orEmpty()

    private fun modelsModified(): Boolean {
        val editor = modelEditor ?: return false
        return editor.models.items != storedModels() || editor.defaultModelId != storedDefaultId()
    }

    override fun isModified(): Boolean = super.isModified() || modelsModified()

    override fun reset() {
        super.reset()
        modelEditor?.reset(storedModels(), storedDefaultId())
    }

    private fun selectedDecisionsBackend() =
        decisionsBackendField?.selectedItem as? DecisionBackend ?: settings.state.decisionsBackend

    /** The values currently in the form, not yet committed to state or the password safe. */
    private fun assembleDraft(): ChatSettingsDraft =
        ChatSettingsDraft(
            maxConcurrentLlmRequests = llmLimitField?.text.orEmpty(),
            maxConcurrentDecisionRequests = decisionsLimitField?.text.orEmpty(),
            decisionsContextWindowTokens = decisionsContextField?.text.orEmpty(),
            decisionsUrl = decisionsUrlField?.text.orEmpty(),
            decisionsApiKey = decisionsApiKeyField?.let { String(it.password) } ?: decisionsApiKey,
            decisionsBackend = selectedDecisionsBackend(),
            googleDecisionsApiKey = googleDecisionsApiKeyField?.let { String(it.password) }.orEmpty(),
            defaultModelId = modelEditor?.defaultModelId ?: storedDefaultId(),
            models = modelEditor?.models?.items ?: storedModels(),
        )

    override fun apply() {
        credentialLoadError?.let { throw ConfigurationException(it) }
        // DialogPanel.apply() runs bindings without the validationOnApply callbacks, so validate the assembled
        // values here, before PasswordSafe or persisted state is touched.
        val draft = assembleDraft()
        val problems = validateChatSettings(draft)
        if (problems.isNotEmpty()) throw ConfigurationException(problems.joinToString("; "))
        val keys =
            draft.models.associate { credentialName(it) to it.apiKey.trim() } +
                (GOOGLE_DECISIONS_CREDENTIAL to draft.googleDecisionsApiKey.trim())
        // Keys of removed models are deleted unless a remaining model shares the entry.
        val keysToSave =
            storedApiKeys.keys.filter { it !in keys }.associateWith { "" } +
                keys.filter { (credential, key) -> key != storedApiKeys[credential].orEmpty() }
        val decisionsKey = decisionsApiKeyField?.let { String(it.password).trim() } ?: decisionsApiKey.trim()
        val saveDecisionsKey = decisionsKey != storedDecisionsApiKey
        val savedKeys = mutableMapOf<String, String>()
        var savedDecisionsKey = false
        try {
            if (keysToSave.isNotEmpty() || saveDecisionsKey) {
                runCredentialOperation(InsightBundle.message("settings.keys.saving")) {
                    keysToSave.forEach { (credential, key) ->
                        settings.setApiKey(credential, key)
                        savedKeys[credential] = key
                    }
                    if (saveDecisionsKey) {
                        settings.decisionsApiKey = decisionsKey
                        savedDecisionsKey = true
                    }
                }
            }
        } catch (failure: Exception) {
            // Keep controls modified for retry, tracking writes that succeeded before committing non-secret state.
            recordSaved(savedKeys)
            if (savedDecisionsKey) storedDecisionsApiKey = decisionsKey
            decisionsApiKey = storedDecisionsApiKey
            if (failure is ProcessCanceledException) throw failure
            if (failure is CancellationException) throw failure
            throw ConfigurationException(
                InsightBundle.message("settings.keys.save.failed", failure.message ?: failure.javaClass.simpleName),
            )
        }
        recordSaved(savedKeys)
        if (savedDecisionsKey) storedDecisionsApiKey = decisionsKey
        super.apply()
        val state = settings.state
        state.modelList = draft.models.map { it.toState() }.toMutableList()
        state.defaultModelId = draft.defaultModelId
        state.modelsMigrated = true
        decisionsApiKey = decisionsKey
        googleDecisionsApiKeyField?.text = storedApiKeys[GOOGLE_DECISIONS_CREDENTIAL].orEmpty()
        modelEditor?.let { it.reset(storedModels(), storedDefaultId(), it.selectedId) }
        settings.updateRequestLimits()
    }

    private fun recordSaved(saved: Map<String, String>) =
        saved.forEach { (credential, key) ->
            if (key.isEmpty()) storedApiKeys.remove(credential) else storedApiKeys[credential] = key
        }

    // Don't keep plaintext keys around after the dialog closes.
    override fun disposeUIResources() {
        super.disposeUIResources()
        storedApiKeys.clear()
        clearFields()
        storedDecisionsApiKey = ""
        decisionsApiKey = ""
        credentialLoadError = null
    }
}

private fun credentialName(draft: ModelDraft): String =
    ChatSettings
        .ModelState()
        .apply {
            id = draft.id
            credential = draft.credential
        }.credentialName

private fun ModelDraft.toState() =
    ChatSettings.ModelState().also { model ->
        model.id = id
        model.name = name.trim()
        model.provider = provider
        model.credential = credential
        model.serverUrl = serverUrl.trim()
        model.model = this.model.trim()
        model.contextWindowTokens = contextWindowTokens.trim().toInt()
        model.maxOutputTokens = maxOutputTokens.trim().toInt()
        model.requestTimeoutSeconds = requestTimeoutSeconds.trim().toInt()
        model.maxRetries = maxRetries.trim().toInt()
        model.cachePrompt = cachePrompt
        model.serviceTier = serviceTier
        model.promptCacheKey = promptCacheKey.trim()
    }

internal fun withCredentialProgress(
    title: String,
    operation: () -> Unit,
) {
    runWithModalProgressBlocking(ModalTaskOwner.guess(), title, TaskCancellation.cancellable()) {
        withContext(Dispatchers.IO) { operation() }
    }
}
