package dev.insight.canvas

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.insight.agent.ChatBackend
import dev.insight.chat.ChatBackendFactory
import dev.insight.chat.ChatModelPicker
import dev.insight.chat.ChatSession
import dev.insight.chat.ChatTranscriptPanel
import dev.insight.chat.ConversationModelTarget
import dev.insight.linkedtext.LinkedTextNavigator
import dev.insight.linkedtext.LinkedTextPane
import dev.insight.ui.accessibleAs
import kotlinx.coroutines.CoroutineScope
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/** What the board assistant's panel shows before the first question. */
internal const val CANVAS_ASSISTANT_WELCOME =
    "Ask about the whole board — e.g. how is this function used? I can trace callers, open and point at cards, and " +
        "ask a card's chat."

/**
 * The board assistant's side panel: its conversation drawn like a card chat's (questions in bubbles, tool calls as
 * muted lines, replies whose links lead to code on the canvas through [navigator] and whose card mentions, such as
 * "card <id>", become links in the text that [focusCard] moves to), the input (Enter sends, Shift+Enter adds a
 * line), Send or Stop, New conversation, and pickers for the orchestrator's and the subagents' models. Messages and
 * draft are kept in [model]; [backend] answers each question, given the subagents' model id (null: the orchestrator's).
 * [onHide] closes the panel and [onLeave] returns focus to the canvas.
 */
