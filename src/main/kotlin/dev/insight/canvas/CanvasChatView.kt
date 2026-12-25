package dev.insight.canvas

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.ToolInputException
import dev.insight.chat.CHAT_USER_BUBBLE_BG
import dev.insight.chat.CHAT_USER_BUBBLE_BORDER
import dev.insight.chat.CHAT_USER_FG
import dev.insight.chat.ChatBackendFactory
import dev.insight.chat.ChatModelPicker
import dev.insight.chat.ChatSession
import dev.insight.chat.ChatTranscriptPanel
import dev.insight.chat.ConversationModelTarget
import dev.insight.chat.TranscriptRows
import dev.insight.chat.containWheel
import dev.insight.chat.createCopyMessageButton
import dev.insight.linkedtext.LinkedTextPane
import dev.insight.ui.accessibleAs
import dev.insight.ui.pixelBorder
import dev.insight.ui.zoomScaled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * The chat tabs of card [cardId]: each tab's transcript, draft and running reply, and
 * the input. The transcript fills [section], whose header gains a + for a new tab and whose title counts the messages;
 * the section shows only once there is a conversation, so a fresh card offers just the [ask] input. Tabs show only
 * when there are several. Histories and drafts are kept in the model; replies keep running when the tab changes.
 */
internal class CanvasChatView(
    private val host: CanvasCardHost,
    private val cardId: String,
    initial: CanvasChatHolder,
    private val welcome: () -> String,
    placeholder: String,
    private val section: CanvasFoldSection,
) : Disposable {
    private var holder: CanvasChatHolder = initial
    private val conversations = linkedMapOf<String, Pair<ChatSession, Disposable>>()

    // Each result is the turn's messages, or null if its conversation closed.
    private val pendingAsks = mutableMapOf<ChatSession, CompletableDeferred<List<ChatMessage>?>>()
    private var disposed = false
    private val chat: ChatSession get() = conversation(holder.activeChat)

    /**
     * The selected tab's session if it has been made. Sessions are made on first use (a send, an ask, a model switch), so
     * a card nobody chats with holds no [ChatSession]; until then the transcript is drawn from the saved messages.
     */
    private val activeSession: ChatSession? get() = conversations[holder.activeChatId]?.first
    private val busyNow: Boolean get() = activeSession?.busy == true
    private var syncing = false

    /** One underlined chip per chat, like the Source and Diff tabs; the selected chat's chip also offers ×. */
    private val tabs =
        JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(10), 0)).apply {
            isOpaque = false
            name = "canvas-chat-tabs"
        }
    private val closeChat =
        canvasGlyphButton(host, "×", "Close the selected conversation and stop its reply", "canvas-close-chat") {
            host.model.removeChat(cardId, holder.activeChatId)
        }
    private val look =
        object : CanvasChatLook {
            override fun <T : JComponent> font(
                component: T,
                base: Font,
            ): T = host.zoomFont(component, base)

            override fun scaled(value: Int) = zoomScaled(value, host.zoom)

            override fun linkedText() = host.linkedText(cardId)
        }
    private val transcript = ChatTranscriptPanel { scaled(8) }
    private val rows = TranscriptRows<CanvasChatLine>(transcript)

    /** The tab and zoom the transcript's rows were made for; rows scale their borders when made, so a zoom change remakes them. */
    private var rowsFor: Pair<String, Double>? = null
    private val transcriptScroll =
        object : JBScrollPane(transcript) {
            override fun getPreferredSize(): Dimension {
                if (width > 0) {
                    val innerW = maxOf(width - insets.left - insets.right, 0)
                    if (viewport.width != innerW) viewport.setSize(innerW, maxOf(viewport.height, 1))
                }
                val pref = transcript.preferredSize
                val hBarH = if (!transcript.scrollableTracksViewportWidth) horizontalScrollBar.preferredSize.height else 0
                return Dimension(
                    pref.width + insets.left + insets.right,
                    pref.height + hBarH + insets.top + insets.bottom,
                )
            }
        }.apply {
            verticalScrollBarPolicy = JBScrollPane.VERTICAL_SCROLLBAR_NEVER
            horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED
            containWheel()
            isOpaque = false
            viewport.isOpaque = false
            border = JBUI.Borders.empty()
        }
    private val busy =
        host.zoomFont(
            JLabel("Working…", AnimatedIcon.Default(), JLabel.LEFT).apply {
                foreground = UIUtil.getContextHelpForeground()
                isVisible = false
            },
        )

    /** The body of the Chat section: the tabs, when there are several, then the selected tab's transcript. */
    val history: JComponent =
        JPanel(StackLayout { scaled(6) }).apply {
            isOpaque = false
            add(tabs)
            add(transcriptScroll)
            add(busy)
        }

    val input =
        host.zoomFont(
            object : JBTextArea(initial.draft, 1, 0) {
                // False while the superclass constructor sets the first font, before the placeholder exists.
                private var built = true

                // The placeholder follows the zoom with the text.
                override fun setFont(font: Font?) {
                    super.setFont(font)
                    if (built && font != null) emptyText.setFont(font)
                }
            }.apply {
                lineWrap = true
                wrapStyleWord = true
                font = UIUtil.getLabelFont()
                accessibleAs("Chat message")
                emptyText.text = placeholder
                toolTipText = "Enter sends · Shift+Enter adds a line. ${CANVAS_WELCOME_TOOLS.trim()}"
                border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(JBColor.border()), JBUI.Borders.empty(4, 6))
            },
        )

    /** Sends the draft, or stops the running reply. */
    private val sendOrStop =
        host.zoomFont(
            ActionLink("Send") { if (busyNow) chat.stop() else submit() }.apply {
                name = "canvas-send"
            },
        )

    /** The model the selected tab answers with; switching keeps the conversation. */
    private val modelPicker =
        host.zoomFont(
            ChatModelPicker(host.project, ConversationModelTarget({ chat }, existing = { activeSession })).apply {
                name = "canvas-chat-model"
                horizontalAlignment = javax.swing.SwingConstants.LEFT
                minimumSize = Dimension(0, preferredSize.height)
            },
            JBUI.Fonts.smallFont(),
        )

    /** The input, with Send (Stop while a reply runs) beside it and the model below. */
    val ask: JComponent =
        JPanel(BorderLayout(JBUI.scale(6), JBUI.scale(2))).apply {
            isOpaque = false
            add(input, BorderLayout.CENTER)
            add(modelPicker, BorderLayout.SOUTH)
            add(
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(sendOrStop, BorderLayout.SOUTH)
                },
                BorderLayout.EAST,
            )
        }

    init {
        section.body.let { it as JPanel }.add(history)
        section.addToHeader(canvasGlyphButton(host, "+", "New chat", "canvas-new-chat") { host.model.addChat(cardId) })
        input.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke("ENTER"), "canvas-send")
        input.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke("shift ENTER"), "insert-break")
        input.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke("ESCAPE"), "canvas-leave-input")
        input.actionMap.put(
            "canvas-send",
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) = submit()
            },
        )
        input.actionMap.put(
            "canvas-leave-input",
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) = host.focusCanvas()
            },
        )
        input.document.addDocumentListener(
            object : DocumentListener {
                override fun insertUpdate(e: DocumentEvent) = changed()

                override fun removeUpdate(e: DocumentEvent) = changed()

                override fun changedUpdate(e: DocumentEvent) = changed()

                private var height = input.preferredSize.height

                private fun changed() {
                    if (!syncing) host.model.setDraft(cardId, input.text, holder.activeChatId)
                    // Typing within a line keeps the size; lay out the canvas only when the input grows or shrinks.
                    val next = input.preferredSize.height
                    if (next != height) {
                        height = next
                        host.cardResized()
                    }
                }
            },
        )
        sync()
    }

    /**
     * Shows [next], the holder's state in the model; returns false when only a draft the input already shows changed,
     * so nothing needs to be drawn again.
     */
    fun update(next: CanvasChatHolder): Boolean {
        val draftOnly =
            holder.activeChatId == next.activeChatId &&
                holder.chats.size == next.chats.size &&
                holder.chats.zip(next.chats).all { (a, b) -> a.copy(draft = b.draft) == b }
        holder = next
        if (draftOnly) return false
        sync()
        return true
    }

    /** Whether a reply runs in any of the tabs. */
    val replying: Boolean get() = conversations.values.any { it.first.busy }

    /** Asks the selected chat [text]. */
    fun send(text: String) = chat.send(text)

    /**
     * Asks the selected chat [text] and waits for the turn to end; returns the reply, or a note when it failed or was
     * stopped. Throws [ToolInputException] while the chat is busy.
     */
    suspend fun ask(text: String): String =
        withContext(Dispatchers.EDT) {
            if (disposed) return@withContext CLOSED_ASK
            val session = chat
            if (session.busy) throw ToolInputException("That card's chat is still answering; try again later.")
            val before = session.messages.size
            val done = CompletableDeferred<List<ChatMessage>?>()
            pendingAsks[session] = done
            val subscription =
                session.subscribe {
                    if (!session.busy) done.complete(session.messages.drop(before))
                }
            try {
                session.send(text)
                if (!session.busy) done.complete(session.messages.drop(before))
                val added = done.await() ?: return@withContext CLOSED_ASK
                val reply = added.lastOrNull { it.role == ChatRole.ASSISTANT }
                val notice = added.lastOrNull { it.role == ChatRole.NOTICE }?.text
                reply?.text ?: ("The card's chat did not answer" + notice?.let { ": $it" }.orEmpty() + ".")
            } catch (e: CancellationException) {
                // The asker stopped waiting, as when Stop ends the assistant's reply.
                if (!done.isCompleted && session.busy) session.stop()
                throw e
            } finally {
                subscription.dispose()
                pendingAsks.remove(session, done)
            }
        }

    private fun submit() {
        val text = input.text
        if (text.isBlank() || busyNow) return
        input.text = ""
        send(text)
    }

    private fun conversation(saved: CanvasChat): ChatSession =
        conversations
            .getOrPut(saved.id) {
                val session =
                    ChatSession(
                        host.project,
                        host.scope,
                        backendFactory = ChatBackendFactory { host.services.chatBackend(host.actions, cardId) },
                        welcome = welcome(),
                        restored = saved.messages.toChatMessages(),
                    )
                session to
                    session.subscribe {
                        host.model.setMessages(cardId, savedMessages(session.messages), saved.id, streaming = session.busy)
                        if (holder.activeChatId == saved.id) {
                            render()
                        } else if (!session.busy) {
                            host.cardResized()
                        }
                    }
            }.first

    private fun sync() {
        val removed = conversations.keys.filter { key -> holder.chats.none { it.id == key } }
        removed.forEach { key ->
            conversations.remove(key)?.let { (session, subscription) ->
                discardConversation(session, subscription)
            }
        }
        syncing = true
        try {
            tabs.removeAll()
            holder.chats.forEach { saved ->
                val selected = saved.id == holder.activeChatId
                tabs.add(
                    host
                        .zoomFont(
                            JLabel(saved.title).apply {
                                name = "canvas-chat-tab"
                                foreground = if (selected) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
                                border = if (selected) JBUI.Borders.customLineBottom(TAB_UNDERLINE) else JBUI.Borders.emptyBottom(1)
                            },
                            UIUtil.getLabelFont().deriveFont(Font.BOLD),
                        ).onLeftClick { if (!selected) host.model.selectChat(cardId, saved.id) },
                )
                if (selected) tabs.add(closeChat)
            }
            tabs.isVisible = holder.chats.size > 1
            if (input.text != holder.draft) input.text = holder.draft
        } finally {
            syncing = false
        }
        render()
    }

    private fun render() {
        // The welcome notice repeats what the card shows; the input's placeholder and tooltip say it instead.
        val lines = canvasTranscript(shownMessages())
        val busyNow = busyNow
        val key = holder.activeChatId to host.zoom
        rows.sync(lines, reset = rowsFor != key) { canvasChatLineComponent(it, look) }
        rowsFor = key
        val count = lines.count { it.kind == CanvasChatLineKind.USER || it.kind == CanvasChatLineKind.ASSISTANT }
        section.title.text = if (count == 0) "Chat" else "Chat · $count ${if (count == 1) "message" else "messages"}"
        section.isVisible = lines.isNotEmpty() || busyNow || holder.chats.size > 1
        transcript.isVisible = lines.isNotEmpty()
        transcriptScroll.isVisible = lines.isNotEmpty()
        busy.isVisible = busyNow
        modelPicker.sync()
        sendOrStop.text = if (busyNow) "Stop" else "Send"
        sendOrStop.toolTipText = if (busyNow) "Stop the reply" else "Send (Enter)"
        transcript.revalidate()
        transcriptScroll.revalidate()
        history.revalidate()
        history.repaint()
        host.cardResized()
    }

    /** The selected tab's messages after the welcome notice: the live session's, else the saved ones, without making a session. */
    private fun shownMessages(): List<ChatMessage> {
        activeSession?.let { return it.messages.drop(1) }
        val saved = holder.activeChat.messages
        if (saved.isEmpty()) return emptyList()
        val welcome = welcome()
        return saved.toChatMessages().dropWhile { it.role == ChatRole.NOTICE && it.text == welcome }
    }

    override fun dispose() {
        disposed = true
        conversations.values.forEach { (session, subscription) ->
            discardConversation(session, subscription)
        }
        conversations.clear()
    }

    private fun discardConversation(
        session: ChatSession,
        subscription: Disposable,
    ) {
        subscription.dispose()
        try {
            session.discard()
        } finally {
            pendingAsks.remove(session)?.complete(null)
        }
    }

    private fun scaled(value: Int) = zoomScaled(value, host.zoom)

    private companion object {
        const val CLOSED_ASK = "The card's chat was closed before it answered."
        val TAB_UNDERLINE = JBColor(Color(76, 112, 220), Color(110, 150, 240))
    }
}

