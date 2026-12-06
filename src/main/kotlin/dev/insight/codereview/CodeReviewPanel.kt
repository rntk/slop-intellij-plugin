package dev.insight.codereview

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.FileTypeManager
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
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.ListSpeedSearch
import com.intellij.ui.PopupHandler
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.agent.ProjectDataPaths
import dev.insight.agent.findSourceFile
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.capturedSourcePick
import dev.insight.context.directoryScope
import dev.insight.context.prepareContextPicker
import dev.insight.core.describeFailure
import dev.insight.core.readSynchronously
import dev.insight.core.runCatchingReported
import dev.insight.core.withPhaseProgress
import dev.insight.llm.CompletionFn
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.util.Locale
import javax.swing.Box
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

private val LOG = logger<CodeReviewPanel>()

internal const val CODE_REVIEW_TOOL_WINDOW = "Code Review"

class CodeReviewToolWindowFactory :
    ToolWindowFactory,
    DumbAware {
    override fun createToolWindowContent(
        project: Project,
        toolWindow: ToolWindow,
    ) {
        val panel = CodeReviewPanel(project)
        toolWindow.contentManager.addContent(
            ContentFactory.getInstance().createContent(panel, "", false).apply {
                setDisposer(panel)
            },
        )
    }
}

/**
 * Passes the Code Review panel to [action], creating it without showing the tool window: the review opens in the editor area,
 * and the side panel shows only once a chat is opened. Should the window have no panel yet, it is activated, which opens the hub.
 */
