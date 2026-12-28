package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.linkedtext.LineLinkMatch
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.linkedtext.linkTooltip
import dev.insight.model.ReviewSource
import dev.insight.review.ReviewLineChart
import dev.insight.review.ReviewTreeBoard
import dev.insight.review.TreeBoardNode
import dev.insight.review.TreeBoardScope
import dev.insight.review.TreeBoardViewport
import dev.insight.review.TreeBriefs
import dev.insight.review.TreeFileConnections
import dev.insight.review.TreeFocusLinks
import dev.insight.review.TreeRailCard
import dev.insight.review.TreeRailMode
import dev.insight.review.computeTreeRailPlacements
import dev.insight.review.treeCanvasCardScale
import dev.insight.ui.firstFocus
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

internal data class TreeConnectionSelection(
    val path: String,
    val connections: TreeFileConnections? = null,
    val message: String? = null,
)

internal data class TreeFocusSelection(
    val path: String,
    val directory: Boolean,
    val links: TreeFocusLinks? = null,
    val message: String? = null,
)

/** One brief beside a Tree row: a [prefix] in the link or accent [color], then the readable [text]. */
internal data class BriefSegment(
    val prefix: String,
    val color: Color,
    val text: String,
    val ready: Boolean,
)

/**
 * A pannable, zoomable whole-project tree board with foldable directories, a keyboard/mouse cursor, and branch
 * highlighting for the active and hovered paths.
 */
