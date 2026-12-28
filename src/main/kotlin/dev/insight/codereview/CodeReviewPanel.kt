package dev.insight.codereview

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.startup.StartupManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.PopupHandler
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.agent.findSourceFile
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.capturedSourcePick
import dev.insight.context.directoryScope
import dev.insight.context.prepareContextPicker
import dev.insight.core.readSynchronously
import dev.insight.diff.DiffReviewPanel
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeExclusions
import dev.insight.model.CodeScope
import dev.insight.model.CodeScopeListing
import dev.insight.model.CodeSnapshot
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
import dev.insight.review.ui.openFilesOnActivate
import dev.insight.review.ui.putReviewSources
import dev.insight.review.ui.selectedSourcesScope
import dev.insight.review.ui.selectionAnchor
import dev.insight.review.ui.showReviewFileLoading
import dev.insight.review.ui.sourcesOfEntries
import dev.insight.settings.PreferenceKeys
import dev.insight.ui.focusTarget
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.cancel
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.util.Locale
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.tree.DefaultMutableTreeNode

private val LOG = logger<CodeReviewPanel>()

internal const val CODE_REVIEW_TOOL_WINDOW = REVIEW_TOOL_WINDOW

/**
 * The one review tool window: the chats of the diff review and the code review, one content each. Its stripe button opens the
 * shared Start page, where either review is chosen.
 */
class CodeReviewToolWindowFactory :
    ToolWindowFactory,
    DumbAware {
    override fun createToolWindowContent(
        project: Project,
        toolWindow: ToolWindow,
    ) {
        for ((title, panel) in listOf("Diff" to DiffReviewPanel(project), "Code" to CodeReviewPanel(project))) {
            toolWindow.contentManager.addContent(
                ContentFactory.getInstance().createContent(panel, title, false).apply {
                    setDisposer(panel as Disposable)
                    setPreferredFocusedComponent { panel.focusTarget() ?: panel }
                },
            )
        }
    }
}

/**
 * Passes the Code Review panel to [action], creating it without showing the tool window: the review opens in the editor area,
 * and the side panel shows only once a chat is opened. Should the window have no panel yet, it is activated, which opens the Start page.
 */
internal fun withCodeReviewPanel(
    project: Project,
    action: (CodeReviewPanel) -> Unit,
) {
    val window = ToolWindowManager.getInstance(project).getToolWindow(CODE_REVIEW_TOOL_WINDOW) ?: return

    fun panel() = window.contentManager.contents.firstNotNullOfOrNull { it.component as? CodeReviewPanel }
    panel()?.let(action) ?: window.activate { panel()?.let(action) }
}

class OpenCodeReviewAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { project -> withCodeReviewPanel(project) { it.openReview(true) } }
    }
}

/** Project View and editor tabs: review the code in one project folder, or one entry file and what it depends on. */
class ReviewDirectoryAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val target = target(e)
        e.presentation.isVisible = target != null
        if (target != null && !target.isDirectory) {
            e.presentation.text = InsightBundle.message("action.Insight.ReviewDirectory.file.text")
            e.presentation.description = InsightBundle.message("action.Insight.ReviewDirectory.file.description")
        } else {
            e.presentation.text = InsightBundle.message("action.Insight.ReviewDirectory.text")
            e.presentation.description = InsightBundle.message("action.Insight.ReviewDirectory.description")
        }
        // A directory may contain a content root without itself being in content.
        e.presentation.isEnabled = target != null &&
            e.project?.let {
                val index = ProjectFileIndex.getInstance(it)
                !index.isExcluded(target) && (target.isDirectory || index.isInContent(target))
            } == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val target = target(e) ?: return
        // Choosing the folder or file here is the Start page's choice, so the review continues to the hub of its views.
        withCodeReviewPanel(project) { if (it.setScope(target, load = true)) it.openReview(true) }
    }

    private fun target(e: AnActionEvent): VirtualFile? {
        if (e.project == null) return null
        val files = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY) ?: e.getData(CommonDataKeys.VIRTUAL_FILE)?.let { arrayOf(it) }
        return files?.singleOrNull()
    }
}

class OpenCodeWallAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        e.presentation.isEnabledAndVisible = file != null && e.project?.let { ProjectFileIndex.getInstance(it).isInContent(file) } == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        withCodeReviewPanel(project) { it.openOnCodeWall(file) }
    }
}

/** Searchable action: read the file's place in the Code Review summaries, in the Tree view. */
class ShowInSummaryTreeAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        e.presentation.isEnabledAndVisible = project != null &&
            file != null &&
            !file.isDirectory &&
            ProjectFileIndex.getInstance(project).isInContent(file)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        showInSummaryTree(project, file)
    }
}

/** Opens [file] on a Code wall, loading its scope if necessary. */
internal fun openOnCodeWall(
    project: Project,
    file: VirtualFile,
) {
    withCodeReviewPanel(project) { it.openOnCodeWall(file) }
}

/** Shows [file] in the code review's summaries, in the Tree view; shared by the action and the context picker. */
internal fun showInSummaryTree(
    project: Project,
    file: VirtualFile,
) {
    withCodeReviewPanel(project) { it.showInSummaryTree(file) }
}

/** The code review, moved to the captured [snapshot] unless it already reviews the same files. */
internal suspend fun codeSummaryReview(
    project: Project,
    snapshot: CodeSnapshot,
): CodeReviewWorkspace? = codeReviewPanel(project, create = true)?.summaryReview(snapshot)?.also { it.awaitInitialSnapshot() }

/** The Code Review panel; with [create] false, null while its tool window has not been opened. */
private fun codeReviewPanel(
    project: Project,
    create: Boolean,
): CodeReviewPanel? =
    ToolWindowManager
        .getInstance(project)
        .getToolWindow(CODE_REVIEW_TOOL_WINDOW)
        ?.let { if (create) it.contentManager else it.contentManagerIfCreated }
        ?.contents
        ?.firstNotNullOfOrNull { it.component as? CodeReviewPanel }

/** Existing file summary in the open code review, without creating the tool window if closed. */
internal fun findCodeFileSummary(
    project: Project,
    path: String,
    absolutePath: String?,
    sourceText: String?,
): String? = codeReviewPanel(project, create = false)?.findFileSummary(path, absolutePath, sourceText)

/** Existing directory summary in the open code review, without creating the tool window if closed. */
internal fun findCodeDirectorySummary(
    project: Project,
    path: String,
    absolutePath: String?,
): String? = codeReviewPanel(project, create = false)?.findDirectorySummary(path, absolutePath)

/**
 * The Code Review control panel: the scope folder, its files and skipped files, and the review, with its chat and canvas. Files are reloaded 1.5 s after a file under the scope changes on disk (saved edits included); unchanged files are
 * reused. Independent from graph analysis.
 */
