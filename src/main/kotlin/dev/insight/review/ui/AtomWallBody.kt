package dev.insight.review.ui

import com.intellij.ide.ui.UISettings
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.atoms.AtomEntry
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import javax.swing.JComponent
import javax.swing.text.DefaultHighlighter

/**
 * One file's wall of atom summaries in the Atoms document: a block per atom unit in row order, each a dim heading over its
 * brief summary sentences shown as a list. Painted by its host under the document's transform rather than added as a child,
 * so its texts are laid out once at [width] and hit-tested here: [partAt] names the unit and summary sentence under a point.
 */
internal class AtomWallBody(
    val path: String,
    entries: List<AtomEntry>,
    width: Int,
    /** Shown instead of blocks when the file has no units yet. */
    placeholder: String,
) : JComponent() {
    /** One summary sentence in a block, laid out on its own line from [top] to [bottom] in this body's pixels. */
    class Item(
        val segment: Int,
        val top: Int,
        val bottom: Int,
        val text: WrappedText,
    )

    /** One unit's block: its heading at [top], its summary items starting at [textTop], all in this body's pixels. */
    class Block(
        val entry: AtomEntry,
        val top: Int,
        val bottom: Int,
        val textTop: Int,
        val items: List<Item>,
        val emptyText: WrappedText?,
    )

    /** A unit, and the sentence of its summary, under a point; a null [segment] stands for the whole unit. */
    data class Hit(
        val entry: AtomEntry,
        val segment: Int?,
    )

    private val pad = JBUI.scale(PAD)
    private val gap = JBUI.scale(GAP)
    private val itemGap = JBUI.scale(ITEM_GAP)
    private val titleFont = JBFont.small()
    internal val textFont: Font = JBFont.label().let { it.deriveFont(it.size2D * SUMMARY_FONT_SCALE) }
    private val titleHeight = getFontMetrics(titleFont).height
    private val bulletIndent = getFontMetrics(textFont).stringWidth("• ")

    /** Where the summary texts start, in this body's pixels. */
    val textLeft: Int get() = pad + bulletIndent
    private val textWidth = (width - 2 * pad).coerceAtLeast(1)
    private val itemTextWidth = (width - 2 * pad - bulletIndent).coerceAtLeast(1)
    val blocks: List<Block>
    private val placeholderText: WrappedText?

    /** The unit id and sentence highlighted now, if any; a null sentence highlights the whole unit. */
    var active: Pair<String, Int?>? = null
        set(value) {
            if (field == value) return
            field?.let { (id, _) ->
                blocks
                    .firstOrNull { it.entry.unit.id == id }
                    ?.items
                    ?.forEach { it.text.highlighter.removeAllHighlights() }
            }
            field = value
            value?.let(::highlight)
            repaint()
        }

    init {
        var y = pad
        blocks =
            entries.map { entry ->
                val summary = entry.summary
                val textTop = y + titleHeight + JBUI.scale(2)
                val items: List<Item>
                val emptyText: WrappedText?
                val bottom: Int
                if (summary != null) {
                    val built = mutableListOf<Item>()
                    var itemY = textTop
                    for ((segmentIndex, segment) in summary.segments.withIndex()) {
                        val trimmed = segment.text.trim()
                        if (trimmed.isEmpty()) continue
                        val itemText = wrapped(trimmed, textFont, null, itemTextWidth)
                        val itemHeight = itemText.preferredSize.height
                        itemText.setSize(itemTextWidth, itemHeight)
                        val itemBottom = itemY + itemHeight
                        built += Item(segmentIndex, itemY, itemBottom, itemText)
                        itemY = itemBottom + itemGap
                    }
                    items = built
                    emptyText = null
                    bottom = (if (items.isNotEmpty()) items.last().bottom else textTop) + JBUI.scale(4)
                } else {
                    items = emptyList()
                    emptyText =
                        wrapped("No summary yet", textFont.deriveFont(Font.ITALIC), UIUtil.getContextHelpForeground(), textWidth).also {
                            it.setSize(textWidth, it.preferredSize.height)
                        }
                    bottom = textTop + emptyText.height + JBUI.scale(4)
                }
                Block(entry, y, bottom, textTop, items, emptyText).also { y = bottom + gap }
            }
        placeholderText =
            if (blocks.isEmpty()) {
                wrapped(placeholder, textFont.deriveFont(Font.ITALIC), UIUtil.getContextHelpForeground()).also {
                    it.setSize(textWidth, it.preferredSize.height)
                    y += it.height + gap
                }
            } else {
                null
            }
        preferredSize = Dimension(width, y - gap + pad)
        size = preferredSize
    }

    private fun wrapped(
        value: String,
        font: Font,
        color: Color?,
        wrapWidth: Int = textWidth,
    ) = WrappedText(value, wrapWidth).apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = null
        this.font = font
        color?.let { foreground = it }
    }

    private fun highlight(active: Pair<String, Int?>) {
        val (id, segment) = active
        val block = blocks.firstOrNull { it.entry.unit.id == id } ?: return
        val item = segment?.let { seg -> block.items.firstOrNull { it.segment == seg } } ?: return
        val length = item.text.text.length
        if (length <= 0) return
        runCatching {
            item.text.highlighter.addHighlight(0, length, DefaultHighlighter.DefaultHighlightPainter(sentenceColor()))
        }
    }

    /** The unit and sentence at [point] (this body's pixels); headings and padding stand for the whole unit. */
    fun partAt(point: Point): Hit? {
        val block = blocks.firstOrNull { point.y >= it.top && point.y < it.bottom } ?: return null
        if (point.x < 0 || point.x >= width) return null
        if (block.items.isEmpty()) return Hit(block.entry, null)
        val item = block.items.firstOrNull { point.y >= it.top && point.y < it.bottom } ?: return Hit(block.entry, null)
        if (point.x < pad || point.x >= width - pad) return Hit(block.entry, null)
        return Hit(block.entry, item.segment)
    }

    /** The top of [unitId]'s block, in this body's pixels. */
    fun blockTop(unitId: String): Int? = blocks.firstOrNull { it.entry.unit.id == unitId }?.top

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            val clip = g2.clipBounds ?: java.awt.Rectangle(0, 0, width, height)
            placeholderText?.let { text ->
                val inner = g2.create() as Graphics2D
                try {
                    inner.translate(pad, pad)
                    text.paint(inner)
                } finally {
                    inner.dispose()
                }
            }
            val metrics = g2.getFontMetrics(titleFont)
            val textMetrics = g2.getFontMetrics(textFont)
            val activeId = active?.first
            for ((index, block) in blocks.withIndex()) {
                if (block.bottom < clip.y || block.top > clip.y + clip.height) continue
                if (block.entry.unit.id == activeId) {
                    g2.color = blockColor()
                    g2.fillRect(0, block.top - gap / 2, width, block.bottom - block.top + gap)
                    g2.color = JBUI.CurrentTheme.Focus.focusColor()
                    g2.fillRect(0, block.top - gap / 2, JBUI.scale(3), block.bottom - block.top + gap)
                }
                if (index > 0) {
                    g2.color = JBColor.border()
                    g2.drawLine(pad, block.top - gap / 2, width - pad, block.top - gap / 2)
                }
                g2.font = titleFont
                g2.color = UIUtil.getContextHelpForeground()
                val title = unitTitle(block.entry.unit)
                g2.drawString(clipText(title, metrics, width - 2 * pad), pad, block.top + metrics.ascent)
                if (block.items.isNotEmpty()) {
                    for (item in block.items) {
                        g2.font = textFont
                        g2.color = UIUtil.getContextHelpForeground()
                        g2.drawString("•", pad, item.top + textMetrics.ascent)
                        val inner = g2.create() as Graphics2D
                        try {
                            inner.translate(pad + bulletIndent, item.top)
                            item.text.paint(inner)
                        } finally {
                            inner.dispose()
                        }
                    }
                } else {
                    block.emptyText?.let { empty ->
                        val inner = g2.create() as Graphics2D
                        try {
                            inner.translate(pad, block.textTop)
                            empty.paint(inner)
                        } finally {
                            inner.dispose()
                        }
                    }
                }
            }
        } finally {
            g2.dispose()
        }
    }

    private fun clipText(
        text: String,
        metrics: java.awt.FontMetrics,
        width: Int,
    ): String {
        if (metrics.stringWidth(text) <= width) return text
        var end = text.length
        while (end > 0 && metrics.stringWidth(text.substring(0, end) + "…") > width) end--
        return text.substring(0, end) + "…"
    }

    private fun sentenceColor(): Color = UIUtil.getListSelectionBackground(false)

    private fun blockColor(): Color {
        val base = UIUtil.getListSelectionBackground(false)
        return Color(base.red, base.green, base.blue, BLOCK_ALPHA)
    }

    /** Test hook: each block's unit id and text. */
    internal fun describe(): List<String> =
        blocks.map { block ->
            val body =
                if (block.items.isNotEmpty()) {
                    block.items.joinToString("\n") { it.text.text }
                } else {
                    block.emptyText?.text.orEmpty()
                }
            "${block.entry.unit.id}: $body"
        }

    internal companion object {
        const val PAD = 10
        const val GAP = 10
        const val ITEM_GAP = 4
        const val BLOCK_ALPHA = 70
        const val SUMMARY_FONT_SCALE = 1.2f
    }
}