/** How a canvas chat transcript is drawn where it sits: fonts and sizes (at the canvas zoom on a card), and its reply text. */
internal interface CanvasChatLook {
    /** Shows [component] in [base] as the transcript scales it. */
    fun <T : JComponent> font(
        component: T,
        base: Font = component.font,
    ): T

    fun scaled(value: Int): Int

    /** Read-only Markdown whose links lead to code on the canvas. */
    fun linkedText(): LinkedTextPane

    /** [markdown] of a reply with the cards it mentions made links, for a look whose navigator follows them; as is by default. */
    fun linkCards(markdown: String): String = markdown
}

/**
 * One line of a canvas chat transcript as a card chat draws it: a tool call as one muted line, a notice as a hint,
 * the developer's message in a bubble and a reply under its label with a copy button, followed by [after] when given.
 */
internal fun canvasChatLineComponent(
    line: CanvasChatLine,
    look: CanvasChatLook,
    after: JComponent? = null,
): JComponent =
    when (line.kind) {
        CanvasChatLineKind.TOOL ->
            look.font(
                JLabel("${line.label} · ${line.text}").apply {
                    foreground = UIUtil.getContextHelpForeground()
                    toolTipText = line.text
                },
                JBUI.Fonts.smallFont(),
            )
        CanvasChatLineKind.NOTICE ->
            look.font(wrappedText(line.text).apply { foreground = UIUtil.getContextHelpForeground() })
        CanvasChatLineKind.USER ->
            object : JPanel(StackLayout { look.scaled(2) }) {
                override fun paintComponent(g: Graphics) {
                    super.paintComponent(g)
                    val g2 = g.create() as Graphics2D
                    try {
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                        val arc = look.scaled(8)
                        g2.color = CHAT_USER_BUBBLE_BG
                        g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                        g2.color = CHAT_USER_BUBBLE_BORDER
                        g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                    } finally {
                        g2.dispose()
                    }
                }
            }.apply {
                isOpaque = false
                border = pixelBorder(look.scaled(6), look.scaled(8), look.scaled(6), look.scaled(8))
                add(
                    look.font(
                        JLabel(line.label).apply { foreground = CHAT_USER_FG },
                        JBUI.Fonts.smallFont().deriveFont(Font.BOLD),
                    ),
                )
                add(look.linkedText().apply { markdown = line.text })
                after?.let(::add)
            }
        CanvasChatLineKind.ASSISTANT ->
            JPanel(StackLayout { look.scaled(2) }).apply {
                isOpaque = false
                add(
                    JPanel(BorderLayout(look.scaled(4), 0)).apply {
                        isOpaque = false
                        add(
                            look.font(
                                JLabel(line.label).apply { foreground = UIUtil.getContextHelpForeground() },
                                JBUI.Fonts.smallFont().deriveFont(Font.BOLD),
                            ),
                            BorderLayout.WEST,
                        )
                        add(createCopyMessageButton(line.text, "canvas-chat"), BorderLayout.EAST)
                    },
                )
                add(look.linkedText().apply { markdown = look.linkCards(line.text) })
                after?.let(::add)
            }
    }

