package dev.insight.chat

import com.intellij.icons.AllIcons
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.ChatRole
import dev.insight.ui.FocusRingBorder
import dev.insight.ui.keyboardReachable
import dev.insight.ui.showFocusRing
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.LayoutManager
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.border.Border
import javax.swing.text.View
import kotlin.math.ceil

internal val CHAT_USER_FG = JBColor(Color(0x32, 0x5A, 0xBE), Color(0x78, 0xA0, 0xF0))
internal val CHAT_USER_BUBBLE_BG = JBColor(Color(0xEE, 0xF3, 0xFB), Color(0x2B, 0x33, 0x42))
internal val CHAT_USER_BUBBLE_BORDER = JBColor(Color(0xD5, 0xE1, 0xF2), Color(0x3A, 0x46, 0x5A))

/**
 * Returns the minimum width required to render [component] without clipping wide unwrapped content (such as `<pre>` code blocks
 * or HTML `<table>`s inside [JEditorPane]), while allowing normal wrapping prose to wrap at the viewport width.
 */
internal fun componentMinUnwrappedWidth(component: Component): Int {
    if (!component.isVisible) return 0
    return when (component) {
        is JEditorPane -> maxOf(component.minimumSize.width, maxTablePreferredWidth(component))
        is Container -> {
            if (component is DeferredBody && component.usesReservedSize) return component.reservedMinWidth
            val insets = component.insets
            val horizontalInsets = insets.left + insets.right
            val maxChild =
                component.components
                    .asSequence()
                    .filter { it.isVisible }
                    .maxOfOrNull { componentMinUnwrappedWidth(it) } ?: 0
            if (maxChild > 0) maxChild + horizontalInsets else 0
        }
        else -> 0
    }
}

private fun maxTablePreferredWidth(pane: JEditorPane): Int {
    val root = pane.ui?.getRootView(pane) ?: return 0
    var maxWidth = 0

    fun visit(view: View) {
        if (view.element?.name.equals("table", ignoreCase = true)) {
            maxWidth = maxOf(maxWidth, ceil(view.getPreferredSpan(View.X_AXIS)).toInt())
        }
        for (i in 0 until view.viewCount) {
            visit(view.getView(i))
        }
    }
    visit(root)
    if (maxWidth <= 0) return 0
    val insets = pane.insets
    return maxWidth + insets.left + insets.right
}

/**
 * Returns whether [scroll]'s vertical scrollbar is at the bottom.
 * Call before mutating the transcript so updates preserve scroll position when the user scrolled up to read earlier messages.
 */
internal fun isScrollAtBottom(scroll: JScrollPane): Boolean {
    val bar = scroll.verticalScrollBar ?: return true
    return bar.value + bar.visibleAmount >= bar.maximum
}

/**
 * Stacks visible children top-to-bottom. Each child gets `max(viewportWidth, componentMinUnwrappedWidth(child))` so
 * normal prose wraps cleanly at the viewport width even when another message in the same transcript has a wide code block
 * or table that triggers horizontal scrolling.
 */
internal class ChatTranscriptLayout(
    private val gap: () -> Int = { JBUI.scale(8) },
) : LayoutManager {
    constructor(gap: Int) : this({ gap })

    override fun addLayoutComponent(
        name: String?,
        comp: Component?,
    ) = Unit

    override fun removeLayoutComponent(comp: Component?) = Unit

    override fun minimumLayoutSize(parent: Container): Dimension = preferredLayoutSize(parent)

    override fun preferredLayoutSize(parent: Container): Dimension {
        val insets = parent.insets
        val visible = parent.components.filter { it.isVisible }
        val baseWidth = targetBaseWidth(parent, visible)
        val spacing = gap()
        var maxRowWidth = baseWidth
        var height = 0
        visible.forEachIndexed { index, child ->
            val rowWidth = maxOf(baseWidth, componentMinUnwrappedWidth(child))
            maxRowWidth = maxOf(maxRowWidth, rowWidth)
            height += measureHeight(child, rowWidth) + if (index > 0) spacing else 0
        }
        return Dimension(maxRowWidth + insets.left + insets.right, height + insets.top + insets.bottom)
    }

    override fun layoutContainer(parent: Container) {
        val insets = parent.insets
        val visible = parent.components.filter { it.isVisible }
        val baseWidth = targetBaseWidth(parent, visible)
        val spacing = gap()
        var y = insets.top
        visible.forEach { child ->
            val rowWidth = maxOf(baseWidth, componentMinUnwrappedWidth(child))
            val height = measureHeight(child, rowWidth)
            child.setBounds(insets.left, y, rowWidth, height)
            y += height + spacing
        }
    }

    private fun targetBaseWidth(
        parent: Container,
        visible: List<Component>,
    ): Int {
        val insets = parent.insets
        val vpWidth = (parent.parent as? JViewport)?.width ?: 0
        val raw =
            when {
                vpWidth > 0 -> vpWidth
                parent.width > 0 -> parent.width
                else -> return visible.maxOfOrNull { it.preferredSize.width } ?: 0
            }
        return maxOf(raw - insets.left - insets.right, 0)
    }

    private fun measureHeight(
        child: Component,
        width: Int,
    ): Int {
        if (width > 0 && child.width != width) child.setSize(width, maxOf(child.height, 1))
        return child.preferredSize.height
    }
}

