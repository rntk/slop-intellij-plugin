package dev.insight.review.ui

import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.context.showContextPicker
import dev.insight.core.ProjectPaths
import dev.insight.core.withFractionProgress
import dev.insight.linkedtext.SummaryTextLinkContext
import dev.insight.linkedtext.summaryTextNavigator
import dev.insight.model.SummaryKind
import dev.insight.prompts.Prompts
import dev.insight.review.BriefVersion
import dev.insight.review.ReviewLineChart
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.TreeBriefer
import dev.insight.review.TreeBriefs
import dev.insight.review.TreeConnectionSite
import dev.insight.review.TreeFileConnectionIndex
import dev.insight.review.TreeRailMode
import dev.insight.review.buildTreeRailModel
import dev.insight.review.oneLineBrief
import dev.insight.settings.configuredPrompts
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.awt.Dimension
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

/**
 * Builds the Tree chart's board and keeps what outlives a rebuild of it: the connections between the files, the links and
 * briefs shown for one of them, and the board to show them on.
 */
internal class TreeChartBuilder(
    private val project: Project?,
    private val vocabulary: ReviewVocabulary,
    private val view: ChartsViewState,
    /** The content of the page, null while it is closed; briefs wait for its summaries. */
    private val latestContent: StateFlow<ChartsCard?>,
    private val host: AtomsContextHost,
    private val menus: ChartContextMenus?,
    private val open: (String) -> Unit,
    private val openAt: (String, Int) -> Unit,
    /** Creates the model client behind one-line briefs; called off the EDT. Null hides the control. */
    private val treeBriefer: ((Prompts) -> TreeBriefer)?,
    private val reviewed: ReviewedFiles?,
    private val markViewed: ((List<String>, Boolean) -> Unit)?,
    private val refresh: () -> Unit,
) {
    private val lazyScope = lazy { uiCoroutineScope(project) }
    private val scope by lazyScope
    private var connectionIndex: TreeFileConnectionIndex? = null
    private val linksLazy =
        lazy {
            TreeLinkCoordinator(
                scope,
                linkDisplay,
                treeBriefer?.let(::linkWriter),
                ::fileSummaryBrief,
                ::briefProgress,
            )
        }

    /** Link resolution, focus and briefs, kept while the page is rebuilt; created when the Tree first needs it. */
    private val links by linksLazy
    private var currentBoard: TreeBoardPanel? = null

    fun refreshViewed() {
        currentBoard?.refreshViewed()
    }

    /** The board is about to be replaced: close its floating previews. */
    fun releasePreviews() {
        currentBoard?.releasePreviews()
    }

    /** The Tree page closed. */
    fun close() {
        resetConnections()
        currentBoard?.releasePreviews()
        currentBoard = null
    }

    fun dispose() {
        if (lazyScope.isInitialized()) scope.cancel()
        close()
    }

    /** The board of [hierarchy] for [content], [width] wide. */
    fun build(
        content: ChartsCard,
        hierarchy: ReviewLineChart,
        width: Int,
    ): TreeBoardPanel {
        val diff = vocabulary == ReviewVocabulary.DIFF
        if (project != null) {
            val sources = content.connectionSources
            if (connectionIndex?.matchesSources(sources) == false) resetConnections()
            if (connectionIndex == null) {
                connectionIndex = TreeFileConnectionIndex(project, sources, scope)
            }
        }
        val fileSummaries = content.summarySnapshot.fileTexts
        val nodeSummaries = content.summarySnapshot.nodeTexts
        val treeContextSources = content.tree.files
        val treeScopeFiles = treeContextSources.map { it.path }
        val expandedSummaries =
            if (view.tree.showAllSummaries) {
                fileSummaries.keys.toSet()
            } else {
                view.tree.expandedSummaries.intersect(fileSummaries.keys)
            }
        view.tree.expandedSummaries = expandedSummaries
        val hasTopics = content.topics?.labels?.isNotEmpty() == true
        val hasGrouping = diff && content.grouping?.labels?.isNotEmpty() == true
        val activeRailMode =
            if (!diff) {
                TreeRailMode.TOPICS
            } else {
                view.tree.railMode ?: if (hasTopics) {
                    TreeRailMode.TOPICS
                } else if (hasGrouping) {
                    TreeRailMode.GROUPING
                } else {
                    TreeRailMode.TOPICS
                }
            }
        val (activeTopics, activeTopicSummaries) =
            if (activeRailMode == TreeRailMode.GROUPING) {
                content.grouping to content.groupingSummaries
            } else {
                content.topics to content.topicSummaries
            }
        val chartFiles = hierarchy.files(hierarchy.root.path).mapTo(LinkedHashSet()) { it.path }
        val railModel =
            buildTreeRailModel(activeRailMode, activeTopics, activeTopicSummaries, content.summaries, chartFiles, view.tree.railLevel)
        val summaryFileItems: ((String, IntRange?) -> List<JMenuItem>)? =
            if (diff) {
                { path, _ ->
                    val target = matchingReviewSource(treeContextSources, path, null)
                    if (target == null) {
                        emptyList()
                    } else {
                        listOf(
                            JMenuItem("Open diff").apply {
                                name = "summary-link-action:OpenDiff"
                                toolTipText = "Open the diff of ${target.path} in this review"
                                addActionListener { open(target.path) }
                            },
                        )
                    }
                }
            } else {
                null
            }
        val board =
            TreeBoardPanel(
                TreeBoardContent(
                    hierarchy,
                    vocabulary.rootName,
                    diffMode = diff,
                    fileSummaries = fileSummaries,
                    nodeSummaries = nodeSummaries,
                    reviewed = reviewed,
                    railModel = railModel,
                    railMode = activeRailMode,
                    allowGroupingRail = diff,
                    showEmptyRail = diff && (hasTopics || hasGrouping),
                    focusSelection = links.focusSelection,
                ),
                view.tree,
                TreeBoardActions(
                    open = open,
                    openAt = openAt,
                    contextMenu = menus?.let { menus -> { entry -> menus.entryMenu(content.tree, entry, hierarchy.files(entry.path)) } },
                    railContextMenu =
                        project?.let {
                            { card, point ->
                                JPopupMenu().apply {
                                    addTreeRailCardContextItem(
                                        this,
                                        project,
                                        card,
                                        hierarchy.files(hierarchy.root.path),
                                        content.tree,
                                        host.openOnCanvas,
                                        host.openOnWall,
                                        host.reviewDestinations(),
                                        host.summaryActions,
                                        point,
                                    )
                                }
                            }
                        },
                    toggleConnections = connectionIndex?.let { index -> { path -> links.toggleConnections(index::links, path) } },
                    openConnection =
                        project?.let { ownerProject ->
                            { from, to, site, point ->
                                val source = hierarchy.source(from)
                                val target = hierarchy.source(to)
                                if (source != null && target != null) {
                                    val pick = treeConnectionPick(source, target, site, host.reviewDestinations(), host.openOnWall)
                                    showContextPicker(ownerProject, pick, point.component, point)
                                }
                            }
                        },
                    toggleFocus =
                        connectionIndex?.let { index ->
                            {
                                path,
                                directory,
                                ->
                                links.toggleFocus(index::links, path, directory, hierarchy.files(path).map { it.path })
                            }
                        },
                    clearFocus = { links.clearFocus() },
                    toggleBriefs =
                        connectionIndex?.takeIf { links.canBrief }?.let { index ->
                            { path -> links.toggleBriefs(index::links, path) }
                        },
                    markViewed = markViewed,
                    railModeChanged = { mode ->
                        view.tree.railMode = mode
                        view.tree.selectedRailKey = null
                        refresh()
                    },
                    railLevelChanged = { level ->
                        view.tree.railLevel = level
                        refresh()
                    },
                    summaryLinkNavigator =
                        project?.let { ownerProject ->
                            { filePath ->
                                summaryTextNavigator(
                                    ownerProject,
                                    filePath,
                                    listOf(filePath),
                                    treeScopeFiles,
                                    diff,
                                ) { link, path, absolutePath ->
                                    captureReportLinkContextPick(
                                        ownerProject,
                                        link.kind,
                                        path,
                                        link.lines,
                                        treeContextSources,
                                        content.tree,
                                        host.reviewDestinations(),
                                        host.summaryActions,
                                        host.openOnWall,
                                        host.openOnCanvas,
                                        absolutePath,
                                    )
                                }
                            }
                        },
                    summaryLinkContext =
                        project?.let { ownerProject ->
                            { sourcePath, entryFiles ->
                                val nav =
                                    summaryTextNavigator(
                                        ownerProject,
                                        sourcePath,
                                        entryFiles,
                                        treeScopeFiles,
                                        diff,
                                    ) { link, path, absolutePath ->
                                        captureReportLinkContextPick(
                                            ownerProject,
                                            link.kind,
                                            path,
                                            link.lines,
                                            treeContextSources,
                                            content.tree,
                                            host.reviewDestinations(),
                                            host.summaryActions,
                                            host.openOnWall,
                                            host.openOnCanvas,
                                            absolutePath,
                                        )
                                    }
                                SummaryTextLinkContext(
                                    navigator = nav,
                                    captureSelectionPick =
                                        reviewSelectionPick(ownerProject, host.reviewDestinations, treeContextSources, host.openOnWall),
                                    fileItems = summaryFileItems ?: { _, _ -> emptyList() },
                                )
                            }
                        },
                    summaryFileMenuItems = summaryFileItems,
                ),
                project = project,
                connectionBriefing = links.connectionBriefing { BriefVersion.of(configuredPrompts()) },
                contextHost = host,
            ).apply {
                preferredSize = Dimension(width, chartsScaled(BOARD_HEIGHT))
                connectionSelection = links.connectionSelection
                briefs = links.briefs
            }
        currentBoard = board
        return board
    }

    /** Shows the coordinator's state on the current Tree board. */
    private val linkDisplay =
        object : TreeLinkDisplay {
            override fun showConnections(selection: TreeConnectionSelection?) {
                currentBoard?.connectionSelection = selection
            }

            override fun showFocus(selection: TreeFocusSelection?) {
                currentBoard?.focusSelection = selection
            }

            override fun showBriefs(briefs: TreeBriefs?) {
                currentBoard?.briefs = briefs
            }

            override fun drawn(path: String): Boolean = currentBoard?.board?.let { it.indexOf(path) >= 0 } ?: true

            override fun hideConnectionPreview() {
                currentBoard?.hideConnectionPreview()
            }
        }

    /**
     * Writes briefs with a model client created on first use, off the EDT,
     * from project-relative paths. Each action uses the prompts in effect when it starts.
     */
    private fun linkWriter(newBriefer: (Prompts) -> TreeBriefer): () -> TreeLinkWriter =
        {
            val prompts = configuredPrompts()
            object : TreeLinkWriter {
                override val version = BriefVersion.of(prompts)
                val briefer by lazy { newBriefer(prompts) }

                override suspend fun link(
                    from: String,
                    to: String,
                    site: TreeConnectionSite,
                ): String = withContext(Dispatchers.IO) { briefer.link(projectPath(from), projectPath(to), site) }

                override suspend fun occurrence(
                    from: String,
                    to: String,
                    site: TreeConnectionSite,
                    index: Int,
                ): String = withContext(Dispatchers.IO) { briefer.occurrence(projectPath(from), projectPath(to), site, index) }
            }
        }

    /** Runs a Summarize action under a cancellable background progress when there is a project. */
    private suspend fun briefProgress(
        title: String,
        run: suspend (report: (TreeBriefs) -> Unit) -> Unit,
    ) {
        val owner = project ?: return run {}
        withBackgroundProgress(owner, title) {
            withFractionProgress { report ->
                run { briefs ->
                    report(
                        "Summarized ${briefs.done} of ${briefs.total}",
                        if (briefs.total >
                            0
                        ) {
                            briefs.done.toDouble() / briefs.total
                        } else {
                            null
                        },
                    )
                }
            }
        }
    }

    /** Uses the ordinary review fill so other views receive the full summary, including its source references. */
    private suspend fun fileSummaryBrief(path: String): String? {
        val current = latestContent.value ?: return null
        current.summarySnapshot.fileTexts[path]?.let { return oneLineBrief(it) }
        val node = current.tree.scopeNode(path, SummaryKind.FILE) ?: return null
        val cancelFill =
            if (node.id in current.summarySnapshot.pendingIds) {
                null
            } else {
                val actions = host.summaryActions ?: return null
                if (!current.summarySnapshot.canGenerate || !actions.available(path, SummaryKind.FILE)) return null
                actions.generateOwned(path, SummaryKind.FILE)
            }
        val updated =
            try {
                latestContent.first {
                    it == null ||
                        it.revision != current.revision ||
                        node.id !in it.summarySnapshot.pendingIds ||
                        path in it.summarySnapshot.fileTexts
                }
            } catch (e: CancellationException) {
                cancelFill?.invoke()
                throw e
            }
        if (updated == null || updated.revision != current.revision) return null
        return updated.summarySnapshot.fileTexts[path]?.let { oneLineBrief(it) }
    }

    /** The project-relative path the model's file tools understand for a review [path]. */
    private fun projectPath(path: String): String {
        val absolute = latestContent.value?.connectionSources?.get(path)
        return if (project != null && !absolute.isNullOrBlank()) ProjectPaths.relative(project, absolute) else path
    }

    /** The review changed: hide the links and briefs shown for its former files. */
    fun resetSelections() {
        if (linksLazy.isInitialized()) links.reset() else currentBoard?.hideConnectionPreview()
    }

    private fun resetConnections() {
        connectionIndex?.cancel()
        connectionIndex = null
        resetSelections()
    }
}

private const val BOARD_HEIGHT = 680
