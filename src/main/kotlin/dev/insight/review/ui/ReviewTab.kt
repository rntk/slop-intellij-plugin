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
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolInputException
import dev.insight.agent.findSourceFile
import dev.insight.callgraph.ExplainChartResult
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
import dev.insight.review.ExplainDialog
import dev.insight.review.ExplainResults
import dev.insight.review.ExplainTarget
import dev.insight.review.ReviewCanvasFile
import dev.insight.review.ReviewCanvasOwner
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewContextChange
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewPipelineQueue
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummariesMode
import dev.insight.review.ReviewSummarySnapshot
import dev.insight.review.ReviewSummaryTarget
import dev.insight.review.ReviewTabState
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ScopedSummaryFill
import dev.insight.review.SummaryKind
import dev.insight.review.SummaryNode
import dev.insight.review.chatFocus
import dev.insight.review.errors.ErrorHandlingAnalyzer
import dev.insight.review.errors.ErrorHandlingResult
import dev.insight.review.explainChartFor
import dev.insight.review.explainChartPrompt
import dev.insight.review.explainCommand
import dev.insight.review.explainRequest
import dev.insight.review.explainTarget
import dev.insight.review.isExplainRequest
import dev.insight.review.openReviewCanvas
import dev.insight.review.textOf
import dev.insight.review.typedExplainTarget
import dev.insight.settings.ChatSettings
import dev.insight.ui.REVIEW_SUMMARIES_NOTIFICATION_GROUP
import dev.insight.ui.notifyWorkbench
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
 * What the Diff Review and Code Review tabs share: one conversation and canvas over a [state], the summaries and topics
 * cards, Explain and To Chat. A subclass creates the [canvas] and [session], lays out its controls and renders the canvas.
 *
 * On the hub (see [ReviewHubScreen]) the tab shows its scope above a [tileGrid]: the source tile, which opens the Start page,
 * one tile per view of [viewOptions], and the tile that opens the chat. The tiles' stats follow the tab through
 * [scheduleTileRefresh].
 */
