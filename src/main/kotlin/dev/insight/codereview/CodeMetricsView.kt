package dev.insight.codereview

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.Disposable
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColorUtil
import com.intellij.ui.Gray
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.context.ContextPick
import dev.insight.context.installContextKeys
import dev.insight.context.prepareContextPicker
import dev.insight.diff.COMPLEXITY_METRICS
import dev.insight.diff.DeclarationMetrics
import dev.insight.diff.Metric
import dev.insight.diff.MetricGroup
import dev.insight.diff.MetricTrendChart
import dev.insight.diff.MetricTrendResult
import dev.insight.diff.SemanticChanges
import dev.insight.diff.SemanticMode
import dev.insight.diff.SemanticResult
import dev.insight.graph.SymbolKind
import dev.insight.review.ui.PillButton
import dev.insight.review.ui.PillComboBox
import dev.insight.review.ui.addReviewContextItem
import dev.insight.review.ui.viewSelector
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.accessibleAs
import dev.insight.ui.itemAnnouncement
import dev.insight.ui.itemNavigation
import dev.insight.ui.labelListCellRenderer
import dev.insight.ui.syntheticClick
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.SwingConstants
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.JTextComponent
import kotlin.math.roundToInt

/**
 * Current-state metric totals grouped by [MetricGroup]. Metrics whose total is 0 are omitted; clicking a row opens
 * the matching file or lets the reader choose from files containing that metric.
 */
