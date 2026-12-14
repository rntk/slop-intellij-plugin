package dev.insight.diff

import com.intellij.ide.ui.UISettings
import com.intellij.ui.ColorUtil
import com.intellij.ui.Gray
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.context.installContextKeys
import dev.insight.review.SnapshotBound
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.accessibleAs
import dev.insight.ui.itemAnnouncement
import dev.insight.ui.itemNavigation
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import kotlin.math.abs
import kotlin.math.roundToInt

/** What the semantic changes card shows: still counting, failed, or the counted [SemanticChanges]. */
internal sealed interface SemanticResult {
    object Counting : SemanticResult

    data class Failed(
        val message: String,
    ) : SemanticResult

    data class Ready(
        val changes: SemanticChanges,
    ) : SemanticResult
}

/** The views of the semantic changes card. */
internal enum class SemanticMode(
    val label: String,
) {
    METRICS("Metrics"),
    COMPLEXITY("Complexity"),
    TREND("Trend"),
}

/** The metrics the complexity scatter can plot per function. */
internal val COMPLEXITY_METRICS =
    listOf(Metric.CYCLOMATIC, Metric.COGNITIVE, Metric.MAX_NESTING, Metric.CODE_LINES, Metric.PARAMETERS, Metric.FAN_OUT)

/** A signed number with a real minus sign; zero has none. */
internal fun signed(value: Int): String =
    when {
        value > 0 -> "+$value"
        value < 0 -> "−${-value}"
        else -> "0"
    }

/**
 * Metric totals before and after the change, grouped by [MetricGroup]. A diverging bar shows each difference relative to
 * the largest one of its group. Metrics that are 0 on both sides are left out; clicking a row opens the diffs of its files.
 */
