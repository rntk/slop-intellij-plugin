package dev.insight.diff

import com.intellij.ide.ui.UISettings
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.context.installContextKeys
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.accessibleAs
import dev.insight.ui.focusOnPress
import dev.insight.ui.itemAnnouncement
import dev.insight.ui.itemNavigation
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Words scattered across the width by [WordChanges.side]: removed on the left, added on the right, shared in the middle.
 * Larger words occur more often. Clicking a word opens the files it was removed or added in.
 */
internal class WordChangeChart(
    internal val changes: WordChanges,
    private val chartWidth: Int,
    private val chartHeight: Int,
    /** Asks the host for the Context menu or picker of a word: right-click, the menu key, or the picker shortcut on the focused word. */
    private val onContext: ContextRequest<WordChange>? = null,
    private val open: (WordChange) -> Unit,
) : AccessibleCanvas() {
    private data class Placed(
        val change: WordChange,
        val bounds: Rectangle,
        val font: Font,
        val baseline: Int,
    )

    private var placed: List<Placed>? = null

    /** Index into the placed words of the one the keyboard is on, or -1. */
    private var current = -1
    private val overview =
        "${changes.words.size} most frequent changed words, ${changes.removedWords} removed and ${changes.addedWords} added occurrences; removed words on the left, added on the right"

    init {
        preferredSize = Dimension(chartWidth, chartHeight)
        accessibleAs("Word changes chart", overview)
        toolTipText = ""
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.button == MouseEvent.BUTTON1) at(e)?.let { open(it.change) }
                }
            },
        )
        addMouseMotionListener(
            object : MouseAdapter() {
                override fun mouseMoved(e: MouseEvent) {
                    cursor = if (at(e) != null) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
                }
            },
        )
        focusOnPress()
        itemNavigation({ placement().size }, { current }, ::moveTo) { index -> placement().getOrNull(index)?.let { open(it.change) } }
        if (onContext != null) {
            onContextClick({ point -> placement().firstOrNull { it.bounds.contains(point) }?.change }, onContext)
            installContextKeys(
                this,
                { placement().getOrNull(current)?.bounds },
                { at -> placement().getOrNull(current)?.let { onContext(it.change, at, false) } },
                { at -> placement().getOrNull(current)?.let { onContext(it.change, at, true) } },
            )
        }
    }

    internal fun placedWords(): Map<String, Rectangle> = placement().associate { it.change.word to it.bounds }

    private fun at(e: MouseEvent) = placement().firstOrNull { it.bounds.contains(e.point) }

    private fun moveTo(index: Int) {
        current = index
        val word = placement().getOrNull(index)?.change
        accessibleContext?.accessibleDescription =
            itemAnnouncement(
                overview,
                word?.let { "${it.word}, ${it.removed} removed, ${it.added} added" },
                index,
                placement().size,
            )
        placement().getOrNull(index)?.let { scrollRectToVisible(it.bounds) }
        repaint()
    }

    override fun getToolTipText(event: MouseEvent): String? =
        at(event)?.change?.let { change ->
            val files = change.paths.sorted()
            "<html><b>${escape(change.word)}</b> · −${change.removed} removed · +${change.added} added<br>" +
                files.take(10).joinToString("<br>") { escape(it) } + (if (files.size > 10) "<br>… ${files.size - 10} more" else "") +
                "</html>"
        }

    /**
     * Places the most frequent words first, each at its side's column at a free height; when the column is full, it drifts
     * sideways step by step. Words that find no room within the drift are left out.
     */
    private fun placement(): List<Placed> =
        placed ?: run {
            val base = JBFont.label()
            val margin = JBUI.scale(SIDE_MARGIN)
            val top = JBUI.scale(TOP_MARGIN)
            val usable = chartWidth - 2 * margin
            val max = changes.words.maxOfOrNull { it.total } ?: 1
            // Placed words by horizontal band, so a candidate is only checked against its neighbours.
            val band = JBUI.scale(BAND)
            val taken = hashMapOf<Int, MutableList<Rectangle>>()

            fun bands(r: Rectangle) = r.y / band..(r.y + r.height) / band
            val gap = JBUI.scale(2)
            val middle = margin + usable / 2
            changes.words
                .mapNotNull { change ->
                    val size = JBUI.scale(MIN_FONT) + (JBUI.scale(MAX_FONT - MIN_FONT) * sqrt(change.total.toDouble() / max)).toFloat()
                    val font = base.deriveFont(size)
                    val metrics = getFontMetrics(font)
                    val width = metrics.stringWidth(change.word)
                    val height = metrics.ascent + metrics.descent
                    val side = changes.side(change)
                    val center = margin + (side * usable).roundToInt()
                    // A word stays within its side's half, even when it drifts: removed left of the middle, added right of it.
                    val minLeft = if (side > 0.5) middle else 0
                    val maxLeft = maxOf(minLeft, if (side < 0.5) middle - width else chartWidth - width)
                    val x = (center - width / 2).coerceIn(minLeft, maxLeft)
                    // A stable, word-dependent start height scatters the words like the reference chart, and keeps them in place across refreshes.
                    val span = chartHeight - top - height
                    if (span <= 0) return@mapNotNull null
                    val start = top + abs(change.word.hashCode() % span)
                    val step = JBUI.scale(3)
                    val drift = maxOf(width / 2, step)
                    val shifts = (0..usable / MAX_DRIFT_PARTS + width step drift).flatMap { if (it == 0) listOf(0) else listOf(-it, it) }
                    for (shift in shifts) {
                        for (offset in 0..span step step) {
                            for (sign in intArrayOf(1, -1)) {
                                val y = top + Math.floorMod(start - top + sign * offset, span)
                                val left = (x + shift).coerceIn(minLeft, maxLeft)
                                val bounds = Rectangle(left, y, width, height)
                                val padded = Rectangle(left - gap, y - gap, width + 2 * gap, height + 2 * gap)
                                if (bands(padded).none { b -> taken[b]?.any { it.intersects(padded) } == true }) {
                                    bands(bounds).forEach { taken.getOrPut(it) { mutableListOf() } += bounds }
                                    return@mapNotNull Placed(change, bounds, font, y + metrics.ascent)
                                }
                            }
                        }
                    }
                    null
                }.also { placed = it }
        }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = UIUtil.getListBackground()
            g2.fillRect(0, 0, width, height)
            val labels = JBFont.small()
            g2.font = labels
            g2.color = REMOVED
            g2.drawString("← Removed · ${changes.removedWords} words", JBUI.scale(4), labels.size + JBUI.scale(4))
            g2.color = ADDED
            val addedLabel = "Added · ${changes.addedWords} words →"
            g2.drawString(
                addedLabel,
                chartWidth - g2.getFontMetrics(labels).stringWidth(addedLabel) - JBUI.scale(4),
                labels.size + JBUI.scale(4),
            )
            g2.color = JBColor.border()
            g2.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(4f, 4f), 0f)
            val middle = JBUI.scale(SIDE_MARGIN) + (chartWidth - 2 * JBUI.scale(SIDE_MARGIN)) / 2
            g2.drawLine(middle, JBUI.scale(TOP_MARGIN), middle, chartHeight)
            placement().forEach { word ->
                g2.font = word.font
                g2.color =
                    when {
                        word.change.removed == 0 -> ADDED
                        word.change.added == 0 -> REMOVED
                        else -> color(changes.side(word.change))
                    }
                g2.drawString(word.change.word, word.bounds.x, word.baseline)
            }
            if (hasFocus()) {
                placement().getOrNull(current)?.let { word ->
                    val pad = JBUI.scale(2)
                    g2.color = JBUI.CurrentTheme.Focus.focusColor()
                    g2.stroke = BasicStroke(JBUI.scale(2).toFloat())
                    g2.drawRoundRect(
                        word.bounds.x - pad,
                        word.bounds.y - pad,
                        word.bounds.width + 2 * pad,
                        word.bounds.height + 2 * pad,
                        JBUI.scale(6),
                        JBUI.scale(6),
                    )
                }
            }
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val SIDE_MARGIN = 60
        const val TOP_MARGIN = 24
        const val MIN_FONT = 10
        const val MAX_FONT = 36

        /** A word drifts at most this fraction of the width (plus its own width) away from its column. */
        const val MAX_DRIFT_PARTS = 8
        const val BAND = 16
        val REMOVED = JBColor(Color(0xC0392B), Color(0xE8836E))
        val ADDED = JBColor(Color(0x1E8449), Color(0x6FCF97))
        val SHARED = JBColor(Color(0x7F8C8D), Color(0x9AA0A6))

        /** For words on both sides: red when mostly removed, grey in the middle, green when mostly added. */
        fun color(side: Double): Color = if (side < 0.5) mix(REMOVED, SHARED, side * 2) else mix(SHARED, ADDED, side * 2 - 1)

        fun mix(
            from: Color,
            to: Color,
            t: Double,
        ): Color {
            val red = (from.red + (to.red - from.red) * t).roundToInt()
            val green = (from.green + (to.green - from.green) * t).roundToInt()
            val blue = (from.blue + (to.blue - from.blue) * t).roundToInt()
            return JBColor(Color(red, green, blue), Color(red, green, blue))
        }

        fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}
