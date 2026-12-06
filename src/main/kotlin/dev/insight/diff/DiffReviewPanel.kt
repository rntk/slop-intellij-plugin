package dev.insight.diff

import com.intellij.diff.DiffManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAware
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
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.PopupHandler
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.agent.SourceSide
import dev.insight.canvas.openCanvasSessionTab
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.directoryScope
import dev.insight.context.prepareContextPicker
import dev.insight.context.reviewDiffPick
import dev.insight.core.describeFailure
import dev.insight.core.openInEditor
import dev.insight.core.runCatchingReported
import dev.insight.enrichment.EnrichmentService
import dev.insight.knowledge.ide.ProjectPaths
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewVocabulary
import dev.insight.review.SummaryKind
import dev.insight.review.ui.ReviewHubScreen
import dev.insight.review.ui.ReviewSidePages
import dev.insight.review.ui.ReviewStartScreen
import dev.insight.review.ui.ReviewStartText
import dev.insight.review.ui.ReviewTabsController
import dev.insight.review.ui.openFilesOnActivate
import dev.insight.review.ui.selectedFilePaths
import dev.insight.review.ui.showReviewFileLoading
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
import javax.swing.JButton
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

class DiffReviewToolWindowFactory :
    ToolWindowFactory,
    DumbAware {
    override fun createToolWindowContent(
        project: Project,
        toolWindow: ToolWindow,
    ) {
        val panel = DiffReviewPanel(project)
        toolWindow.contentManager.addContent(
            ContentFactory.getInstance().createContent(panel, "", false).apply {
                setDisposer(panel)
            },
        )
    }
}

/** Opens the hub in the editor area. The tool window stays hidden until a chat is opened. */
class OpenDiffReviewAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val window = e.project?.let { ToolWindowManager.getInstance(it).getToolWindow("Diff Review") } ?: return
        // Reading the contents creates the panel; showing the window instead would open the hub through its listener.
        window.contentManager.contents
            .firstNotNullOfOrNull { it.component as? DiffReviewPanel }
            ?.openReview(true) ?: window.activate(null)
    }
}

/** Opens a review for the displayed comparison without changing the Start page's comparison. */
internal suspend fun diffSummaryReview(
    project: Project,
    file: ReviewFile,
): DiffReviewTab? =
    ToolWindowManager
        .getInstance(project)
        .getToolWindow("Diff Review")
        ?.contentManager
        ?.contents
        ?.firstNotNullOfOrNull { (it.component as? DiffReviewPanel)?.summaryReview(file) }
        ?.also { it.awaitInitialSnapshot() }

/** Existing file diff summary in an open Diff Review tab, without creating the tool window if closed. */
internal fun findDiffFileSummary(
    project: Project,
    file: ReviewFile,
): String? =
    ToolWindowManager
        .getInstance(project)
        .getToolWindow("Diff Review")
        ?.contentManagerIfCreated
        ?.contents
        ?.firstNotNullOfOrNull { (it.component as? DiffReviewPanel)?.findFileSummary(file) }

/** Existing file diff summary in an open Diff Review tab matching [matcher], without creating the tool window if closed. */
internal fun findDiffFileSummary(
    project: Project,
    matcher: (ReviewFile) -> Boolean,
): String? =
    ToolWindowManager
        .getInstance(project)
        .getToolWindow("Diff Review")
        ?.contentManagerIfCreated
        ?.contents
        ?.firstNotNullOfOrNull { (it.component as? DiffReviewPanel)?.findFileSummary(matcher) }

/** Existing whole-change summary in an open Diff Review tab covering [files], without creating the tool window if closed. */
internal fun findDiffChangeSummary(
    project: Project,
    files: List<ReviewFile>,
): String? =
    ToolWindowManager
        .getInstance(project)
        .getToolWindow("Diff Review")
        ?.contentManagerIfCreated
        ?.contents
        ?.firstNotNullOfOrNull { (it.component as? DiffReviewPanel)?.findChangeSummary(files) }