internal class CanvasAssistantView(
    private val project: Project,
    private val scope: CoroutineScope,
    private val model: CanvasSessionModel,
    backend: (subagentModel: String?) -> ChatBackend,
    private val navigator: () -> LinkedTextNavigator,
    private val focusCard: (String) -> Unit,
    private val onHide: () -> Unit,
    private val onLeave: () -> Unit,
) : JPanel(BorderLayout()),
    Disposable {
    /** The subagents' model, chosen with [subagentPicker]; kept in memory like the orchestrator's [ChatSession.modelId]. */
    internal val subagentModel = SubagentModelTarget()

    /** The conversation; restored from the session, saved to it after every change. */
    internal val chat =
        ChatSession(
            project,
            scope,
            ChatBackendFactory { backend(subagentModel.effectiveId) },
            welcome = CANVAS_ASSISTANT_WELCOME,
            restored =
                model.session.assistant.messages
                    .toChatMessages(),
        )

    /** What the reply waits on outside the transcript, such as a card's chat, shown as a running tool line; null when none. */
    internal var activity: String? = null
        set(value) {
            if (field == value) return
            field = value
            render()
        }

    private val look =
        object : CanvasChatLook {
            override fun <T : JComponent> font(
                component: T,
                base: Font,
            ): T = component.apply { font = base }

            override fun scaled(value: Int) = JBUI.scale(value)

            override fun linkedText(): LinkedTextPane =
                LinkedTextPane(project, scope).apply {
                    navigator = CanvasCardLinkNavigator(this@CanvasAssistantView.navigator(), { model.session }, focusCard)
                    onRendered = {
                        transcript.revalidate()
                        transcript.repaint()
                    }
                }

            override fun linkCards(markdown: String) = canvasLinkCardMentions(markdown, model.session)
        }

    private val transcript = ChatTranscriptPanel { JBUI.scale(8) }
    private val transcriptScroll =
        JBScrollPane(transcript).apply {
            horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED
            border = JBUI.Borders.empty()
            viewportBorder = JBUI.Borders.empty(8, 10)
        }
    private val busy =
        JLabel("Working…", AnimatedIcon.Default(), SwingConstants.LEFT).apply {
            name = "canvas-assistant-busy"
            font = JBUI.Fonts.smallFont()
            foreground = UIUtil.getContextHelpForeground()
            isVisible = false
        }

    internal val input =
        object : JBTextArea(model.session.assistant.draft, 3, 0) {
            // Swing uses the current width as the wrapped text area's minimum after layout.
            override fun getMinimumSize() = Dimension(0, super.getMinimumSize().height)
        }.apply {
            name = "canvas-assistant-input"
            lineWrap = true
            wrapStyleWord = true
            font = UIUtil.getLabelFont()
            accessibleAs("Board assistant message")
            emptyText.text = "Ask about the whole board"
            toolTipText = "Enter sends · Shift+Enter adds a line · Esc returns to the canvas"
            border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(JBColor.border()), JBUI.Borders.empty(4, 6))
        }

    /** Sends the draft, or stops the running reply. */
    private val sendOrStop =
        ActionLink("Send") { if (chat.busy) chat.stop() else submit() }.apply { name = "canvas-assistant-send" }

    private val newConversation =
        ActionLink("New conversation") { clear() }.apply {
            name = "canvas-assistant-clear"
            toolTipText = "Stop any reply and start the conversation over"
            font = JBUI.Fonts.smallFont()
        }

    private val modelPicker =
        ChatModelPicker(project, ConversationModelTarget({ chat }, prefix = "Orchestrator: ")).apply {
            name = "canvas-assistant-model"
            font = JBUI.Fonts.smallFont()
            horizontalAlignment = SwingConstants.LEFT
            minimumSize = Dimension(0, preferredSize.height)
        }

    private val subagentPicker =
        ChatModelPicker(project, subagentModel).apply {
            name = "canvas-assistant-subagent-model"
            font = JBUI.Fonts.smallFont()
            horizontalAlignment = SwingConstants.LEFT
            minimumSize = Dimension(0, preferredSize.height)
        }

    private var syncing = false
    private val subscription =
        chat.subscribe {
            model.setAssistantMessages(savedMessages(chat.messages), streaming = chat.busy)
            subagentPicker.sync()
            render()
        }

    init {
        name = "canvas-assistant"
        val title =
            JLabel("Board assistant").apply {
                font = JBUI.Fonts.label().deriveFont(Font.BOLD)
            }
        val hide =
            ActionLink("Hide") { onHide() }.apply {
                name = "canvas-assistant-hide"
                toolTipText = "Hide the board assistant; the conversation is kept"
                font = JBUI.Fonts.smallFont()
            }
        add(
            JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(6, 10))
                add(title, BorderLayout.WEST)
                add(
                    JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(10), 0)).apply {
                        isOpaque = false
                        add(newConversation)
                        add(hide)
                    },
                    BorderLayout.EAST,
                )
            },
            BorderLayout.NORTH,
        )
        add(transcriptScroll, BorderLayout.CENTER)
        add(
            JPanel(BorderLayout(JBUI.scale(6), JBUI.scale(2))).apply {
                border = JBUI.Borders.empty(6, 10, 8, 10)
                add(busy, BorderLayout.NORTH)
                add(input, BorderLayout.CENTER)
                add(
                    JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(12), 0)).apply {
                        isOpaque = false
                        add(modelPicker)
                        add(subagentPicker)
                    },
                    BorderLayout.SOUTH,
                )
                add(
                    JPanel(BorderLayout()).apply {
                        isOpaque = false
                        add(sendOrStop, BorderLayout.SOUTH)
                    },
                    BorderLayout.EAST,
                )
            },
            BorderLayout.SOUTH,
        )
        input.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke("ENTER"), "canvas-assistant-send")
        input.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke("shift ENTER"), "insert-break")
        input.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke("ESCAPE"), "canvas-assistant-leave")
        input.actionMap.put(
            "canvas-assistant-send",
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) = submit()
            },
        )
        input.actionMap.put(
            "canvas-assistant-leave",
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) = onLeave()
            },
        )
        input.document.addDocumentListener(
            object : DocumentListener {
                override fun insertUpdate(e: DocumentEvent) = changed()

                override fun removeUpdate(e: DocumentEvent) = changed()

                override fun changedUpdate(e: DocumentEvent) = changed()

                private fun changed() {
                    if (!syncing) model.setAssistantDraft(input.text)
                }
            },
        )
        render()
    }

    /** Asks the assistant [text], as Enter in the input does. */
    fun send(text: String) = chat.send(text)

    /** Stops the running reply, as Stop does. */
    fun stop() = chat.stop()

    /** Stops any reply and starts the conversation over. */
    fun clear() = chat.restart(CANVAS_ASSISTANT_WELCOME)

    fun focusInput() {
        input.requestFocusInWindow()
    }

    private fun submit() {
        val text = input.text
        if (text.isBlank() || chat.busy) return
        syncing = true
        try {
            input.text = ""
        } finally {
            syncing = false
        }
        model.setAssistantDraft("")
        send(text)
    }

    private fun render() {
        transcript.removeAll()
        // The welcome notice is the first message; the placeholder below says it while the conversation is empty.
        val lines = canvasTranscript(chat.messages.drop(1))
        if (lines.isEmpty()) {
            transcript.add(
                wrappedText(CANVAS_ASSISTANT_WELCOME).apply {
                    name = "canvas-assistant-welcome"
                    foreground = UIUtil.getContextHelpForeground()
                },
            )
        }
        for (line in lines) transcript.add(canvasChatLineComponent(line, look))
        activity?.let { waiting ->
            transcript.add(
                JLabel("Tool · $waiting", AnimatedIcon.Default(), SwingConstants.LEFT).apply {
                    name = "canvas-assistant-activity"
                    font = JBUI.Fonts.smallFont()
                    foreground = UIUtil.getContextHelpForeground()
                },
            )
        }
        busy.isVisible = chat.busy
        modelPicker.sync()
        sendOrStop.text = if (chat.busy) "Stop" else "Send"
        sendOrStop.toolTipText = if (chat.busy) "Stop the reply" else "Send (Enter)"
        newConversation.isEnabled = lines.isNotEmpty() || chat.busy
        transcript.revalidate()
        transcript.repaint()
        // Keep the latest message in view.
        SwingUtilities.invokeLater {
            val bar = transcriptScroll.verticalScrollBar
            bar.value = bar.maximum
        }
    }

    override fun dispose() {
        subscription.dispose()
        chat.discard()
    }
}
