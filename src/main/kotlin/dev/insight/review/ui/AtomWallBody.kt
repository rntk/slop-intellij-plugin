package dev.insight.review.ui

import com.intellij.ide.ui.UISettings
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.review.atoms.AtomEntry
import dev.insight.review.atoms.AtomRef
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
    viewed: AtomFileViewed,
    onlyUnviewed: Boolean,
    fileSummary: String? = null,
    /** Width kept free of text at the right edge for chat buttons; 0 without chats. */
    chatGutter: Int = 0,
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

    private val pad = JBUI.scale(PAD)
    private val gap = JBUI.scale(GAP)
    private val itemGap = JBUI.scale(ITEM_GAP)
    private val titleFont = JBFont.small()
    internal val textFont: Font = JBFont.label().let { it.deriveFont(it.size2D * SUMMARY_FONT_SCALE) }
    private val titleHeight = getFontMetrics(titleFont).height
    val marks = AtomWallMarks(path, viewed)
    private val titleRowHeight = maxOf(titleHeight, marks.iconHeight)
    private val checkboxIndent = marks.gutterWidth + JBUI.scale(CHECKBOX_GAP)

    /** Where the summary texts start, in this body's pixels. */
    val textLeft: Int get() = pad + checkboxIndent
    private val textWidth = (width - 2 * pad).coerceAtLeast(1)
    private val itemTextWidth = (width - 2 * pad - checkboxIndent - chatGutter).coerceAtLeast(1)
    val blocks: List<Block>
    private val placeholderText: WrappedText?
    private val fileSummaryText: WrappedText?

    /** Whether this body is currently showing the whole-file summary instead of atom blocks. */
    internal val showingFileSummary: Boolean get() = fileSummaryText != null

    /** Whether the whole-file summary is the part shown now; it is highlighted like an active block. */
    var fileActive: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }

    /** Whether [point] (this body's pixels) is on the whole-file summary. */
    fun onFileSummary(point: Point): Boolean =
        showingFileSummary && point.x >= 0 && point.x < width && point.y >= 0 && point.y < height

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
        if (fileSummary != null) {
            blocks = emptyList()
            placeholderText = null
            val summary =
                wrapped(fileSummary.trim(), textFont, null, textWidth).also {
                    it.setSize(textWidth, it.preferredSize.height)
                }
            fileSummaryText = summary
            preferredSize = Dimension(width, pad + summary.height + pad)
            size = preferredSize
        } else {
            fileSummaryText = null
            var y = pad
            blocks =
                entries.filterNot { onlyUnviewed && viewed.viewed(it, null) == true }.map { entry ->
                    val summary = entry.summary
                    val textTop = y + titleRowHeight + JBUI.scale(TITLE_GAP)
                    val items: List<Item>
                    val emptyText: WrappedText?
                    val bottom: Int
                    if (summary != null) {
                        val built = mutableListOf<Item>()
                        var itemY = textTop
                        for (segmentIndex in entry.sentenceIndices()) {
                            if (onlyUnviewed && viewed.viewed(entry, segmentIndex) == true) continue
                            val itemText = wrapped(summary.segments[segmentIndex].text.trim(), textFont, null, itemTextWidth)
                            val itemHeight = itemText.preferredSize.height
                            itemText.setSize(itemTextWidth, itemHeight)
                            val itemBottom = itemY + maxOf(itemHeight, marks.iconHeight)
                            built += Item(segmentIndex, itemY, itemBottom, itemText)
                            itemY = itemBottom + itemGap
                        }
                        items = built
                        emptyText = null
                        bottom = (items.lastOrNull()?.bottom ?: textTop) + JBUI.scale(BLOCK_BOTTOM_PADDING)
                    } else {
                        items = emptyList()
                        emptyText =
                            wrapped(
                                InsightBundle.message("atoms.document.no.summary"),
                                textFont.deriveFont(Font.ITALIC),
                                UIUtil.getContextHelpForeground(),
                            ).also {
                                it.setSize(textWidth, it.preferredSize.height)
                            }
                        bottom = textTop + emptyText.height + JBUI.scale(BLOCK_BOTTOM_PADDING)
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
            for (block in blocks) {
                marks.addBlock(block, titleRowHeight)
            }
        }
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
    fun partAt(point: Point): AtomRef? {
        val block = blocks.firstOrNull { point.y >= it.top && point.y < it.bottom } ?: return null
        if (point.x < 0 || point.x >= width) return null
        if (block.items.isEmpty()) return AtomRef(block.entry, null)
        val item = block.items.firstOrNull { point.y >= it.top && point.y < it.bottom } ?: return AtomRef(block.entry, null)
        if (point.x < pad || point.x >= width - pad) return AtomRef(block.entry, null)
        return AtomRef(block.entry, item.segment)
    }

    /** The height of the first line of [hit]'s row: an atom's heading row, or a sentence's first text line. */
    fun firstLineHeight(hit: AtomRef): Int =
        if (hit.segment == null) titleRowHeight else maxOf(getFontMetrics(textFont).height, marks.iconHeight)

    /** The top of [unitId]'s block, in this body's pixels. */
    fun blockTop(unitId: String): Int? = blocks.firstOrNull { it.entry.unit.id == unitId }?.top

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            val clip = g2.clipBounds ?: java.awt.Rectangle(0, 0, width, height)
            if (fileActive && fileSummaryText != null) {
                g2.color = blockColor()
                g2.fillRect(0, 0, width, height)
                g2.color = JBUI.CurrentTheme.Focus.focusColor()
                g2.fillRect(0, 0, JBUI.scale(3), height)
            }
            fileSummaryText?.let { text ->
                val inner = g2.create() as Graphics2D
                try {
                    inner.translate(pad, pad)
                    text.paint(inner)
                } finally {
                    inner.dispose()
                }
            }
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
                val titleBaseline = block.top + (titleRowHeight - titleHeight) / 2 + metrics.ascent
                g2.drawString(clipText(title, metrics, itemTextWidth), textLeft, titleBaseline)
                if (block.items.isNotEmpty()) {
                    for (item in block.items) {
                        val inner = g2.create() as Graphics2D
                        try {
                            inner.translate(textLeft, item.top)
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

    /** Test hook: each block's unit id and text, or the whole-file summary when active. */
    internal fun describe(): List<String> =
        fileSummaryText?.let { listOf("summary: ${it.text}") }
            ?: blocks.map { block ->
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
        const val GAP = 20
        const val ITEM_GAP = 4
        private const val CHECKBOX_GAP = 4
        private const val TITLE_GAP = 2
        private const val BLOCK_BOTTOM_PADDING = 4
        const val BLOCK_ALPHA = 70
        const val SUMMARY_FONT_SCALE = 1.2f
    }
}
