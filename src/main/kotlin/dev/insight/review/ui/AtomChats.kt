package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.Disposable
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.ChatBackend
import dev.insight.review.atoms.AtomChatFocus
import dev.insight.review.atoms.AtomChatLevel
import dev.insight.review.atoms.atomChatWelcome
import dev.insight.review.wall.WallChatPanel
import dev.insight.review.wall.WallChatText
import dev.insight.review.wall.WallChats
import kotlinx.coroutines.CoroutineScope
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.ConcurrentHashMap
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextArea
import kotlin.math.roundToInt

/**
 * A review tab's Atoms chats, one set of conversations per [AtomChatFocus.key], kept for the tab's life so they outlast the
 * page's rebuilds, scopes and runs. [backend] answers one turn about a focus; it is called off the EDT. EDT otherwise.
 */
internal class AtomChats(
    project: Project,
    scope: CoroutineScope,
    backend: (AtomChatFocus) -> ChatBackend,
) : Disposable {
    /** The latest focus opened under each key; a turn reads it, so a reopened chat answers about what the page shows now. */
    private val focuses = ConcurrentHashMap<String, AtomChatFocus>()

    val chats: WallChats =
        WallChats(
            project,
            scope,
            backend = { key -> backend(focuses[key] ?: error("No Atoms chat focus for $key")) },
            welcome = { key -> atomChatWelcome(focuses[key]) },
            subject = { key -> focuses[key]?.let { "${it.levelLabel.lowercase()} ${it.title}" } ?: "atoms" },
        )

    init {
        Disposer.register(this, chats)
    }

    /** Makes [focus] the subject of its key's chats. */
    fun register(focus: AtomChatFocus) {
        focuses[focus.key] = focus
    }

    fun focus(key: String): AtomChatFocus? = focuses[key]

    /** Whether [key] has a conversation with a question in it, or one that is answering. */
    fun hasConversation(key: String): Boolean = focuses.containsKey(key) && chats.hasConversation(key)

    fun busy(key: String): Boolean = focuses.containsKey(key) && chats.busy(key)

    fun questions(key: String): Int = if (focuses.containsKey(key)) chats.followUpCount(key) else 0

    /** Calls [listener] on the EDT with the key whose chats changed. */
    fun subscribe(listener: (String) -> Unit): Disposable = chats.subscribe(listener)

    override fun dispose() = Unit
}

/** What the Atoms page needs to open chats: the tab's [chats], and the dock that shows one. */
internal class AtomChatPort(
    val chats: AtomChats,
    /** Shows the chat about a focus in the page's chat pane and moves the keyboard to its input. */
    val open: (AtomChatFocus) -> Unit,
    /** The key of the chat the pane shows now; null while it is closed. */
    val shownKey: () -> String?,
)

/** How a chat button reads for its key: nothing yet, an earlier conversation, a reply running, or the chat shown now. */
internal data class AtomChatMarker(
    val talked: Boolean,
    val busy: Boolean,
    val open: Boolean,
    val questions: Int,
)

internal fun AtomChatPort.marker(key: String) =
    AtomChatMarker(chats.hasConversation(key), chats.busy(key), shownKey() == key, chats.questions(key))

/** The tooltip of a chat button about [what], such as "this sentence", by its [marker]. */
internal fun atomChatTooltip(
    what: String,
    marker: AtomChatMarker,
): String =
    when {
        marker.open -> "The chat about $what is open"
        marker.busy -> "Answering about $what… Click to show the chat"
        marker.talked ->
            "Continue the chat about $what" + if (marker.questions > 0) " (${marker.questions} question${if (marker.questions == 1) "" else "s"})" else ""
        else -> "Ask the AI about $what"
    }

/**
 * The icon button that opens a chat about one part of the Atoms page. It always shows when the part [AtomChatMarker.talked]
 * or is open; otherwise only when [revealed], as on hover, or focused. A dot marks an earlier conversation, and the button
 * takes the link colour while its chat is shown. It paints at [scale], with the document's zoom.
 */
