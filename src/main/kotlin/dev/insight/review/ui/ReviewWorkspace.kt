package dev.insight.review.ui

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.agent.ChatConversation
import dev.insight.agent.ChatRole
import dev.insight.agent.ToolInputException
import dev.insight.agent.describeChatFailure
import dev.insight.agent.findSourceFile
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextScopeKind
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.context.ScopedReviewDestination
import dev.insight.context.embeddedPickerEvidence
import dev.insight.llm.CompletionFn
import dev.insight.review.AtomScope
import dev.insight.review.CanvasTabKey
import dev.insight.review.ChatFocus
import dev.insight.review.ContextSummaryLauncher
import dev.insight.review.ReviewCanvasFile
import dev.insight.review.ReviewCanvasOwner
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewContextChange
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewPipelineQueue
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewState
import dev.insight.review.ReviewSummarySnapshot
import dev.insight.review.ReviewSummaryTarget
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ScopedSummaryFill
import dev.insight.review.SummaryKind
import dev.insight.review.chatFocus
import dev.insight.review.constructs.ConstructAnalyzer
import dev.insight.review.constructs.ConstructResult
import dev.insight.review.openReviewCanvas
import dev.insight.settings.ChatSettings
import dev.insight.ui.REVIEW_SUMMARIES_NOTIFICATION_GROUP
import dev.insight.ui.notifyWorkbench
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * What the Diff Review and Code Review workspaces share: one conversation and canvas over a [state], the summaries and topics
 * cards and To Chat. A subclass creates the [canvas] and [session], lays out its controls and renders the canvas.
 *
 * On the hub (see [ReviewHubScreen]) the workspace shows its scope above a [tileGrid]: the source tile, which opens the Start page,
 * one tile per view of [viewOptions], and the tile that opens the chat. The tiles' stats follow the workspace through
 * [scheduleTileRefresh].
 */