internal class SemanticMetricsTable(
    internal val changes: SemanticChanges,
    private val tableWidth: Int,
    /** Asks the host for the Context menu or picker of the files changing a metric: right-click, the menu key, or the picker shortcut. */
    private val onContext: ContextRequest<Metric>? = null,
    private val open: (Metric) -> Unit,
) : AccessibleCanvas() {
    /** A group header when [metric] is null. */
    internal data class Row(
        val group: MetricGroup,
        val metric: Metric?,
        val before: Int,
        val after: Int,
    ) {
        val delta get() = after - before
        val deltaText get() = signed(delta)
    }

    private val rowHeight = JBUI.scale(22)
    private val rows: List<Row> =
        MetricGroup.entries.flatMap { group ->
            val metrics =
                Metric.entries
                    .filter { it.group == group }
                    .map { Row(group, it, changes.before[it] ?: 0, changes.after[it] ?: 0) }
                    .filter { it.before != 0 || it.after != 0 }
            if (metrics.isEmpty()) emptyList() else listOf(Row(group, null, 0, 0)) + metrics
        }
    private val largest = rows.filter { it.metric != null }.groupBy { it.group }.mapValues { (_, rows) -> rows.maxOf { abs(it.delta) } }
    private var hovered = -1
    private val overview = "${rows.count { it.metric != null }} metrics before and after the change, grouped by kind"

    /** Indexes into [rows] of the metric rows, in the order the keyboard visits them, and the position of the one it is on. */
    private val metricRows = rows.indices.filter { rows[it].metric != null }
    private var current = -1

    init {
        accessibleAs("Semantic metrics table", overview)
        preferredSize = Dimension(tableWidth, rowHeight * (rows.size + 1))
        toolTipText = ""
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.button == MouseEvent.BUTTON1) metricAt(e.y)?.let { open(it.metric!!) }
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = -1
                    repaint()
                }
            },
        )
        addMouseMotionListener(
            object : MouseAdapter() {
                override fun mouseMoved(e: MouseEvent) {
                    val index = index(e.y)
                    if (index != hovered) {
                        hovered = index
                        repaint()
                    }
                    cursor = if (metricAt(e.y) != null) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
                }
            },
        )
        if (metricRows.isNotEmpty()) {
            itemNavigation({ metricRows.size }, { current }, ::moveTo) { position -> rows[metricRows[position]].metric?.let(open) }
        }
        if (onContext != null) {
            onContextClick({ point -> metricAt(point.y)?.metric }, onContext)
            installContextKeys(
                this,
                { metricRows.getOrNull(current)?.let(::rowBounds) },
                { at -> currentMetric()?.let { onContext(it, at, false) } },
                { at -> currentMetric()?.let { onContext(it, at, true) } },
            )
        }
    }

    internal fun rows(): List<Row> = rows

    internal fun rowBounds(index: Int) = Rectangle(0, rowHeight * (index + 1), tableWidth, rowHeight)

    private fun currentMetric() = metricRows.getOrNull(current)?.let { rows[it].metric }

    private fun moveTo(position: Int) {
        current = position
        val row = metricRows.getOrNull(position)
        accessibleContext?.accessibleDescription =
            itemAnnouncement(overview, row?.let { rows[it].metric?.label }, position, metricRows.size)
        row?.let { scrollRectToVisible(rowBounds(it)) }
        repaint()
    }

    private fun index(y: Int) = if (y < rowHeight) -1 else ((y - rowHeight) / rowHeight).takeIf { it < rows.size } ?: -1

    private fun metricAt(y: Int) = rows.getOrNull(index(y))?.takeIf { it.metric != null }

    override fun getToolTipText(event: MouseEvent): String? =
        metricAt(event.y)?.let { row ->
            val metric = row.metric!!
            val approximation =
                if (metric.approximate) {
                    "<br>≈ Approximate: references resolve against today's project, so the before side may differ."
                } else {
                    ""
                }
            "<html><b>${escape(metric.label)}</b> · ${escape(metric.group.label)}<br>${escape(metric.description)}" +
                approximation +
                (if (metric.summed) "" else "<br>Largest value over all files, not a sum.") +
                "<br>${changes.filesChanging(metric).size} files differ · click to open their diffs</html>"
        }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = UIUtil.getListBackground()
            g2.fillRect(0, 0, width, height)
            val pad = JBUI.scale(8)
            val numberWidth = JBUI.scale(70)
            val beforeRight = tableWidth / 3
            val afterRight = beforeRight + numberWidth
            val deltaRight = afterRight + numberWidth
            val barLeft = deltaRight + pad * 2
            val barWidth = maxOf(JBUI.scale(40), tableWidth - barLeft - pad)
            val center = barLeft + barWidth / 2
            val small = JBFont.small()
            val label = JBFont.label()

            fun text(
                value: String,
                right: Int,
                y: Int,
                font: java.awt.Font = label,
            ) {
                g2.font = font
                g2.drawString(
                    value,
                    right - g2.fontMetrics.stringWidth(value),
                    y + (rowHeight + g2.fontMetrics.ascent - g2.fontMetrics.descent) / 2,
                )
            }
            g2.color = UIUtil.getContextHelpForeground()
            g2.font = small
            text("metric", pad + g2.fontMetrics.stringWidth("metric"), 0, small)
            text("before", beforeRight, 0, small)
            text("after", afterRight, 0, small)
            text("Δ", deltaRight, 0, small)
            text("← less     more →", center + g2.fontMetrics.stringWidth("← less     more →") / 2, 0, small)
            g2.color = JBColor.border()
            g2.drawLine(0, rowHeight - 1, width, rowHeight - 1)
            rows.forEachIndexed { i, row ->
                val y = rowHeight * (i + 1)
                val metric = row.metric
                if (metric == null) {
                    g2.color = ColorUtil.withAlpha(Gray._128, 28 / 255.0)
                    g2.fillRect(0, y, width, rowHeight)
                    g2.color = UIUtil.getLabelForeground()
                    g2.font = label.deriveFont(java.awt.Font.BOLD)
                    text(row.group.label, pad + g2.fontMetrics.stringWidth(row.group.label), y, g2.font)
                    return@forEachIndexed
                }
                if (i == hovered) {
                    g2.color = ColorUtil.withAlpha(Gray._128, 40 / 255.0)
                    g2.fillRect(0, y, width, rowHeight)
                }
                if (hasFocus() && metricRows.getOrNull(current) == i) {
                    g2.color = JBUI.CurrentTheme.Focus.focusColor()
                    g2.stroke = BasicStroke(JBUI.scale(2).toFloat())
                    g2.drawRect(1, y, width - 2, rowHeight - 1)
                }
                g2.color = UIUtil.getLabelForeground()
                val name = metric.label + if (metric.approximate) " ≈" else ""
                g2.font = label
                text(name, pad * 2 + g2.fontMetrics.stringWidth(name), y)
                text(row.before.toString(), beforeRight, y)
                text(row.after.toString(), afterRight, y)
                g2.color =
                    when {
                        row.delta > 0 -> ADDED
                        row.delta < 0 -> REMOVED
                        else -> UIUtil.getContextHelpForeground()
                    }
                text(row.deltaText, deltaRight, y)
                val max = largest[row.group] ?: 0
                if (row.delta != 0 && max > 0) {
                    val length = maxOf(1, (abs(row.delta).toDouble() / max * (barWidth / 2)).roundToInt())
                    val barHeight = rowHeight - JBUI.scale(10)
                    g2.fillRect(if (row.delta > 0) center else center - length, y + (rowHeight - barHeight) / 2, length, barHeight)
                }
                g2.color = JBColor.border()
                g2.drawLine(center, y + JBUI.scale(2), center, y + rowHeight - JBUI.scale(2))
            }
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        val REMOVED = JBColor(Color(0xC0392B), Color(0xE8836E))
        val ADDED = JBColor(Color(0x1E8449), Color(0x6FCF97))

        fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}

/**
 * The semantic metrics of a review's current files, counted with PSI by its workspace and delivered with [set]; shared by
 * the code and diff review states.
 */
internal class SemanticSlot(
    files: () -> List<*>,
) {
    private val counted = SnapshotBound<SemanticResult>(files)

    /** The result for the current snapshot; [SemanticResult.Counting] until one is delivered. */
    val result: SemanticResult get() = counted.current ?: SemanticResult.Counting
    val pending: Boolean get() = result === SemanticResult.Counting

    /** The metrics when counted for the current snapshot, else null; reading it starts no count. */
    val ready: SemanticChanges? get() = (result as? SemanticResult.Ready)?.changes

    /** Keeps [result] unless the snapshot changed since [files] were counted. */
    fun set(
        files: List<*>,
        result: SemanticResult,
    ): Boolean = counted.set(files, result)

    /** Forgets a failed count, so the card that shows it next counts again. */
    fun retryFailed() {
        if (result is SemanticResult.Failed) counted.clear()
    }
}
