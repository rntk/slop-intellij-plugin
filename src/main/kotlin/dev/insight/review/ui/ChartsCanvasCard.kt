package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.canvas.CanvasSummaryException
import dev.insight.canvas.SymbolSummarySource
import dev.insight.canvas.summarySource
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.model.ReviewSource
import dev.insight.prompts.Prompts
import dev.insight.review.CanvasTabKey
import dev.insight.review.ChartSearchResult
import dev.insight.review.LineChartMetric
import dev.insight.review.OutlineDeclaration
import dev.insight.review.RadarSeries
import dev.insight.review.ReviewLineChart
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummarySnapshot
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.SourceOutlines
import dev.insight.review.SummaryNode
import dev.insight.review.TreeBriefer
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import kotlinx.coroutines.flow.MutableStateFlow
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.KeyboardFocusManager
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities

private val LOG = logger<ChartsCanvasCard>()

/** The scope's folder and file tree and its available summaries. */
internal data class ChartsCard(
    val summarySnapshot: ReviewSummarySnapshot,
    /** The review state's revision; search results of another revision are discarded. */
    val revision: Int = 0,
    /** The chart pages on the canvas; each one is a tab of its own. */
    val pages: Set<CanvasTabKey.ChartPage> = setOf(CanvasTabKey.ChartLines),
    val topics: ReviewTopics? = null,
    val topicSummaries: ReviewSummaries? = null,
    val grouping: ReviewTopics? = null,
    val groupingSummaries: ReviewSummaries? = null,
) {
    val summaries get() = summarySnapshot.summaries
    val tree get() = summarySnapshot.tree
    val connectionSources by lazy {
        tree.files.associate { it.path to it.absolutePath }
    }
}

/** Chart selection and navigation, kept while the page is rebuilt. */
internal class ChartsViewState {
    /** The radar's folder level, 1 being the root's entries; null picks the first level with a few entries. */
    var radarLevel: Int? = null
    var linesPath: String? = null
    var linesPreview: LineChartPreview? = null
    var linesTagsCloud = false
    var linesScroll: Int = 0

    /** Unfolded directories, kept across directory changes. */
    var linesExpanded: Set<String> = emptySet()

    /** The current row; null picks the first. */
    var linesCursor: String? = null

    /** The divider between the chart and its preview, once moved or laid out. */
    var linesDivider: Int? = null

    /** The Tree board's settings, kept across metric changes. */
    val tree = TreeBoardViewState()
    var lineMetric: LineChartMetric? = null
    var radarSymbols = true

    /** Whether the radar spaces its rings logarithmically. */
    var radarLog = false
    var radarSeries: RadarSeries? = null

    /** The search field's text, kept while the page is rebuilt. */
    var searchQuery = ""

    /** The last finished search; its files make the Search tab. */
    var searchResult: ChartSearchResult? = null
    var searchStatus: String? = null
    var searchRunning = false
}

/** The Tree chart pans inside its board and fills the surrounding viewport. */
internal class TreeChartCard : JPanel(BorderLayout())

/**
 * The Charts page: charts that compare how much the folders and files of the review hold. Chart and
 * option changes rebuild only this card, through [refresh].
 */