internal class AtomChatButton(
    private val marker: () -> AtomChatMarker,
    private val what: String,
    onClick: () -> Unit,
) : JButton() {
    var scale = 1.0
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }

    /** Shown although the part has no chat yet, as while the pointer is over its row. */
    var revealed = false
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }

    private var pressedOver = false

    init {
        isOpaque = false
        isBorderPainted = false
        isContentAreaFilled = false
        isFocusPainted = false
        isRolloverEnabled = true
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        getAccessibleContext().accessibleName = "Chat about $what"
        addActionListener { onClick() }
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    pressedOver = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    pressedOver = false
                    repaint()
                }
            },
        )
        javax.swing.ToolTipManager.sharedInstance().registerComponent(this)
    }

    /** Whether the button paints now; a hidden one lets clicks through to the row under it. */
    val shown: Boolean
        get() = marker().let { it.talked || it.open || it.busy } || revealed || hasFocus() || pressedOver

    override fun contains(
        x: Int,
        y: Int,
    ): Boolean = shown && super.contains(x, y)

    override fun getToolTipText(event: MouseEvent?): String = atomChatTooltip(what, marker())

    override fun getPreferredSize(): Dimension = Dimension(side(), side())

    private fun side() = (JBUI.scale(SIZE) * scale).roundToInt().coerceAtLeast(1)

    override fun paintComponent(g: Graphics) {
        if (!shown) return
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            UISettings.setupAntialiasing(g2)
            val state = marker()
            val side = minOf(width, height)
            val x0 = (width - side) / 2
            val y0 = (height - side) / 2
            val arc = (JBUI.scale(6) * scale).roundToInt().coerceAtLeast(2)
            val link = JBUI.CurrentTheme.Link.Foreground.ENABLED
            if (state.open || pressedOver || hasFocus()) {
                g2.color =
                    if (state.open) {
                        ColorUtil.withAlpha(link, 0.18)
                    } else {
                        JBUI.CurrentTheme.ActionButton.hoverBackground()
                    }
                g2.fillRoundRect(x0, y0, side, side, arc, arc)
                if (state.open || hasFocus()) {
                    g2.color = if (hasFocus()) JBUI.CurrentTheme.Focus.focusColor() else ColorUtil.withAlpha(link, 0.7)
                    g2.drawRoundRect(x0, y0, side - 1, side - 1, arc, arc)
                }
            }
            val icon = AllIcons.Toolwindows.ToolWindowMessages
            val iconScale = side * ICON_SHARE / icon.iconWidth
            val faint = !(state.talked || state.open || state.busy || pressedOver || hasFocus())
            val inner = g2.create() as Graphics2D
            try {
                if (faint) inner.composite = java.awt.AlphaComposite.getInstance(java.awt.AlphaComposite.SRC_OVER, FAINT_ALPHA)
                inner.translate(x0 + (side - icon.iconWidth * iconScale) / 2, y0 + (side - icon.iconHeight * iconScale) / 2)
                inner.scale(iconScale, iconScale)
                icon.paintIcon(this, inner, 0, 0)
            } finally {
                inner.dispose()
            }
            if ((state.talked || state.busy) && !state.open) {
                val dot = (side * DOT_SHARE).roundToInt().coerceAtLeast(3)
                g2.color = if (state.busy) JBUI.CurrentTheme.Focus.focusColor() else link
                g2.fillOval(x0 + side - dot, y0, dot, dot)
            }
        } finally {
            g2.dispose()
        }
    }

    internal companion object {
        const val SIZE = 20
        private const val ICON_SHARE = 0.72
        private const val DOT_SHARE = 0.32
        private const val FAINT_ALPHA = 0.55f
    }
}

/**
 * The Atoms page's chat pane, docked beside the document: what the shown chat is about (its level, name, the sentence for a
 * sentence's chat, and a link back to it in the document), then that chat's conversations. Each key keeps its own window, so
 * drafts survive switching. Escape or the window's fold button closes the pane.
 */
