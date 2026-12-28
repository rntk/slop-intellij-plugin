package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.util.Disposer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.insight.agent.findPermittedFile
import dev.insight.canvas.openCanvasSession
import dev.insight.context.ContextSummaryActions
import dev.insight.model.PatchSource
import dev.insight.model.SummaryKind
import dev.insight.review.CanvasTabKey
import dev.insight.review.ContextSummaryRequest
import dev.insight.review.ContextSummaryVersion
import dev.insight.review.LineTrace
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummariesMode
import dev.insight.review.ReviewSummarySnapshot
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryNode
import dev.insight.review.resummaryRequest
import dev.insight.ui.CardChrome
import dev.insight.ui.notifyWorkbench
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Point
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent

/** Page operations and shared presentation supplied by the hosting canvas. */
internal data class SummariesCanvasActions(
    val open: (String) -> Unit,
    val openNode: (SummaryNode) -> Unit,
    val showNode: ((SummaryNode) -> Unit)?,
    val openLines: (SummaryNode, LineTrace) -> Unit,
    val toggleReviewed: (SummaryNode, Boolean) -> Unit,
    val replace: (CanvasTabKey, JPanel) -> Unit,
    val refresh: (CanvasTabKey) -> Unit = {},
    val rebuildPages: () -> Unit,
    val focus: (CanvasTabKey) -> Unit,
    val restyleReview: (CanvasTabKey) -> Unit,
    val refreshTopics: () -> Unit,
    val requestInstructions: (SummaryNode, Boolean, ResummaryDestination) -> String?,
    val reviewDestinations: () -> Map<dev.insight.context.ReviewDestination, () -> Unit> = { emptyMap() },
)

