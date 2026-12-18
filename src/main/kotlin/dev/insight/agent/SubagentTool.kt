package dev.insight.agent

import com.google.gson.JsonObject
import dev.insight.llm.CompletionFn
import dev.insight.llm.JsonSchemas
import dev.insight.llm.LlmMessage
import dev.insight.llm.LlmTool
import dev.insight.prompts.PromptTemplates

/**
 * Hands a self-contained task to a fresh [ToolChatRunner] with [tools] (and more loadable from [registry]), so the many
 * reads it takes stay out of the caller's context, and returns the helper's answer cut to [answerChars]. Its tool calls
 * reach [onToolCall] named `<name>/<tool>`. Give it only tools that change nothing, never itself; create one per turn
 * and cap its calls with [LimitedTool]. The helper sees only [systemPrompt] and the task, no conversation.
 */
class SubagentTool(
    private val complete: CompletionFn,
    private val tools: List<ChatTool>,
    private val registry: ToolRegistry? = null,
    private val systemPrompt: String = SUBAGENT_PROMPT,
    name: String = DELEGATE_TASK,
    description: String = DESCRIPTION,
    private val maxRounds: Int = 12,
    private val contextChars: Int = 48_000,
    private val toolResultChars: Int = 10_000,
    private val answerChars: Int = 3_000,
    private val onToolCall: suspend (ToolCallEvent) -> Unit = {},
) : ChatTool {
    init {
        val names = (tools + registry?.tools.orEmpty()).map { it.definition.name }
        require(name !in names && SEARCH_TOOLS !in names) { "A subagent must not get '$name' or '$SEARCH_TOOLS'" }
        require(maxRounds >= 1 && contextChars > 0 && toolResultChars > 0 && answerChars > 0)
    }

    override val definition =
        LlmTool(
            name,
            description,
            JsonSchemas.obj(
                "task" to
                    JsonSchemas.string(
                        minLength = 1,
                        description = "The task, self-contained: what to find and the names and paths it involves.",
                    ),
                "paths" to
                    JsonSchemas.array(
                        JsonSchemas.string(minLength = 1),
                        maxItems = MAX_PATHS,
                        description = "Project files to start from, if known.",
                    ),
                required = listOf("task"),
                additionalProperties = false,
            ),
        )

    override suspend fun call(arguments: JsonObject): String {
        val task = arguments.stringArg("task").trim()
        val paths = if (arguments.has("paths") && !arguments["paths"].isJsonNull) pathsArg(arguments["paths"], MAX_PATHS) else emptyList()
        val user = if (paths.isEmpty()) task else "$task\n\nStart from: ${paths.joinToString()}"
        val runner =
            ToolChatRunner(
                complete,
                tools,
                maxToolRounds = maxRounds,
                maxToolResultChars = toolResultChars,
                maxContextChars = contextChars,
                maxHistoryChars = 0,
                evictionTarget = 0.85,
                registry = registry,
            )
        val result =
            runner.run(listOf(LlmMessage.system(systemPrompt), LlmMessage.user(user))) { event ->
                // The subagent loads from its own registry, not the conversation's.
                onToolCall(event.copy(name = "${definition.name}/${event.name}", loaded = emptyList()))
            }
        val answer = result.reply.trim()
        return "Helper's answer (check before relying on it):\n" +
            if (answer.length <= answerChars) answer else answer.take(answerChars) + "\n[Answer cut at $answerChars characters.]"
    }

    companion object {
        const val DELEGATE_TASK = "delegate_task"
        const val MAX_PATHS = 10

        const val DESCRIPTION =
            "Hand a broad search to a helper that reads project files with its own tools and returns a brief answer " +
                "citing path:line, so the reads stay out of this conversation. Use it for discovery across many files, " +
                "such as every place a setting is read; read one or two files yourself instead. The helper sees only " +
                "the task, so name the symbols and paths involved."

        /** The helper's system prompt: research the task with the given tools and answer briefly. */
        val SUBAGENT_PROMPT: String by lazy { PromptTemplates.load("delegate-task-subagent.md") }
    }
}
