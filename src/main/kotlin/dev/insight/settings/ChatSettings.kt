package dev.insight.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection
import dev.insight.InsightBundle
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatProfile
import dev.insight.apilog.ApiLogs
import dev.insight.core.ApiRequestLimits
import dev.insight.core.ApiTrafficLog
import dev.insight.core.http.apiUri
import dev.insight.decisions.DEFAULT_DECISIONS_URL
import dev.insight.decisions.DecisionBackend
import dev.insight.decisions.DecisionsClient
import dev.insight.llm.CompletionFn
import dev.insight.llm.LlmClient
import dev.insight.llm.LlmConfiguration
import dev.insight.llm.LlmProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

internal val DecisionBackend.settingsLabel: String
    get() =
        when (this) {
            DecisionBackend.SYSTEM_ONE -> InsightBundle.message("settings.decisions.backend.system.one")
            DecisionBackend.GEMINI_DECISION_2 -> InsightBundle.message("settings.decisions.backend.gemini.2")
            DecisionBackend.GEMINI_DECISION_1 -> InsightBundle.message("settings.decisions.backend.gemini.1")
        }

/**
 * Shared by chat and background analyses. Settings hold any number of named [ModelState]s, several of one provider included,
 * each with its own options and credential. Background analyses and new chats use the default model; each chat may pick
 * another for its next turns.
 */
@Service(Service.Level.APP)
@State(name = "InsightChatSettings", storages = [Storage(ChatSettings.STORAGE_FILE, roamingType = RoamingType.DISABLED)])
class ChatSettings : SimplePersistentStateComponent<ChatSettings.State>(State()) {
    // Inherits the original fields so settings saved before models were named still load; see [State.models].
    class State : ProviderState() {
        /** Legacy: the provider in use before models were named. */
        var provider by enum(LlmProvider.LLAMA_CPP)
        var openAi by property(ProviderState())
        var deepSeek by property(ProviderState())
        var anthropic by property(ProviderState())

        @get:XCollection(style = XCollection.Style.v2)
        var modelList by list<ModelState>()

        /** True once [modelList] replaced the legacy per-provider fields. */
        var modelsMigrated by property(false)
        var defaultModelId by string("")
        var maxConcurrentLlmRequests by property(ApiRequestLimits.DEFAULT_MAX_CONCURRENT_REQUESTS)
        var maxConcurrentDecisionRequests by property(ApiRequestLimits.DEFAULT_MAX_CONCURRENT_REQUESTS)
        var recordApiTraffic by property(false)

        /** Server address; blank uses [DEFAULT_DECISIONS_URL]. */
        var decisionsUrl by string("")
        var decisionsBackend by enum(DecisionBackend.SYSTEM_ONE)
        var decisionsContextWindowTokens by property(0)

        /** Legacy per-provider options, read only to migrate them into [models]. */
        fun options(provider: LlmProvider): ProviderState =
            when (provider) {
                LlmProvider.LLAMA_CPP -> this
                LlmProvider.OPENAI -> openAi
                LlmProvider.DEEPSEEK -> deepSeek
                LlmProvider.ANTHROPIC -> anthropic
            }

        /**
         * The configured models. Settings saved before models were named read as one model per legacy provider that has
         * a model (llama.cpp and the selected provider always), keeping their options and stored API keys.
         */
        val models: List<ModelState> get() = if (migrated) modelList.toList() else legacyModels()

        val defaultModel: ModelState? get() =
            models.let { all ->
                all.firstOrNull { it.id == (if (migrated) defaultModelId.orEmpty() else legacyId(provider)) } ?: all.firstOrNull()
            }

        /** The model with [id], or the default model when [id] is null or no longer configured. */
        fun model(id: String?): ModelState? = id?.let { wanted -> models.firstOrNull { it.id == wanted } } ?: defaultModel

        /** The configuration of the model with id [model], or of the default model. */
        fun configuration(model: String? = null): LlmConfiguration =
            model(model)?.configuration() ?: LlmConfiguration(LlmProvider.LLAMA_CPP)

        private val migrated: Boolean get() = modelsMigrated || modelList.isNotEmpty()

        /** Persists the legacy reading of [models], once. */
        internal fun migrate() {
            if (modelsMigrated) return
            if (modelList.isEmpty()) {
                modelList = legacyModels().toMutableList()
                defaultModelId = legacyId(provider)
            }
            modelsMigrated = true
        }

