package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.util.Disposer
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.canvas.CanvasSummaryException
import dev.insight.canvas.SymbolSummarySource
import dev.insight.canvas.summarySource
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.context.showContextPicker
import dev.insight.core.ProjectPaths
import dev.insight.core.withFractionProgress
import dev.insight.linkedtext.SummaryTextLinkContext
import dev.insight.linkedtext.summaryTextNavigator
import dev.insight.model.ReviewSource
import dev.insight.model.SummaryKind
import dev.insight.review.CanvasTabKey
import dev.insight.review.ChartSearchResult
import dev.insight.review.LineChartMetric
import dev.insight.review.OutlineDeclaration
import dev.insight.review.RadarChart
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
import dev.insight.review.TreeBriefs
import dev.insight.review.TreeConnectionSite
import dev.insight.review.TreeFileConnectionIndex
import dev.insight.review.TreeRailMode
import dev.insight.review.buildTreeRailModel
import dev.insight.review.oneLineBrief
import dev.insight.review.summaryRadar
import dev.insight.ui.uiCoroutineScope
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.KeyboardFocusManager
import java.awt.Point
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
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

    /** Collapsed directories in the Tree board, kept across metric changes. */
    var treeCollapsed: Set<String> = emptySet()
    var treeShowOnlyUnviewed = false

    /** File summaries expanded inline in the Tree board, kept across metric changes. */
    var treeExpandedSummaries: Set<String> = emptySet()

    /** Whether all available file summaries are shown in the Tree board. */
    var treeShowAllSummaries: Boolean = false

    /** The active row path in the Tree board. */
    var treeCursor: String? = ""
    var treeZoom: Double = 1.0

    /** The Tree board's horizontal pan, or null before it is first shown so the board leaves room for its summary. */
    var treePanX: Double? = null
    var treePanY: Double = 0.0
    var treeRailMode: TreeRailMode? = null
    var treeRailLevel: Int? = null
    var treeSelectedRailKey: String? = null
    var treeShowRail: Boolean = true

    /** Whether the Tree's floating source or diff preview follows the hovered or active row. */
    var treeSourcePreview: Boolean = false

    /** The Tree row whose preview is pinned open. */
    var treePinnedPreview: String? = null

    /** The preview's width once the reader resized it. */
    var treePreviewWidth: Int? = null

    /** Custom canvas-relative position of the Tree's floating summary card, or null for the default left-of-tree placement. */
    var treeSummaryPosition: Point? = null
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
    private val treeBriefer: (() -> TreeBriefer)? = null,
    private val reviewed: ReviewedFiles? = null,
    private val markViewed: ((List<String>, Boolean) -> Unit)? = null,
) : Disposable {
    val view = ChartsViewState()
    private val presentation = ChartsPresentation(view, vocabulary == ReviewVocabulary.DIFF, search != null)
    private val zoom = 1.0
    private var preview: HierarchyPreviewPanel? = null
    private val currentCards = mutableMapOf<ChartType, JPanel>()
    private val currentMetricTabs = mutableMapOf<ChartType, JBTabbedPane>()

    /** The charts that had keyboard focus when they were last rebuilt. */
    private val focusedCharts = mutableSetOf<ChartType>()
    private var activeSymbolKey: String? = null
    private val pendingSymbols = mutableSetOf<String>()
    private val symbolErrors = mutableMapOf<String, String>()
    private val treeScope = lazy { uiCoroutineScope(project) }
    private val treeConnectionScope by treeScope
    private var treeConnectionIndex: TreeFileConnectionIndex? = null
    private val treeLinksLazy =
        lazy {
            TreeLinkCoordinator(
                treeConnectionScope,
                treeLinkDisplay,
                treeBriefer?.let(::treeLinkWriter),
                ::fileSummaryBrief,
                ::treeBriefProgress,
            )
        }

    /** Link resolution, focus and briefs, kept while the page is rebuilt; created when the Tree first needs it. */
    private val treeLinks by treeLinksLazy
    private val chartsContent = MutableStateFlow<ChartsCard?>(null)
    private var currentTreeBoard: TreeBoardPanel? = null

    fun refreshViewed() {
        currentTreeBoard?.refreshViewed()
    }

    private var renderedRevision = 0

    fun update(content: ChartsCard?) {
        chartsContent.value = content
        val open = content?.pages.orEmpty().mapTo(mutableSetOf()) { it.toChartType() }
        if (ChartType.TREE !in open) {
            resetTreeConnections()
            currentTreeBoard?.releasePreviews()
            currentTreeBoard = null
        }
        if (ChartType.LINES !in open) {
            preview?.let(Disposer::dispose)
            preview = null
            activeSymbolKey = null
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
        if (chartType == ChartType.TREE) currentTreeBoard?.releasePreviews()
        if (chartType == ChartType.LINES) {
            preview?.let(Disposer::dispose)
            preview = null
            activeSymbolKey = null
        }
        val diff = vocabulary == ReviewVocabulary.DIFF
        if (renderedRevision != content.revision) resetTreeSelections()
        renderedRevision = content.revision
        val (_, metrics, metric) = presentation.page(chartType, content.tree.files, content.revision)
        val radar = chartType == ChartType.RADAR
        val circles = chartType == ChartType.CIRCLES
        val tree = chartType == ChartType.TREE
        // The line hierarchy, the tree board and the circles share the metric tabs, the directory and the search.
        val tabbed = chartType.tabbed
        val lines = chartType == ChartType.LINES
        val chart by lazy { summaryRadar(content.tree, view.radarLevel, view.radarSymbols) }
        val width = scaled(RadarChartPanel.DEFAULT_WIDTH)
        val closeButton =
            close?.let { remove ->
                InplaceButton(
                    IconButton("Remove ${chartType.label(diff).lowercase()}", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered),
                ) { remove(chartType.toTabKey()) }.apply { cursor = Cursor.getDefaultCursor() }
            }
        val chartOptions =
            pillToolbarRow(
                listOfNotNull(if (radar && chart.levels > 1) radarLevels(chart) else null),
                listOfNotNull(
                    if (radar && vocabulary == ReviewVocabulary.CODE) {
                        checkBox(
                            "Symbols",
                            "charts-radar-symbols",
                            view.radarSymbols,
                            "Compare PSI declarations (including constructors) and comment blocks; uncheck to compare lines",
                            chartType,
                        ) {
                            view.radarSymbols = it
                        }
                    } else {
                        null
                    },
                    if (radar) {
                        checkBox(
                            "Log scale",
                            "charts-radar-log",
                            view.radarLog,
                            "Space the rings logarithmically, so small folders stay visible beside a large one",
                            chartType,
                        ) { view.radarLog = it }
                    } else {
                        null
                    },
                ),
                listOfNotNull(closeButton),
            )
        val inner = width - scaled(2 * PADDING + 4) - scaled(16)
        val hierarchy =
            if (tabbed) {
                ReviewLineChart(
                    content.tree,
                    metric,
                    outlines,
                    only = presentation.only(metric),
                )
            } else {
                null
            }
        val activePreview = hierarchy?.takeIf { lines }?.let(presentation::preview)
        val lineChart =
            if (hierarchy != null && lines) {
                LineChartPanel(
                    hierarchy,
                    view.linesPath,
                    vocabulary.rootName,
                    { path ->
                        view.linesPath = path
                        view.linesScroll = 0
                        rebuildKeepingFocus(chartType) { it == ChartType.CIRCLES }
                    },
                    open,
                    // Search rows offer only the matching files, never the hidden ones of the same folder.
                    contextMenu = project?.let { { entry -> contextMenu(content.tree, entry, hierarchy.files(hierarchy.root.path)) } },
                    preview = activePreview,
                    togglePreview = { selection ->
                        presentation.togglePreview(selection)
                        rebuildKeepingFocus(chartType)
                    },
                    expanded = view.linesExpanded,
                    expansionChanged = { view.linesExpanded = it },
                    cursorPath = view.linesCursor,
                    cursorChanged = { view.linesCursor = it },
                    openAt = openAt ?: { path, _ -> open(path) },
                    loadOutline = outlines?.let { provider -> { file, done -> provider.load(file, done) } },
                    canSummarizeDeclaration = { symbolSummaries != null && it.summarySpan != null },
                )
            } else {
                null
            }
        val circleChart = if (hierarchy != null && circles) circleChart(hierarchy, content.tree, inner, chartType) else null
        if (project != null && tree) {
            val sources = content.connectionSources
            if (treeConnectionIndex?.matchesSources(sources) == false) resetTreeConnections()
            if (treeConnectionIndex == null) {
                treeConnectionIndex = TreeFileConnectionIndex(project, sources, treeConnectionScope)
            }
        }
        val fileSummaries = if (tree) content.summarySnapshot.fileTexts else emptyMap()
        val nodeSummaries = if (tree) content.summarySnapshot.nodeTexts else emptyMap()
        val treeContextSources =
            if (tree) {
                content.tree.files
            } else {
                emptyList()
            }
        val treeScopeFiles = treeContextSources.map { it.path }
        val expandedSummaries =
            if (view.treeShowAllSummaries) {
                fileSummaries.keys.toSet()
            } else {
                view.treeExpandedSummaries.intersect(fileSummaries.keys)
            }
        if (tree) view.treeExpandedSummaries = expandedSummaries
        val hasTopics = content.topics?.labels?.isNotEmpty() == true
        val hasGrouping = diff && content.grouping?.labels?.isNotEmpty() == true
        val activeRailMode =
            if (!diff) {
                TreeRailMode.TOPICS
            } else {
                view.treeRailMode ?: if (hasTopics) {
                    TreeRailMode.TOPICS
                } else if (hasGrouping) {
                    TreeRailMode.GROUPING
                } else {
                    TreeRailMode.TOPICS
                }
            }
        val railModel =
            if (hierarchy != null && tree) {
                val (activeTopics, activeTopicSummaries) =
                    if (activeRailMode == TreeRailMode.GROUPING) {
                        content.grouping to content.groupingSummaries
                    } else {
                        content.topics to content.topicSummaries
                    }
                val chartFiles = hierarchy.files(hierarchy.root.path).mapTo(LinkedHashSet()) { it.path }
                buildTreeRailModel(activeRailMode, activeTopics, activeTopicSummaries, content.summaries, chartFiles, view.treeRailLevel)
            } else {
                null
            }
        val summaryFileItems: ((String, IntRange?) -> List<JMenuItem>)? =
            if (diff) {
                { path, _ ->
                    val target = matchingReviewSource(treeContextSources, path, null)
                    if (target == null) {
                        emptyList()
                    } else {
                        listOf(
                            JMenuItem("Open diff").apply {
                                name = "summary-link-action:OpenDiff"
                                toolTipText = "Open the diff of ${target.path} in this review"
                                addActionListener { open(target.path) }
                            },
                        )
                    }
                }
            } else {
                null
            }
        val treeBoard =
            if (hierarchy != null && tree) {
                TreeBoardPanel(
                    hierarchy,
                    vocabulary.rootName,
                    open,
                    contextMenu = project?.let { { entry -> contextMenu(content.tree, entry, hierarchy.files(entry.path)) } },
                    reviewed = reviewed,
                    markViewed = markViewed,
                    initialShowOnlyUnviewed = view.treeShowOnlyUnviewed,
                    showOnlyUnviewedChanged = { view.treeShowOnlyUnviewed = it },
                    collapsed = view.treeCollapsed,
                    collapsedChanged = { view.treeCollapsed = it },
                    cursorPath = view.treeCursor,
                    cursorChanged = { view.treeCursor = it },
                    initialZoom = view.treeZoom,
                    initialPanX = view.treePanX,
                    initialPanY = view.treePanY,
                    viewportChanged = { z, px, py ->
                        view.treeZoom = z
                        view.treePanX = px
                        view.treePanY = py
                    },
                    openConnection =
                        project?.let { ownerProject ->
                            { from, to, site, point ->
                                val source = hierarchy.source(from)
                                val target = hierarchy.source(to)
                                if (source != null && target != null) {
                                    val pick = treeConnectionPick(source, target, site, reviewDestinations(), openOnWall)
                                    showContextPicker(ownerProject, pick, point.component, point)
                                }
                            }
                        },
                    openAt = openAt ?: { path, _ -> open(path) },
                    project = project,
                    connectionBriefing = treeLinks.connectionBriefing(),
                    toggleConnections = treeConnectionIndex?.let { index -> { path -> treeLinks.toggleConnections(index::links, path) } },
                    toggleBriefs =
                        treeConnectionIndex?.takeIf { treeLinks.canBrief }?.let { index ->
                            { path -> treeLinks.toggleBriefs(index::links, path) }
                        },
                    fileSummaries = fileSummaries,
                    expandedSummaries = expandedSummaries,
                    expandedSummariesChanged = { paths, allShown ->
                        view.treeExpandedSummaries = paths
                        view.treeShowAllSummaries = allShown
                    },
                    diffMode = diff,
                    summaryLinkNavigator =
                        project?.let { ownerProject ->
                            { filePath ->
                                summaryTextNavigator(
                                    ownerProject,
                                    filePath,
                                    listOf(filePath),
                                    treeScopeFiles,
                                    diff,
                                ) { link, path, absolutePath ->
                                    captureReportLinkContextPick(
                                        ownerProject,
                                        link.kind,
                                        path,
                                        link.lines,
                                        treeContextSources,
                                        content.tree,
                                        reviewDestinations(),
                                        summaryActions,
                                        openOnWall,
                                        openOnCanvas,
                                        absolutePath,
                                    )
                                }
                            }
                        },
                    summaryFileMenuItems = summaryFileItems,
                    nodeSummaries = nodeSummaries,
                    railModel = railModel,
                    allowGroupingRail = diff,
                    railMode = activeRailMode,
                    railModeChanged = { mode ->
                        view.treeRailMode = mode
                        view.treeSelectedRailKey = null
                        refresh(CanvasTabKey.ChartTree)
                    },
                    railLevel = view.treeRailLevel,
                    railLevelChanged = { level ->
                        view.treeRailLevel = level
                        refresh(CanvasTabKey.ChartTree)
                    },
                    initialSelectedRailKey = view.treeSelectedRailKey,
                    selectedRailKeyChanged = { view.treeSelectedRailKey = it },
                    initialRailVisible = view.treeShowRail,
                    railVisibleChanged = { view.treeShowRail = it },
                    showEmptyRail = diff && (hasTopics || hasGrouping),
                    summaryLinkContext =
                        project?.let { ownerProject ->
                            { sourcePath, entryFiles ->
                                val nav =
                                    summaryTextNavigator(
                                        ownerProject,
                                        sourcePath,
                                        entryFiles,
                                        treeScopeFiles,
                                        diff,
                                    ) { link, path, absolutePath ->
                                        captureReportLinkContextPick(
                                            ownerProject,
                                            link.kind,
                                            path,
                                            link.lines,
                                            treeContextSources,
                                            content.tree,
                                            reviewDestinations(),
                                            summaryActions,
                                            openOnWall,
                                            openOnCanvas,
                                            absolutePath,
                                        )
                                    }
                                SummaryTextLinkContext(
                                    navigator = nav,
                                    captureSelectionPick =
                                        reviewSelectionPick(ownerProject, reviewDestinations, treeContextSources, openOnWall),
                                    fileItems = summaryFileItems ?: { _, _ -> emptyList() },
                                )
                            }
                        },
                    initialFocusSelection = treeLinks.focusSelection,
                    toggleFocus =
                        treeConnectionIndex?.let { index ->
                            {
                                path,
                                directory,
                                ->
                                treeLinks.toggleFocus(index::links, path, directory, hierarchy.files(path).map { it.path })
                            }
                        },
                    clearFocus = { treeLinks.clearFocus() },
                    railContextMenu =
                        project?.let {
                            { card, point ->
                                JPopupMenu().apply {
                                    addTreeRailCardContextItem(
                                        this,
                                        project,
                                        card,
                                        hierarchy.files(hierarchy.root.path),
                                        content.tree,
                                        openOnCanvas,
                                        openOnWall,
                                        reviewDestinations(),
                                        summaryActions,
                                        point,
                                    )
                                }
                            }
                        },
                    sourcePreview = view.treeSourcePreview,
                    sourcePreviewChanged = { view.treeSourcePreview = it },
                    initialPinnedPreview = view.treePinnedPreview,
                    pinnedPreviewChanged = { view.treePinnedPreview = it },
                    previewWidth = view.treePreviewWidth,
                    previewWidthChanged = { view.treePreviewWidth = it },
                    initialSummaryPosition = view.treeSummaryPosition,
                    summaryPositionChanged = { view.treeSummaryPosition = it },
                    contextHost = chartsContextHost(),
                ).apply {
                    preferredSize = Dimension(width, scaled(BOARD_HEIGHT))
                    connectionSelection = treeLinks.connectionSelection
                    briefs = treeLinks.briefs
                }
            } else {
                null
            }
        if (tree) currentTreeBoard = treeBoard
        val body =
            JPanel(VerticalLayout(scaled(8))).apply {
                isOpaque = false
                border = JBUI.Borders.empty(if (tabbed) 4 else 10, PADDING, 12, PADDING)
                if (lineChart != null) {
                    add(lineChart)
                } else if (circleChart != null) {
                    add(circleChart)
                } else {
                    val status =
                        JLabel(radarStatus(chart, view.radarSeries)).apply {
                            name = "charts-radar-status"
                            font = scaledFont(JBFont.small())
                            foreground = UIUtil.getContextHelpForeground()
                        }
                    add(status)
                    val nodes =
                        content.tree.nodes
                            .filter { it.kind == SummaryKind.FILE || it.kind == SummaryKind.DIRECTORY }
                            .associateBy { "node:${it.identity}" }
                    add(
                        RadarChartPanel(
                            chart,
                            inner,
                            zoom,
                            view.radarLog,
                            open,
                            view.radarSeries,
                            axisMenu = project?.let { { axis -> nodes[axis.identity]?.let { contextMenu(it, axis.files) } } },
                        ) { selected ->
                            view.radarSeries = selected
                            status.text = radarStatus(chart, selected)
                        },
                    )
                }
            }
        val card =
            (if (treeBoard != null) TreeChartCard() else JPanel(BorderLayout())).apply {
                background = UIUtil.getListBackground()
                if (treeBoard == null) {
                    border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1))
                }
            }
        val declaration = lineChart?.previewDeclaration()
        val previewFiles =
            lineChart?.previewFiles().orEmpty() +
                listOfNotNull(declaration?.first?.takeIf { activePreview?.kind == LineChartPreviewKind.SOURCE })
        val summary =
            activePreview?.takeIf { it.kind == LineChartPreviewKind.SUMMARY }?.let { selection ->
                if (declaration != null) {
                    val (file, symbol) = declaration
                    val path = project?.let { ProjectPaths.relative(it, file.absolutePath) } ?: file.path
                    val source = file.text?.let { symbol.summarySpan?.summarySource(path, it) }
                    if (source != null && symbolSummaries != null) {
                        symbolSummaryPreview(source, "${symbol.name} · ${file.path}:${symbol.lines.first}", symbolSummaries)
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
                        hierarchy?.let { chart ->
                            chart.entry(selection.path)?.let { entry ->
                                scopedChartPreview(
                                    chart,
                                    entry,
                                    selection.kind,
                                    scaled(MAX_CIRCLES_DIAMETER),
                                    zoom,
                                    view.radarLog,
                                    open,
                                    contextMenu =
                                        project?.let {
                                            { picked ->
                                                contextMenu(content.tree, picked, chart.files(picked.path))
                                            }
                                        },
                                )
                            }
                        }
                    else -> null
                }
            }
        val detail = summary ?: scopedChart
        val bodyScroll =
            JBScrollPane(body).apply {
                border = null
                isOpaque = false
                viewport.isOpaque = false
                horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
                val minHeight = if (previewFiles.isNotEmpty() || detail != null) scaled(MIN_PREVIEW_HEIGHT) else 0
                preferredSize = Dimension(width, minOf(maxOf(body.preferredSize.height, minHeight), scaled(MAX_HEIGHT)))
                verticalScrollBar.unitIncrement = scaled(16)
                horizontalScrollBar.unitIncrement = scaled(16)
                if (lines) {
                    val restore = view.linesScroll
                    verticalScrollBar.addAdjustmentListener { if (currentCards[chartType] === card) view.linesScroll = it.value }
                    SwingUtilities.invokeLater {
                        if (currentCards[chartType] === card) verticalScrollBar.value = restore
                    }
                }
            }
        val readingArea =
            when {
                treeBoard != null -> treeBoard
                lineChart != null -> {
                    val hint = "Use the icons on a file or directory to open a preview."
                    HierarchyPreviewPanel(
                        bodyScroll,
                        project,
                        hint,
                        detail = detail,
                        dividerLocation = view.linesDivider,
                        rememberDivider = { if (currentCards[chartType] === card) view.linesDivider = it },
                        contextHost = chartsContextHost(),
                    ).also {
                        if (activePreview?.kind == LineChartPreviewKind.SOURCE && declaration != null) {
                            it.showLines(declaration.first, declaration.second.lines, declaration.second.name)
                        } else if (detail == null) {
                            it.showFiles(previewFiles)
                        }
                        preview = it
                    }
                }
                else -> bodyScroll
            }
        val searchRow =
            search?.takeIf { tabbed }?.let { actions ->
                searchRow(
                    actions,
                    content.tree.files,
                    content.revision,
                    chartType,
                )
            }
        val header =
            if (tabbed) {
                compactToolbar(closeButton, searchRow, treeBoard)
            } else {
                JPanel(BorderLayout(scaled(8), 0)).apply {
                    name = "charts-controls"
                    isOpaque = false
                    border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(8, 12, 8, 8))
                    add(chartOptions, BorderLayout.WEST)
                    add(
                        JLabel("Radar").apply {
                            font = scaledFont(JBFont.small())
                            foreground = UIUtil.getContextHelpForeground()
                            toolTipText = chartType.hint(diff)
                        },
                        BorderLayout.CENTER,
                    )
                }
            }
        val tabs = if (tabbed) metricTabs(chartType, metrics, metric, readingArea.takeUnless { treeBoard != null }) else null
        if (treeBoard != null && tabs != null) {
            // The tabs select the metric while the canvas fills the space below the tab strip.
            card.add(
                JPanel(BorderLayout()).apply {
                    add(header, BorderLayout.NORTH)
                    add(tabs, BorderLayout.CENTER)
                },
                BorderLayout.NORTH,
            )
            card.add(readingArea, BorderLayout.CENTER)
        } else {
            card.add(header, BorderLayout.NORTH)
            card.add(tabs ?: readingArea, BorderLayout.CENTER)
        }
        currentCards[chartType] = card
        if (tabs != null) currentMetricTabs[chartType] = tabs else currentMetricTabs.remove(chartType)
        val focusTarget: JComponent? =
            lineChart ?: circleChart ?: body.components.filterIsInstance<RadarChartPanel>().firstOrNull() ?: treeBoard
        if (focusTarget != null && focusedCharts.remove(chartType)) {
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

    /** Shows the coordinator's state on the current Tree board. */
    private val treeLinkDisplay =
        object : TreeLinkDisplay {
            override fun showConnections(selection: TreeConnectionSelection?) {
                currentTreeBoard?.connectionSelection = selection
            }

            override fun showFocus(selection: TreeFocusSelection?) {
                currentTreeBoard?.focusSelection = selection
            }

            override fun showBriefs(briefs: TreeBriefs?) {
                currentTreeBoard?.briefs = briefs
            }

            override fun drawn(path: String): Boolean = currentTreeBoard?.board?.let { it.indexOf(path) >= 0 } ?: true

            override fun hideConnectionPreview() {
                currentTreeBoard?.hideConnectionPreview()
            }
        }

    /** Writes briefs with a model client created on first use, off the EDT, from project-relative paths. */
    private fun treeLinkWriter(newBriefer: () -> TreeBriefer): () -> TreeLinkWriter =
        {
            object : TreeLinkWriter {
                val briefer by lazy(newBriefer)

                override suspend fun link(
                    from: String,
                    to: String,
                    site: TreeConnectionSite,
                ): String = withContext(Dispatchers.IO) { briefer.link(projectPath(from), projectPath(to), site) }

                override suspend fun occurrence(
                    from: String,
                    to: String,
                    site: TreeConnectionSite,
                    index: Int,
                ): String = withContext(Dispatchers.IO) { briefer.occurrence(projectPath(from), projectPath(to), site, index) }
            }
        }

    /** Runs a Summarize action under a cancellable background progress when there is a project. */
    private suspend fun treeBriefProgress(
        title: String,
        run: suspend (report: (TreeBriefs) -> Unit) -> Unit,
    ) {
        val owner = project ?: return run {}
        withBackgroundProgress(owner, title) {
            withFractionProgress { report ->
                run { briefs ->
                    report(
                        "Summarized ${briefs.done} of ${briefs.total}",
                        if (briefs.total >
                            0
                        ) {
                            briefs.done.toDouble() / briefs.total
                        } else {
                            null
                        },
                    )
                }
            }
        }
    }

    /** Uses the ordinary review fill so other views receive the full summary, including its source references. */
    private suspend fun fileSummaryBrief(path: String): String? {
        val content = chartsContent.value ?: return null
        content.summarySnapshot.fileTexts[path]?.let { return oneLineBrief(it) }
        val node = content.tree.scopeNode(path, SummaryKind.FILE) ?: return null
        val cancelFill =
            if (node.id in content.summarySnapshot.pendingIds) {
                null
            } else {
                val actions = summaryActions ?: return null
                if (!content.summarySnapshot.canGenerate || !actions.available(path, SummaryKind.FILE)) return null
                actions.generateOwned(path, SummaryKind.FILE)
            }
        val updated =
            try {
                chartsContent.first {
                    it == null ||
                        it.revision != content.revision ||
                        node.id !in it.summarySnapshot.pendingIds ||
                        path in it.summarySnapshot.fileTexts
                }
            } catch (e: CancellationException) {
                cancelFill?.invoke()
                throw e
            }
        if (updated == null || updated.revision != content.revision) return null
        return updated.summarySnapshot.fileTexts[path]?.let { oneLineBrief(it) }
    }

    /** The project-relative path the model's file tools understand for a review [path]. */
    private fun projectPath(path: String): String {
        val absolute = chartsContent.value?.connectionSources?.get(path)
        return if (project != null && !absolute.isNullOrBlank()) ProjectPaths.relative(project, absolute) else path
    }

    private fun resetTreeConnections() {
        treeConnectionIndex?.cancel()
        treeConnectionIndex = null
        resetTreeSelections()
    }

    private fun resetTreeSelections() {
        if (treeLinksLazy.isInitialized()) treeLinks.reset() else currentTreeBoard?.hideConnectionPreview()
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
        font = scaledFont(JBFont.small())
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

    /**
     * A one-line query and Send: the model lists and reads the review's files and names the matching paths. The result
     * becomes a Search tab rather than filtering the current one.
     */
    private fun searchRow(
        actions: ChartSearchActions,
        files: List<ReviewSource>,
        revision: Int,
        chartType: ChartType,
    ): JComponent {
        val status =
            object : JLabel(view.searchStatus.orEmpty()) {
                override fun getPreferredSize(): Dimension =
                    super.getPreferredSize().apply {
                        width = minOf(width, scaled(100))
                    }
            }.apply {
                name = "charts-search-status"
                font = scaledFont(JBFont.small())
                foreground = UIUtil.getContextHelpForeground()
                toolTipText = view.searchStatus
                isVisible = text.isNotEmpty()
            }
        val field =
            JBTextField(view.searchQuery).apply {
                name = "charts-search-field"
                columns = 12
                emptyText.text = chartSearchHint(vocabulary == ReviewVocabulary.DIFF)
                accessibleContext.accessibleName = "Search query"
                isEnabled = !view.searchRunning
                document.addDocumentListener(
                    object : DocumentAdapter() {
                        override fun textChanged(e: javax.swing.event.DocumentEvent) {
                            view.searchQuery = text
                        }
                    },
                )
            }
        val send =
            PillButton(
                if (view.searchRunning) "Searching…" else "Send",
                "charts-search-send",
                "Ask the model which files match; the matches open in a Search tab",
                primary = true,
            ).apply {
                font = scaledFont(JBFont.small())
                isEnabled = !view.searchRunning
            }
        val start = {
            val query = field.text.trim()
            if (query.isNotEmpty() && !view.searchRunning) {
                runSearch(actions, query, files, revision, chartType)
                field.isEnabled = false
                send.isEnabled = false
                send.text = "Searching…"
                status.text = view.searchStatus
                status.toolTipText = view.searchStatus
                status.isVisible = true
            }
        }
        field.addActionListener { start() }
        send.addActionListener { start() }
        return JPanel(BorderLayout(scaled(6), 0)).apply {
            name = "charts-search"
            isOpaque = false
            add(field, BorderLayout.CENTER)
            add(
                JPanel(FlowLayout(FlowLayout.LEFT, scaled(6), 0)).apply {
                    isOpaque = false
                    add(send)
                    add(status)
                    if (view.searchResult != null && !view.searchRunning) {
                        add(
                            InplaceButton(IconButton("Clear search", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered)) {
                                view.searchResult = null
                                view.searchStatus = null
                                refreshShared(chartType) { it.tabbed }
                            }.apply {
                                name = "charts-search-clear"
                                cursor = Cursor.getDefaultCursor()
                            },
                        )
                    }
                },
                BorderLayout.EAST,
            )
        }
    }

    private fun runSearch(
        actions: ChartSearchActions,
        query: String,
        files: List<ReviewSource>,
        revision: Int,
        chartType: ChartType,
    ) {
        if (!actions.scope.isActive) return
        // The review context is captured here on the EDT; the client, which reads the password safe, starts on IO.
        val start =
            try {
                actions.search()
            } catch (e: Exception) {
                if (e is CancellationException || e is ControlFlowException) throw e
                LOG.warn("Could not start the Charts search", e)
                view.searchStatus = "The search could not start. See the IDE log."
                return refreshShared(chartType) { it.tabbed }
            }
        view.searchRunning = true
        view.searchStatus = "Searching…"
        actions.scope.launch {
            try {
                val paths = withContext(Dispatchers.IO) { start().find(query) }
                presentation.searchFinished(query, paths, files, revision, chartsContent.value?.revision)
            } catch (e: Exception) {
                if (e is CancellationException || e is ControlFlowException) throw e
                LOG.warn("Charts search failed", e)
                view.searchStatus = chartSearchFailure(e)
            } finally {
                view.searchRunning = false
                if (isActive && currentCards.keys.any { it.tabbed }) refreshShared(chartType) { it.tabbed }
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
        chartType: ChartType,
    ): CircleChartPanel =
        CircleChartPanel(
            hierarchy,
            view.linesPath,
            vocabulary.rootName,
            minOf(width, scaled(MAX_CIRCLES_DIAMETER)),
            navigate = { path ->
                view.linesPath = path
                view.linesScroll = 0
                rebuildKeepingFocus(chartType) { it == ChartType.LINES }
            },
            open = open,
            contextMenu = project?.let { { entry -> contextMenu(tree, entry, hierarchy.files(hierarchy.root.path)) } },
        )

    private fun summaryPreview(
        node: SummaryNode,
        content: ChartsCard,
    ) = JPanel(BorderLayout()).apply {
        val reading = content.summarySnapshot.reading
        val summary = reading.text(node.id)
        name = "charts-lines-summary:${node.path}"
        background = UIUtil.getListBackground()
        add(
            JPanel(BorderLayout(scaled(8), 0)).apply {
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
                        checkBox(
                            "Tags cloud",
                            "charts-lines-tags-cloud",
                            view.linesTagsCloud,
                            "Size summary words by their importance in the child summaries or file source",
                            ChartType.LINES,
                        ) {
                            view.linesTagsCloud = it
                        },
                        BorderLayout.EAST,
                    )
                } else {
                    summaryEntryFill(content.summarySnapshot, node, summaryActions)?.let { fill ->
                        add(
                            PillButton(
                                fill.label,
                                "charts-lines-generate-summary",
                                "Generate a summary for ${node.location}",
                                primary = true,
                            ) { fill.run() }.apply {
                                font = scaledFont(JBFont.small())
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
        source: SymbolSummarySource,
        location: String,
        actions: SymbolSummaryActions,
    ): JPanel {
        val key = source.key
        activeSymbolKey = key
        val error = symbolErrors[key]
        if (error == null && !actions.cache.checked(key)) runSymbolTask(source, actions, generate = false)
        val summary = actions.cache.peek(key)
        val pending = key in pendingSymbols
        return JPanel(BorderLayout()).apply {
            name = "charts-lines-symbol-summary"
            background = UIUtil.getListBackground()
            add(
                JPanel(BorderLayout(scaled(8), 0)).apply {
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
                                if (error ==
                                    null
                                ) {
                                    "Summarize"
                                } else {
                                    "Retry"
                                },
                                "charts-lines-generate-symbol-summary",
                                primary = error == null,
                            ) {
                                runSymbolTask(source, actions, generate = true)
                                rebuildKeepingFocus(ChartType.LINES)
                            }.apply {
                                font = scaledFont(JBFont.small())
                                isEnabled = !pending
                            },
                            BorderLayout.EAST,
                        )
                    }
                },
                BorderLayout.NORTH,
            )
            val status =
                when {
                    pending && actions.cache.checked(key) -> "Summarizing…"
                    pending -> "Loading summary…"
                    error != null -> error
                    else -> "No summary available yet."
                }
            add(summaryBody(summary, status), BorderLayout.CENTER)
        }
    }

    private fun runSymbolTask(
        source: SymbolSummarySource,
        actions: SymbolSummaryActions,
        generate: Boolean,
    ) {
        val key = source.key
        if (!actions.scope.isActive || !pendingSymbols.add(key)) return
        if (generate) symbolErrors.remove(key)
        actions.scope.launch {
            try {
                withContext(Dispatchers.Default) {
                    if (generate) {
                        actions.cache.summarize(source, actions.complete)
                    } else {
                        actions.cache.read(key)
                    }
                }
            } catch (e: CanvasSummaryException) {
                symbolErrors[key] = e.message ?: "The summary failed."
            } catch (e: Exception) {
                if (e is CancellationException || e is ControlFlowException) throw e
                LOG.warn("Could not load or summarize ${source.path}", e)
                symbolErrors[key] = "The summary failed. See the IDE log."
            } finally {
                pendingSymbols.remove(key)
                if (isActive && activeSymbolKey == key && currentCards[ChartType.LINES] != null) rebuildKeepingFocus(ChartType.LINES)
            }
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
                scaled(240),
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
            verticalScrollBar.unitIncrement = scaled(16)
        }
    }

    /** The review's callbacks a picker opened from a preview title or a tree-link snippet carries into other views. */
    private fun chartsContextHost() = AtomsContextHost(openOnCanvas, openOnWall, reviewDestinations, summaryActions)

    private fun contextMenu(
        tree: ReviewSummaryTree,
        entry: ReviewLineChart.Entry,
        sources: List<ReviewSource>,
    ): JPopupMenu {
        val node = tree.nodes.firstOrNull { it.path == entry.filePath } ?: tree.root
        return contextMenu(node, sources, entry.declaration)
    }

    private fun contextMenu(
        node: SummaryNode,
        sources: List<ReviewSource>,
        declaration: OutlineDeclaration? = null,
    ): JPopupMenu =
        JPopupMenu().apply {
            addSummaryContextItem(this, project, node, sources, openOnCanvas, openOnWall, reviewDestinations(), summaryActions, declaration)
        }

    private fun checkBox(
        text: String,
        name: String,
        selected: Boolean,
        tooltip: String,
        chartType: ChartType,
        set: (Boolean) -> Unit,
    ) = PillCheckBox(text, name, tooltip, selected).apply {
        font = scaledFont(JBFont.small())
        addActionListener {
            set(isSelected)
            refresh(chartType.toTabKey())
        }
    }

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
            font = scaledFont(JBFont.small())
            accessibleContext.accessibleName = "Level"
            selectedIndex = chart.level - 1
            addActionListener {
                view.radarLevel = selectedIndex + 1
                refresh(CanvasTabKey.ChartRadar)
            }
        }

    private fun scaled(value: Int) = zoomScaled(value, zoom)

    private fun scaledFont(font: java.awt.Font) = font.zoomed(zoom)

    override fun dispose() {
        if (treeScope.isInitialized()) treeConnectionScope.cancel()
        resetTreeConnections()
        currentTreeBoard?.releasePreviews()
        currentTreeBoard = null
        preview?.let(Disposer::dispose)
        preview = null
        currentCards.clear()
        currentMetricTabs.clear()
        focusedCharts.clear()
        activeSymbolKey = null
    }

    private companion object {
        const val PADDING = 12
        const val MIN_PREVIEW_HEIGHT = 560
        const val MAX_HEIGHT = 820
        const val SEARCH_TAB_CHARS = ChartsPresentation.SEARCH_TAB_CHARS
        const val MAX_CIRCLES_DIAMETER = 680
        const val BOARD_HEIGHT = 680
    }
}
