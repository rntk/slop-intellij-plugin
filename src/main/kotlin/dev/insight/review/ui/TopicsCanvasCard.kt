package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.codereview.DeepTopicSource
import dev.insight.codereview.DeepTopicTexts
import dev.insight.context.prepareContextPicker
import dev.insight.review.LineTrace
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummarySnapshot
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryNode
import dev.insight.review.TopicOutline
import dev.insight.review.topicRadar
import dev.insight.ui.CardChrome
import dev.insight.ui.uiCoroutineScope
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Point
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JViewport
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.text.JTextComponent

internal data class TopicsCanvasActions(
    val openFile: (String) -> Unit,
    val openNode: (SummaryNode) -> Unit,
    val showNode: ((SummaryNode) -> Unit)?,
    val openLines: (SummaryNode, LineTrace) -> Unit,
    val toggleReviewed: (SummaryNode, Boolean) -> Unit,
    val refresh: () -> Unit,
)

internal data class TopicsCardLabels(
    val title: String,
    val tooltip: String,
    val singular: String = "topic",
    val plural: String = "topics",
    val closeText: String = "Remove change topics",
    /** Entries of the card, such as "file" or "site"; summaries and source previews are offered only for files. */
    val entry: String = "file",
    val entries: String = "files",
    /** Whether the card offers Fill summaries for its topics; on by default for files. */
    val fillSummaries: Boolean = entry == "file",
) {
    val forFiles: Boolean get() = entry == "file"
}

