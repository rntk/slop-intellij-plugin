package dev.insight.chat

import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ToolCallEvent

internal fun chatBackend(answer: suspend (List<ChatMessage>, suspend (ToolCallEvent) -> Unit) -> String): ChatBackend =
    object : ChatBackend {
        override suspend fun reply(
            messages: List<ChatMessage>,
            onToolCall: suspend (ToolCallEvent) -> Unit,
        ): String = answer(messages, onToolCall)
    }
