package dev.insight.agent

/** [USER] and [ASSISTANT] messages are conversation; [TOOL] events and [NOTICE]s are shown but never sent to a model. */
enum class ChatRole { USER, ASSISTANT, TOOL, NOTICE }

/**
 * [revision] and [storyId] are the chart graph revision and active story ID an assistant reply's references belong to.
 * [model] names the model that wrote an assistant reply, when known.
 */
data class ChatMessage(
    val role: ChatRole,
    val text: String,
    val revision: Int? = null,
    val storyId: Int? = null,
    val toolCall: ToolCallEvent? = null,
    val model: String? = null,
)

/** Replace this boundary with a provider; never perform network work on the EDT. */
interface ChatBackend {
    /**
     * [messages] is the whole transcript, tool events and notices included, ending with the new user message; only [ChatRole.USER]
     * and [ChatRole.ASSISTANT] text may reach the model as messages. [onToolCall] reports each tool call as it completes.
     */
    suspend fun reply(
        messages: List<ChatMessage>,
        onToolCall: suspend (ToolCallEvent) -> Unit = {},
    ): String
}

/**
 * [messages] as the model named [current] should read them: when the conversation switched models, each reply another model
 * wrote is introduced as such, so the current model can tell those replies from its own and comment on them.
 */
fun attributeReplies(
    messages: List<ChatMessage>,
    current: String,
): List<ChatMessage> {
    val authors = messages.filter { it.role == ChatRole.ASSISTANT }.mapNotNullTo(mutableSetOf()) { it.model }
    if (authors.isEmpty() || authors == setOf(current)) return messages
    return messages.map { message ->
        if (message.role != ChatRole.ASSISTANT || message.model == null || message.model == current) {
            message
        } else {
            message.copy(text = "[Reply written by another model, ${message.model}]\n\n${message.text}")
        }
    }
}
