package dev.insight.review.wall

import com.intellij.ide.ui.UISettings
import com.intellij.openapi.diff.DiffColors
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.WallBlock
import dev.insight.review.WallLine
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Paints a [WallBlockView]: its header, its rows at the wall's zoom or as their shapes when too small to read, the summary as plain
 * rows, and the scroll thumbs.
 */
internal class WallBlockPainter(
    private val host: WallBlockHost,
    private val view: WallBlockView,
    private val summary: WallBlockSummary,
) {
    private val block: WallBlock get() = view.block
    private val metrics: WallMetrics get() = view.metrics
    private val zoom: Double get() = host.zoom
    private val width: Int get() = view.width
    private val height: Int get() = view.height

    /** The height (at 100%) the summary takes above the rows. */
    private val lead: Int get() = view.summaryHeight

    /** How far (at 100%) a compact body is scrolled. */
    private val offset: Int get() = view.bodyScroll.y

    /** The characters of the line-number gutter source rows paint before their text; none for diff rows. */
    private val gutter = wallGutterChars(view.block)

    /** Paints the whole card: its frame and header, the rows in view under them, and the focus outline. */
    fun paint(g: Graphics) {
        val g2 = g.create() as Graphics2D
        val z = zoom
        val arc = (JBUI.scale(8) * z).roundToInt().coerceAtLeast(2)
        try {
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            // Zoomed text keeps its advance in proportion, so rows stay as wide as the block was sized for.
            if (z != 1.0) g2.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
            val scheme = WallPaint.scheme()
            val background = scheme.defaultBackground
            val muted = UIUtil.getContextHelpForeground()
            g2.color = background
            g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.color = ColorUtil.withAlpha(JBColor.border(), 0.6)
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.clipRect(1, 1, width - 2, height - 2)
            val text = WallPaint.textFont().let { it.deriveFont(it.size2D * z.toFloat()) }
            // Below a legible size rows are drawn as their shapes, which reads better in an overview and paints faster.
            val sketch = text.size2D < WallPaint.SKETCH_FONT_SIZE
            // The header stays put while a compact body scrolls beneath it, and sticks to the page's top in the skim column.
            val stick = view.stickyTop
            paintHeader(g2, scheme, muted, sketch, stick)
            val bodyTop = stick + view.headerHeightPx
            if (stick > 0) {
                g2.color = ColorUtil.withAlpha(JBColor.border(), 0.6)
                g2.drawLine(1, bodyTop - 1, width - 2, bodyTop - 1)
            }
            g2.clipRect(0, bodyTop, width, height - bodyTop)
            g2.font = text
            val ascent = g2.fontMetrics.ascent
            val pad = metrics.padding * z
            val lineHeight = metrics.lineHeight * z
            val inline = summary.inlineRows
            val pinned = view.pinsSummary
            if (inline.isNotEmpty() && !summary.isAttached) {
                val band = g2.create() as Graphics2D
                try {
                    val bandTop = view.summaryTop(pinned)
                    band.clipRect(1, bandTop, width - 2, (lead * z).roundToInt())
                    WallPaint.applyOpacity(band, host.summaryMotion.alpha(block.path))
                    paintInlineSummary(band, inline, scheme, background, sketch, ascent, bandTop)
                } finally {
                    band.dispose()
                }
            }
            // A pinned summary stays in view: the rows scroll beneath it rather than over it.
            val rowsTop = view.rowsTop(pinned)
            if (pinned && rowsTop > bodyTop) {
                if (offset > 0 || stick > 0) {
                    g2.color = ColorUtil.withAlpha(JBColor.border(), 0.6)
                    g2.drawLine(1, rowsTop - 1, width - 2, rowsTop - 1)
                }
                g2.clipRect(0, rowsTop, width, height - rowsTop)
            }
            val top = (metrics.headerHeight + metrics.padding + lead - offset) * z

            fun rowTop(index: Int) = (top + index * lineHeight).roundToInt()
            val clip = g2.clipBounds ?: Rectangle(0, 0, width, height)
            val from = floor((clip.y - top) / lineHeight).toInt().coerceAtLeast(0)
            val to = (ceil((clip.y + clip.height - top) / lineHeight).toInt() + 1).coerceAtMost(block.lines.size)
            val bodyTransform = g2.transform
            val horizontal = host.horizontalScrolls[block.path] ?: 0
            val rightEdge = width + ceil(horizontal * z).toInt()
            g2.translate(-horizontal * z, 0.0)
            val spans = host.rowSpans(block)
            val added = WallPaint.tint(scheme, DiffColors.DIFF_INSERTED, WallPaint.ADDED, background)
            val removed = WallPaint.tint(scheme, DiffColors.DIFF_DELETED, WallPaint.REMOVED, background)
            val highlighted = host.highlightedRows(block.path)
            val focusColor = JBUI.CurrentTheme.Focus.focusColor()
            for (index in from until to) {
                val line = block.lines[index]
                val y = rowTop(index)
                val next = rowTop(index + 1)
                val rowX = (horizontal * z).roundToInt() + 1
                when (line.kind) {
                    WallLine.Kind.ADDED -> added
                    WallLine.Kind.REMOVED -> removed
                    else -> null
                }?.let {
                    g2.color = it
                    g2.fillRect(rowX, y, width - 2, next - y)
                }
                if (index in highlighted) {
                    g2.color = ColorUtil.withAlpha(focusColor, 0.14)
                    g2.fillRect(rowX, y, width - 2, next - y)
                    g2.color = focusColor
                    val barW = (JBUI.scale(3) * z).roundToInt().coerceAtLeast(2)
                    g2.fillRect(rowX, y, barW, next - y)
                }
                val baseline = (top + index * lineHeight + ascent).toFloat()
                if (line.kind == WallLine.Kind.SOURCE) {
                    // A source row has no marker: its number, right-aligned in the gutter, comes before its text.
                    val indent = pad + (gutter - 1) * metrics.charWidth * z
                    if (!sketch) {
                        g2.color = ColorUtil.withAlpha(muted, 0.8)
                        g2.drawString(
                            line.new
                                ?.toString()
                                .orEmpty()
                                .padStart(gutter - 1),
                            pad.toFloat(),
                            baseline,
                        )
                    }
                    g2.color = scheme.defaultForeground
                    if (sketch) {
                        sketch(g2, " " + line.text, indent, y, next - y, rightEdge)
                    } else {
                        drawRow(g2, line.text, (indent + metrics.charWidth * z).toFloat(), baseline, spans?.getOrNull(index))
                    }
                    continue
                }
                g2.color =
                    when (line.kind) {
                        WallLine.Kind.HUNK, WallLine.Kind.NOTE -> muted
                        else -> scheme.defaultForeground
                    }
                if (sketch) {
                    sketch(g2, line.text, pad, y, next - y, rightEdge)
                } else {
                    drawRow(g2, line.text, pad.toFloat(), baseline, spans?.getOrNull(index))
                }
            }
            val canExpand = view.canLoadMoreLines()
            val footer =
                when {
                    block.lines.isEmpty() -> host.labels.emptyBlock
                    canExpand -> host.labels.hiddenSkimLines(block.hiddenLines)
                    block.hiddenLines > 0 -> host.labels.hiddenLines(block.hiddenLines)
                    else -> null
                }
            if (footer != null && !sketch) {
                g2.color = if (canExpand) JBUI.CurrentTheme.Link.Foreground.ENABLED else muted
                g2.drawString(footer, pad.toFloat(), (top + block.lines.size * lineHeight + ascent).toFloat())
            }
            g2.transform = bodyTransform
            view.capHeight?.let { paintScrollIndicator(g2, it, rowsTop, muted) }
            paintHorizontalScrollIndicator(g2, horizontal, muted)
        } finally {
            g2.dispose()
        }
        if (view.active && host.surface.isFocusOwner) paintFocus(g, arc)
    }

    /** The summary [rows], painted as text where the rich summary is not available, on a quiet band from [topPx] above the block's rows. */
    private fun paintInlineSummary(
        g2: Graphics2D,
        rows: List<String>,
        scheme: EditorColorsScheme,
        background: Color,
        sketch: Boolean,
        ascent: Int,
        topPx: Int,
    ) {
        val z = zoom
        val pad = metrics.padding * z
        val lineHeight = metrics.lineHeight * z
        val top = topPx.toDouble()
        g2.color = ColorUtil.mix(background, JBUI.CurrentTheme.Link.Foreground.ENABLED, 0.07)
        g2.fillRect(1, top.roundToInt(), width - 2, (rows.size * lineHeight + pad / 2).roundToInt())
        g2.color = scheme.defaultForeground
        val first = top + pad / 2
        val clip = g2.clipBounds ?: Rectangle(0, 0, width, height)
        val from = floor((clip.y - first) / lineHeight).toInt().coerceAtLeast(0)
        val to = (ceil((clip.y + clip.height - first) / lineHeight).toInt() + 1).coerceAtMost(rows.size)
        for (index in from until to) {
            val y = (first + index * lineHeight).roundToInt()
            if (sketch) {
                sketch(g2, " " + rows[index], pad, y, (first + (index + 1) * lineHeight).roundToInt() - y)
            } else {
                g2.drawString(rows[index], pad.toFloat(), (first + index * lineHeight + ascent).toFloat())
            }
        }
    }

    /** Fonts in the bold and italic styles of the last row font, which every row of a paint shares. */
    private var styled: Pair<Font, MutableMap<Int, Font>>? = null

    /**
     * [text] in the current font and colour, with its syntax [spans] in their own colours and styles. Each piece advances by
     * its width in the plain font, so columns stay where the plain row has them.
     */
    private fun drawRow(
        g2: Graphics2D,
        text: String,
        x: Float,
        baseline: Float,
        spans: List<WallSpan>?,
    ) {
        if (spans == null) {
            g2.drawString(text, x, baseline)
            return
        }
        val base = g2.font
        val color = g2.color
        val fonts = styled?.takeIf { it.first == base }?.second ?: mutableMapOf<Int, Font>().also { styled = base to it }
        val context = g2.fontRenderContext
        var at = x
        for ((piece, style) in wallSegments(text, spans)) {
            g2.font = style?.fontStyle?.takeIf { it != Font.PLAIN }?.let { fonts.getOrPut(it) { base.deriveFont(it) } } ?: base
            g2.color = style?.color ?: color
            g2.drawString(piece, at, baseline)
            at += base.getStringBounds(piece, context).width.toFloat()
        }
        g2.font = base
        g2.color = color
    }

    /** A thin, quiet thumb at the right edge showing which part of a compact body is in view. */
    private fun paintScrollIndicator(
        g2: Graphics2D,
        cap: Int,
        bodyTop: Int,
        muted: Color,
    ) {
        val inset = (metrics.padding * zoom).roundToInt().coerceAtLeast(1)
        val track = height - bodyTop - 2 * inset
        val body = view.contentHeight - metrics.headerHeight
        if (track <= 0 || body <= 0) return
        val thumb =
            (track.toDouble() * (cap - metrics.headerHeight) / body).roundToInt().coerceIn(
                JBUI.scale(8).coerceAtMost(track),
                track,
            )
        val y = bodyTop + inset + ((track - thumb).toDouble() * offset / (view.contentHeight - cap)).roundToInt()
        val thickness = JBUI.scale(3)
        g2.color = ColorUtil.withAlpha(muted, 0.35)
        g2.fillRoundRect(width - thickness - JBUI.scale(2), y, thickness, thumb, thickness, thickness)
    }

    private fun paintHorizontalScrollIndicator(
        g2: Graphics2D,
        offset: Int,
        muted: Color,
    ) {
        val max = view.maxHorizontalScroll
        if (max == 0) return
        val inset = (metrics.padding * zoom).roundToInt().coerceAtLeast(1)
        val track = width - 2 * inset
        if (track <= 0) return
        val thumb = (track.toDouble() * view.blockWidth / (view.blockWidth + max)).roundToInt().coerceIn(1, track)
        val x = inset + ((track - thumb).toDouble() * offset / max).roundToInt()
        val thickness = JBUI.scale(3)
        g2.color = ColorUtil.withAlpha(muted, 0.35)
        g2.fillRoundRect(x, height - thickness - JBUI.scale(2), thumb, thickness, thickness, thickness)
    }

    /** A thin focus-coloured outline in place of the border. */
    private fun paintFocus(
        g: Graphics,
        arc: Int,
    ) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val stroke = JBUIScale.scale(1.5f)
            g2.color = JBUI.CurrentTheme.Focus.focusColor()
            g2.stroke = BasicStroke(stroke)
            g2.draw(RoundRectangle2D.Float(stroke / 2, stroke / 2, width - stroke, height - stroke, arc.toFloat(), arc.toFloat()))
        } finally {
            g2.dispose()
        }
    }

    /** [text]'s shape as a soft bar from its indent to its end, for zooms too small to read. */
    private fun sketch(
        g2: Graphics2D,
        text: String,
        pad: Double,
        y: Int,
        height: Int,
        rightEdge: Int = width,
    ) {
        val indent = text.drop(1).takeWhile { it == ' ' }.length + 1
        val length = text.trimEnd().length - indent
        if (length <= 0) return
        val char = metrics.charWidth * zoom
        val x = (pad + indent * char).roundToInt()
        val maxWidth = rightEdge - x
        if (maxWidth <= 0) return
        val color = g2.color
        g2.color = ColorUtil.withAlpha(color, 0.35)
        g2.fillRect(
            x,
            y + height / 4,
            (length * char).roundToInt().coerceAtMost(maxWidth).coerceAtLeast(1),
            (height / 2).coerceAtLeast(1),
        )
        g2.color = color
    }

    /** The path with its folder muted, then the block's stats and the Compact and Summary switches, in a smaller editor font. */
    private fun paintHeader(
        g2: Graphics2D,
        scheme: EditorColorsScheme,
        muted: Color,
        sketch: Boolean,
        top: Int,
    ) {
        val z = zoom
        val headerHeight = metrics.headerHeight * z
        val title = block.title
        val layout = if (sketch) null else view.headerLayout(top, g2.fontRenderContext)
        if (layout == null) {
            g2.color = scheme.defaultForeground
            sketch(
                g2,
                " " + title,
                metrics.padding * z - metrics.charWidth * z,
                top + (headerHeight / 4).roundToInt(),
                (
                    headerHeight /
                        2
                ).roundToInt(),
            )
            return
        }
        val split = title.lastIndexOf('/') + 1
        val titleFont = WallPaint.headerFont().let { it.deriveFont(it.size2D * z.toFloat()) }
        g2.font = titleFont
        val fm = g2.fontMetrics
        val baseline = (top + (headerHeight - fm.height) / 2 + fm.ascent + JBUI.scale(1) * z).toFloat()
        g2.color = muted
        g2.drawString(title.substring(0, split), layout.folderX, baseline)
        // A folded or viewed file reads as set aside.
        g2.color = if (view.isFolded || view.isViewed) muted else scheme.defaultForeground
        g2.drawString(title.substring(split), layout.nameX, baseline)
        layout.statsX?.let {
            g2.color = ColorUtil.withAlpha(muted, 0.8)
            g2.drawString(block.stats, it, baseline)
        }
        g2.font = WallPaint.cardHeaderControlFont().let { it.deriveFont(it.size2D * z.toFloat()) }
        val link = JBUI.CurrentTheme.Link.Foreground.ENABLED
        val quiet = ColorUtil.withAlpha(muted, 0.7)
        for (control in layout.controls) {
            val on =
                when (control.kind) {
                    WallHeaderControl.Kind.COMPACT -> view.isCompact || view.isFolded
                    WallHeaderControl.Kind.SUMMARY -> view.showsSummary
                    WallHeaderControl.Kind.VIEWED -> view.isViewed
                    WallHeaderControl.Kind.MENU -> false
                }
            g2.color = if (on) link else quiet
            g2.drawString(control.text, control.textX, baseline)
        }
        // The skim column says where the file sits in it, so a long read keeps its bearings.
        if (view.skim) {
            g2.font = titleFont.deriveFont(titleFont.size2D * WallPaint.CARD_HEADER_QUIET_SCALE)
            val small = g2.fontMetrics
            val place = "${host.views.indexOf(view) + 1} / ${host.views.size}"
            val placeX = layout.right - small.stringWidth(place) - small.charWidth(' ') * 2
            if (placeX >= layout.end) {
                g2.color = quiet
                g2.drawString(place, placeX, baseline)
            }
        }
    }
}
