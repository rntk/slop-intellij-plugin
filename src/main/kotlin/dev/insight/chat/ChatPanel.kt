package dev.insight.chat

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.service
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.linkedtext.ContextualLinkedTextNavigator
import dev.insight.linkedtext.LinkedTextNavigator
import dev.insight.linkedtext.LinkedTextPane
import dev.insight.linkedtext.SummaryTextLinkContext
import dev.insight.linkedtext.installSummaryTextLinks
import dev.insight.linkedtext.summaryTextLinks
import dev.insight.linkedtext.summaryTextNavigator
import dev.insight.settings.ChatSettingsConfigurable
import dev.insight.ui.heading
import dev.insight.ui.installContextKeys
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.cancel
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

class ChatPanel(
    private val project: Project,
    private val service: ChatSession = project.service<ChatService>(),
    private val scopeLabel: String? = null,
    private val title: String? = null,
    showFileTrace: Boolean = false,
    /** Show tool calls as one line each, without their results; for small floating chats. */
    private val compactTools: Boolean = false,
) : JPanel(BorderLayout(0, JBUI.scale(12))),
    Disposable {
    private val scope = uiCoroutineScope(project)
    private val transcript = ChatTranscriptPanel(JBUI.scale(8))
    private val scroll =
        JBScrollPane(transcript).apply {
            horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED
        }

    /** Where links in the assistant's replies lead; null opens them in the editor. */
    internal var linkNavigator: LinkedTextNavigator? = null
        set(value) {
            field = value
            rows.clear()
            render()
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
    private val status = JLabel()
    private val modelPicker = ChatModelPicker(project, service)
    private val subscription: Disposable
    private var forceScrollToBottom = false
    private val rows = TranscriptRows<ChatMessage>(transcript)
    private val busyRow = ChatBusyRow("Preparing response…")
    private val bodies =
        ViewportBodies(scroll, transcript, followEnd = true, active = { !disposed }) { (it as? ChatMessageCard)?.deferredBody }

    init {
        border = JBUI.Borders.empty(12)
        add(
            JPanel(BorderLayout(0, JBUI.scale(8))).apply {
                add(
                    JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                        add(heading(title ?: "Insight Chat"), BorderLayout.NORTH)
                        scopeLabel?.let { label -> add(JLabel(label).apply { toolTipText = label }, BorderLayout.SOUTH) }
                    },
                    BorderLayout.NORTH,
                )
                add(
                    JPanel(FlowLayout(FlowLayout.LEFT, 0, JBUI.scale(4))).apply {
                        add(clear)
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
        input.getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke("ctrl ENTER"), "send")
        input.getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke("meta ENTER"), "send")
        input.actionMap.put(
            "send",
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) = submit()
            },
        )
        subscription = service.subscribe { render() }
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
        val stickToBottom = isScrollAtBottom(scroll)
        val shouldScroll = stickToBottom || forceScrollToBottom
        forceScrollToBottom = false
        // A long agent turn sends hundreds of events; only new or changed messages get new rows.
        val changed = rows.sync(service.messages, trailing = listOfNotNull(busyRow.takeIf { service.busy }), create = ::row)
        send.isEnabled = !service.busy
        stop.isEnabled = service.busy
        clear.isEnabled = !service.busy
        status.text = if (service.busy) "Preparing response…" else "Ctrl/⌘+Enter to send"
        modelPicker.sync()
        if (changed) {
            transcript.revalidate()
            scroll.revalidate()
            transcript.repaint()
            bodies.update(toEnd = shouldScroll)
        }
        if (shouldScroll) {
            SwingUtilities.invokeLater {
                if (disposed) return@invokeLater
                scroll.verticalScrollBar.value = scroll.verticalScrollBar.maximum
            }
        }
    }

    private fun row(message: ChatMessage): Component {
        if (message.role == ChatRole.TOOL) {
            return ChatToolRow(
                summary = message.text,
                tooltip = message.toolCall?.let { "${it.name}(${it.arguments})" },
                detail = message.toolCall?.result,
                compact = compactTools,
            )
        }
        if (message.role == ChatRole.NOTICE) {
            return ChatMessageCard(
                role = ChatRole.NOTICE,
                body = plainTextArea(message.text).apply { foreground = UIUtil.getContextHelpForeground() },
            )
        }
        val body =
            DeferredBody(message.text) {
                if (message.role == ChatRole.ASSISTANT) {
                    LinkedTextPane(project, scope).apply {
                        navigator = linkNavigator
                        border = JBUI.Borders.empty(2, 0)
                        onRendered = { onMessageRendered() }
                        markdown = message.text
                    }
                } else {
                    plainTextArea(message.text).also(::linkUserText)
                }
            }
        return ChatMessageCard(
            role = message.role,
            body = body,
            rawMarkdown = message.text,
            idPrefix = "chat",
            author = message.model,
        )
    }

    private fun onMessageRendered() {
        if (disposed) return
        val atBottom = isScrollAtBottom(scroll)
        transcript.revalidate()
        scroll.revalidate()
        transcript.repaint()
        bodies.update()
        if (atBottom) {
            SwingUtilities.invokeLater {
                if (!disposed) scroll.verticalScrollBar.value = scroll.verticalScrollBar.maximum
            }
        }
    }

    /** Links the paths and line references of a typed message and gives its selection a Context menu, as replies have. */
    private fun linkUserText(area: JBTextArea) {
        val navigator =
            linkNavigator as? ContextualLinkedTextNavigator
                ?: summaryTextNavigator(project, null, emptyList(), emptyList(), isDiffReview = false) { _, _, _ -> null }
        installSummaryTextLinks(area, area.text, project, SummaryTextLinkContext(navigator))
        val hook = summaryTextLinks(area) ?: return

        fun menu(): JPopupMenu? = JPopupMenu().takeIf { hook.addItems(it, null) }
        installContextKeys(
            area,
            focusedBounds = { area.modelToView2D(area.caretPosition)?.bounds },
            showMenu = { at -> menu()?.show(at.component, at.point.x, at.point.y) },
            // The menu lists the selection's Context picker, else the link at the caret's, first.
            showPicker = {
                (menu()?.getComponent(0) as? JMenuItem)?.takeIf { it.name?.endsWith(":Context") == true }?.doClick()
            },
        )
    }

    private fun plainTextArea(value: String) =
        JBTextArea(value).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            isOpaque = false
            border = JBUI.Borders.empty(2, 0)
        }

    private var disposed = false

    override fun dispose() {
        if (disposed) return
        disposed = true
        filePicker.dispose()
        subscription.dispose()
        scope.cancel()
        rows.clear()
        input.text = ""
    }
}
