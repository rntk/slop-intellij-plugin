package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.review.atoms.AtomChatFocus
import dev.insight.review.atoms.AtomChatLevel
import dev.insight.review.wall.WallChatPanel
import dev.insight.review.wall.WallChatText
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextArea

/**
 * The Atoms page's chat pane, docked beside the document: what the shown chat is about (its level, name, the sentence for a
 * sentence's chat, and a link back to it in the document), then that chat's conversations. Inactive windows are kept only while
 * they have drafts. Conversations live in the chat store. Escape or the window's fold button closes the pane.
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
                        title = InsightBundle.message("atoms.chat.dock.title", focus.levelLabel.lowercase(), focus.title),
                        titleTooltip = atomChatWelcome(focus),
                        placeholder = atomChatPlaceholder(focus),
                        historyTooltip = InsightBundle.message("atoms.chat.dock.history", focus.levelLabel.lowercase()),
                        newChatTooltip = InsightBundle.message("atoms.chat.dock.new", focus.levelLabel.lowercase()),
                    ),
                    id = "atoms",
                    onClose = onClose,
                    navigator = navigator(),
                )
            }
        if (previous !== window) {
            previous?.let(::remove)
            val inactive = windows.entries.iterator()
            while (inactive.hasNext()) {
                val candidate = inactive.next().value
                if (candidate !== window && !candidate.hasDrafts()) {
                    inactive.remove()
                    Disposer.dispose(candidate)
                }
            }
            add(window, BorderLayout.CENTER)
        }
        showContext(focus)
        revalidate()
        repaint()
        window.input.requestFocusInWindow()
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
        val where = atomChatWhere(focus)
        val show =
            ActionLink(InsightBundle.message("atoms.chat.dock.show")) { reveal(focus) }.apply {
                name = "atoms-chat-reveal"
                font = small
                toolTipText = InsightBundle.message("atoms.chat.dock.show.tooltip")
                isVisible = focus.level != AtomChatLevel.REVIEW
            }
        val top =
            JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(badge, BorderLayout.WEST)
                add(title, BorderLayout.CENTER)
                add(show, BorderLayout.EAST)
            }
        val rows =
            JPanel(
                com.intellij.ui.components.panels
                    .VerticalLayout(JBUI.scale(3)),
            ).apply { isOpaque = false }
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
