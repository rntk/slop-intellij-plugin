package dev.insight.review.wall

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.chat.ChatBackendFactory
import dev.insight.chat.ChatBusyRow
import dev.insight.chat.ChatMessageCard
import dev.insight.chat.ChatModelPicker
import dev.insight.chat.ChatSession
import dev.insight.chat.ChatToolRow
import dev.insight.chat.ChatTranscriptPanel
import dev.insight.chat.DeferredBody
import dev.insight.chat.TranscriptRows
import dev.insight.chat.ViewportBodies
import dev.insight.chat.absorbWheel
import dev.insight.chat.containWheel
import dev.insight.chat.isScrollAtBottom
import dev.insight.core.WHITESPACE_RUN
import dev.insight.review.ui.LinkedTextNavigator
import dev.insight.review.ui.LinkedTextPane
import dev.insight.ui.accessibleAs
import dev.insight.ui.keyboardReachable
import dev.insight.ui.labelListCellRenderer
import kotlinx.coroutines.CoroutineScope
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridLayout
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.AbstractAction
import javax.swing.DefaultComboBoxModel
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

/**
 * A wall's chats, by file path, and under [WALL_CANVAS_CHAT] the wall's own chat. Each file keeps its own independent
 * conversations, oldest first, and which one is shown; they outlive the wall's layouts and scopes, so a file's chats are there
 * whenever its block is. The client's [backend] decides what a chat knows and can read. EDT.
 */
