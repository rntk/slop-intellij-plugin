package dev.insight.codereview

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.readAction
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
import com.intellij.ui.SimpleTextAttributes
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
import dev.insight.core.ProjectPaths
import dev.insight.core.describeFailure
import dev.insight.core.readSynchronously
import dev.insight.core.runCatchingReported
import dev.insight.core.withPhaseProgress
import dev.insight.diff.DiffReviewPanel
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeExclusions
import dev.insight.model.CodeFile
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
import dev.insight.review.ui.ReviewSidePages
import dev.insight.review.ui.ReviewSourceLoader
import dev.insight.review.ui.ReviewStartScreen
import dev.insight.review.ui.ReviewStartText
import dev.insight.review.ui.openFilesOnActivate
import dev.insight.review.ui.putReviewSources
import dev.insight.review.ui.selectedSourcesScope
import dev.insight.review.ui.selectionAnchor
import dev.insight.review.ui.showReviewFileLoading
import dev.insight.review.ui.sourcesOfEntries
import dev.insight.ui.focusTarget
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
import java.awt.FlowLayout
import java.util.Locale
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
    private var pendingWall: VirtualFile? = null
    private val pendingScopePipelines = linkedSetOf<ReviewPipeline>()
    private var disposed = false
    private var refreshJob: Job? = null
    private var fullLoadRequested = false
    private var activeRefreshJob: Job? = null
    private var activeRefreshPending = false

    /** The applied folder; null until one is valid. */
    internal var scope: CodeScope? = null
        private set

    /** The fast VFS listing of [scope] shown on the Start page before file contents are loaded. */
    internal var listing: CodeScopeListing? = null
        private set

    /** The active review, which may differ from the scope being previewed. */
    internal var snapshot: CodeSnapshot? = null
        private set

    /** Publish the scope and its file filters together to VFS listeners on any thread. */
    private class Watch(
        val scope: CodeScope,
        val files: Set<String> = emptySet(),
    ) {
        val root = scope.absolutePath.trimEnd('/')
    }

    @Volatile private var selectedWatch: Watch? = null

    @Volatile private var activeWatch: Watch? = null
    private val tree = Tree(DefaultMutableTreeNode("Files"))
    private val skippedModel = DefaultListModel<String>()
    private val skippedList = JBList(skippedModel).apply { emptyText.text = "No skipped files" }
    private val skippedScroll =
        JBScrollPane(skippedList).apply {
            preferredSize = JBUI.size(200, 90)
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
            // An explicit Load or Refresh reads the files; the other ways into a scope stop at the listing.
            setScope(scope, load = true)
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
                    add(skippedBlock, BorderLayout.CENTER)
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
    internal val hub = ReviewHubScreen(project, ReviewVocabulary.CODE, openReportViewer = { review.openReportViewer() })

    /** The Start page in the editor area, where the scope is chosen and its files browsed; the Scope tile opens it. */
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
                filesHint =
                    "Double-click a file to open it; select a folder and click Use as Scope (or right-click it) to narrow the review. " +
                        "Files left out of the review are listed below the tree.",
            ),
            scopeControls,
            filesPanel,
            ReviewPipeline.code,
            openReportViewer = { review.openReportViewer() },
        ) { pipelines ->
            startReview(pipelines)
            host.openDefault(true)
        }

    /**
     * Keep preview work out of the active review until the requested scope has loaded. Analyses to run load the scope now;
     * without them the review waits on its listing until a view needs the files.
     */
    internal fun startReview(pipelines: Set<ReviewPipeline>) {
        val current = scope ?: return
        when {
            snapshot?.let { sameScopeFiles(it.scope, current) } == true -> review.schedule(pipelines)
            pipelines.isEmpty() -> deferLoad()
            else -> {
                pendingScopePipelines.addAll(pipelines)
                if (!loadingFull()) refresh(stopRuns = true)
            }
        }
    }

    /** Whether the current scope is being read in full, rather than listed. */
    private fun loadingFull(): Boolean = fullLoadRequested && refreshJob?.isActive == true

    /**
     * Moves the review to the current scope without reading it: the hub opens on the listing, and the first view that needs
     * the files loads them. A review of another scope stops, as a load of this one would stop it.
     */
    private fun deferLoad() {
        if (disposed || loadingFull()) return
        pauseActiveRefresh()
        if (snapshot != null && !review.state.refreshing) review.invalidate(stop = true)
        review.sourceLoader =
            ReviewSourceLoader(
                label = ::deferredScopeLabel,
                isLoading = ::loadingFull,
                start = { if (!disposed && !loadingFull()) refresh(stopRuns = false) },
            )
    }

    private fun deferredScopeLabel(): String {
        val current = scope ?: return "Scope: none"
        val listed = listing?.takeIf { sameScopeFiles(it.scope, current) }?.paths?.size
        return "Scope: ${current.displayName}" + listed?.let { " · $it ${if (it == 1) "file" else "files"} listed" }.orEmpty()
    }

    private val refreshTimer =
        Timer(REFRESH_DELAY_MS) {
            if (fullLoadRequested) refresh(stopRuns = false) else scan()
        }.apply { isRepeats = false }
    private val activeRefreshTimer =
        Timer(REFRESH_DELAY_MS) { refreshActiveReview() }.apply { isRepeats = false }

    /** The tool window's content: the review's chat. */
    private val pages = ReviewSidePages()

    /** The panel's one review: its chat, canvas and views follow the Start page's scope. */
    internal val review = CodeReviewWorkspace(project, ::selectedPaths, ::openFile, complete = complete, cache = reviewCache)
    private val host = ReviewHost(project, this, CODE_REVIEW_TOOL_WINDOW, pages, startupReady, ::selectedPaths, hub, start, review)

    init {
        add(pages, BorderLayout.CENTER)
        Disposer.register(this, hub)
        Disposer.register(this, start)
        review.invalidate(stop = false)
        tree.isRootVisible = false
        tree.showsRootHandles = true
        showFileLoading(false)
        TreeSpeedSearch.installOn(tree, true) { path ->
            when (val entry = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
                is CodeFile -> entry.path
                is ScopeFileEntry -> entry.path
                is FolderEntry -> entry.path
                else -> entry?.toString().orEmpty()
            }
        }
        ListSpeedSearch.installOn(skippedList)
        PopupHandler.installPopupMenu(
            skippedList,
            DefaultActionGroup(
                object : DumbAwareAction(InsightBundle.message("action.Insight.PickContext.text")) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT

                    private fun selected() = snapshot?.skipped?.let { skippedFileAtRow(it, skippedRows(), skippedList.selectedIndex) }

                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabledAndVisible = selected() != null
                    }

                    override fun actionPerformed(e: AnActionEvent) {
                        val file = selected() ?: return
                        val anchor =
                            skippedList.getCellBounds(skippedList.selectedIndex, skippedList.selectedIndex)?.let {
                                RelativePoint(skippedList, java.awt.Point(it.x + minOf(it.width, JBUI.scale(24)), it.y + it.height))
                            } ?: RelativePoint.getCenterOf(skippedList)
                        prepareContextPicker(project, skippedList, anchor) {
                            skippedFilePick(
                                project,
                                file,
                                ContextData().also { data ->
                                    data.put(ContextKeys.REVIEW_DESTINATIONS, review.reviewDestinations())
                                },
                            )
                        }
                    }
                },
            ),
            "Insight.CodeReviewSkipped",
        )
        // A right-click picks the row under the pointer first, as the tree does.
        skippedList.addMouseListener(
            object : java.awt.event.MouseAdapter() {
                override fun mousePressed(e: java.awt.event.MouseEvent) = select(e)

                override fun mouseReleased(e: java.awt.event.MouseEvent) = select(e)

                private fun select(e: java.awt.event.MouseEvent) {
                    if (!e.isPopupTrigger) return
                    val index = skippedList.locationToIndex(e.point)
                    if (index >= 0 && skippedList.getCellBounds(index, index)?.contains(e.point) == true) skippedList.selectedIndex = index
                }
            },
        )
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
                        is ScopeFileEntry -> {
                            append(entry.name)
                            icon = FileTypeManager.getInstance().getFileTypeByFileName(entry.name).icon ?: AllIcons.FileTypes.Any_type
                            toolTipText = entry.path
                        }
                        is FolderEntry -> {
                            fun fmt(n: Int) = String.format(Locale.US, "%,d", n)
                            when {
                                entry.listedFiles > 0 -> {
                                    val label = if (entry.listedFiles == 1) "file" else "files"
                                    append(entry.name)
                                    append("  [${fmt(entry.listedFiles)} $label]", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                                    toolTipText = "${entry.path} — ${fmt(entry.listedFiles)} $label"
                                }
                                else -> {
                                    append(entry.name)
                                    toolTipText = entry.path
                                }
                            }
                            icon = AllIcons.Nodes.Folder
                        }
                        else -> append(value?.toString().orEmpty())
                    }
                }
            }
        tree.addTreeSelectionListener {
            host.highlightSelection()
            updateControls()
        }
        tree.openFilesOnActivate("openFile") {
            selectedFilePath()?.let {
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
                    enabled = { refreshJob?.isActive != true },
                    entries = ::selectedEntries,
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
                        val selected = selectedWatch
                        val active = activeWatch
                        if (selected != null && events.any { affects(selected, it) }) scheduleRefresh(selected)
                        if (active != null && active !== selected && events.any { affects(active, it) }) scheduleRefresh(active)
                    }
                },
            )
        }
        updateSkipped(null)
        // Loading runs in the background; summaries start only on request.
        try {
            setScope(readSynchronously { codeScope(project, "") })
        } catch (e: IllegalArgumentException) {
            LOG.debug("Invalid code review scope", e)
            status.text = "Choose a folder or an entry file to review: ${e.message}"
        }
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

    /**
     * Applies [scope]. With [load] true (or when reloading the already loaded scope), reads file contents and updates the
     * review; otherwise performs a fast VFS-only listing without reading file contents or running analysis.
     */
    fun setScope(
        scope: CodeScope,
        load: Boolean = false,
    ) {
        if (disposed) return
        applyScope(scope)
        val alreadyLoaded = snapshot?.let { sameScopeFiles(it.scope, scope) } == true
        if (load || alreadyLoaded) refresh(stopRuns = true) else scan()
    }

    private fun applyScope(scope: CodeScope) {
        pendingWall = null
        if (this.scope?.let { sameScopeFiles(it, scope) } != true) {
            pendingScopePipelines.clear()
            review.dropViewAfterLoad()
        }
        this.scope = scope
        selectedWatch =
            activeWatch?.takeIf { sameScopeFiles(it.scope, scope) }
                ?: selectedWatch?.takeIf { sameScopeFiles(it.scope, scope) }
                ?: Watch(scope)
        scopeControls.show(scope)
    }

    /**
     * Makes [loaded], read elsewhere, the review's source unless it already reviews the same files: its scope becomes the
     * panel's, and later edits reload it like any scope.
     */
    private fun adopt(loaded: CodeSnapshot): CodeReviewWorkspace {
        if (reviews(loaded)) return review
        refreshTimer.stop()
        refreshJob?.cancel()
        refreshJob = null
        fullLoadRequested = true
        activeRefreshTimer.stop()
        activeRefreshJob?.cancel()
        applyScope(loaded.scope)
        review.invalidate(stop = true)
        // The new files were not asked to run what the Start page scheduled for the previous scope.
        review.dropScheduledPipelines()
        pendingScopePipelines.clear()
        review.initializeSnapshot(loaded.reviewCacheContext) {
            apply(loaded)
            showFileLoading(false)
            updateControls()
        }
        return review
    }

    /** Whether the review shows exactly the files of [loaded], in the same scope, and is not reloading. */
    private fun reviews(loaded: CodeSnapshot): Boolean {
        val current = review.state.snapshot
        return !review.state.refreshing &&
            sameScopeFiles(current.scope, loaded.scope) &&
            current.files == loaded.files &&
            current.skipped == loaded.skipped
    }

    private fun affects(
        watch: Watch,
        event: VFileEvent,
    ): Boolean {
        val path = event.path
        if (ProjectDataPaths.isInternal(path)) return false
        val scope = watch.scope
        if (scope.filePaths != null) return path in watch.files
        if (scope.entry) return path == scope.absolutePath || affectsDependencies(watch.files, event)
        val root = watch.root
        if (!isReviewablePath(root, path)) return false
        val relative = scopeRelativePath(scope.path, root, path)
        if (path != root && scope.exclusions.excludes(relative, from = scope.path)) return false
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
        if (event.path in watched) return true
        if (event !is VFileCreateEvent && event !is VFileMoveEvent && event !is VFileCopyEvent) return false
        if ("/.idea/" in event.path) return false
        val file = event.file ?: return true
        return file.isValid && ProjectFileIndex.getInstance(project).isInContent(file)
    }

    private fun scheduleRefresh(watch: Watch) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater { scheduleRefresh(watch) }
            return
        }
        if (disposed) return
        when {
            selectedWatch?.let { sameScopeFiles(it.scope, watch.scope) } == true -> refreshTimer.restart()
            activeWatch?.let { sameScopeFiles(it.scope, watch.scope) } == true -> activeRefreshTimer.restart()
        }
    }

    /** A save in the active review leaves the Start page's independent listing and selection intact. */
    private fun refreshActiveReview() {
        val previous = snapshot ?: return
        if (disposed) return
        // The review waits to load another scope; the snapshot it replaces need not follow edits.
        if (review.sourceLoader != null) return
        if (fullLoadRequested) {
            activeRefreshPending = true
            return
        }
        activeRefreshPending = false
        activeRefreshJob?.cancel()
        activeRefreshJob =
            coroutines.launch {
                runCatchingReported(LOG, "Could not reload ${previous.scope.displayName}") {
                    val loaded = load(previous.scope, previous) { _, _, _ -> }
                    coroutineContext.ensureActive()
                    updateReview(loaded)
                }
            }
    }

    /** Holds refresh work for the active snapshot in case a replacement load fails and restores it. */
    private fun pauseActiveRefresh() {
        activeRefreshPending = activeRefreshPending || activeRefreshTimer.isRunning || activeRefreshJob?.isActive == true
        activeRefreshTimer.stop()
        activeRefreshJob?.cancel()
    }

    /**
     * Lists the paths in [scope] on the background thread using only the VFS/index — no file contents are read,
     * parsed, or chunked, and no running review is interrupted.
     */
    private fun scan() {
        if (disposed) return
        // Switching to a preview must preserve an edit already debouncing or reloading on the Start page.
        if (fullLoadRequested) {
            snapshot?.let { previous ->
                if (activeRefreshPending || refreshTimer.isRunning || refreshJob?.isActive == true) activeRefreshTimer.restart()
                if (review.state.refreshing) review.update(previous)
            }
        }
        fullLoadRequested = false
        pendingScopePipelines.clear()
        refreshTimer.stop()
        val scope = scope ?: return
        refreshJob?.cancel()
        status.text = "Listing ${scope.displayName}…"
        status.toolTipText = scope.absolutePath
        showFileLoading(true)
        refreshJob =
            coroutines.launch(start = CoroutineStart.LAZY) {
                try {
                    runCatchingReported(LOG, "Could not list ${scope.displayName}") {
                        val listed =
                            withBackgroundProgress(project, "Listing code scope: ${scope.displayName}") {
                                withPhaseProgress("Listing code scope…", "files") { onProgress ->
                                    listScope(scope, onProgress)
                                }
                            }
                        val treeRoot =
                            withContext(Dispatchers.Default) {
                                buildScopeListingTree(listed.paths, listed.baseFolder)
                            }
                        applyListing(listed, treeRoot)
                    }.onFailure {
                        status.text = "Could not list ${scope.displayName}: ${describeFailure(it)}"
                        status.toolTipText = status.text
                    }
                } catch (e: CancellationException) {
                    coroutineContext.ensureActive()
                    status.text = "Listing ${scope.displayName} cancelled. Click Load or Refresh to retry."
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

    private suspend fun listScope(
        scope: CodeScope,
        progress: (String, Int, Int) -> Unit,
    ): CodeScopeListing =
        scope.filePaths?.let { paths ->
            val (excluded, kept) = paths.partition { scope.exclusions.excludes(it) }
            // The files' absolute paths, so changes to them refresh the listing (see affects()).
            val known = snapshot?.files.orEmpty().associate { it.path to it.absolutePath }
            val absolute =
                kept.mapNotNullTo(hashSetOf()) { path ->
                    known[path] ?: readAction {
                        (findSourceFile(project, path, null) ?: ProjectPaths.find(project, path))?.takeIf { it.isValid }?.path
                    }
                }
            CodeScopeListing(scope = scope, paths = kept.sorted(), excludedCount = excluded.size, dependencyPaths = absolute)
        } ?: CodeReviewLoader(project).list(scope, progress = progress)

    /** Shows the fast VFS [listed] tree on the Start page without touching the active review (EDT). */
    private fun applyListing(
        listed: CodeScopeListing,
        precomputedTree: DefaultMutableTreeNode,
    ) {
        listing = listed
        selectedWatch = Watch(listed.scope, listed.dependencyPaths)
        renderTree(precomputedTree)
        updateSkipped(null)
        status.text = codeListingStatusText(listed)
        status.toolTipText = "${listed.scope.absolutePath}\n${status.text}" +
            (if (listed.ignoredCount > 0) "\n${listed.ignoredCount} ignored files and folders were not read." else "") +
            if (listed.scope.excludes.isNotEmpty()) "\nExcluded: ${CodeExclusions.format(listed.scope.excludes)}" else ""
    }

    /**
     * Loads the scope in the background, reusing unchanged files of the current snapshot. [stopRuns] stops the review's replies
     * and runs (a new scope or an explicit refresh); a reload after edits leaves runs going, and the review applies it afterwards.
     */
    private fun refresh(stopRuns: Boolean) {
        if (disposed) return
        fullLoadRequested = true
        pauseActiveRefresh()
        refreshTimer.stop()
        val scope = scope ?: return
        refreshJob?.cancel()
        if (stopRuns) review.invalidate(stop = true)
        status.text = "Loading ${scope.displayName}…"
        status.toolTipText = scope.absolutePath
        val previous = snapshot
        showFileLoading(true)
        var applied = false
        var failure: Throwable? = null
        val job =
            coroutines.launch(start = CoroutineStart.LAZY) {
                runCatchingReported(LOG, "Could not load ${scope.displayName}") {
                    val loaded =
                        withBackgroundProgress(project, "Loading code review: ${scope.displayName}") {
                            withPhaseProgress("Loading code review…", "files") { onProgress ->
                                load(scope, previous, onProgress)
                            }
                        }
                    review.state.preloadCache(loaded.reviewCacheContext)
                    val treeRoot =
                        withContext(Dispatchers.Default) {
                            buildCodeFileTree(loaded.files, loaded.baseFolder)
                        }
                    coroutineContext.ensureActive()
                    apply(loaded, treeRoot)
                    applied = true
                    review.schedule(pendingScopePipelines)
                    pendingScopePipelines.clear()
                    pendingWall?.let { target ->
                        pendingWall = null
                        val files =
                            loaded.files.filter {
                                it.absolutePath == target.path ||
                                    (target.isDirectory && it.absolutePath.startsWith(target.path.trimEnd('/') + "/"))
                            }
                        review.openCodeWall(files, target.name)
                    }
                    review.openViewAfterLoad()
                }.onFailure { failure = it }
            }
        refreshJob = job
        // The job can be cancelled before its coroutine body starts.
        job.invokeOnCompletion { cause ->
            coroutines.launch {
                if (disposed || refreshJob !== job) return@launch
                refreshJob = null
                if (!applied) {
                    fullLoadRequested = previous?.let { sameScopeFiles(it.scope, scope) } == true
                    if (previous != null && review.state.refreshing) review.update(previous)
                    if (activeRefreshPending && !fullLoadRequested) activeRefreshTimer.restart()
                    pendingScopePipelines.clear()
                    pendingWall = null
                    review.dropViewAfterLoad()
                }
                val error = failure
                when {
                    error != null -> report("Could not load ${scope.displayName}: ${describeFailure(error)}")
                    !applied && cause is CancellationException ->
                        report(
                            "Loading ${scope.displayName} cancelled. Click Load or Refresh to retry.",
                        )
                }
                showFileLoading(false)
                updateControls()
                review.sourceLoadChanged()
            }
        }
        job.start()
        updateControls()
        review.sourceLoadChanged()
    }

    /** Reads [scope]: a folder or an entry file and its dependencies, or a fixed list of files. */
    private suspend fun load(
        scope: CodeScope,
        previous: CodeSnapshot?,
        progress: (String, Int, Int) -> Unit,
    ): CodeSnapshot =
        scope.filePaths?.let { paths ->
            val known = previous?.files.orEmpty().associate { it.path to it.absolutePath }
            // The scope keeps every path, so removing a pattern brings its files back.
            val (excluded, kept) = paths.partition { scope.exclusions.excludes(it) }
            loadFilesSnapshot(project, kept, scope.label, known).copy(scope = scope, excludedCount = excluded.size)
        } ?: CodeReviewLoader(project).load(scope, previous, progress = progress)

    /** Shows [loaded] on the Start page and moves the review to it (EDT). */
    private fun apply(
        loaded: CodeSnapshot,
        precomputedTree: DefaultMutableTreeNode? = null,
    ) {
        activeRefreshPending = false
        listing = null
        val removed = updateReview(loaded)
        selectedWatch = activeWatch
        if (precomputedTree != null) renderFiles(loaded, precomputedTree) else renderFiles(loaded)
        updateSkipped(loaded)
        status.text = codeStatusText(loaded) + if (removed > 0) " · $removed outdated notes removed" else ""
        status.toolTipText = "${loaded.scope.absolutePath}\n${status.text}" +
            (if (loaded.ignoredCount > 0) "\n${loaded.ignoredCount} ignored files and folders were not read." else "") +
            if (loaded.scope.excludes.isNotEmpty()) "\nExcluded: ${CodeExclusions.format(loaded.scope.excludes)}" else ""
    }

    private fun updateReview(loaded: CodeSnapshot): Int {
        // A refresh can requeue the active run. It may resume only if we kept its scope.
        if (snapshot?.let { !sameScopeFiles(it.scope, loaded.scope) } == true) review.dropScheduledPipelines()
        snapshot = loaded
        val paths =
            if (loaded.scope.entry || loaded.scope.filePaths != null) loaded.files.mapTo(hashSetOf()) { it.absolutePath } else emptySet()
        activeWatch = Watch(loaded.scope, paths)
        return review.update(loaded)
    }

    private fun report(message: String) {
        status.text = message
        status.toolTipText = message
    }

    private fun showFileLoading(loading: Boolean) {
        tree.showReviewFileLoading(loading, InsightBundle.message("review.files.empty.scope"), scopeControls::apply)
    }

    private fun updateControls() {
        viewFile.isEnabled = canViewSelectedFile()
        useAsScope.isEnabled = canUseSelectedFolderAsScope()
    }

    /** File view shows one loaded file: a single file is selected and the review is not reloading. */
    private fun canViewSelectedFile(): Boolean =
        snapshot != null &&
            scope?.let { sameScopeFiles(snapshot!!.scope, it) } == true &&
            refreshJob?.isActive != true &&
            tree.selectionCount == 1 &&
            selectedFile() != null

    private fun canUseSelectedFolderAsScope(): Boolean =
        (snapshot != null || listing != null) &&
            refreshJob?.isActive != true &&
            tree.selectionCount == 1 &&
            selectedFolder() != null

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
        selectedFolder()?.takeIf { canUseSelectedFolderAsScope() }?.let { setScopePath(it.path) }
    }

    /** Opens the selected file in the review's File view; a file that is not loaded yet is reported. */
    private fun viewSelectedFile() {
        val file = selectedFile()?.takeIf { canViewSelectedFile() } ?: return
        if (!review.openFileView(file.path)) report(notLoaded(file.path))
    }

    fun openOnCodeWall(file: VirtualFile) {
        if (setScope(file, load = true)) {
            pendingWall = file
            review.openCanvas(true)
        }
    }

    fun openCanvas(focus: Boolean = false) {
        host.openCanvas(focus)
    }

    /** Opens the hub, with the review's views; a scope that has only been listed loads when a view needs its files. */
    fun openReview(focus: Boolean = false) {
        val current = scope
        if (current != null && (snapshot == null || !sameScopeFiles(snapshot!!.scope, current))) deferLoad()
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
        return if (covers) review else adopt(snapshot)
    }

    /** The review moved to [snapshot], read for a view picked outside the panel, unless it already reviews those files. */
    internal fun scopedReview(snapshot: CodeSnapshot): CodeReviewWorkspace? = if (disposed) null else adopt(snapshot)

    private fun sameScopeFiles(
        a: CodeScope,
        b: CodeScope,
    ): Boolean =
        a.path == b.path &&
            a.absolutePath == b.absolutePath &&
            a.entry == b.entry &&
            a.excludes == b.excludes &&
            a.filePaths == b.filePaths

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

    private fun selectedFile(): CodeFile? = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? CodeFile

    private fun selectedFolder(): FolderEntry? = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? FolderEntry

    private fun selectedFilePath(): String? =
        when (val entry = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject) {
            is CodeFile -> entry.path
            is ScopeFileEntry -> entry.path
            else -> null
        }

    /** Every loaded file beneath the selected nodes, skipping folders that have no loaded files. */
    internal fun selectedPaths(): List<String> {
        val result = LinkedHashSet<String>()

        fun collect(node: DefaultMutableTreeNode) {
            when (val entry = node.userObject) {
                is CodeFile -> result += entry.path
                is FolderEntry -> {
                    if (entry.loadedFiles == 0) return
                    for (i in 0 until node.childCount) {
                        collect(node.getChildAt(i) as DefaultMutableTreeNode)
                    }
                }
            }
        }
        tree.selectionPaths.orEmpty().forEach { path ->
            collect(path.lastPathComponent as DefaultMutableTreeNode)
        }
        return result.toList()
    }

    /** The selected files and folders, as a new tab's fixed scope. */
    private fun selectedEntries(): List<String> =
        tree.selectionPaths
            .orEmpty()
            .mapNotNull { path ->
                when (val entry = (path.lastPathComponent as DefaultMutableTreeNode).userObject) {
                    is CodeFile -> entry.path
                    is FolderEntry -> entry.path.takeIf { entry.loadedFiles > 0 }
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
                    is ScopeFileEntry ->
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
        val path = selectedFilePath()?.takeIf { tree.selectionCount == 1 } ?: return null
        return folderAndExtension(path)
    }

    /** Applies the current scope with [patterns] added to its exclusions. */
    internal fun exclude(patterns: List<String>) {
        val scope = scope ?: return
        val excludes = (scope.excludes + patterns).distinct()
        if (excludes == scope.excludes) return
        // A loaded review reloads without the excluded files; an unloaded scope stays a listing.
        val loaded = snapshot?.let { sameScopeFiles(it.scope, scope) } == true
        setScope(scope.copy(excludes = excludes), load = loaded)
    }

    /** The project-relative paths of the files listed in the tree (loaded or listed). */
    internal fun listedFiles(): List<String> =
        (tree.model.root as DefaultMutableTreeNode)
            .depthFirstEnumeration()
            .toList()
            .mapNotNull {
                when (val entry = (it as DefaultMutableTreeNode).userObject) {
                    is CodeFile -> entry.path
                    is ScopeFileEntry -> entry.path
                    else -> null
                }
            }.sorted()

    /** Folders, then files, by path. Folders start folded; a reload keeps folders as the user left them. */
    private fun renderFiles(snapshot: CodeSnapshot) {
        renderFiles(snapshot, buildCodeFileTree(snapshot.files, snapshot.baseFolder))
    }

    private fun renderFiles(
        @Suppress("UNUSED_PARAMETER") snapshot: CodeSnapshot,
        root: DefaultMutableTreeNode,
    ) {
        renderTree(root)
    }

    private fun renderTree(root: DefaultMutableTreeNode) {
        val oldRoot = tree.model.root as DefaultMutableTreeNode
        val expanded =
            tree
                .getExpandedDescendants(TreePath(oldRoot))
                ?.toList()
                .orEmpty()
                .mapNotNull { ((it.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? FolderEntry)?.path }
                .toSet()
        val selection =
            tree.selectionPaths
                .orEmpty()
                .mapNotNull { path ->
                    when (val entry = (path.lastPathComponent as DefaultMutableTreeNode).userObject) {
                        is CodeFile -> entry.path
                        is ScopeFileEntry -> entry.path
                        is FolderEntry -> "${entry.path}/"
                        else -> null
                    }
                }.toSet()
        tree.model = DefaultTreeModel(root)
        if (expanded.isNotEmpty() || selection.isNotEmpty()) {
            val selected = mutableListOf<TreePath>()

            fun restore(
                parent: DefaultMutableTreeNode,
                parentPath: TreePath,
            ) {
                for (i in 0 until parent.childCount) {
                    val child = parent.getChildAt(i) as DefaultMutableTreeNode
                    val childPath = parentPath.pathByAddingChild(child)
                    when (val entry = child.userObject) {
                        is FolderEntry -> {
                            if ("${entry.path}/" in selection) selected += childPath
                            if (entry.path in expanded) {
                                tree.expandPath(childPath)
                                restore(child, childPath)
                            }
                        }
                        is CodeFile -> if (entry.path in selection) selected += childPath
                        is ScopeFileEntry -> if (entry.path in selection) selected += childPath
                    }
                }
            }
            restore(root, TreePath(root))
            tree.selectionPaths = selected.toTypedArray()
        }
    }

    private fun updateSkipped(snapshot: CodeSnapshot?) {
        skippedModel.clear()
        val total = skippedCount(snapshot)
        skippedListing(snapshot?.skipped.orEmpty(), total, MAX_LISTED_SKIPPED).forEach(skippedModel::addElement)
        skippedBlock.isVisible = total > 0
        updateSkippedToggle()
    }

    private fun skippedRows(): List<String> = (0 until skippedModel.size()).map(skippedModel::get)

    private fun updateSkippedToggle() {
        val total = skippedCount(snapshot)
        skippedToggle.text = skippedToggleText(total)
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
        activeRefreshTimer.stop()
        coroutines.cancel()
    }

    private companion object {
        const val REFRESH_DELAY_MS = 1_500
        const val MAX_LISTED_SKIPPED = 500
    }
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