/**
 * Scrollable transcript container that tracks the viewport width while all messages fit, and releases viewport width
 * tracking when any message contains an unwrapped `<pre>` or `<table>` wider than the viewport so horizontal scrollbars
 * appear instead of clipping content.
 */
internal class ChatTranscriptPanel(
    gap: () -> Int = { JBUI.scale(8) },
) : JPanel(ChatTranscriptLayout(gap)),
    Scrollable {
    constructor(gap: Int) : this({ gap })

    init {
        isOpaque = false
    }

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

    override fun getScrollableUnitIncrement(
        visible: Rectangle,
        orientation: Int,
        direction: Int,
    ): Int = JBUI.scale(16)

    override fun getScrollableBlockIncrement(
        visible: Rectangle,
        orientation: Int,
        direction: Int,
    ): Int = if (orientation == SwingConstants.VERTICAL) visible.height else visible.width

    override fun getScrollableTracksViewportWidth(): Boolean {
        val vpWidth = (parent as? JViewport)?.width ?: return true
        if (vpWidth <= 0) return true
        val innerVp = maxOf(vpWidth - insets.left - insets.right, 0)
        val maxMin = components.asSequence().filter { it.isVisible }.maxOfOrNull { componentMinUnwrappedWidth(it) } ?: 0
        return maxMin <= innerVp
    }

    override fun getScrollableTracksViewportHeight(): Boolean = false
}

/** Width-propagating vertical layout used inside message cards so wrapping body panes measure accurately at the card's width. */
internal class WidthPropagatingStackLayout(
    private val gap: Int = 0,
) : LayoutManager {
    override fun addLayoutComponent(
        name: String?,
        comp: Component?,
    ) = Unit

    override fun removeLayoutComponent(comp: Component?) = Unit

    override fun minimumLayoutSize(parent: Container): Dimension = preferredLayoutSize(parent)

    override fun preferredLayoutSize(parent: Container): Dimension {
        val insets = parent.insets
        val visible = parent.components.filter { it.isVisible }
        val width =
            if (parent.width > 0) {
                maxOf(parent.width - insets.left - insets.right, 0)
            } else {
                visible.maxOfOrNull { it.preferredSize.width } ?: 0
            }
        var height = 0
        visible.forEachIndexed { index, child ->
            height += measure(child, width) + if (index > 0) gap else 0
        }
        return Dimension(width + insets.left + insets.right, height + insets.top + insets.bottom)
    }

    override fun layoutContainer(parent: Container) {
        val insets = parent.insets
        val width = maxOf(parent.width - insets.left - insets.right, 0)
        var y = insets.top
        parent.components.filter { it.isVisible }.forEach { child ->
            val height = measure(child, width)
            child.setBounds(insets.left, y, width, height)
            y += height + gap
        }
    }

    private fun measure(
        child: Component,
        width: Int,
    ): Int {
        if (width > 0 && child.width != width) child.setSize(width, maxOf(child.height, 1))
        return child.preferredSize.height
    }
}

/**
 * Compact copy button for an assistant message that copies [rawMarkdown] to the clipboard and briefly flashes a checkmark.
 */