internal abstract class ReviewWorkspace<S : ReviewSource, T : ReviewState<S>>(
    protected val project: Project,
    val state: T,
    private val vocabulary: ReviewVocabulary,
    protected val complete: CompletionFn? = null,
) : JPanel(BorderLayout()),
    Disposable,
    ReviewCanvasOwner {
    init {
        state.show(CanvasTabKey.SummarySplit)
    }

    protected val scope = uiCoroutineScope(project)
    private var initialSnapshotJob: Job? = null

    internal fun initializeSnapshot(
        context: Any,
        apply: () -> Unit,
    ) {
        cancelInitialSnapshot()
        if (state.isCacheLoaded(context)) {
            apply()
        } else {
            val job =
                scope.launch(start = CoroutineStart.LAZY) {
                    state.preloadCache(context)
                    if (initialSnapshotJob !== coroutineContext.job) return@launch
                    initialSnapshotJob = null
                    apply()
                }
            initialSnapshotJob = job
            job.start()
        }
    }

    protected fun cancelInitialSnapshot() {
        initialSnapshotJob?.cancel()
        initialSnapshotJob = null
    }

    internal suspend fun awaitInitialSnapshot() {
        initialSnapshotJob?.join()
    }

    protected var disposed = false
        private set
    override val isDisposed: Boolean get() = disposed
    override val canvasTitle: String = vocabulary.canvasTitle

    /** What the source tile does: open the panel's Start page. */
    var onOpenSource: () -> Unit = {}

    /** What the chat tile does: show the chat in the tool window. */
    var onOpenChat: () -> Unit = {}

    /** Opens the review hub, e.g. when returning from a subcategory screen. */
    var onOpenHub: () -> Unit = {}

    /** Told when the chat is focused anew, so the side panel can update its title. */
    var onChatChanged: () -> Unit = {}

    /** Pinned to every turn of the chat; see [ChatFocus]. Set by To Chat, which starts a new conversation. */
    var focus: ChatFocus? = null
        private set

    /** The notice that opens a conversation about [focus], or about the whole review when there is none. */
    protected abstract fun chatWelcome(): String

    /** Focuses the chat on [focus]: the conversation starts again with its summaries and evidence pinned. */
    fun focusChat(focus: ChatFocus?) {
        if (disposed) return
        this.focus = focus
        session.restart(chatWelcome())
        chatFocusChanged()
        onChatChanged()
    }

    /** The chat was focused anew (EDT), after its conversation restarted. */
    protected open fun chatFocusChanged() {}

    /** Focuses the chat on [focus] and shows it, for To Chat on a canvas entry. */
    protected fun toChat(focus: ChatFocus) {
        focusChat(focus)
        onOpenChat()
    }

    override fun canvasSelected() = Unit

    abstract override val canvas: NoteCanvas
    abstract val session: ChatConversation
    protected abstract val summaryLauncher: ContextSummaryLauncher

    /** Shown by the panel's Chat page, so it is not part of the workspace's controls. */
    abstract val chat: JComponent

    /** Focused when the panel's Chat page is selected. */
    abstract val chatInput: JComponent
    private val artifactFiles = mutableMapOf<CanvasTabKey, ReviewCanvasFile>()
    val canvasFile = artifactFile(CanvasTabKey.SummarySplit)
    internal val contextSummaryActions =
        ContextSummaryActions(
            ::canFillSummary,
            ::fillSummary,
            matchesDiff = { file -> state.snapshotFiles.any { it.path == file.path && it.contentFingerprint == file.contentFingerprint } },
            generateOwned = { path, kind -> scopedSummaryFill.requestOwned(path, kind) },
            summary = { path, kind -> state.summaries.textFor(path, kind)?.takeIf { it.isNotBlank() } },
            rootSummary = { files ->
                if (!state.refreshing &&
                    files.isNotEmpty() &&
                    state.snapshotFiles.map { it.path to it.contentFingerprint }.toSet() ==
                    files.map { it.path to it.contentFingerprint }.toSet()
                ) {
                    state.summaries.textFor("", SummaryKind.ROOT)?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            },
        )

    protected open fun embeddedReviewContext(location: ReviewCodeLocation): ContextData =
        embeddedPickerEvidence(location, state.snapshotFiles, if (disposed) null else summaryActionsAtCurrentRevision())

    private fun summaryActionsAtCurrentRevision(): ContextSummaryActions {
        val revision = state.revision
        return ContextSummaryActions(
            { path, kind -> state.revision == revision && contextSummaryActions.available(path, kind) },
            { path, kind -> state.revision == revision && contextSummaryActions.generate(path, kind) },
            summary = { path, kind -> if (state.revision == revision) contextSummaryActions.summary(path, kind) else null },
            rootSummary = { files -> if (state.revision == revision) contextSummaryActions.rootSummary(files) else null },
        )
    }

    /** The views of the review, in the order of their tiles; the first is the one selected initially. */
    protected abstract fun viewOptions(): List<ReviewViewOption>

    /** Opens the page of [key]; summaries, topics and grouping are generated only from their page's buttons or a [schedule]. */
    protected open fun openView(key: CanvasTabKey) {
        if (categories.open(key)) return
        when (key) {
            is CanvasTabKey.SummaryPage -> openSummaryPage(key)
            is CanvasTabKey.TopicPage -> openTopics(key)
            is CanvasTabKey.DeepTopicsPage -> openDeepTopics(key)
            is CanvasTabKey.GroupingPage -> openGrouping(key)
            CanvasTabKey.Atoms -> openAtoms()
            is CanvasTabKey.ChartPage -> openCharts(key)
            CanvasTabKey.Constructs -> openConstructs()
            CanvasTabKey.ReportViewer -> openReportViewer()
            is CanvasTabKey.CategoryKey ->
                logger<ReviewWorkspace<*, *>>().error("Review view category $key has no subviews; declare them on its ReviewViewOption")
            else -> {}
        }
    }

    /** Destinations open the whole review; [ScopedReviewDestination]s can also open only the picked files. */
    internal open fun reviewDestinations(): Map<ReviewDestination, () -> Unit> {
        if (disposed || state.refreshing || state.snapshotFiles.isEmpty()) return emptyMap()
        val available = views.map { it.key }.toSet()
        val destinations = linkedMapOf<ReviewDestination, () -> Unit>()

        fun add(
            destination: ReviewDestination,
            key: CanvasTabKey,
        ) {
            if (key in available) destinations[destination] = { if (!disposed && !state.refreshing) openView(key) }
        }
        add(ReviewDestination.SUMMARIES, CanvasTabKey.Summaries)
        if (CanvasTabKey.FileTree in available) {
            destinations[ReviewDestination.HIERARCHY] = { if (!disposed && !state.refreshing) openView(CanvasTabKey.Hierarchy) }
            destinations[ReviewDestination.DOCUMENT] = { if (!disposed && !state.refreshing) openView(CanvasTabKey.Document) }
        }
        if (CanvasTabKey.Summaries in available) {
            summaryDestinations().forEach { (destination, key) ->
                destinations[destination] = { if (!disposed && !state.refreshing) openSummaryPage(key) }
            }
        }
        add(ReviewDestination.TOPICS, CanvasTabKey.Topics)
        add(ReviewDestination.DEEP_TOPICS, CanvasTabKey.DeepTopics)
        add(ReviewDestination.GROUPING, CanvasTabKey.Grouping)
        if (CanvasTabKey.Atoms in available) {
            val paths = state.snapshotFiles.mapTo(hashSetOf()) { it.path }
            destinations[ReviewDestination.ATOMS] =
                ScopedReviewDestination({ context -> context.files.any { it in paths } }) { context ->
                    if (!disposed && !state.refreshing) openAtoms(context?.let(::atomScopeOf))
                }
        }
        add(ReviewDestination.CHARTS, CanvasTabKey.Charts)
        add(ReviewDestination.CONSTRUCTS, CanvasTabKey.Constructs)
        add(ReviewDestination.WALKTHROUGH, CanvasTabKey.Walkthrough)
        add(ReviewDestination.WORDS, CanvasTabKey.Words)
        add(ReviewDestination.METRICS, CanvasTabKey.Metrics)
        add(ReviewDestination.MOVES, CanvasTabKey.Moves)
        if (views.any { view -> view.subViews.orEmpty().any { it.key == CanvasTabKey.HeatmapPage.MATCH } }) {
            val paths = state.snapshotFiles.mapTo(hashSetOf()) { it.path }
            destinations[ReviewDestination.CODE_MATCH] =
                ScopedReviewDestination({ context -> context.files.any { it in paths } }) { context ->
                    if (!disposed && !state.refreshing) openCodeMatch(context)
                }
        }
        // The Report viewer is a hub tool rather than one of the review's views, but it still opens on the review canvas.
        destinations[ReviewDestination.REPORT_VIEWER] = { if (!disposed && !state.refreshing) openReportViewer() }
        return destinations
    }

    /** Opens the review's Code match, scrolled to the picked [context] with its code as the reference when it has some. */
    protected open fun openCodeMatch(context: CodeContext?) = openView(CanvasTabKey.HeatmapPage.MATCH)

    /** The stats of the source tile, read from values in memory like those of the views; see [ReviewViewOption.stats]. */
    protected open fun sourceStats(): List<ReviewTileStat> = emptyList()

    /** Built on first use, after the subclass has initialized what [viewOptions] reads. */
    private val views: List<ReviewViewOption> by lazy { viewOptions() }

    /** Subviews of the Summaries category; the Diff review adds its Diff page. */
    protected open fun summarySubViews(): List<ReviewViewOption> =
        listOf(
            ReviewViewOption(
                CanvasTabKey.SummarySplit,
                "Split",
                "The file tree beside aligned summaries; hover a row to match it with its summary",
            ),
            ReviewViewOption(
                CanvasTabKey.SummaryOutline,
                "Outline",
                vocabulary.summariesOutlineTooltip,
            ),
            ReviewViewOption(
                CanvasTabKey.SummaryExplorer,
                "Explorer",
                "Browse one level of summaries at a time, with Back and breadcrumbs",
            ),
            ReviewViewOption(
                CanvasTabKey.SummaryTree,
                "Tree",
                "Follow linked summary parts from left to right; fold branches and unfold file diffs",
            ),
        )

    /** The summary pages the destinations open, in order; the Diff review adds its Diff page. */
    protected open fun summaryDestinations(): Map<ReviewDestination, CanvasTabKey.SummaryPage> =
        mapOf(
            ReviewDestination.OUTLINE to CanvasTabKey.SummaryOutline,
            ReviewDestination.EXPLORER to CanvasTabKey.SummaryExplorer,
            ReviewDestination.SPLIT to CanvasTabKey.SummarySplit,
            ReviewDestination.TREE to CanvasTabKey.SummaryTree,
        )

    /** Subviews of the Topics category. */
    protected fun topicSubViews(): List<ReviewViewOption> =
        CanvasTabKey.TopicPage.entries.map { page ->
            val hint =
                when (page) {
                    CanvasTabKey.TopicPage.HIERARCHY -> "Read topics from broad to specific with each file's summary"
                    CanvasTabKey.TopicPage.TREE -> "Expand topics and subtopics to see their summaries and files"
                    CanvasTabKey.TopicPage.RADAR -> "Compare how many ${vocabulary.radarLines} each topic contains"
                    CanvasTabKey.TopicPage.DOCUMENT -> "Read files in topic order alongside their summaries"
                }
            ReviewViewOption(page, page.mode.label, hint)
        }

    /** Subviews of the Deep topics category. */
    protected fun deepTopicSubViews(): List<ReviewViewOption> =
        CanvasTabKey.DeepTopicsPage.entries.map { page ->
            val hint =
                when (page) {
                    CanvasTabKey.DeepTopicsPage.HIERARCHY -> "Read topics from broad to specific with each symbol’s summary"
                    CanvasTabKey.DeepTopicsPage.TREE -> "Expand topics and subtopics to explore their symbols"
                    CanvasTabKey.DeepTopicsPage.RADAR -> "Compare how many source lines each topic contains"
                    CanvasTabKey.DeepTopicsPage.DOCUMENT -> "Read source files with annotations beside their declarations"
                }
            ReviewViewOption(page, page.mode.label, hint)
        }

    /** Subviews of the File tree category. */
    protected fun fileTreeSubViews(): List<ReviewViewOption> =
        listOf(
            ReviewViewOption(
                CanvasTabKey.Hierarchy,
                "Hierarchy",
                "Browse folders from broad to specific, with each file's summary",
            ),
            ReviewViewOption(
                CanvasTabKey.ChartTree,
                ChartType.TREE.label(vocabulary == ReviewVocabulary.DIFF),
                ChartType.TREE.hint(vocabulary == ReviewVocabulary.DIFF),
            ),
            ReviewViewOption(
                CanvasTabKey.Document,
                "Document",
                "Read each file in folder order alongside its summary and folder cards",
            ),
        )

    /** Subviews of the Charts category. */
    protected fun chartSubViews(): List<ReviewViewOption> =
        ChartType.entries
            .filter { it != ChartType.TREE }
            .map { type ->
                ReviewViewOption(
                    type.toTabKey(),
                    type.label(vocabulary == ReviewVocabulary.DIFF),
                    type.hint(
                        vocabulary == ReviewVocabulary.DIFF,
                    ),
                )
            }

    /** Subviews of the Metrics category. */
    protected fun metricSubViews(): List<ReviewViewOption> =
        CanvasTabKey.MetricPage.entries.map { page ->
            val hint =
                when (page) {
                    CanvasTabKey.MetricPage.METRICS -> vocabulary.metricsTotalsHint
                    CanvasTabKey.MetricPage.COMPLEXITY -> vocabulary.metricsComplexityHint
                    CanvasTabKey.MetricPage.TREND -> "Plot how a metric changes across a Git commit range"
                }
            ReviewViewOption(page, page.label, hint)
        }

    /** Subviews of the Heatmap category. */
    protected fun heatmapSubViews(): List<ReviewViewOption> =
        CanvasTabKey.HeatmapPage.entries.map { page ->
            val hint =
                when (page) {
                    CanvasTabKey.HeatmapPage.HEATMAP -> vocabulary.heatmapHint
                    CanvasTabKey.HeatmapPage.MATCH -> vocabulary.codeMatchHint
                }
            ReviewViewOption(page, page.label, hint)
        }

    /**
     * Loads the review's source when a view needs it, set by the panel while the source is only listed. Cleared once the
     * review shows a loaded source; null for a review whose source loads as soon as it is chosen.
     */
    var sourceLoader: ReviewSourceLoader? = null
        set(value) {
            field = value
            if (!disposed) sourceLoadChanged()
        }

    /** The view to open once the source the hub waits for has loaded; see [openViewAfterLoad]. */
    private var viewAfterLoad: CanvasTabKey? = null

    /** Whether the hub waits for its source to be loaded on demand: tiles stay enabled and start the load. */
    protected val awaitsSourceLoad: Boolean get() = state.refreshing && sourceLoader != null

    /** The source started or stopped loading, or [sourceLoader] changed (EDT). */
    open fun sourceLoadChanged() = updateViewTiles()

    /** Starts loading the source the hub waits for, unless it is loading already. */
    protected fun startSourceLoad() {
        val loader = sourceLoader?.takeIf { awaitsSourceLoad } ?: return
        if (!loader.isLoading()) loader.start()
        sourceLoadChanged()
    }

    /** Opens [key], first loading the source when the hub waits for it and the view reads the files. */
    private fun requestView(key: CanvasTabKey) {
        if (awaitsSourceLoad && readsSource(key)) {
            viewAfterLoad = key
            startSourceLoad()
        } else {
            openView(key)
        }
    }

    /** Whether the page of [key] reads the source; category screens only show their subviews' tiles. */
    protected open fun readsSource(key: CanvasTabKey): Boolean = key !is CanvasTabKey.CategoryKey && key != CanvasTabKey.ReportViewer

    /** Opens the view whose tile started the load that has now applied (EDT). */
    fun openViewAfterLoad() {
        val key = viewAfterLoad ?: return
        viewAfterLoad = null
        if (!disposed && !state.refreshing) openView(key)
    }

    /** Forgets the view waiting for a load that failed or was cancelled. */
    fun dropViewAfterLoad() {
        viewAfterLoad = null
    }

    /** Whether the view tiles open, and why not (null while they do); the one place the reason is dropped when enabled. */
    private fun tileAvailability(): Pair<Boolean, String?> {
        if (awaitsSourceLoad) return true to null
        val enabled = !state.refreshing && state.snapshotFiles.isNotEmpty()
        val reason = if (state.refreshing) "Loading the files; the views open once they are loaded" else vocabulary.noFiles
        return enabled to reason.takeUnless { enabled }
    }

    private val categories =
        ReviewCategoryRegistry(
            project = project,
            vocabulary = vocabulary,
            parentDisposable = this,
            isDisposed = { disposed },
            enabledState = ::tileAvailability,
            selectedCanvasKey = { canvas.selectedKey },
            onOpenView = ::requestView,
            onSelectCategory = { key -> tileGrid.setSelected(viewTileId(key)) },
            onBackToHub = { onOpenHub() },
            viewsProvider = { views },
        )

    /** Returns the [ReviewCategoryScreen] for a category [key] among the [viewOptions]. */
    internal fun categoryScreen(key: CanvasTabKey): ReviewCategoryScreen = categories.screen(key)

    /** The source tile, a tile per view, and the chat tile; the selected one follows the view page shown in the editor. */
    val tileGrid: ReviewTileGrid by lazy {
        ReviewTileGrid(
            listOf(ReviewTile(SOURCE_TILE, vocabulary.sourceTitle, vocabulary.sourceHint) { onOpenSource() }) +
                views.map { option ->
                    ReviewTile(viewTileId(option.key), option.label, option.tooltip) {
                        tileGrid.setSelected(viewTileId(option.key))
                        requestView(option.key)
                    }
                } +
                ReviewTile(CHAT_TILE, "Open chat", vocabulary.chatHint) {
                    // The chat's tools read the files.
                    startSourceLoad()
                    onOpenChat()
                },
            accessibleName = "${vocabulary.canvasTitle} views",
        ).apply { setSelected(viewTileId(views.first().key)) }
    }

    /** Selects the tile of the view on [key]'s page; pages that are not views leave the selection as it is. */
    private fun showView(key: CanvasTabKey) {
        when {
            views.any { it.key == key } -> tileGrid.setSelected(viewTileId(key))
            else -> categories.selectSubView(key)?.let { parent -> tileGrid.setSelected(viewTileId(parent)) }
        }
    }

    /**
     * The workspace's controls on the hub: [scopeLabel] above the tiles, and below them a small button that empties the canvas
     * with [clear].
     */
    protected fun tileArea(
        scopeLabel: JComponent,
        clear: () -> Unit,
    ): JComponent =
        JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            border = JBUI.Borders.empty(8, 4, 4, 4)
            add(scopeLabel, BorderLayout.NORTH)
            add(
                JBScrollPane(
                    tileGrid,
                    ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                    ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
                ).apply {
                    border = JBUI.Borders.empty()
                    isOpaque = false
                    viewport.isOpaque = false
                },
                BorderLayout.CENTER,
            )
            add(
                JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                    add(
                        JButton("Clear canvas").apply {
                            font = JBFont.small()
                            toolTipText = "Remove the notes, cards and views from the canvas; summaries and topics are kept"
                            addActionListener { clear() }
                        },
                    )
                },
                BorderLayout.SOUTH,
            )
        }

    /**
     * View tiles open only while the review has files and is not refreshing, or while it waits for an on-demand load that
     * they start; the reason shows on the disabled tiles.
     */
    protected fun updateViewTiles() {
        val (enabled, reason) = tileAvailability()
        views.forEach {
            tileGrid.setTileEnabled(viewTileId(it.key), enabled, reason)
        }
        categories.updateEnabled(enabled, reason)
        scheduleTileRefresh()
    }

    /** Coalesces canvas updates while a run saves summaries or topics; the timer renders the last save too. */
    private val canvasTimer =
        Timer(CANVAS_REFRESH_MS) {
            // scheduleCanvasRefresh already queued the tile stats for these changes.
            if (!disposed) summariesChanged(refreshTileStats = false)
        }.apply { isRepeats = false }

    /** Coalesces the tile stats updates of a burst of changes, such as a run saving summaries. */
    private val tileTimer = Timer(TILE_REFRESH_MS) { refreshTiles() }.apply { isRepeats = false }

    /** Updates the tiles' stats shortly, once for every call within [TILE_REFRESH_MS]. */
    protected fun scheduleTileRefresh() {
        if (!disposed) tileTimer.restart()
    }

    /** The ready summary of the whole source, or null while none is written or restored. */
    internal fun overviewSummary(): String? {
        val summaries = state.summaries.reading
        val root = summaries.tree.nodes.firstOrNull() ?: return null
        return summaries.text(root.id)?.takeIf { it.isNotBlank() }
    }

    /** Told the [overviewSummary] whenever the tiles refresh; the hub shows it. */
    var onOverviewChanged: (String?) -> Unit = {}

    /** Sets every tile's stats now; they read values in memory only (EDT). Internal for tests. */
    internal fun refreshTiles() {
        if (disposed) return
        onOverviewChanged(overviewSummary())
        val grid = tileGrid
        // While the hub waits for its source, the state still describes the previous one, if any.
        val waiting = awaitsSourceLoad
        grid.setStats(SOURCE_TILE, if (waiting) emptyList() else sourceStats())
        views.forEach { grid.setStats(viewTileId(it.key), if (waiting) emptyList() else it.stats()) }
        // Questions and answers only: the welcome, notices and tool steps are not counted.
        grid.setStats(
            CHAT_TILE,
            chatStats(session.messages.count { it.role == ChatRole.USER || it.role == ChatRole.ASSISTANT }, session.busy),
        )
        categories.refreshStats()
    }

    private fun artifactFile(key: CanvasTabKey): ReviewCanvasFile =
        artifactFiles.getOrPut(key) {
            ReviewCanvasFile(
                object : ReviewCanvasOwner {
                    override val canvas get() = this@ReviewWorkspace.canvas.editorPage(key)
                    override val isDisposed get() = disposed
                    override val canvasTitle get() = this@ReviewWorkspace.canvasTitle

                    override fun canvasSelected() {
                        this@ReviewWorkspace.canvas.selectPage(key)
                        this@ReviewWorkspace.showView(key)
                        this@ReviewWorkspace.canvasSelected()
                    }
                },
            )
        }

    private fun updateArtifactFiles() {
        val manager = FileEditorManager.getInstance(project)
        artifactFiles.entries.removeIf { (key, file) ->
            if (key in canvas.pageKeys) {
                val name = canvas.pageTitle(key)
                if (file.name != "$canvasTitle: $name") {
                    file.renameReview(name)
                    manager.updateFilePresentation(file)
                }
                false
            } else {
                manager.closeFile(file)
                if (file !== canvasFile) file.setValid(false)
                file !== canvasFile
            }
        }
    }

    private fun openArtifact(
        key: CanvasTabKey,
        focus: Boolean = true,
    ) {
        if (disposed || key !in canvas.pageKeys) return
        val file = artifactFile(key)
        updateArtifactFiles()
        openReviewCanvas(project, file, focus)
    }

    protected abstract fun renderCanvas()

    /** Empties the state's snapshot when the workspace is disposed. */
    protected abstract fun clearSnapshot()

    /** The workspace's controls, updated when the chat or a background run changes; see [followSession]. */
    private var updateControls: () -> Unit = {}

    /** Follows the chat: [before] runs first on every change, then the controls and cards are updated. */
    protected fun followSession(
        before: () -> Unit = {},
        updateControls: () -> Unit,
    ): Disposable {
        this.updateControls = updateControls
        canvas.atomsActions = atoms.actions
        Disposer.register(this, atoms)
        canvas.reviewDestinations = ::reviewDestinations
        canvas.onTopicSummariesFinished = {
            SwingUtilities.invokeLater {
                if (!disposed) {
                    scopedSummaryFill.resume()
                    summariesChanged()
                }
            }
        }
        canvas.embeddedReviewContext = ::embeddedReviewContext
        canvas.onPageFocused = {
            showView(it)
            openArtifact(it)
        }
        canvas.onPagesChanged = {
            updateArtifactFiles()
        }
        canvas.onRemoveTopicView = { key ->
            state.hide(key)
            renderCanvas()
        }
        canvas.onRemoveCharts = { key ->
            state.hide(key)
            renderCanvas()
        }
        canvas.onRemoveReportViewer = {
            state.hide(CanvasTabKey.ReportViewer)
            renderCanvas()
        }
        canvas.onRemoveConstructs = {
            state.hide(CanvasTabKey.Constructs)
            renderCanvas()
        }
        canvas.onOpenConstructFile = { path, line ->
            val file = state.snapshotFiles.firstOrNull { it.path == path }
            findSourceFile(project, path, file?.absolutePath)?.let { virtualFile ->
                OpenFileDescriptor(project, virtualFile, (line - 1).coerceAtLeast(0), 0).navigate(true)
            }
        }
        canvas.onReportViewerChanged = { scheduleTileRefresh() }
        return session.subscribe {
            before()
            scopedSummaryFill.resume()
            updateControls()
            // A busy turn notifies on every request and tool call; its saves refresh the cards through the run timer.
            if (session.busy) scheduleCanvasRefresh() else summariesChanged()
            scheduleTileRefresh()
        }
    }

    fun openCanvas(focus: Boolean = false) {
        if (disposed) return
        openArtifact(canvas.selectedKey ?: CanvasTabKey.SummarySplit, focus)
    }

    fun highlight(paths: Set<String>) {
        canvas.highlight(paths)
    }

    private var generatingReviewSummaries = false

    private val summariesAvailable: Boolean get() =
        !disposed &&
            !state.refreshing &&
            !workBusy &&
            !canvas.topicSummariesRunning &&
            state.snapshotFiles.isNotEmpty()

    protected val scopedSummaryFill by lazy {
        ScopedSummaryFill(
            summaryLauncher,
            { state.summaries },
            { summariesAvailable },
            beginSave = { state.scopedSummarySave(ReviewSummaryTarget.ORDINARY, isClosed = { disposed }) },
            changed = { if (!disposed) summariesChanged() },
            failed = ::showScopedSummaryFailure,
        )
    }

    protected fun beginTopicSummarySave(target: ReviewSummaryTarget) =
        state.scopedSummarySave(target, isClosed = { disposed }, onSaved = { summariesChanged() })

    private fun showScopedSummaryFailure(failure: ScopedSummaryFill.Failure) {
        if (disposed || project.isDisposed) return
        val revision = state.revision
        val targets = failure.targets.joinToString(limit = 3) { it.label }
        val remaining = if (failure.missingCount == 1) "1 summary still missing" else "${failure.missingCount} summaries still missing"
        logger<ReviewWorkspace<*, *>>().warn("Summarizing $targets failed: ${failure.reason}")
        notifyWorkbench(
            project,
            "Summary generation incomplete",
            "$targets · $remaining. ${failure.reason.take(500)}",
            NotificationType.WARNING,
            REVIEW_SUMMARIES_NOTIFICATION_GROUP,
        ) {
            addAction(
                object : NotificationAction(InsightBundle.message("action.inline.retry")) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT

                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabled = state.revision == revision && summariesAvailable
                    }

                    override fun actionPerformed(
                        e: AnActionEvent,
                        notification: Notification,
                    ) {
                        if (state.revision == revision && summariesAvailable) {
                            notification.expire()
                            failure.targets.forEach { fillSummary(it.path, it.kind) }
                        }
                    }
                },
            )
        }
    }

    internal fun canFillSummary(
        path: String,
        kind: SummaryKind,
    ): Boolean = scopedSummaryFill.canFill(path, kind)

    internal fun fillSummary(
        path: String,
        kind: SummaryKind,
    ): Boolean = scopedSummaryFill.request(path, kind)

    protected val canSummarize: Boolean get() = summariesAvailable && !scopedSummaryFill.busy

    protected fun summarize() {
        startPipeline(ReviewPipeline.SUMMARIES)
    }

    protected fun clearOriginalSummaries() {
        scopedSummaryFill.cancel()
        state.clearSummaries()
        summariesChanged()
    }

    /** The evidence vocabulary of progress titles: "code" or "change". */
    protected abstract val subject: String

    /**
     * Runs [pipeline] on the current source, off the EDT; never [ReviewPipeline.ATOMS], which the Atoms page runs. Returns
     * the run's report when it left work undone, or null when it completed, had nothing to do or was declined.
     */
    protected abstract suspend fun runPipeline(pipeline: ReviewPipeline): String?

    /** The pipeline in progress; the review runs one at a time, apart from its chat. */
    private var work: Job? = null

    internal val workBusy: Boolean get() = work?.isActive == true

    /**
     * Starts [run] in the background under the IDE progress [title], unless other work is running. Failures are reported in a
     * notification; cancelling the progress stops the run.
     */
    private fun startWork(
        title: String,
        run: suspend () -> Unit,
    ): Job? {
        if (disposed || workBusy) return null
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val self = coroutineContext.job
                try {
                    withBackgroundProgress(project, title) { withContext(Dispatchers.Default) { run() } }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger<ReviewWorkspace<*, *>>().warn("$title failed", e)
                    if (!disposed) {
                        notifyWorkbench(
                            project,
                            "$title failed",
                            describeChatFailure(e).take(500),
                            NotificationType.ERROR,
                            REVIEW_SUMMARIES_NOTIFICATION_GROUP,
                        )
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.EDT) { workEnded(self) }
                }
            }
        work = job
        job.start()
        if (!disposed) {
            updateControls()
            summariesChanged()
        }
        return job
    }

    private fun workEnded(job: Job) {
        if (work !== job) return
        work = null
        runningPipeline = null
        generatingReviewSummaries = false
        if (disposed) return
        stopCanvasRefresh()
        workFinished()
        updateControls()
        summariesChanged()
    }

    /** A background run ended (EDT), before the cards update. */
    protected open fun workFinished() {}

    /** Cancels the pipeline in progress. */
    protected fun stopWork() {
        work?.cancel()
    }

    /**
     * Runs [pipeline] now in the background, unless the review cannot summarize at the moment; an incomplete run reports what is
     * left in a notification. Unlike [schedule], it runs even when the pipeline is done, which regenerates its result.
     */
    internal fun startPipeline(pipeline: ReviewPipeline): Job? {
        if (!canSummarize) return null
        if (pipeline == ReviewPipeline.ATOMS) return atoms.start(wholeReview = true)
        runningPipeline = pipeline
        return startWork(pipeline.progressTitle(subject)) {
            val report = runPipeline(pipeline) ?: return@startWork
            withContext(Dispatchers.EDT) {
                if (!disposed) {
                    notifyWorkbench(
                        project,
                        "${pipeline.label} incomplete",
                        report.take(800),
                        NotificationType.WARNING,
                        REVIEW_SUMMARIES_NOTIFICATION_GROUP,
                    )
                }
            }
        }.also { if (it == null) runningPipeline = null }
    }

    /** Puts the summaries card on the canvas and shows it; the summaries are generated from the card or a [schedule]. */
    fun openSummaries() = openSummaryPage(CanvasTabKey.SummarySplit)

    private fun openSummaryPage(key: CanvasTabKey.SummaryPage) {
        state.show(key)
        renderCanvas()
        showCanvas { canvas.focusCard(key) }
    }

    /** Hides the canvas page [key] and rebuilds the canvas. */
    protected fun removePage(key: CanvasTabKey) {
        state.hide(key)
        renderCanvas()
    }

    /**
     * Opens the summaries in the Tree view on the route to [path], a relative or absolute file path; false when the file is not in
     * the review. Like [openSummaries], it generates nothing.
     */
    fun showInSummaryTree(path: String): Boolean {
        if (disposed || state.snapshotFiles.none { it.path == path || it.absolutePath == path }) return false
        state.show(CanvasTabKey.SummaryTree)
        renderCanvas()
        showCanvas { canvas.showSummariesInTree(path) }
        return true
    }

    /** Puts the chart page [key] on the canvas and shows it; its charts are computed from the files in scope, not generated. */
    fun openCharts(key: CanvasTabKey.ChartPage = CanvasTabKey.ChartLines) {
        state.show(key)
        renderCanvas()
        showCanvas { canvas.focusCard(key) }
    }

    /** Puts the Report viewer page on the canvas and shows it. */
    fun openReportViewer() {
        state.show(CanvasTabKey.ReportViewer)
        renderCanvas()
        showCanvas { canvas.focusReportViewer() }
    }

    private var constructsJob: Job? = null
    private var constructsAnalyzedRevision = -1
    private var constructsRunningRevision = -1
    private var constructsResult: ConstructResult? = null

    /** Puts the Constructs page on the canvas, scans the files in scope with PSI, and focuses it. */
    fun openConstructs() {
        state.show(CanvasTabKey.Constructs)
        analyzeConstructs()
        renderCanvas()
        showCanvas { canvas.focusConstructs() }
    }

    private fun analyzeConstructs() {
        if (disposed || state.refreshing) return
        val revision = state.revision
        if (revision == constructsAnalyzedRevision || revision == constructsRunningRevision) return
        val files = state.snapshotFiles
        constructsJob?.cancel()
        constructsRunningRevision = revision
        constructsResult = ConstructResult.Loading
        constructsJob =
            scope.launch {
                val result =
                    try {
                        ConstructResult.Ready(
                            withBackgroundProgress(project, "Scanning constructs") {
                                withContext(Dispatchers.Default) {
                                    val job = currentCoroutineContext().job
                                    ConstructAnalyzer(project).analyze(files) {
                                        job.ensureActive()
                                    }
                                }
                            },
                        )
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        ConstructResult.Failed("Construct scan cancelled.")
                    } catch (e: Throwable) {
                        if (e is com.intellij.openapi.diagnostic.ControlFlowException || e is VirtualMachineError) throw e
                        logger<ReviewWorkspace<*, *>>().warn("Construct analysis failed", e)
                        ConstructResult.Failed(e.message ?: e.javaClass.simpleName)
                    }
                if (disposed) return@launch
                if (constructsRunningRevision == revision) constructsRunningRevision = -1
                if (state.revision != revision) return@launch
                constructsAnalyzedRevision = revision
                constructsResult = result
                canvas.updateConstructs(constructsCard())
                scheduleTileRefresh()
            }
    }

    protected fun constructsCard(): ConstructsCard? {
        if (!state.isShown(CanvasTabKey.Constructs)) return null
        if (!state.refreshing && state.revision != constructsAnalyzedRevision && state.revision != constructsRunningRevision) {
            analyzeConstructs()
        }
        return ConstructsCard(
            files = state.snapshotFiles,
            result = constructsResult ?: ConstructResult.Loading,
            isDiff = vocabulary == ReviewVocabulary.DIFF,
            revision = state.revision,
        )
    }

    protected fun constructsStats(): List<ReviewTileStat> {
        if (constructsAnalyzedRevision != state.revision) return emptyList()
        val ready = constructsResult as? ConstructResult.Ready ?: return emptyList()
        val total = ready.report.totalRanges
        val fileCount = ready.report.filesWithConstructs.size
        return listOf(countStat(total, "occurrence"), countStat(fileCount, "file"))
    }

    fun openTopics(key: CanvasTabKey.TopicPage = CanvasTabKey.TopicPage.HIERARCHY) {
        state.show(key)
        renderCanvas()
        showCanvas { canvas.focusCard(key) }
    }

    fun openDeepTopics(key: CanvasTabKey.DeepTopicsPage = CanvasTabKey.DeepTopicsPage.HIERARCHY) {
        state.show(key)
        renderCanvas()
        showCanvas { canvas.focusCard(key) }
    }

    private fun openGrouping(key: CanvasTabKey.GroupingPage) {
        state.show(key)
        renderCanvas()
        showCanvas { canvas.focusCard(key) }
    }

    protected abstract fun createAtomsMode(): AtomsMode<S>

    protected val atoms: AtomsController<S> by lazy {
        AtomsController(
            project = project,
            scope = scope,
            state = state,
            mode = createAtomsMode(),
            completionOverride = complete,
            isDisposed = { disposed },
            updateCard = { canvas.updateAtoms(it) },
            renderCanvas = ::renderCanvas,
            openWholeReview = { openAtoms() },
            onChanged = {
                scheduleTileRefresh()
                // A scheduled Atoms run that ends lets the next pipeline start.
                runScheduled()
            },
        )
    }

    /**
     * Shows the experimental Atoms page for [scope], or for the whole review when null; its summaries are written only from
     * its Generate button or the Start page's Atoms pipeline.
     */
    fun openAtoms(scope: AtomScope? = null) {
        state.atomsView.scope = scope
        state.show(CanvasTabKey.Atoms)
        renderCanvas()
        showCanvas { canvas.focusAtoms() }
        atoms.restore()
    }

    internal fun startAtoms(fresh: Boolean = false): Job? = atoms.start(fresh)

    protected fun atomsCard(): AtomsContent? = atoms.content()

    /** "written / total" atom units of the files unchanged since they were summarized; nothing before the first run. */
    protected fun atomStats(): List<ReviewTileStat> {
        val shown = state.atoms.shownFor(state.snapshotFiles) ?: return emptyList()
        if (shown.total == 0) return emptyList()
        return listOf(ReviewTileStat("${tileCount(shown.count)} / ${tileCount(shown.total)}", "atoms summarized"))
    }

    private val pipelines = ReviewPipelineQueue()
    private var pipelineCheck = false

    /** The pipeline whose background run is in progress, if any. */
    protected var runningPipeline: ReviewPipeline? = null
        private set

    /** The pipelines still waiting to run; see [schedule]. */
    val scheduledPipelines: Set<ReviewPipeline> get() = pipelines.scheduled

    /**
     * Runs [scheduled] one after another in the background, or Atoms through its own run on the whole review, each once
     * other runs, the canvas, and the Atoms run are idle and the source is loaded. Pipelines with nothing left to generate are skipped
     * rather than regenerated.
     */
    fun schedule(scheduled: Collection<ReviewPipeline>) {
        if (disposed) return
        pipelines.schedule(scheduled)
        runScheduled()
    }

    /** Starts the next scheduled pipeline when the review is ready; deferred, so it never starts from within a state notification. */
    protected fun runScheduled() {
        if (pipelineCheck || disposed || pipelines.scheduled.isEmpty()) return
        pipelineCheck = true
        SwingUtilities.invokeLater {
            pipelineCheck = false
            if (disposed) return@invokeLater
            pipelines.next(canSummarize && !atoms.running) { state.isDone(it) }?.let {
                // Nothing to run on: go on with the next pipeline.
                if (startPipeline(it) == null) runScheduled()
            }
        }
    }

    /**
     * Stops the background run before a source refresh; the pipeline it interrupts runs again, continuing on the new source.
     */
    protected fun stopWorkForRefresh() {
        runningPipeline?.takeIf { workBusy }?.let { pipelines.schedule(listOf(it)) }
        runningPipeline = null
        stopWork()
    }

    /**
     * Drops every scheduled pipeline, including one a refresh queued again. Call it after invalidating for a source adopted
     * from elsewhere (a scoped view, a captured diff): pipelines scheduled for the previous source must not run on it.
     */
    internal fun dropScheduledPipelines() {
        pipelines.clear()
    }

    /**
     * Stops every run that works on the previous source (chat turn, background run, scoped and targeted fills,
     * resummarizations) and clears the flags that gate the controls, so views and pipelines can start again once the source
     * reloads. The pipeline that was running is queued again.
     */
    protected fun stopRunningWork(stopChat: () -> Unit) {
        scopedSummaryFill.cancel()
        canvas.stopSummaryRuns()
        stopWorkForRefresh()
        stopChat()
        generatingReviewSummaries = false
    }

    /** Focusing a page opens its regular IDE editor tab. */
    protected fun showCanvas(focus: () -> Unit) {
        if (!disposed) focus()
    }

    protected fun summariesCard(snapshot: ReviewSummarySnapshot): SummariesCard? {
        val pages = state.visibleSummaryPages
        if (pages.isEmpty()) return null
        return SummariesCard(snapshot, canSummarize, pages)
    }

    protected fun chartsCard(snapshot: ReviewSummarySnapshot): ChartsCard? {
        val pages = state.visibleChartPages
        if (pages.isEmpty()) return null
        return ChartsCard(
            summarySnapshot = snapshot,
            revision = state.revision,
            pages = pages,
            topics = state.topics,
            topicSummaries = state.topicSummaries,
            grouping = state.grouping,
            groupingSummaries = state.groupingSummaries,
        )
    }

    protected fun reportViewerCard(): ReportViewerCard? =
        if (!state.isShown(CanvasTabKey.ReportViewer)) null else ReportViewerCard(state.snapshotFiles, state.summaries.tree, state.revision)

    protected fun topicsCard(): TopicsCard? =
        state.visibleTopicPages.takeIf { it.isNotEmpty() }?.let { pages ->
            TopicsCard(state.topics, state.summaries, canSummarize, state.topicSummaries, pages)
        }

    protected fun groupingCard(): TopicsCard? =
        state.visibleGroupingPages.takeIf { it.isNotEmpty() }?.let { pages ->
            TopicsCard(state.grouping, state.summaries, canSummarize, state.groupingSummaries, pages)
        }

    /** Snapshot of the current summary state and pending fills for cards and extensions. */
    protected fun summarySnapshot(): ReviewSummarySnapshot {
        val summaries = state.summaries
        return ReviewSummarySnapshot(
            summaries = summaries,
            running = generatingReviewSummaries && workBusy,
            canGenerate = summariesAvailable,
            pendingIds = scopedSummaryFill.pendingIds(summaries),
            pendingFiles = scopedSummaryFill.pendingFiles,
        )
    }

    /** Routes context run events to the shared canvas update and fill cancellation lifecycle. */
    protected fun handleContextChange(change: ReviewContextChange) {
        when (change) {
            ReviewContextChange.SOURCE -> renderCanvas()
            ReviewContextChange.SUMMARIES_STARTED -> {
                generatingReviewSummaries = true
                scopedSummaryFill.cancel()
                renderCanvas()
            }
            ReviewContextChange.TOPICS_STARTED -> canvas.updateTopics(topicsCard())
            ReviewContextChange.GROUPING_STARTED -> canvas.updateGrouping(groupingCard())
            ReviewContextChange.TOPIC_SUMMARIES_STARTED, ReviewContextChange.GROUPING_SUMMARIES_STARTED -> {
                scopedSummaryFill.cancel()
                summariesChanged()
            }
            ReviewContextChange.SUMMARIES_SAVED, ReviewContextChange.TOPIC_ASSIGNED, ReviewContextChange.GROUPING_ASSIGNED ->
                scheduleCanvasRefresh()
        }
    }

    /** Redraws the cards soon, once for a burst of saves or session updates. */
    protected open fun scheduleCanvasRefresh() {
        if (disposed) return
        if (!canvasTimer.isRunning) canvasTimer.start()
        scheduleTileRefresh()
    }

    /** Cancels any pending throttled canvas refresh (e.g. when a pipeline ends). */
    protected fun stopCanvasRefresh() {
        canvasTimer.stop()
    }

    /** The topics and grouping cards show the file summaries too, so they follow every summary and chat update. */
    protected open fun summariesChanged(
        snapshot: ReviewSummarySnapshot = summarySnapshot(),
        refreshTileStats: Boolean = true,
    ) {
        canvasTimer.stop()
        canvas.updateSummaries(summariesCard(snapshot))
        canvas.updateCharts(chartsCard(snapshot))
        canvas.updateConstructs(constructsCard())
        canvas.updateReportViewer(reportViewerCard())
        canvas.updateTopics(topicsCard())
        canvas.updateGrouping(groupingCard())
        atoms.changed()
        runScheduled()
        if (refreshTileStats) scheduleTileRefresh()
    }

    /** The focus of a To Chat on the files and folders [entries] of the review; null when they reach no file. */
    fun focusOn(entries: List<String>): ChatFocus? = chatFocus(entries, state.snapshotFiles.map { it.path }, state.summaries)

    override fun dispose() {
        disposed = true
        constructsJob?.cancel()
        scopedSummaryFill.cancel()
        pipelines.clear()
        onChatChanged = {}
        onOpenSource = {}
        onOpenChat = {}
        onOverviewChanged = {}
        tileTimer.stop()
        canvasTimer.stop()
        canvas.onPageFocused = {}
        canvas.onPagesChanged = {}
        canvas.onRemoveCharts = {}
        canvas.onRemoveConstructs = {}
        canvas.onOpenConstructFile = { _, _ -> }
        canvas.onRemoveReportViewer = {}
        canvas.onReportViewerChanged = {}
        canvas.onTopicSummariesFinished = {}
        canvas.atomsActions = AtomsCanvasActions()
        artifactFiles.values.forEach {
            FileEditorManager.getInstance(project).closeFile(it)
            it.setValid(false)
        }
        artifactFiles.clear()
        session.discard()
        scope.cancel()
        clearSnapshot()
        state.clearNotes()
        state.closeCache()
        state.refreshing = true
        canvas.showNotes(CanvasState(emptyList()))
        canvas.removeAll()
        removeAll()
    }

    internal companion object {
        const val CANVAS_REFRESH_MS = 1000
    }
}

