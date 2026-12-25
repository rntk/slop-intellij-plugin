package dev.insight.review.ui

import com.intellij.ide.ui.UISettings
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.linkedtext.ReportLink
import dev.insight.review.atoms.AtomEntry
import dev.insight.review.atoms.AtomRef
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import javax.swing.JComponent
import javax.swing.text.DefaultHighlighter
import kotlin.math.roundToInt

/**
 * One file's wall of atom summaries in the Atoms document: a block per atom unit in row order, each a dim heading over its
 * brief summary sentences shown as a list. Painted by its host under the document's transform rather than added as a child,
 * so its texts are laid out once at [width] and hit-tested here: [partAt] names the unit and summary sentence under a point.
 *
 * Blocks and sentences can fold away and back in place ([transitions], [relayout]); while [dimViewed], viewed rows are
 * painted dimmed until they leave.
 */
internal class AtomWallBody(
    val path: String,
    entries: List<AtomEntry>,
    width: Int,
    /** Shown instead of blocks when the file has no units yet. */
    placeholder: String,
    private val viewed: AtomFileViewed,
    onlyUnviewed: Boolean,
    fileSummary: String? = null,
    /** Width kept free of text at the right edge for chat buttons; 0 without chats. */
    chatGutter: Int = 0,
    val summaryPane: AtomSummaryPane? = null,
    private val topics: Map<String, String> = emptyMap(),
) : JComponent() {
    /**
     * One summary sentence in a block, laid out on its own line from [top] to [bottom] in this body's pixels. Its wrapped
     * [text] component is created on first use (painting or highlighting), so only rows that come on screen get one.
     */
    class Item(
        val segment: Int,
        /** The sentence shown. */
        val value: String,
        /** The row's height while fully shown. */
        val rowHeight: Int,
        createText: () -> WrappedText,
    ) {
        private val lazyText = lazy(LazyThreadSafetyMode.NONE, createText)
        val text: WrappedText by lazyText

        /** Whether [text] has been created yet. */
        internal val textCreated: Boolean get() = lazyText.isInitialized()

        var top: Int = 0
            internal set
        var bottom: Int = 0
            internal set
    }

    /** One unit's block: its heading at [top], its summary items starting at [textTop], all in this body's pixels. */
    class Block(
        val entry: AtomEntry,
        val items: List<Item>,
        val emptyText: WrappedText?,
    ) {
        var top: Int = 0
            internal set
        var bottom: Int = 0
            internal set
        var textTop: Int = 0
            internal set
        var naturalHeight: Int = 0
            internal set
        var extraHeight: Int = 0
            internal set
    }

    private val pad = JBUI.scale(PAD)
    private val gap = JBUI.scale(GAP)
    private val itemGap = JBUI.scale(ITEM_GAP)
    private val titleGap = JBUI.scale(TITLE_GAP)
    private val bottomPad = JBUI.scale(BLOCK_BOTTOM_PADDING)
    private val titleFont = JBFont.small()
    internal val textFont: Font = JBFont.label().let { it.deriveFont(it.size2D * SUMMARY_FONT_SCALE) }
    private val titleHeight = getFontMetrics(titleFont).height
    val marks = AtomWallMarks(path, viewed)
    private val titleRowHeight = maxOf(titleHeight, marks.iconHeight)
    private val checkboxIndent = marks.gutterWidth + JBUI.scale(CHECKBOX_GAP)

    /** Where the summary texts start, in this body's pixels. */
    val textLeft: Int get() = pad + checkboxIndent
    private val layoutWidth = width
    private val textWidth = (width - 2 * pad).coerceAtLeast(1)
    private val itemTextWidth = (width - 2 * pad - checkboxIndent - chatGutter).coerceAtLeast(1)

    /** Every block built, including ones folded away; see [shownBlocks]. */
    val blocks: List<Block>
    private val placeholderText: WrappedText?
    private val fileSummaryText: String? = fileSummary?.trim()
    private val fileSummaryView: JComponent?

    /** How rows fold away and back; null shows every row as built. */
    var transitions: AtomRowTransitions? = null

    /** Whether viewed rows are painted dimmed, as they wait to leave a page that shows only unviewed rows. */
    var dimViewed: Boolean = onlyUnviewed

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
    fun onFileSummary(point: Point): Boolean = showingFileSummary && point.x >= 0 && point.x < width && point.y >= 0 && point.y < height

    fun summaryLink(point: Point): ReportLink? = summaryPane?.linkAtPoint(Point(point.x - pad, point.y - pad))

    /** The unit id and sentence highlighted now, if any; a null sentence highlights the whole unit. */
    var active: Pair<String, Int?>? = null
        set(value) {
            if (field == value) return
            field?.let { (id, _) ->
                blocks
                    .firstOrNull { it.entry.unit.id == id }
                    ?.items
                    ?.forEach { if (it.textCreated) it.text.highlighter.removeAllHighlights() }
            }
            field = value
            value?.let(::highlight)
            repaint()
        }

    init {
        if (fileSummaryText != null) {
            blocks = emptyList()
            placeholderText = null
            fileSummaryView = summaryPane?.apply {
                font = textFont
                wrapAt(textWidth)
            } ?: wrapped(fileSummaryText, textFont, null, textWidth)
            relayout()
        } else {
            fileSummaryView = null
            blocks =
                entries.filterNot { onlyUnviewed && viewed.viewed(it, null) == true }.map { entry ->
                    val summary = entry.summary
                    if (summary != null) {
                        val items =
                            entry.sentenceIndices().filterNot { onlyUnviewed && viewed.viewed(entry, it) == true }.map { segmentIndex ->
                                val value = summary.segments[segmentIndex].text.trim()
                                val itemHeight = measuredHeight(value, textFont, itemTextWidth)
                                Item(segmentIndex, value, maxOf(itemHeight, marks.iconHeight)) {
                                    wrapped(value, textFont, null, itemTextWidth).also { it.setSize(itemTextWidth, itemHeight) }
                                }
                            }
                        Block(entry, items, null)
                    } else {
                        val emptyText =
                            wrapped(
                                InsightBundle.message("atoms.document.no.summary"),
                                textFont.deriveFont(Font.ITALIC),
                                UIUtil.getContextHelpForeground(),
                            ).also {
                                it.setSize(textWidth, it.preferredSize.height)
                            }
                        Block(entry, emptyList(), emptyText)
                    }
                }
            placeholderText =
                if (blocks.isEmpty()) {
                    wrapped(placeholder, textFont.deriveFont(Font.ITALIC), UIUtil.getContextHelpForeground()).also {
                        it.setSize(textWidth, it.preferredSize.height)
                    }
                } else {
                    null
                }
            relayout()
            for (block in blocks) {
                marks.addBlock(block, titleRowHeight, this)
            }
        }
    }

    fun blockKey(unitId: String) = blockKey(path, unitId)

    fun itemKey(
        unitId: String,
        segment: Int,
    ) = itemKey(path, unitId, segment)

    /** The row key of [hit]: its sentence, or its whole block. */
    fun rowKey(hit: AtomRef) = hit.segment?.let { itemKey(hit.unit.id, it) } ?: blockKey(hit.unit.id)

    private fun shown(key: String) = transitions?.shown(key) ?: 1.0

    private fun alpha(key: String) = transitions?.alpha(key) ?: 1.0

    /** Whether [block] is on the page and not on its way in or out, so it takes clicks. */
    private fun live(key: String) = transitions?.let { !it.gone(key) && !it.moving(key) } ?: true

    /** Blocks not folded away, with their sentences laid out. */
    val shownBlocks: List<Block> get() = blocks.filter { shown(blockKey(it.entry.unit.id)) > 0.0 }

    /** Whether [hit]'s row (and its block) is on the page and can take clicks and focus. */
    fun takesInput(hit: AtomRef): Boolean {
        val block = blockKey(hit.unit.id)
        return live(block) && (hit.segment == null || live(itemKey(hit.unit.id, hit.segment)))
    }

    /** How opaque [hit]'s controls are painted, following its row and block. */
    fun rowAlpha(hit: AtomRef): Double = alpha(blockKey(hit.unit.id)) * (hit.segment?.let { alpha(itemKey(hit.unit.id, it)) } ?: 1.0)

    /** Where [hit]'s row is now, in this body's pixels, clipped to its block; empty once folded away. */
    fun rowSpan(hit: AtomRef): IntRange {
        val block = blocks.firstOrNull { it.entry.unit.id == hit.unit.id } ?: return IntRange.EMPTY
        if (hit.segment == null) return block.top until minOf(block.textTop, block.bottom)
        val item = block.items.firstOrNull { it.segment == hit.segment } ?: return IntRange.EMPTY
        return item.top until minOf(item.bottom, block.bottom)
    }

    /**
     * Lays the blocks and sentences out again as far as each is shown now, and resizes this body; true when its height
     * changed. A row folded away takes no room, so with every row fully shown or gone the layout equals a fresh build
     * without the gone rows.
     */
    fun relayout(): Boolean {
        val before = height
        fileSummaryView?.let { summary ->
            summary.setSize(textWidth, summary.preferredSize.height)
            preferredSize = Dimension(layoutWidth, pad + summary.height + pad)
            size = preferredSize
            return height != before
        }
        val bodyHeight: Int
        if (blocks.isEmpty()) {
            bodyHeight = pad + (placeholderText?.height ?: 0) + pad
        } else {
            var y = pad.toDouble()
            var maxBlock = 0.0
            for (block in blocks) {
                val id = block.entry.unit.id
                val q = shown(blockKey(id))
                block.top = y.roundToInt()
                block.textTop = block.top + titleRowHeight + titleGap
                val naturalBottom =
                    if (block.emptyText != null) {
                        block.textTop + block.emptyText.height + bottomPad
                    } else {
                        var itemY = block.textTop.toDouble()
                        var maxItem = 0.0
                        for (item in block.items) {
                            val p = shown(itemKey(id, item.segment))
                            item.top = itemY.roundToInt()
                            item.bottom = (itemY + item.rowHeight * p).roundToInt()
                            itemY += (item.rowHeight + itemGap) * p
                            maxItem = maxOf(maxItem, p)
                        }
                        (itemY - itemGap * maxItem).roundToInt() + bottomPad
                    }
                val natural = naturalBottom - block.top
                block.naturalHeight = natural
                val full = natural + block.extraHeight
                block.bottom = block.top + (full * q).roundToInt()
                y += (full + gap) * q
                maxBlock = maxOf(maxBlock, q)
            }
            bodyHeight = (y - gap * maxBlock).roundToInt() + pad
        }
        preferredSize = Dimension(layoutWidth, bodyHeight)
        size = preferredSize
        return bodyHeight != before
    }

    /**
     * What is at body pixel [y], to keep it in place while rows above it fold: the row's key and how far into it [y] is.
     * Null above the first block.
     */
    fun anchorAt(y: Int): Pair<String, Int>? {
        val shown = shownBlocks
        val at = shown.indexOfLast { it.top <= y }.takeIf { it >= 0 } ?: return null
        val block = shown[at]
        // In the gap below a block, what follows is what the reader looks at.
        if (y >= block.bottom) {
            val next = shown.getOrNull(at + 1) ?: return END to (y - height)
            return blockKey(next.entry.unit.id) to (y - next.top)
        }
        val id = block.entry.unit.id
        val items = block.items.filter { shown(itemKey(id, it.segment)) > 0.0 }
        val item = items.indexOfLast { it.top <= y }.takeIf { it >= 0 } ?: return blockKey(id) to (y - block.top)
        val row = items[item]
        if (y >= row.bottom) items.getOrNull(item + 1)?.let { return itemKey(id, it.segment) to (y - it.top) }
        return itemKey(id, row.segment) to (y - row.top)
    }

    /** Where [anchor] from [anchorAt] is now, in body pixels; null if its row is gone. */
    fun positionOf(anchor: Pair<String, Int>): Int? {
        val (key, offset) = anchor
        if (key == END) return height + offset

        fun at(
            top: Int,
            bottom: Int,
        ) = top + if (offset > 0) offset.coerceAtMost(maxOf(0, bottom - top)) else offset
        for (block in blocks) {
            val id = block.entry.unit.id
            if (key == blockKey(id)) return at(block.top, block.bottom)
            for (item in block.items) {
                if (key == itemKey(id, item.segment)) return at(item.top, item.bottom)
            }
        }
        return null
    }

    private fun wrapped(
        value: String,
        font: Font,
        color: Color?,
        wrapWidth: Int = textWidth,
    ) = wrappedText(value, font, color, wrapWidth)

    private fun highlight(active: Pair<String, Int?>) {
        val (id, segment) = active
        val block = blocks.firstOrNull { it.entry.unit.id == id } ?: return
        val item = segment?.let { seg -> block.items.firstOrNull { it.segment == seg } } ?: return
        val length = item.value.length
        if (length <= 0) return
        runCatching {
            item.text.highlighter.addHighlight(0, length, DefaultHighlighter.DefaultHighlightPainter(sentenceColor()))
        }
    }

    /** The unit and sentence at [point] (this body's pixels); headings and padding stand for the whole unit. */
    fun partAt(point: Point): AtomRef? {
        val block =
            blocks.firstOrNull { point.y >= it.top && point.y < it.bottom && live(blockKey(it.entry.unit.id)) } ?: return null
        if (point.x < 0 || point.x >= width) return null
        if (block.items.isEmpty()) return AtomRef(block.entry, null)
        val id = block.entry.unit.id
        val item =
            block.items.firstOrNull { point.y >= it.top && point.y < it.bottom && live(itemKey(id, it.segment)) }
                ?: return AtomRef(block.entry, null)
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
            fileSummaryView?.let { text ->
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
            val activeId = active?.first
            var first = true
            for (block in blocks) {
                val blockKey = blockKey(block.entry.unit.id)
                if (shown(blockKey) <= 0.0) continue
                val separator = !first
                first = false
                if (block.bottom < clip.y || block.top > clip.y + clip.height) continue
                val blockAlpha = alpha(blockKey)
                if (blockAlpha <= 0.0) continue
                val layer = g2.create() as Graphics2D
                try {
                    if (blockAlpha < 1.0) layer.composite = AlphaComposite.SrcOver.derive(blockAlpha.toFloat())
                    paintBlock(layer, block, separator, block.entry.unit.id == activeId)
                } finally {
                    layer.dispose()
                }
            }
        } finally {
            g2.dispose()
        }
    }

    private fun paintBlock(
        g2: Graphics2D,
        block: Block,
        separator: Boolean,
        active: Boolean,
    ) {
        val id = block.entry.unit.id
        if (active) {
            g2.color = blockColor()
            g2.fillRect(0, block.top - gap / 2, width, block.bottom - block.top + gap)
            g2.color = JBUI.CurrentTheme.Focus.focusColor()
            g2.fillRect(0, block.top - gap / 2, JBUI.scale(3), block.bottom - block.top + gap)
        }
        if (separator) {
            g2.color = JBColor.border()
            g2.drawLine(pad, block.top - gap / 2, width - pad, block.top - gap / 2)
        }
        // A folding block shows only as much of itself as it still takes room for.
        g2.clipRect(0, block.top, width, block.bottom - block.top)
        val clip = g2.clipBounds ?: java.awt.Rectangle(0, block.top, width, block.bottom - block.top)
        val dim = dimViewed && viewed.viewed(block.entry, null) == true
        val metrics = g2.getFontMetrics(titleFont)
        g2.font = titleFont
        g2.color = UIUtil.getContextHelpForeground()
        val title = listOfNotNull(topics[block.entry.unit.key], unitTitle(block.entry.unit)).joinToString(" · ")
        val titleBaseline = block.top + (titleRowHeight - titleHeight) / 2 + metrics.ascent
        withAlpha(g2, if (dim) DIM_ALPHA else 1.0) { it.drawString(clipText(title, metrics, itemTextWidth), textLeft, titleBaseline) }
        if (block.items.isNotEmpty()) {
            for (item in block.items) {
                val key = itemKey(id, item.segment)
                if (shown(key) <= 0.0) continue
                val itemDim = dimViewed && viewed.viewed(block.entry, item.segment) == true
                val itemAlpha = alpha(key) * (if (itemDim) DIM_ALPHA else 1.0)
                if (itemAlpha <= 0.0) continue
                if (item.bottom < clip.y || item.top > clip.y + clip.height) continue
                withAlpha(g2, itemAlpha) { inner ->
                    inner.clipRect(0, item.top, width, item.bottom - item.top)
                    inner.translate(textLeft, item.top)
                    item.text.paint(inner)
                }
            }
        } else {
            block.emptyText?.let { empty ->
                withAlpha(g2, 1.0) { inner ->
                    inner.translate(pad, block.textTop)
                    empty.paint(inner)
                }
            }
        }
    }

    private inline fun withAlpha(
        g: Graphics2D,
        alpha: Double,
        paint: (Graphics2D) -> Unit,
    ) {
        val inner = g.create() as Graphics2D
        try {
            if (alpha < 1.0) {
                val base = (inner.composite as? AlphaComposite)?.alpha ?: 1f
                inner.composite = AlphaComposite.SrcOver.derive((base * alpha).toFloat())
            }
            paint(inner)
        } finally {
            inner.dispose()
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

    /** Test hook: each shown block's unit id and its shown sentences, or the whole-file summary when active. */
    internal fun describe(): List<String> =
        fileSummaryText?.let { listOf("summary: $it") }
            ?: shownBlocks.map { block ->
                val id = block.entry.unit.id
                val body =
                    if (block.items.isNotEmpty()) {
                        block.items.filter { shown(itemKey(id, it.segment)) > 0.0 }.joinToString("\n") { it.value }
                    } else {
                        block.emptyText?.text.orEmpty()
                    }
                "$id: $body"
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

        /** How opaque a viewed row is while it waits to leave. */
        const val DIM_ALPHA = 0.45

        /** The transition key of a unit's whole block in [path]'s wall. */
        fun blockKey(
            path: String,
            unitId: String,
        ) = "$path#b:$unitId"

        /** The transition key of one summary sentence in [path]'s wall. */
        fun itemKey(
            path: String,
            unitId: String,
            segment: Int,
        ) = "$path#i:$unitId.$segment"

        /** An anchor below the last block, kept at its distance from the body's bottom. */
        private const val END = "end"

        /** The transition key of [path]'s whole section. */
        fun fileKey(path: String) = "$path#file"

        private fun wrappedText(
            value: String,
            font: Font,
            color: Color?,
            wrapWidth: Int,
        ) = WrappedText(value, wrapWidth).apply {
            isEditable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            border = null
            this.font = font
            color?.let { foreground = it }
        }

        /** How many sentence heights [measuredHeight] remembers across rebuilds. */
        private const val HEIGHT_CACHE_SIZE = 4096

        private data class HeightKey(
            val text: String,
            val font: Font,
            val width: Int,
        )

        /**
         * Sentence heights by text, font and wrap width. A run rebuilds the page on every update, and most sentences are
         * unchanged between rebuilds, so each is measured once rather than once per rebuild. EDT only.
         */
        private val heightCache =
            object : LinkedHashMap<HeightKey, Int>(HEIGHT_CACHE_SIZE, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<HeightKey, Int>) = size > HEIGHT_CACHE_SIZE
            }

        /** One text area reused to measure every sentence; recreated when the look and feel changes. */
        private var measurer: WrappedText? = null
        private var measurerLookAndFeel: javax.swing.LookAndFeel? = null

        /** The height [value] wraps to at [width] in [font], as the row's own text area would measure it. */
        internal fun measuredHeight(
            value: String,
            font: Font,
            width: Int,
        ): Int {
            val lookAndFeel = javax.swing.UIManager.getLookAndFeel()
            if (lookAndFeel !== measurerLookAndFeel) {
                measurer = null
                measurerLookAndFeel = lookAndFeel
                heightCache.clear()
            }
            val key = HeightKey(value, font, width)
            heightCache[key]?.let { return it }
            val area = measurer ?: wrappedText("", font, null, width).also { measurer = it }
            area.font = font
            area.wrapAt(width)
            area.text = value
            return area.preferredSize.height.also { heightCache[key] = it }
        }
    }
}
