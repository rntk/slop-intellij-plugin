package dev.insight.chat

import dev.insight.agent.ProjectToolDefinitions
import dev.insight.agent.asPromptTools
import dev.insight.llm.toPromptPreview
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptContributor
import dev.insight.prompts.PromptGroups
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptVariable
import dev.insight.prompts.Prompts

/** Prompt parts that chats of several features share. */
internal object ChatPrompts {
    /** Role and presentation policy for interactive chats, independent of any particular visual tool. */
    val VISUAL_ASSISTANT =
        PromptPart(
            "chat.visual-assistant",
            "Assistant role",
            PromptRole.SYSTEM,
            "visual-code-assistant.md",
            description = "Opens the system prompt of the project chat and the review chats.",
        )

    /** The USER part of the chat pipeline [pipelineId]. Each chat has its own; fill it in with [question]. */
    fun questionPart(pipelineId: String) =
        PromptPart(
            "$pipelineId.question",
            "Question",
            PromptRole.USER,
            "chat-question.md",
            listOf(PromptVariable("question", "What the reader typed.")),
            "Wraps the newest question. Earlier questions are sent as they were typed.",
        )
}

/** Wraps a chat's newest question in [part], made with [ChatPrompts.questionPart]. For [LlmChatBackend]'s `userPrompt`. */
internal fun Prompts.question(part: PromptPart): (String) -> String = { render(part, mapOf("question" to it)) }

/** The project chat, and the example to copy for other chats. */
internal object ProjectChatPrompts {
    private const val ID = "chat.project"

    val SYSTEM =
        PromptPart("$ID.system", "Project instructions", PromptRole.SYSTEM, "project-chat.md", description = "Follows the assistant role.")
    val QUESTION = ChatPrompts.questionPart(ID)

    val PIPELINE =
        PromptPipeline(
            ID,
            "Project chat",
            PromptGroups.CHATS,
            "Answers questions about the open project with read-only tools.",
            PromptApi.LLM,
            listOf(ChatPrompts.VISUAL_ASSISTANT, SYSTEM, QUESTION),
            projectToolDefinitions.asPromptTools(),
        ) { prompts ->
            chatMessages(projectChatSystemPrompt(prompts), prompts.question(QUESTION)("Where are failed requests retried?"))
                .toPromptPreview()
        }
}

internal fun projectChatSystemPrompt(prompts: Prompts): String =
    prompts.text(ChatPrompts.VISUAL_ASSISTANT) + "\n\n" + prompts.text(ProjectChatPrompts.SYSTEM)

internal const val REPORT_CONTEXT_LABEL = "Selected report text"

/** The chat about a passage selected in a report. */
internal object ReportChatPrompts {
    private const val ID = "chat.report-selection"

    val SYSTEM = PromptPart("$ID.system", "Instructions", PromptRole.SYSTEM, "report-selection-chat.md")
    val QUESTION = ChatPrompts.questionPart(ID)

    val PIPELINE =
        PromptPipeline(
            ID,
            "Report selection chat",
            PromptGroups.CHATS,
            "Answers questions about text selected in a report.",
            PromptApi.LLM,
            listOf(SYSTEM, QUESTION),
            listOf(ProjectToolDefinitions.LIST_FILES, ProjectToolDefinitions.READ_FILE).asPromptTools(),
        ) { prompts ->
            chatMessages(
                prompts.text(SYSTEM),
                prompts.question(QUESTION)("Is this still true?"),
                context = "Failed requests are retried three times.",
                contextLabel = REPORT_CONTEXT_LABEL,
            ).toPromptPreview()
        }
}

internal class ChatPromptContributor : PromptContributor {
    override fun pipelines(): List<PromptPipeline> = listOf(ProjectChatPrompts.PIPELINE, ReportChatPrompts.PIPELINE)
}