internal class AtomChatDock(
    private val chats: AtomChats,
    private val onClose: () -> Unit,
    /** Shows the focus in the document again, as after scrolling away. */
    private val reveal: (AtomChatFocus) -> Unit,
    private val navigator: () -> LinkedTextNavigator? = { null },
) : JPanel(BorderLayout()),
    Disposable {
    private val windows = HashMap<String, WallChatPanel>()
    private val context = JPanel(BorderLayout()).apply { isOpaque = false }

    /** The key of the chat shown now. */
    var key: String? = null
        private set

    init {
        name = "atoms-chat-dock"
        isOpaque = true
        background = UIUtil.getPanelBackground()
        border = JBUI.Borders.compound(JBUI.Borders.customLineLeft(JBColor.border()), JBUI.Borders.empty(8, 8, 8, 8))
        minimumSize = Dimension(JBUI.scale(MIN_WIDTH), 0)
        add(context, BorderLayout.NORTH)
    }

    /** Shows the chat about [focus], creating its window on first use, and moves the keyboard to its input. */
    fun show(focus: AtomChatFocus) {
        chats.register(focus)
        val previous = key?.let(windows::get)
        key = focus.key
        val window =
            windows.getOrPut(focus.key) {
                WallChatPanel(
                    focus.key,
                    chats.chats,
                    WallChatText(
                        title = "Chat about ${focus.levelLabel.lowercase()} ${focus.title}",
                        titleTooltip = atomChatWelcome(focus),
                        placeholder = placeholder(focus),
                        historyTooltip = "Earlier chats about this ${focus.levelLabel.lowercase()}",
                        newChatTooltip = "Start a new chat about this ${focus.levelLabel.lowercase()}",
                    ),
                    id = "atoms",
                    onClose = onClose,
                    navigator = navigator(),
                )
            }
        if (previous !== window) {
            previous?.let(::remove)
            add(window, BorderLayout.CENTER)
        }
        showContext(focus)
        revalidate()
        repaint()
        window.input.requestFocusInWindow()
    }

    private fun placeholder(focus: AtomChatFocus): String =
        when (focus) {
            is AtomChatFocus.Sentence -> "Ask about this sentence, e.g. “Is this accurate?”"
            is AtomChatFocus.Block -> "Ask about this ${focus.levelLabel.lowercase()}…"
            is AtomChatFocus.File -> "Ask about ${focus.title}…"
            is AtomChatFocus.Topic -> "Ask about this ${focus.levelLabel.lowercase()}…"
            is AtomChatFocus.Review -> "Ask about everything shown…"
        }

    private fun showContext(focus: AtomChatFocus) {
        context.removeAll()
        val small = JBFont.small()
        val badge =
            object : JLabel(focus.levelLabel.uppercase()) {
                override fun paintComponent(g: Graphics) {
                    val g2 = g.create() as Graphics2D
                    try {
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                        g2.color = ColorUtil.withAlpha(JBUI.CurrentTheme.Link.Foreground.ENABLED, 0.14)
                        val arc = JBUI.scale(8)
                        g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                    } finally {
                        g2.dispose()
                    }
                    super.paintComponent(g)
                }
            }.apply {
                name = "atoms-chat-level"
                font = small.deriveFont(java.awt.Font.BOLD, small.size2D * 0.9f)
                foreground = JBUI.CurrentTheme.Link.Foreground.ENABLED
                border = JBUI.Borders.empty(1, 6)
            }
        val title =
            JLabel(focus.title).apply {
                name = "atoms-chat-subject"
                font = JBFont.label().asBold()
                icon = (focus as? AtomChatFocus.File)?.let { fileIcon(it.path) }
                toolTipText = focus.paths.singleOrNull() ?: focus.title
                minimumSize = Dimension(0, preferredSize.height)
            }
        val where =
            when (focus) {
                is AtomChatFocus.Sentence -> focus.unit.path
                is AtomChatFocus.Block -> focus.unit.path
                is AtomChatFocus.File -> focus.path.substringBeforeLast('/', "").ifEmpty { null }
                is AtomChatFocus.Topic -> "${focus.files.size} file${if (focus.files.size == 1) "" else "s"}"
                is AtomChatFocus.Review -> "${focus.files.size} file${if (focus.files.size == 1) "" else "s"}"
            }
        val show =
            ActionLink("Show") { reveal(focus) }.apply {
                name = "atoms-chat-reveal"
                font = small
                toolTipText = "Show what this chat is about in the document"
                isVisible = focus.level != AtomChatLevel.REVIEW
            }
        val top =
            JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(badge, BorderLayout.WEST)
                add(title, BorderLayout.CENTER)
                add(show, BorderLayout.EAST)
            }
        val rows = JPanel(com.intellij.ui.components.panels.VerticalLayout(JBUI.scale(3))).apply { isOpaque = false }
        rows.add(top)
        where?.let {
            rows.add(
                JLabel(it).apply {
                    font = small
                    foreground = UIUtil.getContextHelpForeground()
                    minimumSize = Dimension(0, preferredSize.height)
                },
            )
        }
        (focus as? AtomChatFocus.Sentence)?.sentence?.takeIf { it.isNotEmpty() }?.let { sentence ->
            rows.add(quote(sentence))
        }
        context.border = JBUI.Borders.empty(0, 2, 8, 2)
        context.add(rows, BorderLayout.CENTER)
        context.revalidate()
    }

    /** The sentence a chat is about, set off as a quote and kept to a few lines. */
    private fun quote(sentence: String): JComponent =
        object : JTextArea(sentence) {
            override fun getPreferredSize(): Dimension {
                val size = super.getPreferredSize()
                val max = getFontMetrics(font).height * QUOTE_LINES + insets.top + insets.bottom
                return Dimension(size.width, minOf(size.height, max))
            }
        }.apply {
            name = "atoms-chat-sentence"
            isEditable = false
            isFocusable = false
            lineWrap = true
            wrapStyleWord = true
            isOpaque = false
            font = JBFont.label().deriveFont(java.awt.Font.ITALIC)
            foreground = UIUtil.getLabelForeground()
            toolTipText = sentence
            border =
                JBUI.Borders.compound(
                    JBUI.Borders.customLineLeft(JBUI.CurrentTheme.Link.Foreground.ENABLED),
                    JBUI.Borders.empty(2, 8, 2, 2),
                )
            // Leaving the width to the pane lets the quote wrap instead of widening it.
            columns = 1
        }

    private fun fileIcon(path: String) =
        runCatching { FileTypeManager.getInstance().getFileTypeByFileName(path.substringAfterLast('/')).icon }.getOrNull()

    /** The window shown now; for tests. */
    internal fun window(): WallChatPanel? = key?.let(windows::get)

    override fun dispose() {
        windows.values.forEach(Disposer::dispose)
        windows.clear()
        removeAll()
    }

    internal companion object {
        const val WIDTH = 380
        const val MIN_WIDTH = 280
        private const val QUOTE_LINES = 3
    }
}