internal class TreeBoardPanel(
    private val content: TreeBoardContent,
    /** The reader's own settings: taken up here, and written back as they change. */
    private val remembered: TreeBoardViewState = TreeBoardViewState(),
    private val actions: TreeBoardActions = TreeBoardActions(),
    private val project: Project? = null,
    /** Writes the link window's one-line briefs, shared with the Tree's link briefs; null hides Summarize. */
    connectionBriefing: TreeConnectionBriefing? = null,
    /** The review's callbacks a Context picker opened on a link snippet carries into other views; null offers the file's own scopes only. */
    private val contextHost: AtomsContextHost? = null,
) : JPanel(BorderLayout()) {
    private val metric = content.chart.metric
    private val numberColor: Color get() = metric.diffSeries?.let(RadarChartPanel::color) ?: UIUtil.getLabelForeground()
    private val accentColor: Color get() = metric.diffSeries?.let(RadarChartPanel::color) ?: JBUI.CurrentTheme.Focus.focusColor()

    /** Which rows show and which files the folder actions reach. */
    private val scope =
        TreeBoardScope(
            content.chart,
            remembered.collapsed,
            showOnlyUnviewed = remembered.showOnlyUnviewed && content.reviewed != null,
            viewed = readViewedPaths(),
            focusFiles = content.focusSelection?.links?.visibleFiles,
            fileOrder = { railSelection.fileOrder },
        )
    private var expandedSummaryPaths: Set<String> = remembered.expandedSummaries.intersect(content.fileSummaries.keys)
    private var savedViewport: Triple<Double, Double, Double>? = null
    private var viewedRevision = content.reviewed?.revision

    private val viewport = TreeBoardViewport(remembered.panX ?: 0.0, remembered.panY, remembered.zoom)
    private var cursorIndex: Int = -1
    private var hoveredIndex: Int = -1
    private val railSelection = TreeRailSelection(content.railModel, remembered) { rail != null }

    val isSummaryCustomPositioned: Boolean get() = summaryFloat.isCustomPositioned
    val isRailVisible: Boolean get() = railSelection.isShown
    val activeRailCard: TreeRailCard? get() = railSelection.activeCard
    val selectedRailCardKey: String? get() = railSelection.selectedKey

    /** What the floating summary is anchored to: a tree row or a Topic/Group card. */
    private sealed interface SummaryAnchor {
        data class Row(
            val index: Int,
        ) : SummaryAnchor

        data class Card(
            val key: String,
        ) : SummaryAnchor
    }

    private var summaryAnchor: SummaryAnchor? = null

    /** The floating summary card, placed on the canvas to the left of the tree; null when nothing can be summarized. */
    internal val summaryPanel: TreeBoardSummaryPanel? =
        if (content.nodeSummaries.isNotEmpty() || content.railModel?.cards?.isNotEmpty() == true) {
            TreeBoardSummaryPanel(
                project = project,
                linkContext = actions.summaryLinkContext,
                onWheel = { e ->
                    canvas.dispatchEvent(SwingUtilities.convertMouseEvent(e.component, e, canvas))
                },
                onClose = { dismissSummary() },
                onMove = { x, y -> summaryFloat.moveTo(x, y) },
                onResetPosition = { resetSummaryPosition() },
                entryMenu = if (actions.contextMenu != null || actions.railContextMenu != null) ({ summaryCardMenu() }) else null,
            )
        } else {
            null
        }

    private val summaryFloat =
        TreeBoardSummaryFloat(
            panel = summaryPanel,
            canvas = { canvas },
            viewport = viewport,
            remembered = remembered,
            hasContent = {
                content.nodeSummaries.isNotEmpty() || (isRailVisible && content.railModel?.cards?.isNotEmpty() == true)
            },
            anchorScreenY = { summaryAnchorScreenY() },
        )

    /** The Topic or Group cards, painted on the canvas to the right of the tree. */
    internal val rail: TreeBoardRail? =
        if (content.railModel != null && (content.railModel.cards.isNotEmpty() || content.showEmptyRail)) {
            TreeBoardRail(
                model = content.railModel,
                metricsFor = { font -> canvas.getFontMetrics(font) },
                startX = { viewport.worldToScreenX(railStartWorldX()) },
                scale = { treeCanvasCardScale(viewport.zoom) },
                rowScreenY = { row ->
                    viewport.worldToScreenY(geometry.rowTopWorld(row)) to
                        viewport.worldToScreenY(geometry.rowBottomWorld(row))
                },
            )
        } else {
            null
        }

    private val railModeSelector: SegmentedPillControl<TreeRailMode?>? =
        if (rail != null && content.allowGroupingRail) {
            SegmentedPillControl(
                name = "charts-tree-rail-mode",
                items =
                    listOf(
                        SegmentedPillControl.Segment(null, "Off", "charts-tree-rail-off", "Hide the Topics/Groups rail"),
                        SegmentedPillControl.Segment(
                            TreeRailMode.TOPICS,
                            TreeRailMode.TOPICS.title,
                            "charts-tree-rail-topics",
                            "Show code Topics",
                        ),
                        SegmentedPillControl.Segment(
                            TreeRailMode.GROUPING,
                            TreeRailMode.GROUPING.title,
                            "charts-tree-rail-groups",
                            "Show change Groups",
                        ),
                    ),
                initial = if (railSelection.visible) content.railMode else null,
                accentProvider = { accentColor },
            ) { chosen ->
                if (chosen == null) {
                    if (railSelection.visible) toggleRailVisible()
                } else {
                    if (!railSelection.visible) {
                        if (chosen != content.railMode) {
                            railSelection.show(true)
                            actions.railModeChanged(chosen)
                        } else {
                            toggleRailVisible()
                        }
                    } else if (chosen != content.railMode) {
                        actions.railModeChanged(chosen)
                    }
                }
            }
        } else {
            null
        }

    private val initialRailLevel = remembered.railLevel

    private val railLevelSelector: JComboBox<String>? =
        content.railModel?.takeIf { rail != null && it.depth > 1 }?.let { model ->
            val options = (0 until model.depth - 1).map { "Level ${it + 1}" } + "All levels"
            object : ComboBox<String>(options.toTypedArray()) {
                override fun getPreferredSize(): Dimension {
                    val base = super.getPreferredSize()
                    return Dimension(base.width, JBUI.scale(TREE_CONTROL_HEIGHT_DP))
                }
            }.apply {
                name = "charts-tree-rail-level"
                font = JBFont.small()
                isEnabled = railSelection.visible
                selectedIndex =
                    if (initialRailLevel == null ||
                        initialRailLevel >= model.depth - 1
                    ) {
                        options.lastIndex
                    } else {
                        initialRailLevel.coerceIn(0, model.depth - 2)
                    }
                toolTipText = "Show ${model.mode.plural} up to the selected depth"
                accessibleContext.accessibleName = "${model.mode.plural} depth level"
                addActionListener {
                    val nextLevel = if (selectedIndex >= model.depth - 1) null else selectedIndex
                    if (nextLevel != initialRailLevel) actions.railLevelChanged(nextLevel)
                }
            }
        }

    private val totalLabel =
        JLabel(treeTotalText(metric, content.chart.root)).apply {
            name = "charts-tree-total"
            font = JBFont.small().asBold()
            foreground = numberColor
            toolTipText =
                treeBoardHint(
                    metric,
                    offersConnections = actions.toggleConnections != null,
                    offersFocus = actions.toggleFocus != null,
                    offersBriefs = actions.toggleBriefs != null,
                    hasSummaries = content.fileSummaries.isNotEmpty(),
                    diffMode = content.diffMode,
                )
        }
    private val statusLabel =
        JLabel().apply {
            name = "charts-tree-status"
            font = JBFont.small()
            foreground = UIUtil.getContextHelpForeground()
        }
    private val zoomLabel =
        object : JLabel(zoomText(), SwingConstants.CENTER) {
            override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(44), JBUI.scale(TREE_CONTROL_HEIGHT_DP))

            override fun getMinimumSize(): Dimension = preferredSize
        }.apply {
            name = "charts-tree-zoom-level"
            font = JBFont.small()
            foreground = UIUtil.getLabelForeground()
            toolTipText = "Reset zoom and pan (0)"
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(
                object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) {
                        foreground = accentColor
                    }

                    override fun mouseExited(e: MouseEvent) {
                        foreground = UIUtil.getLabelForeground()
                    }

                    override fun mouseClicked(e: MouseEvent) {
                        if (SwingUtilities.isLeftMouseButton(e)) resetView()
                    }
                },
            )
        }
    private val connectionStatus =
        JLabel().apply {
            name = "charts-tree-connections"
            font = JBFont.small()
            foreground = UIUtil.getContextHelpForeground()
        }
    private val focusStatus =
        JLabel().apply {
            name = "charts-tree-focus-status"
            font = JBFont.small()
            foreground = UIUtil.getContextHelpForeground()
        }

    private val exitFocusButton =
        JButton("Show all").apply {
            name = "charts-tree-exit-focus"
            toolTipText = "Exit focus mode and show the full tree (Esc)"
            accessibleContext.accessibleName = "Show all"
            font = JBFont.small().asBold()
            foreground = accentColor
            isOpaque = false
            isContentAreaFilled = false
            isBorderPainted = false
            border = JBUI.Borders.empty(2, 4)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            isVisible = content.focusSelection != null
            addActionListener { actions.clearFocus?.invoke() ?: run { focusSelection = null } }
        }

    private val focusChip = FocusModeChip(exitFocusButton) { accentColor }

    private val summariesButton =
        PillToggleButton(
            text = "Inline",
            icon = AllIcons.General.Note,
            name = "charts-tree-toggle-summaries",
            accentProvider = { accentColor },
        ).apply {
            addActionListener { toggleAllSummaries() }
        }

    private val summaryCardToggle =
        PillToggleButton(
            text = "Summary card",
            icon = AllIcons.Actions.PreviewDetails,
            name = "charts-tree-show-summary",
            tooltip = "Show or hide the floating summary card",
            selected = !summaryFloat.dismissed,
            accentProvider = { accentColor },
        ).apply {
            addActionListener { if (isSelected) showSummaryCard() else dismissSummary() }
        }

    private val railToggleButton =
        PillToggleButton(
            text = content.railMode.title,
            icon = AllIcons.Nodes.Tag,
            name = "charts-tree-toggle-rail",
            tooltip = "Show or hide the ${content.railMode.plural} rail",
            selected = railSelection.visible,
            accentProvider = { accentColor },
        ).apply {
            addActionListener { toggleRailVisible() }
        }

    private val sourcePreviewToggle =
        PillToggleButton(
            text = "Preview",
            icon = AllIcons.Actions.Preview,
            name = "charts-tree-source-preview-toggle",
            tooltip =
                "Show the ${if (content.diffMode) "diff" else "source"} of the hovered or selected file or folder in a floating " +
                    "window. The eye icon on a row (or P) pins a preview, even while this is off.",
            selected = remembered.sourcePreview,
            accentProvider = { accentColor },
        )

    private val unviewedToggle =
        PillToggleButton(
            text = "Show only unviewed",
            name = "charts-tree-show-only-unviewed",
            tooltip = "Show unviewed files and their folders",
            selected = scope.showOnlyUnviewed,
            accentProvider = { accentColor },
        ).apply {
            addActionListener {
                scope.showOnlyUnviewed(isSelected)
                rebuildBoard(this@TreeBoardPanel.cursorPath)
                remembered.showOnlyUnviewed = isSelected
            }
        }

    val controls =
        JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
            name = "charts-tree-controls"
            isOpaque = false
            add(sourcePreviewToggle)
            add(summaryCardToggle)
            add(summariesButton)
            if (content.reviewed != null) add(unviewedToggle)
            if (rail != null) {
                add(ToolbarDivider())
                if (railModeSelector != null) add(railModeSelector) else add(railToggleButton)
                railLevelSelector?.let(::add)
            }
            add(ToolbarDivider())
            add(ToolbarIconButton(AllIcons.Actions.Expandall, "charts-tree-unfold-all", "Expand every directory") { unfoldAll() })
            add(ToolbarIconButton(AllIcons.Actions.Collapseall, "charts-tree-fold-all", "Collapse every subdirectory") { foldAll() })
        }

    private val details =
        object : JPanel(CardLayout()) {
            override fun getPreferredSize(): Dimension {
                val active = activeDetailsStatus()
                val d = active.preferredSize
                return Dimension(if (active.text.isNullOrEmpty()) 0 else d.width, maxOf(d.height, totalLabel.preferredSize.height))
            }
        }.apply {
            isOpaque = false
            add(statusLabel, statusLabel.name)
            add(connectionStatus, connectionStatus.name)
            add(focusStatus, focusStatus.name)
        }

    val status =
        JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(totalLabel, BorderLayout.WEST)
            add(details, BorderLayout.CENTER)
        }

    private val statusHud =
        FloatingCanvasHud(BorderLayout()).apply {
            name = "charts-tree-status-hud"
            add(status, BorderLayout.CENTER)
        }

    private val zoomHud =
        FloatingCanvasHud(FlowLayout(FlowLayout.LEFT, JBUI.scale(2), 0)).apply {
            name = "charts-tree-zoom-hud"
            border = JBUI.Borders.empty(2, 4)
            add(ToolbarIconButton(AllIcons.General.FitContent, "charts-tree-fit", "Fit the whole tree inside the board") { fitToView() })
            add(ToolbarDivider())
            add(
                ToolbarIconButton(AllIcons.General.ZoomOut, "charts-tree-zoom-out", "Zoom out (− or Ctrl/⌘+wheel)") {
                    zoomTo(viewport.zoom / TreeBoardViewport.ZOOM_STEP)
                },
            )
            add(zoomLabel)
            add(
                ToolbarIconButton(AllIcons.General.ZoomIn, "charts-tree-zoom-in", "Zoom in (+ or Ctrl/⌘+wheel)") {
                    zoomTo(viewport.zoom * TreeBoardViewport.ZOOM_STEP)
                },
            )
        }

    private val state: TreeBoardState = State()
    private val fontMetrics: (Font) -> FontMetrics = { font -> canvas.getFontMetrics(font) }
    private val geometry = TreeBoardGeometry(state, fontMetrics)
    private val connections = TreeBoardConnections(state, geometry, fontMetrics)

    internal val canvas = TreeBoardCanvas()

    private val summaryLinks = TreeBoardSummaryLinks(project, canvas, actions.summaryLinkNavigator, ::shownSummaryTexts)
    private val summaries = TreeBoardSummaries(state, geometry, summaryLinks, fontMetrics)
    private val rowPainter = TreeBoardRowPainter(state, geometry, summaries)
    private val hits = TreeBoardHitTest(state, rail, geometry, summaries, connections)

    private val huds =
        TreeBoardHuds(canvas, focusChip, statusHud, zoomHud) {
            // The docked preview window on the canvas, if one shows: the link window, or else the source preview.
            connectionPreview.activePanel?.takeIf { it.isVisible }
                ?: this.sourcePreview.shown?.takeIf { it.isVisible }
        }

    /** The floating link window on the canvas; while it shows, it holds the dock and the source preview waits. */
    internal val connectionPreview: TreeConnectionPreviewController =
        TreeConnectionPreviewController(
            host = canvas,
            openAt = actions.openAt,
            openContext = actions.openConnection,
            project = project,
            briefing = connectionBriefing,
            anchorBounds = { link -> connections.anchorBounds(link) },
            escape = { requestFocusInWindow() },
            changed = {
                this.sourcePreview.yieldTo(connectionPreview.activePanel != null)
                huds.position()
                canvas.repaint()
            },
            snippetMenu = { path, snippet, line ->
                content.chart.source(path)?.let { source ->
                    val lines = snippet?.let { it.firstLine until it.firstLine + it.lines.size }
                    sourceContextMenu(project, source, lines, contextHost, snippet?.highlightLine ?: line)?.invoke()
                }
            },
        )

    /** The floating source or diff window on the canvas, docked to its right edge. */
    internal val sourcePreview: TreeSourcePreviewController =
        TreeSourcePreviewController(
            host = canvas,
            sources = { target ->
                if (target.directory) {
                    val files = visibleSources(target.path)
                    files.take(TreeSourcePreviewController.FOLDER_FILES) to files.size
                } else {
                    listOfNotNull(content.chart.source(target.path)) to 1
                }
            },
            anchorBounds = { path -> board.nodes.getOrNull(board.indexOf(path))?.let { geometry.rowScreenBounds(it) } },
            project = project,
            createViewer = actions.createPreviewViewer,
            open = actions.open,
            following = remembered.sourcePreview,
            width = remembered.previewWidth,
            followingChanged = { on ->
                sourcePreviewToggle.isSelected = on
                remembered.sourcePreview = on
            },
            pinnedChanged = { remembered.pinnedPreview = it },
            widthChanged = { remembered.previewWidth = it },
            escape = { requestFocusInWindow() },
            changed = {
                huds.position()
                canvas.repaint()
            },
            // A window's title is its row: right-click it for the row's menu, Context… first.
            titleMenu = { path, _ ->
                content.chart.entry(path)?.let { entry -> actions.contextMenu?.invoke(entry) }?.takeIf {
                    it.componentCount >
                        0
                }
            },
        ).also { controller ->
            sourcePreviewToggle.addActionListener { controller.setFollowing(sourcePreviewToggle.isSelected) }
        }

    var focusSelection: TreeFocusSelection? = content.focusSelection
        set(value) {
            val wasFocused = field?.links != null
            val nowFocused = value?.links != null
            val targetChanged = field?.path != value?.path || field?.links != value?.links
            field = value
            if (!wasFocused && nowFocused) {
                savedViewport = Triple(viewport.zoom, viewport.panX, viewport.panY)
            }
            if (nowFocused && targetChanged) {
                scope.focus(value?.links?.visibleFiles)
                rebuildBoard(value?.path ?: cursorPath)
                resetViewport()
                if (canvas.height > 0 && cursorIndex >= 0) {
                    viewport.ensureRowVisible(
                        geometry.rowTopWorld(cursorIndex),
                        geometry.rowBottomWorld(cursorIndex),
                        canvas.height,
                        margin = JBUI.scale(24).toDouble(),
                    )
                }
                zoomLabel.text = zoomText()
                notifyViewportChanged()
            } else if (wasFocused && !nowFocused) {
                scope.focus(null)
                rebuildBoard(cursorPath)
                savedViewport?.let { (z, px, py) ->
                    savedViewport = null
                    viewport.reset()
                    viewport.zoomAround(0.0, 0.0, z)
                    viewport.panX = px
                    viewport.panY = py
                }
                zoomLabel.text = zoomText()
                notifyViewportChanged()
            }
            exitFocusButton.isVisible = value != null
            focusChip.update(value?.path)
            updateFocusStatus()
            huds.position()
            connections.invalidateRoutes()
            canvas.repaint()
        }

    val board: ReviewTreeBoard get() = scope.board

    var connectionSelection: TreeConnectionSelection? = null
        set(value) {
            field = value
            connectionPreview.hide()
            // Link lanes widen the tree, which moves the cards beyond them.
            canvas.invalidateRowWidth()
            updateConnectionStatus()
            positionSummary()
            canvas.repaint()
        }

    var briefs: TreeBriefs? = null
        set(value) {
            field = value
            canvas.invalidateRowWidth()
            summaryLinks.load()
            updateConnectionStatus()
            // The link window shows the same link briefs, so one written for the Tree appears there too.
            connectionPreview.refreshBriefs()
            canvas.repaint()
        }

    /** The file whose briefs were requested with Summarize (S), rather than only written from link windows. */
    private val requestedBriefPath: String? get() = briefs?.takeIf { it.requested }?.path

    val cursorPath: String? get() =
        board.nodes
            .getOrNull(cursorIndex)
            ?.entry
            ?.path
    val hoveredPath: String? get() =
        board.nodes
            .getOrNull(hoveredIndex)
            ?.entry
            ?.path
    val zoom: Double get() = viewport.zoom
    val shownSummaryPaths: Set<String> get() = expandedSummaryPaths

    private fun allSummariesShown(): Boolean =
        content.fileSummaries.isNotEmpty() && content.fileSummaries.keys.all { it in expandedSummaryPaths }

    private fun updateSummariesButton() {
        summariesButton.isVisible = content.fileSummaries.isNotEmpty()
        val shownCount = expandedSummaryPaths.count { it in content.fileSummaries }
        val allShown = allSummariesShown()
        summariesButton.isSelected = allShown
        summariesButton.partial = shownCount > 0 && !allShown
        summariesButton.toolTipText = treeSummariesTooltip(shownCount, content.fileSummaries.size, allShown, content.diffMode)
    }

    private fun rememberExpandedSummaries() {
        remembered.expandedSummaries = expandedSummaryPaths
        remembered.showAllSummaries = allSummariesShown()
    }

    fun toggleSummary(path: String) {
        if (path !in content.fileSummaries) return
        expandedSummaryPaths = if (path in expandedSummaryPaths) expandedSummaryPaths - path else expandedSummaryPaths + path
        canvas.invalidateRowLayout()
        updateSummariesButton()
        rememberExpandedSummaries()
        summaryLinks.load()
        canvas.repaint()
    }

    fun toggleAllSummaries() {
        if (content.fileSummaries.isEmpty()) return
        expandedSummaryPaths = if (allSummariesShown()) emptySet() else content.fileSummaries.keys.toSet()
        canvas.invalidateRowLayout()
        updateSummariesButton()
        rememberExpandedSummaries()
        summaryLinks.load()
        canvas.repaint()
    }

    internal fun summaryLinksFor(path: String): List<LineLinkMatch> =
        content.fileSummaries[path]
            ?.let { summaryLinks.matches(SummaryText(path, it)) }
            .orEmpty()

    internal fun summaryLinkScreenBounds(
        path: String,
        match: LineLinkMatch,
    ): Rectangle? = board.nodes.getOrNull(board.indexOf(path))?.let { summaries.linkScreenBounds(it, match) }

    /** Every summary and brief on the canvas whose links can be followed. */
    private fun shownSummaryTexts(): Set<SummaryText> =
        buildSet {
            for (path in expandedSummaryPaths) {
                content.fileSummaries[path]?.let { add(SummaryText(path, it)) }
            }
            briefs?.let { current ->
                for (path in setOf(current.path) + current.incoming.keys + current.outgoing.keys) {
                    for (segment in geometry.briefSegments(path)) {
                        if (segment.ready) add(SummaryText(path, segment.text))
                    }
                }
            }
        }

    fun hideConnectionPreview() = connectionPreview.hide()

    /** Closes the connection preview and releases the source preview's editors, as when the board is replaced. */
    fun releasePreviews() {
        connectionPreview.hide()
        sourcePreview.release()
    }

    override fun addNotify() {
        super.addNotify()
        summaryLinks.start()
        sourcePreview.restore()
    }

    override fun removeNotify() {
        summaryLinks.stop()
        connectionPreview.dispose()
        sourcePreview.release()
        super.removeNotify()
    }

    private fun previewTarget(node: TreeBoardNode?): TreeSourcePreviewTarget? {
        node ?: return null
        if (node.entry.kind != ReviewLineChart.Kind.FILE && node.entry.kind != ReviewLineChart.Kind.DIRECTORY) return null
        return TreeSourcePreviewTarget(node.entry.path, node.entry.directory, if (node.depth == 0) content.rootLabel else node.entry.label)
    }

    /** Points the source preview at the hovered row, or else the cursor row. */
    private fun syncSourcePreview() {
        sourcePreview.track(previewTarget(board.nodes.getOrNull(hoveredIndex)), previewTarget(board.nodes.getOrNull(cursorIndex)))
    }

    /** Pins the preview of [path], or unpins it. */
    fun togglePreview(path: String) {
        val target = previewTarget(board.nodes.getOrNull(board.indexOf(path))) ?: return
        sourcePreview.togglePin(target)
    }

    val pinnedPreviewPath: String? get() = sourcePreview.pinned?.path

    init {
        cursorIndex = cursorIndexFor(remembered.cursor)
        name = "charts-tree-board"
        isOpaque = false
        isFocusable = true
        firstFocus { this }
        getAccessibleContext().accessibleName = "${metric.label} tree board"

        add(canvas, BorderLayout.CENTER)
        summaryPanel?.let { panel ->
            panel.isCustomPositioned = summaryFloat.isCustomPositioned
            canvas.add(panel)
        }
        canvas.add(focusChip, 0)
        canvas.add(statusHud, 0)
        canvas.add(zoomHud, 0)
        focusChip.update(content.focusSelection?.path)
        // A fresh board leaves room for the summary to the left of the tree.
        if (remembered.panX == null) viewport.panX = homePanX()

        updateStatus()
        updateConnectionStatus()
        updateFocusStatus()
        updateSummariesButton()
        updateShowSummaryButton()
        updateRailToggleButton()
        updateGroupHighlight()
        syncRailPlacements()
        updateSidePanels()
        summaryLinks.load()
        remembered.pinnedPreview
            ?.let { path ->
                previewTarget(board.nodes.getOrNull(board.indexOf(path)))
            }?.let { this.sourcePreview.pin(it) }
        installTreeBoardKeys(this, Keys())
        addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) = canvas.repaint()

                override fun focusLost(e: FocusEvent) = canvas.repaint()
            },
        )
        addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    requestFocusInWindow()
                }
            },
        )
    }

    fun toggleCollapsed(path: String) = applyFold(scope.toggleCollapsed(path, cursorPath))

    fun foldAll() = applyFold(scope.foldAll(cursorPath))

    fun unfoldAll() = applyFold(scope.unfoldAll(cursorPath))

    private fun applyFold(change: TreeBoardScope.FoldChange?) {
        if (change == null) return
        rebuildBoard(change.cursor)
        // Folds made while focused are dropped on leaving focus, so only the reader's own folds are kept.
        if (!scope.focused) remembered.collapsed = scope.collapsed
    }

    fun moveCursor(
        index: Int,
        reveal: Boolean = true,
    ) {
        if (board.nodes.isEmpty()) return
        val next = index.coerceIn(0, board.nodes.lastIndex)
        if (next == cursorIndex) return
        cursorIndex = next
        if (reveal) {
            viewport.ensureRowVisible(
                geometry.rowTopWorld(next),
                geometry.rowBottomWorld(next),
                canvas.height,
                margin = JBUI.scale(24).toDouble(),
            )
            notifyViewportChanged()
        }
        updateStatus()
        updateSidePanels()
        canvas.repaint()
        remembered.cursor = cursorPath
    }

    fun fitToView() {
        val contentHeight = geometry.rowLayout().totalHeight
        // The summary and cards keep their screen size when zooming out, so refine the fit a few times.
        repeat(3) {
            val scale = treeCanvasCardScale(viewport.zoom)
            val left = maxOf(summaryFloat.laneScreenWidth(scale), geometry.metricLaneWorldWidth() * viewport.zoom)
            val railWidth = rail?.takeIf { isRailVisible }?.let { it.baseWidth * scale / viewport.zoom } ?: 0.0
            val right = if (railWidth > 0.0) railStartWorldX() + railWidth else geometry.treeRightWorldX()
            viewport.fitToBounds(right, contentHeight, (canvas.width - left.roundToInt()).coerceAtLeast(1), canvas.height, padding = 0.0)
            viewport.panX += left
        }
        zoomLabel.text = zoomText()
        notifyViewportChanged()
        canvas.repaint()
    }

    fun zoomTo(
        targetZoom: Double,
        anchor: Point? = null,
    ) {
        val sx = anchor?.x?.toDouble() ?: (canvas.width / 2.0)
        val sy = anchor?.y?.toDouble() ?: (canvas.height / 2.0)
        viewport.zoomAround(sx, sy, targetZoom)
        zoomLabel.text = zoomText()
        notifyViewportChanged()
        canvas.repaint()
    }

    fun resetView() {
        resetViewport()
        zoomLabel.text = zoomText()
        notifyViewportChanged()
        canvas.repaint()
    }

    fun rowScreenBounds(path: String): Rectangle? {
        val node = board.nodes.getOrNull(board.indexOf(path)) ?: return null
        return geometry.rowScreenBounds(node)
    }

    fun toggleScreenBounds(path: String): Rectangle? {
        val node = board.nodes.getOrNull(board.indexOf(path)) ?: return null
        return geometry.toggleScreenBounds(node)
    }

    fun connectionButtonScreenBounds(path: String): Rectangle? = actionScreenBounds(path, TreeRowAction.CONNECTIONS)

    fun focusButtonScreenBounds(path: String): Rectangle? = actionScreenBounds(path, TreeRowAction.FOCUS)

    fun briefButtonScreenBounds(path: String): Rectangle? = actionScreenBounds(path, TreeRowAction.BRIEF)

    fun summaryButtonScreenBounds(path: String): Rectangle? = actionScreenBounds(path, TreeRowAction.SUMMARY)

    fun viewedButtonScreenBounds(path: String): Rectangle? = actionScreenBounds(path, TreeRowAction.VIEWED)

    private fun actionScreenBounds(
        path: String,
        action: TreeRowAction,
    ): Rectangle? = board.nodes.getOrNull(board.indexOf(path))?.let { geometry.actionBounds(it, action) }

    fun summaryBlockScreenBounds(path: String): Rectangle? =
        board.nodes.getOrNull(board.indexOf(path))?.let(geometry::summaryBlockScreenBounds)

    internal fun briefStartScreenX(path: String): Int? = board.nodes.getOrNull(board.indexOf(path))?.let(geometry::briefStartScreenX)

    private fun readViewedPaths(): Set<String> =
        content.reviewed
            ?.let { marks ->
                content.chart.files(content.chart.root.path).mapNotNullTo(HashSet()) { it.path.takeIf(marks::isReviewed) }
            }.orEmpty()

    /** Keeps Charts synchronized when a mark changes in another review view. */
    fun refreshViewed() {
        if (viewedRevision == content.reviewed?.revision) return
        viewedRevision = content.reviewed?.revision
        if (scope.viewed(readViewedPaths())) rebuildBoard(cursorPath) else canvas.repaint()
    }

    private fun canMarkViewed(node: TreeBoardNode): Boolean = actions.markViewed != null && content.reviewed != null && node.entry.files > 0

    private fun isViewed(node: TreeBoardNode): Boolean = scope.isViewed(node.entry)

    private fun toggleViewed(node: TreeBoardNode) {
        val paths = scope.viewedTargets(node.entry)
        if (paths.isEmpty()) return
        actions.markViewed?.invoke(paths, !isViewed(node))
        refreshViewed()
    }

    private fun runRowAction(
        action: TreeRowAction,
        node: TreeBoardNode,
    ) {
        val path = node.entry.path
        when (action) {
            TreeRowAction.CONNECTIONS -> actions.toggleConnections?.invoke(path)
            TreeRowAction.FOCUS -> actions.toggleFocus?.invoke(path, node.entry.directory)
            TreeRowAction.BRIEF -> actions.toggleBriefs?.invoke(path)
            TreeRowAction.SUMMARY -> toggleSummary(path)
            TreeRowAction.PREVIEW -> togglePreview(path)
            TreeRowAction.VIEWED -> toggleViewed(node)
        }
    }

    /** Whether [action] is in effect on [node]'s row, so that running it undoes it. */
    private fun isRowActionOn(
        action: TreeRowAction,
        node: TreeBoardNode,
    ): Boolean {
        val path = node.entry.path
        return when (action) {
            TreeRowAction.CONNECTIONS -> connectionSelection?.path == path
            TreeRowAction.FOCUS -> focusSelection?.path == path
            TreeRowAction.BRIEF -> requestedBriefPath == path
            TreeRowAction.SUMMARY -> path in expandedSummaryPaths
            TreeRowAction.PREVIEW -> sourcePreview.pinned?.path == path
            TreeRowAction.VIEWED -> isViewed(node)
        }
    }

    private fun visibleSources(path: String): List<ReviewSource> = scope.visibleSources(path)

    private fun visibleFilePaths(directory: String): List<String> = visibleSources(directory).map { it.path }

    private fun rebuildBoard(preferredCursorPath: String?) {
        val previousHover = hoveredPath
        val scopeChanged = scope.rebuild()
        cursorIndex = cursorIndexFor(preferredCursorPath)
        hoveredIndex = board.indexOf(previousHover)
        updateStatus()
        updateConnectionStatus()
        updateFocusStatus()
        updateGroupHighlight()
        canvas.invalidateRowLayout()
        syncRailPlacements()
        if (scopeChanged) {
            sourcePreview.release()
            val pinned = sourcePreview.pinned
            if (pinned != null && visibleSources(pinned.path).isEmpty()) sourcePreview.pin(null)
        }
        updateSidePanels()
        if (scopeChanged) sourcePreview.restore()
        canvas.repaint()
        remembered.cursor = cursorPath
    }

    private fun cursorIndexFor(path: String?): Int = scope.cursorIndexFor(path)

    private fun clearTreeSelection() {
        val hadCursor = cursorIndex >= 0
        cursorIndex = -1
        hoveredIndex = -1
        if (hadCursor) remembered.cursor = null
        if (focusSelection != null) actions.clearFocus?.invoke() ?: run { focusSelection = null }
        updateStatus()
        updateSidePanels()
        canvas.repaint()
    }

    private fun clearSelection() {
        hoverRailCard(null)
        selectRailCard(null)
        clearTreeSelection()
    }

    private fun hoverRailCard(card: TreeRailCard?) {
        if (!railSelection.hover(card)) return
        updateGroupHighlight()
        updateSidePanels()
        canvas.repaint()
    }

    private fun toggleRailCardSelection(card: TreeRailCard) {
        selectRailCard(card.key.takeUnless { it == railSelection.selectedKey })
        if (railSelection.selectedKey != null && canvas.height > 0) {
            val targets =
                (railSelection.highlight?.matchingRows.orEmpty() + railSelection.highlight?.collapsedContainers.orEmpty())
                    .sorted()
            val anyVisible =
                targets.any { idx ->
                    val top = viewport.worldToScreenY(geometry.rowTopWorld(idx))
                    val bottom = viewport.worldToScreenY(geometry.rowBottomWorld(idx))
                    bottom > 0.0 && top < canvas.height
                }
            if (!anyVisible && targets.isNotEmpty()) {
                val first = targets.first()
                viewport.ensureRowVisible(
                    geometry.rowTopWorld(first),
                    geometry.rowBottomWorld(first),
                    canvas.height,
                    margin = JBUI.scale(24).toDouble(),
                )
                notifyViewportChanged()
            }
        }
    }

    private fun selectRailCard(key: String?) {
        if (!railSelection.select(key)) return
        updateGroupHighlight()
        updateSidePanels()
        canvas.repaint()
    }

    /** Horizontal pan of a reset board: leaves room for whichever left lane is wider (metric column or summary). */
    private fun homePanX(): Double = maxOf(summaryFloat.laneScreenWidth(1.0), geometry.metricLaneWorldWidth())

    fun dismissSummary() {
        if (!summaryFloat.dismiss()) return
        updateShowSummaryButton()
        positionSummary()
        canvas.repaint()
    }

    fun showSummaryCard() {
        if (!summaryFloat.restore()) return
        updateShowSummaryButton()
        updateSidePanels()
        canvas.repaint()
    }

    fun resetSummaryPosition() {
        if (!summaryFloat.unpin()) return
        val minPanX = summaryFloat.laneScreenWidth(treeCanvasCardScale(viewport.zoom))
        if (viewport.panX < minPanX) {
            viewport.panX = minPanX
            notifyViewportChanged()
            canvas.repaint()
        } else {
            positionSummary()
        }
    }

    private fun updateShowSummaryButton() {
        val available = summaryFloat.available
        summaryCardToggle.isVisible = available
        summaryCardToggle.isSelected = available && !summaryFloat.dismissed
    }

    private fun resetViewport() {
        viewport.reset()
        viewport.panX = homePanX()
    }

    /** World x of the innermost card column: past the tree's widest row, with a gap that keeps its screen size. */
    private fun railStartWorldX(): Double =
        geometry.treeRightWorldX() + JBUI.scale(TreeBoardRail.TREE_GAP) * treeCanvasCardScale(viewport.zoom) / viewport.zoom

    /** Places the floating summary at its custom canvas location or beside the tree, or hides it. */
    internal fun positionSummary() = summaryFloat.position()

    /** The menu of what the floating summary card shows: its row's menu, or its Topic or Group card's, Context… first. */
    private fun summaryCardMenu(): JPopupMenu? =
        when (val anchor = summaryAnchor) {
            null -> null
            is SummaryAnchor.Row -> board.nodes.getOrNull(anchor.index)?.let { node -> actions.contextMenu?.invoke(node.entry) }
            is SummaryAnchor.Card ->
                content.railModel?.cardByKey(anchor.key)?.let { card ->
                    val panel = summaryPanel ?: return null
                    actions.railContextMenu?.invoke(card, RelativePoint(panel, Point(0, panel.height)))
                }
        }?.takeIf { it.componentCount > 0 }

    private fun summaryAnchorScreenY(): Pair<Double, Double>? =
        when (val anchor = summaryAnchor) {
            null -> null
            is SummaryAnchor.Row ->
                anchor.index.takeIf { it in board.nodes.indices }?.let {
                    viewport.worldToScreenY(geometry.rowTopWorld(it)) to viewport.worldToScreenY(geometry.rowHeaderBottomWorld(it))
                }
            is SummaryAnchor.Card ->
                rail?.anchorBounds(anchor.key, canvas.height)?.let {
                    it.y.toDouble() to (it.y + it.height).toDouble()
                }
        }

    private fun updateRailToggleButton() {
        val visible = railSelection.visible
        railToggleButton.isVisible = rail != null && railModeSelector == null
        railToggleButton.isSelected = visible
        railToggleButton.toolTipText =
            if (visible) "Hide the ${content.railMode.plural} rail" else "Show the ${content.railMode.plural} rail"
        railModeSelector?.selected = if (visible) content.railMode else null
        railLevelSelector?.isEnabled = visible
    }

    fun toggleRailVisible() {
        if (rail == null) return
        railSelection.show(!railSelection.visible)
        updateShowSummaryButton()
        updateRailToggleButton()
        rebuildBoard(cursorPath)
    }

    private fun syncRailPlacements() {
        val model = content.railModel ?: return
        val placements = computeTreeRailPlacements(model, board, ::visibleFilePaths)
        rail?.setPlacements(placements)
    }

    private fun updateGroupHighlight() = railSelection.updateHighlight(board, ::visibleFilePaths)

    private fun updateSidePanels() {
        val hoveredNode = board.nodes.getOrNull(hoveredIndex)
        val cursorNode = board.nodes.getOrNull(cursorIndex)
        val selectedCard = railSelection.selectedCard
        val hoveredCard = railSelection.hoveredCard
        val (display, anchor) =
            when {
                hoveredCard != null -> railSummaryDisplay(hoveredCard) to SummaryAnchor.Card(hoveredCard.key)
                hoveredNode != null -> nodeSummaryDisplay(hoveredNode) to SummaryAnchor.Row(hoveredNode.index)
                selectedCard != null -> railSummaryDisplay(selectedCard) to SummaryAnchor.Card(selectedCard.key)
                cursorNode != null -> nodeSummaryDisplay(cursorNode) to SummaryAnchor.Row(cursorNode.index)
                else -> null to null
            }
        summaryAnchor = anchor
        summaryPanel?.show(display)
        if (isRailVisible) {
            val matching = railSelection.matchingKeys(hoveredNode ?: cursorNode, ::visibleFilePaths)
            rail?.updateHighlights(railSelection.hovered?.key, railSelection.selectedKey, matching)
        }
        positionSummary()
        syncSourcePreview()
    }

    private fun railSummaryDisplay(card: TreeRailCard): TreeSummaryDisplay =
        treeRailSummary(card, content.railModel?.mode ?: content.railMode, DocumentColumnsPanel::accent)

    private fun nodeSummaryDisplay(node: TreeBoardNode): TreeSummaryDisplay =
        treeNodeSummary(
            node,
            content.rootLabel,
            content.diffMode,
            content.nodeSummaries[node.entry.path],
            content.railModel,
            folderFiles = ::visibleFilePaths,
            accent = DocumentColumnsPanel::accent,
        )

    private fun updateStatus() {
        val root = board.nodes.first().entry
        totalLabel.text = treeTotalText(metric, root)
        val node = board.nodes.getOrNull(hoveredIndex) ?: board.nodes.getOrNull(cursorIndex)
        statusLabel.text = treeRowStatus(metric, content.rootLabel, noUnviewedFiles(), board.nodes.isEmpty(), node)
        statusLabel.toolTipText = statusLabel.text
        describe(root)
        if (connectionSelection == null && focusSelection == null) updateDetailsCard()
    }

    /** Keeps the accessible description in step with the keyboard cursor, which screen readers follow. */
    private fun describe(root: ReviewLineChart.Entry) {
        val node = board.nodes.getOrNull(cursorIndex)
        getAccessibleContext().accessibleDescription =
            treeBoardDescription(metric, content.rootLabel, noUnviewedFiles(), node, cursorIndex, board.nodes.size, root)
    }

    private fun updateConnectionStatus() {
        val selection = connectionSelection
        connectionStatus.text = treeConnectionStatus(selection, briefs) { board.indexOf(it) >= 0 }
        connectionStatus.toolTipText = treeConnectionTooltip(selection, connectionStatus.text)
        updateDetailsCard()
    }

    private fun updateFocusStatus() {
        focusStatus.text = treeFocusStatus(focusSelection) { scope.hiddenOutsideFolds(it) }
        focusStatus.toolTipText = focusStatus.text.takeIf { it.isNotEmpty() }
        updateDetailsCard()
    }

    private fun noUnviewedFiles(): Boolean = scope.noUnviewedFiles

    private fun activeDetailsStatus(): JLabel =
        when {
            noUnviewedFiles() -> statusLabel
            connectionSelection != null -> connectionStatus
            focusSelection != null -> focusStatus
            else -> statusLabel
        }

    private fun updateDetailsCard() {
        val active = activeDetailsStatus()
        details.isVisible = !active.text.isNullOrEmpty()
        (details.layout as CardLayout).show(details, active.name)
        huds.positionStatus()
    }

    private fun notifyViewportChanged() {
        // Like the source preview, the link window stays docked and steady while the board pans and zooms.
        connections.invalidateRoutes()
        remembered.zoom = viewport.zoom
        remembered.panX = viewport.panX
        remembered.panY = viewport.panY
        positionSummary()
    }

    private fun zoomText() = "${(viewport.zoom * 100).roundToInt()}%"

    /** Opens the file, or folds or unfolds the directory, at row [index]; does nothing without a row. */
    private fun activate(index: Int) {
        val node = board.nodes.getOrNull(index) ?: return
        if (!node.entry.directory) {
            actions.open(node.entry.path)
        } else if (node.collapsible) {
            toggleCollapsed(node.entry.path)
        }
    }

    private fun panHorizontally(dx: Double) {
        viewport.panX += dx
        notifyViewportChanged()
        canvas.repaint()
    }

    /** Escape: an open link window or a pinned preview closes first; the next Escape clears the selection. */
    private fun escape() {
        when {
            connectionPreview.activePanel != null -> connectionPreview.dismiss()
            sourcePreview.pinned != null -> sourcePreview.dismiss()
            else -> clearSelection()
        }
    }

    private fun focusedMenuTarget(): TreeMenuTarget? {
        board.nodes.getOrNull(cursorIndex)?.let { node ->
            return TreeMenuTarget(geometry.rowScreenBounds(node)) { canvas.rowMenu(node) }
        }
        val card = railSelection.selectedCard
        if (card != null) {
            return TreeMenuTarget(rail?.anchorBounds(card.key, canvas.height)) { at ->
                actions.railContextMenu?.invoke(card, at)?.takeIf { it.componentCount > 0 }
            }
        }
        return null
    }

    private inner class Keys : TreeBoardKeyTarget {
        override val canvas get() = this@TreeBoardPanel.canvas
        override val board get() = this@TreeBoardPanel.board
        override val cursorIndex get() = this@TreeBoardPanel.cursorIndex
        override val zoom get() = viewport.zoom
        override val previewHasFocus get() = sourcePreview.hasFocus() || connectionPreview.hasFocus()

        override fun moveCursor(index: Int) = this@TreeBoardPanel.moveCursor(index)

        override fun toggleCollapsed(path: String) = this@TreeBoardPanel.toggleCollapsed(path)

        override fun activate(index: Int) = this@TreeBoardPanel.activate(index)

        override fun offers(action: TreeRowAction) = geometry.offers(action)

        override fun hasAction(
            node: TreeBoardNode,
            action: TreeRowAction,
        ) = geometry.hasAction(node, action)

        override fun runRowAction(
            action: TreeRowAction,
            node: TreeBoardNode,
        ) = this@TreeBoardPanel.runRowAction(action, node)

        override fun panHorizontally(dx: Double) = this@TreeBoardPanel.panHorizontally(dx)

        override fun zoomTo(zoom: Double) = this@TreeBoardPanel.zoomTo(zoom)

        override fun resetView() = this@TreeBoardPanel.resetView()

        override fun escape() = this@TreeBoardPanel.escape()

        override fun menuTarget() = focusedMenuTarget()
    }

    /** What the pointer does to the board, by what it is over. */
    private inner class Pointer : TreeBoardGestureTarget {
        override fun pressed() {
            requestFocusInWindow()
        }

        override fun hover(point: Point) {
            sourcePreview.pointerMoved(point)
            connectionPreview.pointerMoved(point)
            val target = hits.targetAt(point)
            val cardHit = (target as? TreeBoardTarget.RailCard)?.placement
            val linkHit = (target as? TreeBoardTarget.SummaryLink)?.hit
            val nextHover = (target as? TreeBoardTarget.OnRow)?.node?.index ?: -1
            val route = (target as? TreeBoardTarget.Connection)?.route
            if (nextHover != hoveredIndex || route != connections.hovered || linkHit != summaries.hovered) {
                summaries.hovered = linkHit
                connections.hovered = route
                val hoverChanged = nextHover != hoveredIndex
                hoveredIndex = nextHover
                updateStatus()
                if (hoverChanged && railSelection.hovered == cardHit?.card) updateSidePanels()
                if (hoverChanged) syncSourcePreview()
                canvas.repaint()
            }
            hoverRailCard(cardHit?.card)
            connectionPreview.track(route?.let(connections::target))
            canvas.cursor =
                if (target != TreeBoardTarget.Empty) {
                    Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                } else {
                    Cursor.getDefaultCursor()
                }
        }

        override fun exit(point: Point) {
            connectionPreview.track(null)
            // Moving onto the floating summary keeps what it shows, so its links stay reachable.
            if (summaryPanel?.let { it.isVisible && it.bounds.contains(point) } == true) return
            // The same holds for the source preview, so the reader can scroll it.
            if (sourcePreview.shown?.let { it.isVisible && it.bounds.contains(point) } == true) return
            if (connectionPreview.activePanel?.let { it.isVisible && it.bounds.contains(point) } == true) return
            if (listOf(zoomHud, statusHud, focusChip).any { it.isVisible && it.bounds.contains(point) }) return
            hoverRailCard(null)
            if (hoveredIndex != -1 || connections.hovered != null || summaries.hovered != null) {
                summaries.hovered = null
                connections.hovered = null
                val hoverChanged = hoveredIndex != -1
                hoveredIndex = -1
                updateStatus()
                if (hoverChanged) updateSidePanels()
                canvas.repaint()
            }
            canvas.cursor = Cursor.getDefaultCursor()
        }

        override fun click(
            event: MouseEvent,
            pointerMoved: Boolean,
        ) {
            val single = event.clickCount == 1
            when (val target = hits.targetAt(event.point)) {
                is TreeBoardTarget.RailCard -> {
                    if (single && !pointerMoved) {
                        clearTreeSelection()
                        toggleRailCardSelection(target.placement.card)
                    }
                }
                is TreeBoardTarget.SummaryLink -> {
                    if (single) {
                        summaryLinks.follower(target.hit.text)?.activate(
                            target.hit.match.link,
                            event.point,
                            shift = event.isShiftDown,
                            inEditor = event.isControlDown || event.isMetaDown,
                        )
                    }
                }
                is TreeBoardTarget.RowAction -> {
                    moveCursor(target.node.index, reveal = false)
                    if (single) runRowAction(target.action, target.node)
                }
                is TreeBoardTarget.FoldToggle -> {
                    moveCursor(target.node.index, reveal = false)
                    toggleCollapsed(target.node.entry.path)
                }
                is TreeBoardTarget.Row -> {
                    moveCursor(target.node.index, reveal = false)
                    if (event.clickCount >= 2) activate(target.node.index)
                }
                is TreeBoardTarget.Connection -> {
                    if (single && !pointerMoved && !previewConnection(target.route)) clickBackground(event.point)
                }
                TreeBoardTarget.Empty -> if (single && !pointerMoved) clickBackground(event.point)
            }
        }

        /** Clears the selection, unless the click was on a row's summary block or the floating summary. */
        private fun clickBackground(point: Point) {
            val row = board.nodes.getOrNull(geometry.rowIndexAtWorldY(viewport.screenToWorldY(point.y.toDouble())))
            if (row?.let(geometry::summaryBlockScreenBounds)?.contains(point) != true &&
                summaryPanel?.let { it.isVisible && it.bounds.contains(point) } != true
            ) {
                clearSelection()
            }
        }

        override fun popup(event: MouseEvent): Boolean =
            when (val target = hits.targetAt(event.point)) {
                is TreeBoardTarget.RailCard -> showRailCardPopup(target.placement.card, event)
                is TreeBoardTarget.SummaryLink -> {
                    connectionPreview.hide()
                    showSummaryLinkPopup(target.hit, event)
                }
                is TreeBoardTarget.OnRow -> showRowPopup(target.node, event)
                is TreeBoardTarget.Connection -> activateConnection(target.route, event)
                TreeBoardTarget.Empty -> false
            }

        private fun showRailCardPopup(
            card: TreeRailCard,
            e: MouseEvent,
        ): Boolean {
            connectionPreview.hide()
            val menu =
                actions.railContextMenu
                    ?.invoke(card, RelativePoint(canvas, e.point))
                    ?.takeIf { it.componentCount > 0 } ?: return false
            clearTreeSelection()
            selectRailCard(card.key)
            menu.show(canvas, e.x, e.y)
            return true
        }

        private fun showRowPopup(
            node: TreeBoardNode,
            e: MouseEvent,
        ): Boolean {
            moveCursor(node.index, reveal = false)
            val menu = canvas.rowMenu(node) ?: return false
            menu.show(canvas, e.x, e.y)
            return true
        }

        private fun showSummaryLinkPopup(
            hit: SummaryLinkHit,
            e: MouseEvent,
        ): Boolean {
            val follower = summaryLinks.follower(hit.text) ?: return false
            val link = hit.match.link
            val menu = JPopupMenu()
            follower.addMenuItems(menu, link, e.point, hasSelection = false)
            val primary = link.primaryPath
            if (link.kind == ReportTargetKind.FILE && primary != null && !link.isAmbiguous) {
                actions.summaryFileMenuItems?.invoke(primary, link.lines)?.forEach(menu::add)
            }
            if (menu.componentCount == 0) return false
            menu.show(canvas, e.x, e.y)
            return true
        }

        private fun previewConnection(route: ConnectionRoute): Boolean {
            val site = connections.siteFor(route) ?: return false
            connectionPreview.togglePin(connections.target(route, site))
            return true
        }

        private fun activateConnection(
            route: ConnectionRoute,
            event: MouseEvent,
        ): Boolean {
            val site = connections.siteFor(route) ?: return false
            actions.openConnection?.invoke(route.from, route.to, site, RelativePoint(event))
            return true
        }

        override fun viewportMoved() {
            notifyViewportChanged()
            canvas.repaint()
        }

        override fun zoomTo(
            zoom: Double,
            anchor: Point,
        ) = this@TreeBoardPanel.zoomTo(zoom, anchor)
    }

    private inner class State : TreeBoardState {
        override val chart get() = content.chart
        override val rootLabel get() = content.rootLabel
        override val scope get() = this@TreeBoardPanel.scope
        override val viewport get() = this@TreeBoardPanel.viewport
        override val accentColor get() = this@TreeBoardPanel.accentColor
        override val cursorIndex get() = this@TreeBoardPanel.cursorIndex
        override val hoveredIndex get() = this@TreeBoardPanel.hoveredIndex
        override val focusSelection get() = this@TreeBoardPanel.focusSelection
        override val connectionSelection get() = this@TreeBoardPanel.connectionSelection
        override val briefs get() = this@TreeBoardPanel.briefs
        override val pinnedPreviewPath get() = this@TreeBoardPanel.pinnedPreviewPath
        override val fileSummaries get() = content.fileSummaries
        override val expandedSummaryPaths get() = this@TreeBoardPanel.expandedSummaryPaths
        override val isRailVisible get() = this@TreeBoardPanel.isRailVisible
        override val activeRailFamily get() = activeRailCard?.family
        override val groupHighlight get() = railSelection.highlight
        override val requestedBriefPath get() = this@TreeBoardPanel.requestedBriefPath
        override val shownPreviewPath get() = sourcePreview.shownTarget?.path
        override val numberColor get() = this@TreeBoardPanel.numberColor
        override val offersFocus get() = actions.toggleFocus != null
        override val offersConnections get() = actions.toggleConnections != null
        override val offersBriefs get() = actions.toggleBriefs != null

        override fun railFamily(path: String) = if (isRailVisible) content.railModel?.fileFamilies?.get(path) else null

        override fun canMarkViewed(node: TreeBoardNode) = this@TreeBoardPanel.canMarkViewed(node)

        override fun isViewed(node: TreeBoardNode) = this@TreeBoardPanel.isViewed(node)
    }

    internal inner class TreeBoardCanvas : JComponent() {
        fun briefSegments(path: String): List<BriefSegment> = geometry.briefSegments(path)

        fun previewButtonBounds(node: TreeBoardNode): Rectangle? = geometry.actionBounds(node, TreeRowAction.PREVIEW)

        fun invalidateRowLayout() {
            geometry.invalidateLayout()
            invalidateRowWidth()
        }

        fun invalidateRowWidth() {
            geometry.invalidateWidths()
            connections.invalidateWidths()
        }

        /** Places the floating summary, source preview, and canvas HUDs whenever the canvas is laid out. */
        override fun doLayout() {
            positionSummary()
            sourcePreview.position()
            connectionPreview.position()
            huds.position()
        }

        init {
            name = "charts-tree-canvas"
            isOpaque = true
            toolTipText = ""
            layout = null

            val mouse = TreeBoardGestures(this, viewport, Pointer())
            addMouseListener(mouse)
            addMouseMotionListener(mouse)
            addMouseWheelListener(mouse)
        }

        /** The menu of a row, as a right click or the menu key shows it: its Context… first, then marking it viewed. */
        fun rowMenu(node: TreeBoardNode): JPopupMenu? {
            val menu = actions.contextMenu?.invoke(node.entry) ?: JPopupMenu()
            if (canMarkViewed(node)) {
                if (menu.componentCount > 0) menu.addSeparator()
                menu.add(
                    JMenuItem(treeViewedActionLabel(isViewed(node), node.entry.directory)).apply {
                        addActionListener { toggleViewed(node) }
                    },
                )
            }
            return menu.takeIf { it.componentCount > 0 }
        }

        override fun getToolTipText(event: MouseEvent): String? {
            rail?.takeIf { isRailVisible }?.hitTest(event.point)?.let { return rail.tooltip(it) }
            return when (val target = hits.targetAt(event.point)) {
                is TreeBoardTarget.SummaryLink ->
                    summaryLinks.follower(target.hit.text)?.tooltip(target.hit.match.link)
                        ?: linkTooltip(target.hit.match.link, inReviewScope = false, isDiffReview = content.diffMode)
                is TreeBoardTarget.Connection ->
                    "${target.route.from} → ${target.route.to} · Click to inspect snippets · Right-click for context"
                is TreeBoardTarget.RowAction ->
                    treeRowActionTooltip(
                        target.action,
                        isRowActionOn(target.action, target.node),
                        target.node.entry.directory,
                        content.diffMode,
                    )
                is TreeBoardTarget.OnRow -> treeRowTooltip(metric, content.rootLabel, target.node)
                is TreeBoardTarget.RailCard, TreeBoardTarget.Empty -> null
            }
        }

        override fun paintComponent(graphics: Graphics) {
            val g = graphics.create() as Graphics2D
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                UISettings.setupAntialiasing(g)

                g.color = TreeBoardPalette.canvas
                g.fillRect(0, 0, width, height)

                rowPainter.paintGrid(g, width, height)

                if (board.nodes.isEmpty()) {
                    g.font = JBFont.label()
                    g.color = UIUtil.getContextHelpForeground()
                    val msg = if (metric.hidesEmpty) "No ${metric.plural} in scope" else "No files in scope"
                    g.drawString(msg, JBUI.scale(24), JBUI.scale(36))
                    return
                }

                val worldTop = viewport.screenToWorldY(0.0)
                val worldBottom = viewport.screenToWorldY(height.toDouble())
                val visibleRange = geometry.visibleRowRange(worldTop, worldBottom)
                if (visibleRange.isEmpty()) {
                    paintRail(g)
                    return
                }
                rowPainter.paint(g, visibleRange, focused = this@TreeBoardPanel.isFocusOwner)
                connections.paint(g, height, connectionPreview.activePair)
                paintRail(g)
                paintDockedPointer(g)
                paintSummaryShadow(g)
            } finally {
                g.dispose()
            }
        }

        /** The floating summary card is a child painted after the canvas; its shadow goes beneath it. */
        private fun paintSummaryShadow(g: Graphics2D) {
            val panel = summaryPanel?.takeIf { it.isVisible } ?: return
            TreeBoardPalette.paintShadow(g, panel.bounds, JBUI.scale(6).toDouble(), JBUI.scale(8))
        }

        private fun paintRail(g: Graphics2D) {
            if (isRailVisible) rail?.paint(g, width, height)
        }

        /** Points the docked window's notch at the row it shows: the link window's, or the source preview's. */
        private fun paintDockedPointer(g: Graphics2D) {
            connectionPreview.activePanel?.takeIf { it.isVisible }?.let {
                val placement = connectionPreview.placement ?: return
                val anchor = connectionPreview.anchor() ?: return
                return paintPreviewPointer(g, placement, anchor.centerY, pointerColor(connectionPreview.isPinned))
            }
            val panel = sourcePreview.shown?.takeIf { it.isVisible } ?: return
            val placement = sourcePreview.placement ?: return
            val index = board.indexOf(panel.target.path).takeIf { it >= 0 } ?: return
            val centerY = viewport.worldToScreenY(geometry.rowCenterWorld(index))
            paintPreviewPointer(g, placement, centerY, pointerColor(sourcePreview.pinned != null))
        }

        private fun pointerColor(pinned: Boolean): Color = if (pinned) accentColor else JBColor.border()
    }
}
