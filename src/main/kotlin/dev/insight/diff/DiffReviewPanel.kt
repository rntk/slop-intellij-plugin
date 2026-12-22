package dev.insight.diff

import com.intellij.diff.DiffManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.StartupManager
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsMappingListener
import com.intellij.openapi.vcs.changes.ChangeListListener
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.PopupHandler
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.canvas.openCanvasSessionTab
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import dev.insight.context.directoryScope
import dev.insight.context.prepareContextPicker
import dev.insight.context.reviewDiffPick
import dev.insight.core.ProjectPaths
import dev.insight.core.describeFailure
import dev.insight.core.runCatchingReported
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewVocabulary
import dev.insight.review.SummaryKind
import dev.insight.review.ui.REVIEW_TOOL_WINDOW
import dev.insight.review.ui.ReviewHost
import dev.insight.review.ui.ReviewHubScreen
import dev.insight.review.ui.ReviewSidePages
import dev.insight.review.ui.ReviewStartScreen
import dev.insight.review.ui.ReviewStartText
import dev.insight.review.ui.openFilesOnActivate
import dev.insight.review.ui.putReviewSources
import dev.insight.review.ui.selectedFilePaths
import dev.insight.review.ui.selectionAnchor
import dev.insight.review.ui.showReviewFileLoading
import dev.insight.review.ui.sourcesOfEntries
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.UIManager
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

private val LOG = logger<DiffReviewPanel>()

internal const val DIFF_REVIEW_TOOL_WINDOW = REVIEW_TOOL_WINDOW

/** Opens the hub in the editor area. The tool window stays hidden until a chat is opened. */
class OpenDiffReviewAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val window = e.project?.let { ToolWindowManager.getInstance(it).getToolWindow(DIFF_REVIEW_TOOL_WINDOW) } ?: return
        // Reading the contents creates the panel; showing the window instead would open the hub through its listener.
        window.contentManager.contents
            .firstNotNullOfOrNull { it.component as? DiffReviewPanel }
            ?.openReview(true) ?: window.activate(null)
    }
}

/** The diff review for [file]: the current one when it holds the same change, else the review pinned to [file]. */
internal suspend fun diffSummaryReview(
    project: Project,
    file: ReviewFile,
): DiffReviewWorkspace? = diffReviewPanel(project, create = true)?.summaryReview(file)?.also { it.awaitInitialSnapshot() }

/** The Diff Review panel; with [create] false, null while its tool window has not been opened. */
private fun diffReviewPanel(
    project: Project,
    create: Boolean,
): DiffReviewPanel? =
    ToolWindowManager
        .getInstance(project)
        .getToolWindow(DIFF_REVIEW_TOOL_WINDOW)
        ?.let { if (create) it.contentManager else it.contentManagerIfCreated }
        ?.contents
        ?.firstNotNullOfOrNull { it.component as? DiffReviewPanel }

/** Existing file diff summary in the open diff review, without creating the tool window if closed. */
internal fun findDiffFileSummary(
    project: Project,
    file: ReviewFile,
): String? = diffReviewPanel(project, create = false)?.findFileSummary(file)

/** Existing file diff summary in the open diff review matching [matcher], without creating the tool window if closed. */
internal fun findDiffFileSummary(
    project: Project,
    matcher: (ReviewFile) -> Boolean,
): String? = diffReviewPanel(project, create = false)?.findFileSummary(matcher)

/** Existing whole-change summary in the open diff review covering [files], without creating the tool window if closed. */
internal fun findDiffChangeSummary(
    project: Project,
    files: List<ReviewFile>,
): String? = diffReviewPanel(project, create = false)?.findChangeSummary(files)