internal abstract class ReviewTab<S : ReviewSource, T : ReviewTabState<S>>(
    protected val project: Project,
    val state: T,
    /** Pinned to every turn of this tab's chat; see [ChatFocus]. */
    val focus: ChatFocus?,
    private val vocabulary: ReviewVocabulary,
    protected val complete: CompletionFn? = null,
) : JPanel(BorderLayout()),
    Disposable,
    ReviewCanvasOwner {
    init {
        state.showSummaries()
    }

    protected val scope = uiCoroutineScope(project)
    private var initialSnapshotJob: Job? = null

    internal fun initializeSnapshot(
        context: Any,
        apply: () -> Unit,
    ) {
        if (state.isCacheLoaded(context)) {
            apply()
        } else {
            initialSnapshotJob =
                scope.launch {
                    state.preloadCache(context)
                    initialSnapshotJob = null
                    apply()
                }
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
    var onCanvasSelected: () -> Unit = {}

    /** What the source tile does: open the panel's Start page. */
    var onOpenSource: () -> Unit = {}

    /** What the chat tile does: select this tab and show its chat in the tool window. */
    var onOpenChat: () -> Unit = {}

    override fun canvasSelected() = onCanvasSelected()

    abstract override val canvas: NoteCanvas
    abstract val session: ChatConversation
    protected abstract val summaryLauncher: ContextSummaryLauncher

    /** Shown by the panel's Chat page, so it is not part of the tab's controls. */
    abstract val chat: JComponent

    /** Focused when the panel's Chat page is selected. */
    abstract val chatInput: JComponent
    private var reviewName = ""
    private val artifactFiles = mutableMapOf<CanvasTabKey, ReviewCanvasFile>()
    val canvasFile = artifactFile(CanvasTabKey.Summaries)
    protected val explanations = ExplainResults()
    internal val contextSummaryActions =
        ContextSummaryActions(
            ::canFillSummary,
            ::fillSummary,
            matchesDiff = { file -> state.snapshotFiles.any { it.path == file.path && it.fingerprint == file.fingerprint } },
            generateOwned = { path, kind -> scopedSummaryFill.requestOwned(path, kind) },
            summary = { path, kind -> state.summaries.textFor(path, kind)?.takeIf { it.isNotBlank() } },
            rootSummary = { files ->
                if (!state.refreshing &&
                    files.isNotEmpty() &&
                    state.snapshotFiles.map { it.path to it.fingerprint }.toSet() == files.map { it.path to it.fingerprint }.toSet()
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

    /** The views of this tab, in the order of their tiles; the first is the one selected initially. */
    protected abstract fun viewOptions(): List<ReviewViewOption>

    /** Opens the page of [key]; summaries, topics and grouping are generated only from their page's buttons or a [schedule]. */
    protected open fun openView(key: CanvasTabKey) {
        when (key) {
            is CanvasTabKey.SummaryPage -> openSummaryPage(key)
            CanvasTabKey.Topics -> openTopics()
            CanvasTabKey.Grouping -> openGrouping()
            CanvasTabKey.Atoms -> openAtoms()
            CanvasTabKey.Charts -> openCharts()
            CanvasTabKey.ErrorHandling -> openErrorHandling()
            CanvasTabKey.ReportViewer -> openReportViewer()
            else -> {}
        }
    }

    /** Destinations open this tab's whole review; [ScopedReviewDestination]s can also open only the picked files. */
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
        add(ReviewDestination.HIERARCHY, CanvasTabKey.Hierarchy)
        add(ReviewDestination.DOCUMENT, CanvasTabKey.Document)
        val modes =
            mapOf(
                ReviewDestination.OUTLINE to ReviewSummariesMode.OUTLINE,
                ReviewDestination.EXPLORER to ReviewSummariesMode.EXPLORER,
                ReviewDestination.SPLIT to ReviewSummariesMode.SPLIT,
                ReviewDestination.TREE to ReviewSummariesMode.TREE,
            ) + if (vocabulary == ReviewVocabulary.DIFF) mapOf(ReviewDestination.DIFF to ReviewSummariesMode.DIFF) else emptyMap()
        if (CanvasTabKey.Summaries in available) {
            modes.forEach { (destination, mode) ->
                destinations[destination] = { if (!disposed && !state.refreshing) openSummariesMode(mode) }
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
        add(ReviewDestination.ERROR_HANDLING, CanvasTabKey.ErrorHandling)
        add(ReviewDestination.WALKTHROUGH, CanvasTabKey.Walkthrough)
        add(ReviewDestination.WORDS, CanvasTabKey.Words)
        add(ReviewDestination.METRICS, CanvasTabKey.Semantic)
        add(ReviewDestination.MOVES, CanvasTabKey.Moves)
        add(ReviewDestination.REPORT_VIEWER, CanvasTabKey.ReportViewer)
        return destinations
    }

    /** The stats of the source tile, read from values in memory like those of the views; see [ReviewViewOption.stats]. */
    protected open fun sourceStats(): List<ReviewTileStat> = emptyList()

    /** Built on first use, after the subclass has initialized what [viewOptions] reads. */
    private val views: List<ReviewViewOption> by lazy { viewOptions() }

    /** The source tile, a tile per view, and the chat tile; the selected one follows the view page shown in the editor. */
    val tileGrid: ReviewTileGrid by lazy {
        ReviewTileGrid(
            listOf(ReviewTile(SOURCE_TILE, vocabulary.sourceTitle, vocabulary.sourceHint) { onOpenSource() }) +
                views.map { option ->
                    ReviewTile(viewTileId(option.key), option.label, option.tooltip) {
                        tileGrid.setSelected(viewTileId(option.key))
                        openView(option.key)
                    }
                } +
                ReviewTile(CHAT_TILE, "Open chat", vocabulary.chatHint) { onOpenChat() },
        ).apply { setSelected(viewTileId(views.first().key)) }
    }

    /** Selects the tile of the view on [key]'s page; pages that are not views leave the selection as it is. */
    private fun showView(key: CanvasTabKey) {
        if (views.any { it.key == key }) tileGrid.setSelected(viewTileId(key))
    }

    /**
     * The tab's controls on the hub: [scopeLabel] above the tiles, and below them a small button that empties the canvas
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
                        JButton("Clear tabs").apply {
                            font = JBFont.small()
                            toolTipText = "Remove this tab's notes, cards and views from its canvas; summaries and topics are kept"
                            addActionListener { clear() }
                        },
                    )
                },
                BorderLayout.SOUTH,
            )
        }

    /**
     * View tiles open only while the tab has files and is not refreshing; the reason shows on the disabled tiles. The Report
     * viewer stays open: it reads project, external and pasted reports, and uses the review's files only to enrich links.
     */
    protected fun updateViewTiles() {
        val enabled = !state.refreshing && state.snapshotFiles.isNotEmpty()
        val reason = if (state.refreshing) "Loading the files; the views open once they are loaded" else vocabulary.noFiles
        views.forEach {
            val open = enabled || it.key == CanvasTabKey.ReportViewer
            tileGrid.setTileEnabled(viewTileId(it.key), open, reason.takeUnless { open })
        }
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

    /** Told the tab's [overviewSummary] whenever the tiles refresh; the hub shows the selected tab's. */
    var onOverviewChanged: (String?) -> Unit = {}

    /** Sets every tile's stats now; they read values in memory only (EDT). Internal for tests. */
    internal fun refreshTiles() {
        if (disposed) return
        onOverviewChanged(overviewSummary())
        val grid = tileGrid
        grid.setStats(SOURCE_TILE, sourceStats())
        views.forEach { grid.setStats(viewTileId(it.key), it.stats()) }
        // Questions and answers only: the welcome, notices and tool steps are not counted.
        grid.setStats(
            CHAT_TILE,
            chatStats(session.messages.count { it.role == ChatRole.USER || it.role == ChatRole.ASSISTANT }, session.busy),
        )
    }

    private fun artifactFile(key: CanvasTabKey): ReviewCanvasFile =
        artifactFiles.getOrPut(key) {
            ReviewCanvasFile(
                object : ReviewCanvasOwner {
                    override val canvas get() = this@ReviewTab.canvas.editorPage(key)
                    override val isDisposed get() = disposed
                    override val canvasTitle get() = this@ReviewTab.canvasTitle

                    override fun canvasSelected() {
                        this@ReviewTab.canvas.selectPage(key)
                        this@ReviewTab.showView(key)
                        this@ReviewTab.canvasSelected()
                    }
                },
            )
        }

    fun rename(name: String) {
        reviewName = name
        updateArtifactFiles()
    }

    private fun updateArtifactFiles() {
        val manager = FileEditorManager.getInstance(project)
        artifactFiles.entries.removeIf { (key, file) ->
            if (key in canvas.pageKeys) {
                val name = listOf(reviewName, canvas.pageTitle(key)).filter { it.isNotEmpty() }.joinToString(" · ")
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

    /** Empties the state's snapshot when the tab is disposed. */
    protected abstract fun clearSnapshot()

    /** Follows the chat: [before] runs first on every change, then the controls, cards and explanation are updated. */
    protected fun followSession(
        before: () -> Unit = {},
        updateControls: () -> Unit,
    ): Disposable {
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
        canvas.onRemoveCharts = {
            state.hideCharts()
            renderCanvas()
        }
        canvas.onRemoveReportViewer = {
            state.hideReportViewer()
            renderCanvas()
        }
        canvas.onRemoveErrorHandling = {
            state.hideErrorHandling()
            renderCanvas()
        }
        canvas.onOpenErrorHandlingFile = { path, line ->
            val file = state.snapshotFiles.firstOrNull { it.path == path }
            findSourceFile(project, path, file?.absolutePath)?.let { virtualFile ->
                OpenFileDescriptor(project, virtualFile, (line - 1).coerceAtLeast(0), 0).navigate(true)
            }
        }
        canvas.onReportViewerChanged = { scheduleTileRefresh() }
        return session.subscribe {
            if (!session.busy) {
                runningPipeline = null
                generatingReviewSummaries = false
            }
            before()
            scopedSummaryFill.resume()
            updateControls()
            // A busy turn notifies on every request and tool call; its saves refresh the cards through the run timer.
            if (session.busy) scheduleCanvasRefresh() else summariesChanged()
            scheduleTileRefresh()
            if (explanations.update(session.messages, session.busy)) {
                renderCanvas()
                if (explanations.result != null) showCanvas { canvas.focusExplanation() }
            }
        }
    }

    fun openCanvas(focus: Boolean = false) {
        if (disposed) return
        openArtifact(canvas.selectedKey ?: CanvasTabKey.Summaries, focus)
    }

    fun highlight(paths: Set<String>) {
        canvas.highlight(paths)
    }

    private var generatingReviewSummaries = false

    private val summariesAvailable: Boolean get() =
        !disposed &&
            !state.refreshing &&
            !session.busy &&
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
        logger<ReviewTab<*, *>>().warn("Summarizing $targets failed: ${failure.reason}")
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
        if (canSummarize) session.send("/summaries")
    }

    protected fun clearOriginalSummaries() {
        scopedSummaryFill.cancel()
        state.clearSummaries()
        summariesChanged()
    }

    /** The target of the /explain command an Explain link sent, until its turn takes it; see [takeExplain]. */
    private var pendingExplain: Pair<String, ExplainTarget>? = null

    /** Asks what to focus on, then sends /explain for a summary entry; its files and lines need no parsing of the command. */
    protected fun explain(node: SummaryNode) {
        if (!canSummarize) return
        val dialog = ExplainDialog(project, node.location, state.summaries.textOf(node))
        if (!dialog.showAndGet() || !canSummarize) return
        val target = explainTarget(node, state.summaries, dialog)
        val command = explainCommand(node.location, target.instructions)
        pendingExplain = command to target
        session.send(command)
    }

    /** The pending link target when [question] is its command, else the typed one; limited to the [paths] still in scope (EDT). */
    private fun takeExplain(
        question: String,
        paths: List<String>,
    ): ExplainTarget {
        val pending = pendingExplain?.takeIf { it.first == question.trim() }?.second
        pendingExplain = null
        val inScope = paths.toSet()
        return pending?.let { it.copy(files = it.files.filter(inScope::contains)) } ?: typedExplainTarget(question, state.summaries, paths)
    }

    /** The request and chart tools of a chat turn, with the /explain instructions when [messages] end with one. */
    protected class ChatTurn(
        val request: List<ChatMessage>,
        val chartTools: List<ChatTool>,
    ) {
        /** [prompt] with the chart instructions when the turn has chart tools. */
        fun prompt(prompt: String) = prompt + if (chartTools.isEmpty()) "" else "\n\n" + explainChartPrompt()
    }

    /** Prepares a chat turn on [files]; null for an /explain whose target has no files left. */
    protected suspend fun chatTurn(
        messages: List<ChatMessage>,
        files: List<S>,
        diff: Boolean,
    ): ChatTurn? {
        val question = messages.lastOrNull()?.text.orEmpty()
        val explain =
            if (isExplainRequest(
                    question,
                )
            ) {
                withContext(Dispatchers.EDT) { takeExplain(question, files.map { it.path }) }
            } else {
                null
            }
        if (explain != null && explain.files.isEmpty()) return null
        val chart = explainChartFor(project, explain, messages) { paths -> files.filter { it.path in paths }.map { it.absolutePath } }
        if (explain != null) withContext(Dispatchers.EDT) { explanations.chartPrepared(chart) }
        // Only this turn carries the command's instructions; the transcript keeps the command as typed.
        val request =
            if (explain == null) {
                messages
            } else {
                messages.dropLast(1) +
                    messages.last().copy(
                        text =
                            explainRequest(
                                explain,
                                diff,
                                (chart as? ExplainChartResult.Ready)?.chart?.functions,
                                (chart as? ExplainChartResult.Unavailable)?.reason,
                            ),
                    )
            }
        return ChatTurn(request, (chart as? ExplainChartResult.Ready)?.chart?.tools.orEmpty())
    }

    /** Puts the summaries card on the canvas and shows it; the summaries are generated from the card or a [schedule]. */
    fun openSummaries() = openSummaryPage(CanvasTabKey.Summaries)

    private fun openSummaryPage(key: CanvasTabKey.SummaryPage) {
        state.showSummaries(key)
        renderCanvas()
        showCanvas { canvas.focusSummaries(key) }
    }

    protected fun closeSummaryPage(key: CanvasTabKey.SummaryPage) {
        state.hideSummaries(key)
        renderCanvas()
    }

    private fun openSummariesMode(mode: ReviewSummariesMode) {
        state.showSummaries()
        renderCanvas()
        showCanvas { canvas.showSummariesMode(mode) }
    }

    /**
     * Opens the summaries in the Tree view on the route to [path], a relative or absolute file path; false when the file is not in
     * this tab's scope. Like [openSummaries], it generates nothing.
     */
    fun showInSummaryTree(path: String): Boolean {
        if (disposed || state.snapshotFiles.none { it.path == path || it.absolutePath == path }) return false
        state.showSummaries()
        renderCanvas()
        showCanvas { canvas.showSummariesInTree(path) }
        return true
    }

    /** Puts the Charts page on the canvas and shows it; its charts are computed from the files in scope, not generated. */
    fun openCharts() {
        state.showCharts()
        renderCanvas()
        showCanvas { canvas.focusCharts() }
    }

    /** Puts the Report viewer page on the canvas and shows it. */
    fun openReportViewer() {
        state.showReportViewer()
        renderCanvas()
        showCanvas { canvas.focusReportViewer() }
    }

    private var errorHandlingJob: Job? = null
    private var errorHandlingAnalyzedRevision = -1
    private var errorHandlingRunningRevision = -1
    private var errorHandlingResult: ErrorHandlingResult? = null

    /** Puts the Constructs page on the canvas, scans the files in scope with PSI, and focuses it. */
    fun openErrorHandling() {
        state.showErrorHandling()
        analyzeErrorHandling()
        renderCanvas()
        showCanvas { canvas.focusErrorHandling() }
    }

    private fun analyzeErrorHandling() {
        if (disposed || state.refreshing) return
        val revision = state.revision
        if (revision == errorHandlingAnalyzedRevision || revision == errorHandlingRunningRevision) return
        val files = state.snapshotFiles
        errorHandlingJob?.cancel()
        errorHandlingRunningRevision = revision
        errorHandlingResult = ErrorHandlingResult.Loading
        errorHandlingJob =
            scope.launch {
                val result =
                    try {
                        ErrorHandlingResult.Ready(
                            withBackgroundProgress(project, "Scanning constructs") {
                                withContext(Dispatchers.Default) {
                                    val job = currentCoroutineContext().job
                                    ErrorHandlingAnalyzer(project).analyze(files) {
                                        job.ensureActive()
                                    }
                                }
                            },
                        )
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        ErrorHandlingResult.Failed("Construct scan cancelled.")
                    } catch (e: Throwable) {
                        if (e is com.intellij.openapi.diagnostic.ControlFlowException || e is VirtualMachineError) throw e
                        logger<ReviewTab<*, *>>().warn("Construct analysis failed", e)
                        ErrorHandlingResult.Failed(e.message ?: e.javaClass.simpleName)
                    }
                if (disposed) return@launch
                if (errorHandlingRunningRevision == revision) errorHandlingRunningRevision = -1
                if (state.revision != revision) return@launch
                errorHandlingAnalyzedRevision = revision
                errorHandlingResult = result
                canvas.updateErrorHandling(errorHandlingCard())
                scheduleTileRefresh()
            }
    }

    protected fun errorHandlingCard(): ErrorHandlingCard? {
        if (!state.errorHandlingVisible) return null
        if (!state.refreshing && state.revision != errorHandlingAnalyzedRevision && state.revision != errorHandlingRunningRevision) {
            analyzeErrorHandling()
        }
        return ErrorHandlingCard(
            files = state.snapshotFiles,
            result = errorHandlingResult ?: ErrorHandlingResult.Loading,
            isDiff = vocabulary == ReviewVocabulary.DIFF,
            revision = state.revision,
        )
    }

    protected fun errorHandlingStats(): List<ReviewTileStat> {
        if (errorHandlingAnalyzedRevision != state.revision) return emptyList()
        val ready = errorHandlingResult as? ErrorHandlingResult.Ready ?: return emptyList()
        val total = ready.report.totalRanges
        val fileCount = ready.report.filesWithErrors.size
        return listOf(countStat(total, "occurrence"), countStat(fileCount, "file"))
    }

    fun openTopics() {
        state.showTopics()
        renderCanvas()
        showCanvas { canvas.focusTopics() }
    }

    fun openGrouping() {
        state.showGrouping()
        renderCanvas()
        showCanvas { canvas.focusGrouping() }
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
        state.showAtoms()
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

    /** The scheduled pipeline whose chat turn runs now, if any. */
    protected var runningPipeline: ReviewPipeline? = null
        private set

    /** The pipelines still waiting to run; see [schedule]. */
    val scheduledPipelines: Set<ReviewPipeline> get() = pipelines.scheduled

    /**
     * Runs [scheduled] one after another through this tab's chat, or Atoms through its own run on the whole review, each once
     * the chat, canvas, and Atoms run are idle and the source is loaded. Pipelines with nothing left to generate are skipped
     * rather than regenerated.
     */
    fun schedule(scheduled: Collection<ReviewPipeline>) {
        if (disposed) return
        pipelines.schedule(scheduled)
        runScheduled()
    }

    /** Starts the next scheduled pipeline when the tab is ready; deferred, so it never sends from within a chat notification. */
    protected fun runScheduled() {
        if (pipelineCheck || disposed || pipelines.scheduled.isEmpty()) return
        pipelineCheck = true
        SwingUtilities.invokeLater {
            pipelineCheck = false
            if (disposed) return@invokeLater
            pipelines.next(canSummarize && !atoms.running) { state.isDone(it) }?.let {
                val command = it.command
                if (command == null) {
                    // Nothing to run on: go on with the next pipeline.
                    if (atoms.start(wholeReview = true) == null) runScheduled()
                } else {
                    runningPipeline = it
                    session.send(command.command)
                }
            }
        }
    }

    /** Before a source refresh stops the chat: the scheduled pipeline it interrupts runs again, continuing on the new source. */
    protected fun requeueRunningPipeline() {
        val running = runningPipeline?.takeIf { session.busy } ?: return
        runningPipeline = null
        pipelines.schedule(listOf(running))
    }

    /**
     * Stops every run that works on the previous source (chat turn, scoped and targeted fills, resummarizations) and clears
     * the flags that gate the controls, so views and pipelines can start again once the source reloads. The scheduled
     * pipeline that was running is queued again.
     */
    protected fun stopRunningWork(stopChat: () -> Unit) {
        scopedSummaryFill.cancel()
        canvas.stopSummaryRuns()
        requeueRunningPipeline()
        stopChat()
        runningPipeline = null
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
        if (!state.chartsVisible) return null
        return ChartsCard(
            summarySnapshot = snapshot,
            revision = state.revision,
            topics = state.topics,
            topicSummaries = state.topicSummaries,
            grouping = state.grouping,
            groupingSummaries = state.groupingSummaries,
        )
    }

    protected fun reportViewerCard(): ReportViewerCard? =
        if (!state.reportViewerVisible) null else ReportViewerCard(state.snapshotFiles, state.summaries.tree, state.revision)

    protected fun topicsCard() =
        if (state.topicsVisible) TopicsCard(state.topics, state.summaries, canSummarize, state.topicSummaries) else null

    protected fun groupingCard() =
        if (state.groupingVisible) TopicsCard(state.grouping, state.summaries, canSummarize, state.groupingSummaries) else null

    /** Snapshot of the current summary state and pending fills for cards and extensions. */
    protected fun summarySnapshot(): ReviewSummarySnapshot {
        val summaries = state.summaries
        return ReviewSummarySnapshot(
            summaries = summaries,
            running = generatingReviewSummaries && session.busy,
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
        canvas.updateErrorHandling(errorHandlingCard())
        canvas.updateReportViewer(reportViewerCard())
        canvas.updateTopics(topicsCard())
        canvas.updateGrouping(groupingCard())
        atoms.changed()
        runScheduled()
        if (refreshTileStats) scheduleTileRefresh()
    }

    /** The focus of a To Chat on the files and folders [entries] of this tab's scope; null when they reach no file. */
    fun focusOn(entries: List<String>): ChatFocus? = chatFocus(entries, state.snapshotFiles.map { it.path }, state.summaries)

    override fun dispose() {
        disposed = true
        errorHandlingJob?.cancel()
        scopedSummaryFill.cancel()
        pipelines.clear()
        onCanvasSelected = {}
        onOpenSource = {}
        onOpenChat = {}
        onOverviewChanged = {}
        tileTimer.stop()
        canvasTimer.stop()
        canvas.onPageFocused = {}
        canvas.onPagesChanged = {}
        canvas.onRemoveCharts = {}
        canvas.onRemoveErrorHandling = {}
        canvas.onOpenErrorHandlingFile = { _, _ -> }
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
 * Reads PSI with [read] in a background read action, then runs [apply] on the EDT after [current] checks the tab. With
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

/** Resolves the tab's [override] completion (tests) or creates the configured model's client on IO. */
internal suspend fun resolveCompletion(override: CompletionFn?): CompletionFn =
    override ?: withContext(Dispatchers.IO) { ChatSettings.getInstance().createClient()::complete }
