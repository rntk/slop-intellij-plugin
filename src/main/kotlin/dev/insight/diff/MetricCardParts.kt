package dev.insight.diff

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.CanvasTabKey
import dev.insight.review.ui.PillButton
import dev.insight.review.ui.PillComboBox
import dev.insight.ui.labelListCellRenderer
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.JTextComponent

/** The commit range a trend card offers until the reader enters another. */
internal const val DEFAULT_TREND_RANGE = "HEAD~10..HEAD"

/** The space in pixels, before scaling, between a metric card's border and its body. */
internal const val METRIC_CARD_PADDING = 12

/**
 * The commit-range trend page of a metric card: its metric selector, range bar and chart. One instance lives as long as the
 * card's owner, so the chosen metric, the unsent range and the chart survive rebuilds.
 */
internal class MetricTrendPanel(
    private val loadTrend: (String) -> Unit,
    private val openCommit: ((MetricTrendPoint) -> Unit)?,
    private val refresh: () -> Unit,
) {
    private var metric = Metric.CYCLOMATIC
    private var rangeDraft: String? = null
    private var chart: MetricTrendChart? = null

    fun metricSelector(): JComponent =
        metricCombo(Metric.entries, "trend-metric", "The metric plotted across commits", metric) {
            metric = it
            refresh()
        }

    fun skippedLabel(result: MetricTrendResult): JLabel =
        skippedFilesLabel("trend-skipped", (result as? MetricTrendResult.Ready)?.trend?.skippedFilesCount ?: 0) {
            "Binary, large, or unsupported-language files were skipped during trend calculation."
        }

    /** The range bar, starting at [defaultRange], above the chart or status of [result]. */
    fun body(
        result: MetricTrendResult,
        defaultRange: String,
        width: Int,
        height: Int,
    ): JComponent =
        JPanel(BorderLayout()).apply {
            isOpaque = false
            add(rangeBar(defaultRange), BorderLayout.NORTH)
            add(content(result, width, height - scaled(36)), BorderLayout.CENTER)
        }

    fun releaseChart() {
        chart = null
    }

    private fun rangeBar(defaultRange: String): JComponent {
        val activeRange = rangeDraft?.takeIf { it.isNotBlank() } ?: defaultRange
        val presets = listOf(activeRange, defaultRange, DEFAULT_TREND_RANGE, "HEAD~20..HEAD", "HEAD~50..HEAD").distinct()
        val rangeBox =
            ComboBox(presets.toTypedArray()).apply {
                isEditable = true
                name = "trend-range"
                font = smallFont()
                toolTipText = "Git revision range, e.g. HEAD~10..HEAD or HEAD~10..main"
                selectedItem = activeRange
                preferredSize = Dimension(scaled(240), preferredSize.height)
            }

        fun submit() {
            val range =
                rangeBox.editor.item
                    ?.toString()
                    .orEmpty()
                    .trim()
            rangeDraft = range
            loadTrend(range)
        }
        (rangeBox.editor.editorComponent as? JTextComponent)?.document?.addDocumentListener(
            object : DocumentListener {
                override fun insertUpdate(e: DocumentEvent) = sync()

                override fun removeUpdate(e: DocumentEvent) = sync()

                override fun changedUpdate(e: DocumentEvent) = sync()

                private fun sync() {
                    rangeDraft = rangeBox.editor.item?.toString()
                }
            },
        )
        rangeBox.editor.addActionListener { submit() }
        return JPanel(FlowLayout(FlowLayout.LEFT, scaled(6), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyBottom(8)
            add(metricNote("Range").apply { font = smallFont() })
            add(rangeBox)
            add(
                PillButton(
                    "Analyze",
                    name = "trend-analyze",
                    tooltip = "Calculate semantic metrics across commits in the range",
                    primary = true,
                ) { submit() }.apply { font = smallFont() },
            )
        }
    }

    private fun content(
        result: MetricTrendResult,
        width: Int,
        height: Int,
    ): JComponent =
        when (result) {
            MetricTrendResult.Idle ->
                metricNote("Enter a Git commit range such as HEAD~10..HEAD or HEAD~10..main and click Analyze.", "trend-idle")
            is MetricTrendResult.Loading -> {
                val progress = if (result.total > 0) " (${result.done}/${result.total})" else ""
                metricNote("Calculating metrics for ${result.range}$progress…", "trend-loading")
            }
            is MetricTrendResult.Failed ->
                metricNote("Could not calculate metric trend: ${result.message}", "trend-error").apply { foreground = JBColor.RED }
            is MetricTrendResult.Ready ->
                if (result.trend.points.isEmpty()) {
                    metricNote("No commits found in range ${result.trend.range}.", "trend-empty")
                } else {
                    chart?.takeIf { it.trend === result.trend && it.metric == metric }
                        ?: MetricTrendChart(result.trend, metric, width, height, openCommit).also { chart = it }
                }
        }
}

/** The frame of a metric card's [page]: its close button, optional [selector] and [skipped] label above [body]. */
internal fun metricCard(
    page: CanvasTabKey.MetricPage,
    selector: JComponent?,
    skipped: JLabel,
    body: JComponent,
    close: () -> Unit,
): JPanel {
    val header =
        JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(8, 12, 8, 8))
            add(skipped, BorderLayout.CENTER)
            add(
                JPanel(FlowLayout(FlowLayout.LEFT, scaled(4), 0)).apply {
                    isOpaque = false
                    selector?.let(::add)
                    add(
                        InplaceButton(
                            IconButton("Close ${page.label} page", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered),
                        ) { close() }
                            .apply { cursor = Cursor.getDefaultCursor() },
                    )
                },
                BorderLayout.WEST,
            )
        }
    return JPanel(BorderLayout()).apply {
        background = UIUtil.getListBackground()
        border = metricCardBorder()
        add(header, BorderLayout.NORTH)
        add(
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.empty(10, METRIC_CARD_PADDING, 12, METRIC_CARD_PADDING)
                add(body, BorderLayout.CENTER)
            },
            BorderLayout.CENTER,
        )
    }
}