        /**
         * Removes the model with [id] like the settings dialog's model list: never the last model, and the default passes
         * to the first model left. Returns the result and the removed model's credential entry when no remaining model
         * shares it, so the caller can delete that key.
         */
        internal fun removeModel(id: String): Pair<ModelRemoval, String?> {
            migrate()
            val removed = modelList.firstOrNull { it.id == id } ?: return ModelRemoval.NOT_FOUND to null
            if (modelList.size <= 1) return ModelRemoval.LAST_MODEL to null
            modelList = modelList.filter { it !== removed }.toMutableList()
            if (defaultModelId == id) defaultModelId = modelList.first().id.orEmpty()
            val credential = removed.credentialName.takeIf { name -> modelList.none { it.credentialName == name } }
            return ModelRemoval.REMOVED to credential
        }

        /** True when the per-provider fields read before models were named still hold values after migration. */
        internal val hasLegacyProviderFields: Boolean get() =
            modelsMigrated &&
                (listOf(this, openAi, deepSeek, anthropic).any { !it.serverUrl.isNullOrBlank() || !it.model.isNullOrBlank() })

        /** Clears the per-provider fields that migration to named models no longer reads. */
        internal fun clearLegacyProviderFields() {
            serverUrl = ""
            model = ""
            openAi = ProviderState()
            deepSeek = ProviderState()
            anthropic = ProviderState()
        }

        private fun legacyModels(): List<ModelState> =
            LlmProvider.entries.mapNotNull { legacy ->
                val options = options(legacy)
                if (legacy != LlmProvider.LLAMA_CPP && legacy != provider && options.model.isNullOrBlank()) return@mapNotNull null
                ModelState().also { model ->
                    model.copyOptions(options)
                    model.id = legacyId(legacy)
                    model.name = legacy.displayName
                    model.provider = legacy
                    model.credential = legacyCredential(legacy)
                }
            }
    }

    open class ProviderState : BaseState() {
        var serverUrl by string("")
        var model by string("")
        var requestTimeoutSeconds by property(600)
        var maxRetries by property(6)
        var maxOutputTokens by property(dev.insight.llm.DEFAULT_OUTPUT_TOKENS)
        var contextWindowTokens by property(0)
        var cachePrompt by property(true)
        var serviceTier by string("")
        var promptCacheKey by string("")

        fun configuration(provider: LlmProvider) =
            LlmConfiguration(
                provider,
                serverUrl.orEmpty(),
                model.orEmpty(),
                requestTimeoutSeconds,
                maxRetries,
                maxOutputTokens,
                cachePrompt,
                serviceTier.orEmpty(),
                promptCacheKey.orEmpty(),
                contextWindowTokens,
            )

        fun copyOptions(from: ProviderState) {
            serverUrl = from.serverUrl
            model = from.model
            requestTimeoutSeconds = from.requestTimeoutSeconds
            maxRetries = from.maxRetries
            maxOutputTokens = from.maxOutputTokens
            contextWindowTokens = from.contextWindowTokens
            cachePrompt = from.cachePrompt
            serviceTier = from.serviceTier
            promptCacheKey = from.promptCacheKey
        }
    }

    /** One named model: a provider, its options, and the password-safe entry of its API key. */
    @Tag("model")
    class ModelState : ProviderState() {
        var id by string("")
        var name by string("")
        var provider by enum(LlmProvider.LLAMA_CPP)

        /** The API key's password-safe entry; blank derives one from [id]. Migrated models keep their provider's entry. */
        var credential by string("")

        fun configuration(): LlmConfiguration = configuration(provider)

        /** The name shown in chats and pickers. */
        val label: String get() = name?.trim()?.takeIf { it.isNotEmpty() } ?: configuration().label

        val credentialName: String get() = credential?.takeIf { it.isNotBlank() } ?: "Model ${id.orEmpty()} API key"
    }

    /**
     * A client for the model with id [modelId]: by default the model a chat turn selected with [ChatModelSelection], else the
     * default model. Reading the password safe can block; call on IO outside settings dialogs.
     */
    @RequiresBackgroundThread
    fun createClient(modelId: String? = ChatModelSelection.current()): LlmClient = clientSnapshot(modelId)()

    /**
     * What creates the client of [createClient] with the model's options as they are now, whatever changes in the settings
     * before it is called. This itself does not block; call the result on IO.
     */
    internal fun clientSnapshot(modelId: String? = ChatModelSelection.current()): () -> LlmClient {
        val model = state.model(modelId) ?: return { throw IllegalStateException(InsightBundle.message("settings.error.no.model")) }
        val configuration = model.configuration()
        val credential = model.credentialName
        return { configuration.createClient(apiKey(credential), ApiLogs.llm) }
    }

