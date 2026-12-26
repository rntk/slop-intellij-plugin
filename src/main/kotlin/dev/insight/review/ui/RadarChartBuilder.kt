package dev.insight.review.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.model.SummaryKind
import dev.insight.review.RadarChart
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.summaryRadar
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

/** The radar with its status line and its own controls above it. */
internal class RadarReading(
    val header: JComponent,
    val body: JPanel,
    val chart: RadarChartPanel,
)

/** Builds the Radar chart, which has its own controls instead of the metric tabs. */
internal class RadarChartBuilder(
    private val view: ChartsViewState,
    /** Whether the radar can compare declarations instead of lines. */
    private val offersSymbols: Boolean,
    private val menus: ChartContextMenus?,
    private val open: (String) -> Unit,
    private val refresh: () -> Unit,
) {
    /** The radar of [tree], [width] wide; [hint] says what it compares. */
    fun build(
        tree: ReviewSummaryTree,
        width: Int,
        hint: String,
        closeButton: JComponent?,
    ): RadarReading {
        val chart = summaryRadar(tree, view.radarLevel, view.radarSymbols)
        val status =
            JLabel(radarStatus(chart, view.radarSeries)).apply {
                name = "charts-radar-status"
                font = chartsFont(JBFont.small())
                foreground = UIUtil.getContextHelpForeground()
            }
        val nodes =
            tree.nodes
                .filter { it.kind == SummaryKind.FILE || it.kind == SummaryKind.DIRECTORY }
                .associateBy { "node:${it.identity}" }
        val panel =
            RadarChartPanel(
                chart,
                width,
                CHARTS_ZOOM,
                view.radarLog,
                open,
                view.radarSeries,
                axisMenu = menus?.let { menus -> { axis -> nodes[axis.identity]?.let { menus.nodeMenu(it, axis.files) } } },
            ) { selected ->
                view.radarSeries = selected
                status.text = radarStatus(chart, selected)
            }
        return RadarReading(header(chart, hint, closeButton), chartBody(top = 10, status, panel), panel)
    }

    private fun header(
        chart: RadarChart,
        hint: String,
        closeButton: JComponent?,
    ) = JPanel(BorderLayout(chartsScaled(8), 0)).apply {
        name = "charts-controls"
        isOpaque = false
        border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(8, 12, 8, 8))
        add(options(chart, closeButton), BorderLayout.WEST)
        add(
            JLabel("Radar").apply {
                font = chartsFont(JBFont.small())
                foreground = UIUtil.getContextHelpForeground()
                toolTipText = hint
            },
            BorderLayout.CENTER,
        )
    }

    private fun options(
        chart: RadarChart,
        closeButton: JComponent?,
    ) = pillToolbarRow(
        listOfNotNull(if (chart.levels > 1) radarLevels(chart) else null),
        listOfNotNull(
            if (offersSymbols) {
                chartCheckBox(
                    "Symbols",
                    "charts-radar-symbols",
                    view.radarSymbols,
                    "Compare PSI declarations (including constructors) and comment blocks; uncheck to compare lines",
                ) {
                    view.radarSymbols = it
                    refresh()
                }
            } else {
                null
            },
            chartCheckBox(
                "Log scale",
                "charts-radar-log",
                view.radarLog,
                "Space the rings logarithmically, so small folders stay visible beside a large one",
            ) {
                view.radarLog = it
                refresh()
            },
        ),
        listOfNotNull(closeButton),
    )

    /** The radar's folder level: 1 compares the root's entries, the last compares every file. */
    private fun radarLevels(chart: RadarChart): JComponent =
        PillComboBox(
            (1..chart.levels).map {
                if (it ==
                    chart.levels
                ) {
                    "Files"
                } else {
                    "$it"
                }
            },
            name = "charts-radar-level-selector",
            prefix = "Level",
            tooltip = "Compare the folders at this level (the root's entries are level 1); Files compares every file",
        ).apply {
            font = chartsFont(JBFont.small())
            accessibleContext.accessibleName = "Level"
            selectedIndex = chart.level - 1
            addActionListener {
                view.radarLevel = selectedIndex + 1
                refresh()
            }
        }
}