internal class WallChats(
    internal val project: Project,
    internal val scope: CoroutineScope,
    /** A backend for one turn of a chat about the file at path. */
    private val backend: (String) -> ChatBackend,
    /** The notice a new chat about the file at path opens with. */
    private val welcome: (String) -> String,
    /** What a chat under the key is about, as its progress title names it; the file's name by default. */
    private val subject: (String) -> String = { it.substringAfterLast('/') },
) : Disposable {
    private class Thread(
        val sessions: MutableList<ChatSession>,
        var active: Int,
    )

    private val threads = mutableMapOf<String, Thread>()
    private val subscriptions = IdentityHashMap<ChatSession, Disposable>()
    private val seedQuestions = IdentityHashMap<ChatSession, List<ChatMessage>>()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private var disposed = false

    /** The conversations about [path], oldest first; the first is started on demand. */
    fun sessions(path: String): List<ChatSession> = thread(path).sessions.toList()

    /** The conversation shown for [path]. */
    fun active(path: String): ChatSession = thread(path).let { it.sessions[it.active] }

    fun activeIndex(path: String): Int = thread(path).active

    /** Whether [path] has a conversation with a question in it, or one that is answering. */
    fun hasConversation(path: String): Boolean =
        threads[path]?.sessions?.any { session -> session.busy || session.messages.any { it.role == ChatRole.USER } } == true

    /** Whether a reply about [path] is running. */
    fun busy(path: String): Boolean = threads[path]?.sessions?.any { it.busy } == true

    /** Questions sent by the user across all conversations about [path], excluding any restored seed. */
    fun followUpCount(path: String): Int =
        threads[path]?.sessions?.sumOf { session ->
            val seeds = seedQuestions[session].orEmpty()
            session.messages.count { message -> message.role == ChatRole.USER && seeds.none { it === message } }
        } ?: 0

    /** Starts and shows a new conversation about [path]; an unused shown one is kept rather than piling up empty chats. */
    fun newChat(path: String): ChatSession {
        val thread = thread(path)
        val shown = thread.sessions[thread.active]
        if (!shown.busy && shown.messages.none { it.role == ChatRole.USER }) return shown
        thread.sessions += create(path)
        thread.active = thread.sessions.lastIndex
        changed(path)
        return thread.sessions[thread.active]
    }

    /**
     * Ensures [path]'s active conversation starts with [initialMessages] when it has not started yet,
     * keeping an existing active conversation untouched once the user has sent messages or a reply is running.
     */
    fun ensureSeeded(
        path: String,
        initialMessages: List<ChatMessage>,
    ): ChatSession {
        val thread = thread(path)
        val shown = thread.sessions[thread.active]
        if (initialMessages.isEmpty() || shown.busy || shown.messages.any { it.role == ChatRole.USER }) return shown
        release(thread.sessions.removeAt(thread.active))
        val seeded = create(path, restored = initialMessages)
        seedQuestions[seeded] = initialMessages.filter { it.role == ChatRole.USER }
        thread.sessions.add(thread.active, seeded)
        changed(path)
        return seeded
    }

    fun select(
        path: String,
        index: Int,
    ) {
        val thread = thread(path)
        if (index !in thread.sessions.indices || index == thread.active) return
        thread.active = index
        changed(path)
    }

    /** Deletes the shown conversation about [path], stopping its reply; the last one is replaced by a fresh chat. */
    fun deleteActive(path: String) {
        val thread = thread(path)
        release(thread.sessions.removeAt(thread.active))
        if (thread.sessions.isEmpty()) thread.sessions += create(path)
        thread.active = thread.active.coerceAtMost(thread.sessions.lastIndex)
        changed(path)
    }

    /** Stops every running reply, as when the change under them is replaced. */
    fun stop() =
        threads.values
            .flatMap { it.sessions }
            .filter { it.busy }
            .forEach { it.stop() }

    /** The keys that have chats. */
    val keys: Set<String> get() = threads.keys.toSet()

    /**
     * Deletes every conversation under a key failing [keep], stopping its replies, as when the key now names something else;
     * a window still showing such a key starts over with a fresh chat.
     */
    fun retain(keep: (String) -> Boolean) {
        for (key in threads.keys.filterNot(keep)) {
            threads.remove(key)?.sessions?.forEach(::release)
            changed(key)
        }
    }

    /** Calls [listener] with the path whose chats changed: a message, a reply starting or ending, or a chat added or removed. */
    fun subscribe(listener: (String) -> Unit): Disposable {
        listeners += listener
        return Disposable { listeners -= listener }
    }

    private fun thread(path: String): Thread {
        check(!disposed) { "The wall's chats are disposed" }
        return threads.getOrPut(path) { Thread(mutableListOf(create(path)), 0) }
    }

    private fun create(
        path: String,
        restored: List<ChatMessage> = emptyList(),
    ): ChatSession {
        val name = subject(path)
        val session =
            object : ChatSession(
                project,
                scope,
                backendFactory = ChatBackendFactory { backend(path) },
                welcome = welcome(path),
                restored = restored,
            ) {
                override fun replyProgressTitle(text: String) = "Answering about $name"
            }
        subscriptions[session] = session.subscribe { changed(path) }
        return session
    }

    private fun release(session: ChatSession) {
        subscriptions.remove(session)?.dispose()
        seedQuestions.remove(session)
        session.discard()
    }

    private fun changed(path: String) = listeners.forEach { it(path) }

    override fun dispose() {
        disposed = true
        threads.values.flatMap { it.sessions }.forEach(::release)
        threads.clear()
        listeners.clear()
    }
}

/** A chat window's accessible title, context tooltip, input placeholder, and action tips. */
internal data class WallChatText(
    val title: String,
    val titleTooltip: String,
    val placeholder: String,
    val historyTooltip: String,
    val newChatTooltip: String,
)

/**
 * The chat window a wall block unfolds, or the wall's own chat about all its files: the key's conversations to pick from, the
 * shown one's transcript and an input. Enter sends, Shift+Enter breaks the line and Escape folds the window; each conversation
 * keeps its own draft.
 */