internal class CodeReviewPanel(
    private val project: Project,
    startupReady: Boolean = StartupManager.getInstance(project).postStartupActivityPassed(),
    private val complete: CompletionFn? = null,
) : JPanel(BorderLayout()),
    Disposable {
    private val coroutines = uiCoroutineScope(project)
    private val reviewCache = ReviewDiskCache.forProject(project)
    private var disposed = false

    /** The applied folder; null until one is valid. */
    internal val scope: CodeScope? get() = loading.scope

    /** The fast VFS listing of [scope] shown on the Start page before file contents are loaded. */
    internal val listing: CodeScopeListing? get() = loading.listing

    /** The active review, which may differ from the scope being previewed. */
    internal val snapshot: CodeSnapshot? get() = loading.snapshot
    private val tree = CodeFilesTree()
    private val skippedFiles =
        SkippedFilesPanel(project, skipped = { snapshot?.skipped.orEmpty() }, destinations = { review.reviewDestinations() })
    internal val status = JLabel("Choose a folder or an entry file to review")
    private val scopeControls =
        CodeScopeControls(
            project,
            onEdit = { ReviewLauncher.getInstance(project).inputsChanged() },
            onSubmit = { ReviewLauncher.getInstance(project).start() },
        ).apply {
            field.text = PropertiesComponent.getInstance(project).getValue(PreferenceKeys.START_CODE_PATH, "")
        }
    private val viewFile =
        JButton("View").apply {
            toolTipText = "Open the selected file in File view, with neighboring topics and summaries on hover"
            addActionListener { viewSelectedFile() }
        }
    private val useAsScope =
        JButton(InsightBundle.message("action.inline.use.as.scope")).apply {
            toolTipText = InsightBundle.message("action.inline.use.as.scope.description")
            addActionListener { useSelectedFolderAsScope() }
        }

    /** The files in scope and the skipped files, above the status line and the selection's actions, below the scope on the Start page. */
    private val filesPanel =
        JPanel(BorderLayout(0, JBUI.scale(2))).apply {
            minimumSize = JBUI.size(280, 160)
            add(JBScrollPane(tree), BorderLayout.CENTER)
            add(
                JPanel(BorderLayout(0, JBUI.scale(2))).apply {
                    add(skippedFiles, BorderLayout.CENTER)
                    add(
                        JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
                            add(status, BorderLayout.CENTER)
                            add(
                                JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
                                    add(useAsScope)
                                    add(viewFile)
                                },
                                BorderLayout.EAST,
                            )
                        },
                        BorderLayout.SOUTH,
                    )
                },
                BorderLayout.SOUTH,
            )
        }

    /** The hub in the editor area, with the tiles of the review's views; the tool window's stripe button opens it. */
    internal val hub =
        ReviewHubScreen(
            project,
            ReviewVocabulary.CODE,
            openReportViewer = { review.openReportViewer() },
            onClearCanvas = { review.clearCanvas() },
        )

    /** The Start page in the editor area, where the scope is chosen and its files browsed; the Scope tile opens it. */
    internal val start: ReviewStartScreen =
        ReviewStartScreen(
            project,
            ReviewVocabulary.CODE,
            ReviewStartText(
                files = "Files in scope",
                filesHint =
                    "Double-click a file to open it; select a folder and click Use as Scope (or right-click it) to narrow the review. " +
                        "Files left out of the review are listed below the tree.",
            ),
            CodeStartSources(),
            filesPanel,
            status,
            ReviewPipeline.code,
            openReportViewer = { review.openReportViewer() },
        ) { pipelines ->
            startReview(pipelines)
            host.openDefault(true)
        }

    /** The tool window's content: the review's chat. */
    private val pages = ReviewSidePages()

    /** The panel's one review: its chat, canvas and views follow the Start page's scope. */
    internal val review = CodeReviewWorkspace(project, ::selectedPaths, ::openFile, complete = complete, cache = reviewCache)
    private val loading =
        CodeScopeLoading(
            coroutines,
            ProjectCodeScopeReader(project),
            WorkspaceScopeReview(review),
            StartPageDisplay(),
            isInContent = { ProjectFileIndex.getInstance(project).isInContent(it) },
        )
    private val host = ReviewHost(project, this, CODE_REVIEW_TOOL_WINDOW, pages, startupReady, ::selectedPaths, hub, start, review)

    init {
        add(pages, BorderLayout.CENTER)
        Disposer.register(this, hub)
        Disposer.register(this, start)
        review.invalidate(stop = false)
        showFileLoading(false)
        tree.addTreeSelectionListener {
            host.highlightSelection()
            updateControls()
        }
        tree.openFilesOnActivate("openFile") {
            tree.selectedFilePath()?.let {
                openFile(it, null)
                true
            } ?: false
        }
        PopupHandler.installPopupMenu(
            tree,
            DefaultActionGroup(
                object : DumbAwareAction(
                    InsightBundle.message("action.inline.use.as.scope"),
                    InsightBundle.message("action.inline.use.as.scope.description"),
                    AllIcons.Nodes.Folder,
                ) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT

                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabledAndVisible = canUseSelectedFolderAsScope()
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        useSelectedFolderAsScope()
                    }
                },
                object : DumbAwareAction(InsightBundle.message("action.Insight.PickContext.text")) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT

                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabledAndVisible = tree.selectedEntries().isNotEmpty()
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        val entries = tree.selectedEntries()
                        if (tree.selectionCount > 1 || entries.size > 1) {
                            showSelectionContext(entries)
                            return
                        }
                        val path = entries.singleOrNull() ?: return
                        val file = tree.selectedFile()
                        val folderFiles =
                            if (file ==
                                null
                            ) {
                                snapshot?.files.orEmpty().filter { it.path.startsWith("$path/") }
                            } else {
                                emptyList()
                            }
                        if (file == null && folderFiles.isEmpty()) return
                        val data = ContextData()
                        val reviewed = review.state.snapshot.byPath
                        val current =
                            (if (file != null) listOf(file) else folderFiles).all { reviewed[it.path]?.fingerprint == it.fingerprint }
                        if (current) {
                            data.put(ContextKeys.REVIEW_DESTINATIONS, review.reviewDestinations())
                            data.put(ContextKeys.SUMMARY_GENERATION, review.contextSummaryActions)
                            data.put(ContextKeys.OPEN_ON_CODE_WALL) { context ->
                                if (file == null) {
                                    review.openCodeWall(folderFiles, context.label)
                                } else if (!review.openCodeWallFile(context.path ?: file.path)) {
                                    report(notLoaded(file.path))
                                }
                            }
                        }
                        prepareContextPicker(project, tree, tree.selectionAnchor()) {
                            if (file != null) {
                                capturedSourcePick(project, ContextOrigin.OTHER, file.path, file.absolutePath, file.text, null, data)
                            } else {
                                ContextPick(ContextOrigin.OTHER, listOf(directoryScope(path, folderFiles)), data)
                            }
                        }
                    }
                },
                host.toChatAction(
                    "Focus the review's chat on the selection, with its summaries and source in context",
                    enabled = { !loading.isReading },
                    entries = tree::selectedEntries,
                ) { report(notLoaded("The selection")) },
                object : DumbAwareAction(
                    InsightBundle.message("action.inline.open.file.view"),
                    InsightBundle.message("action.inline.open.file.view.description"),
                    AllIcons.Actions.Preview,
                ) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT

                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabledAndVisible = canViewSelectedFile()
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        viewSelectedFile()
                    }
                },
                object : DumbAwareAction(
                    InsightBundle.message("action.inline.exclude.scope"),
                    InsightBundle.message("action.inline.exclude.scope.description"),
                    AllIcons.Actions.Cancel,
                ) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT

                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabled =
                            !loading.isReading &&
                            excludeSelectionPatterns().isNotEmpty()
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        exclude(excludeSelectionPatterns())
                    }
                },
                object : DumbAwareAction() {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT

                    override fun update(e: AnActionEvent) {
                        val type = tree.selectedFileType()
                        e.presentation.isVisible = type != null
                        e.presentation.isEnabled = type != null && !loading.isReading
                        if (type != null) {
                            e.presentation.text =
                                InsightBundle.message(
                                    "action.inline.exclude.file.type",
                                    type.second,
                                    type.first.ifEmpty { InsightBundle.message("action.inline.exclude.file.type.project") },
                                )
                        }
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        val (folder, extension) = tree.selectedFileType() ?: return
                        exclude(listOf(CodeExclusions.ofType(folder, extension)))
                    }
                },
            ),
            "Insight.CodeReviewFiles",
        )
        project.messageBus.connect(this).apply {
            // Edits are picked up when saved: the file changes on disk under the scope.
            subscribe(
                VirtualFileManager.VFS_CHANGES,
                object : BulkFileListener {
                    override fun after(events: List<VFileEvent>) {
                        loading.affectedBy(events).forEach(::scheduleRefresh)
                    }
                },
            )
        }
        skippedFiles.show(emptyList())
        // Loading runs in the background; summaries start only on request.
        try {
            setScope(readSynchronously { codeScope(project, "") })
        } catch (e: IllegalArgumentException) {
            LOG.debug("Invalid code review scope", e)
            status.text = "Choose a folder or an entry file to review: ${e.message}"
        }
    }

    /** Set while the Start page lists the scope of its own inputs. */
    private var previewing = false

    /** The whole project, or a part of it. */
    private inner class CodeStartSources : ReviewStartSources {
        private val project = ReviewStartSource("code-project", "Whole project", "All the source files of the project")
        private val folder = ReviewStartSource("code-folder", "Folder or file", "A folder, or an entry file with its dependencies")
        override val options = listOf(project, folder)
        override val applied get() = if (scopeControls.current?.isWholeProject == false) folder else project
        override val shown get() = applied
        override val fields get() = scopeControls

        override fun select(source: ReviewStartSource) {
            scopeControls.wholeProject = source === project
        }

        /** A preview is only a listing; while the review reads its own files, one would stop that. */
        override fun preview(): String? =
            withDraft { draft ->
                when {
                    draft == scope -> null
                    loading.loadingFull() -> "The files show here once the current review has read its own. You can also start right away."
                    else -> {
                        previewing = true
                        try {
                            loading.preview(draft)
                        } finally {
                            previewing = false
                        }
                        null
                    }
                }
            }

        /** Only lists the scope; starting the review reads its files when they are needed. */
        override fun apply(): String? =
            withDraft { draft ->
                if (draft != scope) setScope(draft)
                null
            }

        private fun withDraft(use: (CodeScope) -> String?): String? {
            val draft =
                try {
                    scopeControls.draft()
                } catch (e: IllegalArgumentException) {
                    LOG.debug("Invalid code review scope", e)
                    return e.message ?: "Choose a project folder or file."
                }
            return use(draft)
        }

        override fun refresh() = refreshScope()

        override fun remember() {
            val path = scope?.takeUnless { it.isWholeProject || it.filePaths != null }?.path ?: return
            PropertiesComponent.getInstance(this@CodeReviewPanel.project).setValue(PreferenceKeys.START_CODE_PATH, path)
        }
    }

    /** Reads the files of the current scope again. */
    private fun refreshScope() {
        scope?.let { setScope(it, load = true) }
    }

    /**
     * Sets the folder or entry file [file] with the current exclusions; an invalid one is reported in the status line and
     * returns false. With [load] false, only lists the paths in scope without reading file contents.
     */
    fun setScope(
        file: VirtualFile,
        load: Boolean = false,
    ): Boolean {
        try {
            setScope(readSynchronously { codeScope(project, file) }.copy(excludes = scope?.excludes.orEmpty()), load = load)
            return true
        } catch (e: IllegalArgumentException) {
            LOG.debug("Invalid code review scope", e)
            status.text = e.message ?: "Choose a project folder."
            status.toolTipText = status.text
            return false
        }
    }

    /** Applies [scope]; see [CodeScopeLoading.setScope]. */
    fun setScope(
        scope: CodeScope,
        load: Boolean = false,
    ) = loading.setScope(scope, load)

    /** Starts [pipelines] on the current scope; see [CodeScopeLoading.startReview]. */
    internal fun startReview(pipelines: Set<ReviewPipeline>) = loading.startReview(pipelines)

    private fun scheduleRefresh(watch: CodeScopeWatch) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater { scheduleRefresh(watch) }
            return
        }
        loading.scheduleRefresh(watch)
    }

    private inner class StartPageDisplay : CodeScopeDisplay {
        override fun showScope(scope: CodeScope) {
            scopeControls.show(scope)
            // A scope chosen elsewhere, such as a folder of the tree, is picked in the list too.
            if (!previewing) ReviewLauncher.getInstance(project).followSource(start.sources)
        }

        override fun showStatus(
            text: String,
            toolTip: String?,
        ) {
            status.text = text
            if (toolTip != null) status.toolTipText = toolTip
        }

        override fun showLoading(loading: Boolean) {
            showFileLoading(loading)
            // A preview may have waited for the review to read its files.
            if (!loading) ReviewLauncher.getInstance(project).inputsChanged()
        }

        override fun showListing(
            listed: CodeScopeListing,
            files: DefaultMutableTreeNode,
        ) {
            tree.show(files)
            skippedFiles.show(emptyList())
            showStatus(codeListingStatusText(listed), listed.scope, listed.ignoredCount)
        }

        override fun showLoaded(
            loaded: CodeSnapshot,
            files: DefaultMutableTreeNode,
            removedNotes: Int,
        ) {
            tree.show(files)
            skippedFiles.show(loaded.skipped)
            val notes = if (removedNotes > 0) " · $removedNotes outdated notes removed" else ""
            showStatus(codeStatusText(loaded) + notes, loaded.scope, loaded.ignoredCount)
        }

        /** Shows [text] about the files of [scope], with its path and what was left out in the tooltip. */
        private fun showStatus(
            text: String,
            scope: CodeScope,
            ignoredCount: Int,
        ) = showStatus(
            text,
            "${scope.absolutePath}\n$text" +
                (if (ignoredCount > 0) "\n$ignoredCount ignored files and folders were not read." else "") +
                if (scope.excludes.isNotEmpty()) "\nExcluded: ${CodeExclusions.format(scope.excludes)}" else "",
        )

        override fun updateControls() = this@CodeReviewPanel.updateControls()
    }

    private fun report(message: String) {
        status.text = message
        status.toolTipText = message
    }

    private fun showFileLoading(loading: Boolean) {
        tree.showReviewFileLoading(loading, InsightBundle.message("review.files.empty.scope"), ::refreshScope)
    }

    private fun updateControls() {
        viewFile.isEnabled = canViewSelectedFile()
        useAsScope.isEnabled = canUseSelectedFolderAsScope()
    }

    /** File view shows one loaded file: a single file is selected and the review is not reloading. */
    private fun canViewSelectedFile(): Boolean =
        loading.isScopeLoaded &&
            !loading.isReading &&
            tree.selectionCount == 1 &&
            tree.selectedFile() != null

    private fun canUseSelectedFolderAsScope(): Boolean =
        (snapshot != null || listing != null) &&
            !loading.isReading &&
            tree.selectionCount == 1 &&
            tree.selectedFolder() != null

    internal fun setScopePath(path: String): Boolean {
        try {
            val next = readSynchronously { codeScope(project, path) }.copy(excludes = scope?.excludes.orEmpty())
            setScope(next)
            return true
        } catch (e: IllegalArgumentException) {
            LOG.debug("Invalid code review scope", e)
            report(e.message ?: "Choose a project folder.")
            return false
        }
    }

    private fun useSelectedFolderAsScope() {
        tree.selectedFolder()?.takeIf { canUseSelectedFolderAsScope() }?.let { setScopePath(it.path) }
    }

    /** Opens the selected file in the review's File view; a file that is not loaded yet is reported. */
    private fun viewSelectedFile() {
        val file = tree.selectedFile()?.takeIf { canViewSelectedFile() } ?: return
        if (!review.openFileView(file.path)) report(notLoaded(file.path))
    }

    fun openOnCodeWall(file: VirtualFile) {
        if (setScope(file, load = true)) {
            loading.openWallAfterLoad(file)
            review.openCanvas(true)
        }
    }

    fun openCanvas(focus: Boolean = false) {
        host.openCanvas(focus)
    }

    /**
     * Opens the hub, with the review's views; without a review yet, the listed scope loads when a view needs its files. A review
     * stays on its scope while the Start page previews another.
     */
    fun openReview(focus: Boolean = false) {
        if (snapshot == null && review.sourceLoader == null) loading.deferLoad()
        host.openDefault(focus)
    }

    /** Appends [markdown] to the review's chat input, shows the chat, and focuses the input. */
    fun askInChat(markdown: String) = host.askInChat(markdown)

    /** Opens the review's summaries in the Tree view on [file]; a file outside the review is reported. */
    fun showInSummaryTree(file: VirtualFile) {
        if (!review.showInSummaryTree(file.path)) report(notLoaded(file.name))
    }

    /**
     * The review for a summary of [snapshot]'s scope folder, file or project root: the current one when it holds the same
     * files below that node, else the review moved to [snapshot].
     */
    internal fun summaryReview(snapshot: CodeSnapshot): CodeReviewWorkspace? {
        if (disposed) return null
        val target = snapshot.scope.path
        val kind =
            when {
                snapshot.scope.entry -> SummaryKind.FILE
                target.isEmpty() -> SummaryKind.ROOT
                else -> SummaryKind.DIRECTORY
            }
        val state = review.state
        val covers =
            !state.refreshing &&
                state.summaries.tree.scopeNode(target, kind) != null &&
                state.snapshot.files.filter { file ->
                    if (snapshot.scope.entry) file.path == target else target.isEmpty() || file.path.startsWith("$target/")
                } == snapshot.files
        return if (covers) review else scopedReview(snapshot)
    }

    /** The review moved to [snapshot], read for a view picked outside the panel, unless it already reviews those files. */
    internal fun scopedReview(snapshot: CodeSnapshot): CodeReviewWorkspace? {
        if (disposed) return null
        loading.adopt(snapshot)
        return review
    }

    /** The review's summary of a file, when its reviewed text matches [sourceText] (any text when null). */
    internal fun findFileSummary(
        path: String,
        absolutePath: String?,
        sourceText: String?,
    ): String? {
        val state = review.state
        if (disposed || state.refreshing) return null
        val match =
            state.snapshot.files.firstOrNull { file ->
                if (absolutePath != null) file.absolutePath == absolutePath else file.path == path
            } ?: return null
        if (sourceText != null && StringUtil.convertLineSeparators(match.text) != StringUtil.convertLineSeparators(sourceText)) return null
        return state.summaries.textFor(match.path, SummaryKind.FILE)?.takeIf { it.isNotBlank() }
    }

    /** The review's summary of a folder of its scope; the scope folder itself falls back to the root summary. */
    internal fun findDirectorySummary(
        path: String,
        absolutePath: String?,
    ): String? {
        val state = review.state
        val scope = state.snapshot.scope
        if (disposed || state.refreshing || scope.entry) return null
        val rootAbs = scope.absolutePath.trimEnd('/')
        val dirAbs = absolutePath?.trimEnd('/')
        val relPath = reviewFolderPath(scope, path, dirAbs) ?: return null
        val summaries = state.summaries
        val summary =
            summaries.textFor(relPath, SummaryKind.DIRECTORY)
                ?: if (dirAbs == rootAbs) summaries.textFor("", SummaryKind.ROOT) else null
        return summary?.takeIf { it.isNotBlank() }
    }

    /** Opens Context for several selected files and folders as one multi-file scope, folders expanded to the snapshot's files. */
    private fun showSelectionContext(entries: List<String>) {
        val files = sourcesOfEntries(snapshot?.files.orEmpty(), entries)
        if (files.isEmpty()) return
        val data = ContextData()
        putReviewSources(data, files)
        val reviewed = review.state.snapshot.byPath
        if (files.all { reviewed[it.path]?.fingerprint == it.fingerprint }) {
            data.put(ContextKeys.REVIEW_DESTINATIONS, review.reviewDestinations())
            data.put(ContextKeys.SUMMARY_GENERATION, review.contextSummaryActions)
            data.put(ContextKeys.OPEN_ON_CODE_WALL) { context -> review.openCodeWall(files, context.label) }
        }
        prepareContextPicker(project, tree, tree.selectionAnchor()) {
            ContextPick(ContextOrigin.OTHER, listOf(selectedSourcesScope(files, entries.size)), data)
        }
    }

    /** Every loaded file beneath the selected nodes, skipping folders that have no loaded files. */
    internal fun selectedPaths(): List<String> = tree.selectedLoadedPaths()

    /** Patterns for exactly the selected files and folders; an entry file is never excluded from its own scope. */
    internal fun excludeSelectionPatterns(): List<String> = exclusionPatterns(tree.selectedUserObjects(), scope)

    /** Applies the current scope with [patterns] added to its exclusions. */
    internal fun exclude(patterns: List<String>) {
        val scope = scope ?: return
        val excludes = (scope.excludes + patterns).distinct()
        if (excludes == scope.excludes) return
        // A loaded review reloads without the excluded files; an unloaded scope stays a listing.
        setScope(scope.copy(excludes = excludes), load = loading.isScopeLoaded)
    }

    /** The project-relative paths of the files listed in the tree (loaded or listed). */
    internal fun listedFiles(): List<String> = tree.listedPaths()

    private fun openFile(
        path: String,
        line: Int?,
        source: CodeSnapshot? = snapshot,
    ) {
        val known = source?.byPath?.get(path)
        val file = findSourceFile(project, path, known?.absolutePath) ?: return
        val descriptor = if (line != null && line > 0) OpenFileDescriptor(project, file, line - 1, 0) else OpenFileDescriptor(project, file)
        descriptor.navigate(true)
    }

    override fun dispose() {
        disposed = true
        loading.dispose()
        coroutines.cancel()
    }
}

