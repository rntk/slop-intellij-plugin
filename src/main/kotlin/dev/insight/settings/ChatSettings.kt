package dev.insight.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatProfile
import dev.insight.apilog.ApiLogs
import dev.insight.core.ApiRequestLimits
import dev.insight.core.ApiTrafficLog
import dev.insight.core.http.apiUri
import dev.insight.decisions.DEFAULT_DECISIONS_URL
import dev.insight.decisions.DecisionsClient
import dev.insight.llm.LlmClient
import dev.insight.llm.LlmConfiguration
import dev.insight.llm.LlmProvider
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import java.time.Duration
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/** Shared by chat and background analyses. Each provider keeps its own options and credentials. */
@Service(Service.Level.APP)
@State(name = "InsightChatSettings", storages = [Storage("insight-chat.xml", roamingType = RoamingType.DISABLED)])
class ChatSettings : SimplePersistentStateComponent<ChatSettings.State>(State()) {
    // Inherit the original fields so existing llama.cpp settings continue to load without migration.
    class State : ProviderState() {
        var provider by enum(LlmProvider.LLAMA_CPP)
        var openAi by property(ProviderState())
        var deepSeek by property(ProviderState())
        var anthropic by property(ProviderState())
        var maxConcurrentLlmRequests by property(ApiRequestLimits.DEFAULT_MAX_CONCURRENT_REQUESTS)
        var maxConcurrentDecisionRequests by property(ApiRequestLimits.DEFAULT_MAX_CONCURRENT_REQUESTS)
        /** Server address; blank uses [DEFAULT_DECISIONS_URL]. */
        var decisionsUrl by string("")
        var decisionsContextWindowTokens by property(0)

        fun options(provider: LlmProvider): ProviderState = when (provider) {
            LlmProvider.LLAMA_CPP -> this
            LlmProvider.OPENAI -> openAi
            LlmProvider.DEEPSEEK -> deepSeek
            LlmProvider.ANTHROPIC -> anthropic
        }

        fun configuration(): LlmConfiguration = options(provider).configuration(provider)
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

        fun configuration(provider: LlmProvider) = LlmConfiguration(provider, serverUrl.orEmpty(), model.orEmpty(),
            requestTimeoutSeconds, maxRetries, maxOutputTokens, cachePrompt, serviceTier.orEmpty(), promptCacheKey.orEmpty(), contextWindowTokens)
    }

    /** Reading the password safe can block; call on IO outside settings dialogs. */
    @RequiresBackgroundThread
    fun createClient(): LlmClient {
        val configuration = state.configuration()
        return configuration.createClient(apiKey(configuration.provider), ApiLogs.llm)
    }

    /** Reading the password safe can block; call on IO outside settings dialogs. */
    @RequiresBackgroundThread
    fun createDecisionsClient(requestTimeout: Duration = Duration.ofSeconds(120), maxRetries: Int = 4): DecisionsClient =
        decisionsClient(state.decisionsUrl.orEmpty(), decisionsApiKey, requestTimeout, maxRetries, ApiLogs.decisions, state.decisionsContextWindowTokens)

    override fun loadState(state: State) {
        super.loadState(state)
        updateRequestLimits()
    }

    /** Keeps the same limiters alive so Apply also affects clients already running. */
    internal fun updateRequestLimits() {
        ApiRequestLimits.llm.resize(state.maxConcurrentLlmRequests.coerceAtLeast(1))
        ApiRequestLimits.decisions.resize(state.maxConcurrentDecisionRequests.coerceAtLeast(1))
    }

    // Resolved keys stay in memory so per-request client creation doesn't hit the keychain each time.
    // Writes go through this class and refresh the entry; changes made outside the IDE show after a restart.
    private val keyCache = ConcurrentHashMap<CredentialAttributes, Optional<String>>()