internal class WallChatPanel(
    /** The key of the conversations in [chats]: a file's path, or [WALL_CANVAS_CHAT]. */
    private val path: String,
    private val chats: WallChats,
    private val words: WallChatText,
    /** The prefix of the window's component names, as the wall's [WallLabels.id]. */
    private val id: String,
    /** Folds the window. */
    private val onClose: () -> Unit,
    /** Brings the window in front of the blocks it overlaps. */
    private val onRaise: () -> Unit = {},
    /** Where file and symbol links in messages lead on the wall. */
    private val navigator: LinkedTextNavigator? = null,
    resizeAnchor: WallChatResizeAnchor = WallChatResizeAnchor.NONE,
    private val onResize: (Dimension) -> Unit = {},
    private val onResetSize: () -> Unit = {},
    private val maxResizeSize: () -> Dimension = { Dimension(JBUI.scale(960), JBUI.scale(900)) },
) : JPanel(BorderLayout(0, JBUI.scale(6))),
    Disposable {
    internal var resizeAnchor: WallChatResizeAnchor = resizeAnchor
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }

    private val history =
        ComboBox<ChatSession>().apply {
            name = "$id-chat-history"
            toolTipText = words.historyTooltip
            renderer =
                labelListCellRenderer { session ->
                    val count = session.messages.count { it.role == ChatRole.USER }
                    wallChatTitle(session.messages) + if (count > 1) " · $count questions" else ""
                }
            isSwingPopup = true
            minimumSize = Dimension(0, preferredSize.height)
            accessibleContext.accessibleName = "Chat history"
        }
    private val transcript = ChatTranscriptPanel(JBUI.scale(6))
    private val scroll =
        JBScrollPane(transcript).apply {
            containWheel()
            verticalScrollBar.unitIncrement = JBUI.scale(16)
            border = JBUI.Borders.customLine(JBColor.border(), 1, 0, 1, 0)
            horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED
            isOpaque = false
            viewport.isOpaque = false
        }
    val input =
        JBTextArea(3, 0).apply {
            name = "$id-chat-input"
            accessibleAs("Chat message")
            lineWrap = true
            wrapStyleWord = true
            font = UIUtil.getLabelFont()
            emptyText.text = words.placeholder
            toolTipText = "Enter sends · Shift+Enter adds a line · Esc hides"
            border = JBUI.Borders.empty(4)
        }
    private val send = JButton("Send").apply { keyboardReachable() }
    private val stop = JButton("Stop").apply { keyboardReachable() }
    private val delete =
        iconButton(AllIcons.Actions.GC, "Delete the shown chat and stop its reply") { chats.deleteActive(path) }.apply {
            name = "$id-delete-chat"
        }
    private val status =
        JBLabel("", UIUtil.ComponentStyle.SMALL, UIUtil.FontColor.BRIGHTER).apply {
            name = "$id-chat-status"
            minimumSize = Dimension(0, preferredSize.height)
        }

    private val rows = TranscriptRows<ChatMessage>(transcript)
    private val busyRow = ChatBusyRow("Answering…")
    private var disposed = false
    private val bodies =
        ViewportBodies(scroll, transcript, followEnd = true, active = { !disposed }) { (it as? ChatMessageCard)?.deferredBody }

    /** The model the shown conversation answers with; switching keeps the conversation. */
    private val modelPicker =
        ChatModelPicker(chats.project) { chats.active(path) }.apply {
            name = "$id-chat-provider"
            font = JBUI.Fonts.smallFont()
            horizontalAlignment = javax.swing.SwingConstants.LEFT
            minimumSize = Dimension(0, preferredSize.height)
        }

    /** Each conversation's unsent text, kept while another one is shown. */
    private val drafts = IdentityHashMap<ChatSession, String>()
    private var shown: ChatSession? = null
    private var syncing = false
    private var forceScrollToBottom = false
    private val subscription = chats.subscribe { changed -> if (changed == path) render() }

    init {
        name = "$id-chat:$path"
        isOpaque = false
        background = UIUtil.getPanelBackground()
        border = JBUI.Borders.empty(8, 10)
        getAccessibleContext().accessibleName = words.title
        toolTipText = words.titleTooltip
        // The window floats on the wall: a wheel over any of it scrolls the chat or nothing, never the canvas behind.
        absorbWheel()
        add(
            JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(history, BorderLayout.CENTER)
                add(
                    JPanel(GridLayout(1, 0, JBUI.scale(2), 0)).apply {
                        isOpaque = false
                        add(
                            iconButton(AllIcons.General.Add, words.newChatTooltip) {
                                chats.newChat(path)
                                input.requestFocusInWindow()
                            }.apply {
                                name = "$id-new-chat"
                                accessibleContext.accessibleName = "New chat"
                            },
                        )
                        add(delete)
                        add(
                            iconButton(AllIcons.Actions.Close, "Fold the chat (Esc)") { onClose() }.apply {
                                name = "$id-hide-chat"
                                accessibleContext.accessibleName = "Hide chat"
                            },
                        )
                    },
                    BorderLayout.EAST,
                )
            },
            BorderLayout.NORTH,
        )
        add(scroll, BorderLayout.CENTER)
        add(
            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                isOpaque = false
                add(
                    JBScrollPane(input).apply {
                        border = JBUI.Borders.customLine(JBColor.border(), 1)
                        containWheel()
                    },
                    BorderLayout.CENTER,
                )
                add(
                    JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                        isOpaque = false
                        add(
                            JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                                isOpaque = false
                                add(modelPicker, BorderLayout.CENTER)
                                add(status, BorderLayout.EAST)
                            },
                            BorderLayout.CENTER,
                        )
                        add(
                            JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                                isOpaque = false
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
        history.addActionListener { if (!syncing && history.selectedIndex >= 0) chats.select(path, history.selectedIndex) }
        send.addActionListener { submit() }
        stop.addActionListener { chats.active(path).stop() }
        input.getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke("ENTER"), "wall-chat-send")
        input.getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke("shift ENTER"), "insert-break")
        getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(KeyStroke.getKeyStroke("ESCAPE"), "wall-chat-hide")
        input.actionMap.put(
            "wall-chat-send",
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) = submit()
            },
        )
        actionMap.put(
            "wall-chat-hide",
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) = onClose()
            },
        )
        input.addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) = onRaise()
            },
        )
        // Install resize before the fallback press listener so edge drags take precedence over plain raise.
        WallChatResizeHandler(
            panel = this,
            anchor = { this.resizeAnchor },
            maxSize = maxResizeSize,
            onRaise = onRaise,
            onResize = onResize,
            onResetSize = onResetSize,
        ).install()
        // The window takes its own presses, so they neither pan the wall nor reach the blocks under it.
        addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = onRaise()
            },
        )
        render()
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(8)
            g2.color = background
            g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.color = JBColor.border()
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
            paintWallChatResizeGrip(g2, width, height, resizeAnchor)
        } finally {
            g2.dispose()
        }
    }

    private fun iconButton(
        icon: Icon,
        tooltip: String,
        action: () -> Unit,
    ) = JButton(icon).apply {
        toolTipText = tooltip
        accessibleContext.accessibleName = tooltip
        putClientProperty("JButton.buttonType", "toolBarButton")
        preferredSize = JBUI.size(24, 24)
        addActionListener { action() }
    }

    /** Whether this window holds unsent input in any of its conversations. */
    fun hasDrafts(): Boolean = input.text.isNotEmpty() || drafts.values.any { it.isNotEmpty() }

    /** Asks the shown chat [text]. */
    fun send(text: String) = chats.active(path).send(text)

    private fun submit() {
        val session = chats.active(path)
        val text = input.text
        if (text.isBlank() || session.busy) return
        input.text = ""
        drafts.remove(session)
        forceScrollToBottom = true
        session.send(text)
    }

    private fun render() {
        val sessions = chats.sessions(path)
        val active = chats.active(path)
        val stickToBottom = isScrollAtBottom(scroll)
        val switchedSession = shown !== active
        val shouldScroll = stickToBottom || switchedSession || forceScrollToBottom
        forceScrollToBottom = false
        syncing = true
        try {
            if ((0 until history.itemCount).map(history::getItemAt) !=
                sessions
            ) {
                history.model = DefaultComboBoxModel(sessions.toTypedArray())
            }
            history.selectedIndex = chats.activeIndex(path)
            history.repaint()
        } finally {
            syncing = false
        }
        if (switchedSession) {
            shown?.let { previous -> if (sessions.any { it === previous }) drafts[previous] = input.text else drafts.remove(previous) }
            input.text = drafts.remove(active).orEmpty()
            shown = active
        }
        // Session events mostly append messages, so only new or changed ones get new rows; a switched session gets all new rows.
        val busy = active.busy
        val changed = rows.sync(active.messages, trailing = listOfNotNull(busyRow.takeIf { busy }), reset = switchedSession, create = ::row)
        send.isEnabled = !busy
        stop.isEnabled = busy
        delete.isEnabled = !(sessions.size == 1 && active.messages.none { it.role == ChatRole.USER })
        status.text = if (busy) "Answering…" else ""
        status.accessibleContext.accessibleName = status.text
        modelPicker.sync()
        if (changed) {
            transcript.revalidate()
            scroll.revalidate()
            transcript.repaint()
            bodies.update(toEnd = shouldScroll)
        }
        if (shouldScroll) SwingUtilities.invokeLater { scroll.verticalScrollBar.let { it.value = it.maximum } }
    }

    private fun row(message: ChatMessage): Component =
        when (message.role) {
            ChatRole.TOOL ->
                ChatToolRow(
                    summary = message.text,
                    tooltip = message.toolCall?.let { "${it.name}(${it.arguments})" },
                    detail = message.toolCall?.result,
                    compact = true,
                )
            ChatRole.NOTICE ->
                ChatMessageCard(
                    role = ChatRole.NOTICE,
                    body = text(message.text).apply { foreground = UIUtil.getContextHelpForeground() },
                )
            else -> {
                val pane =
                    DeferredBody(message.text) {
                        LinkedTextPane(chats.project, chats.scope).apply {
                            border = JBUI.Borders.empty(2, 0)
                            navigator = this@WallChatPanel.navigator
                            onRendered = { onMessageRendered() }
                            addMouseListener(
                                object : MouseAdapter() {
                                    override fun mousePressed(e: MouseEvent) = onRaise()
                                },
                            )
                            markdown = message.text
                        }
                    }
                ChatMessageCard(
                    role = message.role,
                    body = pane,
                    rawMarkdown = message.text,
                    idPrefix = id,
                    author = message.model,
                )
            }
        }

    /** Re-evaluates resolved links across shown messages, e.g. when cards are added to or removed from the wall. */
    internal fun refreshLinks() {
        fun walk(container: Container) {
            container.components.forEach { child ->
                when (child) {
                    is LinkedTextPane -> child.refreshLinks()
                    is Container -> walk(child)
                }
            }
        }
        walk(transcript)
    }

    private fun onMessageRendered() {
        val atBottom = isScrollAtBottom(scroll)
        transcript.revalidate()
        scroll.revalidate()
        transcript.repaint()
        bodies.update()
        if (atBottom) SwingUtilities.invokeLater { scroll.verticalScrollBar.let { it.value = it.maximum } }
    }

    private fun text(value: String) =
        JBTextArea(value).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            isOpaque = false
            font = UIUtil.getLabelFont()
            border = JBUI.Borders.empty(2, 0)
        }

    override fun dispose() {
        disposed = true
        subscription.dispose()
        rows.clear()
    }
}

