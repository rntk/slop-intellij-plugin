package dev.insight.chat

import com.intellij.openapi.project.Project
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.applyTo
import dev.insight.llm.CompletionFn
import dev.insight.prompts.Prompts
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredChatBudget
import dev.insight.settings.configuredPrompts

/** Creates a backend for each turn on IO; owned UI resources are cleared/disposed on the EDT. */
fun interface ChatBackendFactory {
    fun create(): ChatBackend

    fun clear() {}

    fun dispose() {}
}

/** Sidebar backend policy and its conversation's source viewer. */
internal class ProjectChatBackendFactory(
    private val project: Project,
) : ChatBackendFactory {
    private val sourcePoints = SourcePoints(project, "Chat")

    override fun create(): ChatBackend {
        val client = ChatSettings.getInstance().createClient()
        return projectChatBackend(
            client::complete,
            projectTools(project, sourcePoints),
            configuredPrompts(),
            configuredChatBudget(ChatProfile.ASSISTANT),
        )
    }

    override fun clear() = sourcePoints.clear()

    override fun dispose() = sourcePoints.dispose()
}

/** One turn of the project chat with the texts and tools of [prompts]. */
internal fun projectChatBackend(
    complete: CompletionFn,
    tools: List<ChatTool>,
    prompts: Prompts,
    budget: ChatBudget = ChatBudget.of(ChatProfile.ASSISTANT),
): ChatBackend =
    LlmChatBackend(
        complete,
        prompts.tools(ProjectChatPrompts.PIPELINE).applyTo(tools),
        projectChatSystemPrompt(prompts),
        budget,
        userPrompt = prompts.question(ProjectChatPrompts.QUESTION),
    )
