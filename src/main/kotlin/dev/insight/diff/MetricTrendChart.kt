package dev.insight.diff

import com.intellij.ide.ui.UISettings
import com.intellij.ui.ColorUtil
import com.intellij.ui.Gray
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.accessibleAs
import dev.insight.ui.focusOnPress
import dev.insight.ui.itemAnnouncement
import dev.insight.ui.itemNavigation
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Polygon
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class TrendAxis(
    val min: Int,
    val max: Int,
    val step: Int,
    val ticks: List<Int>,
)

internal fun computeTrendAxis(
    minValue: Int,
    maxValue: Int,
): TrendAxis {
    val lo = minOf(minValue, maxValue).coerceAtLeast(0)
    val hi = maxOf(minValue, maxValue).coerceAtLeast(0)
    if (hi == 0 && lo == 0) return TrendAxis(0, 1, 1, listOf(0, 1))

    val zoomed = lo > 0 && (hi - lo) < hi * 0.4
    val targetSpan =
        when {
            hi == lo -> maxOf(2, hi / 5)
            zoomed -> hi - lo
            else -> hi
        }
    val stepSequence =
        sequence {
            var magnitude = 1
            while (true) {
                yield(magnitude)
                yield(2 * magnitude)
                yield(5 * magnitude)
                magnitude *= 10
            }
        }
    for (step in stepSequence) {
        val axisMin =
            if (zoomed) {
                val floored = (lo / step) * step
                if (hi == lo) maxOf(0, floored - step) else floored
            } else {
                0
            }
        val axisMax =
            if (hi == lo) {
                ((hi / step) + 1) * step
            } else {
                maxOf(axisMin + step, ((hi + step - 1) / step) * step)
            }
        if (targetSpan <= 8 * step && (axisMax - axisMin) / step <= 8) {
            val ticks = (axisMin..axisMax step step).toList()
            return TrendAxis(axisMin, axisMax, step, ticks)
        }
    }
    return TrendAxis(0, hi, maxOf(1, hi), listOf(0, hi))
}

/**
 * Plots how [metric] changes across commits in [trend]. A dashed line marks the starting value, and each commit point
 * shows the cumulative metric total at that commit. Hovering snaps to the nearest commit; clicking or pressing Enter on a
 * non-baseline commit calls [onSelectCommit].
 */
