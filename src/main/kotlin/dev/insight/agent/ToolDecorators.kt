package dev.insight.agent

import com.google.gson.JsonObject
import dev.insight.llm.LlmTool

/**
 * How many successful calls a group of tools may make in one turn, such as tools that change what the user sees.
 * Create one per turn; [exhausted] goes back to the model once it is used up.
 */
class CallAllowance(
    val max: Int,
    private val exhausted: String,
) {
    var used: Int = 0
        private set

    init {
        require(max >= 0) { "Call allowance must not be negative" }
    }

    fun checkAvailable() {
        if (used >= max) throw ToolInputException(exhausted)
    }

    internal fun consume() {
        used++
    }
}

/** Calls the wrapped tool only while [allowance], shared with other tools, lasts; failed calls cost nothing. */
class LimitedTool(
    private val tool: ChatTool,
    private val allowance: CallAllowance,
) : ChatTool by tool {
    override suspend fun call(arguments: JsonObject): String {
        allowance.checkAvailable()
        return tool.call(arguments).also { allowance.consume() }
    }
}

/**
 * Cuts the wrapped tool's results to [maxChars] with a note naming [instead], for tools a compact conversation may use
 * only for quick checks, such as an orchestrator's project reads.
 */
class ClippedTool(
    private val tool: ChatTool,
    private val maxChars: Int,
    private val instead: String,
) : ChatTool by tool {
    init {
        require(maxChars > 0) { "Clipped result size must be positive" }
    }

    override suspend fun call(arguments: JsonObject): String {
        val result = tool.call(arguments)
        if (result.length <= maxChars) return result
        return result.take(maxChars) + "\n[Cut at $maxChars characters; $instead.]"
    }
}

/** Offers the wrapped tool to the model with another [description], such as one edited in the settings. */
class DescribedTool(
    private val tool: ChatTool,
    description: String,
) : ChatTool by tool {
    override val definition: LlmTool = tool.definition.copy(description = description)
}
