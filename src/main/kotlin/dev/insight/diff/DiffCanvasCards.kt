package dev.insight.diff

import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.awt.RelativePoint
import dev.insight.agent.findSourceFile
import dev.insight.codereview.DeepTopicsView
import dev.insight.codereview.configuredCompletion
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextSummaryActions
import dev.insight.context.prepareContextPicker
import dev.insight.context.reviewDiffPick
import dev.insight.decisions.DecisionFn
import dev.insight.diff.walk.WalkCanvasView
import dev.insight.diff.walk.WalkHunk
import dev.insight.diff.walk.ui.WalkthroughActions
import dev.insight.diff.walk.ui.WalkthroughContent
import dev.insight.diff.walk.ui.WalkthroughPage
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeFile
import dev.insight.model.ReviewFile
import dev.insight.model.SummaryKind
import dev.insight.review.CanvasTabKey
import dev.insight.review.FileSummaries
import dev.insight.review.ReviewNoteKey
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryNode
import dev.insight.review.WallLine
import dev.insight.review.WordScope
import dev.insight.review.ui.CanvasExtension
import dev.insight.review.ui.ChangeSummariesViewState
import dev.insight.review.ui.ChangeSummaryActions
import dev.insight.review.ui.ReviewTileStat
import dev.insight.review.ui.SnapshotCanvasCards
import dev.insight.review.ui.SummariesCard
import dev.insight.review.ui.SummaryDiffView
import dev.insight.review.wall.WallChats
import dev.insight.review.wall.WallReviewSupport
import dev.insight.settings.configuredDecisions
import kotlinx.coroutines.CoroutineScope
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.event.HierarchyEvent
import javax.swing.JComponent
import javax.swing.JPanel

/** Diff card viewers kept live at once; off-screen cards beyond this show a placeholder until shown again. */
private const val MAX_LIVE_DIFF_EDITORS = 8

/** Page removal and Words controls supplied by the review hosting the canvas. */
internal data class MetricCardActions(
    /** Hides a page of the canvas and rebuilds it. */
    val removePage: (CanvasTabKey) -> Unit = {},
    val chooseWordScope: (WordScope) -> Unit = {},
    val loadMetricTrend: (String) -> Unit = {},
    val openTrendCommit: ((MetricTrendPoint) -> Unit)? = null,
    /** Shows the moves Document page at a block of the source file, or at the file's moves when null. */
    val openMovesDocument: (source: String, block: MovedBlock?) -> Unit = { _, _ -> },
    /** The Decisions API that verifies moved code. */
    val decisions: suspend () -> DecisionFn? = { configuredDecisions() },
)

/** Deep Topics refresh and completion callbacks supplied by the diff review hosting the canvas. */
internal data class DiffDeepTopicsActions(
    val onChanged: () -> Unit = {},
    val completion: (suspend () -> CompletionFn?)? = null,
)

/** Content of the diff review's own canvas pages, alongside the shared canvas state. */
internal data class DiffCanvasContent(
    val diffs: List<ReviewFile> = emptyList(),
    val wordPages: Map<CanvasTabKey.DiffWordPage, DiffWordsPage> = emptyMap(),
    val wordFiles: List<ReviewFile> = emptyList(),
    val semantic: SemanticResult? = null,
    val metricPages: Set<CanvasTabKey.MetricPage> = emptySet(),
    val metricTrend: MetricTrendResult = MetricTrendResult.Idle,
    val defaultTrendRange: String = "HEAD~10..HEAD",
    val moves: CodeMoves? = null,
    val movePages: Set<CanvasTabKey.MovePage> = if (moves != null) setOf(CanvasTabKey.MovePage.CHART) else emptySet(),
    val wall: DiffsWallContent? = null,
    val walkthrough: WalkthroughContent? = null,
    val deepTopics: DiffDeepTopicsEvidence? = null,
    val deepTopicsPages: Set<CanvasTabKey.DeepTopicsPage> = emptySet(),
)

/**
 * The sources Deep topics classifies for one diff snapshot, converted once per snapshot. [workingTree] is false when any
 * source is a revision rather than the current checkout: its topics then stay out of the project's live index.
 */