internal class ChartsCanvasCard(
    private val vocabulary: ReviewVocabulary,
    private val open: (String) -> Unit,
    private val refresh: (CanvasTabKey.ChartPage) -> Unit,
    private val close: ((CanvasTabKey.ChartPage) -> Unit)? = null,
    private val project: Project? = null,
    private val openOnCanvas: ((SummaryNode) -> Unit)? = null,
    private val openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    private val reviewDestinations: () -> Map<ReviewDestination, () -> Unit> = { emptyMap() },
    private val summaryActions: ContextSummaryActions? = null,
    /** Opens a file at a 1-based line; null opens the file. */
    private val openAt: ((String, Int) -> Unit)? = null,
    /** Parses files into declarations when unfolded; null keeps files as leaves. */
    private val outlines: SourceOutlines? = null,
    private val symbolSummaries: SymbolSummaryActions? = null,
    /** Finds files for a query typed above the hierarchy; null hides the search. */
    private val search: ChartSearchActions? = null,
    /** Creates the model client behind Tree one-line briefs; called off the EDT. Null hides the control. */
    private val treeBriefer: ((Prompts) -> TreeBriefer)? = null,
    private val reviewed: ReviewedFiles? = null,
    private val markViewed: ((List<String>, Boolean) -> Unit)? = null,
) : Disposable {
    val view = ChartsViewState()
    private val presentation = ChartsPresentation(view, vocabulary == ReviewVocabulary.DIFF, search != null)
    private val currentCards = mutableMapOf<ChartType, JPanel>()
    private val currentMetricTabs = mutableMapOf<ChartType, JBTabbedPane>()

    /** The charts that had keyboard focus when they were last rebuilt. */
    private val focusedCharts = mutableSetOf<ChartType>()
    private val symbolLoader =
        symbolSummaries?.let { actions ->
            SymbolSummaryLoader(
                actions.scope,
                failureMessage = { (it as? CanvasSummaryException)?.let { failure -> failure.message ?: "The summary failed." } },
                finished = { if (currentCards[ChartType.LINES] != null) rebuildKeepingFocus(ChartType.LINES) },
            )
        }
    private val searchRunner =
        search?.let { actions ->
            ChartSearchRunner(
                presentation,
                actions,
                currentRevision = { chartsContent.value?.revision },
                anyOpen = { currentCards.keys.any { it.tabbed } },
                refresh = { source -> refreshShared(source) { it.tabbed } },
            )
        }
    private val chartsContent = MutableStateFlow<ChartsCard?>(null)
    private val host = AtomsContextHost(openOnCanvas, openOnWall, reviewDestinations, summaryActions)
    private val menus = project?.let { ChartContextMenus(it, host) }
    private val tree =
        TreeChartBuilder(
            project,
            vocabulary,
            view,
            chartsContent,
            host,
            menus,
            open,
            openAt = openAt ?: { path, _ -> open(path) },
            treeBriefer = treeBriefer,
            reviewed = reviewed,
            markViewed = markViewed,
            refresh = { refresh(CanvasTabKey.ChartTree) },
        )
    private val lines =
        LinesChartBuilder(
            project,
            vocabulary,
            presentation,
            host,
            menus,
            open,
            openAt = openAt ?: { path, _ -> open(path) },
            outlines = outlines,
            symbolLoader = symbolLoader,
            symbolAccess = { span, path, text -> span.summarySource(path, text)?.let { symbolSummaries?.access(it) } },
            navigated = { rebuildKeepingFocus(ChartType.LINES) { it == ChartType.CIRCLES } },
            rebuild = { rebuildKeepingFocus(ChartType.LINES) },
            refresh = { refresh(CanvasTabKey.ChartLines) },
        )
    private val radar =
        RadarChartBuilder(view, vocabulary == ReviewVocabulary.CODE, menus, open, refresh = { refresh(CanvasTabKey.ChartRadar) })

    fun refreshViewed() {
        tree.refreshViewed()
    }

    private var renderedRevision = 0

    fun update(content: ChartsCard?) {
        chartsContent.value = content
        val open = content?.pages.orEmpty().mapTo(mutableSetOf()) { it.toChartType() }
        if (ChartType.TREE !in open) {
            tree.close()
        }
        if (ChartType.LINES !in open) {
            lines.close()
        }
        currentCards.keys.retainAll(open)
        currentMetricTabs.keys.retainAll(open)
        focusedCharts.retainAll(open)
    }

    /**
     * Rebuilds the open charts of [source]'s family that satisfy [predicate], or [source] alone when none is open, as in a
     * card built without a canvas.
     */
    private fun refreshShared(
        source: ChartType,
        predicate: (ChartType) -> Boolean,
    ) {
        val open =
            chartsContent.value
                ?.pages
                .orEmpty()
                .filter { predicate(it.toChartType()) }
        if (open.isEmpty()) refresh(source.toTabKey()) else open.forEach(refresh)
    }

    /** The chart [chartType]'s page for [content]; the page's own controls replace the former chart selector. */
    fun card(
        content: ChartsCard,
        chartType: ChartType = ChartType.LINES,
    ): JPanel {
        if (chartType == ChartType.TREE) tree.releasePreviews()
        if (chartType == ChartType.LINES) {
            lines.close()
        }
        val diff = vocabulary == ReviewVocabulary.DIFF
        if (renderedRevision != content.revision) tree.resetSelections()
        renderedRevision = content.revision
        val (_, metrics, metric) = presentation.page(chartType, content.tree.files, content.revision)
        val width = chartsScaled(RadarChartPanel.DEFAULT_WIDTH)
        val inner = width - chartsScaled(2 * CHART_BODY_PADDING + 4) - chartsScaled(16)
        val closeButton =
            close?.let { remove ->
                InplaceButton(
                    IconButton("Remove ${chartType.label(diff).lowercase()}", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered),
                ) { remove(chartType.toTabKey()) }.apply { cursor = Cursor.getDefaultCursor() }
            }
        val card =
            (if (chartType == ChartType.TREE) TreeChartCard() else JPanel(BorderLayout())).apply {
                background = UIUtil.getListBackground()
                if (chartType != ChartType.TREE) {
                    border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1))
                }
            }

        fun hierarchy() = ReviewLineChart(content.tree, metric, outlines, only = presentation.only(metric))

        // The line hierarchy, the tree board and the circles share the metric tabs, the directory and the search.
        fun toolbar(board: TreeBoardPanel? = null) =
            compactToolbar(
                closeButton,
                searchRunner?.let { runner ->
                    chartSearchRow(runner, view, diff, content.tree.files, content.revision, chartType) {
                        refreshShared(chartType) { it.tabbed }
                    }
                },
                board,
            )
        var tabs: JBTabbedPane? = null
        val focusTarget: JComponent =
            when (chartType) {
                ChartType.RADAR -> {
                    val reading = radar.build(content.tree, inner, chartType.hint(diff), closeButton)
                    card.add(reading.header, BorderLayout.NORTH)
                    card.add(chartScroll(reading.body, width), BorderLayout.CENTER)
                    reading.chart
                }
                ChartType.TREE -> {
                    val board = tree.build(content, hierarchy(), width)
                    // The tabs select the metric while the canvas fills the space below the tab strip.
                    val metricTabs = metricTabs(chartType, metrics, metric, null)
                    card.add(
                        JPanel(BorderLayout()).apply {
                            add(toolbar(board), BorderLayout.NORTH)
                            add(metricTabs, BorderLayout.CENTER)
                        },
                        BorderLayout.NORTH,
                    )
                    card.add(board, BorderLayout.CENTER)
                    tabs = metricTabs
                    board
                }
                ChartType.LINES, ChartType.CIRCLES -> {
                    val reading =
                        if (chartType == ChartType.LINES) {
                            lines.build(content, hierarchy(), width) { currentCards[chartType] === card }
                        } else {
                            circleChart(hierarchy(), content.tree, inner).let {
                                ChartReading(chartScroll(chartBody(TABBED_TOP, it), width), it)
                            }
                        }
                    val metricTabs = metricTabs(chartType, metrics, metric, reading.component)
                    card.add(toolbar(), BorderLayout.NORTH)
                    card.add(metricTabs, BorderLayout.CENTER)
                    tabs = metricTabs
                    reading.focusTarget
                }
            }
        currentCards[chartType] = card
        if (tabs != null) currentMetricTabs[chartType] = tabs else currentMetricTabs.remove(chartType)
        if (focusedCharts.remove(chartType)) {
            SwingUtilities.invokeLater { if (currentCards[chartType] === card) focusTarget.requestFocusInWindow() }
        }
        return card
    }

    private fun compactToolbar(
        closeButton: JComponent?,
        search: JComponent?,
        board: TreeBoardPanel?,
    ) = JPanel(GridBagLayout()).apply {
        name = "charts-controls"
        isOpaque = false
        border = JBUI.Borders.empty(3, 4)
        val constraints =
            GridBagConstraints().apply {
                gridy = 0
                fill = GridBagConstraints.HORIZONTAL
                insets = JBUI.insets(0, 4)
            }
        board?.let {
            constraints.weightx = 0.0
            add(it.controls, constraints)
        }
        constraints.weightx = 1.0
        if (search != null) {
            add(search, constraints)
        } else if (board != null || closeButton != null) {
            add(JPanel().apply { isOpaque = false }, constraints)
        }
        closeButton?.let {
            constraints.weightx = 0.0
            add(it, constraints)
        }
        if (componentCount == 0) isVisible = false
    }

    private fun metricTabs(
        chartType: ChartType,
        metrics: List<LineChartMetric>,
        selected: LineChartMetric,
        content: JComponent?,
    ) = JBTabbedPane().apply {
        name = "charts-lines-metric-tabs"
        if (content == null) tabComponentInsets = JBUI.emptyInsets()
        // Lenses vary with the languages in scope; scrolling keeps one row of tabs and the selection in place.
        tabLayoutPolicy = javax.swing.JTabbedPane.SCROLL_TAB_LAYOUT
        accessibleContext.accessibleName = "Chart metric"
        font = chartsFont(JBFont.small())
        metrics.forEachIndexed { index, metric ->
            val (title, tooltip) = chartMetricTabText(metric, view.searchResult)
            val page =
                if (metric == selected && content != null) {
                    content
                } else {
                    JPanel().apply {
                        if (content == null) preferredSize = Dimension()
                    }
                }
            addTab(title, null, page, tooltip)
            // Darcula's scrolling layout can leave JBTabbedPane's custom labels unpainted.
            setTabComponentAt(index, null)
            metric.diffSeries?.let { series ->
                setForegroundAt(index, RadarChartPanel.color(series))
            }
        }
        selectedIndex = metrics.indexOf(selected)
        addChangeListener {
            val restoreFocus = isFocusOwner
            view.lineMetric = metrics[selectedIndex]
            refreshShared(chartType) { it.tabbed }
            if (restoreFocus) {
                val card = currentCards[chartType]
                val tabs = currentMetricTabs[chartType]
                SwingUtilities.invokeLater { if (currentCards[chartType] === card) tabs?.requestFocusInWindow() }
            }
        }
    }

    /** Rebuilds the card, returning keyboard focus to the chart when it had it. */
    private fun rebuildKeepingFocus(
        chartType: ChartType,
        alsoRefresh: (ChartType) -> Boolean = { false },
    ) {
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        if (owner != null && currentCards[chartType]?.let { SwingUtilities.isDescendingFrom(owner, it) } == true) {
            focusedCharts += chartType
        } else {
            focusedCharts -= chartType
        }
        refreshShared(chartType) { it == chartType || alsoRefresh(it) }
    }

    /** The circles of the shown directory; walking into a folder keeps the hierarchy's directory in step. */
    private fun circleChart(
        hierarchy: ReviewLineChart,
        tree: ReviewSummaryTree,
        width: Int,
    ): CircleChartPanel =
        CircleChartPanel(
            hierarchy,
            view.linesPath,
            vocabulary.rootName,
            minOf(width, chartsScaled(MAX_CIRCLES_DIAMETER)),
            navigate = { path ->
                view.linesPath = path
                view.linesScroll = 0
                rebuildKeepingFocus(ChartType.CIRCLES) { it == ChartType.LINES }
            },
            open = open,
            contextMenu = menus?.let { menus -> { entry -> menus.entryMenu(tree, entry, hierarchy.files(hierarchy.root.path)) } },
        )

    override fun dispose() {
        tree.dispose()
        lines.close()
        currentCards.clear()
        currentMetricTabs.clear()
        focusedCharts.clear()
    }
}