/** Summary and search cards, including each tab's reading, search, trace and version-selection state. */
internal class SummariesCanvasCards(
    private val vocabulary: ReviewVocabulary,
    private val reviewed: ReviewedFiles,
    private val sourceActions: SourceCanvasActions,
    private val summaryActions: SummaryCanvasActions,
    private val summarySession: CanvasSummarySession,
    private val actions: SummariesCanvasActions,
    private val project: Project? = null,
    /** Supplies the Diff mode; without one it shows the outline. */
    private val extension: CanvasExtension? = null,
) : Disposable {
    val summariesView = ChangeSummariesViewState(reviewed = reviewed).apply { mode = ReviewSummariesMode.SPLIT }
    private var summaries: SummariesCard? = null
    private val currentCards = mutableMapOf<CanvasTabKey, JPanel>()
    private val zoom = 1.0
    private val summaryGenerationRunning get() = summarySession.running
    private val open get() = actions.open
    private val openSummaryNode get() = actions.openNode
    private val showSummaryNode get() = actions.showNode
    private val openSummaryLines get() = actions.openLines

    /**
     * The summaries tab, or a search tab over the same summaries: its own view and searches, reading position and search
     * field.
     */
    private inner class SummariesTab(
        val key: CanvasTabKey,
        val view: ChangeSummariesViewState,
        val search: Boolean = false,
    ) {
        val review = SummaryReviewSession(reviewed)
        var scroll = 0

        /** Where the Document camera is, kept across rebuilds of this tab. */
        val camera = CameraMemory()

        /** The sideways reading position of the split view's one-line summaries. */
        var scrollX = 0
        var treeScrollX = 0
        var treeWidth: Int? = null
        var showHierarchyDiffs = false
        var hierarchyPreviewPaths = emptyList<String>()
        var diffPanel: com.intellij.openapi.Disposable? = null
        var version: Int? = null
        var navigatePath = ""

        /** A path to unfold in the Tree view as soon as its panel is on the canvas; see [showInTree]. */
        var pendingNavigate: String? = null
        val trace =
            SummaryTraceSession(
                view,
                { reading(this) },
                openSummaryLines,
                update = { currentCards[key]?.let { updateCanvasTracePresentation(it, view) } },
                refresh = { refreshSummaries(this) },
            )

        /** One rebuild per pause in typing; [view] takes the text at once so a rebuild never reverts the field. */
        val searchRefresh = TypingDebounce { refreshSummaries(this) }

        /** Kept across rebuilds of the card, so typing never loses focus or caret. */
        val searchField =
            SearchTextField(false).apply {
                name = "summaries-search"
                textEditor.emptyText.text = "Filter summaries"
                textEditor.accessibleContext.accessibleName = "Filter summaries"
                toolTipText = "Hide summaries whose name, path or text does not match the typed words (fuzzy)"
                addDocumentListener(
                    object : DocumentAdapter() {
                        override fun textChanged(e: DocumentEvent) {
                            if (view.fuzzy == text) return
                            view.fuzzy = text
                            searchRefresh.changed(typing = textEditor.isFocusOwner)
                        }
                    },
                )
            }
    }

    private val splitSummaries = SummariesTab(CanvasTabKey.SummarySplit, summariesView)
    private val outlineSummaries =
        SummariesTab(
            CanvasTabKey.SummaryOutline,
            ChangeSummariesViewState(reviewed = reviewed).apply {
                mode = ReviewSummariesMode.OUTLINE
            },
        )
    private val explorerSummaries =
        SummariesTab(
            CanvasTabKey.SummaryExplorer,
            ChangeSummariesViewState(reviewed = reviewed).apply {
                mode = ReviewSummariesMode.EXPLORER
            },
        )
    private val treeSummaries =
        SummariesTab(
            CanvasTabKey.SummaryTree,
            ChangeSummariesViewState(reviewed = reviewed).apply {
                mode = ReviewSummariesMode.TREE
            },
        )
    private val diffSummaries =
        SummariesTab(
            CanvasTabKey.SummaryDiff,
            ChangeSummariesViewState(reviewed = reviewed).apply {
                mode = ReviewSummariesMode.DIFF
            },
        )
    private val hierarchySummaries =
        SummariesTab(
            CanvasTabKey.Hierarchy,
            ChangeSummariesViewState(reviewed = reviewed).apply {
                mode = ReviewSummariesMode.HIERARCHY
            },
        )
    private val documentSummaries =
        SummariesTab(
            CanvasTabKey.Document,
            ChangeSummariesViewState(reviewed = reviewed).apply {
                mode = ReviewSummariesMode.DOCUMENT
            },
        )
    private val fixedTabs =
        listOf(
            splitSummaries,
            outlineSummaries,
            explorerSummaries,
            treeSummaries,
            diffSummaries,
            hierarchySummaries,
            documentSummaries,
        )
    private val searchTabs = mutableListOf<SummariesTab>()
    private var searchTabCount = 0

    fun viewState(key: CanvasTabKey.SummaryPage): ChangeSummariesViewState? = fixedTabs.firstOrNull { it.key == key }?.view

    private fun summaryTabs() = fixedTabs.filter { it.key in summaries?.pages.orEmpty() } + searchTabs

    private fun summaryTab(key: CanvasTabKey) = summaryTabs().firstOrNull { it.key == key }

    private fun version(tab: SummariesTab) = summarySession.versions.firstOrNull { it.id == tab.version }

    private fun reading(tab: SummariesTab): ReviewSummaries? = version(tab)?.summaries ?: summaries?.reading

    private fun storedSummaries(tab: SummariesTab): ReviewSummaries? = version(tab)?.summaries ?: summaries?.summaries

    /**
     * The summary tree as a wide reading card, as an outline, as the folder hierarchy, or as a document with its folder rail;
     * mode changes, expanding, selecting and new summaries rebuild only this card, in place. A search tab shows the same
     * card with only the summaries its searches found related, and its queries as breadcrumbs.
     */
    private fun summariesCard(
        tab: SummariesTab,
        original: SummariesCard,
    ): JPanel {
        tab.diffPanel?.let(Disposer::dispose)
        tab.diffPanel = null
        val version = version(tab)
        val snapshot =
            if (version == null) {
                original.summarySnapshot.copy(summaries = original.reading)
            } else {
                ReviewSummarySnapshot(version.summaries, running = version.running, canGenerate = false)
            }
        val content = original.copy(summarySnapshot = snapshot)
        val summariesView = tab.view
        val summariesTrace = tab.trace
        val key = tab.key
        val tree = content.summaries.tree
        val entryActions =
            summaryActions.contextSummaryActions?.takeIf { version == null }?.let { actions ->
                fun isCurrent() = version(tab) == null && summaries?.summaries?.tree === tree
                ContextSummaryActions(
                    { path, kind -> isCurrent() && actions.available(path, kind) },
                    { path, kind -> isCurrent() && actions.generate(path, kind) },
                    matchesDiff = { file -> isCurrent() && actions.matchesDiff(file) },
                    summary = { path, kind -> if (isCurrent()) actions.summary(path, kind) else null },
                    rootSummary = { files -> if (isCurrent()) actions.rootSummary(files) else null },
                )
            }
        summariesView.update(tree)
        val hierarchy = summariesView.mode == ReviewSummariesMode.HIERARCHY
        val document = summariesView.mode == ReviewSummariesMode.DOCUMENT
        val explorer = summariesView.mode == ReviewSummariesMode.EXPLORER
        val splitMode = summariesView.mode == ReviewSummariesMode.SPLIT
        val diffMode = summariesView.mode == ReviewSummariesMode.DIFF
        if (explorer) summariesView.updateExplorer(content.summaries)
        val viewZoom = zoom
        // The Document brings its own zoom controls once it exists.
        val zoomSlot = JPanel(BorderLayout()).apply { isOpaque = false }
        val branchLevels = ChangeSummariesViewState.branchLevels(tree)
        val width =
            when {
                hierarchy -> cardWidth(HierarchyColumnsPanel.defaultWidth(branchLevels))
                document -> DocumentColumnsPanel.defaultWidth(ChangeSummaryDocumentPanel.railDepth(tree, summariesView))
                else -> cardWidth(SUMMARIES_WIDTH)
            }
        val compactControls = summariesView.mode != ReviewSummariesMode.TREE
        val header =
            JPanel(BorderLayout(scaled(8), 0)).apply {
                name = "summaries-controls"
                isOpaque = false
                border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(6, 12, 6, 8))
                val titleLabel =
                    JLabel(
                        when (key) {
                            is CanvasTabKey.SummaryPage -> title(key)
                            is CanvasTabKey.SummarySearch -> vocabulary.summariesTitle + " · Search"
                            else -> vocabulary.summariesTitle
                        },
                    ).apply {
                        font = scaledFont(JBFont.small())
                        foreground = UIUtil.getContextHelpForeground()
                        toolTipText = vocabulary.summariesTooltip
                        installReviewStatus(this, project, summariesStatus(content, vocabulary.noFiles))
                    }
                val summaries = content.summaries
                val toggles = mutableListOf<JComponent>()
                if (document) toggles += zoomSlot
                if (hierarchy) {
                    toggles +=
                        PillCheckBox(
                            if (vocabulary == ReviewVocabulary.CODE) "Show source" else "Show diffs",
                            "summaries-show-diffs",
                            "Show file previews beside the hierarchy",
                            tab.showHierarchyDiffs,
                        ).apply {
                            font = scaledFont(JBFont.small())
                            addActionListener {
                                tab.showHierarchyDiffs = isSelected
                                refreshSummaries(tab)
                            }
                        }
                }
                if (splitMode) {
                    toggles +=
                        PillCheckBox(
                            "Soft-wrap",
                            "summaries-soft-wrap",
                            "Wrap summaries to the available width and expand their tree rows to match",
                            summariesView.softWrap,
                        ).apply {
                            font = scaledFont(JBFont.small())
                            addActionListener {
                                summariesView.softWrap = isSelected
                                refreshSummaries(tab)
                            }
                        }
                    toggles +=
                        PillCheckBox(
                            "Directory summaries",
                            "summaries-show-directories",
                            "Show summaries for directories in addition to the top-level and file summaries",
                            summariesView.showDirectorySummaries,
                        ).apply {
                            font = scaledFont(JBFont.small())
                            addActionListener {
                                summariesView.showDirectorySummaries = isSelected
                                refreshSummaries(tab)
                            }
                        }
                }
                if (diffMode) {
                    toggles +=
                        PillCheckBox(
                            "Summaries",
                            "summaries-diff-summaries",
                            "Show the selected folder's summary and each file's summary above its diff; they stay in view while the diff scrolls",
                            summariesView.diffSummaries,
                        ).apply {
                            font = scaledFont(JBFont.small())
                            addActionListener {
                                summariesView.diffSummaries = isSelected
                                refreshSummaries(tab)
                            }
                        }
                } else {
                    toggles +=
                        PillCheckBox(
                            "Tags cloud",
                            "summaries-tags-cloud",
                            "Size summary words by their importance in the child summaries or file source",
                            summariesView.tagsCloud,
                        ).apply {
                            font = scaledFont(JBFont.small())
                            addActionListener {
                                summariesView.tagsCloud = isSelected
                                refreshSummaries(tab)
                            }
                        }
                }
                if (compactControls) toggles += unviewedToggle(tab)
                val views = mutableListOf<JComponent>()
                if (branchLevels > 0 &&
                    !explorer &&
                    summariesView.mode != ReviewSummariesMode.TREE
                ) {
                    views += summaryLevels(tab, tree, branchLevels)
                }
                val summarizeButton =
                    PillButton(
                        when {
                            version != null -> "Regenerate original"
                            summaries.total == 0 || summaries.count == 0 -> "Summarize"
                            summaries.complete -> "Regenerate"
                            else -> "Continue"
                        },
                        tooltip = if (summaries.complete) "Write every summary again (/summaries)" else vocabulary.summarizeTooltip,
                        primary = true,
                    ).apply {
                        font = scaledFont(JBFont.small())
                        isEnabled = content.canRun && summaries.total > 0 && !summaryGenerationRunning
                        addActionListener { summaryActions.summarize() }
                    }
                val closeButton =
                    if (key is CanvasTabKey.SummaryPage) {
                        val closeTitle = "Close ${title(key)}"
                        InplaceButton(IconButton(closeTitle, AllIcons.Actions.Close, AllIcons.Actions.CloseHovered)) {
                            summaryActions.removeSummaries(key)
                        }.apply {
                            cursor = Cursor.getDefaultCursor()
                            accessibleContext.accessibleName = closeTitle
                        }
                    } else {
                        InplaceButton(IconButton("Close search tab", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered)) {
                            closeSearchTab(tab)
                        }.apply {
                            name = "close-search-tab"
                            cursor = Cursor.getDefaultCursor()
                            accessibleContext.accessibleName = "Close search tab"
                        }
                    }
                if (compactControls) {
                    installReviewStatus(this, project, summariesStatus(content, vocabulary.noFiles))
                    val searchField = preparedSearchField(tab, width = 180)
                    val searchButtons = contextSearchButtons(tab, original)
                    val bar =
                        JPanel(WrapLayout(FlowLayout.LEFT, scaled(4), scaled(2))).apply {
                            isOpaque = false
                            var first = true

                            fun addCluster(items: List<JComponent>) {
                                if (items.isEmpty()) return
                                if (!first) add(ToolbarDivider())
                                items.forEach(::add)
                                first = false
                            }
                            addCluster(toggles)
                            addCluster(views)
                            addCluster(listOf(searchField))
                            addCluster(searchButtons)
                            addCluster(listOf(summarizeButton))
                        }
                    add(bar, BorderLayout.CENTER)
                    add(closeButton, BorderLayout.EAST)
                } else {
                    add(titleLabel, BorderLayout.CENTER)
                    add(pillToolbarRow(toggles, views, listOf(summarizeButton, closeButton)), BorderLayout.WEST)
                }
            }
        val panelActions =
            ChangeSummaryActions(
                contextProject = project,
                reviewDestinations = actions.reviewDestinations,
                contextSources = tree.nodes.mapNotNull { it.file }.distinctBy { it.path },
                toggle = { identity ->
                    summariesView.toggle(identity)
                    refreshSummaries(tab)
                },
                refresh = { refreshSummaries(tab) },
                select = { identity ->
                    summariesView.select(identity)
                    refreshSummaries(tab)
                },
                openFile = open,
                showDiffCard = sourceActions.showDiffCard,
                openNode = openSummaryNode,
                showNode = showSummaryNode,
                openWholeFile = summaryActions.openWholeFile,
                openDirectory =
                    summaryActions.openDirectoryDiff?.let { open ->
                        val files = tree.nodes.mapNotNull { (it.file as? PatchSource)?.let { file -> file.path to file } }.toMap()
                        val navigate: (SummaryNode) -> Unit = { node -> open(node.files.mapNotNull(files::get)) }
                        navigate
                    },
                openOnWall =
                    summaryActions.openOnWall?.let { open ->
                        val files = tree.nodes.mapNotNull { it.file }.associateBy { it.path }
                        val navigate: (SummaryNode) -> Unit = { node -> open(node.files.mapNotNull(files::get), wallTitle(node)) }
                        navigate
                    },
                openOnWallLabel = vocabulary.openOnWall,
                openOnWallTooltip = vocabulary.openOnWallTooltip,
                trace = summariesTrace::trace,
                searchSelection = summariesTrace::searchSelection,
                searchTab = { context: SummaryContext -> openSearchTab(tab, context) },
                follow = summariesTrace::searchContext,
                toChat = summaryActions.chatNode?.let { chat -> { node -> chat(node, content.summaries) } },
                inspect =
                    project?.let { project ->
                        val sources = tree.nodes.mapNotNull { it.file }.associateBy { it.path }
                        val inspect: (SummaryNode) -> Unit = { node ->
                            inspectReviewFiles(
                                project,
                                if (node.kind ==
                                    SummaryKind.ROOT
                                ) {
                                    vocabulary.rootName
                                } else {
                                    node.path
                                },
                                node.files.mapNotNull(sources::get),
                            )
                        }
                        inspect
                    },
                openOnCanvas =
                    summaryActions.openOnCanvas ?: project?.let { project ->
                        val open: (SummaryNode) -> Unit = { node ->
                            val path = node.file?.absolutePath?.replace('\\', '/')
                            val file = path?.let { findPermittedFile(project, it) }
                            if (file != null && file.isValid && !file.isDirectory) {
                                openCanvasSession(project, file, node.lines?.first)
                            } else {
                                notifyWorkbench(
                                    project,
                                    "Open on canvas",
                                    "This file is not in the working tree, so it cannot be opened on a canvas.",
                                )
                            }
                        }
                        open
                    },
                resummarize =
                    { node: SummaryNode, recursive: Boolean -> resummarize(tab, node, recursive) }.takeIf {
                        summaryActions.contextSummaries !=
                            null
                    },
                resummaryEnabled = content.canRun && !summaryGenerationRunning,
                fillEntry = { node -> entryActions?.let { fillEntry(content, node, it) } },
                contextSummaryActions = entryActions,
                review = tab.review.presentation(content.summaries, actions.toggleReviewed),
                summaryTree = tree,
            )
        // A word's To file and To directory targets offer the Context picker too.
        if (project != null) summariesView.pickNode = panelActions::pickNode
        val inner = width - scaled(2 * PADDING + 4) - scaled(16)
        val split =
            if (splitMode) {
                ChangeSummarySplitPanel(content, summariesView, zoom, panelActions, vocabulary, project, extension)
            } else {
                null
            }
        val diff =
            if (diffMode) {
                extension
                    ?.summaryDiffView(
                        content,
                        summariesView,
                        zoom,
                        panelActions,
                    )?.also { tab.diffPanel = it }
            } else {
                null
            }
        val card =
            JPanel(BorderLayout()).apply {
                background = UIUtil.getListBackground()
                border = cardBorder(false)
            }
        currentCards[key] = card
        card.add(
            JPanel(BorderLayout()).apply {
                isOpaque = false
                add(header, BorderLayout.NORTH)
                add(
                    JPanel(VerticalLayout(0)).apply {
                        isOpaque = false
                        if (!compactControls) {
                            add(summaryVersionRow(tab, original))
                        } else if (summarySession.versions.isNotEmpty() || version != null) {
                            add(
                                pillToolbarRow(versionControls(tab, original)).apply {
                                    border = JBUI.Borders.empty(4, 12)
                                },
                            )
                        }
                        if (tab.search) add(searchRow(tab))
                        if (explorer) add(summaryExplorerNavigation(tab, tree, panelActions))
                        if (split != null) {
                            add(
                                JLabel(
                                    summariesStatus(content, vocabulary.noFiles) +
                                        " · Click a summary to read it. Double-click to ${if (vocabulary == ReviewVocabulary.DIFF) "open the diff" else "open the file"}. Drag the divider to resize.",
                                ).apply {
                                    font = scaledFont(JBFont.small())
                                    foreground = UIUtil.getContextHelpForeground()
                                    border = JBUI.Borders.empty(6, PADDING)
                                },
                            )
                        }
                    },
                    BorderLayout.SOUTH,
                )
            },
            BorderLayout.NORTH,
        )
        if (diff != null) {
            card.add(diff.withTree(width, scaled(MAX_SUMMARIES_HEIGHT), tab.treeWidth) { tab.treeWidth = it }, BorderLayout.CENTER)
            return card
        }
        val linkTree =
            if (summariesView.mode == ReviewSummariesMode.TREE) {
                ChangeSummaryTreePanel(content, summariesView, zoom, panelActions, project, vocabulary).also { tab.diffPanel = it }
            } else {
                null
            }
        if (linkTree != null) {
            // Share the existing controls row; the path field takes the remaining header width.
            header.remove((header.layout as BorderLayout).getLayoutComponent(BorderLayout.CENTER))
            header.add(
                linkTree.navigationControls(
                    JBTextField(tab.navigatePath).apply {
                        this.document.addDocumentListener(
                            object : DocumentAdapter() {
                                override fun textChanged(e: DocumentEvent) {
                                    tab.navigatePath = text
                                }
                            },
                        )
                    },
                    scaledFont(JBFont.small()),
                ),
                BorderLayout.CENTER,
            )
            tab.pendingNavigate?.let { path ->
                // The panel needs its parent to scroll; a rebuild before then leaves the request to the next panel.
                SwingUtilities.invokeLater {
                    if (tab.diffPanel === linkTree && tab.pendingNavigate == path) {
                        tab.pendingNavigate = null
                        linkTree.navigate(path, false)
                    }
                }
            }
        }
        if (document && linkTree == null && split == null) {
            val panel = ChangeSummaryDocumentPanel(content, summariesView, panelActions, vocabulary, project, tab.camera)
            zoomSlot.add(panel.controls())
            // A jump to a traced summary focuses it once the document has a size.
            summariesView.reveal?.let { target ->
                summariesView.reveal = null
                panel.reveal(target)
            }
            card.putClientProperty(FILLS_VIEWPORT, true)
            card.add(
                cameraReadingArea(panel, panel.preferredDocumentSize(), scaled(MAX_TOPICS_HEIGHT)),
                BorderLayout.CENTER,
            )
            return card
        }
        if (hierarchy) card.putClientProperty(FILLS_VIEWPORT, true)
        val body =
            if (linkTree != null) {
                linkTree
            } else if (split != null) {
                split.summariesColumn
            } else {
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(10, PADDING, 12, PADDING)
                    add(
                        when {
                            hierarchy -> ChangeSummaryHierarchyPanel(content, summariesView, inner, viewZoom, panelActions, vocabulary)
                            else ->
                                ChangeSummariesPanel(
                                    content,
                                    summariesView,
                                    inner,
                                    zoom,
                                    panelActions,
                                    vocabulary,
                                    browse =
                                        if (explorer) {
                                            { identity ->
                                                summariesView.browse(identity, tree)
                                                tab.scroll = 0
                                                tab.scrollX = 0
                                                refreshSummaries(tab)
                                            }
                                        } else {
                                            null
                                        },
                                    back =
                                        if (explorer && summariesView.explorerBreadcrumbs(tree).isNotEmpty()) {
                                            {
                                                summariesView.explorerBack()
                                                tab.scroll = 0
                                                tab.scrollX = 0
                                                refreshSummaries(tab)
                                            }
                                        } else {
                                            null
                                        },
                                )
                        },
                        BorderLayout.CENTER,
                    )
                }
            }
        val maxBody = scaled(if (document) MAX_TOPICS_HEIGHT else MAX_SUMMARIES_HEIGHT)
        val bodyScroll =
            object : JBScrollPane(body) {
                private var pendingPosition: Point? = Point(tab.scrollX, tab.scroll)

                override fun getPreferredSize(): Dimension =
                    if (split != null && summariesView.softWrap) {
                        Dimension(width, minOf(body.preferredSize.height + horizontalScrollBar.preferredSize.height, maxBody))
                    } else {
                        super.getPreferredSize()
                    }

                override fun doLayout() {
                    super.doLayout()
                    val position = pendingPosition ?: return
                    val extent = viewport.extentSize
                    if (extent.width <= 0 || extent.height <= 0) return
                    viewport.doLayout()
                    val size = viewport.viewSize
                    viewport.viewPosition =
                        Point(
                            position.x.coerceIn(0, (size.width - extent.width).coerceAtLeast(0)),
                            position.y.coerceIn(0, (size.height - extent.height).coerceAtLeast(0)),
                        )
                    pendingPosition = null
                    if (currentCards[key] === card) {
                        tab.scrollX = viewport.viewPosition.x
                        tab.scroll = viewport.viewPosition.y
                    }
                }

                init {
                    viewport.addChangeListener {
                        if (currentCards[key] === card && pendingPosition == null) {
                            tab.scrollX = viewport.viewPosition.x
                            tab.scroll = viewport.viewPosition.y
                        }
                    }
                }
            }.apply {
                border = null
                isOpaque = false
                viewport.isOpaque = false
                if (split != null) {
                    // One-line summaries usually outgrow the viewport; keep the sideways reading position across folding.
                    horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_ALWAYS
                }
                // A deep hierarchy or document rail may scroll sideways; leave room for that scroll bar.
                val sideways =
                    if (split != null ||
                        (hierarchy || document) &&
                        body.preferredSize.width > width
                    ) {
                        horizontalScrollBar.preferredSize.height
                    } else {
                        0
                    }
                if (!hierarchy && !document && split == null) horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
                preferredSize = Dimension(width, minOf(body.preferredSize.height + sideways, maxBody))
                verticalScrollBar.unitIncrement = scaled(16)
                horizontalScrollBar.unitIncrement = scaled(16)
                SwingUtilities.invokeLater {
                    if (currentCards[key] !== card) return@invokeLater
                    // A jump to a traced summary scrolls its row into view once the rebuilt card is laid out.
                    val target = summariesView.reveal ?: return@invokeLater
                    summariesView.reveal = null
                    card.validate()
                    revealCanvasTrace(body, target)
                }
            }
        val hierarchyPanel = if (tab.showHierarchyDiffs) findHierarchyPanel(body) else null
        val hierarchyReading =
            hierarchyPanel?.let {
                HierarchyPreviewPanel(
                    it,
                    bodyScroll,
                    project,
                    tab.hierarchyPreviewPaths,
                    { paths -> tab.hierarchyPreviewPaths = paths },
                    contextHost = panelActions.contextHost(),
                ).also { preview -> tab.diffPanel = preview }
            }
        val readingArea =
            hierarchyReading ?: if (split != null) {
                split.withTree(
                    bodyScroll,
                    width,
                    tab.treeWidth,
                    tab.treeScrollX,
                    rememberTreeWidth = { tab.treeWidth = it },
                    rememberTreeScrollX = { tab.treeScrollX = it },
                )
            } else {
                bodyScroll
            }
        card.add(readingArea, BorderLayout.CENTER)
        return card
    }

    private fun unviewedToggle(tab: SummariesTab): JCheckBox =
        PillCheckBox(
            "Show only unviewed",
            "summaries-show-only-unviewed",
            "Show only unviewed files and their folders",
            tab.view.showOnlyUnviewed,
        ).apply {
            font = scaledFont(JBFont.small())
            addActionListener {
                tab.view.showOnlyUnviewed = isSelected
                refreshSummaries(tab)
            }
        }

    private fun preparedSearchField(
        tab: SummariesTab,
        width: Int,
    ): SearchTextField =
        tab.searchField.apply {
            preferredSize = Dimension(scaled(width), preferredSize.height)
            if (text != tab.view.fuzzy) text = tab.view.fuzzy
        }

    private fun contextSearchButtons(
        tab: SummariesTab,
        content: SummariesCard,
    ): List<JComponent> {
        val request = contextSummaryRequest(tab)
        return listOf(
            PillButton(
                "Resummarize with context",
                "resummarize-with-context",
                request?.let { "Rewrite only related summaries in the context of “${it.query}”, keeping a separate version" }
                    ?: "Search related summaries to choose a query and the summaries to rewrite",
            ).apply {
                font = scaledFont(JBFont.small())
                isEnabled = summaryActions.contextSummaries != null &&
                    content.canRun &&
                    request != null &&
                    !summaryGenerationRunning
                addActionListener { startContextSummaries(tab) }
            },
            PillButton(
                "Cancel search",
                "summaries-cancel-search",
                "Cancel the current search and clear highlights, selected words and all filters in this tab",
            ).apply {
                font = scaledFont(JBFont.small())
                addActionListener { cancelSearch(tab) }
            },
        )
    }

    private fun summaryVersionRow(
        tab: SummariesTab,
        content: SummariesCard,
        includeVersions: Boolean = true,
        includeUnviewed: Boolean = true,
    ): JComponent {
        // Versions are rare; their controls appear only once one exists or this tab reads one.
        val versions =
            if (includeVersions && (summarySession.versions.isNotEmpty() || version(tab) != null)) {
                versionControls(tab, content)
            } else {
                emptyList()
            }
        val search = mutableListOf<JComponent>()
        search += preparedSearchField(tab, width = 260)
        if (includeUnviewed) search += unviewedToggle(tab)
        val buttons = contextSearchButtons(tab, content)
        return pillToolbarRow(versions, search, buttons).apply {
            border = if (includeVersions) JBUI.Borders.empty(4, 12) else JBUI.Borders.empty()
        }
    }

    private fun versionControls(
        tab: SummariesTab,
        content: SummariesCard,
    ): List<JComponent> {
        val controls = mutableListOf<JComponent>()
        controls +=
            PillComboBox<Any>(listOf<Any>("Original") + summarySession.versions, name = "summaries-version", prefix = "Version").apply {
                font = scaledFont(JBFont.small())
                selectedItem = version(tab) ?: "Original"
                val selected = version(tab)
                toolTipText = selected?.request?.query ?: "The ordinary summaries, without query context"
                preferredSize = Dimension(scaled(250), preferredSize.height)
                addActionListener {
                    tab.trace.stop()
                    tab.version = (selectedItem as? ContextSummaryVersion)?.id
                    reading(tab)?.let { tab.trace.retain(it) }
                    refreshSummaries(tab)
                }
            }
        controls +=
            PillButton("Delete version", "delete-summary-version").apply {
                font = scaledFont(JBFont.small())
                isEnabled = version(tab) != null || summaryActions.deleteOriginalSummaries != null && content.summaries.count > 0
                addActionListener {
                    val selected = version(tab)
                    if (selected == null) {
                        summaryActions.deleteOriginalSummaries?.invoke()
                    } else {
                        summarySession.delete(selected)
                        summaryTabs().filter { it.version == selected.id }.forEach {
                            it.trace.stop()
                            it.version = null
                            reading(it)?.let(it.trace::retain)
                        }
                    }
                    summaryTabs().forEach { refreshSummaries(it) }
                    actions.refreshTopics()
                }
            }
        version(tab)?.let { selected ->
            val count = selected.request.nodeIds.count { selected.summaries.text(it) != null }
            controls +=
                JLabel(
                    selected.error ?: if (selected.running) {
                        "Resummarizing… $count of ${selected.request.nodeIds.size} summaries"
                    } else {
                        "$count of ${selected.request.nodeIds.size} summaries rewritten"
                    },
                ).apply {
                    name = "summary-version-status"
                    font = scaledFont(JBFont.small())
                    foreground = UIUtil.getContextHelpForeground()
                    toolTipText = text
                }
        }
        return controls
    }

    /** Page navigation stays above the scrolling summaries, independently of search breadcrumbs. */
    private fun summaryExplorerNavigation(
        tab: SummariesTab,
        tree: ReviewSummaryTree,
        entryActions: ChangeSummaryActions,
    ): JComponent =
        JPanel(BorderLayout(scaled(8), 0)).apply {
            name = "summary-explorer-navigation"
            isOpaque = false
            border = JBUI.Borders.empty(6, PADDING)
            val path = tab.view.explorerBreadcrumbs(tree)

            fun refresh() {
                tab.scroll = 0
                tab.scrollX = 0
                refreshSummaries(tab)
            }
            add(
                JButton("Back", AllIcons.Actions.Back).apply {
                    name = "summary-explorer-back"
                    font = scaledFont(JBFont.small())
                    isEnabled = path.isNotEmpty()
                    addActionListener {
                        tab.view.explorerBack()
                        refresh()
                    }
                },
                BorderLayout.WEST,
            )
            val crumbs =
                JPanel(FlowLayout(FlowLayout.LEFT, scaled(4), 0)).apply {
                    isOpaque = false

                    fun crumb(
                        title: String,
                        identity: String?,
                        current: Boolean,
                    ) {
                        add(
                            ActionLink(title) {
                                tab.view.browse(identity, tree)
                                refresh()
                            }.apply {
                                name = "summary-explorer-crumb:${identity ?: "overview"}"
                                font = scaledFont(JBFont.small())
                                isEnabled = !current
                                toolTipText = identity?.let { id -> path.firstOrNull { it.identity == id }?.location }
                                // A crumb names a folder or topic: right-click it for the entry's Context picker and actions.
                                (identity?.let(tree::byIdentity) ?: tree.root).let { node -> entryActions.installEntryMenu(this, node) }
                            },
                        )
                    }
                    // The overview is the root's page, so the root never repeats as a crumb of its own.
                    val pages = path.filter { it.kind != SummaryKind.ROOT }
                    crumb("Overview", null, pages.isEmpty())
                    pages.forEachIndexed { index, node ->
                        add(JLabel("›").apply { foreground = UIUtil.getContextHelpForeground() })
                        crumb(tree.shownLabel(node), node.identity, index == pages.lastIndex)
                    }
                }
            add(
                JBScrollPane(crumbs).apply {
                    border = null
                    isOpaque = false
                    viewport.isOpaque = false
                    verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER
                    horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
                    preferredSize = Dimension(1, crumbs.preferredSize.height + horizontalScrollBar.preferredSize.height)
                },
                BorderLayout.CENTER,
            )
        }

    private val canStartVersion get() =
        summaryActions.contextSummaries != null && summaries?.canRun == true && !summaryGenerationRunning

    private fun resummarize(
        tab: SummariesTab,
        node: SummaryNode,
        recursive: Boolean,
    ) {
        if (!canStartVersion) return
        val current = storedSummaries(tab) ?: return
        val selected = tab.version
        // Resolve the clicked entry in the tree the request is built from, not the tree that rendered the card.
        val target = current.tree.byIdentity(node.identity) ?: return
        val instructions = actions.requestInstructions(target, recursive, ResummaryDestination.VERSION) ?: return
        // The dialog is modal; a refresh, version switch or another run may have replaced the summaries meanwhile.
        if (tab.version != selected || storedSummaries(tab) !== current || !canStartVersion) return
        startVersion(tab, current, resummaryRequest(current, target, recursive, instructions))
    }

    private fun fillEntry(
        card: SummariesCard,
        node: SummaryNode,
        actions: ContextSummaryActions,
    ): SummaryEntryFill? = summaryEntryFill(card.summarySnapshot, node, actions)

    private fun startContextSummaries(tab: SummariesTab) {
        val current = storedSummaries(tab) ?: return
        val request = contextSummaryRequest(tab) ?: return
        if (summaries?.canRun != true) return
        startVersion(tab, current, request)
    }

    /** Launches [request] from [current], the snapshot its node IDs were derived from. */
    private fun startVersion(
        tab: SummariesTab,
        current: ReviewSummaries,
        request: ContextSummaryRequest,
    ) = summarySession.startVersion(current, request) { version ->
        tab.trace.stop()
        tab.version = version.id
    }

    private fun contextSummaryRequest(tab: SummariesTab): ContextSummaryRequest? =
        reading(tab)?.let(tab.view::resummaryRequest) ?: version(tab)?.request?.takeIf { it.nodeIds.isNotEmpty() }

    /**
     * A search tab's queries as breadcrumbs, each going back to the summaries left after it. The typed filter stays out
     * of the breadcrumbs: the search field itself shows it.
     */
    private fun searchRow(tab: SummariesTab): JComponent =
        JPanel(BorderLayout(scaled(8), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(4, 12, 4, 8))
            add(
                JPanel(FlowLayout(FlowLayout.LEFT, scaled(4), 0)).apply {
                    name = "summaries-breadcrumbs"
                    isOpaque = false
                    if (!tab.search) return@apply
                    val crumbs = tab.view.crumbs

                    fun separator() =
                        add(
                            JLabel("›").apply {
                                font = scaledFont(JBFont.small())
                                foreground = UIUtil.getContextHelpForeground()
                            },
                        )

                    fun crumb(
                        text: String,
                        index: Int,
                        current: Boolean,
                        tooltip: String,
                    ) = add(
                        if (current) {
                            JLabel(text).apply { font = scaledFont(JBFont.small().asBold()) }
                        } else {
                            ActionLink(text) { backTo(tab, index) }.apply { font = scaledFont(JBFont.small()) }
                        },
                    ).also {
                        it.name = "summaries-crumb:$index"
                        (it as JComponent).toolTipText = tooltip
                    }
                    crumb("Summaries", 0, crumbs.isEmpty(), "Every summary")
                    crumbs.forEachIndexed { index, it ->
                        separator()
                        crumb("“${it.query}”", index + 1, index == crumbs.lastIndex, "Summaries related to “${it.query}”")
                    }
                },
                BorderLayout.CENTER,
            )
        }

    private fun cancelSearch(tab: SummariesTab) {
        tab.trace.clear()
        tab.view.clearSearch()
        tab.searchField.text = ""
        refreshSummaries(tab)
    }

    /** Opens a search tab that starts from [from]'s view and searches, and searches [context] there. */
    private fun openSearchTab(
        from: SummariesTab,
        context: SummaryContext,
    ) {
        val content = summaries ?: return
        val tab = SummariesTab(CanvasTabKey.SummarySearch(++searchTabCount), from.view.fork(), search = true)
        tab.version = from.version
        searchTabs += tab
        tab.view.update(content.summaries.tree)
        // Searching first lets the new card show the running query.
        tab.trace.searchContext(context)
        actions.rebuildPages()
        actions.focus(tab.key)
    }

    private fun closeSearchTab(tab: SummariesTab) {
        tab.diffPanel?.let(Disposer::dispose)
        tab.diffPanel = null
        tab.trace.stop()
        tab.review.stop()
        searchTabs -= tab
        currentCards.remove(tab.key)
        actions.rebuildPages()
    }

    /** Goes back to the summaries left after the first [count] searches of a search tab; zero shows every summary. */
    private fun backTo(
        tab: SummariesTab,
        count: Int,
    ) {
        tab.trace.clear()
        tab.view.backTo(count)
        refreshSummaries(tab)
    }

    /** Reads the summaries in the Tree view with the route to [path] unfolded, once the tree is on the canvas. */
    fun showInTree(path: String) {
        val tab = treeSummaries
        tab.scroll = 0
        tab.scrollX = 0
        tab.navigatePath = path
        tab.pendingNavigate = path
        refreshSummaries(tab)
    }

    /** Open folders through the picked 1-based level and fold deeper folders. */
    private fun summaryLevels(
        tab: SummariesTab,
        tree: ReviewSummaryTree,
        levels: Int,
    ): JComponent {
        val summariesView = tab.view
        return PillComboBox((1..levels).toList(), name = "summary-level-selector", prefix = "Level").apply {
            font = scaledFont(JBFont.small())
            accessibleContext.accessibleName = "Level"
            selectedItem = (summariesView.shownLevel(tree) ?: summariesView.selectedLevel).coerceIn(1, levels)
            toolTipText = "Unfold folders through this level (root is level 1) and fold deeper folders"
            addActionListener {
                summariesView.selectLevel(selectedItem as Int, tree)
                refreshSummaries(tab)
            }
        }
    }

    fun update(content: SummariesCard?) {
        val previousTabs = summaryTabs()
        summaries = content
        if (content == null) searchTabs.clear()
        (previousTabs - summaryTabs().toSet()).forEach {
            disposeTab(it)
            currentCards.remove(it.key)
        }
        if (content == null) {
            summarySession.stopVersions()
        } else {
            summarySession.retain(content.summaries.tree)
            summaryTabs().forEach {
                it.view.update(content.summaries.tree)
                if (it.view.tracing != null) it.trace.retain(reading(it)!!)
            }
        }
    }

    fun buildCards(): List<Pair<CanvasTabKey, JPanel>> =
        summaries
            ?.let { content ->
                summaryTabs().map { it.key to summariesCard(it, content) }
            }.orEmpty()

    fun tabKeys(): List<CanvasTabKey> = summaryTabs().map { it.key }

    fun card(key: CanvasTabKey): JPanel? = summaryTab(key)?.let { tab -> summaries?.let { summariesCard(tab, it) } }

    fun scrollTo(
        key: CanvasTabKey,
        y: Int,
    ) {
        summaryTab(key)?.scroll = y
    }

    fun refreshAll() {
        summaryTabs().forEach { refreshSummaries(it) }
    }

    fun rebuildAndReplace(key: CanvasTabKey) {
        val tab = summaryTab(key) ?: return
        val content = summaries ?: return
        val typing = tab.searchField.textEditor.isFocusOwner
        actions.replace(tab.key, summariesCard(tab, content))
        if (typing) tab.searchField.textEditor.requestFocusInWindow()
    }

    fun generationChanged(version: ContextSummaryVersion?) {
        if (version == null) {
            refreshAll()
        } else {
            summaryTabs().filter { it.version == version.id }.forEach {
                it.trace.retain(version.summaries)
                refreshSummaries(it)
            }
        }
    }

    fun syncReview() {
        summaryTabs().forEach { tab ->
            summaries?.summaries?.let(tab.review::sync)
            if (tab.view.showOnlyUnviewed) {
                refreshSummaries(tab)
            } else {
                actions.restyleReview(tab.key)
            }
        }
    }

    fun title(key: CanvasTabKey): String =
        when (key) {
            CanvasTabKey.SummarySplit -> "Split"
            CanvasTabKey.SummaryOutline -> "Outline"
            CanvasTabKey.SummaryExplorer -> "Explorer"
            CanvasTabKey.SummaryTree -> "Tree"
            CanvasTabKey.SummaryDiff -> "Diff"
            CanvasTabKey.Hierarchy -> "Hierarchy"
            CanvasTabKey.Document -> "Document"
            else ->
                summaryTab(key)?.let(::searchPath)?.lastOrNull()?.let {
                    "Search · " + if (it.length > 32) it.take(31) + "…" else it
                } ?: "Search"
        }

    fun tooltip(key: CanvasTabKey): String? =
        summaryTab(key)?.takeIf { it.search }?.let { tab ->
            (listOf("Summaries") + searchPath(tab).map { "“$it”" }).joinToString(" › ")
        }

    private fun searchPath(tab: SummariesTab): List<String> = tab.view.crumbs.map { it.query }

    private fun refreshSummaries(tab: SummariesTab) {
        actions.refresh(tab.key)
    }

    private fun disposeTab(tab: SummariesTab) {
        tab.searchRefresh.stop()
        tab.diffPanel?.let(Disposer::dispose)
        tab.diffPanel = null
        tab.trace.stop()
        tab.review.stop()
    }

    override fun dispose() {
        summaryTabs().forEach(::disposeTab)
        currentCards.clear()
    }

    private fun cardWidth(default: Int) = scaled(default)

    private fun cardBorder(highlighted: Boolean) = CardChrome.cardBorder(focused = highlighted)

    private fun scaled(value: Int) = zoomScaled(value, zoom)

    private fun scaledFont(font: java.awt.Font) = font.zoomed(zoom)

    private companion object {
        const val PADDING = 12
        const val SUMMARIES_WIDTH = 840
        const val MAX_SUMMARIES_HEIGHT = 820
        const val MAX_TOPICS_HEIGHT = 900
    }
}