/** The code review as [CodeScopeLoading] moves it from one loaded scope to the next. */
private class WorkspaceScopeReview(
    private val review: CodeReviewWorkspace,
) : CodeScopeReview {
    override val refreshing: Boolean get() = review.state.refreshing

    override var sourceLoader by review::sourceLoader

    override fun shows(loaded: CodeSnapshot): Boolean {
        val current = review.state.snapshot
        return !refreshing &&
            current.scope.sameFiles(loaded.scope) &&
            current.files == loaded.files &&
            current.skipped == loaded.skipped
    }

    override fun invalidate(stop: Boolean) = review.invalidate(stop)

    override fun update(loaded: CodeSnapshot): Int = review.update(loaded)

    override suspend fun preload(loaded: CodeSnapshot) = review.state.preloadCache(loaded.reviewCacheContext)

    override fun initialize(
        loaded: CodeSnapshot,
        apply: () -> Unit,
    ) = review.initializeSnapshot(loaded.reviewCacheContext, apply)

    override fun schedule(pipelines: Set<ReviewPipeline>) = review.schedule(pipelines)

    override fun dropScheduledPipelines() = review.dropScheduledPipelines()

    override fun openViewAfterLoad() = review.openViewAfterLoad()

    override fun dropViewAfterLoad() = review.dropViewAfterLoad()

    override fun openWall(
        loaded: CodeSnapshot,
        target: VirtualFile,
    ) {
        val files =
            loaded.files.filter {
                it.absolutePath == target.path ||
                    (target.isDirectory && it.absolutePath.startsWith(target.path.trimEnd('/') + "/"))
            }
        review.openCodeWall(files, target.name)
    }

    override fun sourceLoadChanged() = review.sourceLoadChanged()
}

