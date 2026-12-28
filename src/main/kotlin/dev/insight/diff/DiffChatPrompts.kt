package dev.insight.diff

import dev.insight.agent.PROJECT_CONTEXT
import dev.insight.agent.ProjectToolDefinitions
import dev.insight.agent.asPromptTools
import dev.insight.chat.ChatPrompts
import dev.insight.chat.chatMessages
import dev.insight.chat.question
import dev.insight.llm.toPromptPreview
import dev.insight.model.ReviewFile
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptGroups
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptRole
import dev.insight.review.ChatFocus
import dev.insight.review.ReviewPrompts
import dev.insight.review.combinedPreview

/** The chats of a diff review and of its Diffs wall. */
internal object DiffChatPrompts {
    private const val REVIEW_ID = "diff-review.chat"
    private const val FILE_ID = "diff-review.wall-chat"
    private const val WALL_ID = "diff-review.wall-canvas-chat"

    val REVIEW_SYSTEM =
        PromptPart(
            "$REVIEW_ID.system",
            "Review instructions",
            PromptRole.SYSTEM,
            "diff-review-system.md",
            description = "Follows the assistant role.",
        )
    val REVIEW_QUESTION = ChatPrompts.questionPart(REVIEW_ID)

    val REVIEW =
        PromptPipeline(
            REVIEW_ID,
            "Diff chat",
            PromptGroups.DIFF_REVIEW,
            "Answers questions about the changes under review, or about the files the chat was opened on.",
            PromptApi.LLM,
            listOf(ChatPrompts.VISUAL_ASSISTANT, REVIEW_SYSTEM, PROJECT_CONTEXT, ReviewPrompts.CHAT_FOCUS, REVIEW_QUESTION),
            (DiffToolDefinitions.REVIEW_CHAT + ProjectToolDefinitions.CONTEXT).asPromptTools(),
        ) { prompts ->
            fun sample(focus: ChatFocus?) =
                chatMessages(
                    diffChatPrompt(SAMPLE_CHANGE, focus, prompts),
                    prompts.question(REVIEW_QUESTION)("Can this retry forever?"),
                    context = diffStateResult(ReviewSnapshot(SAMPLE_CHANGE, emptyList()), emptyList(), emptyList(), 0, 0),
                    contextLabel = if (focus == null) DIFF_CONTEXT_LABEL else DIFF_FOCUS_LABEL,
                ).toPromptPreview()
            combinedPreview(
                "whole change" to sample(null),
                "opened on a file" to sample(ChatFocus(SAMPLE_CHANGE.first().path, listOf(SAMPLE_CHANGE.first().path))),
            )
        }

    val WALL_FILE_SYSTEM =
        PromptPart(
            "$FILE_ID.system",
            "Role",
            PromptRole.SYSTEM,
            "diff-wall-chat-system.md",
            description = "Opens the system prompt. The file and its diff follow at the end.",
        )
    val WALL_FILE_QUESTION = ChatPrompts.questionPart(FILE_ID)

    /** Also the chat about an unchanged file that was added to the wall. */
    val WALL_FILE =
        PromptPipeline(
            FILE_ID,
            "Diffs wall file chat",
            PromptGroups.DIFF_REVIEW,
            "Answers questions about one file on the Diffs wall.",
            PromptApi.LLM,
            listOf(WALL_FILE_SYSTEM, ReviewPrompts.DIFF_CHAT_RULES, WALL_FILE_QUESTION),
            (DiffToolDefinitions.WALL_CHAT + ProjectToolDefinitions.CONTEXT).asPromptTools(),
        ) { prompts ->
            chatMessages(
                wallChatPrompt(SAMPLE_CHANGE.first(), "Retries failed requests.", SAMPLE_COMPARISON, prompts),
                prompts.question(WALL_FILE_QUESTION)("Can this retry forever?"),
            ).toPromptPreview()
        }

    val WALL_CANVAS_SYSTEM =
        PromptPart(
            "$WALL_ID.system",
            "Role",
            PromptRole.SYSTEM,
            "diff-wall-canvas-chat-system.md",
            description = "Opens the system prompt. The diffs on the wall follow at the end.",
        )
    val WALL_CANVAS_QUESTION = ChatPrompts.questionPart(WALL_ID)

    val WALL_CANVAS =
        PromptPipeline(
            WALL_ID,
            "Diffs wall chat",
            PromptGroups.DIFF_REVIEW,
            "Answers questions about all the diffs on the Diffs wall.",
            PromptApi.LLM,
            listOf(WALL_CANVAS_SYSTEM, ReviewPrompts.DIFF_CHAT_RULES, WALL_CANVAS_QUESTION),
            (DiffToolDefinitions.WALL_CHAT + ProjectToolDefinitions.CONTEXT).asPromptTools(),
        ) { prompts ->
            chatMessages(
                wallCanvasChatPrompt(SAMPLE_CHANGE, SAMPLE_COMPARISON, prompts),
                prompts.question(WALL_CANVAS_QUESTION)("Is every caller updated?"),
            ).toPromptPreview()
        }
}

/** What the context sent with the review chat's questions is called: the whole change, or what the chat is focused on. */
internal const val DIFF_CONTEXT_LABEL = "Current diff snapshot"
internal const val DIFF_FOCUS_LABEL = "Current focus snapshot"

internal const val SAMPLE_COMPARISON = "HEAD → Working tree"

/** A small change for prompt previews: a function that now retries, and its caller. */
internal val SAMPLE_CHANGE =
    listOf(
        sampleFile(
            "src/Client.kt",
            "@@ -1,2 +1,2 @@ class Client\n-fun send(request: Request) = transport.execute(request)\n" +
                "+fun send(request: Request, times: Int) = retry(times) { transport.execute(request) }\n \n",
            before = "fun send(request: Request) = transport.execute(request)\n\n",
            after = "fun send(request: Request, times: Int) = retry(times) { transport.execute(request) }\n\n",
        ),
        sampleFile(
            "src/Orders.kt",
            "@@ -8,1 +8,1 @@ class Orders\n-client.send(order)\n+client.send(order, times = 3)\n",
            before = "\n".repeat(7) + "client.send(order)\n",
            after = "\n".repeat(7) + "client.send(order, times = 3)\n",
        ),
    )

private fun sampleFile(
    path: String,
    patch: String,
    before: String,
    after: String,
) = ReviewFile(path, "/project/$path", null, "modified", patch, "sample", before, after)
