package dev.insight.canvas

import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.applyTo
import dev.insight.chat.LlmChatBackend
import dev.insight.chat.question
import dev.insight.llm.CompletionFn
import dev.insight.prompts.Prompts

/** What the context sent with the questions of [cardId]'s chat is called. */
internal fun canvasContextLabel(cardId: String) = if (cardId == CANVAS_ROOT) "Canvas file" else "Canvas chain"

/** One turn of [cardId]'s chat with the texts and tools of [prompts]. */
internal fun canvasCardChatBackend(
    complete: CompletionFn,
    actions: CanvasActions,
    cardId: String,
    projectTools: List<ChatTool>,
    prompts: Prompts,
    budget: ChatBudget = ChatBudget.of(ChatProfile.FOCUSED),
): ChatBackend {
    val canvas = canvasToolRegistry(actions, cardId)
    val policy = prompts.tools(CanvasChatPrompts.PIPELINE)
    return LlmChatBackend(
        complete,
        policy.applyTo(projectTools + canvas.select(*CANVAS_CHAT_TOOLS.toTypedArray())),
        prompts.text(CanvasChatPrompts.SYSTEM),
        budget,
        context = { canvasChainContext(actions.session, cardId, actions.source(CANVAS_ROOT)) },
        images = { canvasContextImages(actions.session, cardId) },
        contextLabel = canvasContextLabel(cardId),
        registry = policy.applyTo(canvas),
        userPrompt = prompts.question(CanvasChatPrompts.QUESTION),
    )
}
