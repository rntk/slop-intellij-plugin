package dev.insight.review.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.callgraph.DeclarationSpan
import dev.insight.core.ProjectPaths
import dev.insight.review.ReviewLineChart
import dev.insight.review.ReviewVocabulary
import dev.insight.review.SourceOutlines
import dev.insight.review.SummaryNode
import kotlinx.coroutines.flow.first
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities

/**
 * Builds the line hierarchy with the preview beside it, and owns that preview: the source, the summary or the smaller chart
 * of the selected entry. The preview lasts until the next build or [close].
 */
internal class LinesChartBuilder(
    private val project: Project?,
    private val vocabulary: ReviewVocabulary,
    private val presentation: ChartsPresentation,
    private val host: AtomsContextHost,
    private val menus: ChartContextMenus?,
    private val open: (String) -> Unit,
    private val openAt: (String, Int) -> Unit,
    private val outlines: SourceOutlines?,
    /** Loads declaration summaries; null offers none. */
    private val symbolLoader: SymbolSummaryLoader?,
    /** The summary of a declaration in the file at a project-relative path with the given text, if it has one. */
    private val symbolAccess: (DeclarationSpan, String, String) -> SymbolSummaryAccess?,
    /** Another directory is shown: rebuilds this chart and those that share the directory. */
    private val navigated: () -> Unit,
    /** Rebuilds this chart, keeping its keyboard focus. */
    private val rebuild: () -> Unit,
    private val refresh: () -> Unit,
) {
    private val view get() = presentation.view
    private var preview: HierarchyPreviewPanel? = null

    fun close() {
        preview?.let(Disposer::dispose)
        preview = null
        symbolLoader?.hide()
    }

    /** The chart of [hierarchy], [width] wide, and its preview; [shown] tells whether its card is still the current one. */
    fun build(
        content: ChartsCard,
        hierarchy: ReviewLineChart,
        width: Int,
        shown: () -> Boolean,
    ): ChartReading {
        val activePreview = presentation.preview(hierarchy)
        val lineChart =
            LineChartPanel(
                hierarchy,
                view.linesPath,
                vocabulary.rootName,
                { path ->
                    view.linesPath = path
                    view.linesScroll = 0
                    navigated()
                },
                open,
                // Search rows offer only the matching files, never the hidden ones of the same folder.
                contextMenu =
                    menus?.let { menus ->
                        { entry -> menus.entryMenu(content.tree, entry, hierarchy.files(hierarchy.root.path)) }
                    },
                preview = activePreview,
                togglePreview = { selection ->
                    presentation.togglePreview(selection)
                    rebuild()
                },
                expanded = view.linesExpanded,
                expansionChanged = { view.linesExpanded = it },
                cursorPath = view.linesCursor,
                cursorChanged = { view.linesCursor = it },
                openAt = openAt,
                loadOutline = outlines?.let { provider -> { file, done -> provider.load(file, done) } },
                canSummarizeDeclaration = { symbolLoader != null && it.summarySpan != null },
            )
        val declaration = lineChart.previewDeclaration()
        val previewFiles =
            lineChart.previewFiles() +
                listOfNotNull(declaration?.first?.takeIf { activePreview?.kind == LineChartPreviewKind.SOURCE })
        val summary =
            activePreview?.takeIf { it.kind == LineChartPreviewKind.SUMMARY }?.let { selection ->
                if (declaration != null) {
                    val (file, symbol) = declaration
                    val path = project?.let { ProjectPaths.relative(it, file.absolutePath) } ?: file.path
                    val source = file.text?.let { symbol.summarySpan?.let { span -> symbolAccess(span, path, it) } }
                    if (source != null && symbolLoader != null) {
                        symbolSummaryPreview(source, "${symbol.name} · ${file.path}:${symbol.lines.first}", symbolLoader)
                    } else {
                        null
                    }
                } else {
                    content.tree.scopeNode(selection.path)?.let { summaryPreview(it, content) }
                }
            }
        val scopedChart =
            activePreview?.let { selection ->
                when (selection.kind) {
                    LineChartPreviewKind.CIRCLES, LineChartPreviewKind.RADAR ->
                        hierarchy.entry(selection.path)?.let { entry ->
                            scopedChartPreview(
                                hierarchy,
                                entry,
                                selection.kind,
                                chartsScaled(MAX_CIRCLES_DIAMETER),
                                CHARTS_ZOOM,
                                view.radarLog,
                                open,
                                contextMenu =
                                    menus?.let { menus ->
                                        { picked ->
                                            menus.entryMenu(content.tree, picked, hierarchy.files(picked.path))
                                        }
                                    },
                            )
                        }
                    else -> null
                }
            }
        val detail = summary ?: scopedChart
        val bodyScroll =
            chartScroll(chartBody(TABBED_TOP, lineChart), width, hasPreview = previewFiles.isNotEmpty() || detail != null).apply {
                val restore = view.linesScroll
                verticalScrollBar.addAdjustmentListener { if (shown()) view.linesScroll = it.value }
                SwingUtilities.invokeLater {
                    if (shown()) verticalScrollBar.value = restore
                }
            }
        val hint = "Use the icons on a file or directory to open a preview."
        val panel =
            HierarchyPreviewPanel(
                bodyScroll,
                project,
                hint,
                detail = detail,
                dividerLocation = view.linesDivider,
                rememberDivider = { if (shown()) view.linesDivider = it },
                contextHost = host,
            ).also {
                if (activePreview?.kind == LineChartPreviewKind.SOURCE && declaration != null) {
                    it.showLines(declaration.first, declaration.second.lines, declaration.second.name)
                } else if (detail == null) {
                    it.showFiles(previewFiles)
                }
                preview = it
            }
        return ChartReading(panel, lineChart)
    }

    private fun summaryPreview(
        node: SummaryNode,
        content: ChartsCard,
    ) = JPanel(BorderLayout()).apply {
        val reading = content.summarySnapshot.reading
        val summary = reading.text(node.id)
        name = "charts-lines-summary:${node.path}"
        background = UIUtil.getListBackground()
        add(
            JPanel(BorderLayout(chartsScaled(8), 0)).apply {
                isOpaque = false
                border = JBUI.Borders.empty(8)
                add(
                    JLabel(node.location).apply {
                        font = JBFont.label().asBold()
                        toolTipText = node.location
                    },
                    BorderLayout.CENTER,
                )
                if (summary != null) {
                    add(
                        chartCheckBox(
                            "Tags cloud",
                            "charts-lines-tags-cloud",
                            view.linesTagsCloud,
                            "Size summary words by their importance in the child summaries or file source",
                        ) {
                            view.linesTagsCloud = it
                            refresh()
                        },
                        BorderLayout.EAST,
                    )
                } else {
                    summaryEntryFill(content.summarySnapshot, node, host.summaryActions)?.let { fill ->
                        add(
                            PillButton(
                                fill.label,
                                "charts-lines-generate-summary",
                                "Generate a summary for ${node.location}",
                                primary = true,
                            ) { fill.run() }.apply {
                                font = chartsFont(JBFont.small())
                                isEnabled = fill.enabled
                            },
                            BorderLayout.EAST,
                        )
                    }
                }
            },
            BorderLayout.NORTH,
        )
        val weights = if (summary != null && view.linesTagsCloud) SummaryWordWeights(reading)[node.id] else emptyMap()
        add(summaryBody(summary, "No summary available yet.", weights), BorderLayout.CENTER)
    }

    private fun symbolSummaryPreview(
        symbol: SymbolSummaryAccess,
        location: String,
        loader: SymbolSummaryLoader,
    ): JPanel {
        val state = loader.show(symbol)
        val summary = state.summary
        return JPanel(BorderLayout()).apply {
            name = "charts-lines-symbol-summary"
            background = UIUtil.getListBackground()
            add(
                JPanel(BorderLayout(chartsScaled(8), 0)).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(8)
                    add(
                        JLabel(location).apply {
                            font = JBFont.label().asBold()
                            toolTipText = location
                        },
                        BorderLayout.CENTER,
                    )
                    if (summary ==
                        null
                    ) {
                        add(
                            PillButton(
                                if (state.failed) "Retry" else "Summarize",
                                "charts-lines-generate-symbol-summary",
                                primary = !state.failed,
                            ) {
                                loader.summarize(symbol)
                                rebuild()
                            }.apply {
                                font = chartsFont(JBFont.small())
                                isEnabled = !state.pending
                            },
                            BorderLayout.EAST,
                        )
                    }
                },
                BorderLayout.NORTH,
            )
            add(summaryBody(summary, state.status), BorderLayout.CENTER)
        }
    }

    private fun summaryBody(
        summary: String?,
        status: String,
        weights: Map<String, Double> = emptyMap(),
    ): JComponent {
        val text =
            WrappedSummaryText(
                summary ?: status,
                chartsScaled(240),
                JBFont.label().forSummaryText(),
                weights,
                breakLongWords = true,
            ).apply {
                name = "charts-lines-summary-text"
                border = JBUI.Borders.empty(0, 8, 8, 8)
                foreground = if (summary == null) UIUtil.getContextHelpForeground() else UIUtil.getLabelForeground()
            }
        return JBScrollPane(text).apply {
            border = null
            isOpaque = false
            viewport.isOpaque = false
            viewport.addChangeListener {
                val width = viewport.extentSize.width
                if (width > 0) text.wrapAt(width)
            }
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBar.unitIncrement = chartsScaled(16)
        }
    }
}