/** A chart as its card shows it, and the part of it that takes the keyboard focus. */
internal class ChartReading(
    val component: JComponent,
    val focusTarget: JComponent,
)

/** The context menus of the files and folders a chart shows, with the review's actions of [host]. */
internal class ChartContextMenus(
    private val project: Project,
    private val host: AtomsContextHost,
) {
    fun entryMenu(
        tree: ReviewSummaryTree,
        entry: ReviewLineChart.Entry,
        sources: List<ReviewSource>,
    ): JPopupMenu {
        val node = tree.nodes.firstOrNull { it.path == entry.filePath } ?: tree.root
        return nodeMenu(node, sources, entry.declaration)
    }

    fun nodeMenu(
        node: SummaryNode,
        sources: List<ReviewSource>,
        declaration: OutlineDeclaration? = null,
    ): JPopupMenu =
        JPopupMenu().apply {
            addSummaryContextItem(
                this,
                project,
                node,
                sources,
                host.openOnCanvas,
                host.openOnWall,
                host.reviewDestinations(),
                host.summaryActions,
                declaration,
            )
        }
}

/** The [charts] of a card in one column, [top] below its header or tabs. */
internal fun chartBody(
    top: Int,
    vararg charts: JComponent,
): JPanel =
    JPanel(VerticalLayout(chartsScaled(8))).apply {
        isOpaque = false
        border = JBUI.Borders.empty(top, CHART_BODY_PADDING, 12, CHART_BODY_PADDING)
        charts.forEach(::add)
    }