/** Topics presentation and the search, trace and reading state retained across card rebuilds. */
internal class TopicsCanvasCard(
    private val vocabulary: ReviewVocabulary,
    reviewed: ReviewedFiles,
    private val sourceActions: SourceCanvasActions,
    private val summaryActions: SummaryCanvasActions,
    private val topicActions: TopicCanvasActions,
    private val canvasActions: TopicsCanvasActions,
    private val project: Project? = null,
    private val labels: TopicsCardLabels = TopicsCardLabels(vocabulary.topicsTitle, vocabulary.topicsTooltip),
    private val stickHeadersToBodyViewport: Boolean = false,
    /** Where the Context picker can carry a pick in the hosting review, such as the review's other views. */
    private val reviewDestinations: () -> Map<dev.insight.context.ReviewDestination, () -> Unit> = { emptyMap() },
    private val fixedMode: ChangeTopicsMode? = null,
) : Disposable {
    val view =
        ChangeTopicsViewState(vocabulary.foldLargeTopics, reviewed).apply {
            fixedMode?.let { mode = it }
        }
    private var scrollPosition = Point()

    /** Where the Document camera is, kept across rebuilds of this card when no host keeps it. */
    private val cameraMemory = CameraMemory()
    var scroll: Int
        get() = scrollPosition.y
        set(value) {
            scrollPosition = Point(scrollPosition.x, value)
        }

    fun rememberScroll(position: Point) {
        scrollPosition = Point(position)
    }

    private var content: TopicsCard? = null
    private var hierarchyPreview: HierarchyPreviewPanel? = null
    private var showHierarchyDiffs = false
    private var hierarchyPreviewPaths = emptyList<String>()

    /** The Tree view's folds, zoom and opened files, kept across rebuilds; the shown tree is disposed with each card. */
    internal val treeView = ChangeSummariesViewState(reviewed)
    private var treePanel: ChangeSummaryTreePanel? = null
    private var treeNavigatePath = ""
    private var currentCard: JPanel? = null
    private val review = SummaryReviewSession(reviewed)
    private val trace =
        SummaryTraceSession(
            view,
            { content?.reading },
            canvasActions.openLines,
            update = { currentCard?.let { updateCanvasTracePresentation(it, view) } },
            refresh = canvasActions.refresh,
        )
    private val syntaxHighlights = SourceSyntaxHighlights(project)

    /** The file texts of the deep topics document, released when another view or no content is shown. */
    private var sourceTexts = DeepTopicTexts()
    private var sourceLoad: Job? = null
    private val scope = lazy { uiCoroutineScope(project) }

    private fun releaseSourceTexts() {
        sourceLoad?.cancel()
        sourceLoad = null
        // A cancelled load can still finish the file it is reading, into the old instance.
        sourceTexts = DeepTopicTexts()
    }

    /**
     * Reads the texts of [missing] in the background, then rebuilds [card] if it is still shown. A rebuild meanwhile cancels
     * this and reads only what is left, so frequent rebuilds cannot keep a large scope from loading.
     */
    private fun loadSourceTexts(
        missing: List<DeepTopicSource>,
        card: JPanel,
    ) {
        val texts = sourceTexts
        sourceLoad =
            scope.value.launch(ModalityState.current().asContextElement()) {
                withContext(Dispatchers.IO) {
                    for (atom in missing) {
                        ensureActive()
                        texts.load(atom)
                    }
                }
                if (currentCard === card) refresh()
            }
    }

    /** One rebuild per pause in typing; the view takes the text at once so a rebuild never reverts a field. */
    private val searchRefresh = TypingDebounce { refresh() }

    /** Search fields stay alive across rebuilds so typing keeps its focus and caret. */
    private val topicSearchField =
        searchField(
            "topics-topic-search",
            "Filter ${labels.plural}",
            "Hide ${labels.entries} whose ${labels.singular} does not match the typed words (fuzzy)",
            { view.topicFilter },
        ) {
            view.topicFilter =
                it
        }
    private val topicSummarySearchField =
        searchField(
            "topics-summary-search",
            "Filter summaries",
            "Hide ${labels.entries} whose name, path or summary does not match the typed words (fuzzy)",
            { view.summaryFilter },
        ) {
            view.summaryFilter =
                it
        }

    private fun searchField(
        name: String,
        empty: String,
        tooltip: String,
        get: () -> String,
        set: (String) -> Unit,
    ) = SearchTextField(false).apply {
        this.name = name
        textEditor.emptyText.text = empty
        toolTipText = tooltip
        addDocumentListener(
            object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) {
                    if (get() == text) return
                    set(text)
                    searchRefresh.changed(typing = textEditor.isFocusOwner)
                }
            },
        )
    }

    fun update(content: TopicsCard?) {
        this.content = content
        if (content == null) {
            hierarchyPreview?.let(com.intellij.openapi.util.Disposer::dispose)
            hierarchyPreview = null
            disposeTree()
            hierarchyPreviewPaths = emptyList()
            scrollPosition = Point()
            currentCard = null
            review.stop()
            trace.stop()
            syntaxHighlights.clear()
            releaseSourceTexts()
        } else if (view.tracing != null) {
            trace.retain(content.reading)
        }
    }

    fun syncReview() {
        content?.reading?.let(review::sync)
    }

    /** Rebuilding moves the search fields into the new card; typing goes on where it was. */
    fun refresh() {
        val typing = listOf(topicSearchField, topicSummarySearchField).firstOrNull { it.textEditor.isFocusOwner }
        canvasActions.refresh()
        typing?.textEditor?.requestFocusInWindow()
    }

    /**
     * The change as one document with its topic rail, or as the topic hierarchy with each file's summary; mode changes,
     * folding and summary updates rebuild only this card, in place.
     */
    fun card(
        content: TopicsCard,
        generationRunning: Boolean,
        status: String?,
        entryMenu: ((String) -> JPopupMenu)?,
        camera: DocumentCameraHost? = null,
    ): JPanel {
        currentCard = null
        hierarchyPreview?.let(com.intellij.openapi.util.Disposer::dispose)
        hierarchyPreview = null
        disposeTree()
        view.pickNode =
            project?.let { project ->
                { node, owner, at ->
                    prepareContextPicker(project, owner, at) {
                        summaryContextPick(
                            project,
                            node,
                            content.reading.tree.nodes
                                .mapNotNull { it.file },
                            summaryActions.openOnCanvas,
                            summaryActions.openOnWall,
                            reviewDestinations(),
                            summaryActions.contextSummaryActions,
                        )
                    }
                }
            }
        val topics = content.topics
        // The header, levels and width follow every file, so typing in the search fields does not move them.
        val outline = view.fullOutline(content)
        val shown = view.outline(content)
        val hierarchy = view.mode == ChangeTopicsMode.HIERARCHY
        val radar = view.mode == ChangeTopicsMode.RADAR
        val document = view.mode == ChangeTopicsMode.DOCUMENT
        val tree = view.mode == ChangeTopicsMode.TREE
        val deepDocument = document && topics.files.isNotEmpty() && topics.files.all { it is DeepTopicSource }
        sourceLoad?.cancel()
        sourceLoad = null
        if (deepDocument) sourceTexts.retain(topics.files) else releaseSourceTexts()
        val missingTexts = if (deepDocument) sourceTexts.missing(shown.files) else emptyList()
        val viewZoom = 1.0
        // A document brings its own zoom controls once it exists.
        val controlsSlot = JPanel(BorderLayout()).apply { isOpaque = false }
        val width =
            if (hierarchy) {
                cardWidth(HierarchyColumnsPanel.defaultWidth(outline.depth))
            } else if (radar) {
                cardWidth(RadarChartPanel.DEFAULT_WIDTH)
            } else if (tree) {
                cardWidth(TREE_WIDTH)
            } else {
                DocumentColumnsPanel.defaultWidth(view.railDepth(outline))
            }
        val header =
            JPanel(BorderLayout(scaled(8), 0)).apply {
                name = "topics-controls"
                isOpaque = false
                border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(6, 12, 6, 8))
                val matching = if (view.filtering) " · ${shown.files.size} shown" else ""
                add(
                    JLabel(
                        "${labels.title} · ${topics.groups.size} ${labels.plural} · ${topics.labels.size} of ${files(
                            topics.files.size,
                        )}$matching",
                    ).apply {
                        font = scaledFont(JBFont.small())
                        foreground = UIUtil.getContextHelpForeground()
                        name = "topics-status"
                        toolTipText = labels.tooltip
                        installReviewStatus(this, project, status ?: text)
                    },
                    BorderLayout.CENTER,
                )
                val smallFont = scaledFont(JBFont.small())
                val toggles =
                    buildList<JComponent> {
                        if (hierarchy && labels.forFiles) {
                            add(
                                PillCheckBox(
                                    if (vocabulary == ReviewVocabulary.CODE) "Show source" else "Show diffs",
                                    "topics-show-diffs",
                                    "Show file previews beside the hierarchy",
                                    showHierarchyDiffs,
                                ).apply {
                                    font = smallFont
                                    addActionListener {
                                        showHierarchyDiffs = isSelected
                                        canvasActions.refresh()
                                    }
                                },
                            )
                        }
                        if (radar && vocabulary == ReviewVocabulary.CODE) {
                            add(
                                PillCheckBox(
                                    "Symbols",
                                    "topics-radar-symbols",
                                    "Compare PSI declarations (including constructors) and comment blocks; uncheck to compare lines",
                                    view.radarSymbols,
                                ).apply {
                                    font = smallFont
                                    addActionListener {
                                        view.radarSymbols = isSelected
                                        canvasActions.refresh()
                                    }
                                },
                            )
                        }
                        if (radar) {
                            add(
                                PillCheckBox(
                                    "Log scale",
                                    "topics-radar-log",
                                    "Space the rings logarithmically, so small ${labels.plural} stay visible beside a large one",
                                    view.radarLog,
                                ).apply {
                                    font = smallFont
                                    addActionListener {
                                        view.radarLog = isSelected
                                        canvasActions.refresh()
                                    }
                                },
                            )
                        }
                        if (!radar) {
                            add(
                                PillCheckBox(
                                    "Tags cloud",
                                    "topics-tags-cloud",
                                    "Size summary words by their importance in the child summaries or file source",
                                    view.tagsCloud,
                                ).apply {
                                    font = smallFont
                                    addActionListener {
                                        view.tagsCloud = isSelected
                                        canvasActions.refresh()
                                    }
                                },
                            )
                        }
                        add(
                            PillCheckBox(
                                "Show only unviewed",
                                "topics-show-only-unviewed",
                                "Show only unviewed ${labels.entries} and their ${labels.plural}",
                                view.showOnlyUnviewed,
                            ).apply {
                                font = smallFont
                                addActionListener {
                                    view.showOnlyUnviewed = isSelected
                                    canvasActions.refresh()
                                }
                            },
                        )
                    }
                val views =
                    buildList<JComponent> {
                        if (document) add(controlsSlot)
                        // The tree has its own levels beside its Navigate field.
                        if (outline.depth > 0 && !tree) add(topicLevels(outline))
                        if (fixedMode == null) {
                            add(
                                viewSelector(
                                    "topics-mode",
                                    ChangeTopicsMode.entries,
                                    view.mode,
                                    0,
                                    smallFont,
                                    { it.label },
                                    {
                                        when (it) {
                                            ChangeTopicsMode.DOCUMENT ->
                                                "Every ${labels.entry} in ${labels.singular} order, with its summary " +
                                                    "and the ${labels.singular} rail"
                                            ChangeTopicsMode.HIERARCHY -> "${labels.plural.replaceFirstChar { ch ->
                                                ch.titlecase()
                                            }} broad to specific, left to right, with each ${labels.entry}'s summary"
                                            ChangeTopicsMode.TREE ->
                                                "Each ${labels.singular} and its summary; unfold it for its " +
                                                    "sub${labels.plural} and ${labels.entries}, " +
                                                    "and a ${labels.entry} for its ${if (vocabulary == ReviewVocabulary.CODE) "source" else "diff"}"
                                            ChangeTopicsMode.RADAR ->
                                                "How many ${vocabulary.radarLines} the ${labels.plural} at the picked level hold"
                                        }
                                    },
                                ) {
                                    view.mode = it
                                    scrollPosition = Point()
                                    canvasActions.refresh()
                                },
                            )
                        }
                    }
                val actions =
                    buildList<JComponent> {
                        add(
                            PillButton(
                                when {
                                    topics.labels.isEmpty() -> "Classify"
                                    topics.complete -> "Regenerate"
                                    else -> "Continue"
                                },
                                name = "topics-generate",
                                tooltip =
                                    if (topics.complete) {
                                        "Classify every ${labels.entry} again"
                                    } else {
                                        "Give every remaining ${labels.entry} a ${labels.singular}"
                                    },
                                primary = true,
                            ).apply {
                                font = smallFont
                                isEnabled = content.canRun && topics.files.isNotEmpty()
                                addActionListener { topicActions.generateTopics() }
                            },
                        )
                        if (labels.fillSummaries) {
                            val summariesRunning = topicActions.topicSummariesRunning()
                            add(
                                PillButton(
                                    if (summariesRunning) "Stop summaries" else "Fill summaries",
                                    name = "topics-fill-summaries",
                                    tooltip =
                                        if (summariesRunning) {
                                            "Stop writing ${labels.singular} summaries; Fill summaries continues later"
                                        } else {
                                            "Fill missing summaries for every ${labels.singular} and sub${labels.singular}, " +
                                                "including folded ${labels.plural}"
                                        },
                                ).apply {
                                    font = smallFont
                                    isEnabled =
                                        summariesRunning ||
                                        content.canRun &&
                                        !generationRunning &&
                                        outline.nodes.isNotEmpty() &&
                                        !content.topicSummaries.complete
                                    addActionListener { topicActions.fillTopicSummaries() }
                                },
                            )
                        }
                        val summaries = content.summaries
                        if (labels.forFiles &&
                            summaries.total > 0 &&
                            !summaries.complete
                        ) {
                            add(
                                PillButton(
                                    if (summaries.count == 0) "Summarize" else "Continue summaries",
                                    tooltip = vocabulary.topicsSummarizeTooltip,
                                ).apply {
                                    font = smallFont
                                    isEnabled = content.canRun
                                    addActionListener { summaryActions.summarize() }
                                },
                            )
                        }
                        add(
                            InplaceButton(
                                IconButton(labels.closeText, AllIcons.Actions.Close, AllIcons.Actions.CloseHovered),
                            ) { topicActions.removeTopics() },
                        )
                    }
                add(pillToolbarRow(toggles, views, actions), BorderLayout.WEST)
            }
        val noMatches = shown.files.isEmpty() && outline.files.isNotEmpty()
        val inner = width - scaled(2 * PADDING + 4) - scaled(16)
        val linkTree = if (tree && !noMatches) topicTree(content, shown, entryMenu) else null
        val columns =
            if (noMatches || radar || tree || missingTexts.isNotEmpty()) {
                null
            } else {
                val panelActions =
                    ChangeTopicActions(
                        openFile = canvasActions.openFile,
                        showDiffCard = sourceActions.showDiffCard,
                        refresh = { canvasActions.refresh() },
                        trace = trace::trace,
                        openNode = canvasActions.openNode,
                        showNode = canvasActions.showNode,
                        review = review.presentation(content.reading, canvasActions.toggleReviewed),
                        entryMenu = entryMenu,
                        contextHost = sourceContextHost(),
                        textLinks = textLinks(content.reading),
                    )
                // Deep topics classify declarations, so their document shows each file whole with cards beside the declarations.
                if (hierarchy) {
                    ChangeTopicHierarchyPanel(content, view, inner, viewZoom, panelActions, vocabulary)
                } else if (deepDocument) {
                    DeepTopicsDocumentPanel(
                        content,
                        view,
                        shown,
                        panelActions,
                        project,
                        syntaxHighlights,
                        camera?.memory ?: cameraMemory,
                        sourceTexts,
                    )
                } else {
                    ChangeTopicsPanel(content, view, panelActions, vocabulary, project, camera?.memory ?: cameraMemory)
                }.also { panel ->
                    if (panel is CameraCanvas) {
                        controlsSlot.add(panel.controls())
                        camera?.attach?.invoke(panel)
                    }
                }
            }
        val body =
            linkTree ?: JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.empty(10, PADDING, 12, PADDING)
                add(
                    JPanel(VerticalLayout(scaled(8))).apply {
                        isOpaque = false
                        if (columns != null) {
                            add(columns)
                        } else if (missingTexts.isNotEmpty()) {
                            add(
                                JLabel("Loading source…").apply {
                                    name = "topics-loading-source"
                                    foreground = UIUtil.getContextHelpForeground()
                                },
                            )
                        } else if (noMatches) {
                            val emptyMessage =
                                if (view.showOnlyUnviewed && view.topicFilter.isBlank() && view.summaryFilter.isBlank()) {
                                    "No unviewed ${labels.entries}."
                                } else {
                                    "No ${labels.entries} match the search."
                                }
                            add(
                                JLabel(emptyMessage).apply {
                                    name = "topics-no-matches"
                                    font = scaledFont(JBFont.label()).deriveFont(java.awt.Font.ITALIC)
                                    foreground = UIUtil.getContextHelpForeground()
                                },
                            )
                        } else {
                            val chart = topicRadar(shown, view.radarLevel(outline), "Awaiting ${labels.singular}", view.radarSymbols)
                            val status =
                                JLabel(radarStatus(chart, view.radarSeries)).apply {
                                    name = "topics-radar-status"
                                    font = scaledFont(JBFont.small())
                                    foreground = UIUtil.getContextHelpForeground()
                                }
                            add(status)
                            val radarIdentity =
                                buildMap {
                                    for (file in shown.files) put("file:${file.path}", "file:${file.path}")
                                    for (node in shown.nodes) {
                                        put(
                                            "topic:${node.level}:${node.identity}",
                                            ChangeTopicsViewState.identity(node),
                                        )
                                    }
                                }
                            add(
                                RadarChartPanel(
                                    chart,
                                    inner,
                                    viewZoom,
                                    view.radarLog,
                                    canvasActions.openFile,
                                    view.radarSeries,
                                    axisMenu =
                                        entryMenu?.let { menu ->
                                            { axis -> radarIdentity[axis.identity]?.let(menu)?.takeIf { it.componentCount > 0 } }
                                        },
                                ) { selected ->
                                    view.radarSeries = selected
                                    status.text = radarStatus(chart, selected)
                                },
                            )
                        }
                    },
                    BorderLayout.CENTER,
                )
            }
        val search =
            JPanel(FlowLayout(FlowLayout.RIGHT, scaled(8), 0)).apply {
                isOpaque = false
                for ((field, text) in listOf(topicSearchField to view.topicFilter, topicSummarySearchField to view.summaryFilter)) {
                    add(
                        field.apply {
                            preferredSize = Dimension(scaled(180), preferredSize.height)
                            if (this.text != text) this.text = text
                        },
                    )
                }
            }
        header.add(search, BorderLayout.EAST)
        val card =
            JPanel(BorderLayout()).apply {
                background = UIUtil.getListBackground()
                border = cardBorder()
            }
        card.add(
            if (linkTree == null) {
                header
            } else {
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(header, BorderLayout.NORTH)
                    add(
                        linkTree
                            .navigationControls(
                                JBTextField(treeNavigatePath).apply {
                                    this.document.addDocumentListener(
                                        object : DocumentAdapter() {
                                            override fun textChanged(e: DocumentEvent) {
                                                treeNavigatePath = text
                                            }
                                        },
                                    )
                                },
                                scaledFont(JBFont.small()),
                            ).apply { border = JBUI.Borders.empty(4, 12) },
                        BorderLayout.SOUTH,
                    )
                }
            },
            BorderLayout.NORTH,
        )
        val bodyScroll by lazy(LazyThreadSafetyMode.NONE) {
            object : JBScrollPane(body) {
                // A replacement can be built while its tab is hidden. Wait for its first usable layout.
                private var pendingPosition: Point? = scrollPosition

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
                    if (currentCard === card) rememberScroll(viewport.viewPosition)
                }

                init {
                    viewport.addChangeListener {
                        if (currentCard === card && pendingPosition == null) rememberScroll(viewport.viewPosition)
                    }
                }
            }.apply {
                border = null
                isOpaque = false
                viewport.isOpaque = false
                // A deep hierarchy may scroll sideways; leave room for that scroll bar.
                val bodyWidth = width
                val sideways = if (body.preferredSize.width > bodyWidth) horizontalScrollBar.preferredSize.height else 0
                preferredSize = Dimension(bodyWidth, minOf(body.preferredSize.height + sideways, scaled(MAX_TOPICS_HEIGHT)))
                verticalScrollBar.unitIncrement = scaled(16)
                horizontalScrollBar.unitIncrement = scaled(16)
                if (stickHeadersToBodyViewport && columns is HierarchyColumnsPanel) {
                    // Headers move relative to the view as it scrolls, so repaint instead of blitting the old pixels.
                    viewport.scrollMode = JViewport.SIMPLE_SCROLL_MODE
                    viewport.addChangeListener {
                        columns.updateStickyHeaders(SwingUtilities.convertPoint(viewport, 0, 0, columns).y)
                    }
                }
                SwingUtilities.invokeLater {
                    if (currentCard !== card || missingTexts.isNotEmpty()) return@invokeLater
                    // A traced match scrolls into view once the rebuilt card is laid out; a newer rebuild owns the reveal.
                    val target = view.reveal ?: return@invokeLater
                    view.reveal = null
                    card.validate()
                    revealCanvasTrace(body, target)
                }
            }
        }
        val chart = if (showHierarchyDiffs) findHierarchyPanel(body) else null
        val readingArea =
            when (columns) {
                is DeepTopicsDocumentPanel ->
                    cameraReadingArea(columns, columns.preferredDocumentSize(), scaled(MAX_TOPICS_HEIGHT), keys = camera?.ownsKeys != true)
                is DocumentColumnsPanel -> {
                    // A traced match is focused once the document has a size; the reveal is this card's to consume.
                    view.reveal?.let { target ->
                        view.reveal = null
                        columns.reveal(target)
                    }
                    card.putClientProperty(FILLS_VIEWPORT, true)
                    cameraReadingArea(columns, columns.preferredDocumentSize(), scaled(MAX_TOPICS_HEIGHT), keys = camera?.ownsKeys != true)
                }
                else -> {
                    if (hierarchy) card.putClientProperty(FILLS_VIEWPORT, true)
                    chart?.let {
                        HierarchyPreviewPanel(
                            it,
                            bodyScroll,
                            project,
                            hierarchyPreviewPaths,
                            { paths -> hierarchyPreviewPaths = paths },
                            contextHost = sourceContextHost(),
                        ).also { preview -> hierarchyPreview = preview }
                    } ?: bodyScroll
                }
            }
        card.add(readingArea, BorderLayout.CENTER)
        currentCard = card
        if (missingTexts.isNotEmpty()) loadSourceTexts(missingTexts, card)
        return card
    }

    /** Level n shows topic levels 1..n+1 and folds the rest, as in the article hierarchy; the last level shows every file. */
    private fun topicLevels(outline: TopicOutline): JComponent =
        PillComboBox(
            (0..outline.depth).map { level -> if (level == outline.depth) "Files" else "${level + 1}" },
            name = "topic-level-selector",
            prefix = "Level",
            tooltip =
                if (view.mode == ChangeTopicsMode.DOCUMENT) {
                    "Show topic rail levels through the selected level; Files shows every rail level"
                } else if (view.mode == ChangeTopicsMode.RADAR) {
                    "Compare the ${labels.plural} at the selected level; Files compares every file"
                } else {
                    "Show topic levels through the selected level; Files shows every topic and file"
                },
        ).apply {
            font = scaledFont(JBFont.small())
            selectedIndex = if (view.mode == ChangeTopicsMode.RADAR) view.radarLevel(outline) else view.effectiveLevel(outline)
            accessibleContext.accessibleName = "Levels"
            addActionListener {
                view.selectLevel(selectedIndex, outline)
                canvasActions.refresh()
            }
        }

    /**
     * The topics as a left-to-right tree of the topic summaries the hierarchy reads: each topic shows its name and summary and
     * unfolds to its subtopics and files, and a file unfolds to its diff or source. Only the files [shown] by the search
     * fields and unviewed filter remain, with the topics above them.
     */
    private fun topicTree(
        content: TopicsCard,
        shown: TopicOutline,
        entryMenu: ((String) -> JPopupMenu)?,
    ): ChangeSummaryTreePanel {
        val reading = content.reading
        val paths = shown.files.mapTo(hashSetOf()) { it.path }
        val root = topicLinkTree(reading) { node -> node.files.any { it in paths } }
        treeView.tagsCloud = view.tagsCloud
        val actions = readingActions(reading)
        return ChangeSummaryTreePanel(
            SummariesCard(ReviewSummarySnapshot(reading, canGenerate = content.canRun), content.canRun),
            treeView,
            1.0,
            actions,
            project,
            vocabulary,
            linkRoot = root,
            entryMenu = entryMenu?.let { menu -> { node -> menu(node.identity) } },
        ).also { treePanel = it }
    }

    /** The actions of the topic tree, which also carry the review's Context picker into the prose of every other view of [reading]. */
    private fun readingActions(reading: ReviewSummaries) =
        ChangeSummaryActions(
            toggle = {},
            select = {},
            openFile = canvasActions.openFile,
            showDiffCard = sourceActions.showDiffCard,
            trace = trace::trace,
            openNode = canvasActions.openNode,
            showNode = canvasActions.showNode,
            review = review.presentation(reading, canvasActions.toggleReviewed),
            refresh = { canvasActions.refresh() },
            summaryTree = reading.tree,
            contextProject = project,
            contextSources =
                reading.tree.nodes
                    .mapNotNull { it.file }
                    .distinctBy { it.path },
            reviewDestinations = reviewDestinations,
            openOnCanvas = summaryActions.openOnCanvas,
            openOnWall =
                summaryActions.openOnWall?.let { open ->
                    val files =
                        reading.tree.nodes
                            .mapNotNull { it.file }
                            .associateBy { it.path }
                    val navigate: (SummaryNode) -> Unit = { node -> open(node.files.mapNotNull(files::get), wallTitle(node)) }
                    navigate
                },
            contextSummaryActions = summaryActions.contextSummaryActions,
        )

    /** Links the paths and symbols in the prose of [reading]'s entries, so each link offers Context… too. */
    private fun textLinks(reading: ReviewSummaries): (JTextComponent, String, String) -> Unit {
        val links = readingActions(reading)
        val nodes = reading.tree.nodes.associateBy { it.identity }
        return { area, identity, text -> nodes[identity]?.let { links.installTextLinks(area, it, text) } }
    }

    /** The review's callbacks that a Context picker opened on a file title carries into other views. */
    private fun sourceContextHost() =
        AtomsContextHost(
            openOnCanvas = summaryActions.openOnCanvas,
            openOnWall = summaryActions.openOnWall,
            reviewDestinations = reviewDestinations,
            summaryActions = summaryActions.contextSummaryActions,
        )

    private fun disposeTree() {
        treePanel?.let(com.intellij.openapi.util.Disposer::dispose)
        treePanel = null
    }

    private fun cardWidth(default: Int) = scaled(default)

    private fun cardBorder() = CardChrome.cardBorder()

    private fun files(count: Int) = if (count == 1) "1 ${labels.entry}" else "$count ${labels.entries}"

    private fun scaled(value: Int) = zoomScaled(value, 1.0)

    private fun scaledFont(font: java.awt.Font) = font.zoomed(1.0)

    override fun dispose() {
        searchRefresh.stop()
        releaseSourceTexts()
        if (scope.isInitialized()) scope.value.cancel()
        com.intellij.openapi.util.Disposer
            .dispose(syntaxHighlights)
        hierarchyPreview?.let(com.intellij.openapi.util.Disposer::dispose)
        hierarchyPreview = null
        disposeTree()
        currentCard = null
        trace.stop()
        review.stop()
    }

    private companion object {
        const val PADDING = 12
        const val MAX_TOPICS_HEIGHT = 900
        const val TREE_WIDTH = 840
    }
}