    /**
     * A completion function that may be built on any thread, including the EDT: the model is resolved now, as in
     * [createClient], but the client is created on IO at the first call and then reused.
     */
    fun deferredCompletion(modelId: String? = ChatModelSelection.current()): CompletionFn {
        val client = lazy { createClient(modelId) }
        return { request -> withContext(Dispatchers.IO) { client.value }.complete(request) }
    }

    /** The configuration in effect: the running chat turn's selected model, else the default model. */
    fun selectedConfiguration(): LlmConfiguration = state.configuration(ChatModelSelection.current())

    /** Reading the password safe can block; call on IO outside settings dialogs. */
    @RequiresBackgroundThread
    fun createDecisionsClient(
        requestTimeout: Duration = Duration.ofSeconds(120),
        maxRetries: Int = 4,
    ): DecisionsClient {
        val current = state
        val backend = current.decisionsBackend
        val key = if (backend.googleModel == null) decisionsApiKey else apiKey(GOOGLE_DECISIONS_CREDENTIAL)
        return decisionsClient(
            current.decisionsUrl.orEmpty(),
            key,
            requestTimeout,
            maxRetries,
            ApiLogs.decisions,
            current.decisionsContextWindowTokens,
            backend,
        )
    }

    @Volatile
    private var apiTrafficRecordingEnabled = false
    private val apiTrafficRecordingListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    /** Settings changes are visible to requests made by clients that already exist. */
    internal var recordApiTraffic: Boolean
        get() = apiTrafficRecordingEnabled
        set(value) {
            val changed = apiTrafficRecordingEnabled != value || state.recordApiTraffic != value
            state.recordApiTraffic = value
            apiTrafficRecordingEnabled = value
            if (changed) notifyApiTrafficRecordingChanged(value)
        }

    internal fun onRecordApiTrafficChanged(
        parentDisposable: Disposable,
        listener: (Boolean) -> Unit,
    ) {
        apiTrafficRecordingListeners.add(listener)
        Disposer.register(parentDisposable) { apiTrafficRecordingListeners.remove(listener) }
    }

    private fun notifyApiTrafficRecordingChanged(enabled: Boolean) {
        for (listener in apiTrafficRecordingListeners) listener(enabled)
    }

    override fun loadState(state: State) {
        state.migrate()
        super.loadState(state)
        val changed = apiTrafficRecordingEnabled != state.recordApiTraffic
        apiTrafficRecordingEnabled = state.recordApiTraffic
        updateRequestLimits()
        if (changed) notifyApiTrafficRecordingChanged(apiTrafficRecordingEnabled)
    }

    override fun noStateLoaded() {
        state.migrate()
        super.noStateLoaded()
    }

    /** Keeps the same limiters alive so Apply also affects clients already running. */
    internal fun updateRequestLimits() {
        ApiRequestLimits.llm.resize(state.maxConcurrentLlmRequests.coerceAtLeast(1))
        ApiRequestLimits.decisions.resize(state.maxConcurrentDecisionRequests.coerceAtLeast(1))
    }

    internal enum class ModelRemoval { REMOVED, NOT_FOUND, LAST_MODEL }

    /**
     * Removes the model with [id] outside the settings dialog, with the dialog's rules (see [State.removeModel]): state
     * changes on the EDT, and the model's API key is deleted on IO unless another model shares its entry.
     */
    internal suspend fun removeModel(id: String): ModelRemoval {
        val (result, orphanedCredential) =
            withContext(Dispatchers.EDT) {
                state.removeModel(id).also { updateRequestLimits() }
            }
        if (orphanedCredential != null) withContext(Dispatchers.IO) { setApiKey(orphanedCredential, null) }
        return result
    }

    /** See [State.hasLegacyProviderFields]. */
    internal val hasLegacyProviderFields: Boolean get() = state.hasLegacyProviderFields

    /** See [State.clearLegacyProviderFields]. Call on the EDT, like other settings changes. */
    internal fun clearLegacyProviderFields() = state.clearLegacyProviderFields()

    // Resolved keys stay in memory so per-request client creation doesn't hit the keychain each time.
    // Writes go through this class and refresh the entry; changes made outside the IDE show after a restart.
    private val keyCache = ConcurrentHashMap<CredentialAttributes, Optional<String>>()

    private fun read(attributes: CredentialAttributes): String? =
        keyCache
            .computeIfAbsent(attributes) {
                Optional.ofNullable(PasswordSafe.instance.getPassword(it)?.takeIf { key -> key.isNotBlank() })
            }.orElse(null)

    private fun write(
        attributes: CredentialAttributes,
        value: String?,
    ) {
        val key = value?.trim()?.takeIf { it.isNotEmpty() }
        PasswordSafe.instance.setPassword(attributes, key)
        keyCache[attributes] = Optional.ofNullable(key)
    }