internal class CodeMetricsTable(
    internal val changes: SemanticChanges,
    private val tableWidth: Int,
    /** The context menu of a metric's row, shown at the given point; null leaves the row without one. */
    private val menu: (Metric, RelativePoint) -> JPopupMenu? = { _, _ -> null },
    /** Opens the Context picker for a metric's row at the given point. */
    private val pick: ((Metric, RelativePoint) -> Unit)? = null,
    private val open: (Metric, MouseEvent) -> Unit,
) : AccessibleCanvas() {
    /** A group header when [metric] is null. */
    internal data class Row(
        val group: MetricGroup,
        val metric: Metric?,
        val value: Int,
        val fileCount: Int,
    )

    private val rowHeight = JBUI.scale(22)
    private val rows: List<Row> =
        MetricGroup.entries.flatMap { group ->
            val metrics =
                Metric.entries
                    .filter { it.group == group }
                    .mapNotNull { metric ->
                        val total = changes.after[metric] ?: 0
                        if (total == 0) return@mapNotNull null
                        val fileCount =
                            changes.files.count { file ->
                                file.skipped == null && (file.after?.get(metric) ?: 0) > 0
                            }
                        Row(group, metric, total, fileCount)
                    }
            if (metrics.isEmpty()) emptyList() else listOf(Row(group, null, 0, 0)) + metrics
        }
    private val largest =
        rows
            .filter { it.metric != null }
            .groupBy { it.group }
            .mapValues { (_, groupRows) -> groupRows.maxOf { it.value } }
    private var hovered = -1
    private var current = -1

    init {
        accessibleAs("Code metrics table", "${rows.count { it.metric != null }} current-state metrics grouped by kind")
        preferredSize = Dimension(tableWidth, rowHeight * (rows.size + 1))
        toolTipText = ""
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.button == MouseEvent.BUTTON1) metricAt(e.y)?.let { open(it.metric!!, e) }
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
        val metricRows = rows.indices.filter { rows[it].metric != null }
        if (metricRows.isNotEmpty()) {
            itemNavigation(
                { metricRows.size },
                { metricRows.indexOf(current) },
                { position -> moveTo(metricRows[position]) },
                { position -> open(rows[metricRows[position]].metric!!, syntheticClick(rowBounds(metricRows[position]))) },
            )
        }
        installRowContext(this, ::index, { current }, ::moveTo, ::rowBounds, { rows.getOrNull(it)?.metric != null }) { row, at, picker ->
            val metric = rows[row].metric!!
            if (picker) pick?.invoke(metric, at) else menu(metric, at)?.show(at.component, at.originalPoint.x, at.originalPoint.y)
        }
    }

    internal fun rows(): List<Row> = rows

    internal fun rowBounds(index: Int): Rectangle = Rectangle(0, rowHeight * (index + 1), tableWidth, rowHeight)

    private fun moveTo(index: Int) {
        current = index
        val row = rows.getOrNull(index)
        accessibleContext?.accessibleDescription =
            row?.metric?.let { "${it.label} ${row.value}, ${row.fileCount} files" }
                ?: "${rows.count { it.metric != null }} current-state metrics grouped by kind"
        if (row != null) scrollRectToVisible(rowBounds(index))
        repaint()
    }

    private fun index(y: Int): Int = if (y < rowHeight) -1 else ((y - rowHeight) / rowHeight).takeIf { it < rows.size } ?: -1

    private fun metricAt(y: Int): Row? = rows.getOrNull(index(y))?.takeIf { it.metric != null }

    override fun getToolTipText(event: MouseEvent): String? =
        metricAt(event.y)?.let { row ->
            val metric = row.metric!!
            val filesLabel = if (row.fileCount == 1) "1 file" else "${row.fileCount} files"
            "<html><b>${escapeHtml(metric.label)}</b> · ${escapeHtml(metric.group.label)}<br>" +
                escapeHtml(metric.description) +
                (if (metric.summed) "" else "<br>Largest value over all files, not a sum.") +
                "<br>$filesLabel · click to open</html>"
        }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = UIUtil.getListBackground()
            g2.fillRect(0, 0, width, height)
            val pad = JBUI.scale(8)
            val numberWidth = JBUI.scale(80)
            val valueRight = tableWidth / 3 + numberWidth / 2
            val filesRight = valueRight + numberWidth
            val barLeft = filesRight + pad * 2
            val barWidth = maxOf(JBUI.scale(40), tableWidth - barLeft - pad)
            val small = JBFont.small()
            val label = JBFont.label()

            fun rightText(
                text: String,
                right: Int,
                y: Int,
                font: java.awt.Font = label,
            ) {
                g2.font = font
                g2.drawString(
                    text,
                    right - g2.fontMetrics.stringWidth(text),
                    y + (rowHeight + g2.fontMetrics.ascent - g2.fontMetrics.descent) / 2,
                )
            }

            fun leftText(
                text: String,
                left: Int,
                y: Int,
                font: java.awt.Font = label,
            ) {
                g2.font = font
                g2.drawString(
                    text,
                    left,
                    y + (rowHeight + g2.fontMetrics.ascent - g2.fontMetrics.descent) / 2,
                )
            }

            g2.color = UIUtil.getContextHelpForeground()
            leftText("metric", pad, 0, small)
            rightText("value", valueRight, 0, small)
            rightText("files", filesRight, 0, small)
            leftText("relative to group max", barLeft, 0, small)
            g2.color = JBColor.border()
            g2.drawLine(0, rowHeight - 1, width, rowHeight - 1)

            rows.forEachIndexed { i, row ->
                val y = rowHeight * (i + 1)
                val metric = row.metric
                if (metric == null) {
                    g2.color = ColorUtil.withAlpha(Gray._128, 28 / 255.0)
                    g2.fillRect(0, y, width, rowHeight)
                    g2.color = UIUtil.getLabelForeground()
                    leftText(row.group.label, pad, y, label.deriveFont(java.awt.Font.BOLD))
                    return@forEachIndexed
                }
                if (i == hovered) {
                    g2.color = ColorUtil.withAlpha(Gray._128, 40 / 255.0)
                    g2.fillRect(0, y, width, rowHeight)
                }
                if (hasFocus() && i == current) {
                    g2.color = ColorUtil.withAlpha(JBUI.CurrentTheme.Focus.focusColor(), 30 / 255.0)
                    g2.fillRect(0, y, width, rowHeight)
                    g2.color = JBUI.CurrentTheme.Focus.focusColor()
                    g2.drawRect(0, y, width - 1, rowHeight - 1)
                }
                g2.color = UIUtil.getLabelForeground()
                leftText(metric.label, pad * 2, y, label)
                rightText(row.value.toString(), valueRight, y, label)
                g2.color = UIUtil.getContextHelpForeground()
                rightText(row.fileCount.toString(), filesRight, y, label)
                val max = largest[row.group] ?: 0
                if (row.value > 0 && max > 0) {
                    val length = maxOf(1, (row.value.toDouble() / max * barWidth).roundToInt())
                    val barHeight = rowHeight - JBUI.scale(10)
                    g2.color = BAR_COLOR
                    g2.fillRect(barLeft, y + (rowHeight - barHeight) / 2, length, barHeight)
                }
            }
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        val BAR_COLOR = JBColor(Color(0x2F80ED), Color(0x58A6FF))
    }
}

