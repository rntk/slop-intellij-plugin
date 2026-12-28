package dev.insight.chat

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.prompts.PromptCustomization
import dev.insight.prompts.Prompts
import dev.insight.testing.runBlockingWithTimeout

@Suppress("ktlint:standard:function-naming")
class ProjectChatPromptsTest : BasePlatformTestCase() {
    private fun request(
        prompts: Prompts,
        vararg messages: ChatMessage,
    ): CompletionRequest =
        runBlockingWithTimeout {
            val requests = mutableListOf<CompletionRequest>()
            projectChatBackend({ requests.add(it).let { Completion("ok") } }, projectTools(project), prompts).reply(messages.toList())
            requests.single()
        }

    fun `test the declared tools are the tools of the chat`() {
        assertEquals(projectTools(project).map { it.definition }, projectToolDefinitions)
        assertEquals(projectToolDefinitions.map { it.name }, ProjectChatPrompts.PIPELINE.tools.map { it.name })
    }

    fun `test edits reach the request and leave the history alone`() {
        val pipeline = ProjectChatPrompts.PIPELINE
        val prompts =
            Prompts(
                PromptCustomization.EMPTY
                    .withText(ChatPrompts.VISUAL_ASSISTANT, "Role")
                    .withText(ProjectChatPrompts.SYSTEM, "Rules")
                    .withText(ProjectChatPrompts.QUESTION, "Briefly: {{question}}")
                    .withToolEnabled(pipeline, pipeline.tools.single { it.name == "open_file" }, false),
            )
        val request =
            request(
                prompts,
                ChatMessage(ChatRole.USER, "First"),
                ChatMessage(ChatRole.ASSISTANT, "Reply"),
                ChatMessage(ChatRole.USER, "Second {{x}}"),
            )
        assertEquals(listOf("Role\n\nRules", "First", "Reply", "Briefly: Second {{x}}"), request.messages.map { it.content })
        assertEquals(listOf("list_files", "read_file", "search_text", "point_to_code"), request.tools.map { it.name })
    }

    fun `test the question is sent as typed by default`() {
        val request = request(Prompts.BUNDLED, ChatMessage(ChatRole.USER, " Why {{x}}?\n"))
        assertEquals(" Why {{x}}?\n", request.messages.last().content)
        assertEquals(projectToolDefinitions, request.tools)
    }
}
