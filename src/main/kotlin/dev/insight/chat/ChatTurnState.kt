package dev.insight.chat

import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.attributeReplies
import dev.insight.agent.describeChatFailure

/** Identity of the model chosen when a turn begins. */
internal data class ChatTurnModel(
    val id: String?,
    val label: String,
)

/** A started turn, tagged with the conversation [generation] so stale callbacks cannot mutate a newer conversation. */
internal data class ChatTurn(
    val generation: Int,
    val prompt: String,
    val model: ChatTurnModel?,
    val request: List<ChatMessage>,
)

/** Events produced by an in-flight chat turn and applied on the conversation's owning thread. */
internal sealed interface ChatTurnEvent {
    data class ToolCall(
        val event: ToolCallEvent,
    ) : ChatTurnEvent

    data class Reply(
        val text: String,
    ) : ChatTurnEvent

    data class Cancelled(
        val external: Boolean,
    ) : ChatTurnEvent

    data class Failed(
        val error: Throwable,
    ) : ChatTurnEvent

    data object Finished : ChatTurnEvent
}

/**
 * Pure turn state machine for a chat conversation: owns message history, busy flag, generation counter,
 * model-attributed request building, and stale-turn rejection without IDE dependencies.
 */
internal class ChatTurnState(
    welcome: String? = null,
    restored: List<ChatMessage> = emptyList(),
) {
    private val history =
        mutableListOf(
            ChatMessage(
                ChatRole.NOTICE,
                welcome ?: DEFAULT_WELCOME,
            ),
        )
    private var generation = 0

    var discarded: Boolean = false
        private set
    var busy: Boolean = false
        private set
    val messages: List<ChatMessage> get() = history.toList()

    init {
        restore(restored)
    }

    fun restore(restored: List<ChatMessage>) {
        history += restored.dropWhile { it.role == ChatRole.NOTICE && it.text == history.firstOrNull()?.text }
    }

    fun isCurrent(turn: ChatTurn): Boolean = !discarded && turn.generation == generation

    fun beginTurn(
        text: String,
        model: ChatTurnModel? = null,
    ): ChatTurn? {
        if (discarded || busy || text.isBlank()) return null
        val prompt = text.trim()
        history += ChatMessage(ChatRole.USER, prompt)
        busy = true
        val snapshot = messages
        val request = model?.label?.let { attributeReplies(snapshot, it) } ?: snapshot
        return ChatTurn(generation, prompt, model, request)
    }

    /** Applies [event] if [turn] still belongs to the active generation; returns false for stale or discarded turns. */
    fun apply(
        turn: ChatTurn,
        event: ChatTurnEvent,
    ): Boolean {
        if (!isCurrent(turn)) return false
        when (event) {
            is ChatTurnEvent.ToolCall ->
                history += ChatMessage(ChatRole.TOOL, describeToolCall(event.event), toolCall = storedToolCall(event.event))
            is ChatTurnEvent.Reply ->
                history += ChatMessage(ChatRole.ASSISTANT, event.text, model = turn.model?.label)
            is ChatTurnEvent.Cancelled ->
                if (event.external) history += ChatMessage(ChatRole.NOTICE, "Stopped.")
            is ChatTurnEvent.Failed ->
                history += ChatMessage(ChatRole.NOTICE, "The response failed: ${describeChatFailure(event.error)}")
            ChatTurnEvent.Finished -> busy = false
        }
        return true
    }

    fun stop(): Boolean {
        if (!busy) return false
        history += ChatMessage(ChatRole.NOTICE, "Stopped.")
        return true
    }

    fun clear(): Boolean {
        if (busy) return false
        history.clear()
        return true
    }

    fun restart(welcome: String): Boolean {
        if (discarded) return false
        generation++
        busy = false
        history.clear()
        history += ChatMessage(ChatRole.NOTICE, welcome)
        return true
    }

    fun discard() {
        discarded = true
        generation++
        busy = false
        history.clear()
    }

    companion object {
        const val DEFAULT_WELCOME = "Welcome to Insight. Ask about this project."
    }
}

/** Characters of a tool result the transcript keeps for its detail pane; the model already received the whole result. */
internal const val MAX_STORED_TOOL_RESULT_CHARS = 4_000

private fun storedToolCall(event: ToolCallEvent): ToolCallEvent {
    val hidden = event.result.length - MAX_STORED_TOOL_RESULT_CHARS
    if (hidden <= 0) return event
    return event.copy(result = event.result.take(MAX_STORED_TOOL_RESULT_CHARS) + "\n[$hidden more characters not kept in the transcript]")
}

internal fun describeToolCall(event: ToolCallEvent): String {
    val arguments =
        event.arguments
            .entrySet()
            .joinToString(", ") { (key, value) ->
                "$key=${if (value.isJsonPrimitive) value.asString else value.toString()}"
            }.let { if (it.length > 120) it.take(119) + "…" else it }
    val outcome = if (event.failed) " — ${event.result.lineSequence().first().take(160)}" else ""
    return "${event.name}($arguments)$outcome"
}