internal class MetricTrendChart(
    internal val trend: MetricTrend,
    internal val metric: Metric,
    chartWidth: Int,
    chartHeight: Int,
    private val onSelectCommit: ((MetricTrendPoint) -> Unit)? = null,
) : AccessibleCanvas() {
    private val points = trend.points
    private val axis: TrendAxis
    private val plot =
        Rectangle(
            JBUI.scale(60),
            JBUI.scale(38),
            maxOf(JBUI.scale(100), chartWidth - JBUI.scale(60) - JBUI.scale(24)),
            maxOf(JBUI.scale(80), chartHeight - JBUI.scale(38) - JBUI.scale(48)),
        )
    private val inset = JBUI.scale(12)
    private val placed: List<Point>
    private val overview: String
    private var hovered = -1
    private var current = -1

    init {
        val values = points.map { it.value(metric) }
        axis =
            if (values.isEmpty()) {
                TrendAxis(0, 1, 1, listOf(0, 1))
            } else {
                computeTrendAxis(values.min(), values.max())
            }
        placed = placePoints()
        val commitCount = points.count { !it.isBaseline }
        overview = "${metric.label} across $commitCount commits"
        accessibleAs("${metric.label} commit trend", overview)
        preferredSize = Dimension(chartWidth, chartHeight)
        toolTipText = ""

        addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.button == MouseEvent.BUTTON1) {
                        nearestIndex(e.point)?.let(::activate)
                    }
                }

                override fun mouseExited(e: MouseEvent) {
                    if (hovered != -1) {
                        hovered = -1
                        repaint()
                    }
                    cursor = Cursor.getDefaultCursor()
                }
            },
        )
        addMouseMotionListener(
            object : MouseAdapter() {
                override fun mouseMoved(e: MouseEvent) {
                    val idx = nearestIndex(e.point) ?: -1
                    if (idx != hovered) {
                        hovered = idx
                        repaint()
                    }
                    val clickable = idx >= 0 && !points[idx].isBaseline && onSelectCommit != null
                    cursor = if (clickable) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
                }
            },
        )
        if (points.isNotEmpty()) {
            focusOnPress()
            itemNavigation({ points.size }, { current }, ::moveTo, ::activate)
        }
    }

    internal fun pointAt(index: Int): Point? = placed.getOrNull(index)

    internal fun placedCount(): Int = placed.size

    private fun placePoints(): List<Point> {
        if (points.isEmpty()) return emptyList()
        val usableWidth = maxOf(0, plot.width - 2 * inset)
        return points.mapIndexed { index, point ->
            val px =
                if (points.size == 1) {
                    plot.x + plot.width / 2
                } else {
                    plot.x + inset + (usableWidth.toDouble() * index / (points.size - 1)).roundToInt()
                }
            Point(px, yForValue(point.value(metric)))
        }
    }

    private fun yForValue(value: Int): Int {
        val span = maxOf(1, axis.max - axis.min)
        val clamped = value.coerceIn(axis.min, axis.max)
        return plot.maxY.toInt() - ((clamped - axis.min).toDouble() / span * plot.height).roundToInt()
    }

    private fun nearestIndex(point: Point): Int? {
        if (placed.isEmpty()) return null
        if (point.x < plot.x - inset || point.x > plot.maxX + inset) return null
        if (point.y < plot.y - inset || point.y > plot.maxY + inset) return null
        return placed.indices.minByOrNull { abs(placed[it].x - point.x) }
    }

    private fun moveTo(index: Int) {
        current = index
        val point = points.getOrNull(index)
        accessibleContext.accessibleDescription =
            itemAnnouncement(
                overview,
                point?.let {
                    val role = if (it.isBaseline) "baseline" else signed(trend.stepDelta(index, metric))
                    "${it.shortHash}, ${metric.label} ${it.value(metric)} ($role)"
                },
                index,
                points.size,
            )
        repaint()
    }

    private fun activate(index: Int) {
        val point = points.getOrNull(index) ?: return
        if (!point.isBaseline) onSelectCommit?.invoke(point)
    }

    override fun getToolTipText(event: MouseEvent): String? {
        val idx = nearestIndex(event.point) ?: return null
        val point = points[idx]
        val value = point.value(metric)
        val badge = if (point.isBaseline) " · <i>baseline</i>" else ""
        val meta =
            buildString {
                if (point.author.isNotBlank()) append(escape(point.author))
                if (point.timestampSeconds > 0) {
                    if (isNotEmpty()) append(" · ")
                    append(DATE_FORMATTER.format(Instant.ofEpochSecond(point.timestampSeconds).atZone(ZoneId.systemDefault())))
                }
            }
        val deltaLine =
            if (!point.isBaseline && idx > 0) {
                val step = signed(trend.stepDelta(idx, metric))
                val total = signed(trend.totalDelta(idx, metric))
                "<br>Δ from prev: <b>$step</b> · Δ from start: <b>$total</b>"
            } else {
                ""
            }
        val filesLine =
            if (point.changedFiles.isNotEmpty()) {
                val count = point.changedFiles.size
                "<br>$count changed ${if (count == 1) "file" else "files"}"
            } else {
                ""
            }
        val actionHint =
            if (!point.isBaseline && onSelectCommit != null) {
                "<br>Click to inspect commit diff"
            } else {
                ""
            }
        return "<html><b>${escape(point.shortHash)}</b>$badge" +
            (if (point.subject.isNotBlank()) "<br>${escape(point.subject)}" else "") +
            (if (meta.isNotEmpty()) "<br>$meta" else "") +
            "<br>${escape(metric.label)}: <b>$value</b>" +
            deltaLine +
            filesLine +
            actionHint +
            "</html>"
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = UIUtil.getListBackground()
            g2.fillRect(0, 0, width, height)

            val small = JBFont.small()
            g2.font = small
            val fm = g2.fontMetrics

            paintHeader(g2, fm)

            g2.color = JBColor.border()
            g2.stroke = BasicStroke(1f)
            g2.drawRect(plot.x, plot.y, plot.width, plot.height)

            for (tick in axis.ticks) {
                val py = yForValue(tick)
                g2.color = ColorUtil.withAlpha(Gray._128, 40 / 255.0)
                g2.drawLine(plot.x, py, plot.maxX.toInt(), py)
                g2.color = UIUtil.getContextHelpForeground()
                val label = tick.toString()
                g2.drawString(label, plot.x - JBUI.scale(6) - fm.stringWidth(label), py + fm.ascent / 2)
            }

            if (points.isEmpty()) return

            // Dashed horizontal baseline reference at starting value
            val baselineY = yForValue(points.first().value(metric))
            g2.color = JBColor.border()
            g2.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(4f, 4f), 0f)
            g2.drawLine(plot.x, baselineY, plot.maxX.toInt(), baselineY)

            // X-axis short-hash labels (sampled to avoid overlap)
            paintXAxisLabels(g2, fm)

            // Vertical hover guide line
            if (hovered in placed.indices) {
                g2.color = ColorUtil.withAlpha(Gray._128, 90 / 255.0)
                g2.stroke = BasicStroke(1f)
                g2.drawLine(placed[hovered].x, plot.y, placed[hovered].x, plot.maxY.toInt())
            }

            // Translucent fill under the trend line
            if (placed.size >= 2) {
                val poly = Polygon()
                val bottomY = plot.maxY.toInt()
                poly.addPoint(placed.first().x, bottomY)
                placed.forEach { poly.addPoint(it.x, it.y) }
                poly.addPoint(placed.last().x, bottomY)
                g2.color = ColorUtil.withAlpha(LINE_COLOR, 36 / 255.0)
                g2.fillPolygon(poly)

                g2.color = LINE_COLOR
                g2.stroke = BasicStroke(JBUI.scale(2).toFloat(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                val xs = placed.map { it.x }.toIntArray()
                val ys = placed.map { it.y }.toIntArray()
                g2.drawPolyline(xs, ys, placed.size)
            }

            // Point markers
            val baseRadius = JBUI.scale(4)
            val activeRadius = JBUI.scale(6)
            g2.stroke = BasicStroke(1.5f)
            placed.forEachIndexed { index, pt ->
                val point = points[index]
                val r = if (index == hovered || (hasFocus() && index == current)) activeRadius else baseRadius
                val delta = trend.stepDelta(index, metric)
                val color =
                    when {
                        point.isBaseline -> SHARED
                        delta > 0 -> ADDED
                        delta < 0 -> REMOVED
                        else -> SHARED
                    }
                if (point.isBaseline) {
                    g2.color = UIUtil.getListBackground()
                    g2.fillOval(pt.x - r, pt.y - r, 2 * r, 2 * r)
                    g2.color = color
                    g2.drawOval(pt.x - r, pt.y - r, 2 * r, 2 * r)
                } else {
                    g2.color = color
                    g2.fillOval(pt.x - r, pt.y - r, 2 * r, 2 * r)
                    g2.color = UIUtil.getListBackground()
                    g2.drawOval(pt.x - r, pt.y - r, 2 * r, 2 * r)
                }
                if (hasFocus() && index == current) {
                    g2.color = JBUI.CurrentTheme.Focus.focusColor()
                    g2.stroke = BasicStroke(JBUI.scale(2).toFloat())
                    val ring = r + JBUI.scale(3)
                    g2.drawOval(pt.x - ring, pt.y - ring, 2 * ring, 2 * ring)
                    g2.stroke = BasicStroke(1.5f)
                }
            }
        } finally {
            g2.dispose()
        }
    }

    private fun paintHeader(
        g2: Graphics2D,
        fm: java.awt.FontMetrics,
    ) {
        val baseline = JBUI.scale(8) + fm.ascent
        var x = plot.x
        val commitCount = points.count { !it.isBaseline }
        val title = "${metric.label} across $commitCount ${if (commitCount == 1) "commit" else "commits"}"
        g2.color = UIUtil.getLabelForeground()
        g2.drawString(title, x, baseline)
        x += fm.stringWidth(title) + JBUI.scale(14)

        if (points.isNotEmpty()) {
            val startVal = points.first().value(metric)
            val endVal = points.last().value(metric)
            val overall = trend.overallDelta(metric)
            val summary = "$startVal → $endVal (${signed(overall)})"
            g2.color =
                when {
                    overall > 0 -> ADDED
                    overall < 0 -> REMOVED
                    else -> UIUtil.getContextHelpForeground()
                }
            g2.drawString(summary, x, baseline)
        }

        val rightText =
            buildString {
                val files = trend.trackedFilesCount
                append("across $files touched ${if (files == 1) "file" else "files"}")
                if (trend.truncated) append(" · latest $commitCount")
            }
        val rightX = plot.maxX.toInt() - fm.stringWidth(rightText)
        if (rightX > x + JBUI.scale(16)) {
            g2.color = UIUtil.getContextHelpForeground()
            g2.drawString(rightText, rightX, baseline)
        }
    }

    private fun paintXAxisLabels(
        g2: Graphics2D,
        fm: java.awt.FontMetrics,
    ) {
        val y = plot.maxY.toInt() + fm.height + JBUI.scale(2)
        g2.color = UIUtil.getContextHelpForeground()
        var lastRight = Int.MIN_VALUE
        val minGap = JBUI.scale(10)
        placed.forEachIndexed { index, pt ->
            val label = points[index].shortHash
            val labelWidth = fm.stringWidth(label)
            val left = pt.x - labelWidth / 2
            val isLast = index == placed.lastIndex
            if (left >= lastRight + minGap || isLast) {
                val drawX = left.coerceIn(plot.x, maxOf(plot.x, plot.maxX.toInt() - labelWidth))
                if (drawX >= lastRight + minGap || (index == 0)) {
                    g2.drawString(label, drawX, y)
                    lastRight = drawX + labelWidth
                }
            }
        }
    }

    private companion object {
        val LINE_COLOR = JBColor(Color(0x2F80ED), Color(0x58A6FF))
        val REMOVED = JBColor(Color(0xC0392B), Color(0xE8836E))
        val ADDED = JBColor(Color(0x1E8449), Color(0x6FCF97))
        val SHARED = JBColor(Color(0x7F8C8D), Color(0x9AA0A6))
        val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

        fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}
