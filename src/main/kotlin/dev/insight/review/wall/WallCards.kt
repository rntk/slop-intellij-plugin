package dev.insight.review.wall

import com.intellij.ide.ui.UISettings
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.ui.keyboardReachable
import dev.insight.ui.paintFocusRing
import java.awt.BasicStroke
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import javax.swing.JToggleButton
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import kotlin.math.roundToInt

/**
 * Inline continuation card placed on the host.surface after the loaded blocks when more files remain unloaded.
 */
internal class WallMoreView(
    private val host: WallHost,
) : JComponent() {
    init {
        name = "${host.labels.id}-more"
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) host.loadMore()
                }
            },
        )
        addMouseWheelListener { e ->
            e.consume()
            host.surface.dispatchEvent(SwingUtilities.convertMouseEvent(this, e, host.surface))
        }
        ToolTipManager.sharedInstance().registerComponent(this)
    }

    override fun getToolTipText(event: MouseEvent): String? =
        host.remainingFilesCount.takeIf { it > 0 }?.let { rem ->
            "${wallMoreCardTitle(host.shownFilesCount, host.totalFilesCount)} — ${wallLoadMoreAction(rem, host.loadChunk)}"
        }

    fun logicalSize(): Dimension {
        val m = host.views.firstOrNull()?.metrics ?: host.metrics()
        val width = host.views.firstOrNull()?.blockWidth ?: (60 * m.charWidth + 2 * m.padding)
        val height = m.headerHeight + m.lineHeight + 2 * m.padding
        return Dimension(width, height)
    }

    override fun getPreferredSize(): Dimension =
        logicalSize().let { Dimension((it.width * host.zoom).roundToInt(), (it.height * host.zoom).roundToInt()) }

    override fun paintComponent(g: Graphics) {
        val rem = host.remainingFilesCount
        if (rem <= 0) return
        val g2 = g.create() as Graphics2D
        val z = host.zoom
        val arc = (JBUI.scale(8) * z).roundToInt().coerceAtLeast(2)
        try {
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            if (z != 1.0) g2.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
            val scheme = WallPaint.scheme()
            val m = host.views.firstOrNull()?.metrics ?: host.metrics()
            g2.color = scheme.defaultBackground
            g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            val strokeW = (JBUI.scale(1) * z).toFloat().coerceAtLeast(1f)
            val dash = (JBUI.scale(4) * z).toFloat().coerceAtLeast(2f)
            g2.color = ColorUtil.withAlpha(JBColor.border(), 0.8)
            g2.stroke = BasicStroke(strokeW, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(dash, dash), 0f)
            g2.draw(RoundRectangle2D.Float(strokeW / 2f, strokeW / 2f, width - strokeW, height - strokeW, arc.toFloat(), arc.toFloat()))

            val text = WallPaint.textFont().let { it.deriveFont(it.size2D * z.toFloat()) }
            val pad = m.padding * z
            val headerHeight = m.headerHeight * z
            if (text.size2D < WallPaint.SKETCH_FONT_SIZE) {
                g2.color = ColorUtil.withAlpha(JBUI.CurrentTheme.Link.Foreground.ENABLED, 0.5)
                val h = (headerHeight / 2).roundToInt().coerceAtLeast(1)
                g2.fillRect(
                    pad.roundToInt(),
                    (headerHeight / 4).roundToInt(),
                    ((width - 2 * pad) * 0.6).roundToInt().coerceAtLeast(1),
                    h,
                )
                return
            }
            val hFont = WallPaint.headerFont().let { it.deriveFont(it.size2D * z.toFloat()) }
            g2.font = hFont
            val fm = g2.fontMetrics
            val title = wallMoreCardTitle(host.shownFilesCount, host.totalFilesCount)
            val titleY = ((headerHeight - fm.height) / 2 + fm.ascent + JBUI.scale(1) * z).toFloat()
            g2.color = UIUtil.getContextHelpForeground()
            g2.drawString(title, pad.toFloat(), titleY)

            g2.font = hFont
            val action = wallLoadMoreAction(rem, host.loadChunk)
            val actionY = (headerHeight + m.padding * z + fm.ascent).toFloat()
            g2.color = JBUI.CurrentTheme.Link.Foreground.ENABLED
            g2.drawString(action, pad.toFloat(), actionY)
        } finally {
            g2.dispose()
        }
    }
}

/**
 * The tab on [view]'s right edge that folds and unfolds the file's chat window. It reads "Chat" upright at legible zooms,
 * marks a file that has a conversation with a dot, and takes the link colour while its window is open.
 */
