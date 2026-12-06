package dev.insight.chat

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.service
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.content.ContentFactory
import com.intellij.util.messages.MessageBusConnection
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.review.ui.LinkedTextPane
import dev.insight.settings.ChatSettingsConfigurable
import dev.insight.ui.heading
import dev.insight.ui.onThemeChange
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.cancel
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.JButton
import javax.swing.JEditorPane
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.event.HyperlinkEvent

class ChatToolWindowFactory :
    ToolWindowFactory,
    DumbAware {
    override fun createToolWindowContent(
        project: Project,
        toolWindow: ToolWindow,
    ) {
        val panel = ChatPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        content.setDisposer(panel)
        content.preferredFocusableComponent = panel.input
        toolWindow.contentManager.addContent(content)
    }
}

class ChatPanel(
    private val project: Project,
    private val service: ChatSession = project.service<ChatService>(),
    private val chartMode: Boolean = false,
    private val scopeLabel: String? = null,
    private val title: String? = null,
    showFileTrace: Boolean = false,
    /** Show tool calls as one line each, without their results; for small floating chats. */
    private val compactTools: Boolean = false,
) : JPanel(BorderLayout(0, JBUI.scale(12))),
    Disposable {
    private val scope = uiCoroutineScope(project)
    private val transcript = ChatTranscriptPanel(JBUI.scale(8))

    /** The chart reference under the mouse, cleared before the transcript is rebuilt. */
    private var hovered: Pair<Int, Int>? = null
    private val scroll =
        JBScrollPane(transcript).apply {
            horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED
        }
    private val fileTrace = if (showFileTrace) FileTracePanel(project) else null
    val input =
        JBTextArea(3, 24).apply {
            lineWrap = true
            wrapStyleWord = true
            emptyText.text = "Ask a question… (@ to insert a file path)"
        }
    private val filePicker = ChatFilePicker(project, input)
    private val attachFile =
        JButton("Add file…").apply {
            toolTipText = "Find a project file and insert its relative path (or type @)"
            addActionListener { filePicker.open() }
        }
    private val send = JButton("Send")
    private val stop = JButton("Stop")
    private val clear = JButton("New chat")
    private val undoChart =
        JButton("Undo chart changes").apply {
            toolTipText = "Restore the chart (steps, expansion, scene and selection) to before the last reply changed it"
        }
    private val status = JLabel()
    private val modelPicker = ChatModelPicker(project, service)
    private val subscription: Disposable
    private val themeConnection: MessageBusConnection?
    private var forceScrollToBottom = false

    init {
        border = JBUI.Borders.empty(12)
        add(
            JPanel(BorderLayout(0, JBUI.scale(8))).apply {
                add(
                    JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                        add(heading(title ?: if (chartMode) "Chart Chat" else "Insight Chat"), BorderLayout.NORTH)
                        scopeLabel?.let { label -> add(JLabel(label).apply { toolTipText = label }, BorderLayout.SOUTH) }
                    },
                    BorderLayout.NORTH,
                )
                add(
                    JPanel(FlowLayout(FlowLayout.LEFT, 0, JBUI.scale(4))).apply {
                        add(clear)
                        if (chartMode) add(undoChart)
                        add(
                            JButton("LLM settings").apply {
                                addActionListener {
                                    ShowSettingsUtil.getInstance().showSettingsDialog(project, ChatSettingsConfigurable::class.java)
                                    render()
                                }
                            },
                        )
                    },
                    BorderLayout.CENTER,
                )
            },
            BorderLayout.NORTH,
        )
        add(
            fileTrace?.let { report ->
                JBTabbedPane().apply {
                    addTab("Chat", scroll)
                    addTab("Files", report)
                    setToolTipTextAt(1, "Files read, percentage of content read, and clickable line ranges")
                    addChangeListener { if (selectedComponent === report) report.render(service.fileTraces) }
                }
            } ?: scroll,
            BorderLayout.CENTER,
        )
        add(
            JPanel(BorderLayout(0, JBUI.scale(6))).apply {
                add(
                    JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                        add(modelPicker, BorderLayout.WEST)
                        add(status, BorderLayout.CENTER)
                    },
                    BorderLayout.NORTH,
                )
                add(
                    JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                        add(filePicker, BorderLayout.NORTH)
                        add(JBScrollPane(input), BorderLayout.CENTER)
                    },
                    BorderLayout.CENTER,
                )
                add(
                    JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                        add(attachFile, BorderLayout.WEST)
                        add(
                            JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
                                add(stop)
                                add(send)
                            },
                            BorderLayout.EAST,
                        )
                    },
                    BorderLayout.SOUTH,
                )
            },
            BorderLayout.SOUTH,
        )
        send.addActionListener { submit() }
        stop.addActionListener { service.stop() }
        clear.addActionListener {
            forceScrollToBottom = true
            service.clear()
        }
        undoChart.addActionListener { service.restoreChart() }
        input.getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke("ctrl ENTER"), "send")
        input.getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke("meta ENTER"), "send")
        input.actionMap.put(
            "send",
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) = submit()
            },
        )
        subscription = service.subscribe { render() }
        // Reply panes bake theme colors into their <style>, so rebuild them after a theme switch.
        themeConnection = if (chartMode) onThemeChange(this) { if (!disposed) render() } else null
        render()
    }

    private fun submit() {
        val text = input.text
        if (text.isBlank() || service.busy) return
        filePicker.close()
        input.text = ""
        forceScrollToBottom = true
        service.send(text)
    }

    private fun render() {
        fileTrace?.takeIf { it.isShowing || service.fileTraces.isEmpty() }?.render(service.fileTraces)
        hovered?.let { (revision, _) -> service.chartReferences?.hoverReference(revision, null) }
        hovered = null
        val stickToBottom = isScrollAtBottom(scroll)
        val shouldScroll = stickToBottom || forceScrollToBottom
        forceScrollToBottom = false
        transcript.removeAll()
        val messages = service.messages
        val lastReply = messages.indexOfLast { it.role == ChatRole.ASSISTANT }
        messages.forEachIndexed { index, message ->
            if (message.role == ChatRole.TOOL) {
                transcript.add(
                    ChatToolRow(
                        summary = message.text,
                        tooltip = message.toolCall?.let { "${it.name}(${it.arguments})" },
                        detail = message.toolCall?.result,
                        compact = compactTools,
                    ),
                )
                return@forEachIndexed
            }
            if (message.role == ChatRole.NOTICE) {
                transcript.add(
                    ChatMessageCard(
                        role = ChatRole.NOTICE,
                        body = plainTextArea(message.text).apply { foreground = UIUtil.getContextHelpForeground() },
                    ),
                )
                return@forEachIndexed
            }
            val chart = service.chartReferences?.takeIf { chartMode && message.role == ChatRole.ASSISTANT }
            val body =
                when {
                    chart != null -> replyPane(message, chart)
                    !chartMode && message.role == ChatRole.ASSISTANT ->
                        LinkedTextPane(project, scope).apply {
                            border = JBUI.Borders.empty(2, 0)
                            onRendered = { onMessageRendered() }
                            markdown = message.text
                        }
                    else -> plainTextArea(message.text)
                }
            transcript.add(
                ChatMessageCard(
                    role = message.role,
                    body = body,
                    rawMarkdown = message.text,
                    idPrefix = if (chartMode) "chart-chat" else "chat",
                    author = message.model,
                ),
            )
            if (index == lastReply && !service.busy && service.followups.isNotEmpty()) {
                transcript.add(
                    JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(4))).apply {
                        isOpaque = false
                        border = JBUI.Borders.empty(0, 4, 4, 4)
                        service.followups.forEach { question ->
                            add(
                                JButton(question).apply {
                                    font = JBUI.Fonts.smallFont()
                                    toolTipText = "Ask: $question"
                                    addActionListener {
                                        if (!service.busy) {
                                            forceScrollToBottom = true
                                            service.send(question)
                                        }
                                    }
                                },
                            )
                        }
                    },
                )
            }
        }
        if (service.busy) transcript.add(ChatBusyRow("Preparing response…"))
        send.isEnabled = !service.busy
        stop.isEnabled = service.busy
        clear.isEnabled = !service.busy
        undoChart.isEnabled = service.chartRestorable
        status.text = if (service.busy) "Preparing response…" else "Ctrl/⌘+Enter to send"
        modelPicker.sync()
        transcript.revalidate()
        scroll.revalidate()
        transcript.repaint()
        if (shouldScroll) {
            SwingUtilities.invokeLater {
                if (disposed) return@invokeLater
                // HTML panes know their wrapped height only once they have a width.
                if (chartMode) {
                    transcript.components.forEach { it.invalidate() }
                    scroll.validate()
                }
                scroll.verticalScrollBar.value = scroll.verticalScrollBar.maximum
            }
        }
    }

    private fun onMessageRendered() {
        if (disposed) return
        val atBottom = isScrollAtBottom(scroll)
        transcript.revalidate()
        scroll.revalidate()
        transcript.repaint()
        if (atBottom) {
            SwingUtilities.invokeLater {
                if (!disposed) scroll.verticalScrollBar.value = scroll.verticalScrollBar.maximum
            }
        }
    }

    private fun plainTextArea(value: String) =
        JBTextArea(value).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            isOpaque = false
            border = JBUI.Borders.empty(2, 0)
        }

    /**
     * An assistant reply with [[node:ID|Label]] references as links: everything else is escaped text. Clicking a reference
     * selects its step, hovering emphasises it; references are resolved against the reply's graph revision.
     */
    internal fun replyPane(
        message: ChatMessage,
        chart: ChartReferences,
    ): JEditorPane {
        val body =
            chatReferenceHtml(
                message.text,
                message.revision,
                beatTitle = { beat -> message.revision?.let { chart.beatTitle(it, beat, message.storyId) } },
            ) { node -> message.revision?.let { chart.referenceName(it, node) } }
        return JEditorPane().apply {
            editorKit = HTMLEditorKitBuilder().withWordWrapViewFactory().build()
            isEditable = false
            isOpaque = false
            border = JBUI.Borders.empty()
            putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
            font = UIUtil.getLabelFont()
            foreground = UIUtil.getLabelForeground()
            text = "<html><head><style>a { color: ${ColorUtil.toHtmlColor(JBUI.CurrentTheme.Link.Foreground.ENABLED)}; " +
                "background-color: ${ColorUtil.toHtmlColor(
                    referenceFill,
                )}; text-decoration: none; }</style></head><body>$body</body></html>"
            addHyperlinkListener { event ->
                parseChatBeatLink(event.description)?.let { (revision, beat) ->
                    if (event.eventType == HyperlinkEvent.EventType.ACTIVATED) {
                        service.openBeat(revision, beat, message.storyId)
                    }
                    return@addHyperlinkListener
                }
                val (revision, node) = parseChatReferenceLink(event.description) ?: return@addHyperlinkListener
                when (event.eventType) {
                    HyperlinkEvent.EventType.ACTIVATED -> service.openReference(revision, node)
                    HyperlinkEvent.EventType.ENTERED -> {
                        hovered = revision to node
                        chart.hoverReference(revision, node)
                    }
                    HyperlinkEvent.EventType.EXITED -> {
                        hovered = null
                        chart.hoverReference(revision, null)
                    }
                    else -> Unit
                }
            }
        }
    }

    private var disposed = false

    override fun dispose() {
        if (disposed) return
        disposed = true
        filePicker.dispose()
        hovered?.let { (revision, _) -> service.chartReferences?.hoverReference(revision, null) }
        subscription.dispose()
        themeConnection?.disconnect()
        scope.cancel()
        transcript.removeAll()
        input.text = ""
    }

    private companion object {
        val referenceFill = JBColor(Color(0xE8F0FE), Color(0x2E3A4F))
    }
}