/**
 * Right-click on a row of a hand-painted list [component], and the menu key, Shift+F10 and the Context shortcut on its current row,
 * call [show] with the row, where to anchor, and whether the picker (rather than the row's menu) was asked for. [indexAt] maps a
 * y coordinate to a row and [bounds] gives a row's bounds; only rows accepted by [enabled] react.
 */
private fun installRowContext(
    component: JComponent,
    indexAt: (Int) -> Int,
    current: () -> Int,
    moveTo: (Int) -> Unit,
    bounds: (Int) -> Rectangle,
    enabled: (Int) -> Boolean,
    show: (row: Int, at: RelativePoint, picker: Boolean) -> Unit,
) {
    component.addMouseListener(
        object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = popup(e)

            override fun mouseReleased(e: MouseEvent) = popup(e)

            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val row = indexAt(e.y)
                if (row >= 0 && enabled(row)) {
                    component.requestFocusInWindow()
                    moveTo(row)
                    show(row, RelativePoint(e), false)
                }
                e.consume()
            }
        },
    )

    fun focused() = current().takeIf { it >= 0 && enabled(it) }
    installContextKeys(
        component,
        focusedBounds = { focused()?.let(bounds) },
        showMenu = { at -> focused()?.let { show(it, at, false) } },
        showPicker = { at -> focused()?.let { show(it, at, true) } },
    )
}

/**
 * Functions in the current scope ranked descending by [metric]. Clicking or pressing Enter/Space on a row opens the
 * function in the editor.
 */
