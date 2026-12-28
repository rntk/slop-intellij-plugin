package dev.insight.diff

import com.intellij.diff.DiffManager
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
import dev.insight.review.ui.ReviewSidePages
import dev.insight.review.ui.ReviewStartScreen
import dev.insight.review.ui.ReviewStartText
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

    /** Preparing a canvas of the selected file; one at a time, as it resolves every changed file. */
    private var openJob: Job? = null
    private val tree: ChangedFilesTree = ChangedFilesTree(onSelection = { host.highlightSelection() }, onOpen = { showDiff(it.path) })
    private val untracked =
        UntrackedFilesTree { file, selected -> reloader.include(file, selected) }
    private val status = JLabel("Loading diff…")
    private val sourceControls =
        DiffReviewSourceControls(onRefresh = { refreshDiff() }) { draft ->
            try {
                reloader.apply(draft)
            } catch (e: IllegalArgumentException) {
                LOG.debug("Invalid diff review source", e)
                status.text = e.message
            }
        }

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

    private val filesPanel = DiffFilesPanel(tree, untracked, status, onRefresh = ::refreshDiff)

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

    /** The tool window's content: the review's chat. */
    private val pages = ReviewSidePages()

    /** The panel's one review: its chat, canvas and views follow the Start page's comparison. */
    internal val review: DiffReviewWorkspace =
        DiffReviewWorkspace(project, tree::selectedPaths, ::showDiff, openOnCanvas = ::openPathOnCanvas, cache = reviewCache)
    private val host = ReviewHost(project, this, DIFF_REVIEW_TOOL_WINDOW, pages, startupReady, tree::selectedPaths, hub, start, review)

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
                    status.text = text
                }

                override fun loadingStarted() = filesPanel.showLoading(true)

                override fun loadingEnded() {
                    filesPanel.showLoading(false)
                    status.toolTipText = status.text
                }

                override fun showFiles() = renderFiles()
            },
            SwingReloadTiming(),
            afterLocalChanges = { ChangeListManager.getInstance(project).invokeAfterUpdate(true, it) },
        ) { input ->
            withBackgroundProgress(project, "Loading diff review: ${input.request.mode.title}") {
                withContext(Dispatchers.IO) {
                    DiffReviewLoader(project).load(input.included, input.request, input.previousFiles, input.memo)
                }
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
                enabled = { !state.refreshing },
                entries = tree::selectedEntries,
            ) {
                status.text = "The selection is not among the review's loaded changes. Retry after loading completes."
            }
        DiffFilesMenus(project, review, tree, untracked, toChat, ::openOnCanvas).install()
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
        repositories.load()
        reloader.refresh()
    }

    private fun refreshDiff() {
        repositories.load()
        reloader.reloadAll()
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
        reloader.pin()
        review.invalidate(stop = true)
        // The captured diff was not asked to run what the Start page scheduled for the comparison.
        review.dropScheduledPipelines()
        review.initializeSnapshot(comparison.request) {
            review.update(snapshot)
            renderFiles()
            status.text =
                "Showing the captured diff of ${file.path}. Refresh or apply a comparison to review ${reloader.request.mode.title.lowercase()}."
            status.toolTipText = status.text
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
                        status.text = diffCanvasOpenedText(shown, pending, prepared.unavailable.size)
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

    private fun renderFiles() = filesPanel.showFiles(state.snapshot, reloader.request.mode.usesWorkingTree, reloader.included)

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