/** [body] in a scroll pane as tall as it needs, up to a limit; [hasPreview] keeps room for a preview beside it. */
internal fun chartScroll(
    body: JPanel,
    width: Int,
    hasPreview: Boolean = false,
): JBScrollPane =
    JBScrollPane(body).apply {
        border = null
        isOpaque = false
        viewport.isOpaque = false
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
        val minHeight = if (hasPreview) chartsScaled(MIN_PREVIEW_HEIGHT) else 0
        preferredSize = Dimension(width, minOf(maxOf(body.preferredSize.height, minHeight), chartsScaled(MAX_HEIGHT)))
        verticalScrollBar.unitIncrement = chartsScaled(16)
        horizontalScrollBar.unitIncrement = chartsScaled(16)
    }

/** A check box above or beside a chart that passes its new state to [changed]. */
internal fun chartCheckBox(
    text: String,
    name: String,
    selected: Boolean,
    tooltip: String,
    changed: (Boolean) -> Unit,
) = PillCheckBox(text, name, tooltip, selected).apply {
    font = chartsFont(JBFont.small())
    addActionListener { changed(isSelected) }
}

private const val CHART_BODY_PADDING = 12
private const val MIN_PREVIEW_HEIGHT = 560
private const val MAX_HEIGHT = 820

/** The space above a chart under the metric tabs. */
internal const val TABBED_TOP = 4
internal const val MAX_CIRCLES_DIAMETER = 680

/** The scale of the charts and their controls; the Tree board zooms on its own. */
internal const val CHARTS_ZOOM = 1.0

internal fun chartsScaled(value: Int) = zoomScaled(value, CHARTS_ZOOM)

internal fun chartsFont(font: Font) = font.zoomed(CHARTS_ZOOM)

private fun SymbolSummaryActions.access(source: SymbolSummarySource) =
    object : SymbolSummaryAccess {
        override val key get() = source.key
        override val path get() = source.path
        override val checked get() = cache.checked(source.key)
        override val remembered get() = cache.peek(source.key)

        override suspend fun read() {
            cache.read(source.key)
        }

        override suspend fun summarize() {
            cache.summarize(source, complete)
        }
    }
