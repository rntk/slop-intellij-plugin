package dev.insight.codereview

import com.intellij.openapi.Disposable
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.ui.CodeHeatmapDocumentPanel
import dev.insight.review.wall.WallChatPanel
import dev.insight.review.wall.WallChats
import dev.insight.review.wall.releaseInactive
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.JLabel
import javax.swing.JPanel

/**
 * The Code Heatmap's docked chat pane: shows the focused block's score pill, name, location, and heatmap query,
 * followed by that block's conversations. Inactive windows without drafts are evicted on switch.
 */
internal class CodeHeatmapChatDock(
    private val chats: WallChats,
    private val onClose: () -> Unit,
    private val onReveal: (HeatBlock) -> Unit,
    private val id: String = "code-heatmap",
) : JPanel(BorderLayout()),
    Disposable {
    private val windows = HashMap<String, WallChatPanel>()
    private val context = JPanel(BorderLayout()).apply { isOpaque = false }

    /** The key of the block chat shown now. */
    var currentKey: String? = null
        private set
    private var currentTarget: HeatChatTarget? = null

    init {
        name = "$id-chat-dock"
        isOpaque = true
        background = UIUtil.getPanelBackground()
        border = JBUI.Borders.compound(JBUI.Borders.customLineLeft(JBColor.border()), JBUI.Borders.empty(8, 8, 8, 8))
        minimumSize = Dimension(JBUI.scale(MIN_WIDTH), 0)
        add(context, BorderLayout.NORTH)
    }

    /** Shows the chat for [target], creating its window on first use, and moves focus to its input. */
    fun show(target: HeatChatTarget) {
        val previous = currentKey?.let(windows::get)
        currentKey = target.key
        currentTarget = target
        val window =
            windows.getOrPut(target.key) {
                WallChatPanel(
                    target.key,
                    chats,
                    heatChatText(target),
                    id = id,
                    onClose = onClose,
                )
            }
        if (previous !== window) {
            previous?.let(::remove)
            windows.releaseInactive { it == target.key }
            add(window, BorderLayout.CENTER)
        }
        showContext(target)
        revalidate()
        repaint()
        window.input.requestFocusInWindow()
    }

    /** Updates the context header when [target]'s score, threshold, or query changes while keeping the active chat intact. */
    fun refreshContext(target: HeatChatTarget) {
        if (currentKey != target.key) return
        currentTarget = target
        showContext(target)
        revalidate()
        repaint()
    }

    /** Detaches the shown chat, drops its target reference, and disposes inactive windows without drafts. */
    fun clear() {
        currentKey?.let(windows::get)?.let(::remove)
        currentKey = null
        currentTarget = null
        context.removeAll()
        windows.releaseInactive { false }
        revalidate()
        repaint()
    }

    internal fun currentTarget(): HeatChatTarget? = currentTarget

    internal fun activeWindow(): WallChatPanel? = currentKey?.let(windows::get)

    private fun showContext(target: HeatChatTarget) {
        context.removeAll()
        val small = JBFont.small()
        val scoreText = heatChatScoreLabel(target.score, target.failure)
        val badge =
            object : JLabel(scoreText) {
                override fun paintComponent(g: Graphics) {
                    val g2 = g.create() as Graphics2D
                    try {
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                        g2.color =
                            when {
                                target.score != null -> CodeHeatmapDocumentPanel.heatColor(target.score, 40)
                                target.failure != null -> ColorUtil.withAlpha(JBColor.RED, 0.14)
                                else -> ColorUtil.withAlpha(UIUtil.getContextHelpForeground(), 0.12)
                            }
                        val arc = JBUI.scale(8)
                        g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                    } finally {
                        g2.dispose()
                    }
                    super.paintComponent(g)
                }
            }.apply {
                name = "code-heatmap-chat-score"
                font = small.deriveFont(Font.BOLD, small.size2D * 0.9f)
                foreground =
                    when {
                        target.score != null -> UIUtil.getLabelForeground()
                        target.failure != null -> JBColor.RED
                        else -> UIUtil.getContextHelpForeground()
                    }
                border = JBUI.Borders.empty(1, 6)
            }

        val locationText = "${target.block.filePath} · lines ${target.block.lines.first}-${target.block.lines.last}"
        val subject =
            JLabel(target.block.name).apply {
                name = "code-heatmap-chat-subject"
                font = JBFont.label().asBold()
                icon = fileIcon(target.block.filePath)
                toolTipText = locationText
                minimumSize = Dimension(0, preferredSize.height)
            }
        val show =
            ActionLink("Show") { currentTarget?.let { onReveal(it.block) } }.apply {
                name = "code-heatmap-chat-reveal"
                font = small
                toolTipText = "Focus this block in the heatmap"
            }

        val top =
            JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(badge, BorderLayout.WEST)
                add(subject, BorderLayout.CENTER)
                add(show, BorderLayout.EAST)
            }
        val rows = JPanel(VerticalLayout(JBUI.scale(3))).apply { isOpaque = false }
        rows.add(top)
        rows.add(
            JLabel(locationText).apply {
                font = small
                foreground = UIUtil.getContextHelpForeground()
                toolTipText = locationText
                minimumSize = Dimension(0, preferredSize.height)
            },
        )
        target.query?.trim()?.takeIf { it.isNotEmpty() }?.let { query ->
            rows.add(
                JLabel("Query: \"$query\"").apply {
                    name = "code-heatmap-chat-query"
                    font = small.deriveFont(Font.ITALIC)
                    foreground = UIUtil.getContextHelpForeground()
                    toolTipText = query
                    minimumSize = Dimension(0, preferredSize.height)
                },
            )
        }
        context.border = JBUI.Borders.empty(0, 2, 8, 2)
        context.add(rows, BorderLayout.CENTER)
        context.revalidate()
    }

    private fun fileIcon(path: String) =
        runCatching { FileTypeManager.getInstance().getFileTypeByFileName(path.substringAfterLast('/')).icon }.getOrNull()

    override fun dispose() {
        windows.values.forEach(Disposer::dispose)
        windows.clear()
        currentKey = null
        currentTarget = null
        removeAll()
    }

    internal companion object {
        const val WIDTH = 380
        const val MIN_WIDTH = 280
    }
}