internal class DiffDeepTopicsEvidence(
    val files: List<CodeFile>,
    /** The reviewed file of each [files] entry by relative path, to navigate the reviewed side rather than the checkout. */
    val sources: Map<String, ReviewFile>,
    val workingTree: Boolean,
)

/** Optional context-aware wall link dependencies passed to [DiffCanvasCards]. */
internal data class DiffWallLinks(
    val scope: CoroutineScope? = null,
    val allWallFiles: (() -> List<ReviewFile>)? = null,
    val summaryTree: (() -> ReviewSummaryTree?)? = null,
)

/**
 * The diff review's canvas pages: the Diffs wall, Words, semantic metrics and moved code, diff snapshots in
 * native viewers, and the summaries Diff mode. Set [content] before the canvas rebuilds.
 */
internal class DiffCanvasCards(
    private val open: (String) -> Unit,
    private val project: Project? = null,
    openDirectoryDiff: ((List<ReviewFile>) -> Unit)? = null,
    openMovesOnWall: (List<ReviewFile>) -> Unit = {},
    metricActions: MetricCardActions = MetricCardActions(),
    /** Opens a wall block's native diff, at the double-clicked line when there is one. */
    private val openWallDiff: (ReviewFile, WallLine?) -> Unit = { _, _ -> },
    /** Shows every file of the change on the wall. */
    showAllChanges: () -> Unit = {},
    /** The chats wall blocks unfold; null leaves blocks without a Chat tab. */
    wallChats: WallChats? = null,
    /** Opens a wall block's file on a canvas session. */
    private val openWallOnCanvas: ((path: String, line: Int?) -> Unit)? = null,
    openOnWall: ((List<ReviewFile>, String) -> Unit)? = null,
    private val reviewDestinations: (() -> Map<dev.insight.context.ReviewDestination, () -> Unit>)? = null,
    private val diffSession: (() -> ReviewDiffSession)? = null,
    private val contextSummaryActions: ContextSummaryActions? = null,
    private val deepTopicsActions: DiffDeepTopicsActions = DiffDeepTopicsActions(),
) : CanvasExtension {
    private var wallLinks: DiffWallLinks? = null

    internal constructor(
        open: (String) -> Unit,
        project: Project?,
        openDirectoryDiff: ((List<ReviewFile>) -> Unit)?,
        openMovesOnWall: (List<ReviewFile>) -> Unit,
        metricActions: MetricCardActions,
        openWallDiff: (ReviewFile, WallLine?) -> Unit,
        showAllChanges: () -> Unit,
        wallChats: WallChats?,
        openWallOnCanvas: ((path: String, line: Int?) -> Unit)?,
        openOnWall: ((List<ReviewFile>, String) -> Unit)?,
        reviewDestinations: (() -> Map<dev.insight.context.ReviewDestination, () -> Unit>)?,
        diffSession: (() -> ReviewDiffSession)?,
        contextSummaryActions: ContextSummaryActions?,
        wallLinks: DiffWallLinks,
        deepTopicsActions: DiffDeepTopicsActions = DiffDeepTopicsActions(),
    ) : this(
        open,
        project,
        openDirectoryDiff,
        openMovesOnWall,
        metricActions,
        openWallDiff,
        showAllChanges,
        wallChats,
        openWallOnCanvas,
        openOnWall,
        reviewDestinations,
        diffSession,
        contextSummaryActions,
        deepTopicsActions,
    ) {
        this.wallLinks = wallLinks
    }

    var content = DiffCanvasContent()
    private var refresh: (CanvasTabKey) -> Unit = {}
    private var reviewed: ReviewedFiles? = null
    private var toggleReviewed: ((List<String>, Boolean) -> Unit)? = null

    // Access-ordered: the least recently shown viewers are released first once over MAX_LIVE_DIFF_EDITORS.
    private val diffEditors = LinkedHashMap<ReviewNoteKey, DiffFileEditor>(16, 0.75f, true)
    private var disposed = false

    // One view for the review session, so block positions survive canvas rebuilds.
    private val wallView =
        lazy {
            DiffsWallView(
                openWallDiff,
                showAllChanges,
                wallChats,
                project,
                openWallOnCanvas,
                openOnWall,
                reviewDestinations,
                contextSummaryActions,
                wallLinks?.scope,
                { wallLinks?.allWallFiles?.invoke() ?: content.wall?.files.orEmpty() },
                wallLinks?.summaryTree,
                review =
                    reviewed?.let { r ->
                        WallReviewSupport(
                            isReviewed = r::isReviewed,
                            setReviewed = { path, value ->
                                toggleReviewed?.invoke(listOf(path), value) ?: r.set(listOf(path), value)
                            },
                            setReviewedAll = { paths, value ->
                                toggleReviewed?.invoke(paths, value) ?: r.set(paths, value)
                            },
                        )
                    },
                walkScope = diffSession?.let { session -> { file, context -> session().walkScope?.invoke(file, context) } },
            ).also { Disposer.register(this, it) }
        }
    private val wall by wallView

    /** What the Walkthrough page asks of the review; set by the workspace before the page is shown. */
    internal var walkthroughActions = WalkthroughActions()

    // One page for the review session, so its canvas keeps cards, pan and zoom across canvas rebuilds and run updates.
    private val walkView =
        lazy {
            WalkthroughPage(
                project,
                wallLinks?.scope,
                WalkthroughActions(
                    run = { walkthroughActions.run(it) },
                    stop = { walkthroughActions.stop() },
                    selectRun = { walkthroughActions.selectRun(it) },
                    removeRun = { walkthroughActions.removeRun(it) },
                    openDiff = { file, line -> walkthroughActions.openDiff(file, line) },
                    showContext = project?.let { { file, hunk, line, point -> showWalkthroughContext(file, hunk, line, point) } },
                    showEdgeContext =
                        project?.let {
                            {
                                target,
                                hunk,
                                line,
                                source,
                                point,
                                ->
                                showWalkthroughContext(target, hunk, line, point, source)
                            }
                        },
                    chats = walkthroughActions.chats,
                    summarize = contextSummaryActions?.let { actions -> { path -> actions.generate(path, SummaryKind.FILE) } },
                    canSummarize = contextSummaryActions?.let { actions -> { path -> actions.available(path, SummaryKind.FILE) } },
                    viewed = walkthroughActions.viewed,
                ),
            )
        }
    internal val walkthroughPage by walkView

    private val deepTopicsView =
        lazy {
            DeepTopicsView(
                project = project,
                openAt = { path, absolutePath, line ->
                    val source = content.deepTopics?.sources?.get(path)
                    val opened =
                        project?.let { proj ->
                            if (source != null && !source.isCurrentCheckout()) {
                                openReviewedSide(proj, source, line)
                                true
                            } else {
                                findSourceFile(proj, path, absolutePath)?.let { virtualFile ->
                                    OpenFileDescriptor(proj, virtualFile, (line - 1).coerceAtLeast(0), 0).navigate(true)
                                    true
                                }
                            }
                        } ?: false
                    if (!opened) open(path)
                },
                completion = { deepTopicsActions.completion?.invoke() ?: configuredCompletion() },
                onClose = metricActions.removePage,
                onChanged = { deepTopicsActions.onChanged() },
                openOnCanvas = openWallOnCanvas?.let { openCanvas -> { node -> openCanvas(node.path, node.lines?.first) } },
                openOnWall = null,
                reviewDestinations = reviewDestinations ?: { emptyMap() },
                summaryActions = contextSummaryActions,
            ).also { Disposer.register(this, it) }
        }

    /** What the Walkthrough canvas shows, for its own chat; null before the page is first shown. */
    internal fun walkthroughCanvasView(): WalkCanvasView? = if (walkView.isInitialized()) walkthroughPage.canvasView() else null

    private val metricsCards =
        MetricsCanvasCards(
            MetricsCanvasActions(
                open = open,
                openDirectoryDiff = openDirectoryDiff,
                openOnWall = openMovesOnWall,
                openMovesDocument = metricActions.openMovesDocument,
                removePage = metricActions.removePage,
                chooseWordScope = metricActions.chooseWordScope,
                loadMetricTrend = metricActions.loadMetricTrend,
                openTrendCommit = metricActions.openTrendCommit,
                refresh = { refresh(it) },
                decisions = metricActions.decisions,
            ),
            project,
            diffSession,
            reviewed = { reviewed },
            setViewed = { paths, value -> toggleReviewed?.invoke(paths, value) },
        )

    override fun attach(refresh: (CanvasTabKey) -> Unit) {
        this.refresh = refresh
    }

    override fun attachReviewed(
        reviewed: ReviewedFiles,
        toggleReviewed: (List<String>, Boolean) -> Unit,
    ) {
        this.reviewed = reviewed
        this.toggleReviewed = toggleReviewed
    }

    override fun syncReviewed() {
        if (wallView.isInitialized()) wall.syncReviewed()
        if (walkView.isInitialized()) walkthroughPage.syncViewed()
        metricsCards.syncReviewed()
    }

    /** Makes [page] about the moves of the file at [path], or of the whole comparison when null; call before showing it. */
    internal fun setMoveFocus(
        page: CanvasTabKey.MovePage,
        path: String?,
    ) {
        when (page) {
            CanvasTabKey.MovePage.CHART -> metricsCards.moveFocus = path
            CanvasTabKey.MovePage.DOCUMENT -> metricsCards.focusMovesDocument(path)
        }
    }

    /** Turns the moves Document page to [block]; call before showing it. */
    internal fun setDocumentMove(block: MovedBlock) = metricsCards.focusMovesDocument(block)

    override fun update() {
        if (deepTopicsView.isInitialized()) deepTopicsView.value.retainPages(content.deepTopicsPages)
        metricsCards.update(
            content.wordFiles,
            content.semantic,
            content.moves,
            content.metricTrend,
            content.defaultTrendRange,
        )
        // The moves stay while another move page needs them, so a closed chart releases its diffs here.
        if (CanvasTabKey.MovePage.CHART !in content.movePages) metricsCards.releaseMovesChart()
        if (CanvasTabKey.MovePage.DOCUMENT !in content.movePages) metricsCards.releaseMovesDocument()
        val diffsByKey = content.diffs.associateBy { it.diffKey }
        diffEditors.entries.removeIf { (key, editor) ->
            (diffsByKey[key] != editor.file).also { if (it) Disposer.dispose(editor) }
        }
    }

    override fun leadingCards(): Map<CanvasTabKey, JPanel> =
        listOfNotNull(
            content.wall?.let { CanvasTabKey.Wall to wallCard(it) },
            content.walkthrough?.let { CanvasTabKey.Walkthrough to walkthroughCard(it) },
        ).toMap() +
            content.semantic?.let { result -> content.metricPages.associateWith { metricsCards.semanticCard(it, result) } }.orEmpty() +
            content.movePages.associateWith(::moveCard) +
            content.wordPages.mapValues { (_, page) -> metricsCards.wordsCard(page) } +
            content.deepTopics?.let { evidence -> content.deepTopicsPages.associateWith { deepTopicsCard(it, evidence) } }.orEmpty()

    override fun trailingCards(snapshots: SnapshotCanvasCards): Map<CanvasTabKey, () -> JPanel> =
        content.diffs.associate { file -> file.diffKey to { diffCard(file, snapshots) } }

    override fun card(
        key: CanvasTabKey,
        snapshots: SnapshotCanvasCards,
    ): JPanel? =
        when (key) {
            is CanvasTabKey.DeepTopicsPage -> content.deepTopics?.takeIf { key in content.deepTopicsPages }?.let { deepTopicsCard(key, it) }
            is CanvasTabKey.DiffWordPage -> content.wordPages[key]?.let(metricsCards::wordsCard)
            is CanvasTabKey.MetricPage ->
                content.semantic?.takeIf { key in content.metricPages }?.let {
                    metricsCards.semanticCard(
                        key,
                        it,
                    )
                }
            is CanvasTabKey.MovePage -> key.takeIf { it in content.movePages }?.let(::moveCard)
            CanvasTabKey.Wall -> content.wall?.let(::wallCard)
            CanvasTabKey.Walkthrough -> content.walkthrough?.let(::walkthroughCard)
            is ReviewNoteKey -> content.diffs.firstOrNull { it.diffKey == key }?.let { diffCard(it, snapshots) }
            else -> null
        }

    override fun title(key: CanvasTabKey): String? =
        when (key) {
            is CanvasTabKey.DiffWordPage -> key.toWordView().label
            CanvasTabKey.Wall -> ReviewVocabulary.DIFF.wallName
            CanvasTabKey.Walkthrough -> "Walkthrough"
            is ReviewNoteKey -> content.diffs.firstOrNull { it.diffKey == key }?.let { "Diff · ${it.path.substringAfterLast('/')}" }
            else -> null
        }

    private fun moveCard(page: CanvasTabKey.MovePage): JPanel =
        when (page) {
            CanvasTabKey.MovePage.CHART -> metricsCards.movesCard(content.moves)
            CanvasTabKey.MovePage.DOCUMENT -> metricsCards.movesDocumentCard(content.moves)
        }

    internal fun deepTopicsStats(): List<ReviewTileStat> = if (deepTopicsView.isInitialized()) deepTopicsView.value.stats() else emptyList()

    private fun deepTopicsCard(
        page: CanvasTabKey.DeepTopicsPage,
        evidence: DiffDeepTopicsEvidence,
    ): JPanel = deepTopicsView.value.also { it.updateFiles(evidence.files, liveIndex = evidence.workingTree) }.component(page)

    /**
     * Opens [line] of the side Deep topics read for [file]: the native diff when both sides exist, else a read-only
     * snapshot, so a revision's symbol is not looked up in a checkout where it may have moved or no longer exist.
     */
    private fun openReviewedSide(
        project: Project,
        file: ReviewFile,
        line: Int,
    ) {
        val text = file.fullFileText ?: return open(file.path)
        if (file.status != "deleted" && file.before != null && file.after != null) {
            val lineText =
                text
                    .lineSequence()
                    .drop((line - 1).coerceAtLeast(0))
                    .firstOrNull()
                    .orEmpty()
            openWallDiff(file, WallLine(WallLine.Kind.SOURCE, " $lineText", new = line))
        } else {
            OpenFileDescriptor(project, createFullFileSnapshot(file), (line - 1).coerceAtLeast(0), 0).navigate(true)
        }
    }

    override fun summaryDiffView(
        card: SummariesCard,
        state: ChangeSummariesViewState,
        zoom: Double,
        actions: ChangeSummaryActions,
    ): SummaryDiffView = ChangeSummaryDiffPanel(card, state, zoom, actions, project, openWallDiff)

    override fun summaryDirectoryDiffs(
        card: SummariesCard,
        directory: SummaryNode,
        zoom: Double,
        actions: ChangeSummaryActions,
        owner: Disposable,
    ): JComponent? {
        val diffs = ChangeSummaryDiffPanel(card, ChangeSummariesViewState(), zoom, actions, project, openWallDiff, directory)
        val viewer = diffs.directoryDiffs()
        if (viewer == null) {
            Disposer.dispose(diffs)
        } else {
            Disposer.register(owner, diffs)
        }
        return viewer
    }

    internal fun revealWallContext(
        file: ReviewFile,
        context: CodeContext,
    ) {
        wall.revealContext(file, context)
    }

    private fun wallCard(content: DiffsWallContent): JPanel = wall.card.also { wall.show(content) }

    private fun walkthroughCard(content: WalkthroughContent): JPanel = walkthroughPage.card.also { walkthroughPage.show(content) }

    private fun showWalkthroughContext(
        file: ReviewFile,
        hunk: WalkHunk,
        line: WallLine?,
        point: RelativePoint,
        related: ReviewFile? = null,
    ) {
        val project = project ?: return
        val data = ContextData()
        diffSession?.let { data.put(REVIEW_CONTEXT_SESSION, it) }
        val session = diffSession?.invoke()
        val (side, number) = wallLineSide(line)
        session?.addPickerActions(data, file, number)
        val files =
            if (related == null || related.path == file.path) {
                session?.files ?: content.walkthrough?.files
            } else {
                // An arrow offers the change scope over its two ends.
                listOf(file, related)
            }
        prepareContextPicker(project, point.component, point) {
            reviewDiffPick(project, ContextOrigin.OTHER, file, number, side, files, data)
        }
    }

    /** Shows a run's latest walkthrough on its page without rebuilding the canvas; false when the page is not on it. */
    fun updateWalkthrough(walkthrough: WalkthroughContent): Boolean {
        if (content.walkthrough == null) return false
        content = content.copy(walkthrough = walkthrough)
        walkthroughPage.show(walkthrough)
        return true
    }

    /** Gives the wall the latest file summaries without rebuilding the canvas; blocks keep their place and size. */
    fun updateWallSummaries(summaries: FileSummaries) {
        val current = content.wall ?: return
        if (current.summaries == summaries) return
        content = content.copy(wall = current.copy(summaries = summaries))
        wall.show(content.wall!!)
    }

    /** Gives the Walkthrough page the latest file summaries without rebuilding the canvas. */
    fun updateWalkthroughSummaries(summaries: FileSummaries) {
        val current = content.walkthrough ?: return
        if (current.summaries == summaries) return
        content = content.copy(walkthrough = current.copy(summaries = summaries))
        walkthroughPage.show(content.walkthrough!!)
    }

    private fun diffCard(
        file: ReviewFile,
        snapshots: SnapshotCanvasCards,
    ): JPanel = snapshots.diffCard { width, zoom -> DiffViewerHost(file, width, zoom) }

    /**
     * The live viewer for [file], created on demand; creating one releases the least recently shown viewers over budget.
     * Viewers on screen are never released, so split tabs can hold more than the budget.
     */
    private fun liveDiffEditor(file: ReviewFile): DiffFileEditor {
        val editor = diffEditors.getOrPut(file.diffKey) { DiffFileEditor(file, project, session = diffSession) }
        val excess = diffEditors.size - MAX_LIVE_DIFF_EDITORS
        if (excess > 0) {
            // Reads entries only: a lookup would reorder the map while it is iterated.
            diffEditors.entries
                .filter { (key, shown) -> key != file.diffKey && !shown.isShowing }
                .take(excess)
                .map { it.key }
                .forEach { key -> diffEditors.remove(key)?.let(::releaseDiffEditor) }
        }
        return editor
    }

    private fun releaseDiffEditor(editor: DiffFileEditor) {
        editor.parent?.remove(editor)
        Disposer.dispose(editor)
    }

    /**
     * Holds one diff card's viewer. When the viewer is released to stay within the budget, the host keeps its size as a
     * placeholder and creates the viewer again the next time the card is shown.
     */
    private inner class DiffViewerHost(
        private val file: ReviewFile,
        private val width: Int,
        private val zoom: Double,
    ) : JPanel(BorderLayout()) {
        private var placeholderSize: Dimension? = null

        init {
            isOpaque = false
            attachViewer()
            addHierarchyListener { event ->
                if ((event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong()) != 0L && isShowing) {
                    if (componentCount > 0) {
                        // A lookup marks the viewer as the most recently shown.
                        diffEditors[file.diffKey]
                    } else if (!disposed && file in content.diffs) {
                        attachViewer()
                        revalidate()
                        repaint()
                    }
                }
            }
        }

        private fun attachViewer() {
            add(liveDiffEditor(file).also { it.resizeFor(width, zoom) }, BorderLayout.CENTER)
        }

        override fun remove(comp: Component) {
            placeholderSize = comp.preferredSize
            super.remove(comp)
        }

        override fun getPreferredSize(): Dimension =
            if (componentCount == 0) placeholderSize ?: super.getPreferredSize() else super.getPreferredSize()
    }

    override fun dispose() {
        // The tab clears its canvas after disposing it; no viewer may be created again.
        disposed = true
        content = DiffCanvasContent()
        diffEditors.values.forEach { Disposer.dispose(it) }
        diffEditors.clear()
        metricsCards.dispose()
        if (walkView.isInitialized()) Disposer.dispose(walkthroughPage)
    }
}