/**
 * Reads PSI with [read] in a background read action, then runs [apply] on the EDT after [current] checks the review. With
 * [changed], an edit to PSI in between fails the call with that message, as the result may no longer match the source.
 */
internal suspend fun <V, R> readPsiThen(
    project: Project,
    current: () -> Unit,
    changed: String?,
    read: () -> V,
    apply: (V) -> R,
): R {
    fun stamp() = PsiModificationTracker.getInstance(project).modificationCount
    val (value, before) = withContext(Dispatchers.Default) { readAction { read() to stamp() } }
    return withContext(Dispatchers.EDT) {
        current()
        if (changed != null && before != stamp()) throw ToolInputException(changed)
        apply(value)
    }
}

internal const val SYMBOLS_CHANGED = "Source changed during symbol discovery. Retry with current source."
internal const val NOTES_CHANGED = "Source changed while resolving notes. Retry with current source."

/**
 * The Atoms scope of a picked [context]: its files, and for a directory every file under it. Named by the file or
 * directory path, else by the scope's label, such as a topic's.
 */
internal fun atomScopeOf(context: CodeContext): AtomScope {
    val directory = context.path?.takeIf { context.kind == ContextScopeKind.DIRECTORY }
    val label =
        when {
            directory != null -> "${directory.ifEmpty { "." }}/"
            context.kind == ContextScopeKind.FILE || context.kind == ContextScopeKind.FILE_DIFF -> context.path ?: context.label
            else -> context.files.singleOrNull() ?: context.label
        }
    return AtomScope(label, context.files.toSet(), directory)
}

/** Resolves the workspace's [override] completion (tests) or creates the configured model's client on IO. */
internal suspend fun resolveCompletion(override: CompletionFn?): CompletionFn =
    override ?: withContext(Dispatchers.IO) { ChatSettings.getInstance().createClient()::complete }