/** A titled part of card [cardId] that folds with its toggle or title as saved in the model. */
internal open class CanvasFoldSection(
    private val host: CanvasCardHost,
    private val cardId: String,
    val section: CardSection,
    title: String,
    val body: JComponent,
) : JPanel(StackLayout { zoomScaled(5, host.zoom) }) {
    private val toggle = canvasFoldToggle(host, cardId, section)
    val title: JLabel =
        host.zoomFont(
            JLabel(title).apply { foreground = UIUtil.getContextHelpForeground() },
            JBUI.Fonts.smallFont().deriveFont(Font.BOLD),
        )

    private val leadingHeader =
        JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            isOpaque = false
            add(toggle)
            add(Box.createHorizontalStrut(JBUI.scale(4)))
            add(this@CanvasFoldSection.title.onLeftClick { titleClicked() })
        }
    private val trailingHeader =
        JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            isVisible = false
        }

    /** The toggle and title on the left, with optional trailing actions on the right. */
    protected val header: JPanel =
        JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(leadingHeader, BorderLayout.WEST)
            add(trailingHeader, BorderLayout.EAST)
        }

    init {
        isOpaque = false
        add(header)
        add(body)
    }

    /** Adds [component] after the title, e.g. a secondary tab or inline button. */
    fun addToHeader(component: JComponent) {
        leadingHeader.add(Box.createHorizontalStrut(JBUI.scale(6)))
        leadingHeader.add(component)
    }

    /** Adds [component] to the trailing (right) side of the section header, e.g. a subtle action link. */
    fun addTrailingToHeader(component: JComponent) {
        trailingHeader.add(component)
        trailingHeader.isVisible = true
    }

    protected open fun titleClicked() {
        host.model.toggleFolded(cardId, section)
    }

    fun fold(folded: Boolean) {
        body.isVisible = !folded
        toggle.text = canvasFoldGlyph(!folded)
    }
}