/** Files left out of the review. */
internal fun skippedCount(snapshot: CodeSnapshot?): Int = snapshot?.skipped?.size ?: 0

/** "N files in scope", and how many are excluded. */
internal fun codeListingStatusText(listing: CodeScopeListing): String {
    fun count(value: Number) = String.format(Locale.US, "%,d", value)
    val files = listing.paths.size
    var text = "${count(files)} ${if (files == 1) "file" else "files"} in scope"
    if (listing.scope.excludes.isNotEmpty()) text += " · ${count(listing.excludedCount)} excluded"
    return text
}

/** "N files · M skipped · K large files split into P parts", and how many are excluded. */
internal fun codeStatusText(snapshot: CodeSnapshot): String {
    fun count(value: Number) = String.format(Locale.US, "%,d", value)
    val files = snapshot.files.size
    var text = "${count(files)} ${if (files == 1) "file" else "files"} · ${count(skippedCount(snapshot))} skipped"
    if (snapshot.chunkedFiles >
        0
    ) {
        text += " · ${count(snapshot.chunkedFiles)} large ${if (snapshot.chunkedFiles == 1) "file" else "files"} " +
            "split into ${count(snapshot.partCount)} parts"
    }
    if (snapshot.scope.excludes.isNotEmpty()) text += " · ${count(snapshot.excludedCount)} excluded"
    return text
}

