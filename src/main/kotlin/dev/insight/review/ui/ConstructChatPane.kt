package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolCallEvent
import dev.insight.llm.CompletionFn
import dev.insight.review.constructs.ConstructChatScope
import dev.insight.review.constructs.ConstructChatTarget
import dev.insight.review.constructs.constructChatBackend
import dev.insight.review.constructs.constructChatText
import dev.insight.review.constructs.constructChatWelcome
import dev.insight.review.wall.WallChatDock
import dev.insight.review.wall.WallChatPanel
import dev.insight.review.wall.WallChats
import dev.insight.settings.configuredChatBudget
import dev.insight.settings.configuredPrompts
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The source viewer of the Browse tab with the LLM chat docked beside it, scoped to either one occurrence or its file, with
 * project read/list tools.
 */
internal class ConstructChatPane(
    private val project: Project?,
    viewer: JComponent,
    private val completion: suspend () -> CompletionFn?,
    private val chatTools: () -> List<ChatTool>,
    /** The source behind a scope as currently shown; called on the EDT for each reply. */
    private val target: (ConstructChatScope) -> ConstructChatTarget,
) : Disposable {
    private val chatScope = lazy { uiCoroutineScope(project) }
    private val chatScopes = LinkedHashMap<String, ConstructChatScope>()
    private val chats =
        lazy {
            project?.let { p ->
                WallChats(
                    project = p,
                    scope = chatScope.value,
                    backend = ::chatBackend,
                    welcome = { key -> chatScopes[key]?.let(::constructChatWelcome) ?: "Ask about these constructs." },
                    subject = { key -> chatScopes[key]?.subject ?: key },
                )
            }
        }
    private val chatTitle =
        JBLabel().apply {
            name = "constructs-chat-title"
            font = JBFont.label().asBold()
            border = JBUI.Borders.empty(6, 10, 0, 10)
        }
    val component =
        JBSplitter(false, 0.58f).apply {
            firstComponent = viewer
        }
    private val chatDock: WallChatDock =
        WallChatDock(
            JPanel().apply {
                name = "constructs-chat-dock"
                minimumSize = Dimension(JBUI.scale(260), 0)
            },
            header = chatTitle,
            split = component,
            onClose = ::hide,
        )

    val shownKey: String? get() = chatDock.shownKey

    fun window(key: String): WallChatPanel? = chatDock.window(key)

    fun toggle(scope: ConstructChatScope) {
        if (chatDock.shownKey == scope.key) hide() else open(scope)
    }

    fun open(scope: ConstructChatScope) {
        val wallChats = chats.value ?: return
        chatScopes[scope.key] = scope
        val text = constructChatText(scope)
        chatTitle.text = text.title
        chatTitle.toolTipText = text.titleTooltip
        chatDock.show(scope.key) { close ->
            WallChatPanel(
                path = scope.key,
                chats = wallChats,
                words = text,
                id = "constructs",
                onClose = close,
            )
        }
    }

    fun hide() {
        chatDock.hide()
    }

    private fun chatBackend(key: String): ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String {
                val context =
                    withContext(Dispatchers.EDT) { chatScopes[key]?.let(target) }
                        ?: return "The selected construct context is no longer available."
                val complete =
                    completion()
                        ?: return "No LLM model is configured. Set one up in Insight Chat settings."
                val budget = configuredChatBudget(ChatProfile.FOCUSED)
                return constructChatBackend(context, complete, chatTools(), configuredPrompts(), budget).reply(messages, onToolCall)
            }
        }

    override fun dispose() {
        Disposer.dispose(chatDock)
        if (chats.isInitialized()) chats.value?.let(Disposer::dispose)
        if (chatScope.isInitialized()) chatScope.value.cancel()
    }
}