internal class CodeComplexityChart(
    internal val changes: SemanticChanges,
    internal val metric: Metric,
    private val chartWidth: Int,
    /** The context menu of a function's row, shown at the given point; null leaves the row without one. */
    private val menu: (DeclarationMetrics, RelativePoint) -> JPopupMenu? = { _, _ -> null },
    /** Opens the Context picker for a function's row at the given point. */
    private val pick: ((DeclarationMetrics, RelativePoint) -> Unit)? = null,
    private val open: (DeclarationMetrics) -> Unit,
) : AccessibleCanvas() {
    private val functions: List<DeclarationMetrics> =
        changes.declarations
            .filter { it.kind == SymbolKind.FUNCTION }
            .sortedWith(
                compareByDescending<DeclarationMetrics> { it.after?.get(metric) ?: 0 }
                    .thenBy { it.path }
                    .thenBy { it.line }
                    .thenBy { it.qualifiedName },
            )
    private val rowHeight = JBUI.scale(24)
    private val maxValue = functions.maxOfOrNull { it.after?.get(metric) ?: 0 } ?: 0
    private val overview = "${functions.size} functions ranked by ${metric.label}"
    private var hovered = -1
    private var current = -1

    init {
        accessibleAs("Function ${metric.label} ranking", overview)
        preferredSize = Dimension(chartWidth, rowHeight * (functions.size + 1))
        toolTipText = ""
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.button == MouseEvent.BUTTON1) {
                        index(e.y).takeIf { it >= 0 }?.let(::activate)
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
                    val idx = index(e.y)
                    if (idx != hovered) {
                        hovered = idx
                        repaint()
                    }
                    cursor = if (idx >= 0) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
                }
            },
        )
        if (functions.isNotEmpty()) {
            itemNavigation({ functions.size }, { current }, ::moveTo, ::activate)
            installRowContext(this, ::index, { current }, ::moveTo, ::rowBounds, { it in functions.indices }) { row, at, picker ->
                val decl = functions[row]
                if (picker) pick?.invoke(decl, at) else menu(decl, at)?.show(at.component, at.originalPoint.x, at.originalPoint.y)
            }
        }
    }

    internal fun hasFunctions(): Boolean = functions.isNotEmpty()

    internal fun rows(): List<DeclarationMetrics> = functions

    internal fun rowBounds(index: Int): Rectangle = Rectangle(0, rowHeight * (index + 1), chartWidth, rowHeight)

    private fun index(y: Int): Int = if (y < rowHeight) -1 else ((y - rowHeight) / rowHeight).takeIf { it < functions.size } ?: -1

    private fun moveTo(index: Int) {
        current = index
        val decl = functions.getOrNull(index)
        accessibleContext?.accessibleDescription =
            itemAnnouncement(
                overview,
                decl?.let { "${it.qualifiedName}, ${metric.label} ${it.after?.get(metric) ?: 0}" },
                index,
                functions.size,
            )
        if (decl != null) scrollRectToVisible(rowBounds(index))
        repaint()
    }

    private fun activate(index: Int) {
        functions.getOrNull(index)?.let(open)
    }

    override fun getToolTipText(event: MouseEvent): String? =
        functions.getOrNull(index(event.y))?.let { decl ->
            val value = decl.after?.get(metric) ?: 0
            val extras =
                listOf(Metric.CODE_LINES, Metric.CYCLOMATIC, Metric.COGNITIVE)
                    .filter { it != metric }
                    .mapNotNull { extra -> decl.after?.get(extra)?.let { "${escapeHtml(extra.label)}: $it" } }
                    .joinToString(" · ")
            "<html><b>${escapeHtml(decl.qualifiedName)}</b><br>${escapeHtml(decl.path)}:${decl.line}" +
                "<br>${escapeHtml(metric.label)}: <b>$value</b>" +
                (if (extras.isNotEmpty()) "<br>$extras" else "") +
                "<br>Click to open</html>"
        }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = UIUtil.getListBackground()
            g2.fillRect(0, 0, width, height)

            val pad = JBUI.scale(8)
            val nameColWidth = maxOf(JBUI.scale(180), (chartWidth * 0.34).roundToInt())
            val locColWidth = maxOf(JBUI.scale(180), (chartWidth * 0.28).roundToInt())
            val valueColWidth = JBUI.scale(64)
            val nameLeft = pad
            val locLeft = nameLeft + nameColWidth + pad
            val valueRight = locLeft + locColWidth + valueColWidth
            val barLeft = valueRight + pad * 2
            val barWidth = maxOf(JBUI.scale(40), chartWidth - barLeft - pad)
            val small = JBFont.small()
            val label = JBFont.label()

            fun drawClipped(
                text: String,
                x: Int,
                maxWidth: Int,
                y: Int,
                font: java.awt.Font,
            ) {
                g2.font = font
                val fm = g2.fontMetrics
                val baseline = y + (rowHeight + fm.ascent - fm.descent) / 2
                if (fm.stringWidth(text) <= maxWidth) {
                    g2.drawString(text, x, baseline)
                    return
                }
                val ellipsis = "…"
                var end = text.length
                while (end > 0 && fm.stringWidth(text.substring(0, end) + ellipsis) > maxWidth) {
                    end--
                }
                g2.drawString(text.substring(0, end) + ellipsis, x, baseline)
            }

            fun drawRight(
                text: String,
                right: Int,
                y: Int,
                font: java.awt.Font,
            ) {
                g2.font = font
                val fm = g2.fontMetrics
                g2.drawString(text, right - fm.stringWidth(text), y + (rowHeight + fm.ascent - fm.descent) / 2)
            }

            g2.color = UIUtil.getContextHelpForeground()
            drawClipped("function", nameLeft, nameColWidth, 0, small)
            drawClipped("location", locLeft, locColWidth, 0, small)
            drawRight(metric.label, valueRight, 0, small)
            g2.color = JBColor.border()
            g2.drawLine(0, rowHeight - 1, width, rowHeight - 1)

            functions.forEachIndexed { i, decl ->
                val y = rowHeight * (i + 1)
                if (i == hovered) {
                    g2.color = ColorUtil.withAlpha(Gray._128, 40 / 255.0)
                    g2.fillRect(0, y, width, rowHeight)
                }
                if (hasFocus() && i == current) {
                    g2.color = ColorUtil.withAlpha(JBUI.CurrentTheme.Focus.focusColor(), 30 / 255.0)
                    g2.fillRect(0, y, width, rowHeight)
                    g2.color = JBUI.CurrentTheme.Focus.focusColor()
                    g2.drawRect(0, y, width - 1, rowHeight - 1)
                }
                val value = decl.after?.get(metric) ?: 0
                g2.color = UIUtil.getLabelForeground()
                drawClipped(decl.qualifiedName, nameLeft, nameColWidth, y, label)
                g2.color = UIUtil.getContextHelpForeground()
                drawClipped("${decl.path}:${decl.line}", locLeft, locColWidth, y, small)
                g2.color = UIUtil.getLabelForeground()
                drawRight(value.toString(), valueRight, y, label)
                if (value > 0 && maxValue > 0) {
                    val length = maxOf(1, (value.toDouble() / maxValue * barWidth).roundToInt())
                    val barHeight = rowHeight - JBUI.scale(10)
                    g2.color = BAR_COLOR
                    g2.fillRect(barLeft, y + (rowHeight - barHeight) / 2, length, barHeight)
                }
            }
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        val BAR_COLOR = JBColor(Color(0x2F80ED), Color(0x58A6FF))
    }
}