/** Why [what] cannot be shown: the review has not loaded it yet, or it is outside the scope. */
internal fun notLoaded(what: String): String =
    "$what is not among the review's loaded files. Check the scope, or retry after loading completes."

/**
 * The review path of the folder at [absolutePath], or of [path] when that is null; null when the folder is outside [scope]
 * or is the unnamed [path].
 */
internal fun reviewFolderPath(
    scope: CodeScope,
    path: String,
    absolutePath: String?,
): String? {
    val rootAbs = scope.absolutePath.trimEnd('/')
    val dirAbs = absolutePath?.trimEnd('/')
    return when {
        dirAbs == null -> path.takeIf { it.isNotEmpty() }
        dirAbs == rootAbs -> scope.path
        dirAbs.startsWith("$rootAbs/") -> listOf(scope.path, dirAbs.removePrefix("$rootAbs/")).filter { it.isNotEmpty() }.joinToString("/")
        else -> null
    }
}

/** [path]'s folder and file extension; null for a name without one, including a dot file such as `.gitignore`. */
internal fun folderAndExtension(path: String): Pair<String, String>? {
    val name = path.substringAfterLast('/')
    val extension = name.substringAfterLast('.', "").takeIf { it.isNotEmpty() && name.indexOf('.') > 0 } ?: return null
    return path.substringBeforeLast('/', "") to extension
}