/** The body [ready] makes of counted metrics, or the state of [result] until then; [failure] introduces an error message. */
internal fun semanticBody(
    result: SemanticResult,
    failure: String,
    ready: (SemanticChanges) -> JComponent,
): JComponent =
    when (result) {
        SemanticResult.Counting -> metricNote("Counting…", "semantic-counting")
        is SemanticResult.Failed -> metricNote("$failure: ${result.message}", "semantic-error").apply { foreground = JBColor.RED }
        is SemanticResult.Ready -> ready(result.changes)
    }

/** A pill that selects one of [metrics]; [choose] gets a metric other than [selected]. */
internal fun metricCombo(
    metrics: List<Metric>,
    name: String,
    tooltip: String,
    selected: Metric,
    choose: (Metric) -> Unit,
): JComponent =
    PillComboBox(metrics, name = name, prefix = "Metric").apply {
        font = smallFont()
        renderer = labelListCellRenderer { it.label }
        toolTipText = tooltip
        selectedItem = selected
        var current = selected
        addActionListener {
            (selectedItem as? Metric)?.takeIf { it != current }?.let {
                current = it
                choose(it)
            }
        }
    }

/** How many files of [changes] were not counted, listing them with their reasons in the tooltip. */
internal fun semanticSkippedLabel(changes: SemanticChanges?): JLabel {
    val skipped = changes?.files?.filter { it.skipped != null }.orEmpty()
    return skippedFilesLabel("semantic-skipped", skipped.size) {
        "<html>Not counted:<br>" +
            skipped.take(20).joinToString("<br>") { "${escapeHtml(it.path)} · ${escapeHtml(it.skipped.orEmpty())}" } +
            (if (skipped.size > 20) "<br>… ${skipped.size - 20} more" else "") + "</html>"
    }
}

private fun skippedFilesLabel(
    name: String,
    count: Int,
    tooltip: () -> String,
): JLabel =
    metricNote(if (count == 0) "" else "${filesText(count)} skipped", name).apply {
        font = smallFont()
        horizontalAlignment = SwingConstants.CENTER
        toolTipText = if (count == 0) null else tooltip()
    }

internal fun metricNote(
    text: String,
    name: String? = null,
): JLabel =
    JLabel(text).apply {
        foreground = UIUtil.getContextHelpForeground()
        this.name = name
    }

/** [body] in a borderless scroll pane as high as its content, up to [maxHeight]. */
internal fun metricScrollBody(
    body: JComponent,
    width: Int,
    maxHeight: Int,
): JBScrollPane =
    JBScrollPane(body).apply {
        border = null
        isOpaque = false
        viewport.isOpaque = false
        preferredSize = Dimension(width, minOf(body.preferredSize.height, maxHeight))
        verticalScrollBar.unitIncrement = scaled(16)
        horizontalScrollBar.unitIncrement = scaled(16)
    }

internal fun metricCardBorder() = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1))

internal fun filesText(count: Int) = if (count == 1) "1 file" else "$count files"

private fun escapeHtml(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

private fun scaled(value: Int) = zoomScaled(value, 1.0)

private fun smallFont() = JBFont.small().zoomed(1.0)
