package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.context.installContextKeys
import dev.insight.review.LineChartMetric
import dev.insight.review.LineLinkMatch
import dev.insight.review.PreviewPlacement
import dev.insight.review.PreviewSide
import dev.insight.review.ReportTargetKind
import dev.insight.review.ReviewLineChart
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewTreeBoard
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryLinkSpan
import dev.insight.review.TreeBoardGroupHighlight
import dev.insight.review.TreeBoardNode
import dev.insight.review.TreeBoardScope
import dev.insight.review.TreeBoardViewport
import dev.insight.review.TreeBrief
import dev.insight.review.TreeBriefs
import dev.insight.review.TreeConnectionSite
import dev.insight.review.TreeFileConnections
import dev.insight.review.TreeFocusLinks
import dev.insight.review.TreeRailCard
import dev.insight.review.TreeRailMode
import dev.insight.review.TreeRailModel
import dev.insight.review.TreeRailPlacement
import dev.insight.review.WrappedSummaryLine
import dev.insight.review.clampedFloatingCardOrigin
import dev.insight.review.computeTreeRailPlacements
import dev.insight.review.dotLeader
import dev.insight.review.floatingCardTop
import dev.insight.review.lineLinkSpans
import dev.insight.review.linkTooltip
import dev.insight.review.treeCanvasCardScale
import dev.insight.review.wrapSummaryText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.awt.BasicStroke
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
import java.awt.Polygon
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import java.util.Locale
import javax.swing.AbstractAction
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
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

private data class SummaryText(
    val path: String,
    val text: String,
)

private data class ConnectionRoute(
    val from: String,
    val to: String,
    val outgoing: Boolean,
    val x1: Double,
    val y1: Double,
    val bend: Double,
    val x2: Double,
    val y2: Double,
) {
    fun distanceSq(point: Point): Double {
        val x = point.x.toDouble()
        val y = point.y.toDouble()
        return minOf(
            Line2D.ptSegDistSq(x1, y1, bend, y1, x, y),
            Line2D.ptSegDistSq(bend, y1, bend, y2, x, y),
            Line2D.ptSegDistSq(bend, y2, x2, y2, x, y),
        )
    }
}

/**
 * A pannable, zoomable whole-project tree board with foldable directories, a keyboard/mouse cursor, and branch
 * highlighting for the active and hovered paths.
 */
