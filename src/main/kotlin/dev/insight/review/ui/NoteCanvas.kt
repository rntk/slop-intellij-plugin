package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.context.ContextData
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCodeNavigation
import dev.insight.review.ReviewNote
import dev.insight.review.ReviewNoteKey
import dev.insight.review.ReviewSourceBlock
import dev.insight.review.ReviewSourceRange
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryNode
import dev.insight.review.diffCardKey
import dev.insight.review.fillSummaryRequest
import dev.insight.review.resummaryRequest
import dev.insight.review.seedTopicSummaries
import dev.insight.review.wall.WallView
import dev.insight.ui.CardChrome
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.HierarchyEvent
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities

/** Hosts review pages and routes updates; card builders own their presentation and per-tab state. */
internal class NoteCanvas(
    private val open: (String) -> Unit,
    private val remove: (ReviewNote) -> Unit,
    private val project: Project? = null,
    private val vocabulary: ReviewVocabulary = ReviewVocabulary.DIFF,
    private val reviewed: ReviewedFiles = ReviewedFiles(),
    private val sourceActions: SourceCanvasActions = SourceCanvasActions(),
    private val summaryActions: SummaryCanvasActions = SummaryCanvasActions(),
    private val topicActions: TopicCanvasActions = TopicCanvasActions(),
    private val groupingActions: TopicCanvasActions = TopicCanvasActions(),
    /** The review's own pages and the summaries Diff mode; see [CanvasExtension]. */
    private val extension: CanvasExtension? = null,
) : JPanel(BorderLayout()),
    Disposable {
    /** What the Atoms page asks of its review; set by the workspace before the page is shown. */
    internal var atomsActions: AtomsCanvasActions = AtomsCanvasActions()
    private val openFileAt: (String, Int?) -> Unit = sourceActions.openFileAt ?: { path, _ -> open(path) }
    private val showFileLines: (String, IntRange) -> Unit =
        sourceActions.showFileLines ?: { path, _ -> sourceActions.showDiffCard?.invoke(path) }
    private val openSummaryNode: (SummaryNode) -> Unit = summaryActions.openNode ?: { node -> open(node.path) }
    private val showSummaryNode: ((SummaryNode) -> Unit)? =
        summaryActions.showNode ?: sourceActions.showDiffCard?.let { show -> { node -> show(node.path) } }
    private val openSummaryLines: (SummaryNode, LineTrace) -> Unit = summaryActions.openLines ?: { node, _ -> openSummaryNode(node) }
    internal val tabs = ReviewPages()
    internal var reviewDestinations: () -> Map<dev.insight.context.ReviewDestination, () -> Unit> = { emptyMap() }
    internal var onPageFocused: (CanvasTabKey) -> Unit = {}
    internal var onPagesChanged: () -> Unit = {}
    private val editorPages = mutableMapOf<CanvasTabKey, JPanel>()
    internal val pageKeys: Set<CanvasTabKey> get() = pages.keys
    internal val selectedKey: CanvasTabKey? get() = pages.entries.firstOrNull { it.value === tabs.selectedComponent }?.key
    internal var embeddedReviewContext: (ReviewCodeLocation) -> ContextData =
        { ContextData() }

    internal fun editorPage(key: CanvasTabKey): JPanel =
        editorPages.getOrPut(key) {
            JPanel(BorderLayout()).also { page ->
                ReviewCodeNavigation.useContext(page) { embeddedReviewContext(it) }
                page.addHierarchyListener { event ->
                    if ((event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong()) != 0L && page.isShowing) {
                        flushDirtyCard(key)
                    }
                }
            }
        }

    internal fun pageTitle(key: CanvasTabKey) = tabTitle(key)

    internal fun selectPage(key: CanvasTabKey) {
        pages[key]?.let { tabs.selectedComponent = it }
        flushDirtyCard(key)
    }

    private val pages = mutableMapOf<CanvasTabKey, JScrollPane>()
    private val cards = mutableMapOf<CanvasTabKey, JPanel>()
    private val stickyTargets = mutableMapOf<CanvasTabKey, JComponent>()
    private val dirtyCards = mutableSetOf<CanvasTabKey>()
    private val pendingBodyScrolls = mutableMapOf<CanvasTabKey, Point>()
    internal var isPageVisible: (CanvasTabKey) -> Boolean = { key ->
        project == null || ApplicationManager.getApplication()?.isUnitTestMode == true || editorPages[key]?.isShowing == true
    }

    private var state = CanvasState()
    private val notes: List<ReviewNote> get() = state.notes
    private val sources: List<ReviewSourceBlock> get() = state.sources
    private val topics: TopicsCard? get() = state.topics
    private val grouping: TopicsCard? get() = state.grouping
    private val atoms: AtomsContent? get() = state.atoms
    private val atomsView =
        lazy {
            AtomsCanvasCard(
                vocabulary,
                project,
                { atomsActions },
                reviewed,
                ::toggleViewedPaths,
                contextHost =
                    AtomsContextHost(
                        openOnCanvas = summaryActions.openOnCanvas,
                        openOnWall = summaryActions.openOnWall,
                        reviewDestinations = { reviewDestinations() },
                        summaryActions = summaryActions.contextSummaryActions,
                    ),
            ) { refreshCard(CanvasTabKey.Atoms) }
        }
    internal val atomsPage by atomsView
    internal val topicsView get() = topicsCardBuilder.view
    internal val groupingView get() = groupingCardBuilder.view
    internal val topicsTreeView get() = topicsCardBuilder.treeView
    internal val groupingTreeView get() = groupingCardBuilder.treeView
    private val topicsCardBuilder get() = topicsBuilder(CanvasTabKey.Topics)
    private val topicsBuilders = mutableMapOf<CanvasTabKey, TopicsCanvasCard>()
    internal var onRemoveTopicPage: (CanvasTabKey.TopicPage) -> Unit = {}

    private fun topicsBuilder(key: CanvasTabKey): TopicsCanvasCard =
        topicsBuilders.getOrPut(key) {
            val topicPage = key as? CanvasTabKey.TopicPage
            TopicsCanvasCard(
                vocabulary,
                reviewed,
                sourceActions,
                summaryActions,
                if (topicPage == null) topicActions else topicActions.copy(removeTopics = { onRemoveTopicPage(topicPage) }),
                TopicsCanvasActions(
                    open,
                    openSummaryNode,
                    showSummaryNode,
                    openSummaryLines,
                    ::toggleReviewed,
                    refresh = { refreshCard(key) },
                ),
                project,
                labels =
                    TopicsCardLabels(
                        vocabulary.topicsTitle,
                        vocabulary.topicsTooltip,
                        closeText = topicPage?.let { "Close Topics · ${it.label}" } ?: "Remove change topics",
                    ),
                reviewDestinations = { reviewDestinations() },
                fixedMode = topicPage,
            ).also { it.update(topics) }
        }

    private val groupingCardBuilder =
        TopicsCanvasCard(
            vocabulary,
            reviewed,
            sourceActions,
            summaryActions,
            groupingActions,
            TopicsCanvasActions(
                open,
                openSummaryNode,
                showSummaryNode,
                openSummaryLines,
                ::toggleReviewed,
                refresh = { refreshCard(CanvasTabKey.Grouping) },
            ),
            project,
            TopicsCardLabels(
                vocabulary.groupingTitle,
                vocabulary.groupingTooltip,
                singular = "group",
                plural = "groups",
                closeText = "Remove change grouping",
            ),
            reviewDestinations = { reviewDestinations() },
        )
    internal var onTopicSummariesFinished: () -> Unit = {}
    private val summarySession: CanvasSummarySession =
        CanvasSummarySession(
            summaryActions.contextSummaries,
            currentTree = { summaries?.summaries?.tree },
            changed = { version ->
                summariesCardBuilder.generationChanged(version)
                if (version == null) {
                    refreshTopics()
                    refreshGrouping()
                }
            },
            topicsFinished = { onTopicSummariesFinished() },
        )
    internal val topicSummariesRunning: Boolean get() = summarySession.topicsRunning

    /** Cancels targeted topic/grouping fills and context resummarizations, so a stale run cannot keep the controls disabled. */
    internal fun stopSummaryRuns() {
        summarySession.stopVersions()
        stopTopicSummaryRun()
    }

    internal fun stopTopicSummaryRun() = summarySession.stopTopics()

    private val summaryGenerationRunning: Boolean get() = summarySession.running
    private val summaries: SummariesCard? get() = state.summaries
    internal val summariesView get() = summariesCardBuilder.summariesView

    internal fun summariesView(key: CanvasTabKey.SummaryPage) = summariesCardBuilder.viewState(key)
    private val summariesCardBuilder: SummariesCanvasCards =
        SummariesCanvasCards(
            vocabulary,
            reviewed,
            sourceActions,
            summaryActions,
            summarySession,
            SummariesCanvasActions(
                open = open,
                openNode = openSummaryNode,
                showNode = showSummaryNode,
                openLines = openSummaryLines,
                toggleReviewed = ::toggleReviewed,
                replace = ::replaceSummaryCard,
                refresh = ::refreshCard,
                rebuildPages = { showNotes(state) },
                focus = ::focusCard,
                restyleReview = ::restyleReview,
                refreshTopics = {
                    refreshTopics()
                    refreshGrouping()
                },
                requestInstructions = { node, recursive, destination -> requestResummaryInstructions(node, recursive, destination) },
                reviewDestinations = { reviewDestinations() },
            ),
            project,
            extension,
        )
    private val charts: ChartsCard? get() = state.charts

    /** What a chart page's close button does: take that page off the canvas. */
    internal var onRemoveCharts: (CanvasTabKey.ChartPage) -> Unit = {}
    private val chartsCardBuilder =
        ChartsCanvasCard(
            vocabulary,
            open,
            refresh = ::refreshCard,
            close = { onRemoveCharts(it) },
            project = project,
            openOnCanvas = summaryActions.openOnCanvas,
            openOnWall = summaryActions.openOnWall,
            reviewDestinations = { reviewDestinations() },
            summaryActions = summaryActions.contextSummaryActions,
            openAt = { path, line -> openFileAt(path, line) },
            outlines = sourceActions.outlines,
            symbolSummaries = summaryActions.symbolSummaries,
            search = summaryActions.chartSearch,
            treeBriefer = summaryActions.treeBriefer,
            reviewed = reviewed,
            markViewed = ::toggleViewedPaths,
        )
    internal val chartsView get() = chartsCardBuilder.view
    private val reportViewer: ReportViewerCard? get() = state.reportViewer
    private val errorHandling: ErrorHandlingCard? get() = state.errorHandling

    /** What the Report viewer's close button does: take the page off the canvas. */
    internal var onRemoveReportViewer: () -> Unit = {}

    /** What the Constructs close button does: take the page off the canvas. */
    internal var onRemoveErrorHandling: () -> Unit = {}

    /** Opens a file at a 1-based line from the Constructs page. */
    internal var onOpenErrorHandlingFile: (String, Int) -> Unit = { _, _ -> }

    /** Called when a report finishes rendering or clears, so tile stats can refresh. */
    internal var onReportViewerChanged: () -> Unit = {}
    private val errorHandlingView =
        lazy {
            ErrorHandlingPage(
                project = project,
                onClose = { onRemoveErrorHandling() },
                onOpenInEditor = { path, line -> onOpenErrorHandlingFile(path, line) },
                openOnCanvas = summaryActions.openOnCanvas,
                openOnWall = summaryActions.openOnWall,
                reviewDestinations = { reviewDestinations() },
                summaryActions = summaryActions.contextSummaryActions,
            ).also { Disposer.register(this, it) }
        }
    private val errorHandlingPage by errorHandlingView
    private val reportViewerCardBuilder =
        ReportViewerCanvasCard(
            vocabulary,
            refresh = { refreshCard(CanvasTabKey.ReportViewer) },
            close = { onRemoveReportViewer() },
            project = project,
            openOnCanvas = summaryActions.openOnCanvas,
            openOnWall = summaryActions.openOnWall,
            reviewDestinations = { reviewDestinations() },
            summaryActions = summaryActions.contextSummaryActions,
        ).apply {
            onStatsChanged = { onReportViewerChanged() }
        }
    internal val reportViewerView get() = reportViewerCardBuilder.view
    internal val reportViewerBuilder get() = reportViewerCardBuilder

    internal fun reportViewerStats(): List<ReviewTileStat> = reportViewerCardBuilder.stats

    private val fileView: FileViewCard? get() = state.fileView
    private val fileViewCardBuilder =
        FileViewCanvasCard(
            vocabulary,
            FileViewCanvasActions(
                openFileAt = openFileAt,
                showFileLines = showFileLines,
                close = sourceActions.removeFileView,
                summarize = summaryActions.summarize,
                generateTopics = topicActions.generateTopics,
            ),
            project,
        )

    /** Marks restyle the live cards; rebuilding them would reset both viewports and make the reading position jump. */
    private fun toggleReviewed(
        node: SummaryNode,
        value: Boolean,
    ) {
        toggleViewedPaths(node.files, value)
    }

    private fun toggleViewedPaths(
        paths: List<String>,
        value: Boolean,
    ) {
        if (summaryActions.markReviewed != null) {
            summaryActions.markReviewed.invoke(paths, value)
        } else {
            reviewed.set(paths, value)
        }
        syncReviewedViews()
    }

    private fun syncReviewedViews() {
        chartsCardBuilder.refreshViewed()
        summariesCardBuilder.syncReview()
        groupingCardBuilder.syncReview()
        topicsBuilders.forEach { (key, builder) ->
            builder.syncReview()
            if (builder.view.showOnlyUnviewed) refreshCard(key) else restyleReview(key)
        }
        if (groupingCardBuilder.view.showOnlyUnviewed) {
            refreshCard(CanvasTabKey.Grouping)
        } else {
            restyleReview(CanvasTabKey.Grouping)
        }
        if (atomsView.isInitialized()) atomsPage.syncReviewed()
        extension?.syncReviewed()
    }

    private fun restyleReview(key: CanvasTabKey) {
        if (key in dirtyCards) return
        val card = cards[key] ?: return
        descendantsOf(card).forEach { (it as? JComponent)?.let(::updateReviewPresentation) }
    }

    private var highlighted = emptySet<String>()
    private var focused: CanvasTabKey? = null
    private val zoom = 1.0
    private val snapshotCards = SnapshotCanvasCards(open, remove, ::focusNote, sourceActions, vocabulary, project, zoom)

    init {
        minimumSize = JBUI.size(100, 100)
        background = UIUtil.getPanelBackground()
        add(tabs, BorderLayout.CENTER)
        extension?.attach(::refreshCard)
        extension?.attachReviewed(reviewed, ::toggleViewedPaths)
        extension?.let { Disposer.register(this, it) }
    }

    fun showNotes(state: CanvasState) {
        if (state.topics == null) summarySession.stopTopics(CanvasTabKey.Topics)
        if (state.grouping == null) summarySession.stopTopics(CanvasTabKey.Grouping)
        val sameFile = state.fileView?.file?.path == fileView?.file?.path
        if (!sameFile) pendingBodyScrolls.remove(CanvasTabKey.FileView)
        fileViewCardBuilder.update(state.fileView)
        this.state = state
        extension?.update()
        val summaries = state.summaries
        val topicKeys = topicKeys(topics)
        topicsBuilders.keys.filter { it !in topicKeys && it != CanvasTabKey.Topics }.forEach { key ->
            topicsBuilders.remove(key)?.dispose()
        }
        topicsBuilders.values.forEach { it.update(topics) }
        groupingCardBuilder.update(grouping)
        summariesCardBuilder.update(summaries)
        chartsCardBuilder.update(charts)
        reportViewerCardBuilder.update(reportViewer)
        snapshotCards.update(sources)
        val selected = pages.entries.firstOrNull { it.value === tabs.selectedComponent }?.key
        val bodyScrolls =
            cards.mapValues { (key, card) ->
                if (key == CanvasTabKey.FileView && !sameFile) {
                    null
                } else {
                    bodyScroll(card)?.viewport?.viewPosition?.let(::Point)
                }
            }
        val scrolls = pages.mapValues { Point(it.value.viewport.viewPosition) }
        tabs.removeAll()
        cards.clear()
        pages.clear()
        stickyTargets.clear()
        dirtyCards.clear()
        val flow = changeFlow(notes).takeIf { it.rows.isNotEmpty() }
        val summaryCards =
            if (summaries != null) {
                summariesCardBuilder.tabKeys().map { key ->
                    deferredOrBuild(key) { summariesCardBuilder.card(key) ?: JPanel(BorderLayout()) }
                }
            } else {
                emptyList()
            }
        val chartCards =
            charts
                ?.let { card -> card.pages.map { key -> deferredOrBuild(key) { chartsCardBuilder.card(card, key.toChartType()) } } }
                .orEmpty()
        val topicCards =
            topics?.let { content -> topicKeys.map { key -> deferredOrBuild(key) { topicsCard(key, content) } } }.orEmpty()
        val built =
            topicCards.toMap() +
                listOfNotNull(
                    grouping?.let { deferredOrBuild(CanvasTabKey.Grouping) { groupingCard(it) } },
                    atoms?.let { CanvasTabKey.Atoms to atomsPage.card(it) },
                ).toMap() +
                extension?.leadingCards().orEmpty() +
                summaryCards +
                listOfNotNull(
                    errorHandling?.let { CanvasTabKey.ErrorHandling to errorHandlingCard(it) },
                    reportViewer?.let { CanvasTabKey.ReportViewer to reportViewerCardBuilder.card(it) },
                ).toMap() +
                chartCards +
                listOfNotNull(
                    fileView?.let { deferredOrBuild(CanvasTabKey.FileView) { fileViewCard(it) } },
                    flow?.let {
                        CanvasTabKey.SymbolFlow to
                            snapshotCards.flowCard(it)
                    },
                ).toMap() +
                notes.associate { it.key to snapshotCards.noteCard(it) } +
                sources.associate { it.key to snapshotCards.sourceCard(it) } +
                extension?.trailingCards(snapshotCards).orEmpty()
        pendingBodyScrolls.keys.retainAll(built.keys)
        built.forEach { (key, card) ->
            if (key in dirtyCards) bodyScrolls[key]?.let { pendingBodyScrolls.putIfAbsent(key, it) }
            cards[key] = card
            val page = page(card)
            pages[key] = page
            installStickyScrolling(key, page, card)
            // A wall's header (mode, chat, zoom) sits above the scroll pane so it stays in reach however far the wall scrolls.
            val pageContent =
                if (card is WallView.Card) {
                    JPanel(BorderLayout()).apply {
                        add(card.header, BorderLayout.NORTH)
                        add(page, BorderLayout.CENTER)
                    }
                } else {
                    page
                }
            val host =
                if (project == null) {
                    pageContent
                } else {
                    editorPage(key).apply {
                        removeAll()
                        add(pageContent, BorderLayout.CENTER)
                        revalidate()
                        repaint()
                    }
                }
            installReportViewerNavigation(key, page, host, card)
            tabs.addTab(tabTitle(key), page, host)
            tabs.setToolTipTextAt(tabs.tabCount - 1, tabTooltip(key))
            if (!restoreBodyScroll(key, card) && key !in dirtyCards) {
                bodyScrolls[key]?.let { position ->
                    SwingUtilities.invokeLater {
                        if (cards[key] === card) bodyScroll(card)?.viewport?.viewPosition = position
                    }
                }
            }
            scrolls[key]?.let { position ->
                SwingUtilities.invokeLater {
                    if (pages[key] === page) page.viewport.viewPosition = position
                }
            }
        }
        pages[selected]?.let { tabs.selectedComponent = it }
        if (built.isEmpty()) tabs.addTab("Review", JBScrollPane(emptyState()))
        editorPages.keys.retainAll(pages.keys)
        onPagesChanged()
        highlight(highlighted)
        revalidate()
        repaint()
    }

    fun highlight(paths: Set<String>) {
        highlighted = paths
        cards.forEach { (key, card) ->
            if (card !is TreeChartCard && card !is ErrorHandlingPage.Card && card !is dev.insight.codereview.DeepTopicsView.Card) {
                card.border = cardBorder(key == focused || (key as? ReviewNoteKey)?.paths.orEmpty().any { it in paths })
            }
        }
        repaint()
    }

    /** Selects the note tab. */
    internal fun focusNote(note: ReviewNote) {
        focusCard(note.key)
    }

    internal fun focusDiff(path: String) {
        focusCard(diffCardKey(path))
    }

    internal fun focusTopics(key: CanvasTabKey.TopicPage) {
        focusCard(key)
    }

    internal fun focusAtoms() {
        focusCard(CanvasTabKey.Atoms)
    }

    internal fun focusDeepTopics() {
        focusCard(CanvasTabKey.DeepTopics)
    }

    internal fun focusCharts(key: CanvasTabKey.ChartPage = CanvasTabKey.ChartLines) {
        focusCard(key)
    }

    internal fun focusErrorHandling() {
        focusCard(CanvasTabKey.ErrorHandling)
    }

    internal fun focusReportViewer() {
        focusCard(CanvasTabKey.ReportViewer)
    }

    internal fun focusGrouping() {
        focusCard(CanvasTabKey.Grouping)
    }

    internal fun focusWords(key: CanvasTabKey = CanvasTabKey.Words) {
        focusCard(key)
    }

    internal fun focusSemantic() {
        focusCard(CanvasTabKey.Semantic)
    }

    internal fun focusMoves() {
        focusCard(CanvasTabKey.Moves)
    }

    internal fun focusWall() {
        focusCard(CanvasTabKey.Wall)
    }

    internal fun focusWalkthrough() {
        focusCard(CanvasTabKey.Walkthrough)
    }

    /** Selects the source tab. */
    internal fun focusSource(range: ReviewSourceRange) {
        focusCard(ReviewSourceBlock(range, "").key)
    }

    internal fun focusFileView() {
        focusCard(CanvasTabKey.FileView)
    }

    internal fun focusSummaries(key: CanvasTabKey.SummaryPage = CanvasTabKey.SummarySplit) {
        focusCard(key)
    }

    /** Selects the summaries in the Tree view and unfolds the route to the file at [path]. */
    internal fun showSummariesInTree(path: String) {
        summariesCardBuilder.showInTree(path)
        focusSummaries(CanvasTabKey.SummaryTree)
    }

    internal fun showSummariesMode(mode: dev.insight.review.ReviewSummariesMode) {
        summariesCardBuilder.showMode(mode)
        focusSummaries(CanvasTabKey.SummarySplit)
    }

    private fun focusCard(key: CanvasTabKey) {
        val page = pages[key] ?: return
        tabs.selectedComponent = page
        flushDirtyCard(key)
        focused = key
        highlight(highlighted)
        onPageFocused(key)
    }

    private fun tabTooltip(key: CanvasTabKey): String =
        summariesCardBuilder.tooltip(key)
            ?: (key as? ReviewNoteKey)
                ?.paths
                .orEmpty()
                .joinToString(", ")
                .ifEmpty { tabTitle(key) }

    private fun tabTitle(key: CanvasTabKey): String =
        extension?.title(key) ?: when (key) {
            CanvasTabKey.Topics -> "Topics"
            is CanvasTabKey.TopicPage -> "Topics · ${key.label}"
            CanvasTabKey.DeepTopics -> "Deep topics"
            CanvasTabKey.Atoms -> "Atoms"
            CanvasTabKey.Grouping -> "Grouping"
            CanvasTabKey.Summaries -> "Summaries"
            is CanvasTabKey.SummaryPage, is CanvasTabKey.SummarySearch -> summariesCardBuilder.title(key)
            CanvasTabKey.Charts -> "Charts"
            is CanvasTabKey.ChartPage -> key.toChartType().label(vocabulary == ReviewVocabulary.DIFF)
            CanvasTabKey.ErrorHandling -> "Constructs"
            CanvasTabKey.ReportViewer -> "Report viewer"
            CanvasTabKey.FileView -> "File · ${fileView?.file?.path?.substringAfterLast('/').orEmpty()}"
            CanvasTabKey.Words, CanvasTabKey.Semantic, CanvasTabKey.Moves -> key.toString()
            CanvasTabKey.WordChanges -> "Word changes"
            CanvasTabKey.DiffOverview -> "Diff overview"
            CanvasTabKey.WordConstructs -> "Constructs"
            CanvasTabKey.Wall -> vocabulary.wallName
            CanvasTabKey.Walkthrough -> "Walkthrough"
            CanvasTabKey.Heatmap -> "Heatmap"
            CanvasTabKey.SymbolFlow -> "Symbol flow"
            is ReviewNoteKey -> {
                val path = key.paths.firstOrNull()?.substringAfterLast('/') ?: "Note"
                val source = sources.firstOrNull { it.key == key }
                when {
                    source != null -> "Source · $path · ${source.range.side.label} · ${source.range.startLine}–${source.range.endLine}"
                    else -> "Note · $path" + (notes.firstOrNull { it.key == key }?.symbol?.let { " · $it" } ?: "")
                }
            }
        }

    private fun page(card: JPanel): JScrollPane {
        val content =
            object : JPanel(BorderLayout()), Scrollable {
                init {
                    add(card, BorderLayout.CENTER)
                }

                override fun getPreferredScrollableViewportSize() = preferredSize

                override fun getScrollableUnitIncrement(
                    r: Rectangle,
                    orientation: Int,
                    direction: Int,
                ) = scaled(16)

                override fun getScrollableBlockIncrement(
                    r: Rectangle,
                    orientation: Int,
                    direction: Int,
                ) = if (orientation == SwingConstants.VERTICAL) r.height else r.width

                private fun fillsViewport() =
                    components.firstOrNull().let {
                        it is TreeChartCard ||
                            it is ErrorHandlingPage.Card ||
                            it is dev.insight.codereview.DeepTopicsView.Card ||
                            (it as? JComponent)?.getClientProperty(FILLS_VIEWPORT) == true
                    }

                override fun getScrollableTracksViewportWidth() = fillsViewport() || parent.width >= preferredSize.width

                override fun getScrollableTracksViewportHeight() = fillsViewport() || parent.height >= preferredSize.height
            }
        return JBScrollPane(content).apply { border = null }
    }

    private fun bodyScroll(card: JPanel): JScrollPane? {
        val body = (card.layout as BorderLayout).getLayoutComponent(BorderLayout.CENTER)
        return body as? JScrollPane ?: (body as? Container)?.let { container ->
            descendantsOf(container).filterIsInstance<JScrollPane>().firstOrNull()
        }
    }

    /** Keep the saved position through placeholders and rebuilds until the replacement viewport is laid out. */
    private fun restoreBodyScroll(
        key: CanvasTabKey,
        card: JPanel,
    ): Boolean {
        if (key !in pendingBodyScrolls) return false
        val viewport = bodyScroll(card)?.viewport ?: return false
        SwingUtilities.invokeLater {
            if (cards[key] === card) {
                pendingBodyScrolls.remove(key)?.let { viewport.viewPosition = it }
            }
        }
        return true
    }

    /** Both the card and its editor page can scroll; use whichever top edge currently hides more of the card. */
    private fun installStickyScrolling(
        key: CanvasTabKey,
        page: JScrollPane,
        card: JPanel,
    ) {
        val inner = bodyScroll(card) ?: return
        val target = descendantsOf(card).filterIsInstance<HierarchyColumnsPanel>().firstOrNull() ?: return
        stickyTargets[key] = target
        inner.viewport.addChangeListener { updateStickyScrolling(key, page) }
        if (page.getClientProperty("diff.stickyScrolling") != true) {
            page.putClientProperty("diff.stickyScrolling", true)
            page.viewport.addChangeListener { updateStickyScrolling(key, page) }
        }
    }

    private fun updateStickyScrolling(
        key: CanvasTabKey,
        page: JScrollPane,
    ) {
        val panel = stickyTargets[key] ?: return
        val inner = cards[key]?.let(::bodyScroll) ?: return
        val innerTop = SwingUtilities.convertPoint(inner.viewport, 0, 0, panel).y
        val outerTop = SwingUtilities.convertPoint(page.viewport, 0, 0, panel).y
        val top = maxOf(innerTop, outerTop)
        (panel as? HierarchyColumnsPanel)?.updateStickyHeaders(top)
    }

    private fun installReportViewerNavigation(
        key: CanvasTabKey,
        page: JScrollPane,
        host: JComponent,
        card: JPanel,
    ) {
        if (key == CanvasTabKey.ReportViewer) reportViewerCardBuilder.installNavigation(card, page, host)
    }

    private fun replaceCard(
        key: CanvasTabKey,
        card: JPanel,
    ) {
        val old = cards[key] ?: return
        val container = old.parent ?: return
        val horizontal = bodyScroll(old)?.horizontalScrollBar?.value
        container.remove(old)
        container.add(card, BorderLayout.CENTER)
        cards[key] = card
        pages[key]?.let { page ->
            installStickyScrolling(key, page, card)
            val host = if (project == null) page else editorPages[key] ?: page
            installReportViewerNavigation(key, page, host, card)
        }
        highlight(highlighted)
        container.revalidate()
        container.repaint()
        if (!restoreBodyScroll(key, card)) {
            horizontal?.let { value ->
                SwingUtilities.invokeLater {
                    if (cards[key] === card) bodyScroll(card)?.horizontalScrollBar?.value = value
                }
            }
        }
    }

    private fun topicKeys(content: TopicsCard?): Set<CanvasTabKey> =
        when {
            content == null -> emptySet()
            content.pages.isEmpty() -> setOf(CanvasTabKey.Topics)
            else -> content.pages
        }

    /** Updates all open Topics presentations from the same analysis. */
    fun updateTopics(content: TopicsCard?) {
        val keys = topicKeys(content)
        if (keys != topicKeys(topics) || !cards.keys.containsAll(keys)) {
            showNotes(state.copy(topics = content))
            return
        }
        if (content == topics) return
        state = state.copy(topics = content)
        topicsBuilders.values.forEach { it.update(content) }
        refreshTopics()
    }

    private fun topicsCard(
        key: CanvasTabKey,
        content: TopicsCard,
    ): JPanel =
        topicsBuilder(key).card(
            content,
            summaryGenerationRunning,
            summarySession.topicStatusFor(CanvasTabKey.Topics),
            topicEntryMenu(content, topicActions) { topics },
        )

    private fun refreshTopics() = topicsBuilders.values.forEach { it.refresh() }

    /** Follows grouping assignments, summaries and chat state without rebuilding the other cards while the card stays on the canvas. */
    fun updateGrouping(content: TopicsCard?) {
        if ((content == null) != (grouping == null) || (content != null && cards[CanvasTabKey.Grouping] == null)) {
            showNotes(state.copy(grouping = content))
            return
        }
        if (content == grouping) return
        state = state.copy(grouping = content)
        groupingCardBuilder.update(content)
        refreshGrouping()
    }

    private fun groupingCard(content: TopicsCard): JPanel =
        groupingCardBuilder.card(
            content,
            summaryGenerationRunning,
            summarySession.topicStatusFor(CanvasTabKey.Grouping),
            topicEntryMenu(content, groupingActions) { grouping },
        )

    private fun refreshGrouping() = groupingCardBuilder.refresh()

    internal var requestResummaryInstructions: (SummaryNode, Boolean, ResummaryDestination) -> String? = { node, recursive, destination ->
        ResummaryDialog(this, node, recursive, destination).let { if (it.showAndGet()) it.instructions else null }
    }

    /**
     * Fill or regenerate one topic, file or level of the topic hierarchy without waiting for the whole hierarchy. Regeneration
     * rewrites topics only: file summaries are shared with the Summaries card, where Resummarize opens them as a version.
     */
    private fun topicEntryMenu(
        content: TopicsCard,
        actions: TopicCanvasActions = topicActions,
        currentContent: () -> TopicsCard? = { topics },
    ): ((String) -> JPopupMenu)? {
        val canSummarize = summaryActions.contextSummaries != null && actions.beginTopicSummarySave != null
        if (project == null && !canSummarize && summaryActions.chatNode == null && summaryActions.openOnWall == null) return null
        val seeded by lazy { seedTopicSummaries(content.topicSummaries, content.summaries) }
        val nodes by lazy { seeded.tree.nodes.associateBy { it.identity } }
        val sources by lazy {
            content.summaries.tree.nodes
                .mapNotNull { it.file }
        }
        val sourcesByPath by lazy { sources.associateBy { it.path } }
        return { identity ->
            JPopupMenu().apply {
                val node = nodes[identity] ?: return@apply
                addSummaryContextItem(
                    this,
                    project,
                    node,
                    sources,
                    openOnCanvas = summaryActions.openOnCanvas,
                    openOnWall = summaryActions.openOnWall,
                    reviewDestinations = reviewDestinations(),
                    summaryActions = summaryActions.contextSummaryActions,
                )
                val enabled = content.canRun && !summaryGenerationRunning

                fun item(
                    label: String,
                    enabled: Boolean,
                    tooltip: String,
                    action: () -> Unit,
                ) = add(
                    JMenuItem(label).apply {
                        name = "topic-summary-action:$label"
                        isEnabled = enabled
                        toolTipText = tooltip
                        addActionListener { action() }
                    },
                )
                summaryActions.chatNode?.let { chat ->
                    if (node.files.isNotEmpty()) {
                        item("To Chat", true, "Chat about this entry in a new tab") {
                            chat(node, content.reading)
                        }
                    }
                }
                summaryActions.openOnWall?.let { openWall ->
                    if (node.file == null && node.files.isNotEmpty()) {
                        item(vocabulary.openOnWall, true, vocabulary.openOnWallTooltip) {
                            openWall(node.files.mapNotNull(sourcesByPath::get), wallTitle(node))
                        }
                    }
                }
                if (!canSummarize) return@apply
                item(
                    "Fill summaries",
                    enabled && fillSummaryRequest(seeded, node).nodeIds.isNotEmpty(),
                    "Write the missing summaries of this entry and everything beneath it",
                ) { summarizeTopic(identity, null, actions, currentContent) }
                if (node.isTopicBranch) {
                    item("Resummarize", enabled, "Regenerate this topic's summary from the summaries beneath it") {
                        summarizeTopic(identity, false, actions, currentContent)
                    }
                    item("Resummarize all", enabled, "Regenerate this topic and every sub-topic beneath it") {
                        summarizeTopic(identity, true, actions, currentContent)
                    }
                }
            }
        }
    }

    /** Fills the missing summaries beneath [identity] when [recursive] is null, else regenerates it, saving into the review. */
    private fun summarizeTopic(
        identity: String,
        recursive: Boolean?,
        actions: TopicCanvasActions = topicActions,
        currentContent: () -> TopicsCard? = { topics },
    ) {
        if (summaryActions.contextSummaries == null) return
        val beginSave = actions.beginTopicSummarySave ?: return
        val content = currentContent() ?: return
        if (!content.canRun || summaryGenerationRunning) return
        val seeded = seedTopicSummaries(content.topicSummaries, content.summaries)
        val node = seeded.tree.byIdentity(identity) ?: return
        val request =
            if (recursive == null) {
                fillSummaryRequest(seeded, node)
            } else {
                val instructions = requestResummaryInstructions(node, recursive, ResummaryDestination.TOPICS) ?: return
                resummaryRequest(seeded, node, recursive, instructions) { it.isTopicBranch }
            }
        // The dialog is modal; the topics may have changed or another run started meanwhile.
        if (request.nodeIds.isEmpty() || currentContent() !== content || summaryGenerationRunning) return
        val start = if (request.regenerate) seeded.without(request.nodeIds) else seeded
        summarySession.startTopics(
            start,
            request,
            if (actions ===
                groupingActions
            ) {
                CanvasTabKey.Grouping
            } else {
                CanvasTabKey.Topics
            },
            beginSave(),
        )
    }

    /** Follows every summary and chat update without rebuilding the other cards while the cards stay on the canvas. */
    fun updateSummaries(content: SummariesCard?) {
        if (content?.pages != summaries?.pages) {
            showNotes(state.copy(summaries = content))
            return
        }
        if (content == summaries) return
        state = state.copy(summaries = content)
        summariesCardBuilder.update(content)
        summariesCardBuilder.refreshAll()
    }

    /** Follows the scope and the selected summary without rebuilding the other cards. */
    fun updateCharts(content: ChartsCard?) {
        val pages = content?.pages.orEmpty()
        if (pages != charts?.pages.orEmpty() || pages.any { cards[it] == null }) {
            showNotes(state.copy(charts = content))
            return
        }
        val previous = charts
        if (content == previous) return
        chartsCardBuilder.update(content)
        state = state.copy(charts = content)
        val structuralChange = content?.revision != previous?.revision || content?.tree != previous?.tree
        pages.forEach { key ->
            if (structuralChange || chartsView.followsContent(key.toChartType())) refreshCard(key)
        }
    }

    /** Follows report viewer scope/revision changes without rebuilding the other cards. */
    fun updateReportViewer(content: ReportViewerCard?) {
        if ((content == null) != (reportViewer == null) || (content != null && cards[CanvasTabKey.ReportViewer] == null)) {
            showNotes(state.copy(reportViewer = content))
            return
        }
        val previous = reportViewer
        if (content == previous) return
        state = state.copy(reportViewer = content)
        reportViewerCardBuilder.update(content)
        if (content?.revision != previous?.revision || content?.reviewFiles != previous?.reviewFiles) {
            refreshCard(CanvasTabKey.ReportViewer)
        }
    }

    private fun errorHandlingCard(content: ErrorHandlingCard): JPanel = errorHandlingPage.card.also { errorHandlingPage.show(content) }

    /** Follows the latest construct scan results without rebuilding the other canvas pages. */
    fun updateErrorHandling(content: ErrorHandlingCard?) {
        if ((content == null) != (errorHandling == null) || (content != null && cards[CanvasTabKey.ErrorHandling] == null)) {
            showNotes(state.copy(errorHandling = content))
            return
        }
        val previous = errorHandling
        if (content == previous) return
        state = state.copy(errorHandling = content)
        if (content != null) errorHandlingPage.show(content)
    }

    /**
     * Shows [content] on the Atoms page without rebuilding the canvas: only the header for a progress update, the page for
     * new summaries. False when the page is not on the canvas.
     */
    fun updateAtoms(content: AtomsContent?): Boolean {
        if (content == null || state.atoms == null) return false
        state = state.copy(atoms = content)
        if (!atomsView.isInitialized() || !atomsPage.updateHeaderIfCurrent(content)) refreshCard(CanvasTabKey.Atoms)
        return true
    }

    private fun replaceSummaryCard(
        key: CanvasTabKey,
        card: JPanel,
    ) {
        replaceCard(key, card)
        pages[key]?.let { page -> tabs.indexOfComponent(page).takeIf { it >= 0 } }?.let { index ->
            tabs.setTitleAt(index, tabTitle(key))
            tabs.setToolTipTextAt(index, tabTooltip(key))
        }
        onPagesChanged()
    }

    private fun fileViewCard(content: FileViewCard): JPanel = fileViewCardBuilder.card(content)

    /** Follows the analysis, topics, summaries and chat state without rebuilding the other cards. */
    fun updateFileView(content: FileViewCard?) {
        if ((content == null) != (fileView == null) || (content != null && cards[CanvasTabKey.FileView] == null)) {
            showNotes(state.copy(fileView = content))
            return
        }
        if (content == fileView) return
        if (content?.file?.path != fileView?.file?.path) pendingBodyScrolls.remove(CanvasTabKey.FileView)
        fileViewCardBuilder.update(content)
        state = state.copy(fileView = content)
        refreshCard(CanvasTabKey.FileView)
    }

    private fun descendantsOf(component: Container): List<Component> =
        component.components.flatMap { listOf(it) + ((it as? Container)?.let(::descendantsOf) ?: emptyList()) }

    private fun deferredOrBuild(
        key: CanvasTabKey,
        build: () -> JPanel,
    ): Pair<CanvasTabKey, JPanel> =
        if (isPageVisible(key)) {
            key to build()
        } else {
            dirtyCards += key
            key to JPanel(BorderLayout())
        }

    private fun flushDirtyCard(key: CanvasTabKey) {
        if (!dirtyCards.remove(key) || key !in cards) return
        rebuildCard(key)
    }

    private fun refreshCard(key: CanvasTabKey) {
        if (key !in cards) return
        if (!isPageVisible(key)) {
            dirtyCards += key
            return
        }
        dirtyCards -= key
        rebuildCard(key)
    }

    private fun rebuildCard(key: CanvasTabKey) {
        if (key is CanvasTabKey.SummaryPage || key is CanvasTabKey.SummarySearch) {
            summariesCardBuilder.rebuildAndReplace(key)
            return
        }
        val card =
            when (key) {
                CanvasTabKey.DeepTopics,
                CanvasTabKey.Words,
                is CanvasTabKey.DiffWordPage,
                CanvasTabKey.Semantic,
                CanvasTabKey.Moves,
                CanvasTabKey.Wall,
                CanvasTabKey.Walkthrough,
                ->
                    extension?.card(key, snapshotCards)
                CanvasTabKey.Atoms -> atoms?.let(atomsPage::card)
                CanvasTabKey.Topics, is CanvasTabKey.TopicPage -> topics?.let { topicsCard(key, it) }
                CanvasTabKey.Grouping -> grouping?.let(::groupingCard)
                is CanvasTabKey.SummaryPage, is CanvasTabKey.SummarySearch -> null
                is CanvasTabKey.ChartPage -> charts?.let { chartsCardBuilder.card(it, key.toChartType()) }
                CanvasTabKey.ErrorHandling -> errorHandling?.let(::errorHandlingCard)
                CanvasTabKey.ReportViewer -> reportViewer?.let(reportViewerCardBuilder::card)
                CanvasTabKey.FileView -> fileView?.let(::fileViewCard)
                CanvasTabKey.Summaries, CanvasTabKey.Charts, CanvasTabKey.Heatmap -> null // Opens as an editor tab, not a canvas page.
                CanvasTabKey.SymbolFlow -> snapshotCards.flowCard(changeFlow(notes))
                is ReviewNoteKey ->
                    notes.firstOrNull { it.key == key }?.let(snapshotCards::noteCard)
                        ?: sources.firstOrNull { it.key == key }?.let(snapshotCards::sourceCard)
                        ?: extension?.card(key, snapshotCards)
            } ?: return
        replaceCard(key, card)
    }

    private fun emptyState(): JComponent =
        JPanel(VerticalLayout(scaled(6))).apply {
            isOpaque = false
            add(JLabel(vocabulary.canvasHeading).apply { font = scaledFont(JBFont.label().asBold().biggerOn(2f)) })
            vocabulary.canvasHints.forEach { add(JLabel(it).apply { foreground = UIUtil.getContextHelpForeground() }) }
            val gap = scaled(GAP)
            setBounds(gap, gap, scaled(600), preferredSize.height)
        }

    private fun cardBorder(highlighted: Boolean) = CardChrome.cardBorder(focused = highlighted)

    private fun scaled(value: Int) = zoomScaled(value, zoom)

    private fun scaledFont(font: java.awt.Font) = font.zoomed(zoom)

    override fun dispose() {
        dirtyCards.clear()
        pendingBodyScrolls.clear()
        summarySession.dispose()
        summariesCardBuilder.dispose()
        topicsBuilders.values.forEach { it.dispose() }
        groupingCardBuilder.dispose()
        chartsCardBuilder.dispose()
        Disposer.dispose(reportViewerCardBuilder)
        if (atomsView.isInitialized()) Disposer.dispose(atomsPage)
        snapshotCards.dispose()
    }

    private companion object {
        const val GAP = 20
    }
}