    /** Reads the password safe, which can block: background threads only. */
    @RequiresBackgroundThread
    fun apiKey(model: ModelState): String? = apiKey(model.credentialName)

    @RequiresBackgroundThread
    fun apiKey(credential: String): String? = read(credentials(credential))

    /** Writes the password safe, which can block: background threads only. A blank [value] removes the key. */
    @RequiresBackgroundThread
    fun setApiKey(
        credential: String,
        value: String?,
    ) = write(credentials(credential), value)

    var decisionsApiKey: String?
        @RequiresBackgroundThread get() = read(decisionsCredentials)

        @RequiresBackgroundThread set(value) = write(decisionsCredentials, value)

    companion object {
        /** The options file the settings are stored in. */
        internal const val STORAGE_FILE = "insight-chat.xml"
        internal const val GOOGLE_DECISIONS_CREDENTIAL = "Google Decisions API key"

        private fun credentials(name: String) = CredentialAttributes(generateServiceName("Insight Workbench", name))

        private val decisionsCredentials = CredentialAttributes(generateServiceName("Insight Workbench", "Decisions API key"))

        /** The password-safe entry each provider's key used before models were named. */
        internal fun legacyCredential(provider: LlmProvider) =
            if (provider == LlmProvider.LLAMA_CPP) "LLM server API key" else "${provider.name} API key"

        internal fun legacyId(provider: LlmProvider) = "legacy-${provider.name.lowercase()}"

        /** Validates without making a request. Also used by the settings dialog on Apply. Blank [url] uses the default. */
        fun decisionsClient(
            url: String,
            apiKey: String?,
            requestTimeout: Duration = Duration.ofSeconds(120),
            maxRetries: Int = 4,
            traffic: ApiTrafficLog? = null,
            contextWindowTokens: Int = 0,
            backend: DecisionBackend = DecisionBackend.SYSTEM_ONE,
        ): DecisionsClient {
            val key = apiKey?.trim()?.ifEmpty { null }
            if (backend.googleModel != null) {
                requireNotNull(key) { InsightBundle.message("settings.decisions.google.key.required") }
                return DecisionsClient(
                    key,
                    requestTimeout = requestTimeout,
                    maxRetries = maxRetries,
                    traffic = traffic,
                    contextWindowTokens = contextWindowTokens,
                    backend = backend,
                )
            }
            val trimmed = url.trim().ifEmpty { DEFAULT_DECISIONS_URL }
            val baseUrl = if ("://" in trimmed) trimmed else "http://$trimmed"
            val endpoint = apiUri(baseUrl, "/systemone")
            // Same rule as LLM keys: a real key only travels over HTTPS or to localhost.
            require(key == null || endpoint.scheme == "https" || endpoint.host in localHosts) {
                InsightBundle.message("settings.error.insecure.api.key")
            }
            // DecisionsClient requires a bearer token; local servers accept any, so a blank key sends "local".
            return DecisionsClient(
                key ?: "local",
                baseUrl,
                requestTimeout,
                maxRetries,
                traffic = traffic,
                contextWindowTokens = contextWindowTokens,
            )
        }

        private val localHosts = setOf("localhost", "127.0.0.1", "[::1]", "::1")

        fun getInstance(): ChatSettings = service()
    }
}

/**
 * The LLM client for background analyses: the default model, or the selected one within a chat turn. Call on IO: reading
 * the API key from the password safe can block.
 */
internal fun configuredLlmClient(): LlmClient = ChatSettings.getInstance().createClient()

/** Read in service/UI adapters and pass into PSI-free workflows. Zero preserves their existing budgets. */
internal fun configuredContextChars(fallback: Int = 64_000): Int {
    val config = ChatSettings.getInstance().selectedConfiguration()
    return dev.insight.llm.contextInputChars(config.contextWindowTokens, config.defaultOutputTokens, fallback)
}

/** Snapshot settings in the adapter; explicit workflow output budgets can change between attempts. */
internal fun configuredContextCharsForOutput(fallback: Int = 64_000): (Int) -> Int {
    val config = ChatSettings.getInstance().selectedConfiguration()
    return { outputTokens -> dev.insight.llm.contextInputChars(config.contextWindowTokens, outputTokens, fallback) }
}

/** The budget of a chat of [profile] over the selected model's context window, or the profile's fallback window. */
internal fun configuredChatBudget(profile: ChatProfile): ChatBudget =
    ChatBudget.of(profile, configuredContextChars(profile.fallbackContextChars))