internal class TreeBoardPanel(
    private val chart: ReviewLineChart,
    private val rootLabel: String,
    private val open: (String) -> Unit,
    private val contextMenu: ((ReviewLineChart.Entry) -> JPopupMenu)? = null,
    collapsed: Set<String> = emptySet(),
    private val collapsedChanged: (Set<String>) -> Unit = {},
    cursorPath: String? = "",
    private val cursorChanged: (String?) -> Unit = {},
    initialZoom: Double = 1.0,
    initialPanX: Double? = null,
    initialPanY: Double = 0.0,
    private val viewportChanged: (Double, Double, Double) -> Unit = { _, _, _ -> },
    private val toggleConnections: ((String) -> Unit)? = null,
    private val openConnection: ((String, String, TreeConnectionSite, RelativePoint) -> Unit)? = null,
    private val openAt: ((String, Int) -> Unit)? = null,
    private val project: Project? = null,
    /** Writes the link window's one-line briefs, shared with the Tree's link briefs; null hides Summarize. */
    connectionBriefing: TreeConnectionBriefing? = null,
    initialFocusSelection: TreeFocusSelection? = null,
    private val toggleFocus: ((String, Boolean) -> Unit)? = null,
    private val clearFocus: (() -> Unit)? = null,
    /** Briefs a file and each of its links beside the Tree rows, or hides them; null hides the control. */
    private val toggleBriefs: ((String) -> Unit)? = null,
    private val fileSummaries: Map<String, String> = emptyMap(),
    expandedSummaries: Set<String> = emptySet(),
    private val expandedSummariesChanged: (Set<String>, Boolean) -> Unit = { _, _ -> },
    private val diffMode: Boolean = false,
    private val summaryLinkNavigator: ((String) -> ContextualLinkedTextNavigator)? = null,
    private val summaryFileMenuItems: ((String, IntRange?) -> List<JMenuItem>)? = null,
    private val nodeSummaries: Map<String, String> = fileSummaries,
    private val railModel: TreeRailModel? = null,
    allowGroupingRail: Boolean = false,
    private val railMode: TreeRailMode = TreeRailMode.TOPICS,
    railModeChanged: (TreeRailMode) -> Unit = {},
    railLevel: Int? = null,
    railLevelChanged: (Int?) -> Unit = {},
    initialSelectedRailKey: String? = null,
    private val selectedRailKeyChanged: (String?) -> Unit = {},
    initialRailVisible: Boolean = true,
    private val railVisibleChanged: (Boolean) -> Unit = {},
    showEmptyRail: Boolean = false,
    summaryLinkContext: ((String?, List<String>) -> SummaryTextLinkContext?)? = null,
    private val railContextMenu: ((TreeRailCard, RelativePoint) -> JPopupMenu)? = null,
    /** Whether the floating source or diff preview follows the hovered or active row. */
    sourcePreview: Boolean = false,
    sourcePreviewChanged: (Boolean) -> Unit = {},
    /** The row whose preview stays open whatever is hovered, even while following is off. */
    initialPinnedPreview: String? = null,
    pinnedPreviewChanged: (String?) -> Unit = {},
    /** The preview's width once the reader resized it; null picks one from the board's width. */
    previewWidth: Int? = null,
    previewWidthChanged: (Int) -> Unit = {},
    /** Builds a preview's viewer; null uses the IDE's read-only editor or diff viewer. */
    createPreviewViewer: ((ReviewSource) -> JComponent)? = null,
    private val reviewed: ReviewedFiles? = null,
    private val markViewed: ((List<String>, Boolean) -> Unit)? = null,
    initialShowOnlyUnviewed: Boolean = false,
    private val showOnlyUnviewedChanged: (Boolean) -> Unit = {},
    initialSummaryPosition: Point? = null,
    private val summaryPositionChanged: (Point?) -> Unit = {},
    /** The review's callbacks a Context picker opened on a link snippet carries into other views; null offers the file's own scopes only. */
    private val contextHost: AtomsContextHost? = null,
) : JPanel(BorderLayout()) {
    private val metric = chart.metric
    private val numberColor: Color get() = metric.diffSeries?.let(RadarChartPanel::color) ?: UIUtil.getLabelForeground()
    private val accentColor: Color get() = metric.diffSeries?.let(RadarChartPanel::color) ?: JBUI.CurrentTheme.Focus.focusColor()

    /** Which rows show and which files the folder actions reach. */
    private val scope =
        TreeBoardScope(
            chart,
            collapsed,
            showOnlyUnviewed = initialShowOnlyUnviewed && reviewed != null,
            viewed = readViewedPaths(),
            focusFiles = initialFocusSelection?.links?.visibleFiles,
            fileOrder = { railFileOrder },
        )
    private var expandedSummaryPaths: Set<String> = expandedSummaries.intersect(fileSummaries.keys)
    private val resolvedSummaryLinks = HashMap<SummaryText, PlainTextLinks>()
    private val summaryLinkJobs = HashMap<SummaryText, Job>()
    private var listeningSummaryLinks = false
    private val summaryLinksChanged: () -> Unit = { loadSummaryLinks() }
    private var savedViewport: Triple<Double, Double, Double>? = null
    private var viewedRevision = reviewed?.revision

    private val viewport = TreeBoardViewport(initialPanX ?: 0.0, initialPanY, initialZoom)
    private var cursorIndex: Int = -1
    private var hoveredIndex: Int = -1
    private var hoveredRailCard: TreeRailCard? = null
    private var selectedRailKey: String? = initialSelectedRailKey?.takeIf { railModel?.cardByKey(it) != null }
    private var railVisible: Boolean = initialRailVisible
    private var summaryDismissed: Boolean = false
    private var summaryCustomPosition: Point? = initialSummaryPosition?.let { Point(it) }
    private var groupHighlight: TreeBoardGroupHighlight? = null

    val isSummaryCustomPositioned: Boolean get() = summaryCustomPosition != null
    val isRailVisible: Boolean get() = railVisible && rail != null
    private val railFileOrder: Map<String, Int>
        get() = if (isRailVisible) railModel?.fileOrder.orEmpty() else emptyMap()
    val activeRailCard: TreeRailCard? get() = if (isRailVisible) hoveredRailCard ?: railModel?.cardByKey(selectedRailKey) else null
    val selectedRailCardKey: String? get() = selectedRailKey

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
        if (nodeSummaries.isNotEmpty() || railModel?.cards?.isNotEmpty() == true) {
            TreeBoardSummaryPanel(
                project = project,
                linkContext = summaryLinkContext,
                onWheel = { e ->
                    canvas.dispatchEvent(SwingUtilities.convertMouseEvent(e.component, e, canvas))
                },
                onClose = { dismissSummary() },
                onMove = { x, y -> moveSummaryTo(x, y) },
                onResetPosition = { resetSummaryPosition() },
                entryMenu = if (contextMenu != null || railContextMenu != null) ({ summaryCardMenu() }) else null,
            )
        } else {
            null
        }

    /** The Topic or Group cards, painted on the canvas to the right of the tree. */
    internal val rail: TreeBoardRail? =
        if (railModel != null && (railModel.cards.isNotEmpty() || showEmptyRail)) {
            TreeBoardRail(
                model = railModel,
                metricsFor = { font -> canvas.getFontMetrics(font) },
                startX = { viewport.worldToScreenX(railStartWorldX()) },
                scale = { treeCanvasCardScale(viewport.zoom) },
                rowScreenY = { row -> viewport.worldToScreenY(rowTopWorld(row)) to viewport.worldToScreenY(rowBottomWorld(row)) },
            )
        } else {
            null
        }

    /** Whether the floating summary has anything to show and is not dismissed. */
    private val summaryEnabled: Boolean
        get() =
            !summaryDismissed &&
                summaryPanel != null &&
                (nodeSummaries.isNotEmpty() || (isRailVisible && railModel?.cards?.isNotEmpty() == true))

    private val railModeSelector: SegmentedPillControl<TreeRailMode?>? =
        if (rail != null && allowGroupingRail) {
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
                initial = if (railVisible) railMode else null,
                accentProvider = { accentColor },
            ) { chosen ->
                if (chosen == null) {
                    if (railVisible) toggleRailVisible()
                } else {
                    if (!railVisible) {
                        if (chosen != railMode) {
                            railVisible = true
                            hoveredRailCard = null
                            railVisibleChanged(true)
                            railModeChanged(chosen)
                        } else {
                            toggleRailVisible()
                        }
                    } else if (chosen != railMode) {
                        railModeChanged(chosen)
                    }
                }
            }
        } else {
            null
        }

    private val railLevelSelector: JComboBox<String>? =
        railModel?.takeIf { rail != null && it.depth > 1 }?.let { model ->
            val options = (0 until model.depth - 1).map { "Level ${it + 1}" } + "All levels"
            object : ComboBox<String>(options.toTypedArray()) {
                override fun getPreferredSize(): Dimension {
                    val base = super.getPreferredSize()
                    return Dimension(base.width, JBUI.scale(TREE_CONTROL_HEIGHT_DP))
                }
            }.apply {
                name = "charts-tree-rail-level"
                font = JBFont.small()
                isEnabled = railVisible
                selectedIndex =
                    if (railLevel == null || railLevel >= model.depth - 1) options.lastIndex else railLevel.coerceIn(0, model.depth - 2)
                toolTipText = "Show ${model.mode.plural} up to the selected depth"
                accessibleContext.accessibleName = "${model.mode.plural} depth level"
                addActionListener {
                    val nextLevel = if (selectedIndex >= model.depth - 1) null else selectedIndex
                    if (nextLevel != railLevel) railLevelChanged(nextLevel)
                }
            }
        }

    private val totalLabel =
        JLabel(totalSummaryText()).apply {
            name = "charts-tree-total"
            font = JBFont.small().asBold()
            foreground = numberColor
            toolTipText =
                "${metric.description} · Drag to pan · Ctrl/⌘+wheel to zoom · ↑↓ move, ←→ fold, Enter opens · Esc clears selection" +
                (if (toggleConnections == null) "" else " · C shows code connections") +
                (if (toggleFocus == null) "" else " · F focuses on related files") +
                (if (toggleBriefs == null) "" else " · S summarizes a file and its links") +
                (if (fileSummaries.isEmpty()) "" else " · D toggles ${if (diffMode) "diff " else ""}summary") +
                " · P pins a ${if (diffMode) "diff" else "source"} preview"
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
            isVisible = initialFocusSelection != null
            addActionListener { clearFocus?.invoke() ?: run { focusSelection = null } }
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
            selected = !summaryDismissed,
            accentProvider = { accentColor },
        ).apply {
            addActionListener { if (isSelected) showSummaryCard() else dismissSummary() }
        }

    private val railToggleButton =
        PillToggleButton(
            text = railMode.title,
            icon = AllIcons.Nodes.Tag,
            name = "charts-tree-toggle-rail",
            tooltip = "Show or hide the ${railMode.plural} rail",
            selected = railVisible,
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
                "Show the ${if (diffMode) "diff" else "source"} of the hovered or selected file or folder in a floating " +
                    "window. The eye icon on a row (or P) pins a preview, even while this is off.",
            selected = sourcePreview,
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
                showOnlyUnviewedChanged(isSelected)
            }
        }

    val controls =
        JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
            name = "charts-tree-controls"
            isOpaque = false
            add(sourcePreviewToggle)
            add(summaryCardToggle)
            add(summariesButton)
            if (reviewed != null) add(unviewedToggle)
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

    internal val canvas = TreeBoardCanvas()

    /** The floating link window on the canvas; while it shows, it holds the dock and the source preview waits. */
    internal val connectionPreview: TreeConnectionPreviewController =
        TreeConnectionPreviewController(
            host = canvas,
            openAt = openAt,
            openContext = openConnection,
            project = project,
            briefing = connectionBriefing,
            anchorBounds = { link -> canvas.connectionAnchorBounds(link) },
            escape = { requestFocusInWindow() },
            changed = {
                this.sourcePreview.yieldTo(connectionPreview.activePanel != null)
                positionHuds()
                canvas.repaint()
            },
            snippetMenu = { path, snippet, line ->
                chart.source(path)?.let { source ->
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
                    listOfNotNull(chart.source(target.path)) to 1
                }
            },
            anchorBounds = { path -> board.nodes.getOrNull(board.indexOf(path))?.let { canvas.rowScreenBounds(it) } },
            project = project,
            createViewer = createPreviewViewer,
            open = open,
            following = sourcePreview,
            width = previewWidth,
            followingChanged = { on ->
                sourcePreviewToggle.isSelected = on
                sourcePreviewChanged(on)
            },
            pinnedChanged = pinnedPreviewChanged,
            widthChanged = previewWidthChanged,
            escape = { requestFocusInWindow() },
            changed = {
                positionHuds()
                canvas.repaint()
            },
            // A window's title is its row: right-click it for the row's menu, Context… first.
            titleMenu = { path, _ -> chart.entry(path)?.let { entry -> contextMenu?.invoke(entry) }?.takeIf { it.componentCount > 0 } },
        ).also { controller ->
            sourcePreviewToggle.addActionListener { controller.setFollowing(sourcePreviewToggle.isSelected) }
        }

    var focusSelection: TreeFocusSelection? = initialFocusSelection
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
                        rowTopWorld(cursorIndex),
                        rowBottomWorld(cursorIndex),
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
            positionHuds()
            canvas.invalidateRoutes()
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
            loadSummaryLinks()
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

    private fun allSummariesShown(): Boolean = fileSummaries.isNotEmpty() && fileSummaries.keys.all { it in expandedSummaryPaths }

    private fun updateSummariesButton() {
        summariesButton.isVisible = fileSummaries.isNotEmpty()
        val shownCount = expandedSummaryPaths.count { it in fileSummaries }
        val allShown = allSummariesShown()
        summariesButton.isSelected = allShown
        summariesButton.partial = shownCount > 0 && !allShown
        val kind = if (diffMode) "diff summaries" else "file summaries"
        summariesButton.toolTipText =
            when {
                allShown -> "Hide all inline $kind (D toggles current row)"
                shownCount > 0 -> "$shownCount of ${fileSummaries.size} inline $kind shown · Click to show all (D toggles current row)"
                else -> "Show inline $kind under all summarized files (D toggles current row)"
            }
    }

    fun toggleSummary(path: String) {
        if (path !in fileSummaries) return
        expandedSummaryPaths = if (path in expandedSummaryPaths) expandedSummaryPaths - path else expandedSummaryPaths + path
        canvas.invalidateRowLayout()
        updateSummariesButton()
        expandedSummariesChanged(expandedSummaryPaths, allSummariesShown())
        loadSummaryLinks()
        canvas.repaint()
    }

    fun toggleAllSummaries() {
        if (fileSummaries.isEmpty()) return
        expandedSummaryPaths = if (allSummariesShown()) emptySet() else fileSummaries.keys.toSet()
        canvas.invalidateRowLayout()
        updateSummariesButton()
        expandedSummariesChanged(expandedSummaryPaths, allSummariesShown())
        loadSummaryLinks()
        canvas.repaint()
    }

    internal fun summaryLinksFor(path: String): List<LineLinkMatch> =
        fileSummaries[path]
            ?.let {
                resolvedSummaryLinks[SummaryText(path, it)]?.matches
            }.orEmpty()

    internal fun summaryLinkScreenBounds(
        path: String,
        match: LineLinkMatch,
    ): Rectangle? = board.nodes.getOrNull(board.indexOf(path))?.let { canvas.summaryLinkScreenBounds(it, match) }

    private fun listenSummaryLinks(on: Boolean) {
        val ownerProject = project?.takeUnless { it.isDisposed } ?: return
        if (on == listeningSummaryLinks) return
        listeningSummaryLinks = on
        val links = ownerProject.service<LinkedTextLinks>()
        if (on) links.addListener(summaryLinksChanged) else links.removeListener(summaryLinksChanged)
    }

    private fun loadSummaryLinks() {
        val ownerProject = project?.takeUnless { it.isDisposed } ?: return
        val texts =
            buildSet {
                for (path in expandedSummaryPaths) {
                    fileSummaries[path]?.let { add(SummaryText(path, it)) }
                }
                briefs?.let { current ->
                    for (path in setOf(current.path) + current.incoming.keys + current.outgoing.keys) {
                        for (segment in canvas.briefSegments(path)) {
                            if (segment.ready) add(SummaryText(path, segment.text))
                        }
                    }
                }
            }
        resolvedSummaryLinks.keys.retainAll(texts)
        for (key in summaryLinkJobs.keys - texts) summaryLinkJobs.remove(key)?.cancel()
        if (texts.isEmpty()) return
        val links = ownerProject.service<LinkedTextLinks>()
        for (key in texts) {
            val (path, text) = key
            val navigator = summaryLinkNavigator?.invoke(path)
            val defaultFile = navigator?.defaultFile() ?: path
            val extras = navigator?.extraFiles().orEmpty()
            val cached = links.cachedPlain(text, defaultFile, extras)
            if (cached != null) {
                if (resolvedSummaryLinks[key] !== cached) {
                    resolvedSummaryLinks[key] = cached
                    canvas.repaint()
                }
                continue
            }
            if (summaryLinkJobs[key]?.isActive == true) continue
            summaryLinkJobs[key] =
                links.coroutineScope.launch(Dispatchers.EDT) {
                    while (true) {
                        val next =
                            try {
                                links.findPlain(text, defaultFile, extras)
                            } catch (e: CancellationException) {
                                currentCoroutineContext().ensureActive()
                                continue
                            }
                        if (resolvedSummaryLinks[key] !== next) {
                            resolvedSummaryLinks[key] = next
                            canvas.repaint()
                        }
                        break
                    }
                }
        }
    }

    private fun summaryFollower(key: SummaryText): LinkedTextFollower? {
        val ownerProject = project?.takeUnless { it.isDisposed } ?: return null
        val links = ownerProject.service<LinkedTextLinks>()
        return LinkedTextFollower(
            ownerProject,
            links.coroutineScope,
            canvas,
            { summaryLinkNavigator?.invoke(key.path) },
            { resolvedSummaryLinks[key]?.index },
        )
    }

    fun hideConnectionPreview() = connectionPreview.hide()

    /** Closes the connection preview and releases the source preview's editors, as when the board is replaced. */
    fun releasePreviews() {
        connectionPreview.hide()
        sourcePreview.release()
    }

    override fun addNotify() {
        super.addNotify()
        listenSummaryLinks(true)
        loadSummaryLinks()
        sourcePreview.restore()
    }

    override fun removeNotify() {
        listenSummaryLinks(false)
        summaryLinkJobs.values.forEach { it.cancel() }
        summaryLinkJobs.clear()
        connectionPreview.dispose()
        sourcePreview.release()
        super.removeNotify()
    }

    private fun previewTarget(node: TreeBoardNode?): TreeSourcePreviewTarget? {
        node ?: return null
        if (node.entry.kind != ReviewLineChart.Kind.FILE && node.entry.kind != ReviewLineChart.Kind.DIRECTORY) return null
        return TreeSourcePreviewTarget(node.entry.path, node.entry.directory, if (node.depth == 0) rootLabel else node.entry.label)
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
        cursorIndex = cursorIndexFor(cursorPath)
        name = "charts-tree-board"
        isOpaque = false
        isFocusable = true
        getAccessibleContext().accessibleName = "${metric.label} tree board"

        add(canvas, BorderLayout.CENTER)
        summaryPanel?.let { panel ->
            panel.isCustomPositioned = summaryCustomPosition != null
            canvas.add(panel)
        }
        canvas.add(focusChip, 0)
        canvas.add(statusHud, 0)
        canvas.add(zoomHud, 0)
        focusChip.update(initialFocusSelection?.path)
        // A fresh board leaves room for the summary to the left of the tree.
        if (initialPanX == null) viewport.panX = homePanX()

        updateStatus()
        updateConnectionStatus()
        updateFocusStatus()
        updateSummariesButton()
        updateShowSummaryButton()
        updateRailToggleButton()
        updateGroupHighlight()
        syncRailPlacements()
        updateSidePanels()
        loadSummaryLinks()
        initialPinnedPreview?.let { path -> previewTarget(board.nodes.getOrNull(board.indexOf(path))) }?.let { this.sourcePreview.pin(it) }
        installKeys()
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
        if (!scope.focused) collapsedChanged(scope.collapsed)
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
            viewport.ensureRowVisible(rowTopWorld(next), rowBottomWorld(next), canvas.height, margin = JBUI.scale(24).toDouble())
            notifyViewportChanged()
        }
        updateStatus()
        updateSidePanels()
        canvas.repaint()
        cursorChanged(cursorPath)
    }

    fun fitToView() {
        val contentHeight = canvas.rowLayout().totalHeight
        // The summary and cards keep their screen size when zooming out, so refine the fit a few times.
        repeat(3) {
            val scale = treeCanvasCardScale(viewport.zoom)
            val left = maxOf(summaryLaneScreenWidth(scale), canvas.metricLaneWorldWidth() * viewport.zoom)
            val railWidth = rail?.takeIf { isRailVisible }?.let { it.baseWidth * scale / viewport.zoom } ?: 0.0
            val right = if (railWidth > 0.0) railStartWorldX() + railWidth else canvas.treeRightWorldX()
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
        return canvas.rowScreenBounds(node)
    }

    fun toggleScreenBounds(path: String): Rectangle? {
        val node = board.nodes.getOrNull(board.indexOf(path)) ?: return null
        return canvas.toggleScreenBounds(node)
    }

    fun connectionButtonScreenBounds(path: String): Rectangle? =
        board.nodes.getOrNull(board.indexOf(path))?.let(canvas::connectionButtonBounds)

    fun focusButtonScreenBounds(path: String): Rectangle? = board.nodes.getOrNull(board.indexOf(path))?.let(canvas::focusButtonBounds)

    fun briefButtonScreenBounds(path: String): Rectangle? = board.nodes.getOrNull(board.indexOf(path))?.let(canvas::briefButtonBounds)

    fun summaryButtonScreenBounds(path: String): Rectangle? = board.nodes.getOrNull(board.indexOf(path))?.let(canvas::summaryButtonBounds)

    fun viewedButtonScreenBounds(path: String): Rectangle? = board.nodes.getOrNull(board.indexOf(path))?.let(canvas::viewedButtonBounds)

    fun summaryBlockScreenBounds(path: String): Rectangle? =
        board.nodes.getOrNull(board.indexOf(path))?.let(canvas::summaryBlockScreenBounds)

    internal fun briefStartScreenX(path: String): Int? = board.nodes.getOrNull(board.indexOf(path))?.let(canvas::briefStartScreenX)

    private fun readViewedPaths(): Set<String> =
        reviewed
            ?.let { marks ->
                chart.files(chart.root.path).mapNotNullTo(HashSet()) { it.path.takeIf(marks::isReviewed) }
            }.orEmpty()

    /** Keeps Charts synchronized when a mark changes in another review view. */
    fun refreshViewed() {
        if (viewedRevision == reviewed?.revision) return
        viewedRevision = reviewed?.revision
        if (scope.viewed(readViewedPaths())) rebuildBoard(cursorPath) else canvas.repaint()
    }

    private fun canMarkViewed(node: TreeBoardNode): Boolean = markViewed != null && reviewed != null && node.entry.files > 0

    private fun isViewed(node: TreeBoardNode): Boolean = scope.isViewed(node.entry)

    private fun toggleViewed(node: TreeBoardNode) {
        val paths = scope.viewedTargets(node.entry)
        if (paths.isEmpty()) return
        markViewed?.invoke(paths, !isViewed(node))
        refreshViewed()
    }

    private fun visibleSources(path: String): List<ReviewSource> = scope.visibleSources(path)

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
        cursorChanged(cursorPath)
    }

    private fun cursorIndexFor(path: String?): Int = scope.cursorIndexFor(path)

    private fun clearTreeSelection() {
        val hadCursor = cursorIndex >= 0
        cursorIndex = -1
        hoveredIndex = -1
        if (hadCursor) cursorChanged(null)
        if (focusSelection != null) clearFocus?.invoke() ?: run { focusSelection = null }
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
        if (hoveredRailCard == card) return
        hoveredRailCard = card
        updateGroupHighlight()
        updateSidePanels()
        canvas.repaint()
    }

    private fun toggleRailCardSelection(card: TreeRailCard) {
        selectRailCard(card.key.takeUnless { it == selectedRailKey })
        if (selectedRailKey != null && canvas.height > 0) {
            val targets = (groupHighlight?.matchingRows.orEmpty() + groupHighlight?.collapsedContainers.orEmpty()).sorted()
            val anyVisible =
                targets.any { idx ->
                    val top = viewport.worldToScreenY(rowTopWorld(idx))
                    val bottom = viewport.worldToScreenY(rowBottomWorld(idx))
                    bottom > 0.0 && top < canvas.height
                }
            if (!anyVisible && targets.isNotEmpty()) {
                val first = targets.first()
                viewport.ensureRowVisible(rowTopWorld(first), rowBottomWorld(first), canvas.height, margin = JBUI.scale(24).toDouble())
                notifyViewportChanged()
            }
        }
    }

    private fun selectRailCard(key: String?) {
        if (selectedRailKey == key) return
        selectedRailKey = key
        selectedRailKeyChanged(selectedRailKey)
        updateGroupHighlight()
        updateSidePanels()
        canvas.repaint()
    }

    /** Screen width the floating summary and its gap take to the left of the tree at card [scale]. */
    private fun summaryLaneScreenWidth(scale: Double): Double =
        if (summaryEnabled && summaryCustomPosition == null) {
            (JBUI.scale(TreeBoardSummaryPanel.DEFAULT_WIDTH) + 2 * JBUI.scale(TreeBoardSummaryPanel.GAP)) * scale
        } else {
            0.0
        }

    /** Horizontal pan of a reset board: leaves room for whichever left lane is wider (metric column or summary). */
    private fun homePanX(): Double = maxOf(summaryLaneScreenWidth(1.0), canvas.metricLaneWorldWidth())

    fun dismissSummary() {
        if (summaryDismissed) return
        summaryDismissed = true
        updateShowSummaryButton()
        positionSummary()
        canvas.repaint()
    }

    fun showSummaryCard() {
        if (!summaryDismissed) return
        summaryDismissed = false
        updateShowSummaryButton()
        updateSidePanels()
        canvas.repaint()
    }

    private fun moveSummaryTo(
        x: Int,
        y: Int,
    ) {
        val panel = summaryPanel ?: return
        if (canvas.width <= 0 || canvas.height <= 0) return
        val margin = JBUI.scale(TreeBoardSummaryPanel.MARGIN)
        val width = panel.width.coerceAtLeast(JBUI.scale(TreeBoardSummaryPanel.DEFAULT_WIDTH))
        val height = panel.height.coerceAtLeast(JBUI.scale(60))
        val (cx, cy) = clampedFloatingCardOrigin(x, y, width, height, canvas.width, canvas.height, margin)
        val next = Point(cx, cy)
        if (summaryCustomPosition == next) return
        summaryCustomPosition = next
        panel.isCustomPositioned = true
        summaryPositionChanged(Point(next))
        positionSummary()
    }

    fun resetSummaryPosition() {
        val panel = summaryPanel ?: return
        if (summaryCustomPosition == null) return
        summaryCustomPosition = null
        panel.isCustomPositioned = false
        summaryPositionChanged(null)
        val minPanX = summaryLaneScreenWidth(treeCanvasCardScale(viewport.zoom))
        if (viewport.panX < minPanX) {
            viewport.panX = minPanX
            notifyViewportChanged()
            canvas.repaint()
        } else {
            positionSummary()
        }
    }

    private fun updateShowSummaryButton() {
        val available =
            summaryPanel != null &&
                (nodeSummaries.isNotEmpty() || (isRailVisible && railModel?.cards?.isNotEmpty() == true))
        summaryCardToggle.isVisible = available
        summaryCardToggle.isSelected = available && !summaryDismissed
    }

    private fun resetViewport() {
        viewport.reset()
        viewport.panX = homePanX()
    }

    /** World x of the innermost card column: past the tree's widest row, with a gap that keeps its screen size. */
    private fun railStartWorldX(): Double =
        canvas.treeRightWorldX() + JBUI.scale(TreeBoardRail.TREE_GAP) * treeCanvasCardScale(viewport.zoom) / viewport.zoom

    /** Places the floating summary at its custom canvas location or beside the tree, or hides it. */
    internal fun positionSummary() {
        val panel = summaryPanel ?: return
        if (!summaryEnabled || panel.display == null || canvas.width <= 0 || canvas.height <= 0) {
            panel.isVisible = false
            return
        }
        val customPos = summaryCustomPosition
        val bounds =
            if (customPos != null) {
                panel.show(panel.display, 1.0)
                val width = JBUI.scale(TreeBoardSummaryPanel.DEFAULT_WIDTH)
                val margin = JBUI.scale(TreeBoardSummaryPanel.MARGIN)
                val height = panel.preferredHeightFor(width).coerceAtMost((canvas.height - 2 * margin).coerceAtLeast(JBUI.scale(60)))
                val (x, y) = clampedFloatingCardOrigin(customPos.x, customPos.y, width, height, canvas.width, canvas.height, margin)
                Rectangle(x, y, width, height)
            } else {
                val anchor =
                    summaryAnchorScreenY() ?: run {
                        panel.isVisible = false
                        return
                    }
                val scale = treeCanvasCardScale(viewport.zoom)
                panel.show(panel.display, scale)
                val width = (JBUI.scale(TreeBoardSummaryPanel.DEFAULT_WIDTH) * scale).roundToInt()
                val margin = JBUI.scale(TreeBoardSummaryPanel.MARGIN).toDouble()
                val height =
                    panel
                        .preferredHeightFor(
                            width,
                        ).coerceAtMost((canvas.height - 2 * margin).roundToInt().coerceAtLeast(JBUI.scale(60)))
                val top =
                    floatingCardTop(anchor.first, anchor.second, height.toDouble(), canvas.height.toDouble(), margin) ?: run {
                        panel.isVisible = false
                        return
                    }
                val right = viewport.worldToScreenX(0.0) - JBUI.scale(TreeBoardSummaryPanel.GAP) * scale
                Rectangle((right - width).roundToInt(), top.roundToInt(), width, height)
            }
        if (panel.bounds != bounds) {
            panel.bounds = bounds
            panel.revalidate()
        }
        panel.isVisible = true
        panel.repaint()
    }

    /** The menu of what the floating summary card shows: its row's menu, or its Topic or Group card's, Context… first. */
    private fun summaryCardMenu(): JPopupMenu? =
        when (val anchor = summaryAnchor) {
            null -> null
            is SummaryAnchor.Row -> board.nodes.getOrNull(anchor.index)?.let { node -> contextMenu?.invoke(node.entry) }
            is SummaryAnchor.Card ->
                railModel?.cardByKey(anchor.key)?.let { card ->
                    val panel = summaryPanel ?: return null
                    railContextMenu?.invoke(card, RelativePoint(panel, Point(0, panel.height)))
                }
        }?.takeIf { it.componentCount > 0 }

    private fun summaryAnchorScreenY(): Pair<Double, Double>? =
        when (val anchor = summaryAnchor) {
            null -> null
            is SummaryAnchor.Row ->
                anchor.index.takeIf { it in board.nodes.indices }?.let {
                    viewport.worldToScreenY(rowTopWorld(it)) to viewport.worldToScreenY(rowHeaderBottomWorld(it))
                }
            is SummaryAnchor.Card ->
                rail?.anchorBounds(anchor.key, canvas.height)?.let {
                    it.y.toDouble() to (it.y + it.height).toDouble()
                }
        }

    private fun updateRailToggleButton() {
        railToggleButton.isVisible = rail != null && railModeSelector == null
        railToggleButton.isSelected = railVisible
        railToggleButton.toolTipText = if (railVisible) "Hide the ${railMode.plural} rail" else "Show the ${railMode.plural} rail"
        railModeSelector?.selected = if (railVisible) railMode else null
        railLevelSelector?.isEnabled = railVisible
    }

    fun toggleRailVisible() {
        if (rail == null) return
        railVisible = !railVisible
        if (!railVisible) hoveredRailCard = null
        railVisibleChanged(railVisible)
        updateShowSummaryButton()
        updateRailToggleButton()
        rebuildBoard(cursorPath)
    }

    private fun syncRailPlacements() {
        val model = railModel ?: return
        val placements = computeTreeRailPlacements(model, board) { dir -> visibleSources(dir).map { it.path } }
        rail?.setPlacements(placements)
    }

    private fun updateGroupHighlight() {
        val active = activeRailCard
        groupHighlight =
            if (active == null) {
                null
            } else {
                board.highlightFiles(active.files) { dir ->
                    visibleSources(dir).map { it.path }
                }
            }
    }

    private fun updateSidePanels() {
        val hoveredNode = board.nodes.getOrNull(hoveredIndex)
        val cursorNode = board.nodes.getOrNull(cursorIndex)
        val selectedCard = if (isRailVisible) railModel?.cardByKey(selectedRailKey) else null
        val hoveredCard = hoveredRailCard?.takeIf { isRailVisible }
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
            rail?.updateHighlights(hoveredRailCard?.key, selectedRailKey, matchingRailKeys(hoveredNode ?: cursorNode))
        }
        positionSummary()
        syncSourcePreview()
    }

    private fun matchingRailKeys(node: TreeBoardNode?): Set<String> {
        val model = railModel ?: return emptySet()
        if (node == null) return emptySet()
        return when {
            node.entry.kind == ReviewLineChart.Kind.FILE -> model.matchingCardKeys(node.entry.path)
            node.entry.directory -> model.matchingCardKeysForFiles(visibleSources(node.entry.path).map { it.path })
            else -> emptySet()
        }
    }

    private fun railSummaryDisplay(card: TreeRailCard): TreeSummaryDisplay {
        val mode = railModel?.mode ?: railMode
        val kindLabel = if (mode == TreeRailMode.GROUPING) "Group summary" else "Topic summary"
        val countText = fileCount(card.files.size)
        val subtitle = if (card.fullPath != card.name) "${card.fullPath} · $countText" else countText
        val missingText = if (card.placeholder) card.fullPath else "No ${mode.singular} summary yet"
        return TreeSummaryDisplay(
            kindLabel = kindLabel,
            title = card.name,
            subtitle = subtitle,
            summary = card.summary,
            missingText = missingText,
            accent = card.family?.let(DocumentColumnsPanel::accent),
            linkSourcePath = card.files.singleOrNull(),
            linkEntryFiles = card.files.toList(),
        )
    }

    private fun nodeSummaryDisplay(node: TreeBoardNode): TreeSummaryDisplay {
        val path = node.entry.path
        val summary = nodeSummaries[path]
        if (node.entry.kind == ReviewLineChart.Kind.FILE) {
            val label = railModel?.fileLabels?.get(path)
            val prefix = if (railModel?.mode == TreeRailMode.GROUPING) "Group: " else "Topic: "
            val family = railModel?.fileFamilies?.get(path)
            return TreeSummaryDisplay(
                kindLabel = if (diffMode) "Diff summary" else "File summary",
                title = node.entry.label,
                subtitle = path.takeIf { it != node.entry.label },
                topicBadge = label?.let { "$prefix$it" },
                summary = summary,
                accent = family?.let(DocumentColumnsPanel::accent),
                linkSourcePath = path,
                linkEntryFiles = listOf(path),
            )
        }
        val filesText = fileCount(node.entry.files)
        val dirFiles = visibleSources(path).map { it.path }
        return TreeSummaryDisplay(
            kindLabel = if (node.depth == 0) "Scope summary" else "Folder summary",
            title = if (node.depth == 0) rootLabel else "${node.entry.label}/",
            subtitle = if (node.depth == 0 || path == node.entry.label) filesText else "$path · $filesText",
            summary = summary,
            linkSourcePath = null,
            linkEntryFiles = dirFiles,
        )
    }

    private fun totalSummaryText(root: ReviewLineChart.Entry = chart.root): String {
        val count = valueText(root.value)
        return if (metric == LineChartMetric.ITEMS) count else "$count · ${fileCount(root.files)}"
    }

    private fun updateStatus() {
        val root = board.nodes.first().entry
        totalLabel.text = totalSummaryText(root)
        val node = board.nodes.getOrNull(hoveredIndex) ?: board.nodes.getOrNull(cursorIndex)
        statusLabel.text =
            if (noUnviewedFiles()) {
                "No unviewed files"
            } else if (node == null) {
                when {
                    board.nodes.isNotEmpty() -> ""
                    metric.hidesEmpty -> "No ${metric.plural} here"
                    else -> "No files in scope"
                }
            } else {
                val path = node.entry.path.ifEmpty { rootLabel }
                val files = if (node.entry.directory && metric != LineChartMetric.ITEMS) " · ${fileCount(node.entry.files)}" else ""
                "$path · ${valueText(node.entry.value)}$files"
            }
        statusLabel.toolTipText = statusLabel.text
        describe(root)
        if (connectionSelection == null && focusSelection == null) updateDetailsCard()
    }

    /** Keeps the accessible description in step with the keyboard cursor, which screen readers follow. */
    private fun describe(root: ReviewLineChart.Entry) {
        val node = board.nodes.getOrNull(cursorIndex)
        val current =
            when {
                noUnviewedFiles() -> "No unviewed files"
                node == null -> "No row selected"
                else -> {
                    val kind = if (node.entry.directory) "Directory" else "File"
                    "$kind ${node.entry.path.ifEmpty { rootLabel }}, ${valueText(
                        node.entry.value,
                    )}, row ${cursorIndex + 1} of ${board.nodes.size}"
                }
            }
        getAccessibleContext().accessibleDescription = "$current. ${totalSummaryText(root)}"
    }

    private fun updateConnectionStatus() {
        val selection = connectionSelection
        val links = selection?.connections
        connectionStatus.text =
            when {
                selection == null -> ""
                selection.message != null -> "${selection.message} · ${selection.path}"
                links == null || (links.incoming.isEmpty() && links.outgoing.isEmpty()) ->
                    "No code connections within this review · ${selection.path}"
                else -> {
                    val hidden = (links.incoming.keys + links.outgoing.keys).count { board.indexOf(it) < 0 }
                    val hint =
                        when {
                            board.indexOf(selection.path) < 0 -> " · Selected file is hidden"
                            hidden > 0 -> " · $hidden hidden by folds or the current tab"
                            else -> ""
                        }
                    "${links.incoming.size} incoming · ${links.outgoing.size} outgoing$hint${briefStatus(
                        selection.path,
                    )} · ${selection.path}"
                }
            }
        connectionStatus.toolTipText =
            when {
                selection == null -> null
                links == null || (links.incoming.isEmpty() && links.outgoing.isEmpty()) -> connectionStatus.text
                else ->
                    "${connectionStatus.text} · Incoming links are dashed. Outgoing links are solid. Arrows point to the referenced file."
            }
        updateDetailsCard()
    }

    private fun briefStatus(path: String): String {
        val current = briefs?.takeIf { it.requested && it.path == path } ?: return ""
        val failed = if (current.failed > 0) " · ${current.failed} unavailable" else ""
        return if (current.running) " · Summarizing ${current.done} of ${current.total}…$failed" else " · Summarized$failed"
    }

    private fun updateFocusStatus() {
        val selection = focusSelection
        val links = selection?.links
        focusStatus.text =
            when {
                selection == null -> ""
                selection.message != null -> "${selection.message} · ${selection.path}"
                links == null || links.linkedFiles.isEmpty() -> "Focused: ${selection.path} · No linked files within this review"
                else -> {
                    val hiddenByTab = scope.hiddenOutsideFolds(links.visibleFiles)
                    val hiddenHint = if (hiddenByTab > 0) " · $hiddenByTab hidden by current tab" else ""
                    "Focused: ${selection.path} · ${links.incoming.size} incoming · ${links.outgoing.size} outgoing$hiddenHint"
                }
            }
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
        positionStatusHud()
    }

    private data class ZoomHudPlacement(
        val x: Int,
        val y: Int,
        val onTop: Boolean,
    )

    private fun computeZoomHudPlacement(
        w: Int,
        h: Int,
    ): ZoomHudPlacement {
        val margin = JBUI.scale(HUD_MARGIN)
        val gap = JBUI.scale(HUD_GAP)
        val zoomPref = zoomHud.preferredSize
        val bottomZy = (h - margin - zoomPref.height).coerceAtLeast(margin)
        val defaultZx = (w - margin - zoomPref.width).coerceAtLeast(margin)
        var zx = defaultZx
        var zy = bottomZy
        var zoomOnTop = false
        val preview = dockedPreview()
        if (preview != null) {
            val previewRect = preview.bounds

            fun overlapsZoom(
                x: Int,
                y: Int,
            ): Boolean =
                previewRect.x < x + zoomPref.width + gap &&
                    previewRect.x + previewRect.width > x - gap &&
                    previewRect.y < y + zoomPref.height + gap &&
                    previewRect.y + previewRect.height > y - gap
            if (overlapsZoom(zx, zy)) {
                val leftOfPreview = previewRect.x - gap - zoomPref.width
                val abovePreview = previewRect.y - gap - zoomPref.height
                when {
                    leftOfPreview >= margin -> zx = leftOfPreview
                    abovePreview >= margin -> zy = abovePreview
                    else -> zoomOnTop = true
                }
            }
        }
        return ZoomHudPlacement(zx, zy, zoomOnTop)
    }

    /** Places the floating focus, status, and zoom HUDs over the canvas edges. */
    private fun positionHuds() {
        val w = canvas.width
        val h = canvas.height
        if (w <= 0 || h <= 0) return
        val margin = JBUI.scale(HUD_MARGIN)

        if (focusChip.isVisible) {
            val pref = focusChip.preferredSize
            val chipW = minOf(pref.width, (w - 2 * margin).coerceAtLeast(JBUI.scale(100)))
            val chipX = ((w - chipW) / 2).coerceAtLeast(margin)
            focusChip.setBounds(chipX, margin, chipW, pref.height)
            focusChip.revalidate()
        }

        val zoomPref = zoomHud.preferredSize
        val zoomPlacement = computeZoomHudPlacement(w, h)
        zoomHud.setBounds(zoomPlacement.x, zoomPlacement.y, zoomPref.width, zoomPref.height)
        zoomHud.revalidate()
        if (zoomPlacement.onTop && zoomHud.parent === canvas && canvas.getComponentZOrder(zoomHud) != 0) {
            canvas.setComponentZOrder(zoomHud, 0)
        }

        positionStatusHud(zoomPlacement)
    }

    private fun positionStatusHud(zoomPlacement: ZoomHudPlacement? = null) {
        val w = canvas.width
        val h = canvas.height
        if (w <= 0 || h <= 0) return
        val margin = JBUI.scale(HUD_MARGIN)
        val gap = JBUI.scale(HUD_GAP)
        val zoom = zoomPlacement ?: computeZoomHudPlacement(w, h)
        val zoomPref = zoomHud.preferredSize
        val statusPref = statusHud.preferredSize
        val bottomSy = (h - margin - statusPref.height).coerceAtLeast(margin)
        val zoomOnBottomRow = zoom.y + zoomPref.height > bottomSy - gap
        var statusY = bottomSy
        var statusW = minOf(statusPref.width, (w - 2 * margin).coerceAtLeast(1))
        if (zoomOnBottomRow) {
            val availW = zoom.x - margin - gap
            if (availW >= JBUI.scale(60)) {
                statusW = minOf(statusPref.width, availW)
            } else {
                statusY = (zoom.y - gap - statusPref.height).coerceAtLeast(margin)
            }
        }
        statusHud.setBounds(margin, statusY, statusW, statusPref.height)
        statusHud.revalidate()
        val preview = dockedPreview()
        if (preview != null &&
            preview.bounds.intersects(statusHud.bounds) &&
            statusHud.parent === canvas &&
            canvas.getComponentZOrder(statusHud) != 0
        ) {
            canvas.setComponentZOrder(statusHud, 0)
        }
    }

    /** The docked preview window on the canvas, if one shows: the link window, or else the source preview. */
    private fun dockedPreview(): JComponent? =
        connectionPreview.activePanel?.takeIf { it.isVisible } ?: sourcePreview.shown?.takeIf { it.isVisible }

    private fun notifyViewportChanged() {
        // Like the source preview, the link window stays docked and steady while the board pans and zooms.
        canvas.invalidateRoutes()
        viewportChanged(viewport.zoom, viewport.panX, viewport.panY)
        positionSummary()
    }

    private fun zoomText() = "${(viewport.zoom * 100).roundToInt()}%"

    private fun installKeys() {
        fun bind(
            key: Int,
            id: String,
            modifiers: Int = 0,
            action: () -> Unit,
        ) {
            val stroke = KeyStroke.getKeyStroke(key, modifiers)
            getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(stroke, id)
            actionMap.put(
                id,
                object : AbstractAction() {
                    // Keys typed in toolbar controls, summary panel, or previews belong to them, not to the tree.
                    override fun isEnabled(): Boolean {
                        if (sourcePreview.hasFocus() || connectionPreview.hasFocus()) return false
                        val owner =
                            java.awt.KeyboardFocusManager
                                .getCurrentKeyboardFocusManager()
                                .focusOwner ?: return true
                        return owner === this@TreeBoardPanel || owner === canvas
                    }

                    override fun actionPerformed(e: ActionEvent) = action()
                },
            )
        }

        fun panHorizontally(dx: Double) {
            viewport.panX += dx
            notifyViewportChanged()
            canvas.repaint()
        }
        bind(KeyEvent.VK_UP, "charts-tree-up") { moveCursor(cursorIndex - 1) }
        bind(KeyEvent.VK_DOWN, "charts-tree-down") { moveCursor(cursorIndex + 1) }
        bind(KeyEvent.VK_HOME, "charts-tree-home") { moveCursor(0) }
        bind(KeyEvent.VK_END, "charts-tree-end") { moveCursor(board.nodes.lastIndex) }
        bind(KeyEvent.VK_PAGE_UP, "charts-tree-page-up") { moveCursor(cursorIndex - PAGE_ROWS) }
        bind(KeyEvent.VK_PAGE_DOWN, "charts-tree-page-down") { moveCursor(cursorIndex + PAGE_ROWS) }
        bind(KeyEvent.VK_LEFT, "charts-tree-pan-left", java.awt.event.InputEvent.SHIFT_DOWN_MASK) {
            panHorizontally(JBUI.scale(48).toDouble())
        }
        bind(KeyEvent.VK_RIGHT, "charts-tree-pan-right", java.awt.event.InputEvent.SHIFT_DOWN_MASK) {
            panHorizontally(-JBUI.scale(48).toDouble())
        }
        bind(KeyEvent.VK_PAGE_UP, "charts-tree-pan-page-left", java.awt.event.InputEvent.SHIFT_DOWN_MASK) {
            panHorizontally((canvas.width * 0.8).coerceAtLeast(JBUI.scale(80).toDouble()))
        }
        bind(KeyEvent.VK_PAGE_DOWN, "charts-tree-pan-page-right", java.awt.event.InputEvent.SHIFT_DOWN_MASK) {
            panHorizontally(-(canvas.width * 0.8).coerceAtLeast(JBUI.scale(80).toDouble()))
        }
        bind(KeyEvent.VK_LEFT, "charts-tree-left") {
            val node = board.nodes.getOrNull(cursorIndex) ?: return@bind
            if (node.collapsible && !node.collapsed) {
                toggleCollapsed(node.entry.path)
            } else {
                node.parentIndex?.let { moveCursor(it) }
            }
        }
        bind(KeyEvent.VK_RIGHT, "charts-tree-right") {
            val node = board.nodes.getOrNull(cursorIndex) ?: return@bind
            if (node.collapsible && node.collapsed) {
                toggleCollapsed(node.entry.path)
            } else {
                board.firstChildIndex(cursorIndex)?.let { moveCursor(it) }
            }
        }
        bind(KeyEvent.VK_SPACE, "charts-tree-toggle") {
            val node = board.nodes.getOrNull(cursorIndex) ?: return@bind
            if (node.collapsible) toggleCollapsed(node.entry.path)
        }
        bind(KeyEvent.VK_ENTER, "charts-tree-activate") {
            val node = board.nodes.getOrNull(cursorIndex) ?: return@bind
            if (!node.entry.directory) {
                open(node.entry.path)
            } else if (node.collapsible) {
                toggleCollapsed(node.entry.path)
            }
        }
        if (toggleConnections != null) {
            bind(KeyEvent.VK_C, "charts-tree-connections") {
                val entry = board.nodes.getOrNull(cursorIndex)?.entry ?: return@bind
                if (entry.kind == ReviewLineChart.Kind.FILE) toggleConnections.invoke(entry.path)
            }
        }
        if (toggleFocus != null) {
            bind(KeyEvent.VK_F, "charts-tree-focus") {
                val node = board.nodes.getOrNull(cursorIndex) ?: return@bind
                if (node.depth > 0 && (node.entry.kind == ReviewLineChart.Kind.FILE || node.entry.kind == ReviewLineChart.Kind.DIRECTORY)) {
                    toggleFocus.invoke(node.entry.path, node.entry.directory)
                }
            }
        }
        if (toggleBriefs != null) {
            bind(KeyEvent.VK_S, "charts-tree-briefs") {
                val entry = board.nodes.getOrNull(cursorIndex)?.entry ?: return@bind
                if (entry.kind == ReviewLineChart.Kind.FILE) toggleBriefs.invoke(entry.path)
            }
        }
        if (fileSummaries.isNotEmpty()) {
            bind(KeyEvent.VK_D, "charts-tree-summary") {
                val entry = board.nodes.getOrNull(cursorIndex)?.entry ?: return@bind
                if (entry.kind == ReviewLineChart.Kind.FILE && entry.path in fileSummaries) toggleSummary(entry.path)
            }
        }
        bind(KeyEvent.VK_EQUALS, "charts-tree-zoom-eq") { zoomTo(viewport.zoom * TreeBoardViewport.ZOOM_STEP) }
        bind(KeyEvent.VK_PLUS, "charts-tree-zoom-plus") { zoomTo(viewport.zoom * TreeBoardViewport.ZOOM_STEP) }
        bind(KeyEvent.VK_ADD, "charts-tree-zoom-add") { zoomTo(viewport.zoom * TreeBoardViewport.ZOOM_STEP) }
        bind(KeyEvent.VK_MINUS, "charts-tree-zoom-minus") { zoomTo(viewport.zoom / TreeBoardViewport.ZOOM_STEP) }
        bind(KeyEvent.VK_SUBTRACT, "charts-tree-zoom-sub") { zoomTo(viewport.zoom / TreeBoardViewport.ZOOM_STEP) }
        bind(KeyEvent.VK_0, "charts-tree-zoom-reset") { resetView() }
        bind(KeyEvent.VK_NUMPAD0, "charts-tree-zoom-reset-num") { resetView() }
        for (mod in listOf(java.awt.event.InputEvent.CTRL_DOWN_MASK, java.awt.event.InputEvent.META_DOWN_MASK)) {
            bind(KeyEvent.VK_EQUALS, "charts-tree-zoom-eq-$mod", mod) { zoomTo(viewport.zoom * TreeBoardViewport.ZOOM_STEP) }
            bind(KeyEvent.VK_PLUS, "charts-tree-zoom-plus-$mod", mod) { zoomTo(viewport.zoom * TreeBoardViewport.ZOOM_STEP) }
            bind(KeyEvent.VK_ADD, "charts-tree-zoom-add-$mod", mod) { zoomTo(viewport.zoom * TreeBoardViewport.ZOOM_STEP) }
            bind(KeyEvent.VK_MINUS, "charts-tree-zoom-minus-$mod", mod) { zoomTo(viewport.zoom / TreeBoardViewport.ZOOM_STEP) }
            bind(KeyEvent.VK_SUBTRACT, "charts-tree-zoom-sub-$mod", mod) { zoomTo(viewport.zoom / TreeBoardViewport.ZOOM_STEP) }
            bind(KeyEvent.VK_0, "charts-tree-zoom-reset-$mod", mod) { resetView() }
            bind(KeyEvent.VK_NUMPAD0, "charts-tree-zoom-reset-num-$mod", mod) { resetView() }
        }
        bind(KeyEvent.VK_P, "charts-tree-preview") {
            board.nodes.getOrNull(cursorIndex)?.let { togglePreview(it.entry.path) }
        }
        // The menu key and Alt+Shift+K act on the row under the cursor, else the selected Topic or Group card.
        installContextKeys(
            this,
            focusedBounds = { focusedMenuTarget()?.bounds?.let { SwingUtilities.convertRectangle(canvas, it, this) } },
            showMenu = { at ->
                focusedMenuTarget()?.menu?.invoke(at)?.let { menu ->
                    val point = at.getPoint(this)
                    menu.show(this, point.x, point.y)
                }
            },
            showPicker = { at -> focusedMenuTarget()?.menu?.invoke(at)?.pickContext(canvas, at) },
        )
        bind(KeyEvent.VK_ESCAPE, "charts-tree-clear-selection") {
            // An open link window or a pinned preview closes first; the next Escape clears the selection.
            when {
                connectionPreview.activePanel != null -> connectionPreview.dismiss()
                sourcePreview.pinned != null -> sourcePreview.dismiss()
                else -> clearSelection()
            }
        }
    }

    /** What the keyboard's menu acts on: its screen bounds on the canvas, and the menu, whose Context… opens at the point it is given. */
    private class MenuTarget(
        val bounds: Rectangle?,
        val menu: (RelativePoint) -> JPopupMenu?,
    )

    private fun focusedMenuTarget(): MenuTarget? {
        board.nodes.getOrNull(cursorIndex)?.let { node ->
            return MenuTarget(canvas.rowScreenBounds(node)) { canvas.rowMenu(node) }
        }
        val card = if (isRailVisible) railModel?.cardByKey(selectedRailKey) else null
        if (card != null) {
            return MenuTarget(rail?.anchorBounds(card.key, canvas.height)) { at ->
                railContextMenu?.invoke(card, at)?.takeIf { it.componentCount > 0 }
            }
        }
        return null
    }

    private fun baseMonospaceFont(): Font {
        val editorFont =
            runCatching {
                EditorColorsManager.getInstance().globalScheme.getFont(EditorFontType.PLAIN)
            }.getOrNull()
        val base = editorFont ?: Font(Font.MONOSPACED, Font.PLAIN, JBFont.label().size)
        return base.deriveFont(JBFont.label().size2D * FONT_RATIO)
    }

    private fun baseSummaryFont(): Font = JBFont.small().let { it.deriveFont(it.size2D * SUMMARY_FONT_SCALE) }

    private fun rowTopWorld(index: Int): Double = canvas.rowLayout().tops.getOrElse(index) { index * rowHeight }

    private fun rowHeaderBottomWorld(index: Int): Double = rowTopWorld(index) + rowHeight

    private fun rowBottomWorld(index: Int): Double = rowTopWorld(index) + canvas.rowLayout().heights.getOrElse(index) { rowHeight }

    private fun rowCenterWorld(index: Int): Double = rowTopWorld(index) + rowHeight / 2.0

    private fun columnWorldX(col: Int): Double = col * indentStep + JBUI.scale(6).toDouble()

    private fun nodeContentStartWorldX(depth: Int): Double = if (depth == 0) 0.0 else columnWorldX(depth - 1) + connectorStub

    private val rowHeight get() = JBUI.scale(24).toDouble()
    private val indentStep get() = JBUI.scale(28).toDouble()
    private val connectorStub get() = JBUI.scale(16).toDouble()
    private val toggleWidth get() = JBUI.scale(16).toDouble()
    private val focusButtonWidth get() = JBUI.scale(22)
    private val connectionButtonWidth get() = JBUI.scale(22)
    private val briefButtonWidth get() = JBUI.scale(22)
    private val summaryButtonWidth get() = JBUI.scale(22)
    private val previewButtonWidth get() = JBUI.scale(22)
    private val viewedButtonWidth get() = JBUI.scale(22)
    private val briefGap get() = JBUI.scale(12)
    private val summaryMaxWorldWidth get() = JBUI.scale(520).toDouble()
    private val summaryPadX get() = JBUI.scale(8).toDouble()
    private val summaryPadY get() = JBUI.scale(5).toDouble()
    private val summaryTopGap get() = JBUI.scale(2).toDouble()
    private val summaryBottomGap get() = JBUI.scale(6).toDouble()
    private val summaryIndent get() = JBUI.scale(4).toDouble()
    private val familyDotSpace get() = JBUI.scale(10)

    internal data class WrappedSummaryBlock(
        val lines: List<WrappedSummaryLine>,
        val lineHeight: Double,
        val blockWidth: Double,
        val blockHeight: Double,
    )

    private data class SummaryLinkHit(
        val text: SummaryText,
        val match: LineLinkMatch,
    )

    private data class SummaryBlockGeometry(
        val boxX: Double,
        val boxY: Double,
        val boxW: Double,
        val boxH: Double,
        val padX: Double,
        val padY: Double,
        val barW: Double,
        val stepY: Double,
        val textX: Float,
        val firstBaseline: Double,
        val metrics: FontMetrics,
    )

    internal class RowLayout(
        val tops: DoubleArray,
        val heights: DoubleArray,
        val totalHeight: Double,
        val summaries: Map<Int, WrappedSummaryBlock>,
    )

    internal inner class TreeBoardCanvas : JComponent() {
        private var dragStart: Point? = null
        private var dragPanStart: Pair<Double, Double>? = null
        private var dragged = false
        private var rowWidthAtZoom: Pair<Double, Int>? = null
        private var briefStartByParentAtZoom: Pair<Double, Map<Int?, Double>>? = null
        private var cachedRowLayout: RowLayout? = null

        private var routes: List<ConnectionRoute>? = null
        private var hoveredRoute: ConnectionRoute? = null
        private var hoveredSummaryLink: SummaryLinkHit? = null

        fun invalidateRoutes() {
            routes = null
            hoveredRoute = null
        }

        fun invalidateRowLayout() {
            cachedRowLayout = null
            invalidateRowWidth()
        }

        fun rowLayout(): RowLayout {
            cachedRowLayout?.let { return it }
            val count = board.nodes.size
            val tops = DoubleArray(count)
            val heights = DoubleArray(count)
            val summaries = LinkedHashMap<Int, WrappedSummaryBlock>()
            val metrics = getFontMetrics(baseSummaryFont())
            val lineHeight = metrics.height.coerceAtLeast(1).toDouble()
            val wrapWidth = (summaryMaxWorldWidth - summaryPadX * 2).roundToInt().coerceAtLeast(80)
            var y = 0.0
            for (i in 0 until count) {
                val node = board.nodes[i]
                tops[i] = y
                val summaryText =
                    if (node.entry.kind == ReviewLineChart.Kind.FILE && node.entry.path in expandedSummaryPaths) {
                        fileSummaries[node.entry.path]
                    } else {
                        null
                    }
                val wrapped = summaryText?.let { wrapSummaryText(it, wrapWidth, metrics::stringWidth) }.orEmpty()
                val height =
                    if (wrapped.isNotEmpty()) {
                        val maxLineWidth = wrapped.maxOf { metrics.stringWidth(it.text) }.toDouble()
                        val blockWidth = maxLineWidth + summaryPadX * 2
                        val blockHeight = wrapped.size * lineHeight + summaryPadY * 2
                        summaries[i] = WrappedSummaryBlock(wrapped, lineHeight, blockWidth, blockHeight)
                        rowHeight + summaryTopGap + blockHeight + summaryBottomGap
                    } else {
                        rowHeight
                    }
                heights[i] = height
                y += height
            }
            return RowLayout(tops, heights, y, summaries).also { cachedRowLayout = it }
        }

        private fun rowIndexAtWorldY(wy: Double): Int {
            val layout = rowLayout()
            val count = layout.tops.size
            if (count == 0 || wy < layout.tops[0]) return -1
            var lo = 0
            var hi = count - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (layout.tops[mid] <= wy) lo = mid + 1 else hi = mid - 1
            }
            val index = hi
            if (index < 0 || index >= count) return -1
            return if (wy < layout.tops[index] + layout.heights[index]) index else -1
        }

        private fun visibleRowRange(
            worldTop: Double,
            worldBottom: Double,
        ): IntRange {
            val layout = rowLayout()
            val count = layout.tops.size
            if (count == 0) return IntRange.EMPTY
            var lo = 0
            var hi = count - 1
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (layout.tops[mid] + layout.heights[mid] <= worldTop) lo = mid + 1 else hi = mid
            }
            val first = lo.coerceIn(0, count - 1)
            lo = first
            hi = count - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (layout.tops[mid] <= worldBottom) lo = mid + 1 else hi = mid - 1
            }
            val last = hi.coerceIn(-1, count - 1)
            return if (first <= last) first..last else IntRange.EMPTY
        }

        /** Places the floating summary, source preview, and canvas HUDs whenever the canvas is laid out. */
        override fun doLayout() {
            positionSummary()
            sourcePreview.position()
            connectionPreview.position()
            positionHuds()
        }

        private fun railCardAt(point: Point): TreeRailPlacement? =
            rail?.takeIf { isRailVisible }?.hitTest(point)?.takeUnless { it.card.placeholder }

        init {
            name = "charts-tree-canvas"
            isOpaque = true
            toolTipText = ""
            layout = null

            val mouse =
                object : MouseAdapter() {
                    private var popupShown = false
                    private var pointerMoved = false

                    override fun mouseMoved(e: MouseEvent) {
                        sourcePreview.pointerMoved(e.point)
                        connectionPreview.pointerMoved(e.point)
                        val cardHit = railCardAt(e.point)
                        val linkHit = if (cardHit == null) textLinkAt(e.point) else null
                        val hit = if (linkHit == null && cardHit == null) nodeAt(e.x, e.y) else null
                        val nextHover = hit?.index ?: -1
                        val route = if (hit == null && linkHit == null && cardHit == null) connectionAt(e.point) else null
                        if (nextHover != hoveredIndex || route != hoveredRoute || linkHit != hoveredSummaryLink) {
                            hoveredSummaryLink = linkHit
                            hoveredRoute = route
                            val hoverChanged = nextHover != hoveredIndex
                            hoveredIndex = nextHover
                            updateStatus()
                            if (hoverChanged && hoveredRailCard == cardHit?.card) updateSidePanels()
                            if (hoverChanged) syncSourcePreview()
                            repaint()
                        }
                        hoverRailCard(cardHit?.card)
                        connectionPreview.track(route?.let(::connectionTarget))
                        cursor =
                            if (hit != null ||
                                cardHit != null ||
                                linkHit != null ||
                                route != null
                            ) {
                                Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                            } else {
                                Cursor.getDefaultCursor()
                            }
                    }

                    override fun mouseExited(e: MouseEvent) {
                        connectionPreview.track(null)
                        // Moving onto the floating summary keeps what it shows, so its links stay reachable.
                        if (summaryPanel?.let { it.isVisible && it.bounds.contains(e.point) } == true) return
                        // The same holds for the source preview, so the reader can scroll it.
                        if (sourcePreview.shown?.let { it.isVisible && it.bounds.contains(e.point) } == true) return
                        if (connectionPreview.activePanel?.let { it.isVisible && it.bounds.contains(e.point) } == true) return
                        if (listOf(zoomHud, statusHud, focusChip).any { it.isVisible && it.bounds.contains(e.point) }) return
                        hoverRailCard(null)
                        if (hoveredIndex != -1 || hoveredRoute != null || hoveredSummaryLink != null) {
                            hoveredSummaryLink = null
                            hoveredRoute = null
                            val hoverChanged = hoveredIndex != -1
                            hoveredIndex = -1
                            updateStatus()
                            if (hoverChanged) updateSidePanels()
                            repaint()
                        }
                        cursor = Cursor.getDefaultCursor()
                    }

                    override fun mousePressed(e: MouseEvent) {
                        this@TreeBoardPanel.requestFocusInWindow()
                        dragged = false
                        pointerMoved = false
                        popupShown = showPopup(e)
                        if (popupShown) return
                        if (SwingUtilities.isLeftMouseButton(e) || SwingUtilities.isMiddleMouseButton(e)) {
                            dragStart = e.point
                            dragPanStart = viewport.panX to viewport.panY
                        }
                    }

                    override fun mouseDragged(e: MouseEvent) {
                        val start = dragStart ?: return
                        val panStart = dragPanStart ?: return
                        val dx = e.x - start.x
                        val dy = e.y - start.y
                        pointerMoved = pointerMoved || dx != 0 || dy != 0
                        val panTrigger =
                            SwingUtilities.isMiddleMouseButton(e) || e.isAltDown || hypot(dx.toDouble(), dy.toDouble()) > PAN_THRESHOLD_PX
                        if (!dragged && panTrigger) {
                            dragged = true
                            cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                        }
                        if (dragged) {
                            viewport.panX = panStart.first + dx
                            viewport.panY = panStart.second + dy
                            notifyViewportChanged()
                            repaint()
                        }
                    }

                    override fun mouseReleased(e: MouseEvent) {
                        val wasDragged = dragged
                        pointerMoved = pointerMoved || dragStart?.let { it != e.point } == true
                        dragStart = null
                        dragPanStart = null
                        mouseMoved(e)
                        if (!wasDragged && !popupShown) popupShown = showPopup(e)
                    }

                    override fun mouseClicked(e: MouseEvent) {
                        if (!SwingUtilities.isLeftMouseButton(e) || e.isPopupTrigger || popupShown || e.isAltDown || dragged) return
                        railCardAt(e.point)?.let { placement ->
                            if (e.clickCount == 1 && !pointerMoved) {
                                clearTreeSelection()
                                toggleRailCardSelection(placement.card)
                            }
                            return
                        }
                        textLinkAt(e.point)?.let { hit ->
                            if (e.clickCount == 1) {
                                summaryFollower(hit.text)?.activate(
                                    hit.match.link,
                                    e.point,
                                    shift = e.isShiftDown,
                                    inEditor = e.isControlDown || e.isMetaDown,
                                )
                            }
                            return
                        }
                        val node =
                            nodeAt(e.x, e.y) ?: run {
                                if (e.clickCount == 1 && !pointerMoved && !previewConnection(e)) {
                                    val row = board.nodes.getOrNull(rowIndexAtWorldY(viewport.screenToWorldY(e.y.toDouble())))
                                    if (row?.let(::summaryBlockScreenBounds)?.contains(e.point) != true &&
                                        summaryPanel?.let { it.isVisible && it.bounds.contains(e.point) } != true
                                    ) {
                                        clearSelection()
                                    }
                                }
                                return
                            }
                        if (viewedButtonBounds(node)?.contains(e.point) == true) {
                            moveCursor(node.index, reveal = false)
                            if (e.clickCount == 1) toggleViewed(node)
                            return
                        }
                        if (showRowActions(node) && focusButtonBounds(node)?.contains(e.point) == true) {
                            moveCursor(node.index, reveal = false)
                            if (e.clickCount == 1) toggleFocus?.invoke(node.entry.path, node.entry.directory)
                            return
                        }
                        if (showRowActions(node) && connectionButtonBounds(node)?.contains(e.point) == true) {
                            moveCursor(node.index, reveal = false)
                            if (e.clickCount == 1) toggleConnections?.invoke(node.entry.path)
                            return
                        }
                        if (showRowActions(node) && briefButtonBounds(node)?.contains(e.point) == true) {
                            moveCursor(node.index, reveal = false)
                            if (e.clickCount == 1) toggleBriefs?.invoke(node.entry.path)
                            return
                        }
                        if (showRowActions(node) && summaryButtonBounds(node)?.contains(e.point) == true) {
                            moveCursor(node.index, reveal = false)
                            if (e.clickCount == 1) toggleSummary(node.entry.path)
                            return
                        }
                        if (showRowActions(node) && previewButtonBounds(node)?.contains(e.point) == true) {
                            moveCursor(node.index, reveal = false)
                            if (e.clickCount == 1) togglePreview(node.entry.path)
                            return
                        }
                        if (node.collapsible && toggleScreenBounds(node).contains(e.point)) {
                            moveCursor(node.index, reveal = false)
                            toggleCollapsed(node.entry.path)
                            return
                        }
                        moveCursor(node.index, reveal = false)
                        if (e.clickCount >= 2) {
                            if (!node.entry.directory) {
                                open(node.entry.path)
                            } else if (node.collapsible) {
                                toggleCollapsed(node.entry.path)
                            }
                        }
                    }

                    override fun mouseWheelMoved(e: MouseWheelEvent) {
                        if (e.isControlDown || e.isMetaDown) {
                            val factor = ZOOM_WHEEL_BASE.pow(-e.preciseWheelRotation)
                            zoomTo(viewport.zoom * factor, e.point)
                        } else if (e.isShiftDown) {
                            viewport.panBy(-e.preciseWheelRotation * JBUI.scale(32), 0.0)
                            notifyViewportChanged()
                            repaint()
                        } else {
                            viewport.panBy(0.0, -e.preciseWheelRotation * JBUI.scale(32))
                            notifyViewportChanged()
                            repaint()
                        }
                    }

                    private fun showPopup(e: MouseEvent): Boolean {
                        if (!e.isPopupTrigger) return false
                        railCardAt(e.point)?.let { placement ->
                            connectionPreview.hide()
                            val menu =
                                railContextMenu
                                    ?.invoke(placement.card, RelativePoint(this@TreeBoardCanvas, e.point))
                                    ?.takeIf { it.componentCount > 0 } ?: return false
                            clearTreeSelection()
                            selectRailCard(placement.card.key)
                            menu.show(this@TreeBoardCanvas, e.x, e.y)
                            return true
                        }
                        textLinkAt(e.point)?.let { hit ->
                            connectionPreview.hide()
                            return showSummaryLinkPopup(hit, e)
                        }
                        val node = nodeAt(e.x, e.y) ?: return activateConnection(e)
                        moveCursor(node.index, reveal = false)
                        val menu = rowMenu(node) ?: return false
                        menu.show(this@TreeBoardCanvas, e.x, e.y)
                        return true
                    }
                }
            addMouseListener(mouse)
            addMouseMotionListener(mouse)
            addMouseWheelListener(mouse)
        }

        private fun scaledFont(bold: Boolean): Font {
            val base = baseMonospaceFont()
            val derived = base.deriveFont((base.size2D * viewport.zoom).toFloat().coerceAtLeast(6f))
            return if (bold) derived.deriveFont(derived.style or Font.BOLD) else derived
        }

        private fun scaledSummaryFont(): Font {
            val base = baseSummaryFont()
            return base.deriveFont((base.size2D * viewport.zoom).toFloat().coerceAtLeast(6f))
        }

        private fun nodeLabel(node: TreeBoardNode): String =
            when {
                node.depth == 0 -> if (node.entry.path.isEmpty()) "$rootLabel/" else "$rootLabel (${node.entry.path})/"
                node.entry.directory -> "${node.entry.label}/"
                else -> node.entry.label
            }

        private fun nodeBadge(
            node: TreeBoardNode,
            collapsed: Boolean = node.collapsed,
        ): String = if (collapsed && metric != LineChartMetric.ITEMS) "  (${fileCount(node.entry.files)})" else ""

        private fun metricColumnChars(): Int = maxOf(METRIC_MIN_CHARS, number(chart.root.value).length + METRIC_LEADER_PADDING)

        fun metricColumnWorldWidth(): Double =
            metricColumnChars() * getFontMetrics(baseMonospaceFont()).charWidth('0').coerceAtLeast(1).toDouble()

        private val metricGapWorld: Double get() = JBUI.scale(12).toDouble()
        private val metricPadLeftWorld: Double get() = JBUI.scale(6).toDouble()

        fun metricLaneWorldWidth(): Double = metricColumnWorldWidth() + metricGapWorld + metricPadLeftWorld

        private fun hasFamilyDot(node: TreeBoardNode): Boolean =
            isRailVisible && node.entry.kind == ReviewLineChart.Kind.FILE && railModel?.fileFamilies?.get(node.entry.path) != null

        private fun rowContentScreenWidth(
            node: TreeBoardNode,
            boldMetrics: FontMetrics,
            plainMetrics: FontMetrics,
        ): Int {
            val labelWidth = boldMetrics.stringWidth(nodeLabel(node))
            val badgeWidth = plainMetrics.stringWidth(nodeBadge(node))
            val toggleScreen = if (node.collapsible) (toggleWidth * viewport.zoom).roundToInt() else 0
            val dotScreen = if (hasFamilyDot(node)) (familyDotSpace * viewport.zoom).roundToInt() else 0
            val padRight = (JBUI.scale(10) * viewport.zoom).roundToInt()
            return toggleScreen + dotScreen + labelWidth + badgeWidth + padRight + buttonScreenWidth(node)
        }

        private fun showRowActions(node: TreeBoardNode): Boolean =
            node.index == hoveredIndex ||
                node.index == cursorIndex ||
                node.entry.path == focusSelection?.path ||
                node.entry.path == sourcePreview.pinned?.path

        private fun hasFocusButton(node: TreeBoardNode): Boolean =
            toggleFocus != null &&
                node.depth > 0 &&
                (node.entry.kind == ReviewLineChart.Kind.FILE || node.entry.kind == ReviewLineChart.Kind.DIRECTORY)

        private fun hasConnectionButton(node: TreeBoardNode): Boolean =
            toggleConnections != null && node.entry.kind == ReviewLineChart.Kind.FILE

        private fun hasBriefButton(node: TreeBoardNode): Boolean = toggleBriefs != null && node.entry.kind == ReviewLineChart.Kind.FILE

        private fun hasSummaryButton(node: TreeBoardNode): Boolean =
            node.entry.kind == ReviewLineChart.Kind.FILE && node.entry.path in fileSummaries

        private fun hasPreviewButton(node: TreeBoardNode): Boolean =
            node.entry.kind == ReviewLineChart.Kind.FILE || node.entry.kind == ReviewLineChart.Kind.DIRECTORY

        private fun buttonScreenWidth(node: TreeBoardNode): Int {
            var width = 0
            if (canMarkViewed(node)) width += (viewedButtonWidth * viewport.zoom).roundToInt()
            if (hasPreviewButton(node)) width += (previewButtonWidth * viewport.zoom).roundToInt()
            if (hasFocusButton(node)) width += (focusButtonWidth * viewport.zoom).roundToInt()
            if (hasConnectionButton(node)) width += (connectionButtonWidth * viewport.zoom).roundToInt()
            if (hasBriefButton(node)) width += (briefButtonWidth * viewport.zoom).roundToInt()
            if (hasSummaryButton(node)) width += (summaryButtonWidth * viewport.zoom).roundToInt()
            return width
        }

        private fun buttonWorldWidth(node: TreeBoardNode): Int {
            var width = 0
            if (canMarkViewed(node)) width += viewedButtonWidth
            if (hasPreviewButton(node)) width += previewButtonWidth
            if (hasFocusButton(node)) width += focusButtonWidth
            if (hasConnectionButton(node)) width += connectionButtonWidth
            if (hasBriefButton(node)) width += briefButtonWidth
            if (hasSummaryButton(node)) width += summaryButtonWidth
            return width
        }

        fun connectionButtonBounds(node: TreeBoardNode): Rectangle? {
            if (!hasConnectionButton(node)) return null
            val width = (connectionButtonWidth * viewport.zoom).roundToInt()
            val row = rowScreenBounds(node)
            return Rectangle(row.x + row.width - width, row.y, width, row.height)
        }

        fun focusButtonBounds(node: TreeBoardNode): Rectangle? {
            if (!hasFocusButton(node)) return null
            val width = (focusButtonWidth * viewport.zoom).roundToInt()
            val connWidth = if (hasConnectionButton(node)) (connectionButtonWidth * viewport.zoom).roundToInt() else 0
            val row = rowScreenBounds(node)
            return Rectangle(row.x + row.width - connWidth - width, row.y, width, row.height)
        }

        fun briefButtonBounds(node: TreeBoardNode): Rectangle? {
            if (!hasBriefButton(node)) return null
            val width = (briefButtonWidth * viewport.zoom).roundToInt()
            val connWidth = if (hasConnectionButton(node)) (connectionButtonWidth * viewport.zoom).roundToInt() else 0
            val focusWidth = if (hasFocusButton(node)) (focusButtonWidth * viewport.zoom).roundToInt() else 0
            val row = rowScreenBounds(node)
            return Rectangle(row.x + row.width - connWidth - focusWidth - width, row.y, width, row.height)
        }

        fun summaryButtonBounds(node: TreeBoardNode): Rectangle? {
            if (!hasSummaryButton(node)) return null
            val width = (summaryButtonWidth * viewport.zoom).roundToInt()
            val connWidth = if (hasConnectionButton(node)) (connectionButtonWidth * viewport.zoom).roundToInt() else 0
            val focusWidth = if (hasFocusButton(node)) (focusButtonWidth * viewport.zoom).roundToInt() else 0
            val briefWidth = if (hasBriefButton(node)) (briefButtonWidth * viewport.zoom).roundToInt() else 0
            val row = rowScreenBounds(node)
            return Rectangle(row.x + row.width - connWidth - focusWidth - briefWidth - width, row.y, width, row.height)
        }

        fun previewButtonBounds(node: TreeBoardNode): Rectangle? {
            if (!hasPreviewButton(node)) return null
            val width = (previewButtonWidth * viewport.zoom).roundToInt()
            val viewedWidth = if (canMarkViewed(node)) (viewedButtonWidth * viewport.zoom).roundToInt() else 0
            val others = buttonScreenWidth(node) - width - viewedWidth
            val row = rowScreenBounds(node)
            return Rectangle(row.x + row.width - others - width, row.y, width, row.height)
        }

        fun viewedButtonBounds(node: TreeBoardNode): Rectangle? {
            if (!canMarkViewed(node)) return null
            val width = (viewedButtonWidth * viewport.zoom).roundToInt()
            val row = rowScreenBounds(node)
            return Rectangle(row.x + row.width - buttonScreenWidth(node), row.y, width, row.height)
        }

        /** The menu of a row, as a right click or the menu key shows it: its Context… first, then marking it viewed. */
        fun rowMenu(node: TreeBoardNode): JPopupMenu? {
            val menu = contextMenu?.invoke(node.entry) ?: JPopupMenu()
            if (canMarkViewed(node)) {
                if (menu.componentCount > 0) menu.addSeparator()
                menu.add(
                    JMenuItem(viewedActionLabel(node)).apply {
                        addActionListener { toggleViewed(node) }
                    },
                )
            }
            return menu.takeIf { it.componentCount > 0 }
        }

        private fun viewedActionLabel(node: TreeBoardNode): String {
            val action = if (isViewed(node)) "Mark as unviewed" else "Mark as viewed"
            return if (node.entry.directory) "$action (files in current scope)" else action
        }

        fun summaryBlockScreenBounds(node: TreeBoardNode): Rectangle? {
            val block = rowLayout().summaries[node.index] ?: return null
            val x = viewport.worldToScreenX(nodeContentStartWorldX(node.depth) + summaryIndent).roundToInt()
            val y = viewport.worldToScreenY(rowHeaderBottomWorld(node.index) + summaryTopGap).roundToInt()
            val w = (block.blockWidth * viewport.zoom).roundToInt().coerceAtLeast(16)
            val h = (block.blockHeight * viewport.zoom).roundToInt().coerceAtLeast(12)
            return Rectangle(x, y, w, h)
        }

        /** The one-line briefs beside [path]: the file's own summary, or how it links with the briefed file. */
        fun briefSegments(path: String): List<BriefSegment> {
            val current = briefs ?: return emptyList()

            fun text(
                brief: TreeBrief?,
                pending: String,
            ) = when (brief) {
                null -> null
                TreeBrief.Pending -> pending
                TreeBrief.Failed -> "summary unavailable"
                is TreeBrief.Ready -> brief.text
            }
            if (path == current.path) {
                val file = text(current.file, "summarizing…") ?: return emptyList()
                return listOf(BriefSegment("— ", accentColor, file, current.file is TreeBrief.Ready))
            }
            val incoming = current.incoming[path]
            val outgoing = current.outgoing[path]
            return listOfNotNull(
                text(incoming, "…")?.let { BriefSegment("→ ", incomingColor, it, incoming is TreeBrief.Ready) },
                text(outgoing, "…")?.let { BriefSegment("← ", outgoingColor, it, outgoing is TreeBrief.Ready) },
            )
        }

        private fun rowHeaderRightUnpanned(
            node: TreeBoardNode,
            boldMetrics: FontMetrics,
            plainMetrics: FontMetrics,
        ): Double = nodeContentStartWorldX(node.depth) * viewport.zoom + rowContentScreenWidth(node, boldMetrics, plainMetrics)

        private fun briefStartByParent(
            boldMetrics: FontMetrics,
            plainMetrics: FontMetrics,
        ): Map<Int?, Double> {
            briefStartByParentAtZoom?.takeIf { it.first == viewport.zoom }?.let { return it.second }
            if (briefs == null) return emptyMap<Int?, Double>().also { briefStartByParentAtZoom = viewport.zoom to it }
            val gap = briefGap * viewport.zoom
            val maxByParent = HashMap<Int?, Double>()
            for (node in board.nodes) {
                if (briefSegments(node.entry.path).isEmpty()) continue
                val right = rowHeaderRightUnpanned(node, boldMetrics, plainMetrics)
                val prev = maxByParent[node.parentIndex]
                if (prev == null || right > prev) maxByParent[node.parentIndex] = right
            }
            val starts = maxByParent.mapValues { (_, right) -> right + gap }
            briefStartByParentAtZoom = viewport.zoom to starts
            return starts
        }

        private fun briefStartUnpanned(
            node: TreeBoardNode,
            boldMetrics: FontMetrics,
            plainMetrics: FontMetrics,
        ): Double? {
            if (briefSegments(node.entry.path).isEmpty()) return null
            return briefStartByParent(boldMetrics, plainMetrics)[node.parentIndex]
        }

        private fun briefTextWidth(
            segments: List<BriefSegment>,
            metrics: FontMetrics,
        ): Int {
            if (segments.isEmpty()) return 0
            val separator = metrics.stringWidth(BRIEF_SEPARATOR) * (segments.size - 1)
            return segments.sumOf { metrics.stringWidth(it.prefix) + metrics.stringWidth(it.text) } + separator
        }

        private fun briefRightUnpanned(
            node: TreeBoardNode,
            boldMetrics: FontMetrics,
            plainMetrics: FontMetrics,
        ): Double? =
            briefStartUnpanned(node, boldMetrics, plainMetrics)?.let {
                it + briefTextWidth(briefSegments(node.entry.path), plainMetrics)
            }

        fun briefStartScreenX(node: TreeBoardNode): Int? {
            val bold = getFontMetrics(scaledFont(bold = true))
            val plain = getFontMetrics(scaledFont(bold = false))
            return briefStartUnpanned(node, bold, plain)?.let { (it + viewport.panX).roundToInt() }
        }

        fun invalidateRowWidth() {
            rowWidthAtZoom = null
            briefStartByParentAtZoom = null
            cachedTreeRight = null
            invalidateRoutes()
        }

        private var cachedTreeRight: Double? = null
        private var cachedUnfoldedRight: Pair<Any?, Double>? = null

        private fun rowHeaderWorldRight(
            node: TreeBoardNode,
            boldMetrics: FontMetrics,
            plainMetrics: FontMetrics,
            folded: Boolean,
        ): Double {
            val left = nodeContentStartWorldX(node.depth)
            val toggle = if (node.collapsible) toggleWidth else 0.0
            val dot = if (hasFamilyDot(node)) familyDotSpace else 0
            val textW = boldMetrics.stringWidth(nodeLabel(node)) + plainMetrics.stringWidth(nodeBadge(node, folded))
            return left + toggle + dot + textW + JBUI.scale(24) + buttonWorldWidth(node)
        }

        /** World right edge of one row's header, briefs, and inline summary, measured with the base fonts. */
        private fun rowRightWorld(
            node: TreeBoardNode,
            boldMetrics: FontMetrics,
            plainMetrics: FontMetrics,
            layout: RowLayout?,
            briefStartWorldByParent: Map<Int?, Double> = emptyMap(),
        ): Double {
            val left = nodeContentStartWorldX(node.depth)
            var right = rowHeaderWorldRight(node, boldMetrics, plainMetrics, node.collapsed || (layout == null && node.collapsible))
            if (layout != null) {
                val segments = briefSegments(node.entry.path)
                if (segments.isNotEmpty()) {
                    val briefStart = briefStartWorldByParent[node.parentIndex] ?: (right + briefGap)
                    right = maxOf(right, briefStart + briefTextWidth(segments, plainMetrics))
                }
                layout.summaries[node.index]?.let { block -> right = maxOf(right, left + summaryIndent + block.blockWidth) }
            }
            return right
        }

        /**
         * World right edge of the tree: its widest row when every folder is unfolded, so folding doesn't move the
         * cards, or wider while briefs, inline summaries, or link lanes extend the visible rows.
         */
        fun treeRightWorldX(): Double {
            cachedTreeRight?.let { return it }
            val boldMetrics = getFontMetrics(baseMonospaceFont().let { it.deriveFont(it.style or Font.BOLD) })
            val plainMetrics = getFontMetrics(baseMonospaceFont())
            val layout = rowLayout()
            val briefStartWorldByParent =
                if (briefs == null) {
                    emptyMap()
                } else {
                    val maxByParent = HashMap<Int?, Double>()
                    for (node in board.nodes) {
                        if (briefSegments(node.entry.path).isEmpty()) continue
                        val headerRight = rowHeaderWorldRight(node, boldMetrics, plainMetrics, node.collapsed)
                        val prev = maxByParent[node.parentIndex]
                        if (prev == null || headerRight > prev) maxByParent[node.parentIndex] = headerRight
                    }
                    maxByParent.mapValues { (_, right) -> right + briefGap }
                }
            var maxRight = board.nodes.maxOfOrNull { rowRightWorld(it, boldMetrics, plainMetrics, layout, briefStartWorldByParent) } ?: 0.0
            val laneCount = visibleConnections().size
            if (laneCount > 0) maxRight += connectionLaneOffset(laneCount - 1)
            val unfoldedKey = scope.visibleFiles to isRailVisible
            val unfolded =
                cachedUnfoldedRight?.takeIf { it.first == unfoldedKey }?.second
                    ?: scope
                        .unfoldedBoard()
                        .nodes
                        .maxOfOrNull { rowRightWorld(it, boldMetrics, plainMetrics, null) }
                        .let { it ?: 0.0 }
                        .also { cachedUnfoldedRight = unfoldedKey to it }
            return maxOf(maxRight, unfolded).also { cachedTreeRight = it }
        }

        fun toggleScreenBounds(node: TreeBoardNode): Rectangle {
            val sx = viewport.worldToScreenX(nodeContentStartWorldX(node.depth)).roundToInt()
            val sy = viewport.worldToScreenY(rowTopWorld(node.index)).roundToInt()
            val sw = (toggleWidth * viewport.zoom).roundToInt().coerceAtLeast(8)
            val sh = (rowHeight * viewport.zoom).roundToInt().coerceAtLeast(8)
            return Rectangle(sx - 2, sy, sw + 4, sh)
        }

        fun rowScreenBounds(node: TreeBoardNode): Rectangle {
            val boldMetrics = getFontMetrics(scaledFont(bold = true))
            val plainMetrics = getFontMetrics(scaledFont(bold = false))
            val sx = viewport.worldToScreenX(nodeContentStartWorldX(node.depth)).roundToInt()
            val sy = viewport.worldToScreenY(rowTopWorld(node.index)).roundToInt()
            val sw = rowContentScreenWidth(node, boldMetrics, plainMetrics).coerceAtLeast(16)
            val sh = (rowHeight * viewport.zoom).roundToInt().coerceAtLeast(8)
            return Rectangle(sx, sy, sw, sh)
        }

        private fun nodeAt(
            sx: Int,
            sy: Int,
        ): TreeBoardNode? {
            if (board.nodes.isEmpty()) return null
            val wy = viewport.screenToWorldY(sy.toDouble())
            val index = rowIndexAtWorldY(wy)
            val node = board.nodes.getOrNull(index) ?: return null
            if (wy >= rowHeaderBottomWorld(index)) return null
            val bounds = rowScreenBounds(node)
            val boldMetrics = getFontMetrics(scaledFont(bold = true))
            val plainMetrics = getFontMetrics(scaledFont(bold = false))
            val briefRight = briefRightUnpanned(node, boldMetrics, plainMetrics)?.let { (it + viewport.panX).roundToInt() }
            val left = minOf(bounds.x - JBUI.scale(6), viewport.worldToScreenX(-(metricColumnWorldWidth() + metricGapWorld)).roundToInt())
            val right = maxOf(bounds.x + bounds.width, briefRight ?: 0) + JBUI.scale(6)
            val padded = Rectangle(left, bounds.y, right - left, bounds.height)
            return if (padded.contains(sx, sy)) node else null
        }

        override fun getToolTipText(event: MouseEvent): String? {
            rail?.takeIf { isRailVisible }?.hitTest(event.point)?.let { return rail.tooltip(it) }
            textLinkAt(event.point)?.let { hit ->
                return summaryFollower(hit.text)?.tooltip(hit.match.link)
                    ?: linkTooltip(hit.match.link, inReviewScope = false, isDiffReview = diffMode)
            }
            val node =
                nodeAt(event.x, event.y) ?: run {
                    return connectionAt(event.point)?.let {
                        "${it.from} → ${it.to} · Click to inspect snippets · Right-click for context"
                    }
                }
            if (viewedButtonBounds(node)?.contains(event.point) == true) return viewedActionLabel(node)
            if (showRowActions(node) && focusButtonBounds(node)?.contains(event.point) == true) {
                return if (focusSelection?.path == node.entry.path) {
                    "Exit focus mode (F)"
                } else {
                    "Focus tree on linked files (F)"
                }
            }
            if (showRowActions(node) && connectionButtonBounds(node)?.contains(event.point) == true) {
                return if (connectionSelection?.path == node.entry.path) {
                    "Hide code connections (C)"
                } else {
                    "Show incoming and outgoing code connections (C)"
                }
            }
            if (showRowActions(node) && briefButtonBounds(node)?.contains(event.point) == true) {
                return if (requestedBriefPath == node.entry.path) {
                    "Hide one-line summaries (S)"
                } else {
                    "Summarize this file and how each linked file relates to it, beside the rows (S)"
                }
            }
            if (showRowActions(node) && summaryButtonBounds(node)?.contains(event.point) == true) {
                val label = if (diffMode) "diff summary" else "file summary"
                return if (node.entry.path in expandedSummaryPaths) {
                    "Hide $label (D)"
                } else {
                    "Show $label (D)"
                }
            }
            if (showRowActions(node) && previewButtonBounds(node)?.contains(event.point) == true) {
                val what = if (diffMode) "diff" else "source"
                return when {
                    sourcePreview.pinned?.path == node.entry.path -> "Close the pinned $what preview (P)"
                    node.entry.directory -> "Pin a $what preview of this folder's files (P)"
                    else -> "Pin a $what preview of this file (P)"
                }
            }
            val entry = node.entry
            val files = if (entry.directory && metric != LineChartMetric.ITEMS) " · ${fileCount(entry.files)}" else ""
            val action =
                when {
                    node.collapsible ->
                        if (node.collapsed) {
                            " · Click chevron or double-click to unfold"
                        } else {
                            " · Click chevron or double-click to fold"
                        }
                    !entry.directory && metric.diffSeries == null -> " · Double-click to open file"
                    !entry.directory -> " · Double-click to view diff"
                    else -> ""
                }
            return "${entry.path.ifEmpty { rootLabel }} · ${valueText(entry.value)}$files$action"
        }

        override fun paintComponent(graphics: Graphics) {
            val g = graphics.create() as Graphics2D
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                UISettings.setupAntialiasing(g)

                g.color = TreeBoardPalette.canvas
                g.fillRect(0, 0, width, height)

                paintGrid(g)

                if (board.nodes.isEmpty()) {
                    g.font = JBFont.label()
                    g.color = UIUtil.getContextHelpForeground()
                    val msg = if (metric.hidesEmpty) "No ${metric.plural} in scope" else "No files in scope"
                    g.drawString(msg, JBUI.scale(24), JBUI.scale(36))
                    return
                }

                val worldTop = viewport.screenToWorldY(0.0)
                val worldBottom = viewport.screenToWorldY(height.toDouble())
                val visibleRange = visibleRowRange(worldTop, worldBottom)
                if (visibleRange.isEmpty()) {
                    paintRail(g)
                    return
                }
                val layout = rowLayout()

                val cursorHl = board.highlight(cursorIndex)
                val hoverHl = hoveredIndex.takeIf { it >= 0 && it != cursorIndex }?.let(board::highlight)
                val groupHl = groupHighlight

                val plainFont = scaledFont(bold = false)
                val boldFont = scaledFont(bold = true)
                val summaryFont = scaledSummaryFont()
                val plainMetrics = g.getFontMetrics(plainFont)
                val boldMetrics = g.getFontMetrics(boldFont)

                val baseLineColor = JBColor(Color(0xB0B7C0), Color(0x525964))
                val primaryAccent = accentColor
                val hoverAccent = alpha(primaryAccent, 195)
                val groupColor = activeRailCard?.family?.let(DocumentColumnsPanel::accent) ?: primaryAccent
                val groupBranchColor = alpha(groupColor, 175)
                val normalStroke = BasicStroke((1.0f * viewport.zoom.toFloat()).coerceAtLeast(1.0f))
                val highlightStroke =
                    BasicStroke((2.0f * viewport.zoom.toFloat()).coerceAtLeast(1.8f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                val panelFocused = this@TreeBoardPanel.isFocusOwner
                val treeRightScreen = viewport.worldToScreenX(treeRightWorldX())
                val hoveredLinkRow = hoveredSummaryLink?.text?.path?.let(board::indexOf) ?: -1
                val metricColumns = metricColumnChars()
                val metricLeftWorld = -(metricColumnWorldWidth() + metricGapWorld)
                val metricRightScreen = viewport.worldToScreenX(-metricGapWorld)

                for (i in visibleRange) {
                    val node = board.nodes[i]
                    val topY = viewport.worldToScreenY(rowTopWorld(i))
                    val headerBottomY = viewport.worldToScreenY(rowHeaderBottomWorld(i))
                    val bottomY = viewport.worldToScreenY(rowBottomWorld(i))
                    val centerY = viewport.worldToScreenY(rowCenterWorld(i))
                    val startX = viewport.worldToScreenX(nodeContentStartWorldX(node.depth))

                    // Full-row highlight band
                    val isHoveredRow = i == hoveredIndex || i == hoveredLinkRow
                    val isActiveTarget =
                        node.entry.path == requestedBriefPath ||
                            node.entry.path == connectionSelection?.path ||
                            node.entry.path == sourcePreview.pinned?.path ||
                            node.entry.path == focusSelection?.path
                    val isGroupRow = groupHl != null && (i in groupHl.matchingRows || i in groupHl.collapsedContainers)
                    if (i == cursorIndex || isHoveredRow || isActiveTarget || isGroupRow) {
                        val padX = 4.0 * viewport.zoom
                        val padY = 1.5 * viewport.zoom
                        val arc = 6.0 * viewport.zoom
                        val bandLeft = viewport.worldToScreenX(metricLeftWorld) - padX
                        val rowRightScreen =
                            briefRightUnpanned(node, boldMetrics, plainMetrics)?.let { it + viewport.panX }
                                ?: (startX + rowContentScreenWidth(node, boldMetrics, plainMetrics))
                        val bandRight = maxOf(treeRightScreen, rowRightScreen) + padX
                        val band =
                            RoundRectangle2D.Double(
                                bandLeft,
                                topY + padY,
                                (bandRight - bandLeft).coerceAtLeast(16.0),
                                (headerBottomY - topY) - padY * 2,
                                arc,
                                arc,
                            )
                        when {
                            i == cursorIndex -> {
                                g.color =
                                    JBUI.CurrentTheme.List.Selection
                                        .background(panelFocused)
                                g.fill(band)
                                g.color = primaryAccent
                                g.stroke = BasicStroke((1.2f * viewport.zoom.toFloat()).coerceAtLeast(1.0f))
                                g.draw(band)
                            }
                            isHoveredRow -> {
                                g.color =
                                    JBUI.CurrentTheme.List.Hover
                                        .background(true)
                                g.fill(band)
                            }
                            isActiveTarget -> {
                                g.color = alpha(primaryAccent, 26)
                                g.fill(band)
                                g.color = alpha(primaryAccent, 110)
                                g.stroke = BasicStroke((1.0f * viewport.zoom.toFloat()).coerceAtLeast(1.0f))
                                g.draw(band)
                            }
                            isGroupRow -> {
                                g.color = alpha(groupColor, 38)
                                g.fill(band)
                                g.color = alpha(groupColor, 160)
                                g.stroke = BasicStroke((1.0f * viewport.zoom.toFloat()).coerceAtLeast(1.0f))
                                g.draw(band)
                            }
                        }
                    }

                    // Left-side dot-leader metric column matching the Lines of code chart
                    g.font = plainFont
                    val metricCell = plainMetrics.charWidth('0').coerceAtLeast(1)
                    val metricNumText = number(node.entry.value)
                    val metricLine = dotLeader(metricNumText, metricColumns)
                    val metricLeaderLen = metricLine.length - metricNumText.length
                    val metricNumX = (metricRightScreen - metricLine.length * metricCell).toFloat()
                    val metricBaselineY = (centerY + (plainMetrics.ascent - plainMetrics.descent) / 2.0).toFloat()
                    g.color = alpha(UIUtil.getContextHelpForeground(), 150)
                    g.drawString(metricLine.substring(0, metricLeaderLen), metricNumX, metricBaselineY)
                    g.color = numberColor
                    g.drawString(metricNumText, metricNumX + metricLeaderLen * metricCell, metricBaselineY)

                    // Ancestor vertical trunks
                    for (col in 0 until (node.depth - 1).coerceAtLeast(0)) {
                        if (!node.ancestorHasNextSibling[col]) continue
                        val x = viewport.worldToScreenX(columnWorldX(col)).toInt()
                        val lineColor =
                            when {
                                cursorHl?.verticalLineHighlighted(node, col, board.nodes) == true -> primaryAccent
                                hoverHl?.verticalLineHighlighted(node, col, board.nodes) == true -> hoverAccent
                                groupHl?.verticalLineHighlighted(node, col, board.nodes) == true -> groupBranchColor
                                else -> null
                            }
                        g.color = lineColor ?: baseLineColor
                        g.stroke = if (lineColor != null) highlightStroke else normalStroke
                        g.drawLine(x, topY.toInt(), x, bottomY.toInt())
                    }

                    // Own elbow / tee connector
                    if (node.depth > 0) {
                        val col = node.depth - 1
                        val x = viewport.worldToScreenX(columnWorldX(col)).toInt()
                        val midY = centerY.toInt()
                        val rightX = (startX - 3.0 * viewport.zoom).toInt().coerceAtLeast(x + 2)

                        val topColor =
                            when {
                                cursorHl?.let {
                                    it.connectorHighlighted(
                                        node,
                                    ) ||
                                        it.verticalLineHighlighted(node, col, board.nodes)
                                } == true -> primaryAccent
                                hoverHl?.let {
                                    it.connectorHighlighted(
                                        node,
                                    ) ||
                                        it.verticalLineHighlighted(node, col, board.nodes)
                                } == true -> hoverAccent
                                groupHl?.let {
                                    it.connectorHighlighted(
                                        node,
                                    ) ||
                                        it.verticalLineHighlighted(node, col, board.nodes)
                                } == true -> groupBranchColor
                                else -> null
                            }
                        g.color = topColor ?: baseLineColor
                        g.stroke = if (topColor != null) highlightStroke else normalStroke
                        g.drawLine(x, topY.toInt(), x, midY)

                        if (!node.isLastChild) {
                            val bottomColor =
                                when {
                                    cursorHl?.verticalLineHighlighted(node, col, board.nodes) == true -> primaryAccent
                                    hoverHl?.verticalLineHighlighted(node, col, board.nodes) == true -> hoverAccent
                                    groupHl?.verticalLineHighlighted(node, col, board.nodes) == true -> groupBranchColor
                                    else -> null
                                }
                            g.color = bottomColor ?: baseLineColor
                            g.stroke = if (bottomColor != null) highlightStroke else normalStroke
                            g.drawLine(x, midY, x, bottomY.toInt())
                        }

                        val horizColor =
                            when {
                                cursorHl?.connectorHighlighted(node) == true -> primaryAccent
                                hoverHl?.connectorHighlighted(node) == true -> hoverAccent
                                groupHl?.connectorHighlighted(node) == true -> groupBranchColor
                                else -> null
                            }
                        g.color = horizColor ?: baseLineColor
                        g.stroke = if (horizColor != null) highlightStroke else normalStroke
                        g.drawLine(x, midY, rightX, midY)
                    }

                    // Fold chevron
                    var textX = startX.toFloat()
                    if (node.collapsible) {
                        val chevronColor =
                            if (cursorHl?.contains(i) == true || hoverHl?.contains(i) == true) {
                                primaryAccent
                            } else if (groupHl?.contains(i) == true) {
                                groupColor
                            } else {
                                UIUtil.getContextHelpForeground()
                            }
                        drawChevron(g, startX, centerY, node.collapsed, chevronColor)
                        textX += (toggleWidth * viewport.zoom).toFloat()
                    }

                    // Topic/Group family dot for files
                    if (hasFamilyDot(node)) {
                        val family = railModel?.fileFamilies?.get(node.entry.path)
                        if (family != null) {
                            val dotSize = (JBUI.scale(5) * viewport.zoom).roundToInt().coerceAtLeast(3)
                            val dotX = textX.roundToInt()
                            val dotY = (centerY - dotSize / 2.0).roundToInt()
                            g.color = DocumentColumnsPanel.accent(family)
                            g.fillOval(dotX, dotY, dotSize, dotSize)
                        }
                        textX += (familyDotSpace * viewport.zoom).toFloat()
                    }

                    // Label & metric badge
                    val isBranchActive = cursorHl?.contains(i) == true || hoverHl?.contains(i) == true
                    val useBold = i == cursorIndex || i == hoveredIndex || (node.entry.directory && isBranchActive)
                    val labelFont = if (useBold) boldFont else plainFont
                    val lm = if (useBold) boldMetrics else plainMetrics
                    val baselineY = (centerY + (lm.ascent - lm.descent) / 2.0).toFloat()

                    val labelText = nodeLabel(node)
                    g.font = labelFont
                    val viewed = isViewed(node)
                    g.color = if (viewed) UIUtil.getContextHelpForeground() else UIUtil.getLabelForeground()
                    g.drawString(labelText, textX, baselineY)

                    val badgeX = textX + lm.stringWidth(labelText)
                    val badgeText = nodeBadge(node)
                    g.font = plainFont
                    g.color = if (metric.diffSeries != null) numberColor else UIUtil.getContextHelpForeground()
                    g.drawString(badgeText, badgeX, baselineY)
                    var visibleRowEndX = (badgeX + plainMetrics.stringWidth(badgeText)).toDouble()
                    if (groupHl != null && i in groupHl.collapsedContainers) {
                        val dotSize = (JBUI.scale(5) * viewport.zoom).roundToInt().coerceAtLeast(3)
                        val dotX = (visibleRowEndX + JBUI.scale(3) * viewport.zoom).roundToInt()
                        val dotY = (centerY - dotSize / 2.0).roundToInt()
                        g.color = groupColor
                        g.fillOval(dotX, dotY, dotSize, dotSize)
                        visibleRowEndX = (dotX + dotSize).toDouble()
                    }
                    if (canMarkViewed(node)) {
                        val rowEnd = startX + rowContentScreenWidth(node, boldMetrics, plainMetrics)
                        val viewedWidth = (viewedButtonWidth * viewport.zoom).roundToInt()
                        val left = rowEnd - buttonScreenWidth(node)
                        paintViewedButton(g, left + viewedWidth / 2.0, centerY, viewed)
                        visibleRowEndX = left + viewedWidth
                    }
                    if (showRowActions(node)) {
                        val rowWidth = rowContentScreenWidth(node, boldMetrics, plainMetrics)
                        visibleRowEndX = startX + rowWidth
                        var buttonRightX = visibleRowEndX
                        if (hasConnectionButton(node)) {
                            val connWidth = (connectionButtonWidth * viewport.zoom).roundToInt()
                            paintConnectionButton(g, buttonRightX - connWidth / 2.0, centerY, node.entry.path)
                            buttonRightX -= connWidth
                        }
                        if (hasFocusButton(node)) {
                            val focusW = (focusButtonWidth * viewport.zoom).roundToInt()
                            paintFocusButton(g, buttonRightX - focusW / 2.0, centerY, node.entry.path)
                            buttonRightX -= focusW
                        }
                        if (hasBriefButton(node)) {
                            val briefW = (briefButtonWidth * viewport.zoom).roundToInt()
                            paintBriefButton(g, buttonRightX - briefW / 2.0, centerY, node.entry.path)
                            buttonRightX -= briefW
                        }
                        if (hasSummaryButton(node)) {
                            val summaryW = (summaryButtonWidth * viewport.zoom).roundToInt()
                            paintSummaryButton(g, buttonRightX - summaryW / 2.0, centerY, node.entry.path)
                            buttonRightX -= summaryW
                        }
                        if (hasPreviewButton(node)) {
                            val previewW = (previewButtonWidth * viewport.zoom).roundToInt()
                            paintPreviewButton(g, buttonRightX - previewW / 2.0, centerY, node.entry.path)
                        }
                    }
                    paintBriefs(
                        g,
                        node,
                        centerY,
                        plainFont,
                        visibleRowEndX,
                        emphasized = i == cursorIndex || isHoveredRow || isActiveTarget,
                    )
                    layout.summaries[i]?.let { block ->
                        paintSummaryBlock(g, node, block, summaryFont)
                    }
                }
                paintConnections(g)
                paintRail(g)
                paintPreviewPointer(g)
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

        /** A small notch on the docked window's edge, pointing at the row it shows: the link window's, or the source preview's. */
        private fun paintPreviewPointer(g: Graphics2D) {
            connectionPreview.activePanel?.takeIf { it.isVisible }?.let {
                val placement = connectionPreview.placement ?: return
                val anchor = connectionPreview.anchor() ?: return
                return paintPreviewPointer(g, placement, anchor.centerY, connectionPreview.isPinned)
            }
            val panel = sourcePreview.shown?.takeIf { it.isVisible } ?: return
            val placement = sourcePreview.placement ?: return
            val index = board.indexOf(panel.target.path).takeIf { it >= 0 } ?: return
            paintPreviewPointer(g, placement, viewport.worldToScreenY(rowCenterWorld(index)), sourcePreview.pinned != null)
        }

        private fun paintPreviewPointer(
            g: Graphics2D,
            placement: PreviewPlacement,
            centerY: Double,
            pinned: Boolean,
        ) {
            val size = JBUI.scale(7).toDouble()
            if (centerY - size < placement.y + JBUI.scale(4) || centerY + size > placement.bottom - JBUI.scale(4)) return
            val right = placement.side == PreviewSide.RIGHT
            val edge = (if (right) placement.x else placement.right).toDouble()
            val tip = if (right) edge - size else edge + size
            g.color = if (pinned) accentColor else JBColor.border()
            g.fill(
                Path2D.Double().apply {
                    moveTo(edge, centerY - size)
                    lineTo(tip, centerY)
                    lineTo(edge, centerY + size)
                    closePath()
                },
            )
        }

        private fun paintViewedButton(
            g: Graphics2D,
            x: Double,
            y: Double,
            viewed: Boolean,
        ) {
            val radius = (JBUI.scale(5) * viewport.zoom).coerceAtLeast(2.0)
            val size = radius * 2
            g.color = if (viewed) accentColor else UIUtil.getContextHelpForeground()
            g.stroke = BasicStroke(viewport.zoom.toFloat().coerceAtLeast(1f))
            g.draw(RoundRectangle2D.Double(x - radius, y - radius, size, size, radius * 0.4, radius * 0.4))
            if (viewed) {
                g.draw(
                    Path2D.Double().apply {
                        moveTo(x - radius * 0.55, y)
                        lineTo(x - radius * 0.13, y + radius * 0.4)
                        lineTo(x + radius * 0.6, y - radius * 0.4)
                    },
                )
            }
        }

        /** An eye: preview this row's source or diff. Filled while pinned, accented while shown. */
        private fun paintPreviewButton(
            g: Graphics2D,
            x: Double,
            y: Double,
            path: String,
        ) {
            val pinned = sourcePreview.pinned?.path == path
            val shown = sourcePreview.shownTarget?.path == path
            val halfW = (JBUI.scale(6) * viewport.zoom).coerceAtLeast(3.0)
            val halfH = (JBUI.scale(4) * viewport.zoom).coerceAtLeast(2.0)
            val strokeBase = viewport.zoom.toFloat().coerceAtLeast(1f)
            g.color = if (pinned || shown) accentColor else UIUtil.getContextHelpForeground()
            g.stroke = BasicStroke(if (pinned) strokeBase * 1.4f else strokeBase, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.draw(
                Path2D.Double().apply {
                    moveTo(x - halfW, y)
                    quadTo(x, y - halfH * 2, x + halfW, y)
                    quadTo(x, y + halfH * 2, x - halfW, y)
                    closePath()
                },
            )
            val pupil = (JBUI.scale(2) * viewport.zoom).coerceAtLeast(1.5)
            val eye = Ellipse2D.Double(x - pupil, y - pupil, pupil * 2, pupil * 2)
            if (pinned) g.fill(eye) else g.draw(eye)
        }

        private fun paintFocusButton(
            g: Graphics2D,
            x: Double,
            y: Double,
            path: String,
        ) {
            val active = focusSelection?.path == path
            val radius = (JBUI.scale(4) * viewport.zoom).coerceAtLeast(2.0)
            val tick = (JBUI.scale(2) * viewport.zoom).coerceAtLeast(1.0)
            val cx = x.roundToInt()
            val cy = y.roundToInt()
            val r = radius.roundToInt()
            val t = tick.roundToInt()
            val dot = (JBUI.scale(2) * viewport.zoom).roundToInt().coerceAtLeast(2)
            val strokeBase = viewport.zoom.toFloat().coerceAtLeast(1f)
            g.color = if (active) accentColor else UIUtil.getContextHelpForeground()
            g.stroke = BasicStroke(if (active) strokeBase * 1.4f else strokeBase)
            g.drawOval(cx - r, cy - r, r * 2, r * 2)
            g.fillOval(cx - dot / 2, cy - dot / 2, dot, dot)
            g.drawLine(cx, cy - r - t, cx, cy - r + 1)
            g.drawLine(cx, cy + r - 1, cx, cy + r + t)
            g.drawLine(cx - r - t, cy, cx - r + 1, cy)
            g.drawLine(cx + r - 1, cy, cx + r + t, cy)
        }

        private fun paintSummaryButton(
            g: Graphics2D,
            x: Double,
            y: Double,
            path: String,
        ) {
            val active = path in expandedSummaryPaths
            val halfW = (JBUI.scale(4) * viewport.zoom).coerceAtLeast(2.0)
            val halfH = (JBUI.scale(5) * viewport.zoom).coerceAtLeast(2.5)
            val left = (x - halfW).roundToInt()
            val top = (y - halfH).roundToInt()
            val width = (halfW * 2).roundToInt().coerceAtLeast(4)
            val height = (halfH * 2).roundToInt().coerceAtLeast(5)
            val arc = (JBUI.scale(2) * viewport.zoom).roundToInt().coerceAtLeast(1)
            val strokeBase = viewport.zoom.toFloat().coerceAtLeast(1f)
            g.color = if (active) accentColor else UIUtil.getContextHelpForeground()
            g.stroke = BasicStroke(if (active) strokeBase * 1.35f else strokeBase, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.drawRoundRect(left, top, width, height, arc, arc)
            val pad = (JBUI.scale(2) * viewport.zoom).roundToInt().coerceAtLeast(1)
            val textRight = (left + width - pad).coerceAtLeast(left + pad + 1)
            val line1Y = (y - halfH * 0.28).roundToInt()
            val line2Y = (y + halfH * 0.28).roundToInt()
            g.drawLine(left + pad, line1Y, textRight, line1Y)
            g.drawLine(left + pad, line2Y, (left + pad + (textRight - left - pad) * 0.7).roundToInt(), line2Y)
        }

        private fun summaryBlockGeometry(
            node: TreeBoardNode,
            block: WrappedSummaryBlock,
            metrics: FontMetrics,
        ): SummaryBlockGeometry {
            val boxX = viewport.worldToScreenX(nodeContentStartWorldX(node.depth) + summaryIndent)
            val boxY = viewport.worldToScreenY(rowHeaderBottomWorld(node.index) + summaryTopGap)
            val padX = summaryPadX * viewport.zoom
            val padY = summaryPadY * viewport.zoom
            val barW = (JBUI.scale(2) * viewport.zoom).coerceAtLeast(1.5)
            val maxScreenLineW = block.lines.maxOf { metrics.stringWidth(it.text) }.toDouble()
            val boxW = maxOf(block.blockWidth * viewport.zoom, maxScreenLineW + padX * 2 + barW * 0.5)
            val boxH = block.blockHeight * viewport.zoom
            val stepY = block.lineHeight * viewport.zoom
            val textX = (boxX + padX + barW * 0.5).toFloat()
            val firstBaseline = boxY + padY + (stepY - metrics.height) / 2.0 + metrics.ascent
            return SummaryBlockGeometry(boxX, boxY, boxW, boxH, padX, padY, barW, stepY, textX, firstBaseline, metrics)
        }

        fun summaryLinkScreenBounds(
            node: TreeBoardNode,
            match: LineLinkMatch,
        ): Rectangle? {
            val block = rowLayout().summaries[node.index] ?: return null
            val metrics = getFontMetrics(scaledSummaryFont())
            val geom = summaryBlockGeometry(node, block, metrics)
            var result: Rectangle? = null
            for ((idx, line) in block.lines.withIndex()) {
                val span = lineLinkSpans(line, listOf(match)).firstOrNull() ?: continue
                val startX = geom.textX + geom.metrics.stringWidth(line.text.substring(0, span.startCol))
                val endX = geom.textX + geom.metrics.stringWidth(line.text.substring(0, span.endCol))
                val topY = geom.boxY + geom.padY + idx * geom.stepY
                val rect =
                    Rectangle(
                        floor(startX.toDouble()).toInt(),
                        floor(topY).toInt(),
                        ceil((endX - startX).toDouble()).toInt().coerceAtLeast(1),
                        ceil(geom.stepY).toInt().coerceAtLeast(1),
                    )
                result = result?.union(rect) ?: rect
            }
            return result
        }

        private fun textLinkAt(point: Point): SummaryLinkHit? {
            val wy = viewport.screenToWorldY(point.y.toDouble())
            val node = board.nodes.getOrNull(rowIndexAtWorldY(wy)) ?: return null
            if (wy >= rowHeaderBottomWorld(node.index)) return summaryLinkAt(node, point)
            if (briefs == null) return null
            val metrics = getFontMetrics(scaledFont(bold = false))
            for ((segment, x) in positionedBriefs(node, metrics)) {
                val key = SummaryText(node.entry.path, segment.text)
                val match =
                    briefLinkSpans(key, segment).firstOrNull {
                        val start = x + metrics.stringWidth(segment.text.substring(0, it.startCol))
                        val end = x + metrics.stringWidth(segment.text.substring(0, it.endCol))
                        point.x >= start && point.x < end
                    }
                if (match != null) return SummaryLinkHit(key, match.match)
            }
            return null
        }

        private fun summaryLinkAt(
            node: TreeBoardNode,
            point: Point,
        ): SummaryLinkHit? {
            val block = rowLayout().summaries[node.index] ?: return null
            val path = node.entry.path
            val key = SummaryText(path, fileSummaries.getValue(path))
            val matches = resolvedSummaryLinks[key]?.matches.orEmpty()
            if (matches.isEmpty()) return null
            val metrics = getFontMetrics(scaledSummaryFont())
            val geom = summaryBlockGeometry(node, block, metrics)
            if (point.x < geom.boxX || point.x > geom.boxX + geom.boxW || point.y < geom.boxY || point.y > geom.boxY + geom.boxH) {
                return null
            }
            val lineIdx = floor((point.y - (geom.boxY + geom.padY)) / geom.stepY).toInt()
            val line = block.lines.getOrNull(lineIdx) ?: return null
            for (span in lineLinkSpans(line, matches)) {
                val startX = geom.textX + geom.metrics.stringWidth(line.text.substring(0, span.startCol))
                val endX = geom.textX + geom.metrics.stringWidth(line.text.substring(0, span.endCol))
                if (point.x >= startX && point.x <= endX) {
                    return SummaryLinkHit(key, span.match)
                }
            }
            return null
        }

        private fun showSummaryLinkPopup(
            hit: SummaryLinkHit,
            e: MouseEvent,
        ): Boolean {
            val follower = summaryFollower(hit.text) ?: return false
            val link = hit.match.link
            val menu = JPopupMenu()
            follower.addMenuItems(menu, link, e.point, hasSelection = false)
            val primary = link.primaryPath
            if (link.kind == ReportTargetKind.FILE && primary != null && !link.isAmbiguous) {
                summaryFileMenuItems?.invoke(primary, link.lines)?.forEach(menu::add)
            }
            if (menu.componentCount == 0) return false
            menu.show(this@TreeBoardCanvas, e.x, e.y)
            return true
        }

        private fun paintSummaryBlock(
            g: Graphics2D,
            node: TreeBoardNode,
            block: WrappedSummaryBlock,
            font: Font,
        ) {
            g.font = font
            val geom = summaryBlockGeometry(node, block, g.getFontMetrics(font))
            val arc = 6.0 * viewport.zoom
            val shape = RoundRectangle2D.Double(geom.boxX, geom.boxY, geom.boxW, geom.boxH, arc, arc)
            g.color = summaryBgColor
            g.fill(shape)
            g.color = JBColor.border()
            g.stroke = BasicStroke((1.0f * viewport.zoom.toFloat()).coerceAtLeast(1.0f))
            g.draw(shape)
            val barMargin = 2.0 * viewport.zoom
            g.color = alpha(accentColor, 180)
            g.fill(
                RoundRectangle2D.Double(
                    geom.boxX,
                    geom.boxY + barMargin,
                    geom.barW,
                    (geom.boxH - barMargin * 2).coerceAtLeast(1.0),
                    geom.barW,
                    geom.barW,
                ),
            )
            val path = node.entry.path
            val key = SummaryText(path, fileSummaries.getValue(path))
            val matches = resolvedSummaryLinks[key]?.matches.orEmpty()
            for ((idx, line) in block.lines.withIndex()) {
                val baseline = (geom.firstBaseline + idx * geom.stepY).toFloat()
                paintLinkedLine(g, key, line.text, lineLinkSpans(line, matches), geom.textX, baseline, geom.metrics)
            }
        }

        private fun paintLinkedLine(
            g: Graphics2D,
            key: SummaryText,
            text: String,
            spans: List<SummaryLinkSpan>,
            x: Float,
            baseline: Float,
            metrics: FontMetrics,
        ) {
            var col = 0
            var start = x
            val underlineY = (baseline + 1.5f * viewport.zoom.toFloat()).roundToInt()
            for (span in spans) {
                g.color = UIUtil.getLabelForeground()
                g.drawString(text.substring(col, span.startCol), start, baseline)
                start = x + metrics.stringWidth(text.substring(0, span.startCol))
                val end = x + metrics.stringWidth(text.substring(0, span.endCol))
                val hovered = hoveredSummaryLink == SummaryLinkHit(key, span.match)
                g.color = JBUI.CurrentTheme.Link.Foreground.ENABLED
                g.drawString(text.substring(span.startCol, span.endCol), start, baseline)
                val weight = if (hovered) 1.6f else 1.0f
                val minimum = if (hovered) 1.5f else 1.0f
                g.stroke = BasicStroke((weight * viewport.zoom.toFloat()).coerceAtLeast(minimum))
                g.drawLine(start.roundToInt(), underlineY, end.roundToInt().coerceAtLeast(start.roundToInt() + 1), underlineY)
                start = end
                col = span.endCol
            }
            g.color = UIUtil.getLabelForeground()
            g.drawString(text.substring(col), start, baseline)
        }

        private fun paintBriefButton(
            g: Graphics2D,
            x: Double,
            y: Double,
            path: String,
        ) {
            val active = requestedBriefPath == path
            val half = (JBUI.scale(5) * viewport.zoom).coerceAtLeast(2.0)
            val gap = (JBUI.scale(3) * viewport.zoom).coerceAtLeast(1.5)
            val left = (x - half).roundToInt()
            g.color = if (active) accentColor else UIUtil.getContextHelpForeground()
            g.stroke =
                BasicStroke(
                    viewport.zoom.toFloat().coerceAtLeast(1f) * if (active) 1.4f else 1f,
                    BasicStroke.CAP_ROUND,
                    BasicStroke.JOIN_ROUND,
                )
            // Three text lines of decreasing length.
            for ((row, length) in listOf(1.0, 0.75, 0.5).withIndex()) {
                val lineY = (y + (row - 1) * gap).roundToInt()
                g.drawLine(left, lineY, (left + 2 * half * length).roundToInt(), lineY)
            }
        }

        private fun positionedBriefs(
            node: TreeBoardNode,
            metrics: FontMetrics,
        ): List<Pair<BriefSegment, Float>> {
            val segments = briefSegments(node.entry.path)
            if (segments.isEmpty()) return emptyList()
            val startUnpanned = briefStartUnpanned(node, getFontMetrics(scaledFont(bold = true)), metrics) ?: return emptyList()
            var x = (startUnpanned + viewport.panX).toFloat()
            val separatorWidth = metrics.stringWidth(BRIEF_SEPARATOR)
            return segments.map { segment ->
                val textStart = x + metrics.stringWidth(segment.prefix)
                x = textStart + metrics.stringWidth(segment.text) + separatorWidth
                segment to textStart
            }
        }

        private fun briefLinkSpans(
            key: SummaryText,
            segment: BriefSegment,
        ): List<SummaryLinkSpan> {
            if (!segment.ready) return emptyList()
            val matches = resolvedSummaryLinks[key]?.matches.orEmpty()
            if (matches.isEmpty()) return emptyList()
            val text = segment.text
            return lineLinkSpans(WrappedSummaryLine(text, 0, text.length, IntArray(text.length) { it }), matches)
        }

        private fun paintBriefLeader(
            g: Graphics2D,
            path: String,
            visibleRowEndX: Double,
            briefStartX: Double,
            centerY: Double,
            emphasized: Boolean,
        ) {
            val current = briefs ?: return
            val leaderStartX = visibleRowEndX + JBUI.scale(6) * viewport.zoom
            val leaderEndX = briefStartX - JBUI.scale(6) * viewport.zoom
            if (leaderEndX - leaderStartX < JBUI.scale(4) * viewport.zoom) return
            val strokeWidth = (JBUI.scale(if (emphasized) 2 else 1) * viewport.zoom).toFloat().coerceAtLeast(if (emphasized) 1.6f else 1.2f)
            val solid = BasicStroke(strokeWidth, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            val dashed =
                BasicStroke(
                    strokeWidth,
                    BasicStroke.CAP_BUTT,
                    BasicStroke.JOIN_ROUND,
                    1f,
                    floatArrayOf(strokeWidth * 3, strokeWidth * 2),
                    0f,
                )
            val x1 = leaderStartX.roundToInt()
            val x2 = leaderEndX.roundToInt()
            val yMid = centerY.roundToInt()
            if (path == current.path) {
                g.color = alpha(accentColor, if (emphasized) 220 else 150)
                g.stroke = solid
                g.drawLine(x1, yMid, x2, yMid)
                return
            }
            val hasIncoming = path in current.incoming
            val hasOutgoing = path in current.outgoing
            when {
                hasIncoming && hasOutgoing -> {
                    val dy = (2.0 * viewport.zoom).roundToInt().coerceAtLeast(2)
                    g.color = alpha(incomingColor, if (emphasized) 235 else 175)
                    g.stroke = dashed
                    g.drawLine(x1, yMid - dy, x2, yMid - dy)
                    g.color = alpha(outgoingColor, if (emphasized) 235 else 175)
                    g.stroke = solid
                    g.drawLine(x1, yMid + dy, x2, yMid + dy)
                }
                hasIncoming -> {
                    g.color = alpha(incomingColor, if (emphasized) 235 else 175)
                    g.stroke = dashed
                    g.drawLine(x1, yMid, x2, yMid)
                }
                hasOutgoing -> {
                    g.color = alpha(outgoingColor, if (emphasized) 235 else 175)
                    g.stroke = solid
                    g.drawLine(x1, yMid, x2, yMid)
                }
            }
        }

        private fun paintBriefs(
            g: Graphics2D,
            node: TreeBoardNode,
            centerY: Double,
            font: Font,
            visibleRowEndX: Double,
            emphasized: Boolean,
        ) {
            g.font = font
            val metrics = g.getFontMetrics(font)
            val positioned = positionedBriefs(node, metrics)
            if (positioned.isEmpty()) return
            val first = positioned.first()
            val briefStartX = (first.second - metrics.stringWidth(first.first.prefix)).toDouble()
            paintBriefLeader(g, node.entry.path, visibleRowEndX, briefStartX, centerY, emphasized)
            val baseline = (centerY + (metrics.ascent - metrics.descent) / 2.0).toFloat()
            for ((index, entry) in positioned.withIndex()) {
                val (segment, x) = entry
                val prefixX = x - metrics.stringWidth(segment.prefix)
                if (index > 0) {
                    g.color = UIUtil.getContextHelpForeground()
                    g.drawString(BRIEF_SEPARATOR, prefixX - metrics.stringWidth(BRIEF_SEPARATOR), baseline)
                }
                g.color = segment.color
                g.drawString(segment.prefix, prefixX, baseline)
                val key = SummaryText(node.entry.path, segment.text)
                paintLinkedLine(g, key, segment.text, briefLinkSpans(key, segment), x, baseline, metrics)
            }
        }

        private fun paintConnectionButton(
            g: Graphics2D,
            x: Double,
            y: Double,
            path: String,
        ) {
            val active = connectionSelection?.path == path
            val radius = (JBUI.scale(5) * viewport.zoom).coerceAtLeast(2.0)
            val dot = (JBUI.scale(3) * viewport.zoom).roundToInt().coerceAtLeast(2)
            val left = (x - radius).roundToInt()
            val right = (x + radius).roundToInt()
            val upper = (y - radius).roundToInt()
            val lower = (y + radius).roundToInt()
            val middle = y.roundToInt()
            g.color = if (active) outgoingColor else UIUtil.getContextHelpForeground()
            g.stroke = BasicStroke(viewport.zoom.toFloat().coerceAtLeast(1f))
            g.drawLine(left, middle, right, upper)
            g.drawLine(left, middle, right, lower)
            g.fillOval(left - dot / 2, middle - dot / 2, dot, dot)
            g.fillOval(right - dot / 2, upper - dot / 2, dot, dot)
            g.fillOval(right - dot / 2, lower - dot / 2, dot, dot)
        }

        private fun visibleConnections(): List<Pair<Int, Int>> {
            val selection = connectionSelection ?: return emptyList()
            val links = selection.connections ?: return emptyList()
            val selected = board.indexOf(selection.path)
            if (selected < 0) return emptyList()
            return links.incoming.keys.mapNotNull { path -> board.indexOf(path).takeIf { it >= 0 }?.let { it to selected } } +
                links.outgoing.keys.mapNotNull { path -> board.indexOf(path).takeIf { it >= 0 }?.let { selected to it } }
        }

        private fun connectionLaneOffset(index: Int) = JBUI.scale(24) + index * JBUI.scale(12)

        private fun connectionRoutes(): List<ConnectionRoute> {
            routes?.let { return it }
            val bold = getFontMetrics(scaledFont(true))
            val plain = getFontMetrics(scaledFont(false))
            val links = visibleConnections().sortedBy { (from, to) -> kotlin.math.abs(from - to) }
            if (links.isEmpty()) return emptyList<ConnectionRoute>().also { routes = it }
            val selected = board.indexOf(connectionSelection?.path)
            val layout = rowLayout()

            // Links start after a row's briefs and expanded summary block so their lines never cross the text.
            fun rowRight(node: TreeBoardNode): Int {
                val briefRight = briefRightUnpanned(node, bold, plain)
                val headerRight =
                    if (briefRight != null) {
                        briefRight.roundToInt() + (JBUI.scale(6) * viewport.zoom).roundToInt()
                    } else {
                        (nodeContentStartWorldX(node.depth) * viewport.zoom).roundToInt() + rowContentScreenWidth(node, bold, plain)
                    }
                val summaryRight =
                    layout.summaries[node.index]?.let { block ->
                        ((nodeContentStartWorldX(node.depth) + summaryIndent + block.blockWidth) * viewport.zoom).roundToInt()
                    } ?: 0
                return maxOf(headerRight, summaryRight)
            }
            val right =
                rowWidthAtZoom?.takeIf { it.first == viewport.zoom }?.second
                    ?: board.nodes.maxOf(::rowRight).also { rowWidthAtZoom = viewport.zoom to it }
            return links
                .mapIndexed { index, (from, to) ->
                    val outgoing = from == selected
                    val offset = JBUI.scale(4) * viewport.zoom * if (outgoing) 1 else -1
                    val y1 = viewport.worldToScreenY(rowCenterWorld(from)) + offset
                    val y2 = viewport.worldToScreenY(rowCenterWorld(to)) + offset
                    val x1 = rowRight(board.nodes[from]) + viewport.panX
                    val x2 = rowRight(board.nodes[to]) + viewport.panX
                    val bend = right + viewport.panX + connectionLaneOffset(index) * viewport.zoom
                    ConnectionRoute(board.nodes[from].entry.path, board.nodes[to].entry.path, outgoing, x1, y1, bend, x2, y2)
                }.also { routes = it }
        }

        private fun connectionAt(point: Point): ConnectionRoute? {
            if (connectionSelection?.connections == null) return null
            val radius = JBUI.scale(7)
            var best = (radius * radius).toDouble()
            var nearest: ConnectionRoute? = null
            for (route in connectionRoutes().asReversed()) {
                val distance = route.distanceSq(point)
                if (distance < best) {
                    nearest = route
                    best = distance
                }
            }
            return nearest
        }

        private fun connectionSiteFor(route: ConnectionRoute): TreeConnectionSite? {
            val links = connectionSelection?.connections ?: return null
            return if (route.outgoing) links.outgoing[route.to] else links.incoming[route.from]
        }

        private fun connectionTarget(route: ConnectionRoute): TreeConnectionTarget? =
            connectionSiteFor(route)?.let { connectionTarget(route, it) }

        /** The link window anchors on the row at the link's far end, the file other than the selected one. */
        private fun connectionTarget(
            route: ConnectionRoute,
            site: TreeConnectionSite,
        ) = TreeConnectionTarget(route.from, route.to, site, if (route.outgoing) route.to else route.from)

        /** The linked row's screen bounds, stretched right to its link lane so the window never covers the link. */
        fun connectionAnchorBounds(link: TreeConnectionTarget): Rectangle? {
            val node = board.nodes.getOrNull(board.indexOf(link.linkedPath)) ?: return null
            val row = rowScreenBounds(node)
            val route = connectionRoutes().firstOrNull { it.from == link.from && it.to == link.to } ?: return row
            val right = maxOf(row.x + row.width, ceil(route.bend).toInt() + JBUI.scale(4))
            return Rectangle(row.x, row.y, right - row.x, row.height)
        }

        private fun previewConnection(event: MouseEvent): Boolean {
            val route = connectionAt(event.point) ?: return false
            val site = connectionSiteFor(route) ?: return false
            connectionPreview.togglePin(connectionTarget(route, site))
            return true
        }

        private fun activateConnection(event: MouseEvent): Boolean {
            val route = connectionAt(event.point) ?: return false
            val site = connectionSiteFor(route) ?: return false
            openConnection?.invoke(route.from, route.to, site, RelativePoint(event))
            return true
        }

        private fun paintConnections(g: Graphics2D) {
            val links = connectionRoutes()
            val arrow = (JBUI.scale(6) * viewport.zoom).coerceAtLeast(3.0)

            fun draw(
                route: ConnectionRoute,
                highlighted: Boolean,
            ) {
                val (_, _, outgoing, x1, y1, bend, x2, y2) = route
                if (maxOf(y1, y2) < 0 || minOf(y1, y2) > height) return
                val weight = JBUI.scale(if (highlighted) 4 else 2)
                val strokeWidth = (weight * viewport.zoom).toFloat().coerceAtLeast(weight.toFloat())
                val solid = BasicStroke(strokeWidth, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                val dashed =
                    BasicStroke(
                        strokeWidth,
                        BasicStroke.CAP_BUTT,
                        BasicStroke.JOIN_ROUND,
                        1f,
                        floatArrayOf(strokeWidth * 3, strokeWidth * 2),
                        0f,
                    )
                g.color = if (outgoing) outgoingColor else incomingColor
                g.stroke = if (outgoing) solid else dashed
                g.draw(
                    Path2D.Double().apply {
                        moveTo(x1, y1)
                        lineTo(bend, y1)
                        lineTo(bend, y2)
                        lineTo(x2, y2)
                    },
                )
                g.stroke = solid
                g.drawLine(x2.roundToInt(), y2.roundToInt(), (x2 + arrow).roundToInt(), (y2 - arrow / 2).roundToInt())
                g.drawLine(x2.roundToInt(), y2.roundToInt(), (x2 + arrow).roundToInt(), (y2 + arrow / 2).roundToInt())
            }
            // The hovered link, and the one the link window shows, draw on top and bolder.
            val shown = connectionPreview.activePair

            fun highlighted(route: ConnectionRoute) = route == hoveredRoute || (route.from to route.to) == shown
            for (route in links) if (!highlighted(route)) draw(route, false)
            for (route in links) if (highlighted(route)) draw(route, true)
        }

        private fun paintGrid(g: Graphics2D) {
            val stepWorld = rowHeight
            val stepScreen = stepWorld * viewport.zoom
            if (stepScreen < 8.0) return
            val dotColor = TreeBoardPalette.gridDot
            g.color = dotColor
            val startWX = floor(viewport.screenToWorldX(0.0) / stepWorld) * stepWorld
            val endWX = viewport.screenToWorldX(width.toDouble())
            val startWY = floor(viewport.screenToWorldY(0.0) / stepWorld) * stepWorld
            val endWY = viewport.screenToWorldY(height.toDouble())
            val dotSize = (1.5 * viewport.zoom).roundToInt().coerceIn(1, 3)
            var wx = startWX
            while (wx <= endWX) {
                val sx = viewport.worldToScreenX(wx).roundToInt()
                var wy = startWY
                while (wy <= endWY) {
                    val sy = viewport.worldToScreenY(wy).roundToInt()
                    g.fillRect(sx, sy, dotSize, dotSize)
                    wy += stepWorld
                }
                wx += stepWorld
            }
        }

        private fun drawChevron(
            g: Graphics2D,
            startX: Double,
            centerY: Double,
            collapsed: Boolean,
            color: Color,
        ) {
            val cx = startX + (toggleWidth * viewport.zoom) * 0.42
            val cy = centerY
            val r = (3.6 * viewport.zoom).coerceAtLeast(2.5)
            val poly =
                if (collapsed) {
                    Polygon(
                        intArrayOf((cx - r * 0.5).roundToInt(), (cx + r * 0.8).roundToInt(), (cx - r * 0.5).roundToInt()),
                        intArrayOf((cy - r).roundToInt(), cy.roundToInt(), (cy + r).roundToInt()),
                        3,
                    )
                } else {
                    Polygon(
                        intArrayOf((cx - r).roundToInt(), (cx + r).roundToInt(), cx.roundToInt()),
                        intArrayOf((cy - r * 0.5).roundToInt(), (cy - r * 0.5).roundToInt(), (cy + r * 0.8).roundToInt()),
                        3,
                    )
                }
            g.color = color
            g.fillPolygon(poly)
        }
    }

    private fun alpha(
        color: Color,
        alpha: Int,
    ) = Color(color.red, color.green, color.blue, alpha.coerceIn(0, 255))

    private fun number(value: Long) = String.format(Locale.US, "%,d", value)

    private fun valueText(value: Long) = "${number(value)} ${metric.unitText(value)}"

    private fun fileCount(files: Int) = "${number(files.toLong())} ${if (files == 1) "file" else "files"}"

    private companion object {
        const val FONT_RATIO = 1.05f
        const val SUMMARY_FONT_SCALE = 1.1f
        const val PAGE_ROWS = 12
        const val HUD_MARGIN = 10
        const val HUD_GAP = 8
        const val PAN_THRESHOLD_PX = 4.0
        const val ZOOM_WHEEL_BASE = 1.15
        const val BRIEF_SEPARATOR = "   ·   "
        const val METRIC_MIN_CHARS = 10
        const val METRIC_LEADER_PADDING = 4
        val outgoingColor = JBColor(Color(0x087D76), Color(0x65C9BD))
        val incomingColor = JBColor(Color(0x7050AA), Color(0xBD9BFD))
        val summaryBgColor: Color get() = TreeBoardPalette.card
    }
}