/**
 * Manages the Code Review Metrics canvas card across rebuilds: current-state metric totals, ranked function complexity,
 * and scoped commit-range trends.
 */
internal class CodeMetricsCard(
    private val openFile: (path: String, line: Int?) -> Unit,
    private val actions: CodeMetricCardActions,
    private val refresh: () -> Unit,
) : Disposable {
    private var semanticMode = SemanticMode.METRICS
    private var semanticMetric = Metric.CYCLOMATIC
    private var trendMetric = Metric.CYCLOMATIC
    private var trendRangeDraft: String? = null
    private var complexityChart: CodeComplexityChart? = null
    private var trendChart: MetricTrendChart? = null

    fun card(
        result: SemanticResult,
        metricTrend: MetricTrendResult,
    ): JPanel {
        val width = scaled(CARD_WIDTH)
        val changes = (result as? SemanticResult.Ready)?.changes
        val skipped = changes?.files?.filter { it.skipped != null }.orEmpty()
        val trendSkippedCount = (metricTrend as? MetricTrendResult.Ready)?.trend?.skippedFilesCount ?: 0
        val header =
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(8, 12, 8, 8))
                add(
                    JPanel(FlowLayout(FlowLayout.LEFT, scaled(4), 0)).apply {
                        isOpaque = false
                        add(
                            viewSelector(
                                "semantic-mode",
                                SemanticMode.entries,
                                semanticMode,
                                scaled(4),
                                scaledFont(JBFont.small()),
                                SemanticMode::label,
                                { mode ->
                                    when (mode) {
                                        SemanticMode.METRICS ->
                                            "Totals of each metric in the current scope; click a row to open its files"
                                        SemanticMode.COMPLEXITY ->
                                            "Functions in the current scope ranked by complexity; click a row to open it"
                                        SemanticMode.TREND ->
                                            "Plot how a metric changes across a Git commit range"
                                    }
                                },
                            ) {
                                semanticMode = it
                                refresh()
                            },
                        )
                    },
                    BorderLayout.EAST,
                )
                add(
                    if (semanticMode == SemanticMode.TREND) {
                        JLabel(if (trendSkippedCount == 0) "" else "${filesLabel(trendSkippedCount)} skipped").apply {
                            font = scaledFont(JBFont.small())
                            foreground = UIUtil.getContextHelpForeground()
                            horizontalAlignment = SwingConstants.CENTER
                            name = "trend-skipped"
                            toolTipText =
                                if (trendSkippedCount == 0) {
                                    null
                                } else {
                                    "Binary, large, or unsupported-language files were skipped during trend calculation."
                                }
                        }
                    } else {
                        JLabel(if (skipped.isEmpty()) "" else "${filesLabel(skipped.size)} skipped").apply {
                            font = scaledFont(JBFont.small())
                            foreground = UIUtil.getContextHelpForeground()
                            horizontalAlignment = SwingConstants.CENTER
                            name = "semantic-skipped"
                            toolTipText =
                                if (skipped.isEmpty()) {
                                    null
                                } else {
                                    "<html>Not counted:<br>" +
                                        skipped.take(20).joinToString("<br>") {
                                            "${escapeHtml(it.path)} · ${escapeHtml(it.skipped.orEmpty())}"
                                        } + (if (skipped.size > 20) "<br>… ${skipped.size - 20} more" else "") + "</html>"
                                }
                        }
                    },
                    BorderLayout.CENTER,
                )
                add(
                    JPanel(FlowLayout(FlowLayout.LEFT, scaled(4), 0)).apply {
                        isOpaque = false
                        if (changes != null && semanticMode == SemanticMode.COMPLEXITY) {
                            add(
                                PillComboBox(COMPLEXITY_METRICS, name = "semantic-metric", prefix = "Metric").apply {
                                    font = scaledFont(JBFont.small())
                                    renderer = labelListCellRenderer { it.label }
                                    toolTipText = "The metric ranking each function"
                                    selectedItem = semanticMetric
                                    addActionListener {
                                        (selectedItem as? Metric)?.takeIf { it != semanticMetric }?.let {
                                            semanticMetric = it
                                            refresh()
                                        }
                                    }
                                },
                            )
                        } else if (semanticMode == SemanticMode.TREND) {
                            add(
                                PillComboBox(Metric.entries, name = "trend-metric", prefix = "Metric").apply {
                                    font = scaledFont(JBFont.small())
                                    renderer = labelListCellRenderer { it.label }
                                    toolTipText = "The metric plotted across commits"
                                    selectedItem = trendMetric
                                    addActionListener {
                                        (selectedItem as? Metric)?.takeIf { it != trendMetric }?.let {
                                            trendMetric = it
                                            refresh()
                                        }
                                    }
                                },
                            )
                        }
                        add(
                            InplaceButton(
                                IconButton("Remove metrics", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered),
                            ) { actions.removeSemantic() }
                                .apply { cursor = Cursor.getDefaultCursor() },
                        )
                    },
                    BorderLayout.WEST,
                )
            }

        val chartWidth = width - scaled(2 * PADDING + 4)
        val body =
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.empty(10, PADDING, 12, PADDING)
                if (semanticMode == SemanticMode.TREND) {
                    val activeRange = trendRangeDraft ?: DEFAULT_TREND_RANGE
                    val presets = listOf(activeRange, DEFAULT_TREND_RANGE, "HEAD~20..HEAD", "HEAD~50..HEAD").distinct()
                    val rangeBox =
                        ComboBox(presets.toTypedArray()).apply {
                            isEditable = true
                            name = "trend-range"
                            font = scaledFont(JBFont.small())
                            toolTipText = "Git revision range, e.g. HEAD~10..HEAD or HEAD~10..main"
                            selectedItem = activeRange
                            preferredSize = Dimension(scaled(240), preferredSize.height)
                        }

                    fun submitTrend() {
                        val range =
                            rangeBox.editor.item
                                ?.toString()
                                .orEmpty()
                                .trim()
                        trendRangeDraft = range
                        actions.loadMetricTrend(range)
                    }
                    (rangeBox.editor.editorComponent as? JTextComponent)?.document?.addDocumentListener(
                        object : DocumentListener {
                            override fun insertUpdate(e: DocumentEvent) = sync()

                            override fun removeUpdate(e: DocumentEvent) = sync()

                            override fun changedUpdate(e: DocumentEvent) = sync()

                            private fun sync() {
                                trendRangeDraft = rangeBox.editor.item?.toString()
                            }
                        },
                    )
                    rangeBox.editor.addActionListener { submitTrend() }
                    val analyzeButton =
                        PillButton(
                            "Analyze",
                            name = "trend-analyze",
                            tooltip = "Calculate semantic metrics across commits in the range",
                            primary = true,
                        ) { submitTrend() }.apply {
                            font = scaledFont(JBFont.small())
                        }
                    add(
                        JPanel(FlowLayout(FlowLayout.LEFT, scaled(6), 0)).apply {
                            isOpaque = false
                            border = JBUI.Borders.emptyBottom(8)
                            add(
                                JLabel("Range").apply {
                                    font = scaledFont(JBFont.small())
                                    foreground = UIUtil.getContextHelpForeground()
                                },
                            )
                            add(rangeBox)
                            add(analyzeButton)
                        },
                        BorderLayout.NORTH,
                    )
                    add(trendBody(metricTrend, chartWidth), BorderLayout.CENTER)
                } else {
                    add(
                        when (result) {
                            SemanticResult.Counting -> note("Counting…").apply { name = "semantic-counting" }
                            is SemanticResult.Failed ->
                                note("Could not count metrics: ${result.message}").apply {
                                    name = "semantic-error"
                                    foreground = JBColor.RED
                                }
                            is SemanticResult.Ready ->
                                when (semanticMode) {
                                    SemanticMode.METRICS ->
                                        CodeMetricsTable(
                                            result.changes,
                                            chartWidth,
                                            menu = { metric, at -> contextMenu(at, metricPick(result.changes, metric)) },
                                            pick = { metric, at -> showPick(at, metricPick(result.changes, metric)) },
                                        ) { metric, event ->
                                            openMetricFiles(result.changes, metric, event)
                                        }.let { table ->
                                            if (table.rows().isEmpty()) {
                                                note("No metrics in the files in scope.")
                                            } else {
                                                scrollBody(table, chartWidth, scaled(CARD_HEIGHT))
                                            }
                                        }
                                    SemanticMode.COMPLEXITY ->
                                        (
                                            complexityChart?.takeIf { it.changes === result.changes && it.metric == semanticMetric }
                                                ?: CodeComplexityChart(
                                                    result.changes,
                                                    semanticMetric,
                                                    chartWidth,
                                                    menu = { decl, at -> contextMenu(at, declarationPick(decl)) },
                                                    pick = { decl, at -> showPick(at, declarationPick(decl)) },
                                                ) { decl -> openFile(decl.path, decl.line) }.also { complexityChart = it }
                                        ).let { chart ->
                                            if (chart.hasFunctions()) {
                                                scrollBody(chart, chartWidth, scaled(CARD_HEIGHT))
                                            } else {
                                                note("No functions in the files in scope.")
                                            }
                                        }
                                    SemanticMode.TREND -> error("Handled above")
                                }
                        },
                        BorderLayout.CENTER,
                    )
                }
            }
        return JPanel(BorderLayout()).apply {
            background = UIUtil.getListBackground()
            border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1))
            add(header, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
        }
    }

    private fun trendBody(
        metricTrend: MetricTrendResult,
        width: Int,
    ): JComponent =
        when (metricTrend) {
            MetricTrendResult.Idle ->
                note("Enter a Git commit range such as HEAD~10..HEAD or HEAD~10..main and click Analyze.").apply {
                    name = "trend-idle"
                }
            is MetricTrendResult.Loading -> {
                val progress = if (metricTrend.total > 0) " (${metricTrend.done}/${metricTrend.total})" else ""
                note("Calculating metrics for ${metricTrend.range}$progress…").apply {
                    name = "trend-loading"
                }
            }
            is MetricTrendResult.Failed ->
                note("Could not calculate metric trend: ${metricTrend.message}").apply {
                    name = "trend-error"
                    foreground = JBColor.RED
                }
            is MetricTrendResult.Ready ->
                if (metricTrend.trend.points.isEmpty()) {
                    note("No commits found in range ${metricTrend.trend.range}.").apply {
                        name = "trend-empty"
                    }
                } else {
                    trendChart?.takeIf { it.trend === metricTrend.trend && it.metric == trendMetric }
                        ?: MetricTrendChart(
                            metricTrend.trend,
                            trendMetric,
                            width,
                            scaled(CARD_HEIGHT) - scaled(36),
                            actions.openTrendCommit,
                        ).also { trendChart = it }
                }
        }

    /** Captures on the EDT the files with [metric]; the result builds their Context pick in the background. */
    private fun metricPick(
        changes: SemanticChanges,
        metric: Metric,
    ): (() -> ContextPick?)? {
        val host = actions.context ?: return null
        val files = filesByPath(host.sources(), metricFiles(changes, metric).map { it.first })
        if (files.isEmpty()) return null
        val destinations = host.reviewDestinations()
        return { codeFilesContextPick(host, "Files by ${metric.label}", files, null, destinations) }
    }

    /** Captures on the EDT the file of [decl]; the result builds the pick for the declaration at its line. */
    private fun declarationPick(decl: DeclarationMetrics): (() -> ContextPick?)? {
        val host = actions.context ?: return null
        val files = filesByPath(host.sources(), listOf(decl.path))
        if (files.isEmpty()) return null
        val destinations = host.reviewDestinations()
        return { codeFilesContextPick(host, decl.qualifiedName, files, decl.line, destinations) }
    }

    private fun contextMenu(
        at: RelativePoint,
        prepare: (() -> ContextPick?)?,
    ): JPopupMenu? {
        val host = actions.context ?: return null
        if (prepare == null) return null
        return JPopupMenu().also { addReviewContextItem(it, host.project, at, prepare) }
    }

    private fun showPick(
        at: RelativePoint,
        prepare: (() -> ContextPick?)?,
    ) {
        val host = actions.context ?: return
        if (prepare != null) prepareContextPicker(host.project, at.component, at, prepare)
    }

    private fun openMetricFiles(
        changes: SemanticChanges,
        metric: Metric,
        click: MouseEvent,
    ) {
        val matching = metricFiles(changes, metric)
        if (matching.isEmpty()) return
        if (matching.size == 1) {
            openFile(matching.single().first, null)
            return
        }
        JBPopupFactory
            .getInstance()
            .createPopupChooserBuilder(matching)
            .setTitle("Files by ${metric.label}")
            .setRenderer(labelListCellRenderer { "${it.first} · ${it.second}" })
            .setNamerForFiltering { it.first }
            .setItemChosenCallback { openFile(it.first, null) }
            .createPopup()
            .show(RelativePoint(click))
    }

    private fun note(text: String) = JLabel(text).apply { foreground = UIUtil.getContextHelpForeground() }

    private fun scrollBody(
        body: JComponent,
        width: Int,
        maxHeight: Int,
    ) = JBScrollPane(body).apply {
        border = null
        isOpaque = false
        viewport.isOpaque = false
        preferredSize = Dimension(width, minOf(body.preferredSize.height, maxHeight))
        verticalScrollBar.unitIncrement = scaled(16)
        horizontalScrollBar.unitIncrement = scaled(16)
    }

    override fun dispose() {
        complexityChart = null
        trendChart = null
    }

    private fun filesLabel(count: Int) = if (count == 1) "1 file" else "$count files"

    private fun scaled(value: Int) = zoomScaled(value, 1.0)

    private fun scaledFont(font: java.awt.Font) = font.zoomed(1.0)

    private companion object {
        const val PADDING = 12
        const val CARD_WIDTH = 1100
        const val CARD_HEIGHT = 640
        const val DEFAULT_TREND_RANGE = "HEAD~10..HEAD"
    }
}

private fun escapeHtml(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
