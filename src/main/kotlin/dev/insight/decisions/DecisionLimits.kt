package dev.insight.decisions

import dev.insight.settings.ChatSettings

/** Input a Decisions backend accepts, in tokens: the state with all questions, and the state with any one question. */
internal data class DecisionLimits(
    val requestTokens: Int,
    val questionTokens: Int,
) {
    companion object {
        /** The documented limits of [backend]; a positive [contextWindowTokens] from the settings replaces its request limit. */
        fun of(
            backend: DecisionBackend,
            contextWindowTokens: Int = 0,
        ): DecisionLimits {
            val documented =
                if (backend.googleModel == null) DecisionLimits(64_000, 32_000) else DecisionLimits(262_144, 262_144)
            return when {
                contextWindowTokens <= 0 -> documented
                // A server with a larger window than documented runs with long context, which raises both limits.
                contextWindowTokens > documented.requestTokens -> DecisionLimits(contextWindowTokens, contextWindowTokens)
                else -> DecisionLimits(contextWindowTokens, minOf(contextWindowTokens, documented.questionTokens))
            }
        }
    }
}

/** The limits of the backend chosen in the settings. */
internal fun configuredDecisionLimits(): DecisionLimits =
    ChatSettings.getInstance().state.let { DecisionLimits.of(it.decisionsBackend, it.decisionsContextWindowTokens) }

private val TOO_LARGE =
    Regex(
        "too (large|long|many (input )?tokens)|context[ _-]?(window|length|limit|size)|(request|question)_context|token limit|" +
            "exceed\\w* .{0,60}(limit|tokens|maximum)",
        RegexOption.IGNORE_CASE,
    )

/** Whether the server rejected the request for its size, so a smaller one may be accepted. */
internal val DecisionApiException.isTooLarge: Boolean
    get() = statusCode == 413 || (statusCode in setOf(400, 422) && TOO_LARGE.containsMatchIn(responseBody))