    private fun read(attributes: CredentialAttributes): String? =
        keyCache.computeIfAbsent(attributes) {
            Optional.ofNullable(PasswordSafe.instance.getPassword(it)?.takeIf { key -> key.isNotBlank() })
        }.orElse(null)

    private fun write(attributes: CredentialAttributes, value: String?) {
        val key = value?.trim()?.takeIf { it.isNotEmpty() }
        PasswordSafe.instance.setPassword(attributes, key)
        keyCache[attributes] = Optional.ofNullable(key)
    }

    /** Reads or writes the password safe, which can block: background threads only. */
    var apiKey: String?
        @RequiresBackgroundThread get() = apiKey(state.provider)
        @RequiresBackgroundThread set(value) = setApiKey(state.provider, value)

    @RequiresBackgroundThread
    fun apiKey(provider: LlmProvider): String? = read(credentials(provider))

    @RequiresBackgroundThread
    fun setApiKey(provider: LlmProvider, value: String?) = write(credentials(provider), value)

    var decisionsApiKey: String?
        @RequiresBackgroundThread get() = read(decisionsCredentials)
        @RequiresBackgroundThread set(value) = write(decisionsCredentials, value)

    companion object {
        private fun credentials(provider: LlmProvider) = CredentialAttributes(generateServiceName("Insight Workbench",
            if (provider == LlmProvider.LLAMA_CPP) "LLM server API key" else "${provider.name} API key"))
        private val decisionsCredentials = CredentialAttributes(generateServiceName("Insight Workbench", "Decisions API key"))

        /** Validates without making a request. Also used by the settings dialog on Apply. Blank [url] uses the default. */
        fun decisionsClient(url: String, apiKey: String?, requestTimeout: Duration = Duration.ofSeconds(120),
                            maxRetries: Int = 4, traffic: ApiTrafficLog? = null, contextWindowTokens: Int = 0): DecisionsClient {
            val key = apiKey?.trim()?.ifEmpty { null }
            val trimmed = url.trim().ifEmpty { DEFAULT_DECISIONS_URL }
            val baseUrl = if ("://" in trimmed) trimmed else "http://$trimmed"
            val endpoint = apiUri(baseUrl, "/systemone")
            // Same rule as LLM keys: a real key only travels over HTTPS or to localhost.
            require(key == null || endpoint.scheme == "https" || endpoint.host in localHosts) {
                "Refusing to send an API key to a non-HTTPS server URL"
            }
            // DecisionsClient requires a bearer token; local servers accept any, so a blank key sends "local".
            return DecisionsClient(key ?: "local", baseUrl, requestTimeout, maxRetries, traffic = traffic, contextWindowTokens = contextWindowTokens)
        }
        private val localHosts = setOf("localhost", "127.0.0.1", "[::1]", "::1")

        fun getInstance(): ChatSettings = service()
    }
}

/** The LLM client for background analyses. Call on IO: reading the API key from the password safe can block. */
internal fun configuredLlmClient(): LlmClient = ChatSettings.getInstance().createClient()

/** Read in service/UI adapters and pass into PSI-free workflows. Zero preserves their existing budgets. */
internal fun configuredContextChars(fallback: Int = 64_000): Int {
    val config = ChatSettings.getInstance().state.configuration()
    return dev.insight.llm.contextInputChars(config.contextWindowTokens, config.defaultOutputTokens, fallback)
}

/** Snapshot settings in the adapter; explicit workflow output budgets can change between attempts. */
internal fun configuredContextCharsForOutput(fallback: Int = 64_000): (Int) -> Int {
    val config = ChatSettings.getInstance().state.configuration()
    return { outputTokens -> dev.insight.llm.contextInputChars(config.contextWindowTokens, outputTokens, fallback) }
}

/** The budget of a chat of [profile] over the configured context window, or the profile's fallback window. */
internal fun configuredChatBudget(profile: ChatProfile): ChatBudget = ChatBudget.of(profile, configuredContextChars(profile.fallbackContextChars))