/** Independent from graph analysis: the review is available even before a project graph is built. */
internal class DiffReviewPanel(
    private val project: Project,
    startupReady: Boolean = StartupManager.getInstance(project).postStartupActivityPassed(),
) : JPanel(BorderLayout()),
    Disposable {
    private val scope = uiCoroutineScope(project)
    private val reviewCache = ReviewDiskCache.forProject(project)
    private val state get() = review.state

    /** Whether the review shows a captured diff rather than the Start page's comparison; see [summaryReview]. */
    private var pinned = false
    private val included = linkedSetOf<String>()
    private var disposed = false
    private var refreshJob: Job? = null

    /** Lets automatic refreshes skip reading unchanged files; an explicit refresh starts over and reads everything. */
    private var readMemo = ReviewReadMemo()

    /** The current snapshot's absolute paths, for the listeners; see [watches]. The snapshot is held weakly so it can't outlive a refresh. */
    @Volatile private var watched: kotlin.Pair<java.lang.ref.WeakReference<ReviewSnapshot>, Set<String>>? = null

    /** Paths edited since the review last stopped and redrew; see [markStale]. */
    private val stalePaths = hashSetOf<String>()
    private var staleFlushQueued = false
    private var repositoriesJob: Job? = null

    /** Preparing a canvas of the selected file; one at a time, as it resolves every changed file. */
    private var openJob: Job? = null
    private var request = ReviewDiffRequest()
    private val tree = Tree(DefaultMutableTreeNode("Changes"))
    private val untracked =
        UntrackedFilesTree { file, selected ->
            if (selected) included += file.absolutePath else included -= file.absolutePath
            unpin()
            invalidateDiff(setOf(file.path, file.absolutePath))
            refresh()
        }
    private val untrackedBlock =
        JPanel(BorderLayout(0, JBUI.scale(2))).apply {
            minimumSize = JBUI.size(200, 160)
            border = JBUI.Borders.emptyLeft(4)
            add(
                JLabel("Untracked · include in review").apply {
                    font = JBFont.label().asBold()
                    toolTipText = "Selection only includes a file in this review; it does not stage it in version control."
                },
                BorderLayout.NORTH,
            )
            add(JBScrollPane(untracked), BorderLayout.CENTER)
        }
    private val status = JLabel("Loading diff…")
    private val sourceControls =
        DiffReviewSourceControls(onRefresh = { refreshDiff() }) { draft ->
            try {
                request = draft.validated()
                unpin()
                invalidateDiff()
                refresh()
            } catch (e: IllegalArgumentException) {
                LOG.debug("Invalid diff review source", e)
                status.text = e.message
            }
        }

    /**
     * The changed files beside the untracked files to include, above the status line and the selection's action, on the Start
     * page below the diff.
     */
    private val filesPanel =
        JPanel(BorderLayout(0, JBUI.scale(2))).apply {
            minimumSize = JBUI.size(280, 160)
            val files =
                JPanel(BorderLayout(0, JBUI.scale(2))).apply {
                    minimumSize = JBUI.size(280, 160)
                    add(JLabel("Tracked changes").apply { font = JBFont.label().asBold() }, BorderLayout.NORTH)
                    add(JBScrollPane(tree), BorderLayout.CENTER)
                }
            add(
                OnePixelSplitter(false, 0.65f).apply {
                    // Apply the proportion at layout time, including when the Start page first gets its editor size.
                    firstComponent = files
                    secondComponent = untrackedBlock
                    setHonorComponentsMinimumSize(true)
                },
                BorderLayout.CENTER,
            )
            add(
                status,
                BorderLayout.SOUTH,
            )
        }

    /** The hub in the editor area, with the tiles of the review's views; the tool window's stripe button opens it. */
    internal val hub = ReviewHubScreen(project, ReviewVocabulary.DIFF, openReportViewer = { review.openReportViewer() })

    /** The Start page in the editor area, where the diff is chosen and its files browsed; the Diff tile opens it. */
    internal val start: ReviewStartScreen =
        ReviewStartScreen(
            project,
            ReviewVocabulary.DIFF,
            ReviewStartText(
                heading = "Choose the diff to review",
                hint = "Pick a comparison, check its files, then start the review: summaries, topics, the Diffs wall and charts.",
                source = "Comparison",
                sourceHint =
                    "Uncommitted changes, a revision against the working tree, two branches or commits, or a branch against " +
                        "its merge base. Apply diff loads the files below.",
                files = "Files",
                filesHint = "Double-click a changed file to view its diff; check untracked files to include them in the review.",
            ),
            sourceControls,
            filesPanel,
            ReviewPipeline.diff,
            openReportViewer = { review.openReportViewer() },
        ) { pipelines ->
            review.schedule(pipelines)
            host.openDefault(true)
        }
    private val refreshTimer = Timer(700) { refresh() }.apply { isRepeats = false }

    /** The tool window's content: the review's chat. */
    private val pages = ReviewSidePages()

    /** The panel's one review: its chat, canvas and views follow the Start page's comparison. */
    internal val review =
        DiffReviewWorkspace(project, ::selectedPaths, ::showDiff, openOnCanvas = ::openPathOnCanvas, cache = reviewCache)
    private val host = ReviewHost(project, this, DIFF_REVIEW_TOOL_WINDOW, pages, startupReady, ::selectedPaths, hub, start, review)

    init {
        add(pages, BorderLayout.CENTER)
        com.intellij.openapi.util.Disposer
            .register(this, hub)
        com.intellij.openapi.util.Disposer
            .register(this, start)
        tree.isRootVisible = false
        tree.showsRootHandles = true
        showFileLoading(false)
        TreeSpeedSearch.installOn(tree, true) { path ->
            when (val entry = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
                is ReviewFile -> entry.path
                else -> entry?.toString().orEmpty()
            }
        }
        tree.cellRenderer =
            object : ColoredTreeCellRenderer() {
                override fun customizeCellRenderer(
                    tree: JTree,
                    value: Any?,
                    selected: Boolean,
                    expanded: Boolean,
                    leaf: Boolean,
                    row: Int,
                    hasFocus: Boolean,
                ) {
                    icon =
                        UIManager.getIcon(
                            when {
                                leaf -> "Tree.leafIcon"
                                expanded -> "Tree.openIcon"
                                else -> "Tree.closedIcon"
                            },
                        )
                    toolTipText = null
                    val file = (value as? DefaultMutableTreeNode)?.userObject as? ReviewFile
                    if (file != null) {
                        append("${file.path.substringAfterLast('/')}  [${file.status}]")
                        toolTipText = file.previousPath?.let { "$it → ${file.path}" } ?: file.path
                    } else {
                        append(value?.toString().orEmpty())
                    }
                }
            }
        tree.addTreeSelectionListener {
            host.highlightSelection()
        }
        tree.openFilesOnActivate("showDiff") {
            selectedFile()?.let {
                showDiff(it.path)
                true
            } ?: false
        }
        PopupHandler.installPopupMenu(
            tree,
            DefaultActionGroup(
                object : DumbAwareAction(InsightBundle.message("action.Insight.PickContext.text")) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT

                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabledAndVisible = selectedEntries().isNotEmpty()
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        val entries = selectedEntries()
                        if (tree.selectionCount > 1 || entries.size > 1) {
                            showSelectionContext(entries)
                            return
                        }
                        val path = entries.singleOrNull() ?: return
                        val file = selectedFile()
                        val snapshot = state.snapshot
                        val folderFiles = if (file == null) snapshot.files.filter { it.path.startsWith("$path/") } else emptyList()
                        if (file == null && folderFiles.isEmpty()) return
                        val data = ContextData().put(ContextKeys.REVIEW_SNAPSHOT, snapshot)
                        if (file != null) {
                            data.put(ContextKeys.OPEN_ON_CANVAS) { context: CodeContext -> openOnCanvas(file, context.lines?.first) }
                        }
                        // The tree lists the review's own snapshot, so its actions apply unless that is reloading.
                        if (!state.refreshing) {
                            data.put(REVIEW_CONTEXT_SESSION) { review.diffSession() }
                            data.put(ContextKeys.REVIEW_DESTINATIONS, review.reviewDestinations())
                            data.put(ContextKeys.SUMMARY_GENERATION, review.contextSummaryActions)
                            if (file != null) data.put(ContextKeys.WALK_SCOPE) { context -> review.walkthroughOf(file, context) }
                            data.put(ContextKeys.OPEN_ON_DIFFS_WALL) { context ->
                                val paths = context.files.toSet()
                                val files = snapshot.files.filter { it.path in paths }
                                if (files.isNotEmpty()) review.openDiffsWall(files, context.label)
                            }
                        }
                        prepareContextPicker(project, tree, tree.selectionAnchor()) {
                            if (file != null) {
                                val side = file.defaultSide
                                reviewDiffPick(project, ContextOrigin.OTHER, file, null, side, snapshot.files, data)
                            } else {
                                ContextPick(ContextOrigin.OTHER, listOf(directoryScope(path, folderFiles)), data)
                            }
                        }
                    }
                },
                host.toChatAction(
                    "Focus the review's chat on the selection, with its summaries and diff in context",
                    enabled = { !state.refreshing },
                    entries = ::selectedEntries,
                ) {
                    status.text = "The selection is not among the review's loaded changes. Retry after loading completes."
                },
            ),
            "Insight.DiffReviewFiles",
        )
        PopupHandler.installPopupMenu(
            untracked,
            DefaultActionGroup(
                object : DumbAwareAction(InsightBundle.message("action.Insight.PickContext.text")) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT

                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabledAndVisible = untracked.selectedFiles().isNotEmpty()
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        val files = untracked.selectedFiles()
                        if (files.isEmpty()) return
                        val reviewing = !state.refreshing
                        prepareContextPicker(project, untracked, untracked.selectionAnchor()) {
                            untrackedFilesPick(project, files) { data ->
                                if (reviewing) {
                                    data.put(ContextKeys.REVIEW_DESTINATIONS, review.reviewDestinations())
                                    data.put(ContextKeys.SUMMARY_GENERATION, review.contextSummaryActions)
                                }
                            }
                        }
                    }
                },
            ),
            "Insight.DiffReviewUntracked",
        )
        project.messageBus.connect(this).apply {
            subscribe(
                ProjectLevelVcsManager.VCS_CONFIGURATION_CHANGED,
                object : VcsMappingListener {
                    override fun directoryMappingChanged() {
                        scope.launch { if (!disposed) loadRepositories() }
                    }
                },
            )
            subscribe(
                ChangeListListener.TOPIC,
                object : ChangeListListener {
                    override fun changeListUpdateDone() {
                        if (request.mode.usesWorkingTree) scheduleRefresh()
                    }
                },
            )
            subscribe(
                VirtualFileManager.VFS_CHANGES,
                object : BulkFileListener {
                    override fun after(events: List<VFileEvent>) {
                        if (!request.mode.usesWorkingTree) return
                        val affected = events.mapNotNullTo(hashSetOf()) { event -> event.path.takeIf(::watches) }
                        if (affected.isNotEmpty()) scheduleRefresh(affected)
                    }
                },
            )
        }
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(
            object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) {
                    if (!request.mode.usesWorkingTree) return
                    val path = FileDocumentManager.getInstance().getFile(event.document)?.path ?: return
                    if (watches(path)) scheduleRefresh(setOf(path))
                }
            },
            this,
        )
        loadRepositories()
        refresh()
    }

    private fun refreshDiff() {
        unpin()
        loadRepositories()
        invalidateDiff()
        readMemo = ReviewReadMemo()
        if (request.mode.usesWorkingTree) {
            ChangeListManager.getInstance(project).invokeAfterUpdate(true) { if (!disposed) refresh() }
        } else {
            refresh()
        }
    }

    private fun loadRepositories() {
        repositoriesJob?.cancel()
        repositoriesJob =
            scope.launch {
                try {
                    runCatchingReported(LOG, "Repository discovery failed") {
                        val repositories =
                            withBackgroundProgress(project, "Finding review repositories") {
                                withContext(Dispatchers.IO) {
                                    ReviewDiffProvider.EP_NAME.extensionList
                                        .flatMap { it.repositories(project) }
                                        .distinctBy { it.path }
                                }
                            }
                        sourceControls.setRepositories(
                            repositories,
                            preferredReviewRepository(
                                repositories,
                                FileEditorManager
                                    .getInstance(project)
                                    .selectedFiles
                                    .firstOrNull()
                                    ?.path,
                                ProjectPaths.rootPaths(project),
                            ),
                        )
                    }.onFailure {
                        sourceControls.setRepositoryError(describeFailure(it))
                    }
                } catch (e: CancellationException) {
                    ensureActive()
                    sourceControls.setRepositoryError("Repository discovery cancelled. Refresh to retry.")
                    throw e
                }
            }
    }

    /** Whether a listener event at [path] concerns the review; the snapshot's paths are cached per snapshot. */
    private fun watches(path: String): Boolean {
        if (path in included) return true
        val snapshot = state.snapshot
        val paths =
            watched?.takeIf { it.first.get() === snapshot }?.second
                ?: snapshot.files.mapTo(hashSetOf()) { it.absolutePath }.also { watched = java.lang.ref.WeakReference(snapshot) to it }
        return path in paths
    }

    /** Called from document and VFS callbacks: only marks data stale there, and coalesces the rest into [refreshTimer]. */
    private fun scheduleRefresh(affectedPaths: Set<String>? = null) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater { scheduleRefresh(affectedPaths) }
            return
        }
        if (disposed || pinned) return
        affectedPaths?.let(::markStale)
        refreshTimer.restart()
    }

    /**
     * Disables stale-data actions at once, cheaply enough for an event callback such as each keystroke. Stopping the
     * review's work and redrawing its canvas runs once per burst, after the callback, in [flushStale].
     */
    private fun markStale(affectedPaths: Set<String>) {
        state.refreshing = true
        review.markStale(affectedPaths)
        refreshJob?.cancel()
        status.text = "Loading ${request.mode.title.lowercase()}…"
        stalePaths += affectedPaths
        if (!staleFlushQueued) {
            staleFlushQueued = true
            SwingUtilities.invokeLater(::flushStale)
        }
    }

    private fun flushStale() {
        staleFlushQueued = false
        if (disposed || stalePaths.isEmpty()) return
        val paths = stalePaths.toSet()
        stalePaths.clear()
        review.invalidate(stop = true, paths)
    }

    private fun invalidateDiff(affectedPaths: Set<String>? = null) {
        state.refreshing = true
        review.invalidate(stop = true, affectedPaths)
        refreshJob?.cancel()
        status.text = "Loading ${request.mode.title.lowercase()}…"
    }

    private fun refresh() {
        if (disposed || pinned) return
        // A review marked stale stops before the reload, so a newer snapshot never meets a later invalidation.
        flushStale()
        refreshTimer.stop()
        refreshJob?.cancel()
        // Known edits, explicit refreshes and new requests already blocked the review (markStale/invalidateDiff). A speculative
        // reload, such as after an unrelated VCS update, leaves the review's tools and saves running: update() stops them
        // only when the revision actually changes. The file trees and status show the panel's own loading state.
        status.text = "Loading ${request.mode.title.lowercase()}…"
        val selected = included.toSet()
        val selectedRequest = request
        val previousFiles = state.snapshot.files
        val memo = readMemo
        showFileLoading(true)
        refreshJob =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    runCatchingReported(LOG, "Could not load diff") {
                        val snapshot =
                            withBackgroundProgress(project, "Loading diff review: ${selectedRequest.mode.title}") {
                                withContext(Dispatchers.IO) {
                                    DiffReviewLoader(project).load(selected, selectedRequest, previousFiles, memo)
                                }
                            }
                        state.preloadCache(snapshot.comparison.request)
                        val removed = review.update(snapshot)
                        if (selectedRequest.mode.usesWorkingTree) {
                            included.retainAll(snapshot.untracked.mapTo(hashSetOf()) { it.absolutePath })
                        }
                        renderFiles()
                        status.text = "${snapshot.files.size} files" +
                            if (selectedRequest.mode.usesWorkingTree) {
                                " · ${snapshot.untracked.count { it.absolutePath !in included }} untracked outside review"
                            } else {
                                " · ${snapshot.comparison.summary}"
                            }
                        val patchOnly = snapshot.files.count { it.textOmitted }
                        if (patchOnly > 0) status.text += " · $patchOnly patch only (large change)"
                        if (removed > 0) status.text += " · $removed outdated notes removed"
                    }.onFailure {
                        status.text = "Could not load diff: ${describeFailure(it)}"
                        // A blocked review stays blocked until a successful refresh; an unblocked one keeps its snapshot.
                    }
                } catch (e: CancellationException) {
                    ensureActive()
                    status.text = "Diff loading cancelled. Refresh to retry."
                    throw e
                } finally {
                    if (refreshJob === coroutineContext[Job]) {
                        refreshJob = null
                        showFileLoading(false)
                        status.toolTipText = status.text
                    }
                }
            }
        refreshJob?.start()
    }

    private fun showFileLoading(loading: Boolean) {
        tree.showReviewFileLoading(loading, InsightBundle.message("review.files.empty.tracked"), ::refreshDiff)
        untracked.showReviewFileLoading(loading, InsightBundle.message("review.files.empty.untracked"), ::refreshDiff)
    }

    fun openCanvas(focus: Boolean = false) {
        host.openCanvas(focus)
    }

    /** Opens the hub, with the review's views. */
    fun openReview(focus: Boolean = false) {
        host.openDefault(focus)
    }

    /** Appends [markdown] to the review's chat input, shows the chat, and focuses the input. */
    fun askInChat(markdown: String) = host.askInChat(markdown)

    /**
     * The review for a summary of [file]: the current one when it holds the same change, else the review pinned to [file]
     * alone, as captured from another diff. A pinned review ignores edits until the Start page applies or refreshes a
     * comparison again.
     */
    internal fun summaryReview(file: ReviewFile): DiffReviewWorkspace? {
        if (disposed) return null
        if (!state.refreshing && state.snapshot.files.any { isSameChange(it, file) }) return review
        val comparison = ReviewComparison(capturedLabels = file.beforeLabel to file.afterLabel)
        val snapshot = ReviewSnapshot(listOf(file), emptyList(), comparison)
        refreshTimer.stop()
        refreshJob?.cancel()
        stalePaths.clear()
        pinned = true
        review.invalidate(stop = true)
        // The captured diff was not asked to run what the Start page scheduled for the comparison.
        review.dropScheduledPipelines()
        review.initializeSnapshot(comparison.request) {
            review.update(snapshot)
            renderFiles()
            status.text =
                "Showing the captured diff of ${file.path}. Refresh or apply a comparison to review ${request.mode.title.lowercase()}."
            status.toolTipText = status.text
        }
        return review
    }

    /** Leaves a captured diff for the Start page's comparison; see [summaryReview]. */
    private fun unpin() {
        pinned = false
    }

    /** The review's file summary of the change [file]. */
    internal fun findFileSummary(file: ReviewFile): String? = findFileSummary { isSameChange(it, file) }

    /** The review's file summary of the first file that [matcher] accepts. */
    internal fun findFileSummary(matcher: (ReviewFile) -> Boolean): String? {
        if (disposed || state.refreshing) return null
        val match = state.snapshot.files.firstOrNull(matcher) ?: return null
        return state.summaries.textFor(match.path, SummaryKind.FILE)?.takeIf { it.isNotBlank() }
    }

    /** The review's summary of the whole change, when it covers [files]. */
    internal fun findChangeSummary(files: List<ReviewFile>): String? {
        if (disposed || files.isEmpty() || state.refreshing) return null
        if (!coversChange(state.snapshot.files, changeIdentity(files))) return null
        return state.summaries.textFor("", SummaryKind.ROOT)?.takeIf { it.isNotBlank() }
    }

    /** Opens a wall block's file, which need not be the tree's selection. */
    private fun openPathOnCanvas(
        path: String,
        line: Int? = null,
    ) {
        openOnCanvas(state.snapshot.files.firstOrNull { it.path == path } ?: return, line)
    }

    private fun openOnCanvas(
        selected: ReviewFile,
        line: Int? = null,
    ) {
        if (state.refreshing || openJob?.isActive == true) return
        val snapshot = state.snapshot
        openJob =
            scope.launch {
                status.text = "Finding related changes for ${selected.path}…"
                try {
                    runCatchingReported(LOG, "Could not open diff on canvas") {
                        val prepared =
                            withBackgroundProgress(project, "Opening related changes: ${selected.path}") {
                                withContext(Dispatchers.Default) { prepareDiffCanvasSession(project, snapshot, selected.path, line = line) }
                            }
                        check(!state.refreshing && state.snapshot == snapshot) { "The diff changed. Retry after refreshing." }
                        openCanvasSessionTab(project, prepared.file)
                        val shown = prepared.file.session.cards.size
                        val pending = prepared.file.session.pendingFiles.size
                        status.text =
                            (
                                if (pending > 0) {
                                    "Opened $shown of ${shown + pending} related changed files on canvas (load more on the canvas)"
                                } else {
                                    "Opened $shown related changed files on canvas"
                                }
                            ) +
                            if (prepared.unavailable.isEmpty()) {
                                ""
                            } else {
                                " · ${prepared.unavailable.size} files could not be analyzed (missing, unsupported, or different from the reviewed source)"
                            }
                        status.toolTipText = prepared.unavailable.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: status.text
                    }.onFailure {
                        status.text = "Could not open canvas: ${describeFailure(it)}"
                        status.toolTipText = status.text
                    }
                } catch (e: CancellationException) {
                    ensureActive()
                    status.text = "Opening canvas cancelled. Retry from the file menu."
                    throw e
                }
            }
    }

    /** Opens Context for several selected files and folders: the change over their files, folders expanded to the snapshot's files. */
    private fun showSelectionContext(entries: List<String>) {
        val snapshot = state.snapshot
        val files = sourcesOfEntries(snapshot.files, entries)
        if (files.isEmpty()) return
        val data = ContextData().put(ContextKeys.REVIEW_SNAPSHOT, snapshot)
        putReviewSources(data, files)
        // The tree lists the review's own snapshot, so its actions apply unless that is reloading.
        if (!state.refreshing) {
            data.put(REVIEW_CONTEXT_SESSION) { review.diffSession() }
            data.put(ContextKeys.REVIEW_DESTINATIONS, review.reviewDestinations())
            data.put(ContextKeys.SUMMARY_GENERATION, review.contextSummaryActions)
            data.put(ContextKeys.OPEN_ON_DIFFS_WALL) { context ->
                val paths = context.files.toSet()
                val shown = snapshot.files.filter { it.path in paths }
                if (shown.isNotEmpty()) review.openDiffsWall(shown, context.label)
            }
        }
        prepareContextPicker(project, tree, tree.selectionAnchor()) {
            val lead = files.first()
            val side = lead.defaultSide
            val pick = reviewDiffPick(project, ContextOrigin.OTHER, lead, null, side, files, data)
            // Several files were selected together, so their change is what the picker offers first.
            val change = pick.candidates.indexOfFirst { it.kind == ContextScopeKind.CHANGE }.takeIf { it >= 0 }
            if (change == null) pick else ContextPick(pick.origin, pick.candidates, pick.data, change)
        }
    }

    private fun selectedFile(): ReviewFile? = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? ReviewFile

    /** The selected files and folders by path; folder nodes hold only their name, so the path is read from the tree. */
    private fun selectedEntries(): List<String> =
        tree.selectionPaths
            .orEmpty()
            .mapNotNull { path ->
                when (val entry = (path.lastPathComponent as DefaultMutableTreeNode).userObject) {
                    is ReviewFile -> entry.path
                    is String -> path.path.drop(1).joinToString("/") { (it as DefaultMutableTreeNode).userObject.toString() }
                    else -> null
                }
            }.distinct()

    private fun selectedPaths(): List<String> = tree.selectedFilePaths<ReviewFile>()

    private fun renderFiles() {
        fun folderPaths(root: DefaultMutableTreeNode) =
            root
                .depthFirstEnumeration()
                .toList()
                .filterIsInstance<DefaultMutableTreeNode>()
                .filter { it !== root && it.userObject !is ReviewFile }
                .associateBy { node ->
                    node.path.drop(1).joinToString("/") { (it as DefaultMutableTreeNode).userObject.toString() }
                }
        val expanded =
            folderPaths(tree.model.root as DefaultMutableTreeNode)
                .filterValues { tree.isExpanded(TreePath(it.path)) }
                .keys
        val (root, selectedNodes) = buildDiffFileTree(state.snapshot.files, selectedPaths().toSet())
        tree.model = DefaultTreeModel(root)
        for (node in root.preorderEnumeration().toList()) {
            node as DefaultMutableTreeNode
            if (node === root || node.userObject is ReviewFile) continue
            val path = node.path.drop(1).joinToString("/") { (it as DefaultMutableTreeNode).userObject.toString() }
            val parent = node.parent as DefaultMutableTreeNode
            if (path in expanded && (parent === root || tree.isExpanded(TreePath(parent.path)))) {
                tree.expandPath(TreePath(node.path))
            }
        }
        tree.selectionPaths = selectedNodes.map { TreePath(it.path) }.toTypedArray()
        untrackedBlock.isVisible = request.mode.usesWorkingTree
        untracked.showFiles(state.snapshot.untracked, included)
    }

    private fun showDiff(path: String) {
        val file = state.snapshot.files.firstOrNull { it.path == path } ?: return
        DiffManager.getInstance().showDiff(project, createDiffRequest(project, file, review::diffSession))
    }

    override fun dispose() {
        disposed = true
        refreshTimer.stop()
        scope.cancel()
    }
}