internal fun createCopyMessageButton(
    rawMarkdown: String,
    idPrefix: String,
): JButton =
    JButton(AllIcons.Actions.Copy).apply {
        name = "$idPrefix-copy-message"
        toolTipText = "Copy response"
        accessibleContext.accessibleName = "Copy response"
        putClientProperty("JButton.buttonType", "toolBarButton")
        isContentAreaFilled = false
        isBorderPainted = false
        preferredSize = JBUI.size(20, 20)
        keyboardReachable()
        showFocusRing()
        var resetTimer: Timer? = null
        addActionListener {
            CopyPasteManager.getInstance().setContents(StringSelection(rawMarkdown))
            icon = AllIcons.General.InspectionsOK
            toolTipText = "Copied"
            resetTimer?.stop()
            resetTimer =
                Timer(1500) {
                    if (!isDisplayable) return@Timer
                    icon = AllIcons.Actions.Copy
                    toolTipText = "Copy response"
                }.apply {
                    isRepeats = false
                    start()
                }
        }
    }

/**
 * Visual container for a single chat message:
 * - [ChatRole.USER]: subtle tinted rounded bubble with bold `"You"` header
 * - [ChatRole.ASSISTANT]: clean open card with `"Insight"` header and a copy-response action
 * - [ChatRole.NOTICE]: muted notice with no role heading
 */
internal class ChatMessageCard(
    private val role: ChatRole,
    body: JComponent,
    rawMarkdown: String = "",
    idPrefix: String = "chat",
    showCopy: Boolean = role == ChatRole.ASSISTANT && rawMarkdown.isNotBlank(),
    /** The model that wrote an assistant reply, named beside its label. */
    author: String? = null,
) : JPanel(WidthPropagatingStackLayout(JBUI.scale(3))) {
    /** The body when it is built only near the viewport. */
    val deferredBody: DeferredBody? = body as? DeferredBody

    init {
        isOpaque = false
        border =
            when (role) {
                ChatRole.USER -> JBUI.Borders.empty(8, 10)
                ChatRole.ASSISTANT -> JBUI.Borders.empty(6, 4)
                else -> JBUI.Borders.empty(4, 4)
            }
        if (role == ChatRole.USER || role == ChatRole.ASSISTANT) {
            val label =
                JBLabel(if (role == ChatRole.USER) "You" else chatReplyLabel(author)).apply {
                    font = JBUI.Fonts.smallFont().deriveFont(Font.BOLD)
                    foreground = if (role == ChatRole.USER) CHAT_USER_FG else UIUtil.getContextHelpForeground()
                }
            if (showCopy) {
                add(
                    JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                        isOpaque = false
                        add(label, BorderLayout.WEST)
                        add(createCopyMessageButton(rawMarkdown, idPrefix), BorderLayout.EAST)
                    },
                )
            } else {
                add(label)
            }
        }
        add(body)
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        if (role != ChatRole.USER) return
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(8)
            g2.color = CHAT_USER_BUBBLE_BG
            g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.color = CHAT_USER_BUBBLE_BORDER
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
        } finally {
            g2.dispose()
        }
    }
}

/** Compact animated status row shown at the bottom of a transcript while a reply is in progress. */
internal class ChatBusyRow(
    label: String = "Answering…",
) : JPanel(BorderLayout()) {
    private val indicator =
        JLabel(label, AnimatedIcon.Default(), SwingConstants.LEFT).apply {
            font = JBUI.Fonts.smallFont()
            foreground = UIUtil.getContextHelpForeground()
        }

    init {
        isOpaque = false
        border = JBUI.Borders.empty(4, 4)
        add(indicator, BorderLayout.WEST)
    }

    fun setLabel(text: String) {
        indicator.text = text
    }
}

/**
 * Displays a tool-call log entry. When [compact] is true or [detail] is blank, shows a single muted line.
 * Otherwise, collapses the tool output behind a clickable, keyboard-reachable disclosure toggle (`▸ Tool · ...`)
 * so multi-tool turns stay scannable.
 */
