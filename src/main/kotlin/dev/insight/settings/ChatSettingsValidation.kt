package dev.insight.settings

import dev.insight.llm.DEFAULT_OUTPUT_TOKENS
import dev.insight.llm.LlmConfiguration
import dev.insight.llm.LlmProvider

/** Raw, unparsed form values of one model. [credential] is its password-safe entry; blank derives one from [id]. */
internal data class ModelDraft(
    val id: String,
    val name: String,
    val provider: LlmProvider = LlmProvider.LLAMA_CPP,
    val serverUrl: String = "",
    val model: String = "",
    val apiKey: String = "",
    val contextWindowTokens: String = "0",
    val maxOutputTokens: String = DEFAULT_OUTPUT_TOKENS.toString(),
    val requestTimeoutSeconds: String = "600",
    val maxRetries: String = "6",
    val cachePrompt: Boolean = true,
    val serviceTier: String = "",
    val promptCacheKey: String = "",
    val credential: String = "",
)

/** Raw form values assembled from the settings panel, validated as a whole before anything is persisted. */
internal data class ChatSettingsDraft(
    val maxConcurrentLlmRequests: String,
    val maxConcurrentDecisionRequests: String,
    val decisionsContextWindowTokens: String,
    val decisionsUrl: String,
    val decisionsApiKey: String,
    val defaultModelId: String,
    val models: List<ModelDraft>,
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

private fun numericError(draft: ModelDraft): String? = listOf(
    providerContextError(draft.provider, draft.contextWindowTokens, draft.maxOutputTokens),
    providerOutputError(draft.maxOutputTokens), providerTimeoutError(draft.requestTimeoutSeconds),
    providerRetriesError(draft.maxRetries),
).firstNotNullOfOrNull { it }

/** Validates the server URL, key and numeric options as the configuration that would be used. Needs no model. */
internal fun providerClientError(draft: ModelDraft): String? {
    numericError(draft)?.let { return it }
    return runCatching {
        LlmConfiguration(
            draft.provider, serverUrl = draft.serverUrl.trim(), model = draft.model.trim().ifEmpty { "validation" },
            requestTimeoutSeconds = draft.requestTimeoutSeconds.trim().toInt(), maxRetries = draft.maxRetries.trim().toInt(),
            maxOutputTokens = draft.maxOutputTokens.trim().toInt(), contextWindowTokens = draft.contextWindowTokens.trim().toInt(),
        ).createClient(draft.apiKey.trim())
    }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
}

/**
 * Every problem in [draft], or empty when it is safe to persist. Every model needs a unique name, valid numbers, an endpoint
 * and, beyond llama.cpp, a model ID; the default model's credentials are checked too, since background analyses rely on it.
 * Others may still lack a key, which a chat using them reports.
 */
internal fun validateChatSettings(draft: ChatSettingsDraft): List<String> = buildList {
    concurrencyLimitError(draft.maxConcurrentLlmRequests)?.let { add("Max concurrent LLM requests: $it") }
    concurrencyLimitError(draft.maxConcurrentDecisionRequests)?.let { add("Max concurrent Decisions requests: $it") }
    decisionsContextError(draft.decisionsContextWindowTokens)?.let { add("Decisions API: $it") }
    decisionsPairError(draft.decisionsUrl, draft.decisionsApiKey)?.let { add("Decisions API: $it") }
    if (draft.models.isEmpty()) add("Add at least one model")
    else if (draft.models.none { it.id == draft.defaultModelId }) add("Choose the default model")
    val names = draft.models.groupingBy { it.name.trim().lowercase() }.eachCount()
    draft.models.forEachIndexed { index, form ->
        val name = form.name.trim()
        val prefix = "${name.ifEmpty { "Model ${index + 1}" }}: "
        if (name.isEmpty()) add(prefix + "Name is required")
        else if ((names[name.lowercase()] ?: 0) > 1) add(prefix + "Name is used by another model")
        providerModelError(form.provider, form.model)?.let { add(prefix + it) }
        if (form.id == draft.defaultModelId) {
            providerClientError(form)?.let { add(prefix + it) }
        } else {
            (numericError(form) ?: providerEndpointError(form.provider, form.serverUrl))?.let { add(prefix + it) }
        }
    }
}
