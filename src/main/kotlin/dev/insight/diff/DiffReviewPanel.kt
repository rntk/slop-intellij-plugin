package dev.insight.diff

import com.intellij.diff.DiffManager
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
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
import dev.insight.canvas.openCanvasSessionTab
import dev.insight.core.ProjectPaths
import dev.insight.core.describeFailure
import dev.insight.core.runCatchingReported
import dev.insight.model.ReviewFile
import dev.insight.model.SummaryKind
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ui.REVIEW_TOOL_WINDOW
import dev.insight.review.ui.ReviewHost
import dev.insight.review.ui.ReviewHubScreen
import dev.insight.review.ui.ReviewLauncher
import dev.insight.review.ui.ReviewSidePages
import dev.insight.review.ui.ReviewStartScreen
import dev.insight.review.ui.ReviewStartSource
import dev.insight.review.ui.ReviewStartSources
import dev.insight.review.ui.ReviewStartText
import dev.insight.settings.PreferenceKeys
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer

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

    private var disposed = false
    private var initialized = false

    /** Preparing a canvas of the selected file; one at a time, as it resolves every changed file. */
    private var openJob: Job? = null
    private val tree: ChangedFilesTree = ChangedFilesTree(onSelection = { host.highlightSelection() }, onOpen = { showListedDiff(it.path) })
    private val untracked: UntrackedFilesTree =
        UntrackedFilesTree { file, selected ->
            if (preview.isActive) preview.include(file, selected) else reloader.include(file, selected)
        }
    private val status = JLabel("Loading diff…")
    private val sourceControls =
        DiffReviewSourceControls(
            onEdit = { ReviewLauncher.getInstance(project).inputsChanged() },
            onSubmit = { ReviewLauncher.getInstance(project).start() },
        )
    private val commitsPanel = ComparisonCommitsPanel(onSwap = sourceControls::swapRevisions)

    /** Set while the review was started on a diff still loading: the Start page comes back if that fails. */
    private var reopenOnFailure = false

    private val repositories =
        ReviewRepositoriesLoader(
            scope,
            discover = {
                withBackgroundProgress(project, "Finding review repositories") {
                    withContext(Dispatchers.IO) {
                        ReviewDiffProvider.EP_NAME.extensionList
                            .flatMap { it.repositories(project) }
                            .distinctBy { it.path }
                    }
                }
            },
            onFound = {
                val preferred = preferredReviewRepository(it, selectedEditorPath(project), ProjectPaths.rootPaths(project))
                sourceControls.setRepositories(it, preferred)
            },
            onError = sourceControls::setRepositoryError,
        )

    private val filesPanel: DiffFilesPanel = DiffFilesPanel(tree, untracked, status, onRefresh = ::refreshDiff)

    /** What the review last said and whether it loads, shown again when a preview ends. */
    private var reviewStatus = status.text
    private var reviewLoading = false
    private var reviewError: String? = null
    private var previewLoading = false
    private var previewError: String? = null
    private var validationError: String? = null

    /** The files of a comparison picked on the Start page while the review is on another. */
    private val preview: DiffReviewPreview =
        DiffReviewPreview(
            scope,
            object : DiffReloadView {
                override fun showStatus(text: String) {
                    if (text.startsWith("Could not load diff:") || text.startsWith("Diff loading cancelled")) {
                        previewError = text
                        renderCommits()
                    }
                    setStatus(text)
                }

                override fun loadingStarted() {
                    previewLoading = true
                    previewError = null
                    validationError = null
                    filesPanel.showLoading(true)
                    renderCommits()
                }

                override fun loadingEnded() {
                    previewLoading = false
                    filesPanel.showLoading(false)
                    renderCommits()
                }

                override fun showFiles() {
                    if (preview.snapshot != null) previewError = null
                    renderFiles()
                    renderCommits()
                }
            },
        ) { input -> withContext(Dispatchers.IO) { loadDiff(input) } }

    /** The hub in the editor area, with the tiles of the review's views; the tool window's stripe button opens it. */
    internal val hub =
        ReviewHubScreen(
            project,
            ReviewVocabulary.DIFF,
            openReportViewer = { review.openReportViewer() },
            onClearCanvas = { review.clearCanvas() },
        )

    /** The Start page in the editor area, where the diff is chosen and its files browsed; the Diff tile opens it. */
    internal val start: ReviewStartScreen =
        ReviewStartScreen(
            project,
            ReviewVocabulary.DIFF,
            ReviewStartText(
                files = "Files",
                filesHint = "Double-click a changed file to view its diff; check untracked files to include them in the review.",
            ),
            DiffStartSources(),
            filesPanel,
            status,
            ReviewPipeline.diff,
            openReportViewer = { review.openReportViewer() },
        ) { pipelines ->
            reopenOnFailure = state.refreshing
            review.schedule(pipelines)
            host.openDefault(true)
        }

    /** The tool window's content: the review's chat. */
    private val pages = ReviewSidePages()

    /** The panel's one review: its chat, canvas and views follow the Start page's comparison. */
    internal val review: DiffReviewWorkspace =
        DiffReviewWorkspace(project, ::selectedPaths, ::showDiff, openOnCanvas = ::openPathOnCanvas, cache = reviewCache)
    private val host = ReviewHost(project, this, DIFF_REVIEW_TOOL_WINDOW, pages, startupReady, ::selectedPaths, hub, start, review)

    private val reloader: DiffReviewReloader =
        DiffReviewReloader(
            scope,
            object : ReloadedReview {
                override val snapshot get() = state.snapshot

                override fun markStale(paths: Set<String>) {
                    state.refreshing = true
                    review.markStale(paths)
                }

                override fun invalidate(paths: Set<String>?) = review.invalidate(stop = true, paths)

                override suspend fun preloadCache(request: ReviewDiffRequest) = state.preloadCache(request)

                override fun update(snapshot: ReviewSnapshot) = review.update(snapshot)
            },
            object : DiffReloadView {
                override fun showStatus(text: String) {
                    if (text.startsWith("Could not load diff:") || text.startsWith("Diff loading cancelled")) {
                        reviewError = text
                    }
                    showReviewStatus(text)
                }

                override fun loadingStarted() {
                    reviewError = null
                    showReviewLoading(true)
                }

                override fun loadFailed() {
                    if (reopenOnFailure) start.open(true)
                }

                override fun loadingEnded() {
                    reopenOnFailure = false
                    showReviewLoading(false)
                }

                override fun showFiles() {
                    reviewError = null
                    renderFiles()
                }
            },
            SwingReloadTiming(),
            afterLocalChanges = { ChangeListManager.getInstance(project).invokeAfterUpdate(true, it) },
        ) { input ->
            withBackgroundProgress(project, "Loading diff review: ${input.request.mode.title}") {
                withContext(Dispatchers.IO) { loadDiff(input) }
            }
        }

    init {
        add(pages, BorderLayout.CENTER)
        com.intellij.openapi.util.Disposer
            .register(this, hub)
        com.intellij.openapi.util.Disposer
            .register(this, start)
        val toChat =
            host.toChatAction(
                "Focus the review's chat on the selection, with its summaries and diff in context",
                enabled = { !state.refreshing && !preview.isActive },
                entries = tree::selectedEntries,
            ) {
                showReviewStatus("The selection is not among the review's loaded changes. Retry after loading completes.")
            }
        DiffFilesMenus(project, review, tree, untracked, toChat, ::openOnCanvas, listsReview = { !preview.isActive }).install()
        project.messageBus.connect(this).apply {
            subscribe(
                ProjectLevelVcsManager.VCS_CONFIGURATION_CHANGED,
                object : VcsMappingListener {
                    override fun directoryMappingChanged() {
                        scope.launch { if (!disposed) repositories.load() }
                    }
                },
            )
            subscribe(
                ChangeListListener.TOPIC,
                object : ChangeListListener {
                    override fun changeListUpdateDone() {
                        reloader.localChangesUpdated()
                    }
                },
            )
            subscribe(
                VirtualFileManager.VFS_CHANGES,
                object : BulkFileListener {
                    override fun after(events: List<VFileEvent>) = reloader.edited(events.asSequence().map { it.path })
                },
            )
        }
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(
            object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) {
                    // Looked up only when the reloader reads the path.
                    reloader.edited(sequenceOf(event.document).mapNotNull { FileDocumentManager.getInstance().getFile(it)?.path })
                }
            },
            this,
        )
        initialized = true
        host.openStartPage()
        repositories.load()
        reloader.refresh()
    }

    /** One source per kind of comparison. */
    private inner class DiffStartSources : ReviewStartSources {
        private val preferences = PropertiesComponent.getInstance(project)
        private val modes =
            listOf(ReviewDiffMode.LOCAL, ReviewDiffMode.MERGE_BASE, ReviewDiffMode.REVISIONS, ReviewDiffMode.WORKING_TREE).associateWith {
                ReviewStartSource("diff-${it.name.lowercase()}", it.title, it.hint)
            }
        override val options = modes.values.toList()
        override var applied = modes.getValue(ReviewDiffMode.LOCAL)
            private set
        override val shown get() = preview.request?.let { modes.getValue(it.mode) } ?: applied
        override val fields get() = sourceControls
        override val details get() = commitsPanel

        init {
            sourceControls.showRevisions(
                preferences.getValue(PreferenceKeys.START_DIFF_BASE, "HEAD"),
                preferences.getValue(PreferenceKeys.START_DIFF_TARGET, "HEAD"),
            )
        }

        override fun select(source: ReviewStartSource) {
            sourceControls.mode = modes.entries.first { it.value === source }.key
            validationError = null
            renderCommits()
        }

        override fun preview(): String? {
            val hadValidationError = validationError != null
            val error =
                withDraft { draft ->
                    validationError = null
                    if (reloader.isOn(draft)) closePreview() else preview.show(draft, reloader.included)
                }
            if (error != null) {
                validationError = error
                renderCommits()
            } else if (hadValidationError) {
                renderCommits()
            }
            return error
        }

        override fun apply(): String? {
            val hadValidationError = validationError != null
            return withDraft { draft ->
                validationError = null
                val include = preview.included.toSet().takeIf { preview.request == draft && draft.mode.usesWorkingTree }
                closePreview()
                if (!reloader.isCurrent(draft)) {
                    applied = modes.getValue(draft.mode)
                    reloader.apply(draft, include)
                    // What was scheduled for the previous comparison must not run on this one.
                    review.dropScheduledPipelines()
                } else if (hadValidationError) {
                    renderCommits()
                }
            }
        }

        private fun withDraft(use: (ReviewDiffRequest) -> Unit): String? {
            val draft =
                try {
                    sourceControls.draft().validated()
                } catch (e: IllegalArgumentException) {
                    LOG.debug("Invalid diff review source", e)
                    return e.message ?: "Choose a comparison."
                }
            use(draft)
            return null
        }

        override fun refresh() = refreshDiff()

        override fun remember() {
            val request = reloader.request
            if (request.mode == ReviewDiffMode.LOCAL) return
            preferences.setValue(PreferenceKeys.START_DIFF_BASE, request.base)
            if (!request.mode.usesWorkingTree) preferences.setValue(PreferenceKeys.START_DIFF_TARGET, request.target)
        }
    }

    private fun refreshDiff() {
        repositories.load()
        if (preview.isActive) preview.refresh() else reloader.reloadAll()
    }

    private suspend fun loadDiff(input: DiffLoad) =
        DiffReviewLoader(project).load(input.included, input.request, input.previousFiles, input.memo)

    private fun setStatus(text: String) {
        status.text = text
        status.toolTipText = text
    }

    private fun showReviewStatus(
        text: String,
        toolTip: String = text,
    ) {
        reviewStatus = text
        if (preview.isActive) return
        status.text = text
        status.toolTipText = toolTip
    }

    private fun showReviewLoading(loading: Boolean) {
        reviewLoading = loading
        if (!preview.isActive) {
            filesPanel.showLoading(loading)
            renderCommits()
        }
    }

    /** Shows the review's own files again. */
    private fun closePreview() {
        if (!preview.close()) return
        previewLoading = false
        previewError = null
        setStatus(reviewStatus)
        renderFiles()
        renderCommits()
        filesPanel.showLoading(reviewLoading)
    }

    private fun renderCommits() {
        val mode = sourceControls.mode
        val activeReloader = if (initialized) reloader else null
        val presentation =
            resolveComparisonCommitsPresentation(
                mode = mode,
                validationError = validationError,
                previewActive = preview.isActive,
                previewRequest = preview.request,
                previewSnapshot = preview.snapshot,
                previewLoading = previewLoading,
                previewError = previewError,
                reloaderRequest = activeReloader?.request,
                reviewSnapshot = if (initialized) state.snapshot else null,
                reviewLoading = reviewLoading,
                reviewError = reviewError,
            )
        commitsPanel.render(presentation)
        if (initialized) ReviewLauncher.getInstance(project).update()
    }

    /** The review's files selected on the Start page; previewed files are not among them. */
    private fun selectedPaths(): List<String> = if (preview.isActive) emptyList() else tree.selectedPaths()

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
        reloader.pin()
        review.invalidate(stop = true)
        // The captured diff was not asked to run what the Start page scheduled for the comparison.
        review.dropScheduledPipelines()
        review.initializeSnapshot(comparison.request) {
            review.update(snapshot)
            renderFiles()
            showReviewStatus(
                "Showing the captured diff of ${file.path}. Refresh, or start a comparison again, to review ${reloader.request.mode.title.lowercase()}.",
            )
        }
        return review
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
                showReviewStatus("Finding related changes for ${selected.path}…")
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
                        val text = diffCanvasOpenedText(shown, pending, prepared.unavailable.size)
                        showReviewStatus(text, prepared.unavailable.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: text)
                    }.onFailure {
                        showReviewStatus("Could not open canvas: ${describeFailure(it)}")
                    }
                } catch (e: CancellationException) {
                    ensureActive()
                    showReviewStatus("Opening canvas cancelled. Retry from the file menu.")
                    throw e
                }
            }
    }

    /** Lists the previewed files, or else the review's. */
    private fun renderFiles() {
        val previewed = preview.request
        if (previewed == null) {
            filesPanel.showFiles(state.snapshot, reloader.request.mode.usesWorkingTree, reloader.included)
        } else {
            val snapshot = preview.snapshot ?: ReviewSnapshot(emptyList(), emptyList())
            filesPanel.showFiles(snapshot, previewed.mode.usesWorkingTree, preview.included)
        }
        renderCommits()
    }

    private fun showListedDiff(path: String) {
        if (!preview.isActive) return showDiff(path)
        val file = preview.snapshot?.files?.firstOrNull { it.path == path } ?: return
        DiffManager.getInstance().showDiff(project, createDiffRequest(project, file))
    }

    private fun showDiff(path: String) {
        val file = state.snapshot.files.firstOrNull { it.path == path } ?: return
        DiffManager.getInstance().showDiff(project, createDiffRequest(project, file, review::diffSession))
    }

    override fun dispose() {
        disposed = true
        reloader.dispose()
        scope.cancel()
    }
}

/** Joins edits less than 700 ms apart into one reload. */
private class SwingReloadTiming : DiffReloadTiming {
    private var delayed: () -> Unit = {}
    private val timer = Timer(700) { delayed() }.apply { isRepeats = false }

    override fun onUiThread(action: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) action() else SwingUtilities.invokeLater(action)
    }

    override fun afterEvent(action: () -> Unit) = SwingUtilities.invokeLater(action)

    override fun restartDelay(action: () -> Unit) {
        delayed = action
        timer.restart()
    }

    override fun stopDelay() = timer.stop()
}
