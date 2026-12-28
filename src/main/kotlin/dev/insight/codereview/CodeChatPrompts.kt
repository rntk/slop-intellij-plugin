package dev.insight.codereview

import dev.insight.agent.PROJECT_CONTEXT
import dev.insight.agent.ProjectToolDefinitions
import dev.insight.agent.asPromptTools
import dev.insight.chat.ChatPrompts
import dev.insight.chat.chatMessages
import dev.insight.chat.question
import dev.insight.llm.toPromptPreview
import dev.insight.model.RadarSymbolKind
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptGroups
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptTool
import dev.insight.review.ChatFocus
import dev.insight.review.ReviewPrompts
import dev.insight.review.combinedPreview

/** The chats of a code review and of its Code wall. */
internal object CodeChatPrompts {
    private const val REVIEW_ID = "code-review.chat"
    private const val WALL_FILE_ID = "code-review.wall-file-chat"
    private const val WALL_ID = "code-review.wall-canvas-chat"

    val REVIEW_SYSTEM =
        PromptPart(
            "$REVIEW_ID.system",
            "Review instructions",
            PromptRole.SYSTEM,
            "code-review-system.md",
            description = "Follows the assistant role.",
        )
    val REVIEW_QUESTION = ChatPrompts.questionPart(REVIEW_ID)
    val WALL_FILE_SYSTEM = PromptPart("$WALL_FILE_ID.system", "Instructions", PromptRole.SYSTEM, "code-wall-chat-system.md")
    val WALL_FILE_QUESTION = ChatPrompts.questionPart(WALL_FILE_ID)
    val WALL_SYSTEM = PromptPart("$WALL_ID.system", "Instructions", PromptRole.SYSTEM, "code-wall-canvas-chat-system.md")
    val WALL_QUESTION = ChatPrompts.questionPart(WALL_ID)

    private val wallTools = (CodeToolDefinitions.WALL_CHAT + ProjectToolDefinitions.CONTEXT).asPromptTools()

    val REVIEW =
        PromptPipeline(
            REVIEW_ID,
            "Code review chat",
            PromptGroups.CODE_REVIEW,
            "Answers questions about the code in a review's scope.",
            PromptApi.LLM,
            listOf(ChatPrompts.VISUAL_ASSISTANT, REVIEW_SYSTEM, PROJECT_CONTEXT, ReviewPrompts.CHAT_FOCUS, REVIEW_QUESTION),
            (CodeToolDefinitions.REVIEW + ProjectToolDefinitions.CONTEXT).asPromptTools(),
        ) { prompts ->
            val overview = codeOverview(CodeSamples.snapshot, emptyList(), emptyList(), emptyList(), summaries = null)

            fun sample(focus: ChatFocus?) =
                chatMessages(
                    codeReviewPrompt("src", prompts) + codeFocusPrompt(CodeSamples.snapshot, focus, prompts),
                    prompts.question(REVIEW_QUESTION)("Where are failed requests retried?"),
                    context = overview,
                    contextLabel = if (focus == null) CODE_SCOPE_LABEL else CODE_FOCUS_LABEL,
                ).toPromptPreview()
            combinedPreview(
                "whole scope" to sample(null),
                "opened on a file" to sample(ChatFocus(CodeSamples.client.path, listOf(CodeSamples.client.path))),
            )
        }

    val WALL_FILE =
        PromptPipeline(
            WALL_FILE_ID,
            "Code wall file chat",
            PromptGroups.CODE_REVIEW,
            "Answers questions about one file, in the chat beside it on the Code wall.",
            PromptApi.LLM,
            listOf(WALL_FILE_SYSTEM, PROJECT_CONTEXT, WALL_FILE_QUESTION),
            wallTools,
        ) { prompts ->
            chatMessages(
                codeWallChatPrompt(CodeSamples.client, "Retries failed requests.", "src", prompts),
                prompts.question(WALL_FILE_QUESTION)("Can this retry forever?"),
            ).toPromptPreview()
        }

    val WALL =
        PromptPipeline(
            WALL_ID,
            "Code wall chat",
            PromptGroups.CODE_REVIEW,
            "Answers questions about all the files the Code wall shows.",
            PromptApi.LLM,
            listOf(WALL_SYSTEM, PROJECT_CONTEXT, WALL_QUESTION),
            wallTools,
        ) { prompts ->
            chatMessages(
                codeWallCanvasChatPrompt(CodeSamples.snapshot.files, "src", prompts),
                prompts.question(WALL_QUESTION)("How do these files work together?"),
            ).toPromptPreview()
        }
}

/** The chat about one block of the Code heatmap or of Code match, which differ in their instructions. */
internal class HeatChatPipeline private constructor(
    id: String,
    title: String,
    description: String,
    resource: String,
    tools: List<PromptTool>,
    private val reference: CodeMatchReference?,
) {
    val system = PromptPart("$id.system", "Instructions", PromptRole.SYSTEM, resource)
    val question = ChatPrompts.questionPart(id)

    val pipeline =
        PromptPipeline(id, title, PromptGroups.CODE_REVIEW, description, PromptApi.LLM, listOf(system, question), tools) { prompts ->
            val file = CodeSamples.client
            val block = HeatBlock(file.path, file.absolutePath, "send", RadarSymbolKind.FUNCTION, 1..1, file.lines(1..1))
            val target =
                HeatChatTarget(
                    block,
                    HeatFile(file.path, file.absolutePath, file.text, listOf(block)),
                    "Where are failed requests retried?",
                    score = 0.8,
                    failure = null,
                    threshold = 0.5,
                    reference = reference,
                )
            chatMessages(heatChatPrompt(target, prompts), prompts.question(question)("Why did this score so high?")).toPromptPreview()
        }

    companion object {
        private val tools = ProjectToolDefinitions.CONTEXT.asPromptTools()

        val HEATMAP =
            HeatChatPipeline(
                "code-review.heatmap-chat",
                "Code heatmap chat",
                "Answers questions about one block of the Code heatmap.",
                "code-heatmap-chat-system.md",
                tools,
                reference = null,
            )
        val MATCH =
            HeatChatPipeline(
                "code-review.code-match-chat",
                "Code match chat",
                "Answers questions about one block of Code match.",
                "code-match-chat-system.md",
                tools,
                CodeMatchReference("fun <T> retry(block: () -> T): T", "retry", "src/Retry.kt"),
            )

        fun of(target: HeatChatTarget): HeatChatPipeline = if (target.reference != null) MATCH else HEATMAP
    }
}