/** Independent from graph analysis: the review is available even before a project graph is built. */
internal class DiffReviewPanel(
    private val project: Project,
    startupReady: Boolean = StartupManager.getInstance(project).postStartupActivityPassed(),
) : JPanel(BorderLayout()),
    Disposable {
    private val scope = uiCoroutineScope(project)
    private val reviewCache = ReviewDiskCache.forProject(project)
    private val state = DiffReviewState()
    private val included = linkedSetOf<String>()
    private var disposed = false
    private var refreshJob: Job? = null

    /** The current snapshot's absolute paths, for the listeners; see [watches]. */
    @Volatile private var watched: kotlin.Pair<ReviewSnapshot, Set<String>>? = null

    /** Paths edited since the affected tabs last stopped and redrew; see [markStale]. */
    private val stalePaths = hashSetOf<String>()
    private var staleFlushQueued = false
    private var repositoriesJob: Job? = null

    /** Preparing a canvas or flowchart of the selected file; one at a time, as both resolve every changed file. */
    private var openJob: Job? = null
    private var request = ReviewDiffRequest()
    private val tree = Tree(DefaultMutableTreeNode("Changes"))
    private val untracked =
        UntrackedFilesTree { file, selected ->
            if (selected) included += file.absolutePath else included -= file.absolutePath
            invalidateDiff(setOf(file.path, file.absolutePath))
            refresh()
        }
    private val untrackedBlock =
        JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            minimumSize = JBUI.size(200, 120)
            border = JBUI.Borders.emptyLeft(8)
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
                invalidateDiff()
                refresh()
            } catch (e: IllegalArgumentException) {
                LOG.debug("Invalid diff review source", e)
                status.text = e.message
            }
        }
    private val newSelectedTab =
        JButton("New tab from selection").apply {
            toolTipText = "Start a fresh chat and canvas scoped to the selected files or folders"
            addActionListener { selectedPaths().toSet().takeIf { it.isNotEmpty() }?.let { tabs.add(it) } }
        }

    /**
     * The changed files beside the untracked files to include, above the status line and the selection's action, on the Start
     * page below the diff.
     */
    private val filesPanel =
        JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            minimumSize = JBUI.size(280, 120)
            val files =
                JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                    minimumSize = JBUI.size(280, 120)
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
                JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
                    add(status, BorderLayout.CENTER)
                    add(newSelectedTab, BorderLayout.EAST)
                },
                BorderLayout.SOUTH,
            )
        }

    /**
     * The hub in the editor area, with the review tabs and the tiles of their views; the tool window's stripe button opens it.
     */
    internal val hub = ReviewHubScreen(project, ReviewVocabulary.DIFF) { tabs.add() }

    /** The Start page in the editor area, where the diff is chosen and its files browsed; each tab's Diff tile opens it. */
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
        ) { pipelines ->
            tabs.selectedLive?.schedule(pipelines)
        }
    private val refreshTimer = Timer(700) { refresh() }.apply { isRepeats = false }

    /** The tool window's content: the selected review tab's chat. */
    private val pages = ReviewSidePages()
    private val tabs: ReviewTabsController<DiffReviewTab> =
        ReviewTabsController(
            project,
            this,
            "Diff Review",
            "All changes",
            "Insight.DiffReviewTabs",
            pages,
            startupReady,
            ::selectedPaths,
            hub = hub,
            start = start,
            create = { paths, focus, toChat ->
                DiffReviewTab(
                    project,
                    paths,
                    ::selectedPaths,
                    ::showDiff,
                    focus = focus,
                    toChat = toChat,
                    openOnCanvas = ::openPathOnCanvas,
                    cache = reviewCache,
                )
            },
        ) { tab ->
            val initial = state.snapshot
            tab.initializeSnapshot(initial.comparison.request) {
                tab.update(initial)
                if (state.refreshing) tab.invalidate(stop = false)
            }
        }

    init {
        add(pages, BorderLayout.CENTER)
        com.intellij.openapi.util.Disposer
            .register(this, hub)
        com.intellij.openapi.util.Disposer
            .register(this, start)
        tabs.add()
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
            tabs.selected?.highlight(selectedPaths().toSet())
            updateControls()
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
                        e.presentation.isEnabledAndVisible =
                            tree.selectionCount == 1 &&
                            selectedEntries().isNotEmpty()
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        val path = selectedEntries().singleOrNull() ?: return
                        val file = selectedFile()
                        val snapshot = state.snapshot
                        val folderFiles = if (file == null) snapshot.files.filter { it.path.startsWith("$path/") } else emptyList()
                        val folderFingerprints = folderFiles.associate { it.path to it.fingerprint }

                        fun includesSelection(tab: DiffReviewTab): Boolean {
                            val files = tab.state.snapshot.files
                            return if (file != null) {
                                files.any { it.path == file.path && it.fingerprint == file.fingerprint }
                            } else {
                                files.count { folderFingerprints[it.path] == it.fingerprint } == folderFiles.size
                            }
                        }
                        val tab = tabs.selected?.takeIf(::includesSelection) ?: tabs.all.firstOrNull(::includesSelection)
                        val data = ContextData().put(ContextKeys.REVIEW_SNAPSHOT, snapshot)
                        if (file !=
                            null
                        ) {
                            data.put(ContextKeys.OPEN_ON_CANVAS) { context: CodeContext -> openOnCanvas(file, context.lines?.first) }
                        }
                        if (tab != null) {
                            data.put(REVIEW_CONTEXT_SESSION) { tab.diffSession() }
                            data.put(ContextKeys.REVIEW_DESTINATIONS, tab.reviewDestinations())
                            data.put(ContextKeys.SUMMARY_GENERATION, tab.contextSummaryActions)
                            if (file != null) data.put(ContextKeys.WALK_SCOPE) { context -> tab.walkthroughOf(file, context) }
                            data.put(ContextKeys.OPEN_ON_DIFFS_WALL) { context ->
                                val paths = context.files.toSet()
                                val files = snapshot.files.filter { it.path in paths }
                                if (files.isNotEmpty()) tab.openDiffsWall(files, context.label)
                            }
                        }
                        if (file == null && folderFiles.isEmpty()) return
                        prepareContextPicker(project, tree, RelativePoint.getCenterOf(tree)) {
                            if (file != null) {
                                val side = if (file.after != null) SourceSide.AFTER else SourceSide.BEFORE
                                reviewDiffPick(project, ContextOrigin.OTHER, file, null, side, snapshot.files, data)
                            } else {
                                ContextPick(ContextOrigin.OTHER, listOf(directoryScope(path, folderFiles)), data)
                            }
                        }
                    }
                },
                object : DumbAwareAction(
                    InsightBundle.message("action.inline.open.flowchart"),
                    InsightBundle.message("action.inline.open.flowchart.description"),
                    null,
                ) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT

                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabled = !state.refreshing &&
                            openJob?.isActive != true &&
                            tree.selectionCount == 1 &&
                            selectedFile() != null
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        openSelectionOnFlowchart()
                    }
                },
                tabs.toChatAction(
                    "Chat about the selection in a new tab, with its summaries and diff in context",
                    enabled = { !state.refreshing },
                    entries = ::selectedEntries,
                ) {
                    status.text = "The selection is not in this tab's changes. Choose the All changes tab or a tab that includes it."
                },
            ),
            "Insight.DiffReviewFiles",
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
        loadRepositories()
        invalidateDiff()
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
            watched?.takeIf { it.first === snapshot }?.second
                ?: snapshot.files.mapTo(hashSetOf()) { it.absolutePath }.also { watched = snapshot to it }
        return path in paths
    }

    /** Called from document and VFS callbacks: only marks data stale there, and coalesces the rest into [refreshTimer]. */
    private fun scheduleRefresh(affectedPaths: Set<String>? = null) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater { scheduleRefresh(affectedPaths) }
            return
        }
        if (disposed) return
        affectedPaths?.let(::markStale)
        refreshTimer.restart()
    }

    /**
     * Disables stale-data actions at once, cheaply enough for an event callback such as each keystroke. Stopping the
     * affected tabs' work and redrawing their canvases runs once per burst, after the callback, in [flushStale].
     */
    private fun markStale(affectedPaths: Set<String>) {
        state.refreshing = true
        tabs.live.forEach { it.markStale(affectedPaths) }
        refreshJob?.cancel()
        status.text = "Loading ${request.mode.title.lowercase()}…"
        updateControls()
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
        tabs.live.forEach { it.invalidate(stop = true, paths) }
    }

    private fun invalidateDiff(affectedPaths: Set<String>? = null) {
        state.refreshing = true
        tabs.live.forEach { it.invalidate(stop = true, affectedPaths) }
        refreshJob?.cancel()
        status.text = "Loading ${request.mode.title.lowercase()}…"
        updateControls()
    }

    private fun refresh() {
        if (disposed) return
        // Tabs marked stale stop before the reload, so a newer snapshot never meets a later invalidation.
        flushStale()
        refreshTimer.stop()
        refreshJob?.cancel()
        state.refreshing = true
        // Known edits already blocked affected tabs. Other refreshes compare scoped revisions on update.
        status.text = "Loading ${request.mode.title.lowercase()}…"
        updateControls()
        val selected = included.toSet()
        val selectedRequest = request
        showFileLoading(true)
        refreshJob =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    runCatchingReported(LOG, "Could not load diff") {
                        val snapshot =
                            withBackgroundProgress(project, "Loading diff review: ${selectedRequest.mode.title}") {
                                withContext(Dispatchers.IO) { DiffReviewLoader(project).load(selected, selectedRequest) }
                            }
                        tabs.preloadLiveCache(snapshot.comparison.request)
                        state.update(snapshot)
                        val removed = tabs.live.sumOf { it.update(snapshot) }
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
                        if (removed > 0) status.text += " · $removed outdated notes removed"
                    }.onFailure {
                        status.text = "Could not load diff: ${describeFailure(it)}"
                        // Affected tabs stay blocked until a successful refresh.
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
                        updateControls()
                    }
                }
            }
        refreshJob?.start()
    }

    private fun showFileLoading(loading: Boolean) {
        tree.showReviewFileLoading(loading, InsightBundle.message("review.files.empty.tracked"), ::refreshDiff)
        untracked.showReviewFileLoading(loading, InsightBundle.message("review.files.empty.untracked"), ::refreshDiff)
    }

    private fun updateControls() {
        newSelectedTab.isEnabled = !state.refreshing && selectedPaths().isNotEmpty()
    }

    fun openCanvas(focus: Boolean = false) {
        tabs.openCanvas(focus)
    }

    /** Opens the hub, with the review tabs and their views. */
    fun openReview(focus: Boolean = false) {
        tabs.openDefault(focus)
    }

    internal fun summaryReview(file: ReviewFile): DiffReviewTab? {
        if (disposed) return null
        val matching =
            (listOfNotNull(tabs.selected) + tabs.all).firstOrNull { tab ->
                !tab.state.refreshing &&
                    tab.state.snapshot.files
                        .any { it.path == file.path && it.fingerprint == file.fingerprint }
            }
        if (matching != null) return matching
        val comparison = ReviewComparison(capturedLabels = file.beforeLabel to file.afterLabel)
        val snapshot = ReviewSnapshot(listOf(file), emptyList(), comparison)
        return tabs.addFrozen(file.path.substringAfterLast('/'), create = { focus, toChat ->
            lateinit var review: DiffReviewTab
            review =
                DiffReviewTab(project, setOf(file.path), { emptyList() }, showDiff = {
                    DiffManager.getInstance().showDiff(project, createDiffRequest(project, file, review::diffSession))
                }, focus = focus, toChat = toChat, cache = reviewCache)
            review
        }) { tab -> tab.initializeSnapshot(snapshot.comparison.request) { tab.update(snapshot) } }
    }

    internal fun findFileSummary(file: ReviewFile): String? {
        if (disposed) return null
        return (listOfNotNull(tabs.selected) + tabs.all).firstNotNullOfOrNull { tab ->
            if (tab.state.refreshing) return@firstNotNullOfOrNull null
            val match =
                tab.state.snapshot.files
                    .firstOrNull { it.path == file.path && it.fingerprint == file.fingerprint }
                    ?: return@firstNotNullOfOrNull null
            tab.state.summaries
                .textFor(match.path, SummaryKind.FILE)
                ?.takeIf { it.isNotBlank() }
        }
    }

    internal fun findFileSummary(matcher: (ReviewFile) -> Boolean): String? {
        if (disposed) return null
        return (listOfNotNull(tabs.selected) + tabs.all).firstNotNullOfOrNull { tab ->
            if (tab.state.refreshing) return@firstNotNullOfOrNull null
            val match =
                tab.state.snapshot.files
                    .firstOrNull(matcher) ?: return@firstNotNullOfOrNull null
            tab.state.summaries
                .textFor(match.path, SummaryKind.FILE)
                ?.takeIf { it.isNotBlank() }
        }
    }

    internal fun findChangeSummary(files: List<ReviewFile>): String? {
        if (disposed || files.isEmpty()) return null
        val target = files.map { it.path to it.fingerprint }.toSet()
        return (listOfNotNull(tabs.selected) + tabs.all).firstNotNullOfOrNull { tab ->
            if (tab.state.refreshing) return@firstNotNullOfOrNull null
            val tabFiles = tab.state.snapshot.files
            if (tabFiles.isEmpty() || tabFiles.map { it.path to it.fingerprint }.toSet() != target) return@firstNotNullOfOrNull null
            tab.state.summaries
                .textFor("", SummaryKind.ROOT)
                ?.takeIf { it.isNotBlank() }
        }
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

    private fun openSelectionOnFlowchart() {
        if (state.refreshing || openJob?.isActive == true || tree.selectionCount != 1) return
        val selected = selectedFile() ?: return
        val snapshot = state.snapshot
        openJob =
            scope.launch {
                status.text = "Charting related changes for ${selected.path}…"
                try {
                    runCatchingReported(LOG, "Could not open diff on flowchart") {
                        val enrichment = project.service<EnrichmentService>().latest
                        val prepared =
                            withBackgroundProgress(project, "Charting related changes: ${selected.path}") {
                                withContext(Dispatchers.Default) { prepareDiffFlowChart(project, snapshot, selected.path, enrichment) }
                            }
                        check(!state.refreshing && state.snapshot == snapshot) { "The diff changed. Retry after refreshing." }
                        prepared.openInEditor(project)
                        val chart = prepared.chart
                        status.text = "Charted ${chart.changed.size} changed functions in ${prepared.stamps.size} related files" +
                            if (prepared.unavailable.isEmpty()) {
                                ""
                            } else {
                                " · ${prepared.unavailable.size} files could not be analyzed (missing, unsupported, or different from the reviewed source)"
                            }
                        status.toolTipText = prepared.unavailable.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: status.text
                    }.onFailure {
                        status.text = "Could not open flowchart: ${describeFailure(it)}"
                        status.toolTipText = status.text
                    }
                } catch (e: CancellationException) {
                    ensureActive()
                    status.text = "Opening flowchart cancelled. Retry from the file menu."
                    throw e
                }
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
        val selection = selectedPaths().toSet()
        val root = DefaultMutableTreeNode("Changes")
        val folders = mutableMapOf("" to root)
        val selectedNodes = mutableListOf<TreePath>()
        for (file in state.snapshot.files) {
            var parent = root
            var prefix = ""
            for (folder in file.path.split('/').dropLast(1)) {
                prefix += "$folder/"
                val owner = parent
                parent = folders.getOrPut(prefix) { DefaultMutableTreeNode(folder).also(owner::add) }
            }
            val node = DefaultMutableTreeNode(file)
            parent.add(node)
            if (file.path in selection) selectedNodes += TreePath(node.path)
        }
        tree.model = DefaultTreeModel(root)
        var row = 0
        while (row < tree.rowCount) tree.expandRow(row++)
        tree.selectionPaths = selectedNodes.toTypedArray()
        untrackedBlock.isVisible = request.mode.usesWorkingTree
        untracked.showFiles(state.snapshot.untracked, included)
    }

    private fun showDiff(path: String) {
        val file = state.snapshot.files.firstOrNull { it.path == path } ?: return
        val tab =
            (listOfNotNull(tabs.selectedLive) + tabs.live).firstOrNull { review ->
                review.state.snapshot.files
                    .any { it.path == file.path && it.fingerprint == file.fingerprint }
            }
        DiffManager.getInstance().showDiff(project, createDiffRequest(project, file, tab?.let { it::diffSession }))
    }

    override fun dispose() {
        disposed = true
        refreshTimer.stop()
        scope.cancel()
    }
}