private fun withCodeReviewPanel(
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
        withCodeReviewPanel(project) { if (it.setScope(target)) it.openReview(true) }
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

/** Shows [file] in the current Code Review tab's summaries, in the Tree view; shared by the action and the context picker. */
internal fun showInSummaryTree(
    project: Project,
    file: VirtualFile,
) {
    withCodeReviewPanel(project) { it.showInSummaryTree(file) }
}

/** Opens a review for the captured source without updating the Start page's source. */
internal suspend fun codeSummaryReview(
    project: Project,
    snapshot: CodeSnapshot,
): CodeReviewTab? =
    ToolWindowManager
        .getInstance(project)
        .getToolWindow(CODE_REVIEW_TOOL_WINDOW)
        ?.contentManager
        ?.contents
        ?.firstNotNullOfOrNull { (it.component as? CodeReviewPanel)?.summaryReview(snapshot) }
        ?.also { it.awaitInitialSnapshot() }

/** Existing file summary in an open Code Review tab, without creating the tool window if closed. */
internal fun findCodeFileSummary(
    project: Project,
    path: String,
    absolutePath: String?,
    sourceText: String?,
): String? =
    ToolWindowManager
        .getInstance(project)
        .getToolWindow(CODE_REVIEW_TOOL_WINDOW)
        ?.contentManagerIfCreated
        ?.contents
        ?.firstNotNullOfOrNull { (it.component as? CodeReviewPanel)?.findFileSummary(path, absolutePath, sourceText) }

/** Existing directory summary in an open Code Review tab, without creating the tool window if closed. */
internal fun findCodeDirectorySummary(
    project: Project,
    path: String,
    absolutePath: String?,
): String? =
    ToolWindowManager
        .getInstance(project)
        .getToolWindow(CODE_REVIEW_TOOL_WINDOW)
        ?.contentManagerIfCreated
        ?.contents
        ?.firstNotNullOfOrNull { (it.component as? CodeReviewPanel)?.findDirectorySummary(path, absolutePath) }

/** A folder of the file tree: [path] is project-relative. */
private data class FolderEntry(
    val name: String,
    val path: String,
) {
    override fun toString() = name
}

/**
 * The Code Review control panel: the scope folder, its files and skipped files, and review tabs, each with a chat and a
 * canvas. Files are reloaded 1.5 s after a file under the scope changes on disk (saved edits included); unchanged files are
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
    private var pendingWall: VirtualFile? = null
    private var disposed = false
    private var refreshJob: Job? = null

    /** The applied folder; null until one is valid. */
    internal var scope: CodeScope? = null
        private set

    /** The files of [scope]; null until the first load. */
    internal var snapshot: CodeSnapshot? = null
        private set

    /** The absolute path of the scope folder or entry file, read by the file listener on any thread. */
    @Volatile private var scopeRoot: String? = null

    /** For an entry file, the absolute paths of the files in its snapshot; null for a folder. */
    @Volatile private var watchedFiles: Set<String>? = null
    private val tree = Tree(DefaultMutableTreeNode("Files"))
    private val skippedModel = DefaultListModel<String>()
    private val skippedList = JBList(skippedModel).apply { emptyText.text = "No skipped files" }
    private val skippedScroll =
        JBScrollPane(skippedList).apply {
            preferredSize = JBUI.size(200, 120)
            isVisible = false
        }
    private val skippedToggle =
        JButton().apply {
            isBorderPainted = false
            isContentAreaFilled = false
            horizontalAlignment = SwingConstants.LEFT
            toolTipText = "Files left out of the review, with the reason"
            addActionListener {
                skippedScroll.isVisible = !skippedScroll.isVisible
                updateSkippedToggle()
                revalidate()
            }
        }
    private val skippedBlock =
        JPanel(BorderLayout()).apply {
            add(skippedToggle, BorderLayout.NORTH)
            add(skippedScroll, BorderLayout.CENTER)
            isVisible = false
        }
    internal val status = JLabel("Choose a folder or an entry file to review")
    private val scopeControls =
        CodeScopeControls(project, onError = { message ->
            status.text = message
            status.toolTipText = message
        }) { scope ->
            setScope(scope)
        }
    private val newSelectedTab =
        JButton("New tab from selection").apply {
            toolTipText = "Start a fresh chat and canvas scoped to the selected files or folders"
            addActionListener { selectedEntries().toSet().takeIf { it.isNotEmpty() }?.let { tabs.add(it) } }
        }
    private val viewFile =
        JButton("View").apply {
            toolTipText = "Open the selected file in File view, with neighboring topics and summaries on hover"
            addActionListener { viewSelectedFile() }
        }

    /** The files in scope and the skipped files, above the status line and the selection's actions, below the scope on the Start page. */
    private val filesPanel =
        JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            minimumSize = JBUI.size(280, 120)
            add(JBScrollPane(tree), BorderLayout.CENTER)
            add(
                JPanel(BorderLayout(0, JBUI.scale(8))).apply {
                    add(skippedBlock, BorderLayout.CENTER)
                    add(
                        JPanel(BorderLayout(JBUI.scale(12), 0)).apply {
                            add(status, BorderLayout.CENTER)
                            add(
                                JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
                                    add(newSelectedTab)
                                    add(Box.createHorizontalStrut(JBUI.scale(8)))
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

    /**
     * The hub in the editor area, with the review tabs and the tiles of their views; the tool window's stripe button opens it.
     */
    internal val hub = ReviewHubScreen(project, ReviewVocabulary.CODE) { tabs.add() }

    /** The Start page in the editor area, where the scope is chosen and its files browsed; each tab's Scope tile opens it. */
    internal val start: ReviewStartScreen =
        ReviewStartScreen(
            project,
            ReviewVocabulary.CODE,
            ReviewStartText(
                heading = "Choose the code to review",
                hint = "Pick a scope, check its files, then start the review: summaries, topics, the Code wall and words.",
                source = "Scope",
                sourceHint =
                    "A project folder, or an entry file with the project files it depends on. Leave the folder empty for the " +
                        "project root; Load reads the files below.",
                files = "Files in scope",
                filesHint = "Double-click a file to open it; files left out of the review are listed below the tree.",
            ),
            scopeControls,
            filesPanel,
            ReviewPipeline.code,
        ) { pipelines ->
            tabs.selectedLive?.schedule(pipelines)
        }
    private val refreshTimer = Timer(REFRESH_DELAY_MS) { refresh(stopTabs = false) }.apply { isRepeats = false }

    /** The tool window's content: the selected review tab's chat. */
    private val pages = ReviewSidePages()
    private val tabs: ReviewTabsController<CodeReviewTab> =
        ReviewTabsController(
            project,
            this,
            CODE_REVIEW_TOOL_WINDOW,
            "Whole scope",
            "Insight.CodeReviewTabs",
            pages,
            startupReady,
            ::selectedPaths,
            hub = hub,
            start = start,
            create = { paths, focus, toChat ->
                CodeReviewTab(
                    project,
                    paths,
                    ::selectedPaths,
                    ::openFile,
                    complete = complete,
                    focus = focus,
                    toChat = toChat,
                    cache = reviewCache,
                )
            },
        ) { tab ->
            val initial = snapshot
            if (initial == null) {
                tab.invalidate(stop = false)
            } else {
                tab.initializeSnapshot(initial.reviewCacheContext) {
                    tab.update(initial)
                    if (refreshJob?.isActive == true) tab.invalidate(stop = false)
                }
            }
        }

    init {
        add(pages, BorderLayout.CENTER)
        Disposer.register(this, hub)
        Disposer.register(this, start)
        tabs.add()
        tree.isRootVisible = false
        tree.showsRootHandles = true
        showFileLoading(false)
        TreeSpeedSearch.installOn(tree, true) { path ->
            when (val entry = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
                is CodeFile -> entry.path
                is FolderEntry -> entry.path
                else -> entry?.toString().orEmpty()
            }
        }
        ListSpeedSearch.installOn(skippedList)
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
                    toolTipText = null
                    when (val entry = (value as? DefaultMutableTreeNode)?.userObject) {
                        is CodeFile -> {
                            val name = entry.path.substringAfterLast('/')
                            append("$name  [${entry.facts.joinToString(" · ")}]")
                            icon = FileTypeManager.getInstance().getFileTypeByFileName(name).icon ?: AllIcons.FileTypes.Any_type
                            toolTipText = entry.path
                        }
                        is FolderEntry -> {
                            append(entry.name)
                            icon = AllIcons.Nodes.Folder
                            toolTipText = entry.path
                        }
                        else -> append(value?.toString().orEmpty())
                    }
                }
            }
        tree.addTreeSelectionListener {
            tabs.selected?.highlight(selectedPaths().toSet())
            updateControls()
        }
        tree.openFilesOnActivate("openFile") {
            selectedFile()?.let {
                openFile(it.path, null)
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
                        val folderFiles =
                            if (file ==
                                null
                            ) {
                                snapshot?.files.orEmpty().filter { it.path.startsWith("$path/") }
                            } else {
                                emptyList()
                            }
                        val data = ContextData()

                        fun includesSelection(tab: CodeReviewTab) =
                            if (file !=
                                null
                            ) {
                                tab.state.snapshot.byPath[path]
                                    ?.fingerprint == file.fingerprint
                            } else {
                                folderFiles.all {
                                    tab.state.snapshot.byPath[it.path]
                                        ?.fingerprint == it.fingerprint
                                }
                            }
                        val tab = tabs.selected?.takeIf(::includesSelection) ?: tabs.all.firstOrNull(::includesSelection)
                        if (tab != null) {
                            data.put(ContextKeys.REVIEW_DESTINATIONS, tab.reviewDestinations())
                            data.put(ContextKeys.SUMMARY_GENERATION, tab.contextSummaryActions)
                            if (file != null) {
                                data.put(ContextKeys.OPEN_ON_CODE_WALL) { context ->
                                    if (!tab.openCodeWallFile(context.path ?: file.path)) {
                                        status.text =
                                            if (tab.state.refreshing) {
                                                "The code is refreshing. Retry after refresh completes."
                                            } else {
                                                "${file.path} is not in this tab's scope. Choose the Whole scope tab or a tab that includes it."
                                            }
                                        status.toolTipText = status.text
                                    }
                                }
                            }
                        }
                        if (file == null && folderFiles.isEmpty()) return
                        if (file == null &&
                            tab != null
                        ) {
                            data.put(ContextKeys.OPEN_ON_CODE_WALL) { context -> tab.openCodeWall(folderFiles, context.label) }
                        }
                        prepareContextPicker(project, tree, RelativePoint.getCenterOf(tree)) {
                            if (file !=
                                null
                            ) {
                                capturedSourcePick(project, ContextOrigin.OTHER, file.path, file.absolutePath, file.text, null, data)
                            } else {
                                ContextPick(ContextOrigin.OTHER, listOf(directoryScope(path, folderFiles)), data)
                            }
                        }
                    }
                },
                tabs.toChatAction(
                    "Chat about the selection in a new tab, with its summaries and source in context",
                    enabled = { refreshJob?.isActive != true },
                    entries = ::selectedEntries,
                ) {
                    status.text = "The selection is not in this tab's scope. Choose the Whole scope tab or a tab that includes it."
                    status.toolTipText = status.text
                },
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
                            refreshJob?.isActive != true &&
                            excludeSelectionPatterns().isNotEmpty()
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        exclude(excludeSelectionPatterns())
                    }
                },
                object : DumbAwareAction() {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT

                    override fun update(e: AnActionEvent) {
                        val type = selectedFileType()
                        e.presentation.isVisible = type != null
                        e.presentation.isEnabled = type != null && refreshJob?.isActive != true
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
                        val (folder, extension) = selectedFileType() ?: return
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
                        val root = scopeRoot ?: return
                        if (events.any { affects(root, it) }) scheduleRefresh()
                    }
                },
            )
        }
        updateSkipped(null)
        // Loading is bounded by the scope limits and runs in the background; summaries start only on request.
        try {
            setScope(readSynchronously { codeScope(project, "") })
        } catch (e: IllegalArgumentException) {
            LOG.debug("Invalid code review scope", e)
            status.text = "Choose a folder or an entry file to review: ${e.message}"
        }
    }

    /**
     * Reviews the folder or entry file [file] with the current exclusions; an invalid one is reported in the status line and
     * returns false.
     */
    fun setScope(file: VirtualFile): Boolean {
        try {
            setScope(readSynchronously { codeScope(project, file) }.copy(excludes = scope?.excludes.orEmpty()))
            return true
        } catch (e: IllegalArgumentException) {
            LOG.debug("Invalid code review scope", e)
            status.text = e.message ?: "Choose a project folder."
            status.toolTipText = status.text
            return false
        }
    }

    /** Applies [scope] and loads it; applying the current scope again reloads it. Running reviews stop. */
    fun setScope(scope: CodeScope) {
        if (disposed) return
        pendingWall = null
        this.scope = scope
        scopeRoot = scope.absolutePath.trimEnd('/')
        watchedFiles = if (scope.entry) setOf(scope.absolutePath) else null
        scopeControls.show(scope)
        refresh(stopTabs = true)
    }

    private fun affects(
        root: String,
        event: VFileEvent,
    ): Boolean {
        val path = event.path
        if (ProjectDataPaths.isInternal(path)) return false
        watchedFiles?.let { watched -> return affectsDependencies(watched, event) }
        if (path != root && !path.startsWith("$root/")) return false
        if ("/.idea/" in "${path.removePrefix(root)}/") return false
        scope?.let { scope ->
            // Changes in excluded files and folders need no reload.
            val relative = listOf(scope.path, path.removePrefix(root).trim('/')).filter { it.isNotEmpty() }.joinToString("/")
            if (path != root && scope.exclusions.excludes(relative, from = scope.path)) return false
        }
        val file = event.file ?: return true
        if (!file.isValid) return true
        // Excluded folders (build output) are not content; their changes need no reload.
        return ProjectFileIndex.getInstance(project).isInContent(file)
    }

    /**
     * An entry file's dependencies change when one of its files changes, or when a project file appears, which may resolve
     * a reference that resolved to nothing before.
     */
    private fun affectsDependencies(
        watched: Set<String>,
        event: VFileEvent,
    ): Boolean {
        if (ProjectDataPaths.isInternal(event.path)) return false
        if (event.path in watched) return true
        if (event !is VFileCreateEvent && event !is VFileMoveEvent && event !is VFileCopyEvent) return false
        if ("/.idea/" in event.path) return false
        val file = event.file ?: return true
        return file.isValid && ProjectFileIndex.getInstance(project).isInContent(file)
    }

    private fun scheduleRefresh() {
        if (SwingUtilities.isEventDispatchThread()) {
            if (!disposed) refreshTimer.restart()
        } else {
            SwingUtilities.invokeLater { if (!disposed) refreshTimer.restart() }
        }
    }

    /**
     * Loads the scope in the background, reusing unchanged files of the current snapshot. [stopTabs] stops the tabs' replies
     * and runs (a new scope or an explicit refresh); a reload after edits leaves runs going, and their tabs apply it afterwards.
     */
    private fun refresh(stopTabs: Boolean) {
        if (disposed) return
        refreshTimer.stop()
        val scope = scope ?: return
        refreshJob?.cancel()
        if (stopTabs) tabs.live.forEach { it.invalidate(stop = true) }
        status.text = "Loading ${scope.displayName}…"
        status.toolTipText = scope.absolutePath
        val previous = snapshot
        showFileLoading(true)
        refreshJob =
            coroutines.launch(start = CoroutineStart.LAZY) {
                try {
                    runCatchingReported(LOG, "Could not load ${scope.displayName}") {
                        val loaded =
                            withBackgroundProgress(project, "Loading code review: ${scope.displayName}") {
                                withPhaseProgress("Loading code review…", "files") { onProgress ->
                                    CodeReviewLoader(project).load(scope, previous, progress = onProgress)
                                }
                            }
                        tabs.preloadLiveCache(loaded.reviewCacheContext)
                        snapshot = loaded
                        if (loaded.scope.entry) watchedFiles = loaded.files.mapTo(hashSetOf(loaded.scope.absolutePath)) { it.absolutePath }
                        val removed = tabs.live.sumOf { it.update(loaded) }
                        pendingWall?.let { target ->
                            pendingWall = null
                            val files =
                                loaded.files.filter {
                                    it.absolutePath == target.path ||
                                        (target.isDirectory && it.absolutePath.startsWith(target.path.trimEnd('/') + "/"))
                                }
                            tabs.selectedLive?.openCodeWall(files, target.name)
                        }
                        renderFiles(loaded)
                        updateSkipped(loaded)
                        status.text = codeStatusText(loaded) + if (removed > 0) " · $removed outdated notes removed" else ""
                        status.toolTipText = "${loaded.scope.absolutePath}\n${status.text}" +
                            (if (loaded.ignoredCount > 0) "\n${loaded.ignoredCount} ignored files and folders were not read." else "") +
                            if (loaded.scope.excludes.isNotEmpty()) "\nExcluded: ${CodeExclusions.format(loaded.scope.excludes)}" else ""
                    }.onFailure {
                        status.text = "Could not load ${scope.displayName}: ${describeFailure(it)}"
                        status.toolTipText = status.text
                    }
                } catch (e: CancellationException) {
                    coroutineContext.ensureActive()
                    status.text = "Loading ${scope.displayName} cancelled. Click Load to retry."
                    throw e
                } finally {
                    if (refreshJob === coroutineContext[Job]) {
                        refreshJob = null
                        showFileLoading(false)
                        updateControls()
                    }
                }
            }
        refreshJob?.start()
        updateControls()
    }

    private fun showFileLoading(loading: Boolean) {
        tree.showReviewFileLoading(loading, InsightBundle.message("review.files.empty.scope"), scopeControls::apply)
    }

    private fun updateControls() {
        newSelectedTab.isEnabled = snapshot != null && refreshJob?.isActive != true && selectedEntries().isNotEmpty()
        viewFile.isEnabled = canViewSelectedFile()
    }

    /** File view shows one loaded file: a single file is selected and the review is not reloading. */
    private fun canViewSelectedFile(): Boolean =
        snapshot != null && refreshJob?.isActive != true && tree.selectionCount == 1 && selectedFile() != null

    /** Opens the selected file in the current tab's File view; a file outside a tab's fixed selection is reported. */
    private fun viewSelectedFile() {
        val file = selectedFile()?.takeIf { canViewSelectedFile() } ?: return
        val tab = tabs.selectedLive ?: return
        if (!tab.openFileView(file.path)) {
            status.text = "${file.path} is not in this tab's scope. Choose the Whole scope tab or a tab that includes it."
            status.toolTipText = status.text
        }
    }

    fun openOnCodeWall(file: VirtualFile) {
        if (setScope(file)) {
            pendingWall = file
            tabs.selectedLive?.openCanvas(true)
        }
    }

    fun openCanvas(focus: Boolean = false) {
        tabs.openCanvas(focus)
    }

    /** Opens the hub, with the review tabs and their views. */
    fun openReview(focus: Boolean = false) {
        tabs.openDefault(focus)
    }

    /** Opens the current tab's summaries in the Tree view on [file]; a file outside the tab's scope is reported. */
    fun showInSummaryTree(file: VirtualFile) {
        if (tabs.selected?.showInSummaryTree(file.path) == true) return
        status.text = "${file.name} is not in this tab's scope. Choose the Whole scope tab or a tab that includes it."
        status.toolTipText = status.text
    }

    internal fun summaryReview(snapshot: CodeSnapshot): CodeReviewTab? {
        if (disposed) return null
        val target = snapshot.scope.path
        val kind =
            when {
                snapshot.scope.entry -> SummaryKind.FILE
                target.isEmpty() -> SummaryKind.ROOT
                else -> SummaryKind.DIRECTORY
            }
        val matching =
            (listOfNotNull(tabs.selected) + tabs.all).firstOrNull { tab ->
                !tab.state.refreshing &&
                    tab.state.summaries.tree
                        .scopeNode(target, kind) != null &&
                    tab.state.snapshot.files.filter { file ->
                        if (snapshot.scope.entry) file.path == target else target.isEmpty() || file.path.startsWith("$target/")
                    } == snapshot.files
            }
        return matching ?: tabs.addFrozen(snapshot.scope.absolutePath.substringAfterLast('/'), create = { focus, toChat ->
            CodeReviewTab(
                project,
                setOf(target),
                { emptyList() },
                { path, line -> openFile(path, line, snapshot) },
                complete = complete,
                focus = focus,
                toChat = toChat,
                cache = reviewCache,
            )
        }) { tab -> tab.initializeSnapshot(snapshot.reviewCacheContext) { tab.update(snapshot) } }
    }

    internal fun findFileSummary(
        path: String,
        absolutePath: String?,
        sourceText: String?,
    ): String? {
        if (disposed) return null
        val normalizedSource = sourceText?.let { StringUtil.convertLineSeparators(it) }
        return (listOfNotNull(tabs.selected) + tabs.all).firstNotNullOfOrNull { tab ->
            if (tab.state.refreshing) return@firstNotNullOfOrNull null
            val match =
                tab.state.snapshot.files.firstOrNull { file ->
                    if (absolutePath != null) file.absolutePath == absolutePath else file.path == path
                } ?: return@firstNotNullOfOrNull null
            if (normalizedSource != null && StringUtil.convertLineSeparators(match.text) != normalizedSource) {
                return@firstNotNullOfOrNull null
            }
            tab.state.summaries
                .textFor(match.path, SummaryKind.FILE)
                ?.takeIf { it.isNotBlank() }
        }
    }

    internal fun findDirectorySummary(
        path: String,
        absolutePath: String?,
    ): String? {
        if (disposed) return null
        return (listOfNotNull(tabs.selected) + tabs.all).firstNotNullOfOrNull { tab ->
            val state = tab.state
            val scope = state.snapshot.scope
            if (state.refreshing || scope.entry) return@firstNotNullOfOrNull null
            val rootAbs = scope.absolutePath.trimEnd('/')
            val dirAbs = absolutePath?.trimEnd('/')
            val relPath =
                when {
                    dirAbs == null -> path.takeIf { it.isNotEmpty() }
                    dirAbs == rootAbs -> scope.path
                    dirAbs.startsWith("$rootAbs/") ->
                        listOf(scope.path, dirAbs.removePrefix("$rootAbs/")).filter { it.isNotEmpty() }.joinToString("/")
                    else -> null
                } ?: return@firstNotNullOfOrNull null
            if (!state.inScope(relPath)) return@firstNotNullOfOrNull null
            val summaries = state.summaries
            val summary =
                summaries.textFor(relPath, SummaryKind.DIRECTORY)
                    ?: if (dirAbs == rootAbs) summaries.textFor("", SummaryKind.ROOT) else null
            summary?.takeIf { it.isNotBlank() }
        }
    }

    private fun selectedFile(): CodeFile? = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? CodeFile

    /** Every file beneath the selected nodes. */
    internal fun selectedPaths(): List<String> = tree.selectedFilePaths<CodeFile>()

    /** The selected files and folders, as a new tab's fixed scope. */
    private fun selectedEntries(): List<String> =
        tree.selectionPaths
            .orEmpty()
            .mapNotNull { path ->
                when (val entry = (path.lastPathComponent as DefaultMutableTreeNode).userObject) {
                    is CodeFile -> entry.path
                    is FolderEntry -> entry.path
                    else -> null
                }
            }.distinct()

    /** Patterns for exactly the selected files and folders; an entry file is never excluded from its own scope. */
    internal fun excludeSelectionPatterns(): List<String> =
        tree.selectionPaths
            .orEmpty()
            .mapNotNull { path ->
                when (val entry = (path.lastPathComponent as DefaultMutableTreeNode).userObject) {
                    is CodeFile ->
                        entry.path.takeUnless { scope?.entry == true && it == scope?.path }?.let {
                            CodeExclusions.exact(
                                it,
                                directory = false,
                            )
                        }
                    is FolderEntry -> CodeExclusions.exact(entry.path, directory = true)
                    else -> null
                }
            }.distinct()

    /** The folder and extension of the single selected file, for excluding every file of that type in its folder. */
    private fun selectedFileType(): Pair<String, String>? {
        val file = selectedFile()?.takeIf { tree.selectionCount == 1 } ?: return null
        val name = file.path.substringAfterLast('/')
        val extension = name.substringAfterLast('.', "").takeIf { it.isNotEmpty() && name.indexOf('.') > 0 } ?: return null
        return file.path.substringBeforeLast('/', "") to extension
    }

    /** Applies the current scope with [patterns] added to its exclusions. */
    internal fun exclude(patterns: List<String>) {
        val scope = scope ?: return
        val excludes = (scope.excludes + patterns).distinct()
        if (excludes != scope.excludes) setScope(scope.copy(excludes = excludes))
    }

    /** The project-relative paths of the files listed in the tree. */
    internal fun listedFiles(): List<String> =
        (tree.model.root as DefaultMutableTreeNode)
            .depthFirstEnumeration()
            .toList()
            .mapNotNull { ((it as DefaultMutableTreeNode).userObject as? CodeFile)?.path }
            .sorted()

    /** Folders, then files, by path. Only the first level opens at first; a reload keeps folders as the user left them. */
    private fun renderFiles(snapshot: CodeSnapshot) {
        val oldRoot = tree.model.root as DefaultMutableTreeNode
        val oldFolders =
            oldRoot
                .depthFirstEnumeration()
                .toList()
                .mapNotNull { node ->
                    ((node as DefaultMutableTreeNode).userObject as? FolderEntry)?.let { it.path to node }
                }.toMap()
        val expanded = oldFolders.filterValues { tree.isExpanded(TreePath(it.path)) }.keys
        val selection =
            tree.selectionPaths
                .orEmpty()
                .mapNotNull { path ->
                    when (val entry = (path.lastPathComponent as DefaultMutableTreeNode).userObject) {
                        is CodeFile -> entry.path
                        is FolderEntry -> "${entry.path}/"
                        else -> null
                    }
                }.toSet()
        val root = DefaultMutableTreeNode("Files")
        val folders = HashMap<String, DefaultMutableTreeNode>()
        folders[""] = root
        val base = snapshot.baseFolder
        val fileNodes = mutableListOf<Pair<DefaultMutableTreeNode, DefaultMutableTreeNode>>()
        for (file in snapshot.files) {
            // Paths below the scope folder; the folder itself is the invisible root.
            val inBase = base.isNotEmpty() && file.path.startsWith("$base/")
            val relative = if (inBase) file.path.removePrefix("$base/") else file.path
            val prefix = if (inBase) "$base/" else ""
            var parent = root
            var folder = ""
            for (name in relative.split('/').dropLast(1)) {
                folder = if (folder.isEmpty()) name else "$folder/$name"
                val owner = parent
                parent =
                    folders.getOrPut(
                        folder,
                    ) { DefaultMutableTreeNode(FolderEntry(name, prefix + folder)).also { fileNodes += owner to it } }
            }
            fileNodes += parent to DefaultMutableTreeNode(file)
        }
        // Folders before files in each folder, both in path order.
        val children = fileNodes.groupBy({ it.first }, { it.second })
        for ((parent, nodes) in children) {
            nodes
                .sortedWith(compareBy<DefaultMutableTreeNode> { it.userObject is CodeFile }.thenBy { it.userObject.toString() })
                .forEach(parent::add)
        }
        tree.model = DefaultTreeModel(root)
        val selected = mutableListOf<TreePath>()
        // Parents come first, so a folder opens only inside an open parent (expanding a path would open its parents too).
        for (node in root.preorderEnumeration().toList()) {
            node as DefaultMutableTreeNode
            when (val entry = node.userObject) {
                is FolderEntry -> {
                    val parent = node.parent as DefaultMutableTreeNode
                    val open = if (entry.path in oldFolders) entry.path in expanded else parent === root
                    if (open && (parent === root || tree.isExpanded(TreePath(parent.path)))) tree.expandPath(TreePath(node.path))
                    if ("${entry.path}/" in selection) selected += TreePath(node.path)
                }
                is CodeFile -> if (entry.path in selection) selected += TreePath(node.path)
            }
        }
        tree.selectionPaths = selected.toTypedArray()
    }

    private fun updateSkipped(snapshot: CodeSnapshot?) {
        skippedModel.clear()
        val skipped = snapshot?.skipped.orEmpty()
        val total = skippedCount(snapshot)
        skipped.take(MAX_LISTED_SKIPPED).forEach { skippedModel.addElement("${it.path} — ${it.reason.label}") }
        if (total > skippedModel.size()) skippedModel.addElement("… ${total - skippedModel.size()} more")
        skippedBlock.isVisible = total > 0
        updateSkippedToggle()
    }

    private fun updateSkippedToggle() {
        val total = skippedCount(snapshot)
        skippedToggle.text = "Skipped · ${String.format(Locale.US, "%,d", total)}"
        skippedToggle.icon = if (skippedScroll.isVisible) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight
    }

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
        refreshTimer.stop()
        coroutines.cancel()
    }

    private companion object {
        const val REFRESH_DELAY_MS = 1_500
        const val MAX_LISTED_SKIPPED = 500
    }
}

/** Skipped files, counting every file over the limits rather than only the listed ones. */
internal fun skippedCount(snapshot: CodeSnapshot?): Int {
    if (snapshot == null) return 0
    val listedOverLimit = snapshot.skipped.count { it.reason == SkipReason.LIMIT }
    return snapshot.skipped.size - listedOverLimit + snapshot.overLimit
}

/** "N files · M skipped · K large files split into P parts", and a hint when the scope was cut at its limits. */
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
    if (snapshot.truncated) {
        text += " · Stopped at the scope limit: ${count(snapshot.overLimit)} files not loaded. " +
            if (snapshot.scope.entry) "Choose an entry file with fewer dependencies." else "Choose a subdirectory."
    }
    return text
}