/**
 * Disposes and drops the windows whose key [keep] rejects, except those holding unsent text. Conversations live in [WallChats],
 * so a dropped window is made again with its transcript when next shown.
 */
internal fun MutableMap<String, WallChatPanel>.releaseInactive(keep: (String) -> Boolean) {
    val windows = entries.iterator()
    while (windows.hasNext()) {
        val (key, window) = windows.next()
        if (keep(key) || window.hasDrafts()) continue
        windows.remove()
        Disposer.dispose(window)
    }
}

/** The key of the wall's own chat about all its files, in the [WallChats] that hold it; never a file path. */
internal const val WALL_CANVAS_CHAT = "\u0000wall"

/** A chat window's width on the wall, which stays at screen size whatever the zoom so it is always readable. */
internal fun wallChatWidth(): Int = JBUI.scale(400)

/** A chat window's height beside a block painted [blockHeight] tall: the block's, kept between a usable minimum and a cap. */
internal fun wallChatHeight(blockHeight: Int): Int = blockHeight.coerceIn(JBUI.scale(340), JBUI.scale(560))

/** The wall's own chat window's height when [room] is free in the shown part of the wall: as tall as it allows, within bounds. */
internal fun wallCanvasChatHeight(room: Int): Int = room.coerceIn(JBUI.scale(340), JBUI.scale(640))

/** A conversation's name in a chat's history: its first question on one line, clipped; "New chat" before one is asked. */
internal fun wallChatTitle(
    messages: List<ChatMessage>,
    max: Int = 36,
): String {
    val first =
        messages
            .firstOrNull { it.role == ChatRole.USER }
            ?.text
            ?.replace(WHITESPACE_RUN, " ")
            ?.trim() ?: return "New chat"
    return if (first.length <= max) first else first.take(max - 1).trimEnd() + "…"
}
