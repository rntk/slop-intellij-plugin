package dev.insight.chat

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.JBUI
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.applyTo
import dev.insight.agent.projectFileTools
import dev.insight.llm.CompletionFn
import dev.insight.prompts.Prompts
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredChatBudget
import dev.insight.settings.configuredPrompts
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.cancel

internal fun openReportSelectionChat(
    project: Project,
    excerpt: String,
    parent: Disposable,
) {
    val scope = uiCoroutineScope(project)
    val session =
        ChatSession(project, scope, backendFactory = {
            val client = ChatSettings.getInstance().createClient()
            reportSelectionChatBackend(
                client::complete,
                projectFileTools(project),
                excerpt,
                configuredPrompts(),
                configuredChatBudget(ChatProfile.ASSISTANT),
            )
        }, welcome = "Ask a question about the selected report text.")
    val panel =
        ChatPanel(project, session, title = "Report Chat", compactTools = true).apply {
            preferredSize = JBUI.size(640, 460)
        }
    val popup =
        JBPopupFactory
            .getInstance()
            .createComponentPopupBuilder(panel, panel.input)
            .setTitle("Report Selection")
            .setRequestFocus(true)
            .setFocusable(true)
            .setMovable(true)
            .setResizable(true)
            .setCancelOnClickOutside(false)
            .setCancelOnOtherWindowOpen(false)
            .setCancelOnWindowDeactivation(false)
            .setCancelButton(IconButton("Close report chat", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered))
            .createPopup()
    Disposer.register(parent, popup)
    Disposer.register(popup, panel)
    Disposer.register(
        popup,
        Disposable {
            session.discard()
            scope.cancel()
        },
    )
    popup.showCenteredInCurrentWindow(project)
}

/** One turn of the chat about [excerpt] with the texts and tools of [prompts]. */
internal fun reportSelectionChatBackend(
    complete: CompletionFn,
    tools: List<ChatTool>,
    excerpt: String,
    prompts: Prompts,
    budget: ChatBudget = ChatBudget.of(ChatProfile.ASSISTANT),
): ChatBackend =
    LlmChatBackend(
        complete,
        prompts.tools(ReportChatPrompts.PIPELINE).applyTo(tools),
        prompts.text(ReportChatPrompts.SYSTEM),
        budget,
        context = { excerpt },
        contextLabel = REPORT_CONTEXT_LABEL,
        userPrompt = prompts.question(ReportChatPrompts.QUESTION),
    )
