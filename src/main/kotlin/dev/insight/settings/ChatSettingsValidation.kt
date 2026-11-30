package dev.insight.settings

import dev.insight.llm.DEFAULT_OUTPUT_TOKENS
import dev.insight.llm.LlmConfiguration
import dev.insight.llm.LlmProvider

/** Raw, unparsed form values of one provider group. */
internal data class ProviderDraft(
    val serverUrl: String = "",
    val model: String = "",
    val apiKey: String = "",
    val contextWindowTokens: String = "0",
    val maxOutputTokens: String = DEFAULT_OUTPUT_TOKENS.toString(),
    val requestTimeoutSeconds: String = "600",
    val maxRetries: String = "6",
)

/** Raw form values assembled from the settings panel, validated as a whole before anything is persisted. */
internal data class ChatSettingsDraft(
    val maxConcurrentLlmRequests: String,
    val maxConcurrentDecisionRequests: String,
    val decisionsContextWindowTokens: String,
    val decisionsUrl: String,
    val decisionsApiKey: String,
    val selectedProvider: LlmProvider,
    val providers: Map<LlmProvider, ProviderDraft>,
)

private fun intError(text: String, range: IntRange, message: String): String? =
    if (text.trim().toIntOrNull()?.let { it in range } == true) null else message

internal fun concurrencyLimitError(text: String): String? =
    intError(text, 1..Int.MAX_VALUE, "Concurrent request limit must be a positive integer")

internal fun decisionsContextError(text: String): String? =
    intError(text, 0..Int.MAX_VALUE, "Context window must be a non-negative integer")

/** Validates the Decisions URL and key as the pair that will be used by the client. */
internal fun decisionsPairError(url: String, apiKey: String): String? =
    runCatching { ChatSettings.decisionsClient(url, apiKey.trim()) }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }

internal fun providerContextError(provider: LlmProvider, context: String, maxOutput: String): String? {
    val window = context.trim().toIntOrNull()
    if (window == null || window < 0) return "Context window must be a non-negative integer"
    val output = maxOutput.trim().toIntOrNull()?.let { if (it == 0 && provider == LlmProvider.ANTHROPIC) DEFAULT_OUTPUT_TOKENS else it }
    return if (output != null && window > 0 && window <= output) "Context window must be larger than max output tokens" else null
}

internal fun providerOutputError(text: String): String? =
    intError(text, 0..Int.MAX_VALUE, "Max output tokens must be a non-negative integer")

internal fun providerTimeoutError(text: String): String? =
    intError(text, 10..86400, "Request timeout must be between 10 and 86400 seconds")

internal fun providerRetriesError(text: String): String? =
    intError(text, 0..100, "Max retries must be between 0 and 100")

internal fun providerModelError(provider: LlmProvider, model: String): String? =
    if (provider != LlmProvider.LLAMA_CPP && model.isBlank()) "Model is required" else null

internal fun providerEndpointError(provider: LlmProvider, url: String): String? =
    runCatching { LlmConfiguration(provider, serverUrl = url.trim()).endpoint }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }

/** Validates the server URL, key and numeric options as the configuration that would be used. Needs no model. */
internal fun providerClientError(provider: LlmProvider, draft: ProviderDraft): String? {
    val numeric = listOf(
        providerContextError(provider, draft.contextWindowTokens, draft.maxOutputTokens),
        providerOutputError(draft.maxOutputTokens), providerTimeoutError(draft.requestTimeoutSeconds),
        providerRetriesError(draft.maxRetries),
    ).firstNotNullOfOrNull { it }
    if (numeric != null) return numeric
    return runCatching {
        LlmConfiguration(
            provider, serverUrl = draft.serverUrl.trim(), model = draft.model.trim().ifEmpty { "validation" },
            requestTimeoutSeconds = draft.requestTimeoutSeconds.trim().toInt(), maxRetries = draft.maxRetries.trim().toInt(),
            maxOutputTokens = draft.maxOutputTokens.trim().toInt(), contextWindowTokens = draft.contextWindowTokens.trim().toInt(),
        ).createClient(draft.apiKey.trim())
    }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
}

/**
 * Every problem in [draft], or empty when it is safe to persist. Numeric options are checked for every provider;
 * endpoint, model and credentials only for the selected one, since inactive profiles may be incomplete drafts.
 */
internal fun validateChatSettings(draft: ChatSettingsDraft): List<String> = buildList {
    concurrencyLimitError(draft.maxConcurrentLlmRequests)?.let { add("Max concurrent LLM requests: $it") }
    concurrencyLimitError(draft.maxConcurrentDecisionRequests)?.let { add("Max concurrent Decisions requests: $it") }
    decisionsContextError(draft.decisionsContextWindowTokens)?.let { add("Decisions API: $it") }
    decisionsPairError(draft.decisionsUrl, draft.decisionsApiKey)?.let { add("Decisions API: $it") }
    for (provider in LlmProvider.entries) {
        val form = draft.providers[provider] ?: continue
        val prefix = "${provider.displayName}: "
        if (provider == draft.selectedProvider) {
            providerModelError(provider, form.model)?.let { add(prefix + it) }
            providerClientError(provider, form)?.let { add(prefix + it) }
        } else {
            listOf(
                providerContextError(provider, form.contextWindowTokens, form.maxOutputTokens),
                providerOutputError(form.maxOutputTokens), providerTimeoutError(form.requestTimeoutSeconds),
                providerRetriesError(form.maxRetries),
            ).firstNotNullOfOrNull { it }?.let { add(prefix + it) }
        }
    }
}