internal class ChatToolRow(
    private val summary: String,
    tooltip: String?,
    detail: String?,
    compact: Boolean,
) : JPanel(WidthPropagatingStackLayout(JBUI.scale(4))) {
    internal var expanded: Boolean = false
        private set

    private val headerLabel =
        JBLabel(
            if (!compact && !detail.isNullOrBlank()) "▸ Tool · $summary" else "Tool · $summary",
            UIUtil.ComponentStyle.SMALL,
            UIUtil.FontColor.BRIGHTER,
        ).apply {
            toolTipText = tooltip
        }

    /** The tool output until the first expand. The text area is built only then, so collapsed rows hold no Swing text model. */
    private var pendingDetail: String? = detail?.takeIf { !compact && it.isNotBlank() }

    private var detailScroll: JBScrollPane? = null

    init {
        isOpaque = false
        border = JBUI.Borders.empty(2, 4)
        add(headerLabel)
        if (pendingDetail != null) installToggleBehavior()
    }

    private fun detailPane(): JBScrollPane? {
        detailScroll?.let { return it }
        val text = pendingDetail ?: return null
        pendingDetail = null
        val scroll =
            JBScrollPane(
                JBTextArea(text).apply {
                    isEditable = false
                    lineWrap = true
                    wrapStyleWord = true
                    font = JBUI.Fonts.smallFont()
                    rows =
                        text
                            .lineSequence()
                            .take(6)
                            .count()
                            .coerceIn(1, 6)
                    caretPosition = 0
                },
            ).apply {
                isVisible = false
                border = JBUI.Borders.customLine(JBColor.border(), 1)
            }
        detailScroll = scroll
        add(scroll)
        return scroll
    }

    fun toggle() {
        val scroll = detailPane() ?: return
        expanded = !expanded
        scroll.isVisible = expanded
        headerLabel.text = "${if (expanded) "▾" else "▸"} Tool · $summary"
        revalidate()
        repaint()
        SwingUtilities.getAncestorOfClass(ChatTranscriptPanel::class.java, this)?.let {
            it.revalidate()
            it.repaint()
        }
    }

    private fun installToggleBehavior() {
        headerLabel.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        headerLabel.isFocusable = true
        headerLabel.isRequestFocusEnabled = false
        var savedBorder: Border? = null
        var ringed = false
        headerLabel.addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) {
                    if (ringed) return
                    savedBorder = headerLabel.border
                    ringed = true
                    headerLabel.border = FocusRingBorder(savedBorder)
                }

                override fun focusLost(e: FocusEvent) {
                    if (!ringed) return
                    ringed = false
                    headerLabel.border = savedBorder
                    savedBorder = null
                }
            },
        )
        headerLabel.addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) toggle()
                }
            },
        )
        val key = "chat.tool.toggle"
        headerLabel.actionMap.put(
            key,
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) = toggle()
            },
        )
        headerLabel.getInputMap(JComponent.WHEN_FOCUSED).apply {
            put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), key)
            put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), key)
        }
    }
}

/** The heading of an assistant reply: who wrote it, when the model is known. */
internal fun chatReplyLabel(model: String?): String = if (model.isNullOrBlank()) "Insight" else "Insight · $model"

/**
 * The rows a transcript shows for its messages. A session event usually appends a message or changes the last one, so [sync]
 * keeps the rows of the unchanged leading messages and creates rows only for the rest, instead of rebuilding every row.
 */
internal class TranscriptRows<T>(
    private val panel: Container,
) {
    private val shown = mutableListOf<Pair<T, Component>>()

    /**
     * Shows a row for each of [items], made by [create] when the item is new or changed, followed by [trailing] (e.g. a busy row).
     * [reset] recreates every row, as when the transcript switches to another conversation. Returns whether the rows changed.
     */
    fun sync(
        items: List<T>,
        trailing: List<Component> = emptyList(),
        reset: Boolean = false,
        create: (T) -> Component,
    ): Boolean {
        var kept = 0
        if (!reset) {
            val limit = minOf(items.size, shown.size)
            while (kept < limit && shown[kept].first.let { it === items[kept] || it == items[kept] }) kept++
        }
        val unchangedTail =
            kept == items.size &&
                kept == shown.size &&
                panel.componentCount == kept + trailing.size &&
                trailing.indices.all { panel.getComponent(kept + it) === trailing[it] }
        if (unchangedTail) return false
        while (panel.componentCount > kept) panel.remove(panel.componentCount - 1)
        while (shown.size > kept) shown.removeAt(shown.size - 1)
        for (index in kept until items.size) {
            val row = create(items[index])
            shown += items[index] to row
            panel.add(row)
        }
        trailing.forEach(panel::add)
        return true
    }

    fun clear() {
        shown.clear()
        panel.removeAll()
    }
}