internal class WallChatTab(
    private val host: WallHost,
    private val view: WallView.BlockView,
) : JToggleButton() {
    private val path = view.block.path

    init {
        name = "${host.labels.id}-chat-tab:$path"
        getAccessibleContext().accessibleName = InsightBundle.message("wall.chat.file.accessible.name", path)
        getAccessibleContext().accessibleDescription = host.labels.chatTabTooltip
        isSelected = host.chatShown(path)
        isBorderPainted = false
        isOpaque = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        keyboardReachable()
        addActionListener {
            host.activate(view)
            host.toggleChat(path)
        }
        ToolTipManager.sharedInstance().registerComponent(this)
    }

    override fun getToolTipText(event: MouseEvent): String =
        if (host.chatShown(path)) {
            "Fold the chat about this file"
        } else {
            host.labels.chatTabTooltip +
                if (host.chats?.hasConversation(path) == true) " (has earlier host.chats)" else ""
        }

    override fun contains(
        x: Int,
        y: Int,
    ): Boolean = !host.cardMotion.moving(path) && super.contains(x, y)

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            WallPaint.applyOpacity(g2, host.cardMotion.alpha(path))
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            UISettings.setupAntialiasing(g2)
            val open = host.chatShown(path)
            val link = JBUI.CurrentTheme.Link.Foreground.ENABLED
            val background = WallPaint.scheme().defaultBackground
            val arc = (JBUI.scale(8) * host.zoom).roundToInt().coerceAtLeast(2)
            // Squared off on the left, where it meets the block, and rounded on the right.
            val shape =
                java.awt.geom.Area(
                    RoundRectangle2D.Float(-arc.toFloat(), 0f, width + arc - 1f, height - 1f, arc.toFloat(), arc.toFloat()),
                )
            g2.color = if (open) ColorUtil.mix(background, link, 0.18) else background
            g2.fill(shape)
            g2.color = if (open) ColorUtil.withAlpha(link, 0.7) else ColorUtil.withAlpha(JBColor.border(), 0.6)
            g2.draw(shape)
            paintFocusRing(g2, this, arc = 4)
            val muted = UIUtil.getContextHelpForeground()
            val talked = host.chats?.hasConversation(path) == true
            val font = WallPaint.headerFont().let { it.deriveFont(it.size2D * 0.85f * host.zoom.toFloat()) }
            if (font.size2D < MIN_TAB_FONT_SIZE) {
                // Too small to read: a dot marks a file that has a chat.
                if (talked || open) {
                    g2.color = link
                    val d = (width / 2).coerceAtLeast(2)
                    g2.fillOval((width - d) / 2, (height - d) / 2, d, d)
                }
                return
            }
            g2.font = font
            val fm = g2.fontMetrics
            val label = "Chat"
            val dot = if (talked && !open) (JBUI.scale(5) * host.zoom).roundToInt().coerceIn(2, (width - 2).coerceAtLeast(2)) else 0
            if (dot > 0) {
                g2.color = if (host.chats!!.busy(path)) muted else link
                g2.fillOval((width - dot) / 2, (JBUI.scale(4) * host.zoom).roundToInt(), dot, dot)
            }
            g2.color = if (open) link else muted
            // Read top to bottom, as side tabs are: turned a quarter clockwise, glyphs rise to the right of the baseline.
            g2.translate((width - fm.ascent + fm.descent) / 2.0, (height - fm.stringWidth(label) + dot) / 2.0)
            g2.rotate(Math.PI / 2)
            g2.drawString(label, 0f, 0f)
        } finally {
            g2.dispose()
        }
    }

    companion object {
        val WIDTH = JBUI.scale(18)
        val HEIGHT = JBUI.scale(60)
        private const val MIN_TAB_FONT_SIZE = 7f
    }
}

/**
 * A thin vertical rule before a header control that shows and hides with it, so the controls read as separate buttons.
 */
internal class WallHeaderDivider(
    control: JComponent,
) : JComponent() {
    init {
        isVisible = control.isVisible
        control.addComponentListener(
            object : ComponentAdapter() {
                override fun componentShown(e: ComponentEvent) {
                    isVisible = true
                }

                override fun componentHidden(e: ComponentEvent) {
                    isVisible = false
                }
            },
        )
    }

    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(1), JBUI.scale(16))

    override fun paintComponent(g: Graphics) {
        g.color = JBColor.border()
        g.fillRect(0, 0, width, height)
    }
}
