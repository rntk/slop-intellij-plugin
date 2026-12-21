package dev.insight.review.ui

import com.intellij.ide.ui.UISettings
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.project.Project
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.diff.ReviewFile
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCodeNavigation
import dev.insight.review.ReviewSource
import dev.insight.review.wall.WallSpan
import dev.insight.review.wall.wallSegments
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import kotlin.math.roundToInt

/**
 * Complete, read-only snapshot text with line numbers. Only visible lines are painted, even for a very large file. A block of a
 * file numbers its lines from [firstLine]; [digits] keeps the number gutter as wide as the whole file's.
 */
internal class SourceTextView(
    private val text: String?,
    private val viewWidth: Int,
    private val zoom: Double,
    private val firstLine: Int = 1,
    private val digits: Int = 0,
    private val hoverLine: ((Int?) -> Unit)? = null,
) : JComponent() {
    private var initialized = false
    private val scheme get() = EditorColorsManager.getInstance().globalScheme
    private lateinit var lineFont: Font
    private lateinit var metrics: FontMetrics
    private var lineHeight = 0
    private var pad = 0
    private val lineStarts: IntArray
    private var numberWidth = 0
    private var styledFonts: Pair<Font, MutableMap<Int, Font>>? = null
    val lineCount: Int get() = lineStarts.size

    /** Syntax-highlighted spans per 0-based row (4-space tab-expanded columns), or null for plain text. */
    var syntaxSpans: List<List<WallSpan>>? = null
        set(value) {
            if (field !== value) {
                field = value
                repaint()
                onChange?.invoke()
            }
        }
    var highlightedLines: Set<Int> = emptySet()
        set(value) {
            if (field != value) {
                field = value
                repaint()
                onChange?.invoke()
            }
        }

    /** Line ranges filled behind the text, such as the declarations of a hovered topic. */
    var bands: List<LineBand> = emptyList()
        set(value) {
            if (field != value) {
                field = value
                repaint()
                onChange?.invoke()
            }
        }

    /** Line ranges marked by a bar in the left padding, such as each classified declaration's extent. */
    var marks: List<LineBand> = emptyList()
        set(value) {
            if (field != value) {
                field = value
                repaint()
                onChange?.invoke()
            }
        }

    /** Called when what this view paints changes, for hosts that paint it themselves instead of adding it as a child. */
    internal var onChange: (() -> Unit)? = null

    /** Paints each line as a bar of its indentation and length instead of text, for overviews too small to read. */
    internal var simplified = false

    /** Paints this view into [g] (in this view's pixels), for hosts that draw it under their own transform. */
    internal fun paintTo(g: Graphics) = paintComponent(g)

    /** The code location at a point in this view's pixels, once navigation is enabled; for hosts that paint this view. */
    internal var locator: ((Point) -> ReviewCodeLocation?)? = null
        private set

    /** Reports the line under the pointer (null when it leaves), for hosts that paint this view and track the pointer. */
    internal fun hover(line: Int?) {
        hoverLine?.invoke(line)
    }

    /** The character at [x] (this view's pixels) on [row], or null left of the text. */
    internal fun columnAt(
        row: Int,
        x: Int,
    ): Int? {
        val index = row - firstLine
        if (index !in 0 until lineCount) return null
        return ReviewCodeNavigation.columnAt(line(index), x - numberWidth - 3 * pad, metrics::stringWidth)
    }

    /** The horizontal pixel at a zero-based character offset, using the same tab width as painting. */
    internal fun xAtColumn(
        line: Int,
        column: Int,
    ): Int {
        val prefix = line(line - firstLine).take(column).replace("\t", "    ")
        return numberWidth + 3 * pad + metrics.stringWidth(prefix)
    }

    /** The top of [line]'s row, in this view's pixels; rows are [rowHeight] tall. */
    fun lineTop(line: Int): Int = pad + (line - firstLine) * lineHeight

    val rowHeight: Int get() = lineHeight

    /** Width in this view's pixels of the number gutter plus [columns] characters, the room a line that long needs. */
    internal fun widthForColumns(columns: Int): Int = numberWidth + 4 * pad + columns * metrics.charWidth('0')

    /** Each line's width in characters, tabs expanded, computed once. */
    private val lineColumns: IntArray by lazy {
        val source = text.orEmpty()
        IntArray(lineStarts.size) { index ->
            val end = if (index + 1 < lineStarts.size) lineStarts[index + 1] - 1 else source.length
            var length = 0
            for (at in lineStarts[index] until end) length += if (source[at] == '\t') 4 else 1
            length
        }
    }

    /** The width in characters that [percentile] (0..1) of the lines fit within, so a few outliers don't set it. */
    internal fun columnsAtPercentile(percentile: Double): Int = percentileColumns(lineColumns, percentile)

    init {
        val source = text.orEmpty()
        val count = if (source.isEmpty()) 0 else source.count { it == '\n' } + if (source.endsWith('\n')) 0 else 1
        lineStarts = IntArray(count)
        var line = 1
        for (index in source.indices) if (source[index] == '\n' && line < count) lineStarts[line++] = index + 1
        refreshMetrics()
        if (hoverLine != null) {
            val listener =
                object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) = update(e)

                    override fun mouseMoved(e: MouseEvent) = update(e)

                    override fun mouseExited(e: MouseEvent) {
                        hoverLine.invoke(null)
                    }

                    private fun update(e: MouseEvent) {
                        hoverLine.invoke(lineAt(e.y))
                    }
                }
            addMouseListener(listener)
            addMouseMotionListener(listener)
        }
        initialized = true
    }

    override fun updateUI() {
        super.updateUI()
        if (initialized) refreshMetrics()
    }

    private fun refreshMetrics() {
        val currentScheme = scheme
        lineFont = currentScheme.getFont(EditorFontType.PLAIN).deriveFont((currentScheme.editorFontSize2D * zoom).toFloat())
        metrics = getFontMetrics(lineFont)
        lineHeight = metrics.height
        pad = (JBUI.scale(4) * zoom).roundToInt()
        val source = text.orEmpty()
        val count = lineStarts.size
        numberWidth = metrics.stringWidth("0".repeat(maxOf(3, digits, (firstLine + count - 1).toString().length)))
        font = lineFont
        val contentWidth = measuredLines(source, count).maxOfOrNull { metrics.stringWidth(line(it).replace("\t", "    ")) } ?: 0
        preferredSize = Dimension(maxOf(viewWidth, contentWidth + numberWidth + 4 * pad), maxOf(count, 1) * lineHeight + 2 * pad)
        revalidate()
        repaint()
    }

    /**
     * The lines whose width can be the widest: every line of a short file, else the [MEASURED_LINES] longest once tabs are
     * expanded. Editor fonts are monospaced, so measuring each line of a huge file would only repeat the character count.
     */
    private fun measuredLines(
        source: String,
        count: Int,
    ): List<Int> {
        if (count <= MEASURED_LINES) return (0 until count).toList()
        val lengths = IntArray(count)
        for (index in 0 until count) {
            val end = if (index + 1 < count) lineStarts[index + 1] - 1 else source.length
            var length = 0
            for (at in lineStarts[index] until end) length += if (source[at] == '\t') 4 else 1
            lengths[index] = length
        }
        return (0 until count).sortedByDescending { lengths[it] }.take(MEASURED_LINES)
    }

    /** Snapshot line at this pixel, excluding the padding and empty rows. */
    internal fun lineAt(y: Int): Int? = if (y < pad || y >= pad + lineCount * lineHeight) null else firstLine + (y - pad) / lineHeight

    fun enableNavigation(
        project: Project?,
        source: ReviewSource,
    ) {
        enableNavigation(project, source.path, source.text, source.absolutePath)
    }

    fun enableNavigation(
        project: Project?,
        path: String,
        fullText: String?,
        absolutePath: String?,
        side: SourceSide = SourceSide.CURRENT,
        reviewFile: ReviewFile? = null,
    ) {
        val locate = { point: Point ->
            val row = lineAt(point.y)
            val column =
                row?.let {
                    ReviewCodeNavigation.columnAt(line(it - firstLine), point.x - numberWidth - 3 * pad, metrics::stringWidth)
                }
            if (row == null || column == null || fullText == null) {
                null
            } else {
                ReviewCodeLocation(path, fullText, row, column, absolutePath, side, reviewFile)
            }
        }
        locator = locate
        ReviewCodeNavigation.install(this, project, locate)
    }

    /** The snapshot line without its final separator; leading characters, including '+' and '-', stay intact. */
    internal fun line(index: Int): String {
        val source = text.orEmpty()
        val end = if (index + 1 < lineCount) lineStarts[index + 1] - 1 else source.length - if (source.endsWith('\n')) 1 else 0
        return source.substring(lineStarts[index], end)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            g2.font = lineFont
            g2.color = scheme.defaultBackground
            g2.fillRect(0, 0, width, height)
            val clip = g2.clipBounds ?: java.awt.Rectangle(0, 0, width, height)
            val from = ((clip.y - pad) / lineHeight).coerceAtLeast(0)
            val to = ((clip.y + clip.height - pad) / lineHeight + 1).coerceAtMost(lineCount)
            if (lineCount == 0) {
                g2.color = UIUtil.getContextHelpForeground()
                g2.drawString(if (text == null) "Source text unavailable" else "Empty file", pad, pad + metrics.ascent)
            }
            val visible = (firstLine + from)..(firstLine + to - 1)
            for (band in bands) {
                val lines = maxOf(band.lines.first, visible.first)..minOf(band.lines.last, visible.last)
                if (lines.isEmpty()) continue
                g2.color = band.color
                g2.fillRect(0, lineTop(lines.first), width, lines.count() * lineHeight)
            }
            val bar = (pad - 1).coerceAtLeast(1)
            for (mark in marks) {
                if (mark.lines.last < visible.first || mark.lines.first > visible.last) continue
                g2.color = mark.color
                // A pixel of space at both ends keeps neighboring declarations apart.
                g2.fillRect(0, lineTop(mark.lines.first) + 1, bar, mark.lines.count() * lineHeight - 2)
            }
            if (simplified) {
                paintBars(g2, from, to)
                return
            }
            for (index in from until to) {
                if (firstLine + index in highlightedLines) {
                    g2.color = UIUtil.getListSelectionBackground(false)
                    g2.fillRect(0, pad + index * lineHeight, width, lineHeight)
                }
                val baseline = pad + index * lineHeight + metrics.ascent
                val number = (firstLine + index).toString()
                g2.color = UIUtil.getContextHelpForeground()
                g2.drawString(number, pad + numberWidth - metrics.stringWidth(number), baseline)
                val painted = line(index).replace("\t", "    ")
                val lineSpans = syntaxSpans?.getOrNull(index)
                val textX = numberWidth + 3 * pad
                if (lineSpans.isNullOrEmpty()) {
                    g2.color = scheme.defaultForeground
                    g2.drawString(painted, textX, baseline)
                } else {
                    drawHighlightedLine(g2, painted, textX.toFloat(), baseline.toFloat(), lineSpans)
                }
            }
        } finally {
            g2.dispose()
        }
    }

    private fun paintBars(
        g2: Graphics2D,
        from: Int,
        to: Int,
    ) {
        val charWidth = metrics.charWidth('m').toDouble()
        val textX = numberWidth + 3 * pad
        val barHeight = (lineHeight / 2).coerceAtLeast(1)
        val inset = (lineHeight - barHeight) / 2
        val plain = scheme.defaultForeground
        g2.color = Color(plain.red, plain.green, plain.blue, BAR_ALPHA)
        for (index in from until to) {
            val painted = line(index).replace("\t", "    ")
            val indent = painted.indexOfFirst { !it.isWhitespace() }
            if (indent < 0) continue
            val length = painted.trimEnd().length
            val x = textX + (indent * charWidth).roundToInt()
            g2.fillRect(x, pad + index * lineHeight + inset, ((length - indent) * charWidth).roundToInt().coerceAtLeast(1), barHeight)
        }
    }

    private fun drawHighlightedLine(
        g2: Graphics2D,
        text: String,
        x: Float,
        baseline: Float,
        spans: List<WallSpan>,
    ) {
        val base = g2.font
        val plainColor = scheme.defaultForeground
        val fonts = styledFonts?.takeIf { it.first == base }?.second ?: mutableMapOf<Int, Font>().also { styledFonts = base to it }
        var at = x
        for ((piece, style) in wallSegments(text, spans)) {
            g2.font = style?.fontStyle?.takeIf { it != Font.PLAIN }?.let { fonts.getOrPut(it) { base.deriveFont(it) } } ?: base
            g2.color = style?.color ?: plainColor
            g2.drawString(piece, at, baseline)
            // The cached metrics' advance table measures Latin text without the glyph layout getStringBounds builds per call,
            // and keeps the painted columns where the column hit-testing (also metrics.stringWidth) expects them.
            at += metrics.stringWidth(piece)
        }
        g2.font = base
    }

    /** Lines [lines] of a [SourceTextView] painted in [color]. */
    data class LineBand(
        val lines: IntRange,
        val color: java.awt.Color,
    )

    companion object {
        /** Lines measured for the view's width; a longer file measures only its longest lines. */
        const val MEASURED_LINES = 256
        private const val BAR_ALPHA = 90
    }
}

/** The line width in characters that [percentile] (0..1) of the lines fit within; 0 without lines. */
internal fun percentileColumns(
    columns: IntArray,
    percentile: Double,
): Int {
    if (columns.isEmpty()) return 0
    val sorted = columns.sortedArray()
    return sorted[((sorted.size - 1) * percentile.coerceIn(0.0, 1.0)).roundToInt()]
}