/**
 * The [CardSection.SOURCE] part of card [cardId], showing [source]. Given a diff, its title
 * becomes a tab beside a Diff tab and the section shows one of them at a time, so the card grows by only one. Clicking
 * the shown tab folds the section; clicking the other shows it, unfolded. The source is shown first.
 */
internal class CanvasSourceSection(
    private val host: CanvasCardHost,
    private val cardId: String,
    title: String,
    private var source: JComponent,
) : CanvasFoldSection(
        host,
        cardId,
        CardSection.SOURCE,
        title,
        JPanel(BorderLayout()).apply { isOpaque = false },
    ) {
    val diffTab: JLabel =
        host
            .zoomFont(JLabel().apply { isVisible = false }, JBUI.Fonts.smallFont().deriveFont(Font.BOLD))
            .onLeftClick { if (showsDiff) host.model.toggleFolded(cardId, section) else select(diff = true) }
    private var diff: JComponent? = null
    private var diffFactory: (() -> JComponent?)? = null
    private var onHideDiff: (() -> Unit)? = null

    /** Whether a Diff tab is available (even before its viewer has been created). */
    val hasDiff: Boolean get() = diffFactory != null || diff != null

    /** Whether the Diff tab is shown rather than the source. */
    var showsDiff = false
        private set

    init {
        addToHeader(diffTab)
        showTab()
    }

    /** Offers a lazy Diff tab titled [tabTitle]; null removes the tab and shows the source. */
    fun setDiff(
        tabTitle: String,
        createDiff: (() -> JComponent?)?,
        onHide: (() -> Unit)? = null,
    ) {
        diff = null
        diffFactory = createDiff
        onHideDiff = onHide
        diffTab.text = tabTitle
        if (createDiff == null) showsDiff = false
        showTab()
    }

    private fun ensureDiff(): JComponent? = diff ?: diffFactory?.invoke()?.also { diff = it }

    override fun titleClicked() = if (showsDiff) select(diff = false) else super.titleClicked()

    /** Shows the source tab rather than the diff. */
    fun showSource() {
        if (showsDiff) select(diff = false)
    }

    /** Selects the Diff tab when present without altering the section's folded state. */
    fun restoreDiff() {
        if (!showsDiff && hasDiff) {
            if (ensureDiff() == null) return
            showsDiff = true
            showTab()
        }
    }

    private fun select(diff: Boolean) {
        if (diff) {
            if (ensureDiff() == null) return
            showsDiff = true
        } else {
            showsDiff = false
            this.diff = null
            onHideDiff?.invoke()
        }
        showTab()
        host.model.setFolded(cardId, section, false)
        revalidate()
        repaint()
        host.cardResized()
    }

    private fun showTab() {
        val shown = if (showsDiff) ensureDiff() ?: source else source
        if ((body as JPanel).components.singleOrNull() !== shown) {
            body.removeAll()
            body.add(shown)
        }
        val tabbed = hasDiff
        diffTab.isVisible = tabbed
        listOf(title to !showsDiff, diffTab to showsDiff).forEach { (tab, selected) ->
            tab.foreground = if (tabbed && selected) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
            tab.border =
                when {
                    !tabbed -> null
                    selected -> JBUI.Borders.customLineBottom(TAB_UNDERLINE)
                    else -> JBUI.Borders.emptyBottom(1)
                }
        }
    }

    private companion object {
        val TAB_UNDERLINE = JBColor(Color(76, 112, 220), Color(110, 150, 240))
    }
}

/** The ▾ toggle that folds [section] of card [cardId]. */
internal fun canvasFoldToggle(
    host: CanvasCardHost,
    cardId: String,
    section: CardSection,
): JLabel =
    host
        .zoomFont(
            JLabel(canvasFoldGlyph(true)).apply {
                foreground = UIUtil.getContextHelpForeground()
                toolTipText = "Fold or unfold"
                name = "canvas-fold-${section.name.lowercase()}"
            },
            JBUI.Fonts.smallFont(),
        ).onLeftClick { host.model.toggleFolded(cardId, section) }

internal fun canvasFoldGlyph(open: Boolean) = if (open) "▾" else "▸"
