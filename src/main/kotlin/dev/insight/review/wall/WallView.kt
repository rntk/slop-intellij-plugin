package dev.insight.review.wall

import com.intellij.ide.ui.AntialiasingType
import com.intellij.ide.ui.UISettings
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diff.DiffColors
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.insight.InsightBundle
import dev.insight.context.installContextKeys
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolCandidateFile
import dev.insight.links.SymbolHints
import dev.insight.links.SymbolLinkNavigator
import dev.insight.links.SymbolMention
import dev.insight.review.FileSummaries
import dev.insight.review.ReportLink
import dev.insight.review.ui.AtomRowTransitions
import dev.insight.review.ui.ContextualLinkedTextNavigator
import dev.insight.review.ui.LinkedTextNavigator
import dev.insight.review.ui.LinkedTextPane
import dev.insight.review.ui.ReviewWorkspace
import dev.insight.review.ui.openReportFile
import dev.insight.review.ui.openReportFileAsync
import dev.insight.settings.PreferenceKeys
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.CardChrome
import dev.insight.ui.UiMotion
import dev.insight.ui.accessibleAs
import dev.insight.ui.keyboardReachable
import dev.insight.ui.labelListCellRenderer
import dev.insight.ui.paintFocusRing
import dev.insight.ui.pixelBorder
import dev.insight.ui.uiCoroutineScope
import dev.insight.ui.useCtrlTabTraversal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.jetbrains.annotations.TestOnly
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.event.ActionEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusEvent
import java.awt.event.FocusListener
import java.awt.event.HierarchyEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.font.FontRenderContext
import java.awt.geom.Point2D
import java.awt.geom.RoundRectangle2D
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JToggleButton
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.ToolTipManager
import javax.swing.event.ChangeListener
import javax.swing.text.JTextComponent
import javax.swing.text.View
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt

/** Optional reviewed/viewed tracking passed to [WallView] to mark files viewed and filter to unviewed files. */
internal data class WallReviewSupport(
    val isReviewed: (path: String) -> Boolean,
    val setReviewed: (path: String, reviewed: Boolean) -> Unit,
    val canReview: (path: String) -> Boolean = { true },
    val setReviewedAll: (paths: List<String>, reviewed: Boolean) -> Unit = { paths, reviewed ->
        paths.forEach { setReviewed(it, reviewed) }
    },
)

/**
 * A wall page: one custom-painted block per file on a pannable, zoomable surface, as a diff's `git diff` rows or a source file's
 * numbered lines. Blocks drag anywhere and come to front; their positions last while the scope stays the same, so the one [card]
 * is reused across canvas rebuilds. Painting rather than embedding editors keeps a wall of many files light; positions are kept at
 * 100% and painted at the zoom, with the editor font scaled, so text stays crisp and hit-testing stays plain Swing.
 */
internal class WallView(
    /** The client's words and component names. */
    private val labels: WallLabels,
    /** Opens the file at the block's path in the client's own view, at the line when one was double-clicked. */
    private val openLine: (path: String, line: WallLine?) -> Unit,
    /** Shown as a link when the wall holds a subset of the review's files. */
    private val showAll: () -> Unit,
    /** Each file's chats, opened from the Chat tab on its block's right edge; without them blocks have no tab. */
    private val chats: WallChats? = null,
    /** Colours the blocks' rows with the IDE's syntax highlighting; without it rows paint in plain colours. */
    private val highlighter: WallHighlighter? = null,
    /** Opens the file at a block's path on a canvas session; without it the block's "..." menu has no such item. */
    private val openOnCanvas: ((path: String) -> Unit)? = null,
    /** Called with a block, the row under the pointer (null on the header, padding or summary) and the point when a block is right-clicked; without it right-click does nothing. */
    private val onContext: ((block: WallBlock, line: WallLine?, point: RelativePoint) -> Unit)? = null,
    /**
     * Asks for the summary of the file at a path that has none, when its Summary switch is pressed; true when it is being written,
     * and then arrives, or leaves [FileSummaries.pending] of [WallContent.summaries], in a later [show]. Without it only files with a summary have the switch.
     */
    private val summarize: ((path: String) -> Boolean)? = null,
    /** Multiplier for the shared card width at 100% zoom. */
    private val cardWidthScale: Double = 1.0,
    /** Number of blocks loaded per chunk onto the wall so large scopes stay responsive. */
    internal val loadChunk: Int = WALL_LOAD_CHUNK,
) : Disposable {
    private var project: Project? = null
    private var ownedScope: CoroutineScope? = null
    private val textScope: CoroutineScope? get() = ownedScope
    private var linkHost: WallLinkHost? = null
    private var canSummarize: ((path: String) -> Boolean)? = null
    private var onRemoveBlock: ((path: String) -> Unit)? = null
    private var review: WallReviewSupport? = null

    internal constructor(
        labels: WallLabels,
        openLine: (path: String, line: WallLine?) -> Unit,
        showAll: () -> Unit,
        chats: WallChats?,
        highlighter: WallHighlighter?,
        openOnCanvas: ((path: String) -> Unit)?,
        onContext: ((block: WallBlock, line: WallLine?, point: RelativePoint) -> Unit)?,
        summarize: ((path: String) -> Boolean)?,
        cardWidthScale: Double,
        links: WallLinkSupport,
        loadChunk: Int = WALL_LOAD_CHUNK,
    ) : this(labels, openLine, showAll, chats, highlighter, openOnCanvas, onContext, summarize, cardWidthScale, loadChunk) {
        project = links.project
        linkHost = links.linkHost
        canSummarize = links.canSummarize
        onRemoveBlock = links.onRemoveBlock
        ownedScope =
            if (links.project != null || links.coroutineScope != null) {
                uiCoroutineScope(links.project, links.coroutineScope)
            } else {
                null
            }
    }

    internal constructor(
        labels: WallLabels,
        openLine: (path: String, line: WallLine?) -> Unit,
        showAll: () -> Unit,
        chats: WallChats?,
        highlighter: WallHighlighter?,
        openOnCanvas: ((path: String) -> Unit)?,
        onContext: ((block: WallBlock, line: WallLine?, point: RelativePoint) -> Unit)?,
        summarize: ((path: String) -> Boolean)?,
        cardWidthScale: Double,
        links: WallLinkSupport,
        loadChunk: Int = WALL_LOAD_CHUNK,
        review: WallReviewSupport?,
    ) : this(labels, openLine, showAll, chats, highlighter, openOnCanvas, onContext, summarize, cardWidthScale, links, loadChunk) {
        this.review = review
        unviewedLink.isVisible = review != null
    }

    private val label =
        JLabel().apply {
            foreground = UIUtil.getContextHelpForeground()
            font = JBFont.small()
            toolTipText = labels.controls
        }
    private val zoomLabel =
        JLabel("100%").apply {
            name = "${labels.id}-zoom"
            foreground = ColorUtil.withAlpha(UIUtil.getContextHelpForeground(), 0.8)
            font = headerControlFont()
            toolTipText = "Zoom; click for 100% (${WALL_MENU_KEY}0)"
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(
                object : MouseAdapter() {
                    override fun mouseClicked(e: MouseEvent) {
                        zoomTo(1.0)
                    }
                },
            )
        }
    private val allLink = ActionLink(labels.showAll) { showAll() }.apply { font = headerControlFont() }

    /** Opens the host's context picker over every file open on the wall; there only when the host sets [onContextAll]. */
    internal var onContextAll: ((RelativePoint) -> Unit)? = null
        set(value) {
            field = value
            contextLink.isVisible = value != null
        }
    private val contextLink: ActionLink =
        ActionLink("Context") { onContextAll?.invoke(RelativePoint.getSouthWestOf(contextLink)) }.apply {
            name = "${labels.id}-context"
            font = headerControlFont()
            toolTipText = "Pick a scope over every file open on the wall: summarize, chat, open elsewhere or use Git"
            isVisible = false
        }

    /** Unfolds the wall's own chat about all its files; there only with [chats]. */
    private val canvasChatLink =
        ActionLink(labels.canvasChatLink) { toggleCanvasChat() }.apply {
            name = "${labels.id}-canvas-chat-link"
            font = headerControlFont()
            toolTipText = labels.canvasChatLinkTooltip
            isVisible = chats != null
        }

    /** How the blocks are laid out; the reader's last choice opens the next wall. */
    internal var mode: WallMode = loadMode()
        private set

    /** Switches between the cards and the skim column. */
    private val modeLink =
        ActionLink(modeLinkText()) { switchMode(if (mode == WallMode.SKIM) WallMode.CARDS else WallMode.SKIM) }.apply {
            name = "${labels.id}-mode"
            font = headerControlFont()
            toolTipText = modeLinkTooltip()
        }

    /** Filters the wall to unviewed files when [review] is available. */
    internal var showOnlyUnviewed: Boolean = false
        private set
    private val unviewedLink =
        ActionLink(unviewedLinkText()) { setShowOnlyUnviewed(!showOnlyUnviewed) }.apply {
            name = "${labels.id}-unviewed"
            font = headerControlFont()
            toolTipText = unviewedLinkTooltip()
            isVisible = review != null
        }

    /** Marks every reviewable file on the wall viewed, or unviewed when all are already viewed. */
    private val markAllViewedLink =
        ActionLink("Mark all viewed") { toggleAllViewed() }.apply {
            name = "${labels.id}-mark-all-viewed"
            font = headerControlFont()
            toolTipText = "Mark all files on this wall as viewed"
            isVisible = false
        }

    /** Shows the summary of every file that has one above its rows, or hides them again; never asks for new summaries. */
    private val summariesLink =
        ActionLink("Summaries") { toggleAllSummaries() }.apply {
            name = "${labels.id}-summaries"
            font = headerControlFont()
            isVisible = false
        }

    /** Loads the next chunk of files when a large wall is chunked. */
    private val loadMoreLink =
        ActionLink("") { loadMore() }.apply {
            name = "${labels.id}-load-more"
            font = headerControlFont()
            isVisible = false
        }
    private val surface = Surface()
    private val header =
        JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(4))).apply {
            isOpaque = false
            add(label)
            add(zoomLabel)
            for (control in listOf(
                modeLink,
                unviewedLink,
                markAllViewedLink,
                summariesLink,
                loadMoreLink,
                allLink,
                contextLink,
                canvasChatLink,
            )) {
                add(HeaderDivider(control))
                add(control)
            }
        }

    /** The wall's card; a page lifts [header] out of it to pin the header above its scroll pane. */
    internal class Card(
        val header: JPanel,
    ) : JPanel(BorderLayout())

    val card: JPanel =
        Card(header).apply {
            name = labels.id
            background = UIUtil.getPanelBackground()
            add(header, BorderLayout.NORTH)
            add(surface, BorderLayout.CENTER)
        }

    init {
        if (mode == WallMode.SKIM) label.toolTipText = labels.skimControls
    }

    private var scope: WallScope? = null
    private var lastContent: WallContent? = null
    private var allPaths: List<String> = emptyList()
    private val loadedPaths = linkedSetOf<String>()
    private val filteredLoadedPaths = mutableSetOf<String>()
    private var shown: List<WallBlock> = emptyList()
    private var listedShownCount = 0
    private val summaryState = WallSummaryState()
    private val cardMotion = AtomRowTransitions()
    private val summaryMotion = AtomRowTransitions()
    private val contentTimer = Timer(15) { advanceContentMotion() }

    @set:TestOnly
    internal var animateContent: Boolean? = null

    @set:TestOnly
    internal var contentTime: () -> Long = { System.nanoTime() / 1_000_000 }

    /** Paths among [WallSummaryState.openedPaths] currently materialized as rich HTML summary panes. */
    private var activeSummaryPaths: Set<String> = emptySet()

    /** Where each block sits at 100%, by path. */
    private val positions = mutableMapOf<String, Point>()

    /** Cached logical bounds recorded during layout, by path. */
    private val layoutRects = mutableMapOf<String, WallRect>()

    /** Paths whose remaining cut lines have been materialized on demand. */
    private val expandedLinePaths = mutableSetOf<String>()
    private val expandedLineBlocks = mutableMapOf<String, Pair<WallBlock, WallBlock>>()
    private var views: List<BlockView> = emptyList()
    private var moreView: MoreView? = null
    private var morePosition: Point? = null
    internal val totalFilesCount: Int get() = allPaths.size
    internal val remainingFilesCount: Int get() = (allPaths.size - listedShownCount).coerceAtLeast(0)

    /** Card width locked once blocks are arranged so newly added wider cards never overlap existing columns. */
    private var lockedCardWidth: Int? = null

    /** Keep the overview's slots during filtering, until another layout operation needs to reflow it. */
    private var filteredCardWidth: Int? = null

    /** Path of the card whose text link is currently adding a new card, so the new card lands beside it. */
    private var pendingAnchorPath: String? = null

    /** Path and 0-based row indices currently highlighted after following a line/symbol link. */
    private var highlightedTarget: Pair<String, Set<Int>>? = null
    private var highlightClearTimer: Timer? = null

    /** Compact blocks by path, with the height (at 100%) each is capped at. */
    private val compact = mutableMapOf<String, Int>()

    /** Blocks the reader turned compact off for, which a pack must not make compact again. */
    private val expanded = mutableSetOf<String>()

    /** How far (at 100%) each compact block's body is scrolled. */
    private val scrolls = mutableMapOf<String, Int>()

    /** Horizontal body offsets at 100%, independent of the fixed headers. */
    private val horizontalScrolls = mutableMapOf<String, Int>()

    /** Blocks the skim column shows as their header alone. */
    private val folded = mutableSetOf<String>()

    /** Where the other mode left the wall, restored when the reader switches back within the same scope. */
    private val modeStates = mutableMapOf<WallMode, ModeState>()

    /** The scroll mode the page's viewport had before the skim column, whose sticky headers need whole repaints, took it over. */
    private var blitMode: Int? = null

    /** Set once the reader moves a block: the layout is theirs and viewport changes no longer repack it. */
    private var arranged = false

    /** The viewport size the blocks were last packed for; null asks for a pack. */
    private var packedFor: Dimension? = null
    private var reflowSummaryColumns = false
    private var zoom = 1.0

    /** Set once the reader zooms, so a later pack keeps their zoom. */
    private var zoomTouched = false
    private var activePath: String? = null
    private val activeBlock: BlockView? get() = views.firstOrNull { it.active }
    private val focusedBlock: BlockView? get() = if (overview != null) activeBlock else null

    /** The first Tab focuses the initially active block before navigation advances. */
    private var firstStep = true

    /** The zoom and view position from before card focus, restored by Escape. */
    private var overview: Pair<Double, Point>? = null
    private var clickZoom: Timer? = null
    private var animation: Timer? = null
    private var onAnimationDone: (() -> Unit)? = null
    private var watched: JScrollPane? = null

    /** Each block's Chat tab, by path; empty without [chats]. */
    private var chatTabs: Map<String, ChatTab> = emptyMap()
    private val chatOpen = linkedSetOf<String>()

    /** The unfolded chat windows by file, the one toggled last, and folded ones holding unsent text. */
    private val chatPanels = mutableMapOf<String, WallChatPanel>()
    private val fileChatSizes = mutableMapOf<String, Dimension>()
    private val chatSubscription = chats?.subscribe { path -> chatTabs[path]?.repaint() }

    /** The wall's own chat window once opened, kept with its draft while folded; it stays open across scopes. */
    private var canvasChatPanel: WallChatPanel? = null
    private var canvasChatSize: Dimension? = null
    private var canvasChatOpen = false

    /** Each card's list of the places a link led to in its file, by path, laid over the card until hidden. */
    private val linkSitesPanels = linkedMapOf<String, WallLinkSitesPanel>()

    /** Shows a declaration chooser when a file cannot host a wall card and has multiple declarations; overridable in tests. */
    internal var chooseDeclaration: (
        name: String,
        candidates: List<SymbolCandidate>,
        point: RelativePoint,
        onChosen: (SymbolCandidate) -> Unit,
    ) -> Unit =
        { name, candidates, point, onChosen -> SymbolLinkNavigator.choose(name, candidates, point, onChosen) }

    /** Shows a chooser popup of [sites] when the inline overlay cannot fit on its card; overridable in tests. */
    internal var chooseLinkSite: (sites: WallLinkSites, point: RelativePoint, onChosen: (WallLinkSite) -> Unit) -> Unit =
        { sites, point, onChosen ->
            JBPopupFactory
                .getInstance()
                .createPopupChooserBuilder(sites.sites)
                .setTitle(sites.title)
                .setRenderer(labelListCellRenderer { site: WallLinkSite -> site.label })
                .setNamerForFiltering { it.label }
                .setItemChosenCallback(onChosen)
                .createPopup()
                .show(point)
        }

    /** Keeps the wall's own chat window in the visible corner of the wall while the page scrolls. */
    private val scrolled =
        ChangeListener {
            if (canvasChatOpen) {
                placeCanvasChat()
                canvasChatPanel?.repaint()
            }
            val prevActive = activePath
            if (mode == WallMode.SKIM) {
                placeFileChats()
                followScroll()
                // Pinned summaries follow their sticky headers down the page.
                views.forEach { if (it.paintsSummary && !it.visibleRect.isEmpty) it.doLayout() }
            }
            if (linkSitesPanels.isNotEmpty()) placeLinkSites()
            if (summaryState.openedPaths.size > WALL_ACTIVE_SUMMARY_LIMIT && activePath == prevActive) reconcileActiveSummaries()
        }
    private var highlights: WallHighlights<String>? = null
    private var disposed = false
    private val resized =
        object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                if (!arranged || mode == WallMode.SKIM) {
                    releaseFilteredCardLayout()
                    surface.revalidate()
                    surface.repaint()
                }
            }
        }

    /** The blocks in the scope's file order. */
    internal val blocks: List<BlockView> get() = views

    /** The 0-based row indices currently emphasized for [path] after navigating to a link target. */
    internal fun highlightedRows(path: String): Set<Int> = if (highlightedTarget?.first == path) highlightedTarget!!.second else emptySet()

    private fun unviewedLinkText(): String = wallUnviewedLink(showOnlyUnviewed).first

    private fun unviewedLinkTooltip(): String = wallUnviewedLink(showOnlyUnviewed).second

    private fun canReview(path: String): Boolean = review?.canReview(path) == true

    private fun isViewed(path: String): Boolean = review?.let { it.canReview(path) && it.isReviewed(path) } == true

    /** Reviewable paths in the current wall scope, including viewed files when [showOnlyUnviewed] hides them. */
    private fun reviewablePaths(): List<String> = if (review == null) emptyList() else lastContent?.allPaths.orEmpty().filter(::canReview)

    private fun allViewed(): Boolean = wallAllViewed(reviewablePaths(), ::isViewed)

    private fun refreshMarkAllViewedLink() {
        val paths = reviewablePaths()
        markAllViewedLink.isVisible = review != null && paths.isNotEmpty()
        val (text, tooltip) = wallMarkAllViewedLink(allViewed())
        markAllViewedLink.text = text
        markAllViewedLink.toolTipText = tooltip
    }

    /** Marks every reviewable file in the current wall scope viewed, or unviewed when all are already viewed. */
    internal fun toggleAllViewed() {
        val support = review ?: return
        val paths = reviewablePaths()
        if (paths.isEmpty()) return
        support.setReviewedAll(paths, !allViewed())
        syncReviewed()
    }

    internal fun setShowOnlyUnviewed(onlyUnviewed: Boolean) {
        if (review == null || showOnlyUnviewed == onlyUnviewed) return
        showOnlyUnviewed = onlyUnviewed
        unviewedLink.text = unviewedLinkText()
        unviewedLink.toolTipText = unviewedLinkTooltip()
        if (!onlyUnviewed) {
            val raw = lastContent?.allPaths.orEmpty()
            val needed = (minOf(loadChunk, raw.size) - loadedPaths.size).coerceAtLeast(0)
            if (needed > 0) loadedPaths.addAll(selectNextWallPaths(raw, loadedPaths, needed))
        }
        lastContent?.let { show(it, filterChanged = true) }
    }

    internal fun syncReviewed() {
        if (review == null) return
        refreshMarkAllViewedLink()
        if (showOnlyUnviewed) {
            lastContent?.let(::show)
        } else {
            views.forEach { it.repaint() }
        }
    }

    private fun toggleViewed(view: BlockView) {
        val support = review ?: return
        if (!support.canReview(view.block.path)) return
        support.setReviewed(view.block.path, !support.isReviewed(view.block.path))
        syncReviewed()
    }

    internal fun emptyWallMessage(): String =
        if (showOnlyUnviewed && lastContent?.allPaths?.isNotEmpty() == true) labels.emptyUnviewedWall else labels.emptyWall

    private fun updateHeaderAndContinuation(
        wallScope: WallScope,
        shownCount: Int,
    ) {
        val total = allPaths.size
        val remaining = (total - shownCount).coerceAtLeast(0)
        val base = labels.header(wallScope.title, total).let { if (showOnlyUnviewed) "$it · unviewed only" else it }
        if (remaining > 0) {
            label.text = "$base · $shownCount shown"
            loadMoreLink.text = wallLoadMoreHeaderText(shownCount, total, loadChunk)
            loadMoreLink.toolTipText = "Load up to $loadChunk more files onto the wall"
            loadMoreLink.isVisible = true
        } else {
            label.text = base
            loadMoreLink.isVisible = false
        }
        surface.accessibleContext.accessibleDescription = "${label.text}; Tab steps through the file blocks"
    }

    /** Shows [content]; a new scope relays the blocks out, the same scope keeps where they were moved. */
    fun show(content: WallContent) = show(content, filterChanged = false)

    private fun show(
        content: WallContent,
        filterChanged: Boolean,
    ) {
        lastContent = content
        val filtering = showOnlyUnviewed && review != null
        val incomingAllPaths = wallListedPaths(content.allPaths, filtering, ::isViewed)
        val listed = incomingAllPaths.toSet()
        val raw = content.allPaths.toSet()
        val prevAllPaths = allPaths
        val scopeChanged = content.scope != scope
        val wasEmpty = prevAllPaths.isEmpty() && shown.isEmpty()
        if (scopeChanged) filteredLoadedPaths.clear()
        filteredLoadedPaths.retainAll(raw)
        val nextLoaded = wallLoadedPaths(incomingAllPaths, prevAllPaths, loadedPaths, listedShownCount, scopeChanged, loadChunk)
        if (filtering) filteredLoadedPaths += loadedPaths.filter { it in raw && it !in listed }
        nextLoaded += filteredLoadedPaths.filter { it in listed }
        filteredLoadedPaths.removeAll(listed)

        if (scopeChanged) {
            stopAnimation()
            contentTimer.stop()
            cardMotion.clear()
            summaryMotion.clear()
            stopHighlightTimer()
            highlightedTarget = null
            positions.clear()
            layoutRects.clear()
            expandedLinePaths.clear()
            expandedLineBlocks.clear()
            morePosition = null
            lockedCardWidth = null
            filteredCardWidth = null
            pendingAnchorPath = null
            compact.clear()
            expanded.clear()
            scrolls.clear()
            horizontalScrolls.clear()
            summaryState.clearOpened()
            activeSummaryPaths = emptySet()
            folded.clear()
            modeStates.clear()
            arranged = false
            zoomTouched = false
            setZoom(1.0)
            activePath = null
            firstStep = true
            overview = null
            // A new layout starts folded; each file's chats stay to be unfolded again.
            chatOpen.clear()
            linkSitesPanels.clear()
            // The canvas restores the page's previous scroll after its rebuild; a new layout starts at the top instead.
            SwingUtilities.invokeLater {
                SwingUtilities.invokeLater {
                    viewport()?.viewPosition = Point(0, 0)
                    focusWhenOpened()
                }
            }
        } else {
            expandedLinePaths.retainAll(raw)
            expandedLineBlocks.keys.retainAll(raw)
        }
        loadedPaths.clear()
        loadedPaths.addAll(nextLoaded)

        val target = wallShownBlocks(content, incomingAllPaths, loadedPaths, expandedLinePaths, expandedLineBlocks)
        val filteringChangedViews =
            filterChanged || (filtering && listed != prevAllPaths.toSet()) || cardMotion.active || shown.any { cardMotion.gone(it.path) }
        val nextShown =
            if (!scopeChanged && filteringChangedViews && canAnimateContent()) {
                animateFilteredCards(content.allPaths, raw, listed, prevAllPaths, target, filterChanged)
            } else {
                if (!canAnimateContent()) cardMotion.clear()
                target
            }
        allPaths = incomingAllPaths
        listedShownCount = target.size
        allLink.isVisible = content.scope.paths != null
        updateHeaderAndContinuation(content.scope, listedShownCount)
        refreshMarkAllViewedLink()

        if (!scopeChanged && nextShown == shown) {
            if (incomingAllPaths != prevAllPaths || filteringChangedViews) {
                syncMoreViewAttachment()
                packedFor = null
                surface.revalidate()
                surface.repaint()
            }
            // Only summaries arrived or changed: blocks keep their size and place, and repaint with the new text.
            if (content.summaries != summaryState.summaries) {
                summaryState.update(content.summaries)
                reconcileActiveSummaries(syncAll = true)
                if (mode == WallMode.SKIM) {
                    // Shown summaries take room in the skim column, so new text restacks it.
                    packedFor = null
                    surface.revalidate()
                }
                views.forEach { it.repaint() }
            }
            return
        }

        if (!filteringChangedViews) releaseFilteredCardLayout()
        packedFor = null
        scope = content.scope
        shown = nextShown
        summaryState.update(content.summaries)
        val currentPaths = nextShown.map { it.path }.toSet()
        val retainedPaths = currentPaths + filteredLoadedPaths
        folded.retainAll(retainedPaths)
        positions.keys.retainAll(retainedPaths)
        layoutRects.keys.retainAll(retainedPaths)
        compact.keys.retainAll(retainedPaths)
        expanded.retainAll(retainedPaths)
        scrolls.keys.retainAll(retainedPaths)
        horizontalScrolls.keys.retainAll(retainedPaths)
        summaryMotion.retain(currentPaths)
        if (highlightedTarget?.first !in currentPaths) {
            highlightedTarget = null
            stopHighlightTimer()
        }
        buildViews(reuse = !scopeChanged)
        if (scopeChanged || wasEmpty || (activePath != null && activeBlock == null)) {
            activePath = null
            views.firstOrNull()?.let(::activate)
            firstStep = true
            if (activePath == null) overview = null
        }
        placeJoinedCards()
        reconcileActiveSummaries(syncAll = true)
        chatPanels.values.forEach { it.refreshLinks() }
        canvasChatPanel?.refreshLinks()
        surface.revalidate()
        surface.repaint()
        requestHighlights()
    }

    private fun animateFilteredCards(
        order: List<String>,
        raw: Set<String>,
        listed: Set<String>,
        previous: List<String>,
        target: List<WallBlock>,
        filterChanged: Boolean,
    ): List<WallBlock> {
        val now = contentTime()
        val before = shown.associateBy { it.path }
        val after = target.associateBy { it.path }
        val previousPaths = previous.toSet()
        cardMotion.retain(raw)
        for (path in before.keys) {
            if (path in raw && path !in listed && (path in previousPaths || filterChanged)) {
                cardMotion.hide(path, now, hold = !filterChanged)
            }
        }
        for (path in after.keys) {
            if (path !in before && (path !in previousPaths || cardMotion.gone(path))) cardMotion.startGone(path)
            cardMotion.show(path, now)
        }
        if (cardMotion.active) {
            // Keep the zoom and the other cards' positions as files come and go.
            if (mode == WallMode.CARDS && !arranged && filteredCardWidth == null && views.isNotEmpty()) {
                ensureLayout()
                filteredCardWidth = views.first().blockWidth
            }
            contentTimer.start()
        }
        return order.mapNotNull { path ->
            after[path] ?: before[path]?.takeIf { path !in listed && !cardMotion.gone(path) }
        }
    }

    private fun canAnimateContent(): Boolean =
        !UiMotion.isReducedMotionEnabled() && (animateContent ?: (surface.isShowing && viewport() != null))

    private fun releaseFilteredCardLayout() {
        if (filteredCardWidth == null) return
        filteredCardWidth = null
        if (arranged) return
        val visible = shown.map { it.path }.toSet()
        positions.keys.retainAll(visible)
        layoutRects.keys.retainAll(visible)
        packedFor = null
    }

    private fun animateSummaries(
        paths: List<String>,
        open: Boolean,
    ) {
        if (paths.isEmpty()) return
        releaseFilteredCardLayout()
        if (!canAnimateContent()) {
            paths.forEach(summaryMotion::forget)
            return
        }
        val now = contentTime()
        paths.forEach { path ->
            if (open) {
                if (!summaryMotion.moving(path)) summaryMotion.startGone(path)
                summaryMotion.show(path, now)
            } else {
                summaryMotion.hide(path, now, hold = false)
            }
        }
        contentTimer.start()
    }

    internal fun advanceContentMotion() {
        if (!canAnimateContent()) {
            finishContentMotion()
            return
        }
        val now = contentTime()
        val closingOrOpening = summaryMotion.moving
        val foldingCards = cardMotion.moving
        val cardsActive = cardMotion.step(now)
        val summariesActive = summaryMotion.step(now)
        summaryMotion.goneKeys.forEach(summaryMotion::forget)
        val cardsLeft = shown.any { cardMotion.gone(it.path) }
        if (cardsLeft || closingOrOpening || (mode == WallMode.SKIM && (foldingCards || cardMotion.moving))) {
            reflowSummaryColumns = closingOrOpening
            try {
                relayoutContent {
                    if (cardsLeft) lastContent?.let(::show)
                    if (closingOrOpening) {
                        views.filter { !it.showsSummary && it.summaryTextPane != null && !it.paintsSummary }.forEach { it.syncSummary() }
                        views.forEach(::blockResized)
                    }
                }
            } finally {
                reflowSummaryColumns = false
            }
        } else if (foldingCards || cardMotion.moving) {
            surface.repaint()
        }
        if (!cardsActive && !summariesActive) contentTimer.stop()
    }

    private fun finishContentMotion() {
        if (!contentTimer.isRunning) return
        contentTimer.stop()
        cardMotion.finish()
        summaryMotion.clear()
        relayoutContent {
            if (shown.any { cardMotion.gone(it.path) }) lastContent?.let(::show)
            views.forEach { view ->
                view.syncSummary()
                blockResized(view)
            }
        }
    }

    /** Keeps the first surviving, visible file at its current screen position while the skim column reflows. */
    private fun relayoutContent(update: () -> Unit) {
        val vp = viewport()
        val anchor =
            if (mode == WallMode.SKIM && vp != null) {
                views.firstOrNull { !cardMotion.moving(it.block.path) && !cardMotion.gone(it.block.path) && !it.visibleRect.isEmpty }
            } else {
                null
            }
        val previous = vp?.viewPosition
        val anchorY = anchor?.y
        update()
        if (mode == WallMode.SKIM) packedFor = null
        surface.revalidate()
        layoutScrollHierarchy()
        if (anchor != null && anchorY != null && previous != null && anchor.parent === surface) {
            scrollTo(previous.x, previous.y + anchor.y - anchorY)
        }
        surface.repaint()
    }

    /** Materializes all remaining cut lines for [path] when its block supports on-demand expansion. */
    internal fun loadMoreLines(path: String): Boolean {
        val current = shown.firstOrNull { it.path == path } ?: return false
        if (current.loadMore == null) return false
        val expanded =
            expandedLineBlocks[path]?.takeIf { it.first == current }?.second
                ?: wallLoadMoreLines(current).also { expandedLineBlocks[path] = current to it }
        if (expanded == current) return false
        expandedLinePaths += path
        lastContent?.let(::show)
        return true
    }

    /** Returns the cached logical bounds recorded during the latest layout for [path], if any. */
    internal fun cachedLayoutRect(path: String): WallRect? = layoutRects[path]

    /** Paths currently active for rich summary rendering. */
    internal val activeSummaries: Set<String> get() = activeSummaryPaths

    /** Loads the next [count] unloaded files onto the wall, preserving existing card positions in cards mode. */
    internal fun loadMore(count: Int = loadChunk): Int {
        val next = selectNextWallPaths(allPaths, loadedPaths, count)
        if (next.isEmpty()) return 0
        arrangeBeforeJoin()
        loadedPaths.addAll(next)
        lastContent?.let(::show)
        return next.size
    }

    private fun findUnloadedScopePath(resolved: String): String? {
        if (resolved in allPaths) return resolved
        val normalizedTarget = normalizeWallPath(resolved)
        allPaths.firstOrNull { normalizeWallPath(it) == normalizedTarget }?.let { return it }
        val previous = linkHost?.previousPaths().orEmpty()
        val renamed =
            previous[resolved]
                ?: previous.entries.firstOrNull { normalizeWallPath(it.key) == normalizedTarget }?.value
                ?: return null
        val normalizedRenamed = normalizeWallPath(renamed)
        return allPaths.firstOrNull { it == renamed || normalizeWallPath(it) == normalizedRenamed }
    }

    /** Ensures [path] is loaded onto the wall (adding it to [loadedPaths] and rebuilding if needed). */
    internal fun ensurePathLoaded(path: String): Boolean {
        if (showOnlyUnviewed && isViewed(path)) setShowOnlyUnviewed(false)
        if (path in loadedPaths && views.any { it.block.path == path }) return true
        if (path !in allPaths && linkHost?.ensureCard(path, null, null) == null) return false
        arrangeBeforeJoin()
        val added = loadedPaths.add(path)
        if (added || views.none { it.block.path == path }) {
            lastContent?.let(::show)
        }
        return views.any { it.block.path == path }
    }

    /** Freezes the current cards layout and width, so cards joining the wall are placed around the existing ones instead of relaying them all out. */
    private fun arrangeBeforeJoin() {
        if (mode != WallMode.CARDS || arranged || views.isEmpty()) return
        ensureLayout()
        arranged = true
        lockedCardWidth = views.first().blockWidth
        filteredCardWidth = null
    }

    /** Places newly loaded or joined cards into non-overlapping positions when [arranged] is active in cards mode. */
    private fun placeJoinedCards() {
        if (mode != WallMode.CARDS || (!arranged && filteredCardWidth == null)) return
        val joined = views.filter { it.block.path !in positions }
        if (joined.isEmpty()) return
        available()?.let { avail ->
            val cap = compactCap(views.first().metrics, avail) ?: return@let
            joined
                .filter { it.block.path !in compact && it.block.path !in expanded }
                .filter { it.contentHeight > cap }
                .forEach { compact[it.block.path] = cap }
        }
        val existingRects = views.filter { it.block.path in positions }.map(::rect).toMutableList()
        existingRects += filteredLoadedPaths.mapNotNull(layoutRects::get)
        val avoidedRects =
            chatOpen.mapNotNull { chatPath ->
                val owner = views.firstOrNull { it.block.path == chatPath } ?: return@mapNotNull null
                val at = positions[chatPath] ?: return@mapNotNull null
                val chatWidthLogical = ((CHAT_TAB_WIDTH * zoom + effectiveFileChatWidth(chatPath)) / zoom).roundToInt()
                val chatHeightLogical = (effectiveFileChatHeight(chatPath, (owner.logical.height * zoom).roundToInt()) / zoom).roundToInt()
                WallRect(at.x + owner.logical.width, at.y, chatWidthLogical, chatHeightLogical)
            }
        val sourceRect =
            pendingAnchorPath
                ?.takeIf { it in positions }
                ?.let { p -> views.firstOrNull { it.block.path == p } }
                ?.let(::rect)
        joined.forEach { newView ->
            val size = newView.logical
            val at = wallNewCardPosition(sourceRect, existingRects, size.width, size.height, gap, avoidedRects)
            val rect = WallRect(at.x, at.y, size.width, size.height)
            positions[newView.block.path] = at
            layoutRects[newView.block.path] = rect
            existingRects += rect
        }
    }

    private fun syncMoreViewAttachment() {
        if (remainingFilesCount > 0 && views.isNotEmpty()) {
            val more = moreView ?: MoreView().also { moreView = it }
            if (more.parent !== surface) surface.add(more)
        } else {
            moreView?.let { if (it.parent === surface) surface.remove(it) }
            moreView = null
            morePosition = null
        }
    }

    /**
     * Makes the block views for [shown] in the current mode, with their Chat tabs and unfolded chat windows: the skim column shows
     * the rows the line cap cut too.
     */
    private fun buildViews(reuse: Boolean = false) {
        val metrics = metrics()
        val blocks = if (mode == WallMode.SKIM) shown.map(::wallSkimBlock) else shown
        val fixedWidth = if (mode == WallMode.CARDS) lockedCardWidth ?: filteredCardWidth else null
        val width =
            if (fixedWidth != null) {
                fixedWidth
            } else {
                val baseWidth = wallBlockWidth(blocks, metrics)
                if (mode == WallMode.CARDS) (baseWidth * cardWidthScale).roundToInt() else baseWidth
            }
        val previous = if (reuse) views.associateBy { it.block.path } else emptyMap()
        if (!reuse) surface.removeAll()
        views =
            blocks.map { block ->
                previous[block.path]?.takeIf { it.block == block && it.metrics == metrics }?.apply { blockWidth = width }
                    ?: BlockView(block, width, metrics)
            }
        val attached = views.toMutableSet<JComponent>()
        val viewPaths = views.map { it.block.path }.toSet()
        linkSitesPanels.keys.retainAll(viewPaths)
        attached += linkSitesPanels.values
        if (chats != null) {
            chatTabs =
                views.associate { view ->
                    val path = view.block.path
                    path to (chatTabs[path]?.takeIf { previous[path] === view } ?: ChatTab(view))
                }
            attached += chatTabs.values
            chatOpen.retainAll(chatTabs.keys)
            chatPanels.releaseInactive { it in chatOpen }
            attached += chatOpen.map(::chatPanel)
            if (canvasChatOpen) attached += canvasChat()
        }
        if (reuse) surface.components.filterNot { it in attached || it === moreView }.forEach(surface::remove)
        attached.filter { it.parent !== surface }.forEach(surface::add)
        syncMoreViewAttachment()
        raiseOverlays()
    }

    /**
     * Lays the wall out as [next]: keeps the active file in view, and restores the zoom, scroll and arrangement the other mode had
     * when the reader comes back to it within the same scope.
     */
    internal fun switchMode(next: WallMode) {
        if (next == mode) return
        stopAnimation()
        finishContentMotion()
        releaseFilteredCardLayout()
        val viewport = viewport()
        modeStates[mode] =
            ModeState(zoom, zoomTouched, arranged, lockedCardWidth, positions.toMap(), layoutRects.toMap(), viewport?.viewPosition)
        overview = null
        firstStep = true
        mode = next
        saveMode()
        modeLink.text = modeLinkText()
        modeLink.toolTipText = modeLinkTooltip()
        label.toolTipText = if (next == WallMode.SKIM) labels.skimControls else labels.controls
        positions.clear()
        layoutRects.clear()
        val restored = modeStates[next]
        if (restored != null) {
            positions.putAll(restored.positions)
            layoutRects.putAll(restored.layoutRects)
            arranged = restored.arranged
            lockedCardWidth = restored.lockedCardWidth
            zoomTouched = restored.zoomTouched
            setZoom(restored.zoom)
        } else {
            arranged = false
            lockedCardWidth = null
            zoomTouched = false
            setZoom(1.0)
        }
        packedFor = null
        applyScrollMode()
        chatPanels.values.forEach { it.resizeAnchor = fileChatResizeAnchor() }
        val path = activePath
        if (shown.isNotEmpty()) {
            buildViews()
            placeJoinedCards()
            reconcileActiveSummaries(syncAll = true)
            views.firstOrNull { it.block.path == path }?.let(::activate)
            requestHighlights()
        }
        surface.revalidate()
        surface.repaint()
        val returnTo = restored?.view
        SwingUtilities.invokeLater {
            (scrollPane() ?: viewport())?.validate()
            val active = views.firstOrNull { it.block.path == activePath }
            when {
                next == WallMode.SKIM -> active?.let { scrollTo(0, skimTop(it)) }
                returnTo != null -> scrollTo(returnTo.x, returnTo.y)
                else -> scrollTo(0, 0)
            }
            surface.requestFocusInWindow()
        }
    }

    /** The view position that puts [view]'s top just under the viewport's top in the skim column. */
    private fun skimTop(view: BlockView): Int {
        val viewport = viewport() ?: return 0
        return surfaceOffset(viewport).y + view.y - gap / 2
    }

    /** The skim column's sticky headers repaint with every scroll, which the viewport's blitting would smear. */
    private fun applyScrollMode() {
        val viewport = watched?.viewport ?: return
        if (mode == WallMode.SKIM) {
            if (blitMode == null) blitMode = viewport.scrollMode
            viewport.scrollMode = JViewport.SIMPLE_SCROLL_MODE
        } else {
            blitMode?.let {
                viewport.scrollMode = it
                blitMode = null
            }
        }
    }

    private fun loadMode(): WallMode {
        if (ApplicationManager.getApplication() == null) return WallMode.CARDS
        val saved = PropertiesComponent.getInstance().getValue(modeKey())
        return WallMode.entries.firstOrNull { it.name == saved } ?: WallMode.CARDS
    }

    private fun saveMode() {
        if (ApplicationManager.getApplication() == null) return
        PropertiesComponent.getInstance().setValue(modeKey(), mode.name, WallMode.CARDS.name)
    }

    private fun modeKey() = PreferenceKeys.wallMode(labels.id)

    private fun modeLinkText() = if (mode == WallMode.SKIM) "Cards" else "Skim"

    private fun modeLinkTooltip() =
        if (mode == WallMode.SKIM) {
            "Lay the files out as movable cards on a canvas (M)"
        } else {
            "Read every file whole in one column, like git diff (M)"
        }

    /** In the skim column, the file under the viewport's top becomes the active one, which Enter, C and S act on. */
    private fun followScroll() {
        val viewport = viewport() ?: return
        val top = viewport.viewPosition.y - surfaceOffset(viewport).y + gap
        val view = views.lastOrNull { it.y <= top } ?: views.firstOrNull() ?: return
        if (view.block.path != activePath) activate(view)
    }

    /** Scrolls the skim column to the next hunk header below the sticky header, or the previous one above it. */
    private fun stepHunk(forward: Boolean) {
        val viewport = viewport() ?: return
        val metrics = views.firstOrNull()?.metrics ?: return
        val header = (metrics.headerHeight * zoom).roundToInt()
        var current = viewport.viewPosition.y + header
        val expanded = mutableSetOf<String>()
        while (true) {
            val offset = surfaceOffset(viewport).y
            val unfolded = views.filter { it.block.path !in folded }
            val tops =
                unfolded.flatMap { view ->
                    view.block.lines.withIndex().filter { it.value.kind == WallLine.Kind.HUNK }.map {
                        offset + view.y + view.rowTop(it.index) -
                            view.pinnedSummaryPx
                    }
                }
            val candidate = wallNextTop(tops, current, forward)
            val toExpand =
                if (forward) {
                    unfolded.firstOrNull { view ->
                        view.block.path !in expanded &&
                            view.canLoadMoreLines() &&
                            offset + view.y + view.height > current + 1 &&
                            (candidate == null || offset + view.y + view.rowTop(view.block.lines.size) <= candidate)
                    }
                } else {
                    unfolded.lastOrNull { view ->
                        val footerTop = offset + view.y + view.rowTop(view.block.lines.size)
                        view.block.path !in expanded &&
                            view.canLoadMoreLines() &&
                            footerTop < current - 1 &&
                            (candidate == null || footerTop >= candidate)
                    }
                }
            if (toExpand != null) {
                expanded += toExpand.block.path
                val oldBottom = toExpand.y + toExpand.height
                if (loadMoreLines(toExpand.block.path)) {
                    surface.doLayout()
                    layoutScrollHierarchy()
                    if (!forward) {
                        val updatedView = views.firstOrNull { it.block.path == toExpand.block.path }
                        if (updatedView != null) {
                            val delta = (updatedView.y + updatedView.height) - oldBottom
                            if (delta != 0) {
                                current += delta
                                scrollTo(viewport.viewPosition.x, viewport.viewPosition.y + delta)
                            }
                        }
                    }
                    continue
                }
            }
            val target = candidate ?: return
            animate(zoom, Point(viewport.viewPosition.x, target - header))
            return
        }
    }

    /** Folds [view] to its header in the skim column, or unfolds it. */
    private fun toggleFold(view: BlockView) {
        val path = view.block.path
        if (!folded.remove(path)) folded += path
        view.syncSummary()
        packedFor = null
        surface.revalidate()
        surface.repaint()
        // A file folded while its header was stuck at the top leaves the reader at the next file rather than past it.
        SwingUtilities.invokeLater {
            val viewport = viewport() ?: return@invokeLater
            if (skimTop(view) < viewport.viewPosition.y) scrollTo(viewport.viewPosition.x, skimTop(view))
        }
    }

    /** Folds every file of the skim column, or unfolds them all when every one is folded already. */
    private fun toggleFoldAll() {
        val paths = views.map { it.block.path }
        if (folded.containsAll(paths)) folded.clear() else folded.addAll(paths)
        views.forEach { it.syncSummary() }
        packedFor = null
        surface.revalidate()
        surface.repaint()
        views.firstOrNull { it.block.path == activePath }?.let { active ->
            SwingUtilities.invokeLater {
                (scrollPane() ?: viewport())?.validate()
                scrollTo(0, skimTop(active))
            }
        }
    }

    /** Drops every block's colours and works them out again, as after a colour scheme change. */
    private fun rehighlight() {
        highlights?.clear()
        requestHighlights()
        views.forEach { it.repaint() }
    }

    /**
     * Works out, one block after another in the background, the row colours of the shown blocks that have none yet; each block
     * repaints as its colours arrive.
     */
    private fun requestHighlights() {
        val highlighter = highlighter ?: return
        if (disposed) return
        val app = ApplicationManager.getApplication() ?: return
        val paths = views.map { it.block.path }.toSet()
        highlights?.retain(paths)
        if (views.isEmpty()) return
        val queue =
            highlights ?: run {
                val bus = project?.messageBus ?: app.messageBus
                bus.connect(this).subscribe(
                    EditorColorsManager.TOPIC,
                    EditorColorsListener {
                        app.invokeLater({ if (!disposed) rehighlight() }, ModalityState.stateForComponent(surface))
                    },
                )
                WallHighlights<String>(ownedScope ?: uiCoroutineScope(project).also { ownedScope = it }) { path ->
                    views.firstOrNull { it.block.path == path }?.repaint()
                }.also { highlights = it }
            }
        val vp = currentLogicalViewport()
        val prioritizedViews =
            if (vp == null || positions.isEmpty() || views.size <= 1) {
                views
            } else {
                val cx = vp.x + vp.width / 2.0
                val cy = vp.y + vp.height / 2.0

                fun intersects(r: WallRect) =
                    r.width > 0 &&
                        r.height > 0 &&
                        r.x.toLong() < vp.x.toLong() + vp.width &&
                        r.x.toLong() + r.width > vp.x.toLong() &&
                        r.y.toLong() < vp.y.toLong() + vp.height &&
                        r.y.toLong() + r.height > vp.y.toLong()
                views.sortedWith(
                    compareBy<BlockView> { it.block.path != activePath }
                        .thenBy { !intersects(rect(it)) }
                        .thenBy {
                            val r = rect(it)
                            val dx = (r.x + r.width / 2.0) - cx
                            val dy = (r.y + r.height / 2.0) - cy
                            dx * dx + dy * dy
                        },
                )
            }
        queue.request(prioritizedViews.map { it.block.path to it.block }, highlighter)
    }

    /** [block]'s row colours, once worked out for it. */
    internal fun rowSpans(block: WallBlock): List<List<WallSpan>?>? = highlights?.rowSpans(block.path, block)

    private fun viewport(): JViewport? = SwingUtilities.getAncestorOfClass(JViewport::class.java, surface) as? JViewport

    private fun scrollPane(): JScrollPane? = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, surface) as? JScrollPane

    private fun layoutScrollHierarchy() {
        val root = scrollPane() ?: viewport()
        if (root == null) {
            surface.doLayout()
            return
        }
        if (root.isDisplayable) {
            root.validate()
            return
        }

        fun layoutDown(component: java.awt.Container) {
            component.doLayout()
            component.components.filterIsInstance<java.awt.Container>().forEach(::layoutDown)
        }
        layoutDown(root)
    }

    private fun scheme(): EditorColorsScheme = EditorColorsManager.getInstance().globalScheme

    private fun textFont(): Font = scheme().let { it.getFont(EditorFontType.PLAIN).deriveFont(it.editorFontSize2D) }

    internal fun headerFont(): Font = textFont().let { it.deriveFont(it.size2D * CARD_HEADER_SCALE) }

    internal fun cardHeaderControlFont(): Font = headerFont().let { it.deriveFont(it.size2D * CARD_HEADER_CONTROL_SCALE) }

    /** Measures at 100%. */
    private fun metrics(): WallMetrics {
        val text = surface.getFontMetrics(textFont())
        val header = surface.getFontMetrics(headerFont())
        val headerControls = surface.getFontMetrics(cardHeaderControlFont())
        val padding = JBUI.scale(6)
        return WallMetrics(
            text.charWidth('m'),
            text.height,
            maxOf(header.height, headerControls.height) + 2 * padding,
            padding,
            JBUI.scale(24),
        )
    }

    private val gap: Int get() = JBUI.scale(24)

    /** Each block's place and size at 100%, in file order. */
    private fun rects(): List<WallRect> = views.map(::rect)

    private fun rect(view: BlockView): WallRect {
        val at = positions[view.block.path] ?: Point(0, 0)
        val size = view.logical
        return WallRect(at.x, at.y, size.width, size.height)
    }

    private fun extentRects(): List<WallRect> {
        val base = rects()
        val more = moreView ?: return base
        val at = morePosition ?: return base
        val size = more.logicalSize()
        return base + WallRect(at.x, at.y, size.width, size.height)
    }

    private fun updateMorePosition() {
        val more = moreView
        if (more == null || remainingFilesCount <= 0 || views.isEmpty()) {
            morePosition = null
            return
        }
        val size = more.logicalSize()
        morePosition =
            if (mode == WallMode.SKIM) {
                val bottom = rects().maxOfOrNull { it.y + it.height } ?: 0
                Point(gap, bottom + gap)
            } else {
                wallNewCardPosition(null, rects(), size.width, size.height, gap)
            }
    }

    private fun currentLogicalViewport(): WallRect? {
        val vp = viewport() ?: return null
        if (vp.width <= 0 || vp.height <= 0) return null
        val offset = surfaceOffset(vp)
        val pos = vp.viewPosition
        val x = floor((pos.x - offset.x) / zoom).toInt()
        val y = floor((pos.y - offset.y) / zoom).toInt()
        val w = ceil(vp.width / zoom).toInt().coerceAtLeast(1)
        val h = ceil(vp.height / zoom).toInt().coerceAtLeast(1)
        return WallRect(x, y, w, h)
    }

    private fun reconcileActiveSummaries(syncAll: Boolean = false) {
        refreshSummariesLink()
        val previous = activeSummaryPaths
        val next =
            if (summaryState.openedPaths.size <= WALL_ACTIVE_SUMMARY_LIMIT) {
                summaryState.openedPaths.toSet()
            } else {
                if (views.any { it.block.path !in layoutRects }) ensureLayout()
                val onWall = views.mapTo(mutableSetOf()) { it.block.path }
                selectActiveSummaryPaths(summaryState.openedPaths.intersect(onWall), layoutRects, currentLogicalViewport(), activePath)
            }
        val changed = next != previous
        activeSummaryPaths = next
        if (syncAll) {
            views.forEach { it.syncSummary() }
        } else if (changed) {
            views
                .filter { view ->
                    val path = view.block.path
                    val wasActive = path in previous
                    val isActive = path in next
                    wasActive != isActive || (path in summaryState.openedPaths && isActive && view.summaryTextPane == null)
                }.forEach { it.syncSummary() }
            if (mode == WallMode.SKIM) {
                packedFor = null
                surface.revalidate()
            }
        }
    }

    /**
     * The size the wall has to spread over, reserving room for scrollbars and any header inside the scroll pane.
     */
    private fun available(): Dimension? {
        val pane = scrollPane() ?: return null
        val insets = pane.insets
        val width = pane.width - insets.left - insets.right - pane.verticalScrollBar.preferredSize.width
        val headerHeight = if (header.parent === card) header.preferredSize.height else 0
        val height = pane.height - insets.top - insets.bottom - pane.horizontalScrollBar.preferredSize.height - headerHeight
        return Dimension(width, height).takeIf { width >= JBUI.scale(240) && height >= JBUI.scale(120) }
    }

    /**
     * Packs the blocks for the space the page offers and picks a zoom that shows several columns, until the reader moves a block;
     * before the page has a real size a wide default keeps the preferred size sensible.
     */
    private fun ensureLayout() {
        if (mode == WallMode.SKIM) return ensureSkimLayout()
        if (views.isEmpty()) return
        if (arranged || filteredCardWidth != null) {
            views.forEach { view ->
                if (view.block.path !in layoutRects) layoutRects[view.block.path] = rect(view)
            }
            updateMorePosition()
            return
        }
        val available = available()
        val target = available ?: Dimension(JBUI.scale(1600), 0)
        if (target == packedFor) return
        packedFor = target
        if (available != null) {
            // Every non-expanded file taller than the focus-capped visible area opens compact so focused zoom stays consistent.
            val cap = compactCap(views.first().metrics, available)
            if (cap != null) {
                views.filter { it.block.path !in expanded }.forEach { view ->
                    val path = view.block.path
                    if (view.contentHeight > cap) {
                        compact[path] = cap
                        scrolls[path]?.let { scrolls[path] = wallBodyScroll(it, 0, view.contentHeight, cap) }
                    } else {
                        compact.remove(path)
                        scrolls.remove(path)
                    }
                }
            }
        }
        val heights = views.map { it.logical.height }
        val width = views.first().logical.width
        val keepColumns = (summaryMotion.moving || reflowSummaryColumns) && views.all { it.block.path in positions }
        val rects =
            if (keepColumns) {
                val previousBottoms = mutableMapOf<Int, Int>()
                val nextBottoms = mutableMapOf<Int, Int>()
                views.zip(heights).map { (view, height) ->
                    val path = view.block.path
                    val at = positions.getValue(path)
                    val x = at.x
                    val y = at.y + (nextBottoms[x] ?: 0) - (previousBottoms[x] ?: 0)
                    previousBottoms[x] = at.y + (layoutRects[path]?.height ?: height)
                    nextBottoms[x] = y + height
                    WallRect(x, y, width, height)
                }
            } else {
                wallLayout(heights, width, wallColumns(heights, width, gap, target.width, target.height), gap)
            }
        layoutRects.clear()
        views.zip(rects).forEach { (view, rect) ->
            positions[view.block.path] = Point(rect.x, rect.y)
            layoutRects[view.block.path] = rect
        }
        updateMorePosition()
        if (available != null && !zoomTouched && !keepColumns) {
            setZoom(wallInitialZoom(wallExtent(extentRects(), gap), available.width, available.height))
        }
    }

    /** Stacks the blocks in one column as wide as the page at the current zoom, each as tall as its rows, or its header when folded. */
    private fun ensureSkimLayout() {
        if (views.isEmpty()) return
        val target = available() ?: Dimension(JBUI.scale(1200), 0)
        if (target == packedFor) return
        packedFor = target
        val metrics = views.first().metrics
        val tab = if (chats != null) CHAT_TAB_WIDTH else 0
        val width = wallSkimWidth(target.width, zoom, gap, tab, 40 * metrics.charWidth + 2 * metrics.padding)
        views.forEach { it.blockWidth = width }
        var top = gap
        views.forEach { view ->
            val path = view.block.path
            val height = view.logical.height
            positions[path] = Point(gap, top)
            layoutRects[path] = WallRect(gap, top, width, height)
            top += height + (gap * cardMotion.shown(path)).roundToInt()
        }
        updateMorePosition()
    }

    private fun setZoom(value: Double) {
        // The skim column's width follows the zoom so it keeps filling the page.
        // Cards pack again only while a summary is shown, whose height depends on whether it is legible at this zoom.
        if (value != zoom && (mode == WallMode.SKIM || (!arranged && summaryState.openedPaths.isNotEmpty()))) packedFor = null
        val changed = value != zoom
        zoom = value
        zoomLabel.text = "${(value * 100).roundToInt()}%"
        if (changed) views.forEach { it.syncSummary() }
    }

    /** Where the surface starts in the scrolled view. */
    private fun surfaceOffset(viewport: JViewport): Point =
        viewport.view?.let { SwingUtilities.convertPoint(surface, 0, 0, it) } ?: Point(0, 0)

    private fun clamped(
        viewport: JViewport,
        x: Int,
        y: Int,
    ): Point {
        val view = viewport.view ?: return Point(0, 0)
        return wallClampScroll(x, y, view.width, view.height, viewport.width, viewport.height)
    }

    private fun scrollTo(
        x: Int,
        y: Int,
    ) {
        val viewport = viewport() ?: return
        viewport.viewPosition = clamped(viewport, x, y)
    }

    private fun scrollBy(
        dx: Int,
        dy: Int,
    ) {
        stopAnimation()
        val viewport = viewport() ?: return
        val at = viewport.viewPosition
        scrollTo(at.x + dx, at.y + dy)
    }

    /** Paints the wall at [value] and scrolls to ([x], [y]) once the page has measured it again. */
    private fun place(
        value: Double,
        x: Int,
        y: Int,
    ) {
        setZoom(value)
        surface.revalidate()
        layoutScrollHierarchy()
        scrollTo(x, y)
        surface.repaint()
    }

    /** Zooms to [target], keeping the content under [anchor] (in the viewport; its centre by default) where it is. */
    private fun zoomTo(
        target: Double,
        anchor: Point? = null,
    ) {
        stopAnimation()
        val next = wallClampZoom(target)
        zoomTouched = true
        val viewport = viewport() ?: return place(next, 0, 0)
        val at = anchor ?: Point(viewport.width / 2, viewport.height / 2)
        val offset = surfaceOffset(viewport)
        val position = viewport.viewPosition
        place(
            next,
            wallZoomAround(position.x.toDouble(), at.x.toDouble(), offset.x.toDouble(), zoom, next).roundToInt(),
            wallZoomAround(position.y.toDouble(), at.y.toDouble(), offset.y.toDouble(), zoom, next).roundToInt(),
        )
    }

    /** Shows the whole wall from its top-left corner. */
    private fun fit() {
        val viewport = viewport() ?: return
        val offset = surfaceOffset(viewport)
        zoomTouched = true
        animate(wallFitZoom(wallExtent(extentRects(), gap), viewport.width - offset.x, viewport.height - offset.y), Point(0, 0))
    }

    private fun compactViewportSize(): Dimension? {
        val avail = available()
        val vp = viewport()
        return wallCompactViewportSize(avail, vp?.size)
    }

    /** The height (at 100%) a block turned compact now would be capped at, or null before the page has a viewport. */
    private fun compactCap(
        metrics: WallMetrics,
        size: Dimension? = compactViewportSize(),
    ): Int? {
        val target = size?.takeIf { it.height > 0 } ?: return null
        val blockWidth = views.firstOrNull()?.blockWidth ?: 0
        val focusWidth = maxOf(target.width, viewport()?.width ?: 0)
        return wallFocusCompactHeight(blockWidth, focusWidth, target.height, metrics)
    }

    /** Turns [view] compact or back; an auto-packed wall packs again, an arranged one keeps its positions. */
    private fun toggleCompact(view: BlockView) {
        if (mode == WallMode.SKIM) return toggleFold(view)
        releaseFilteredCardLayout()
        val path = view.block.path
        var compactedNow = false
        if (compact.remove(path) != null) {
            expanded += path
        } else {
            val cap = compactCap(view.metrics)?.takeIf { view.contentHeight > it } ?: return
            compact[path] = cap
            expanded -= path
            scrolls.remove(path)
            compactedNow = true
        }
        if (!arranged) packedFor = null else layoutRects[path] = rect(view)
        surface.revalidate()
        surface.repaint()
        if (compactedNow && view === focusedBlock) {
            viewport()?.let { vp ->
                layoutScrollHierarchy()
                zoomToCard(view, vp)
            }
        }
    }

    /** Paths of the blocks on the wall whose file has a summary, or one being written. */
    private fun summarizablePaths(): List<String> = views.map { it.block.path }.filter(summaryState::covers)

    private fun allSummariesShown(): Boolean {
        val paths = summarizablePaths()
        return paths.isNotEmpty() && paths.all { it in summaryState.openedPaths }
    }

    private fun refreshSummariesLink() {
        summariesLink.isVisible = summarizablePaths().isNotEmpty()
        if (allSummariesShown()) {
            summariesLink.text = "Hide summaries"
            summariesLink.toolTipText = "Hide the summary above every file's rows"
        } else {
            summariesLink.text = "Summaries"
            summariesLink.toolTipText = "Show the summary of every file that has one above its rows"
        }
    }

    /** Shows every available summary, or hides them all when each is already shown. */
    internal fun toggleAllSummaries() {
        val paths = summarizablePaths()
        if (paths.isEmpty()) return
        val show = !allSummariesShown()
        val changed = paths.filter { summaryState.isShown(it) != show }
        summaryState.setOpened(paths, show)
        animateSummaries(changed, show)
        // The skim column shows the summary of a folded file above its rows, so they open too.
        if (show && mode == WallMode.SKIM) folded.removeAll(paths.toSet())
        reconcileActiveSummaries(syncAll = true)
        // Summaries add rows above the diffs, so the blocks grow or shrink.
        views.filter { it.block.path in paths }.forEach(::blockResized)
        surface.revalidate()
        surface.repaint()
    }

    /** Makes the layout follow [view]'s new height: an auto-packed wall packs again, an arranged one keeps its positions. */
    private fun blockResized(view: BlockView) {
        if (mode == WallMode.SKIM || (!arranged && filteredCardWidth == null)) {
            packedFor = null
        } else {
            layoutRects[view.block.path] = rect(view)
        }
    }

    /** Whether the file at [path] has a summary to show, or one the wall can ask for. */
    private fun hasSummary(path: String): Boolean = summaryState.covers(path) || (summarize != null && (canSummarize?.invoke(path) ?: true))

    /**
     * Shows [view]'s summary above its rows, or hides it again. A file without a summary asks for one and shows that it is
     * being written until it arrives.
     */
    private fun toggleSummary(view: BlockView) {
        val path = view.block.path
        val wasOpen = view.showsSummary
        val opened =
            summaryState.toggle(path) {
                canSummarize?.invoke(path) != false && summarize?.invoke(path) == true
            }
        if (wasOpen != opened) animateSummaries(listOf(path), opened)
        // The skim column shows the summary of a folded file above its rows, so it opens too.
        if (opened && mode == WallMode.SKIM) folded -= path
        reconcileActiveSummaries()
        view.syncSummary()
        // The summary adds rows above the diff, so the block grows or shrinks and the layout follows.
        blockResized(view)
        surface.revalidate()
        surface.repaint()
    }

    /** Context-aware link navigator for summaries and chats on this wall. */
    internal fun textNavigator(
        sourcePath: String?,
        fromChat: Boolean = false,
    ): LinkedTextNavigator =
        object : ContextualLinkedTextNavigator {
            override fun defaultFile(): String? = sourcePath

            override fun extraFiles(): List<String> =
                (views.map { it.block.path } + linkHost?.scopePaths().orEmpty() + linkHost?.previousPaths()?.keys.orEmpty()).distinct()

            override fun contextFiles(): List<String> =
                wallContextFiles(sourcePath, views.map { it.block.path }, linkHost?.scopePaths().orEmpty())

            override fun preferredFile(candidates: List<String>): String? =
                wallPreferredFile(candidates, sourcePath, views.map { it.block.path }.toSet(), linkHost?.scopePaths().orEmpty().toSet())

            override fun rankFiles(candidates: List<String>): List<String> =
                wallRankFiles(candidates, sourcePath, views.map { it.block.path }.toSet(), linkHost?.scopePaths().orEmpty().toSet())

            override fun shown(
                candidates: List<SymbolCandidate>,
                hints: SymbolHints,
            ): SymbolCandidate? {
                val mapped =
                    candidates.map { candidate ->
                        val resolved = linkHost?.wallPathFor(candidate.path, candidate.absolutePath) ?: normalizeWallPath(candidate.path)
                        candidate.copy(path = resolved) to candidate
                    }
                val explicit = if (hints.files.firstOrNull() == sourcePath) emptyList() else hints.files.filter { it != sourcePath }
                val picked = wallPreferredSymbol(mapped.map { it.first }, sourcePath, views.map { it.block }, explicit) ?: return null
                return mapped.firstOrNull { it.first === picked }?.second ?: picked
            }

            override fun linkTooltip(link: ReportLink): String {
                val wallPaths = views.map { it.block.path }.toSet()
                val scopePaths = linkHost?.scopePaths().orEmpty().toSet()
                val preferred = if (link.isAmbiguous) preferredFile(link.candidates) else null
                return wallLinkTooltip(link, wallPaths, scopePaths, linkHost?.isDiffWall == true, preferred)
            }

            override fun captureContextPick(
                link: ReportLink,
                path: String,
                absolutePath: String?,
            ) = linkHost?.captureContextPick(link, path, absolutePath)

            override val groupsDeclarationsByFile: Boolean get() = true

            override fun openFile(
                path: String,
                absolutePath: String?,
                lines: IntRange?,
                column: Int?,
            ) {
                followLink(sourcePath, path, absolutePath, lines, column, fromChat)
            }

            override fun openDeclaration(
                declaration: SymbolCandidate,
                mention: SymbolMention,
            ) {
                followLink(
                    sourcePath,
                    declaration.path,
                    declaration.absolutePath,
                    declaration.line..declaration.line,
                    declaration.column,
                    fromChat,
                )
            }

            override fun openDeclarations(
                file: SymbolCandidateFile,
                mention: SymbolMention,
                at: RelativePoint?,
            ) {
                val best = file.best
                val multiple = file.candidates.size > 1
                followLink(
                    sourcePath,
                    best.path,
                    best.absolutePath,
                    best.line..best.line,
                    best.column,
                    fromChat,
                    fallbackToEditor = !multiple,
                ) { path ->
                    if (path == null) {
                        if (multiple) chooseDeclarationForEditor(mention.name, file.candidates, at)
                    } else if (multiple) {
                        showLinkSites(wallDeclarationSites(path, mention.name, file), offerPopupIfHidden = true, popupAnchor = at)
                    }
                }
            }
        }

    private fun defaultPopupAnchor(): RelativePoint {
        val visible = surface.visibleRect.takeIf { !it.isEmpty } ?: Rectangle(0, 0, surface.width, surface.height)
        return RelativePoint(surface, Point(visible.x + visible.width / 2, visible.y + JBUI.scale(32)))
    }

    private fun chooseDeclarationForEditor(
        name: String,
        candidates: List<SymbolCandidate>,
        at: RelativePoint?,
    ) {
        val p = project ?: return
        val unique = candidates.distinctBy { it.identity }
        val openCandidate: (SymbolCandidate) -> Unit = { c ->
            textScope?.launch { openReportFileAsync(p, c.path, c.line..c.line, c.column, c.absolutePath) }
                ?: openReportFile(p, c.path, c.line..c.line, c.column, c.absolutePath)
        }
        if (unique.size <= 1) {
            unique.firstOrNull()?.let(openCandidate)
            return
        }
        chooseDeclaration(name, unique, at ?: defaultPopupAnchor(), openCandidate)
    }

    private fun showLinkSitesPopup(
        view: BlockView,
        sites: WallLinkSites,
        fallbackAnchor: RelativePoint? = null,
    ) {
        val anchor =
            if (view.width > 0 && view.height > 0 && (fallbackAnchor == null || view.isShowing)) {
                val header = (view.metrics.headerHeight * zoom).roundToInt()
                RelativePoint(
                    view,
                    Point((view.width - JBUI.scale(16)).coerceAtLeast(0), (header + JBUI.scale(4)).coerceAtMost(view.height)),
                )
            } else {
                fallbackAnchor ?: defaultPopupAnchor()
            }
        chooseLinkSite(sites, anchor) { site -> followLinkSite(sites.path, site) }
    }

    /** Lists [sites] over their card, replacing any list the card had; each entry scrolls the card to its line. */
    internal fun showLinkSites(
        sites: WallLinkSites,
        offerPopupIfHidden: Boolean = false,
        popupAnchor: RelativePoint? = null,
    ) {
        if (views.none { it.block.path == sites.path }) return
        val existing = linkSitesPanels[sites.path]
        if (existing != null) {
            existing.show(sites)
        } else {
            linkSitesPanels[sites.path] =
                WallLinkSitesPanel(
                    labels.id,
                    sites,
                    onSite = { site -> followLinkSite(sites.path, site) },
                    onHide = { hideLinkSites(sites.path) },
                    onRaise = {
                        raiseOverlays(frontLinkSites = sites.path)
                        linkSitesPanels[sites.path]?.repaint()
                    },
                )
        }
        val panel = linkSitesPanels.getValue(sites.path)
        if (panel.parent !== surface) surface.add(panel)
        if (canvasChatOpen) placeCanvasChat()
        if (mode == WallMode.SKIM) placeFileChats()
        placeLinkSites()
        raiseOverlays(frontLinkSites = sites.path)
        surface.revalidate()
        surface.repaint()
        if (offerPopupIfHidden && sites.sites.size > 1) {
            val checkPopup = {
                val currentView = views.firstOrNull { it.block.path == sites.path }
                val currentPanel = linkSitesPanels[sites.path]
                if (currentView != null && currentView.width > 0 && currentView.height > 0 && currentPanel?.isVisible != true) {
                    showLinkSitesPopup(currentView, currentPanel?.sites ?: sites, popupAnchor)
                }
            }
            if (animation != null) onAnimationDone = checkPopup else checkPopup()
        }
    }

    /** Drops the list of link sites over card [path]. */
    internal fun hideLinkSites(path: String) {
        val panel = linkSitesPanels.remove(path) ?: return
        if (panel.parent === surface) surface.remove(panel)
        surface.revalidate()
        surface.repaint()
    }

    /** The list of link sites over card [path], when it has one. */
    internal fun linkSitesPanel(path: String): WallLinkSitesPanel? = linkSitesPanels[path]

    /** Scrolls card [path] to [site] and marks it as the current entry of its list. */
    internal fun followLinkSite(
        path: String,
        site: WallLinkSite,
    ) {
        followLink(path, path, null, site.line..site.line)
        linkSitesPanels[path]?.let { panel ->
            panel.show(panel.sites.copy(current = site.line))
            placeLinkSites()
            raiseOverlays(frontLinkSites = path)
            panel.repaint()
        }
    }

    /**
     * Lays each list of link sites over its card at screen size, avoiding open file chats and the canvas chat;
     * a folded or too-narrow card hides it.
     */
    private fun placeLinkSites() {
        if (linkSitesPanels.isEmpty()) return
        val margin = JBUI.scale(8)
        val visibleRect = surface.visibleRect.takeIf { !it.isEmpty } ?: Rectangle(0, 0, surface.width, surface.height)
        val visible = WallRect(visibleRect.x, visibleRect.y, visibleRect.width, visibleRect.height)
        val obstacles =
            buildList {
                chatOpen.forEach { chatPath ->
                    chatPanels[chatPath]?.takeIf { it.parent === surface && it.width > 0 && it.height > 0 }?.let { c ->
                        add(WallRect(c.x, c.y, c.width, c.height))
                    }
                }
                canvasChatPanel?.takeIf { canvasChatOpen && it.parent === surface && it.width > 0 && it.height > 0 }?.let { c ->
                    add(WallRect(c.x, c.y, c.width, c.height))
                }
            }
        linkSitesPanels.forEach { (path, panel) ->
            val view = views.firstOrNull { it.block.path == path }
            if (view == null || view.isFolded) {
                panel.isVisible = false
                return@forEach
            }
            val header = (view.metrics.headerHeight * zoom).roundToInt()
            val pref = panel.preferredSize
            val placed =
                wallLinkSitesBounds(
                    card = WallRect(view.x, view.y, view.width, view.height),
                    headerHeight = header,
                    visible = visible,
                    surfaceWidth = surface.width,
                    surfaceHeight = surface.height,
                    preferredWidth = pref.width,
                    preferredHeight = pref.height,
                    skim = mode == WallMode.SKIM,
                    obstacles = obstacles,
                    margin = margin,
                    maxWidth = JBUI.scale(360),
                    maxHeight = JBUI.scale(220),
                    minWidth = JBUI.scale(140),
                    minHeight = JBUI.scale(36),
                )
            if (placed == null) {
                panel.isVisible = false
                return@forEach
            }
            panel.isVisible = true
            val bounds = Rectangle(placed.x, placed.y, placed.width, placed.height)
            if (panel.bounds != bounds) {
                panel.bounds = bounds
                panel.validate()
                panel.repaint()
            }
        }
    }

    /**
     * Follows a link to [rawPath] at 1-based [lines], scrolling an existing card or adding a missing card first. A project file outside
     * the scope is read off the EDT, so its card arrives later; [onDone] gets the card's path, or null when it opened elsewhere.
     */
    internal fun followLink(
        sourcePath: String?,
        rawPath: String,
        absolutePath: String?,
        lines: IntRange?,
        column: Int? = null,
        fromChat: Boolean = false,
        fallbackToEditor: Boolean = true,
        onDone: (String?) -> Unit = {},
    ) {
        val resolved = linkHost?.wallPathFor(rawPath, absolutePath) ?: normalizeWallPath(rawPath)
        when (val move = wallTextMove(resolved, lines, views.map { it.block }, linkHost?.previousPaths().orEmpty())) {
            is WallTextMove.Scroll -> {
                var row = move.row
                val currentBlock =
                    views.firstOrNull { it.block.path == move.path }?.block
                        ?: shown.firstOrNull { it.path == move.path }
                val hasNewMatch =
                    currentBlock != null &&
                        lines != null &&
                        currentBlock.lines.any { it.new != null && it.new in lines }
                if (lines != null && !hasNewMatch && currentBlock != null && currentBlock.hiddenLines > 0) {
                    if (linkHost?.ensureLineLoaded(move.path, lines.first) == true) {
                        views.firstOrNull { it.block.path == move.path }?.let { updated ->
                            row = wallTargetRow(updated.block.lines, lines)
                        }
                    }
                }
                revealBlock(move.path, row, focusSurface = !fromChat && sourcePath != null)
                onDone(move.path)
            }
            is WallTextMove.AddAndScroll -> {
                arrangeBeforeJoin()
                pendingAnchorPath = sourcePath
                val addedPath =
                    try {
                        val inScopePath = findUnloadedScopePath(resolved)
                        val targetPath = linkHost?.ensureCard(resolved, absolutePath, lines) ?: inScopePath
                        if (targetPath != null) ensurePathLoaded(targetPath)
                        targetPath
                    } finally {
                        pendingAnchorPath = null
                    }
                if (addedPath != null) {
                    onDone(revealAddedCard(addedPath, sourcePath, lines, fromChat))
                    return
                }
                val host = linkHost
                val scope = textScope
                val p = project
                if (host != null && scope != null && p != null) {
                    scope.launch {
                        val source = host.loadProjectSource(resolved, absolutePath, lines)
                        val path = source?.let { host.addProjectSource(it) }
                        if (path == null) {
                            if (fallbackToEditor && !p.isDisposed) openReportFileAsync(p, rawPath, lines, column, absolutePath)
                            onDone(null)
                            return@launch
                        }
                        pendingAnchorPath = sourcePath
                        try {
                            ensurePathLoaded(path)
                        } finally {
                            pendingAnchorPath = null
                        }
                        onDone(revealAddedCard(path, sourcePath, lines, fromChat))
                    }
                } else {
                    if (fallbackToEditor && p != null) {
                        if (scope != null) {
                            scope.launch {
                                if (!p.isDisposed) openReportFileAsync(p, rawPath, lines, column, absolutePath)
                                onDone(null)
                            }
                            return
                        }
                        openReportFile(p, rawPath, lines, column, absolutePath)
                    }
                    onDone(null)
                }
            }
        }
    }

    /** Reveals the freshly added card [path]; returns [path], or null when it isn't shown. */
    private fun revealAddedCard(
        path: String,
        sourcePath: String?,
        lines: IntRange?,
        fromChat: Boolean,
    ): String? {
        val view = views.firstOrNull { it.block.path == path } ?: return null
        revealBlock(path, wallTargetRow(view.block.lines, lines), focusSurface = !fromChat && sourcePath != null)
        return path
    }

    /** Brings card [path] into view, activates it, unfolds or reveals its body, and scrolls/highlights [rowTarget]. */
    internal fun revealBlock(
        path: String,
        rowTarget: WallRowTarget?,
        focusSurface: Boolean = true,
    ) {
        if (path in allPaths && path !in loadedPaths) {
            ensurePathLoaded(path)
        }
        val view = views.firstOrNull { it.block.path == path } ?: return
        var relayout = false
        if (mode == WallMode.SKIM && path in folded) {
            folded -= path
            view.syncSummary()
            relayout = true
        }
        activate(view)
        val rowsToHighlight = rowTarget?.highlightedRows.orEmpty()
        val previousHighlighted = highlightedTarget?.first
        if (rowsToHighlight.isNotEmpty()) {
            highlightedTarget = path to rowsToHighlight
            scheduleHighlightClear()
        } else {
            highlightedTarget = null
            stopHighlightTimer()
        }
        previousHighlighted?.takeIf { it != path }?.let { oldPath ->
            views.firstOrNull { it.block.path == oldPath }?.repaint()
        }
        view.repaint()
        if (relayout) packedFor = null
        surface.revalidate()
        surface.doLayout()
        layoutScrollHierarchy()

        if (mode == WallMode.CARDS) {
            if (rowTarget != null && view.isCompact) {
                val cap = view.capHeight
                if (cap != null) {
                    val pinned = view.pinnedSummary
                    val bodyHeight = cap - view.metrics.headerHeight - 2 * view.metrics.padding - pinned
                    val targetY = view.summaryHeight - pinned + rowTarget.rowIndex * view.metrics.lineHeight
                    val desired = (targetY - bodyHeight / 2 + view.metrics.lineHeight / 2).coerceAtLeast(0)
                    scrolls[path] = wallBodyScroll(0, desired, view.contentHeight, cap)
                    horizontalScrolls.remove(path)
                    view.repaint()
                }
            }
            val viewport = viewport()?.takeIf { it.width > 0 && it.height > 0 }
            if (viewport != null) {
                beginCardFocus(viewport)
                val rect = rect(view)
                val margin = gap
                val canvasW = effectiveCanvasChatWidth()
                val effWidth =
                    if (canvasChatOpen && viewport.width > canvasW + JBUI.scale(300)) {
                        viewport.width - canvasW - JBUI.scale(16)
                    } else {
                        viewport.width
                    }
                val targetZoom =
                    wallFocusZoom(
                        rect.width,
                        effWidth,
                        zoom,
                        margin,
                        blockHeight = rect.height.takeIf { path !in expanded },
                        viewportHeight = viewport.height,
                    )
                val offset = surfaceOffset(viewport)
                val pos = wallFocusPosition(rect, targetZoom, offset.x, offset.y, effWidth, viewport.height, margin)
                if (rowTarget != null && !view.isCompact && rect.height * targetZoom > viewport.height) {
                    val rowCenterY =
                        offset.y + (
                            rect.y + view.metrics.headerHeight + view.metrics.padding + view.summaryHeight +
                                rowTarget.rowIndex * view.metrics.lineHeight + view.metrics.lineHeight / 2.0
                        ) * targetZoom
                    val minY = (offset.y + rect.y * targetZoom - margin).roundToInt().coerceAtLeast(0)
                    pos.y = maxOf(minY, (rowCenterY - viewport.height / 2.0).roundToInt())
                }
                zoomTouched = true
                animate(targetZoom, pos)
            }
        } else {
            val viewport = viewport()?.takeIf { it.width > 0 && it.height > 0 }
            if (viewport != null) {
                val targetY =
                    if (rowTarget != null) {
                        val offset = surfaceOffset(viewport).y
                        val headerPx = (view.metrics.headerHeight * zoom).roundToInt()
                        val rowY = offset + view.y + view.rowTop(rowTarget.rowIndex)
                        val leadIn = maxOf(headerPx + view.pinnedSummaryPx + gap, viewport.height / 3)
                        maxOf(skimTop(view), rowY - leadIn)
                    } else {
                        skimTop(view)
                    }
                animate(zoom, Point(viewport.viewPosition.x, targetY))
            }
        }
        if (focusSurface) surface.requestFocusInWindow()
    }

    private fun scheduleHighlightClear() {
        stopHighlightTimer()
        highlightClearTimer =
            Timer(HIGHLIGHT_MS) {
                val oldPath = highlightedTarget?.first
                highlightedTarget = null
                highlightClearTimer = null
                oldPath?.let { p -> views.firstOrNull { it.block.path == p }?.repaint() }
            }.apply {
                isRepeats = false
                start()
            }
    }

    private fun stopHighlightTimer() {
        highlightClearTimer?.stop()
        highlightClearTimer = null
    }

    private fun fileChatResizeAnchor(): WallChatResizeAnchor =
        if (mode == WallMode.SKIM) WallChatResizeAnchor.TOP_RIGHT else WallChatResizeAnchor.TOP_LEFT

    private fun effectiveFileChatWidth(path: String): Int = fileChatSizes[path]?.width ?: wallChatWidth()

    private fun effectiveFileChatHeight(
        path: String,
        blockHeight: Int,
    ): Int = fileChatSizes[path]?.height ?: wallChatHeight(blockHeight)

    private fun effectiveCanvasChatWidth(): Int = canvasChatSize?.width ?: wallChatWidth()

    private fun effectiveCanvasChatHeight(room: Int): Int = canvasChatSize?.height ?: wallCanvasChatHeight(room)

    /** [path]'s chat window, made when first unfolded. */
    private fun chatPanel(path: String): WallChatPanel =
        chatPanels
            .getOrPut(path) {
                WallChatPanel(
                    path,
                    chats!!,
                    labels.fileChat(path),
                    labels.id,
                    onClose = { if (path in chatOpen) toggleChat(path) },
                    onRaise = {
                        chatPanels[path]?.let {
                            if (it.parent === surface) surface.setComponentZOrder(it, 0)
                            it.repaint()
                        }
                    },
                    navigator = textNavigator(path, fromChat = true),
                    resizeAnchor = fileChatResizeAnchor(),
                    onResize = { next ->
                        fileChatSizes[path] = next
                        surface.revalidate()
                        surface.doLayout()
                        surface.repaint()
                    },
                    onResetSize = {
                        fileChatSizes.remove(path)
                        surface.revalidate()
                        surface.doLayout()
                        surface.repaint()
                    },
                    maxResizeSize = {
                        val visible = surface.visibleRect.takeIf { !it.isEmpty } ?: Rectangle(0, 0, surface.width, surface.height)
                        val maxW =
                            if (mode == WallMode.SKIM) {
                                val viewW = views.firstOrNull { it.block.path == path }?.width ?: visible.width
                                maxOf(viewW - JBUI.scale(16), JBUI.scale(WALL_CHAT_MIN_WIDTH))
                            } else {
                                JBUI.scale(960)
                            }
                        val maxH =
                            if (mode == WallMode.SKIM) {
                                maxOf(visible.height - JBUI.scale(48), JBUI.scale(WALL_CHAT_MIN_HEIGHT))
                            } else {
                                JBUI.scale(900)
                            }
                        Dimension(maxW, maxH)
                    },
                )
            }.also { it.resizeAnchor = fileChatResizeAnchor() }

    /** Keeps link-site lists in front of blocks, and unfolded chat windows in front of both. */
    private fun raiseOverlays(frontLinkSites: String? = activePath) {
        linkSitesPanels.forEach { (path, panel) ->
            if (path != frontLinkSites && panel.parent === surface) surface.setComponentZOrder(panel, 0)
        }
        frontLinkSites?.let { linkSitesPanels[it] }?.takeIf { it.parent === surface }?.let { surface.setComponentZOrder(it, 0) }
        chatOpen.forEach { path -> chatPanels[path]?.takeIf { it.parent === surface }?.let { surface.setComponentZOrder(it, 0) } }
        canvasChatPanel?.takeIf { canvasChatOpen && it.parent === surface }?.let { surface.setComponentZOrder(it, 0) }
    }

    /** The wall's own chat window, made when first unfolded. */
    private fun canvasChat(): WallChatPanel =
        canvasChatPanel ?: WallChatPanel(
            WALL_CANVAS_CHAT,
            chats!!,
            labels.canvasChat,
            labels.id,
            onClose = { if (canvasChatOpen) toggleCanvasChat() },
            onRaise = {
                canvasChatPanel?.let {
                    if (it.parent === surface) surface.setComponentZOrder(it, 0)
                    it.repaint()
                }
            },
            navigator = textNavigator(null, fromChat = true),
            resizeAnchor = WallChatResizeAnchor.TOP_RIGHT,
            onResize = { next ->
                canvasChatSize = next
                placeCanvasChat()
                surface.revalidate()
                surface.repaint()
            },
            onResetSize = {
                canvasChatSize = null
                placeCanvasChat()
                surface.revalidate()
                surface.repaint()
            },
            maxResizeSize = {
                val visible = surface.visibleRect.takeIf { !it.isEmpty } ?: Rectangle(0, 0, surface.width, surface.height)
                val margin = JBUI.scale(16)
                Dimension(
                    maxOf(visible.width - margin, JBUI.scale(WALL_CHAT_MIN_WIDTH)),
                    maxOf(visible.height - margin, JBUI.scale(WALL_CHAT_MIN_HEIGHT)),
                )
            },
        ).apply { name = "${labels.id}-canvas-chat" }.also { canvasChatPanel = it }

    /**
     * Unfolds the wall's own chat about all its files in the visible top-right corner of the wall and focuses its input, or folds
     * it and returns focus to the wall.
     */
    internal fun toggleCanvasChat() {
        if (chats == null) return
        val panel = canvasChat()
        canvasChatOpen = !canvasChatOpen
        if (canvasChatOpen) {
            surface.add(panel)
            surface.setComponentZOrder(panel, 0)
        } else {
            surface.remove(panel)
            surface.requestFocusInWindow()
        }
        canvasChatLink.text = if (canvasChatOpen) CANVAS_CHAT_HIDE else labels.canvasChatLink
        surface.revalidate()
        surface.repaint()
        if (canvasChatOpen) {
            SwingUtilities.invokeLater {
                if (panel.parent !== surface) return@invokeLater
                surface.doLayout()
                panel.input.requestFocusInWindow()
            }
        }
    }

    /** Whether the wall's own chat window is unfolded. */
    internal fun canvasChatShown(): Boolean = canvasChatOpen

    /** The wall's own chat window, once it has been unfolded. */
    internal fun canvasChatWindow(): WallChatPanel? = canvasChatPanel

    /** Puts the wall's own chat window in the top-right corner of the part of the wall the page shows, at screen size. */
    private fun placeCanvasChat() {
        val panel = canvasChatPanel?.takeIf { canvasChatOpen && it.parent === surface } ?: return
        val margin = JBUI.scale(8)
        val visible = surface.visibleRect.takeIf { !it.isEmpty } ?: Rectangle(0, 0, surface.width, surface.height)
        val width = effectiveCanvasChatWidth().coerceAtMost((surface.width - 2 * margin).coerceAtLeast(JBUI.scale(200)))
        val height =
            effectiveCanvasChatHeight(
                visible.height - 2 * margin,
            ).coerceAtMost((surface.height - 2 * margin).coerceAtLeast(JBUI.scale(120)))
        val x =
            (visible.x + visible.width - width - margin)
                .coerceAtLeast(
                    visible.x + margin,
                ).coerceAtMost((surface.width - width - margin).coerceAtLeast(0))
        val y = (visible.y + margin).coerceAtMost((surface.height - height - margin).coerceAtLeast(0))
        if (panel.bounds != Rectangle(x, y, width, height)) {
            panel.setBounds(x, y, width, height)
            panel.validate()
        }
    }

    /**
     * In the skim column, where blocks fill the page's width, puts each unfolded file chat over its block's right side, kept in the
     * part of the block in view while the page scrolls.
     */
    private fun placeFileChats() {
        if (chatOpen.isEmpty()) return
        val visible = surface.visibleRect.takeIf { !it.isEmpty } ?: Rectangle(0, 0, surface.width, surface.height)
        val margin = JBUI.scale(8)
        chatOpen.forEach { path ->
            val panel = chatPanels[path]?.takeIf { it.parent === surface } ?: return@forEach
            val view = views.firstOrNull { it.block.path == path } ?: return@forEach
            val header = (view.metrics.headerHeight * zoom).roundToInt()
            val width = effectiveFileChatWidth(path).coerceAtMost((view.width - 2 * margin).coerceAtLeast(JBUI.scale(200)))
            val height = fileChatSizes[path]?.height ?: wallCanvasChatHeight(visible.height - header - 2 * margin)
            val x = view.x + view.width - width - margin
            val y =
                (visible.y + header + margin).coerceAtMost(view.y + view.height - height - margin).coerceAtLeast(
                    view.y + header + margin,
                )
            if (panel.bounds != Rectangle(x, y, width, height)) {
                panel.setBounds(x, y, width, height)
                panel.validate()
            }
        }
    }

    /** Unfolds [path]'s chat window beside its block and focuses its input, or folds it and returns focus to the wall. */
    internal fun toggleChat(path: String) {
        if (chats == null || path !in chatTabs) return
        val panel = chatPanel(path)
        if (chatOpen.remove(path)) {
            surface.remove(panel)
            surface.requestFocusInWindow()
        } else {
            chatOpen += path
            surface.add(panel)
            raiseOverlays()
        }
        chatPanels.releaseInactive { it == path || it in chatOpen }
        chatTabs[path]?.isSelected = chatShown(path)
        surface.revalidate()
        surface.repaint()
        if (path in chatOpen) {
            SwingUtilities.invokeLater {
                if (panel.parent !== surface) return@invokeLater
                surface.doLayout()
                if (mode == WallMode.CARDS) surface.scrollRectToVisible(panel.bounds)
                panel.input.requestFocusInWindow()
            }
        }
    }

    /** Whether [path]'s chat window is unfolded. */
    internal fun chatShown(path: String): Boolean = path in chatOpen

    /** [path]'s chat window, while it is unfolded, was toggled last or holds unsent text. */
    internal fun chatWindow(path: String): WallChatPanel? = chatPanels[path]

    override fun dispose() {
        disposed = true
        ownedScope?.cancel()
        highlights?.clear()
        stopAnimation()
        contentTimer.stop()
        stopHighlightTimer()
        chatSubscription?.dispose()
        chatPanels.values.forEach(Disposer::dispose)
        chatPanels.clear()
        chatOpen.clear()
        canvasChatPanel?.let(Disposer::dispose)
        canvasChatPanel = null
        canvasChatOpen = false
        surface.removeAll()
        watch(null)
    }

    private fun activate(view: BlockView) {
        val previous = activeBlock
        activePath = view.block.path
        if (summaryState.openedPaths.size > WALL_ACTIVE_SUMMARY_LIMIT) reconcileActiveSummaries()
        surface.setComponentZOrder(view, 0)
        // Open overlays stay in front of blocks.
        if (linkSitesPanels.isNotEmpty() || mode == WallMode.SKIM || chatOpen.isNotEmpty() || canvasChatOpen) raiseOverlays()
        previous?.repaint()
        view.repaint()
        linkSitesPanels[view.block.path]?.repaint()
    }

    /** Activates the next block in reading order, or the previous one, and zooms and scrolls to read it. */
    private fun step(forward: Boolean) {
        if (views.isEmpty()) return
        if (mode == WallMode.SKIM) {
            // The column reads in file order and is already readable: the next file's top comes up under the viewport's top.
            val current = views.indexOfFirst { it.block.path == activePath }.takeIf { it >= 0 }
            val next = wallNextBlock(views.indices.toList(), current, forward) ?: return
            activate(views[next])
            val at = viewport()?.viewPosition ?: return
            animate(zoom, Point(at.x, skimTop(views[next])))
            return
        }
        val current = views.indexOfFirst { it.block.path == activePath }.takeIf { it >= 0 }
        val next =
            (if (firstStep) current else null)
                ?: wallNextBlock(wallReadingOrder(rects(), gap), current, forward) ?: return
        val view = views[next]
        activate(view)
        val viewport = viewport() ?: return
        beginCardFocus(viewport)
        zoomToCard(view, viewport)
    }

    private fun zoomToCard(
        view: BlockView,
        viewport: JViewport,
    ) {
        val rect = rect(view)
        val margin = gap
        val target =
            wallFocusZoom(
                rect.width,
                viewport.width,
                zoom,
                margin,
                blockHeight = rect.height.takeIf { view.block.path !in expanded },
                viewportHeight = viewport.height,
            )
        val offset = surfaceOffset(viewport)
        zoomTouched = true
        animate(target, wallFocusPosition(rect, target, offset.x, offset.y, viewport.width, viewport.height, margin))
    }

    private fun beginCardFocus(viewport: JViewport) {
        firstStep = false
        if (overview == null) overview = zoom to viewport.viewPosition
    }

    /** Waits before moving the card so a second click can still open the row under the pointer. */
    private fun focusOnClick(path: String) {
        stopAnimation()
        beginCardFocus(viewport() ?: return)
        val delay = (Toolkit.getDefaultToolkit().getDesktopProperty("awt.multiClickInterval") as? Int) ?: 500
        clickZoom =
            Timer(delay) {
                clickZoom = null
                val view = focusedBlock?.takeIf { it.block.path == path } ?: return@Timer
                viewport()?.let { zoomToCard(view, it) }
            }.apply {
                isRepeats = false
                start()
            }
    }

    /** Leaves card focus on the first Escape and clears the current card on the next. */
    private fun escapeCards() {
        val previous = overview
        if (previous != null) {
            overview = null
            animate(previous.first, previous.second)
        } else {
            val active = activeBlock
            activePath = null
            firstStep = true
            active?.repaint()
        }
    }

    /** Eases the zoom and scroll to [target] and [position] over a moment; at once when not on screen. */
    private fun animate(
        target: Double,
        position: Point,
    ) {
        stopAnimation()
        val viewport = viewport()
        if (viewport == null || !surface.isShowing) {
            place(target, position.x, position.y)
            return
        }
        val fromZoom = zoom
        val from = viewport.viewPosition
        val started = System.nanoTime()
        animation =
            Timer(15) {
                val t =
                    if (UiMotion.isReducedMotionEnabled()) {
                        1.0
                    } else {
                        ((System.nanoTime() - started) / 1e6 / ANIMATION_MS).coerceAtMost(1.0)
                    }
                val eased = UiMotion.easeOutCubic(t)
                place(
                    fromZoom + (target - fromZoom) * eased,
                    (from.x + (position.x - from.x) * eased).roundToInt(),
                    (from.y + (position.y - from.y) * eased).roundToInt(),
                )
                if (t >= 1.0) {
                    val done = onAnimationDone
                    stopAnimation()
                    done?.invoke()
                }
            }.apply { start() }
    }

    private fun stopAnimation() {
        clickZoom?.stop()
        clickZoom = null
        animation?.stop()
        animation = null
        onAnimationDone = null
    }

    /** Focuses the surface when the wall is opened from its own review, but not away from text the reader is typing. */
    private fun focusWhenOpened() {
        if (!surface.isShowing) return
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        val tab = SwingUtilities.getAncestorOfClass(ReviewWorkspace::class.java, surface)
        if (owner == null ||
            owner !is JTextComponent &&
            tab != null &&
            SwingUtilities.isDescendingFrom(owner, tab)
        ) {
            surface.requestFocusInWindow()
        }
    }

    private fun watch(pane: JScrollPane?) {
        if (pane === watched) return
        watched?.removeComponentListener(resized)
        watched?.viewport?.removeChangeListener(scrolled)
        blitMode?.let { watched?.viewport?.scrollMode = it }
        blitMode = null
        watched = pane
        pane?.addComponentListener(resized)
        pane?.viewport?.addChangeListener(scrolled)
        applyScrollMode()
    }

    /** Each scrollable axis belongs to the focused body, including at its limits. */
    private fun navigate(
        dx: Int,
        dy: Int,
        page: Boolean = false,
        edge: Boolean = false,
    ) {
        val focused = focusedBlock
        if (focused == null) {
            scrollBy(dx, dy)
            return
        }

        fun delta(
            value: Int,
            size: Int,
        ): Int {
            val direction = if (value < 0) -1 else 1
            return when {
                value == 0 -> 0
                edge -> direction * (Int.MAX_VALUE / 2)
                page -> direction * (size - focused.metrics.lineHeight).coerceAtLeast(focused.metrics.lineHeight)
                else -> (value / zoom).roundToInt()
            }
        }
        val bodyX = if (focused.canScrollHorizontally) dx else 0
        val bodyY = if (focused.canScrollVertically) dy else 0
        if (bodyX != 0 || bodyY != 0) {
            focused.scrollContent(delta(bodyX, focused.logical.width), delta(bodyY, focused.logical.height - focused.metrics.headerHeight))
        }
        if (bodyX != dx || bodyY != dy) scrollBy(dx - bodyX, dy - bodyY)
    }

    /** Where a mode left the wall: its zoom, whether the reader set it or moved blocks, the blocks' places and the page's scroll. */
    private class ModeState(
        val zoom: Double,
        val zoomTouched: Boolean,
        val arranged: Boolean,
        val lockedCardWidth: Int?,
        val positions: Map<String, Point>,
        val layoutRects: Map<String, WallRect>,
        val view: Point?,
    )

    /** One keyboard command of the wall, bound to its [strokes] while the surface has focus. */
    private class Key(
        val name: String,
        val strokes: List<KeyStroke>,
        val enabled: () -> Boolean = { true },
        val run: () -> Unit,
    )

    private fun keys(): List<Key> {
        fun key(
            code: Int,
            modifiers: Int = 0,
        ) = KeyStroke.getKeyStroke(code, modifiers)

        fun menu(
            code: Int,
            extra: Int = 0,
        ) = listOf(
            key(code, InputEvent.CTRL_DOWN_MASK or extra),
            key(
                code,
                InputEvent.META_DOWN_MASK or extra,
            ),
        )
        val shift = InputEvent.SHIFT_DOWN_MASK
        val step = JBUI.scale(48)

        fun page(vertical: Boolean) = viewport()?.let { if (vertical) it.height else it.width }?.minus(step)?.coerceAtLeast(step) ?: step

        fun far() = viewport()?.view?.let { maxOf(it.width, it.height) } ?: 0
        return listOf(
            Key("up", listOf(key(KeyEvent.VK_UP))) { navigate(0, -step) },
            Key("down", listOf(key(KeyEvent.VK_DOWN))) { navigate(0, step) },
            Key("left", listOf(key(KeyEvent.VK_LEFT), key(KeyEvent.VK_LEFT, shift), key(KeyEvent.VK_UP, shift))) { navigate(-step, 0) },
            Key("right", listOf(key(KeyEvent.VK_RIGHT), key(KeyEvent.VK_RIGHT, shift), key(KeyEvent.VK_DOWN, shift))) { navigate(step, 0) },
            Key("page-up", listOf(key(KeyEvent.VK_PAGE_UP), key(KeyEvent.VK_SPACE, shift))) { navigate(0, -page(true), page = true) },
            Key("page-down", listOf(key(KeyEvent.VK_PAGE_DOWN), key(KeyEvent.VK_SPACE))) { navigate(0, page(true), page = true) },
            Key("page-left", listOf(key(KeyEvent.VK_PAGE_UP, shift))) { navigate(-page(false), 0, page = true) },
            Key("page-right", listOf(key(KeyEvent.VK_PAGE_DOWN, shift))) { navigate(page(false), 0, page = true) },
            Key("top", listOf(key(KeyEvent.VK_HOME))) { navigate(0, -far(), edge = true) },
            Key("bottom", listOf(key(KeyEvent.VK_END))) { navigate(0, far(), edge = true) },
            Key("start", menu(KeyEvent.VK_HOME)) { navigate(-far(), -far(), edge = true) },
            Key("end", menu(KeyEvent.VK_END)) { navigate(far(), far(), edge = true) },
            Key("zoom-in", menu(KeyEvent.VK_EQUALS) + menu(KeyEvent.VK_EQUALS, shift) + menu(KeyEvent.VK_PLUS) + menu(KeyEvent.VK_ADD)) {
                zoomTo(wallZoomBy(zoom, KEY_ZOOM))
            },
            Key("zoom-out", menu(KeyEvent.VK_MINUS) + menu(KeyEvent.VK_SUBTRACT)) { zoomTo(wallZoomBy(zoom, 1 / KEY_ZOOM)) },
            Key("zoom-reset", menu(KeyEvent.VK_0) + menu(KeyEvent.VK_NUMPAD0)) { zoomTo(1.0) },
            Key("zoom-fit", listOf(key(KeyEvent.VK_F)) + menu(KeyEvent.VK_0, shift), { mode == WallMode.CARDS }) { fit() },
            Key("mode", listOf(key(KeyEvent.VK_M))) { switchMode(if (mode == WallMode.SKIM) WallMode.CARDS else WallMode.SKIM) },
            Key("next-hunk", listOf(key(KeyEvent.VK_N)), { mode == WallMode.SKIM }) { stepHunk(forward = true) },
            Key("previous-hunk", listOf(key(KeyEvent.VK_N, shift)), { mode == WallMode.SKIM }) { stepHunk(forward = false) },
            Key("fold-all", listOf(key(KeyEvent.VK_C, shift)), { mode == WallMode.SKIM }) { toggleFoldAll() },
            Key("summary", listOf(key(KeyEvent.VK_S)), { activePath?.let(::hasSummary) == true }) {
                views.firstOrNull { it.block.path == activePath }?.let(::toggleSummary)
            },
            Key("next-block", listOf(key(KeyEvent.VK_TAB))) { step(forward = true) },
            Key("previous-block", listOf(key(KeyEvent.VK_TAB, shift))) { step(forward = false) },
            Key("overview", listOf(key(KeyEvent.VK_ESCAPE)), { mode == WallMode.CARDS && (overview != null || activePath != null) }) {
                escapeCards()
            },
            Key("open", listOf(key(KeyEvent.VK_ENTER)), { activePath != null }) {
                views.firstOrNull { it.block.path == activePath }?.let { openLine(it.block.path, null) }
            },
            Key("compact", listOf(key(KeyEvent.VK_C)), { activePath != null }) {
                views.firstOrNull { it.block.path == activePath }?.let(::toggleCompact)
            },
            Key("viewed", listOf(key(KeyEvent.VK_V)), { activePath?.let(::canReview) == true }) {
                views.firstOrNull { it.block.path == activePath }?.let(::toggleViewed)
            },
        )
    }

    /** Pans the page while a mouse button [accepts] is dragged on [target]; the pointer's screen travel is zoom-independent. */
    private inner class Pan(
        private val target: JComponent,
        private val accepts: (MouseEvent) -> Boolean,
    ) : MouseAdapter() {
        private var pressed: Point? = null
        private var origin = Point()

        override fun mousePressed(e: MouseEvent) {
            if (!accepts(e)) return
            stopAnimation()
            origin = viewport()?.viewPosition ?: return
            pressed = e.locationOnScreen
            target.cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
        }

        override fun mouseDragged(e: MouseEvent) {
            val start = pressed ?: return
            scrollTo(origin.x - (e.locationOnScreen.x - start.x), origin.y - (e.locationOnScreen.y - start.y))
        }

        override fun mouseReleased(e: MouseEvent) {
            if (pressed == null) return
            pressed = null
            target.cursor = Cursor.getDefaultCursor()
        }
    }

    /** The null-layout, focusable surface: empty space pans the enclosing page, Ctrl/Cmd + wheel zooms, keys scroll and step. */
    internal inner class Surface : AccessibleCanvas() {
        override fun isOptimizedDrawingEnabled(): Boolean = false

        init {
            name = "${labels.id}-surface"
            accessibleAs("Code wall", "No files shown")
            layout = null
            isFocusable = true
            // Tab and Shift+Tab step through blocks rather than leaving the wall, while Ctrl+Tab traverses out.
            useCtrlTabTraversal()
            val pan = Pan(this) { SwingUtilities.isLeftMouseButton(it) || SwingUtilities.isMiddleMouseButton(it) }
            addMouseListener(pan)
            addMouseMotionListener(pan)
            addMouseListener(
                object : MouseAdapter() {
                    override fun mousePressed(e: MouseEvent) {
                        requestFocusInWindow()
                    }
                },
            )
            addMouseWheelListener { e ->
                e.consume()
                if (e.isControlDown || e.isMetaDown) {
                    val viewport = viewport()
                    zoomTo(
                        wallZoomBy(zoom, WHEEL_ZOOM.pow(-e.preciseWheelRotation)),
                        viewport?.let { SwingUtilities.convertPoint(this, e.point, it) },
                    )
                } else {
                    val focused =
                        focusedBlock?.takeIf {
                            if (e.isShiftDown) it.canScrollHorizontally else it.canScrollVertically
                        }
                    if (focused != null) {
                        val delta = (e.preciseWheelRotation * WHEEL_ROWS * focused.metrics.lineHeight).roundToInt()
                        if (e.isShiftDown) focused.scrollContent(delta, 0) else focused.scrollContent(0, delta)
                    } else {
                        stopAnimation()
                        scrollPane()?.let { it.dispatchEvent(SwingUtilities.convertMouseEvent(this, e, it)) }
                    }
                }
            }
            addFocusListener(
                object : FocusListener {
                    override fun focusGained(e: FocusEvent) {
                        repaintActive()
                    }

                    override fun focusLost(e: FocusEvent) {
                        repaintActive()
                    }
                },
            )
            addHierarchyListener { e ->
                watch(scrollPane())
                if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                    if (isShowing) {
                        SwingUtilities.invokeLater { focusWhenOpened() }
                    } else if (!disposed) {
                        stopAnimation()
                        finishContentMotion()
                    }
                }
            }
            keys().forEach { key ->
                val action =
                    object : AbstractAction(key.name) {
                        override fun actionPerformed(e: ActionEvent?) {
                            if (key.enabled()) key.run()
                        }

                        override fun isEnabled() = key.enabled()
                    }
                actionMap.put(key.name, action)
                key.strokes.forEach { getInputMap(WHEN_FOCUSED).put(it, key.name) }
                // Component shortcuts come before the IDE keymap, whose editor actions would otherwise take keys like Tab or Escape.
                // They reach the surface's children too, so typing in a chat window must not scroll or step the wall.
                object : DumbAwareAction() {
                    override fun actionPerformed(e: AnActionEvent) {
                        if (!typing()) key.run()
                    }

                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabled = !typing() && key.enabled()
                    }

                    override fun getActionUpdateThread() = ActionUpdateThread.EDT
                }.registerCustomShortcutSet(CustomShortcutSet(*key.strokes.map { KeyboardShortcut(it, null) }.toTypedArray()), this)
            }
            if (onContext != null) {
                // The active block is the focused item: the menu key and the picker's shortcut open its Context, as its header does.
                val open = { at: RelativePoint -> if (!typing()) showActiveContext(at) }
                installContextKeys(
                    this,
                    focusedBounds = {
                        views
                            .firstOrNull { it.block.path == activePath }
                            ?.bounds
                            ?.intersection(
                                visibleRect,
                            )?.takeIf { !it.isEmpty }
                    },
                    showMenu = open,
                    showPicker = open,
                )
            }
        }

        /** Opens the host's Context for the active block as a whole, anchored at [at]. */
        private fun showActiveContext(at: RelativePoint) {
            val host = onContext ?: return
            val view = views.firstOrNull { it.block.path == activePath } ?: return
            host(view.block, null, at)
        }

        private fun repaintActive() {
            views.firstOrNull { it.block.path == activePath }?.repaint()
        }

        /** Whether the keyboard is in an editable field, a chat/link-sites panel, or a child button/link, rather than the wall itself. */
        private fun typing(): Boolean {
            val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: return false
            if (!SwingUtilities.isDescendingFrom(owner, this)) return false
            if (owner is javax.swing.AbstractButton) return true
            if (SwingUtilities.getAncestorOfClass(WallChatPanel::class.java, owner) != null) return true
            if (SwingUtilities.getAncestorOfClass(WallLinkSitesPanel::class.java, owner) != null) return true
            return owner is JTextComponent && owner.isEditable
        }

        override fun doLayout() {
            ensureLayout()
            views.forEach { view ->
                val path = view.block.path
                val at = positions[path] ?: Point(0, 0)
                val size = view.preferredSize
                view.setBounds((at.x * zoom).roundToInt(), (at.y * zoom).roundToInt(), size.width, size.height)
                view.doLayout()
                val tab = chatTabs[path] ?: return@forEach
                tab.bounds = chatTabBounds(view.bounds)
                if (mode == WallMode.CARDS) {
                    chatPanels[path]?.takeIf { path in chatOpen }?.let { panel ->
                        panel.setBounds(tab.x + tab.width, view.y, effectiveFileChatWidth(path), effectiveFileChatHeight(path, view.height))
                        panel.validate()
                    }
                }
            }
            moreView?.let { more ->
                val at = morePosition ?: Point(gap, gap)
                val size = more.preferredSize
                more.setBounds((at.x * zoom).roundToInt(), (at.y * zoom).roundToInt(), size.width, size.height)
            }
            if (mode == WallMode.SKIM) placeFileChats()
            placeCanvasChat()
            placeLinkSites()
        }

        /** The Chat tab hanging off a block's right edge near its top, scaled with the zoom so it stays in the gap. */
        private fun chatTabBounds(block: Rectangle): Rectangle {
            val width = (CHAT_TAB_WIDTH * zoom).roundToInt().coerceAtLeast(JBUI.scale(4))
            val height = (CHAT_TAB_HEIGHT * zoom).roundToInt().coerceAtLeast(JBUI.scale(12)).coerceAtMost(block.height.coerceAtLeast(1))
            // One pixel under the block's border, so the tab reads as part of it.
            return Rectangle(block.x + block.width - 1, block.y + (JBUI.scale(10) * zoom).roundToInt(), width, height)
        }

        override fun getPreferredSize(): Dimension {
            ensureLayout()
            if (views.isEmpty()) return Dimension(gap, gap)
            val extent = wallExtent(extentRects(), gap)
            var width = (extent.width * zoom).roundToInt()
            var height = (extent.height * zoom).roundToInt()
            // An unfolded chat window may reach past the blocks; the page grows so it can be scrolled to. The skim column keeps
            // them over their blocks.
            if (mode == WallMode.CARDS) {
                chatOpen.forEach { path ->
                    val view = views.firstOrNull { it.block.path == path } ?: return@forEach
                    val at = positions[path] ?: Point(0, 0)
                    val x = (at.x * zoom).roundToInt() + view.preferredSize.width + (CHAT_TAB_WIDTH * zoom).roundToInt()
                    val y = (at.y * zoom).roundToInt()
                    width = maxOf(width, x + effectiveFileChatWidth(path) + gap)
                    height = maxOf(height, y + effectiveFileChatHeight(path, view.preferredSize.height) + gap)
                }
            }
            // The wall's own chat window needs room even on a small wall.
            if (canvasChatOpen) {
                val margin = JBUI.scale(8)
                width = maxOf(width, effectiveCanvasChatWidth() + 2 * margin)
                height = maxOf(height, effectiveCanvasChatHeight(0) + 2 * margin)
            }
            return Dimension(width, height)
        }

        override fun paintComponent(g: Graphics) {
            if (hasFocus() && (views.isEmpty() || activePath == null)) {
                val area = visibleRect
                val ring = g.create(area.x, area.y, area.width, area.height)
                try {
                    paintFocusRing(ring, this, 4)
                } finally {
                    ring.dispose()
                }
            }
            if (views.isNotEmpty()) return
            val g2 = g.create() as Graphics2D
            try {
                UISettings.setupAntialiasing(g2)
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val message = emptyWallMessage()
                g2.font = JBFont.label()
                val fm = g2.fontMetrics
                val padX = JBUI.scale(20)
                val padY = JBUI.scale(14)
                val textW = fm.stringWidth(message)
                val boxW = (textW + padX * 2).coerceAtMost((width - JBUI.scale(32)).coerceAtLeast(textW + padX))
                val boxH = fm.height + padY * 2
                val x = ((width - boxW) / 2).coerceAtLeast(JBUI.scale(16))
                val y = ((height - boxH) / 3).coerceAtLeast(JBUI.scale(16))
                val arc = JBUI.scale(CardChrome.CORNER_ARC).toFloat()
                g2.color = CardChrome.ELEVATED_BACKGROUND
                g2.fill(RoundRectangle2D.Float(x.toFloat(), y.toFloat(), boxW.toFloat(), boxH.toFloat(), arc, arc))
                g2.color = CardChrome.BORDER_COLOR
                g2.draw(RoundRectangle2D.Float(x.toFloat(), y.toFloat(), boxW.toFloat(), boxH.toFloat(), arc, arc))
                g2.color = UIUtil.getContextHelpForeground()
                g2.drawString(message, x + padX, y + padY + fm.ascent)
            } finally {
                g2.dispose()
            }
        }
    }

    /**
     * One file, painted as a diff's `git diff` rows or a source file's numbered lines under a quiet path header; dragging it
     * anywhere moves it. A compact block is capped in height and its body scrolls under the fixed header.
     */
    internal inner class BlockView(
        val block: WallBlock,
        initialWidth: Int,
        internal val metrics: WallMetrics,
    ) : JComponent() {
        /** The block's width at 100%: the cards' shared width, or the skim column's, which follows the page. */
        internal var blockWidth: Int = initialWidth

        /** The block's whole height at 100%. */
        val fullHeight = wallBlockHeight(block, metrics)

        /** The characters of the line-number gutter source rows paint before their text; none for diff rows. */
        private val gutter = wallGutterChars(block)
        private val skim: Boolean get() = mode == WallMode.SKIM

        /** The cap (at 100%) while the block is compact; the skim column never caps. */
        private val cap: Int? get() = if (skim) null else compact[block.path]?.takeIf { it < contentHeight }
        internal val capHeight: Int? get() = cap
        internal val isCompact: Boolean get() = cap != null

        /** Whether the skim column shows the block as its header alone. */
        internal val isFolded: Boolean get() = skim && block.path in folded
        private var summaryPane: LinkedTextPane? = null
        private var inlineSummaryHolder: InlineSummaryHolder? = null
        private var appliedSummaryPane: LinkedTextPane? = null
        private var appliedSummaryZoom: Double = Double.NaN
        private var cachedSummaryPane: LinkedTextPane? = null
        private var cachedSummaryRevision: Int = -1
        private var cachedSummaryDocLength: Int = -1
        private var cachedSummaryBlockWidth: Int = -1
        private var cachedSummaryZoom: Double = Double.NaN
        private var cachedSummaryLogicalHeight: Int = -1
        private var summaryRevision: Int = 0
        internal val summaryTextPane: LinkedTextPane? get() = summaryPane

        private fun invalidateSummaryHeight() {
            summaryRevision++
            cachedSummaryLogicalHeight = -1
        }

        override fun updateUI() {
            super.updateUI()
            appliedSummaryZoom = Double.NaN
            invalidateSummaryHeight()
        }

        private fun isSketch(): Boolean = textFont().size2D * zoom.toFloat() < SKETCH_FONT_SIZE

        private fun richSummaryAvailable(): Boolean =
            project != null &&
                textScope != null &&
                summary != null &&
                !isSketch() &&
                (block.path in activeSummaryPaths || (!showsSummary && summaryMotion.moving(block.path) && summaryPane != null))

        internal val paintsSummary: Boolean
            get() = showsSummary || (!isFolded && summaryMotion.moving(block.path))

        /** The summary rows shown above the block's rows when the rich summary is not available, and the height (at 100%) the summary takes. */
        private val inlineSummary: List<String> get() = if (paintsSummary && !richSummaryAvailable()) summaryRows() else emptyList()
        private val fullSummaryHeight: Int get() =
            when {
                !paintsSummary -> 0
                richSummaryAvailable() -> measureSummaryPaneLogicalHeight() + metrics.padding / 2
                else -> inlineSummary.size.takeIf { it > 0 }?.let { it * metrics.lineHeight + metrics.padding } ?: 0
            }
        private val lead: Int get() = (fullSummaryHeight * summaryMotion.shown(block.path)).roundToInt()

        /** The height (at 100%) the summary takes above the rows; zero while it is hidden. */
        internal val summaryHeight: Int get() = lead

        /** The height (at 100%) of everything the block holds: its summary, when shown, and its rows. */
        internal val contentHeight: Int get() = fullHeight + lead

        /** The block's painted size at 100%. */
        val logical: Dimension get() {
            val h =
                if (isFolded) {
                    metrics.headerHeight
                } else {
                    val full = contentHeight
                    (if (skim) null else compact[block.path]?.takeIf { it < full }) ?: full
                }
            val paintedHeight = if (skim) (h * cardMotion.shown(block.path)).roundToInt() else h
            return Dimension(blockWidth, paintedHeight)
        }

        /** Whether Tab, Enter, C and the focus outline are on this block. */
        internal val active: Boolean get() = activePath == block.path
        private val offset: Int get() = if (isCompact) scrolls[block.path] ?: 0 else 0

        /** Current body scroll at 100%. */
        internal val bodyScroll: Point get() = Point(horizontalScrolls[block.path] ?: 0, offset)

        /** Where the header paints from the block's top: under the viewport's top edge while the skim column scrolls past it. */
        internal val stickyTop: Int get() {
            if (!skim) return 0
            val visible = visibleRect.takeIf { !it.isEmpty } ?: return 0
            return wallStickyOffset(visible.y, height, headerHeightPx)
        }
        private val headerHeightPx: Int get() = (metrics.headerHeight * zoom).roundToInt()

        /**
         * Whether the summary stays under the header while the rows scroll beneath it: in a compact card and in the skim column,
         * unless it would leave the rows too little room.
         */
        private val pinsSummary: Boolean get() {
            if (!paintsSummary || isFolded) return false
            val room = cap ?: if (skim) viewport()?.height?.takeIf { it > 0 }?.let { (it / zoom).roundToInt() } else null
            return wallPinsSummary(fullSummaryHeight, metrics.headerHeight, room)
        }

        /** The height (at the current zoom) the pinned summary covers under the header; zero when the summary scrolls or is hidden. */
        internal val pinnedSummaryPx: Int get() = (pinnedSummary * zoom).roundToInt()

        /** The height (at 100%) the pinned summary covers under the header; zero when the summary scrolls or is hidden. */
        internal val pinnedSummary: Int get() = if (pinsSummary) lead else 0

        /** Where the summary band starts, from the block's top, at the current zoom: under the (sticky) header while pinned. */
        private fun summaryTop(pinned: Boolean): Int {
            val natural = ((metrics.headerHeight + metrics.padding / 2.0 - offset) * zoom).roundToInt()
            if (!pinned) return natural
            val stuck = stickyTop + ((metrics.headerHeight + metrics.padding / 2.0) * zoom).roundToInt()
            return stuck.coerceAtMost((height - (lead * zoom).roundToInt()).coerceAtLeast(natural))
        }

        /** Where the rows show from, at the current zoom: under the (sticky) header, and under the summary while it is pinned. */
        private fun rowsTop(pinned: Boolean): Int {
            val bodyTop = stickyTop + (metrics.headerHeight * zoom).roundToInt()
            return if (pinned) maxOf(bodyTop, summaryTop(true) + ((lead - metrics.padding / 2.0) * zoom).roundToInt()) else bodyTop
        }

        /** Where row [index] is painted, from the block's top, at the current zoom. */
        internal fun rowTop(index: Int): Int =
            ((metrics.headerHeight + metrics.padding + lead - offset + index * metrics.lineHeight) * zoom).roundToInt()

        /** Header text widths at one zoom, font and render context; paints and pointer moves lay the header out many times. */
        private inner class HeaderWidths(
            val zoom: Double,
            val font: Font,
            val frc: FontRenderContext,
        ) {
            private val titleFont = font.deriveFont(font.size2D * zoom.toFloat())
            private val controlFont = cardHeaderControlFont().let { it.deriveFont(it.size2D * zoom.toFloat()) }
            private val titles = HashMap<String, Float>()
            private val controls = HashMap<String, Float>()

            fun title(text: String): Float = titles.getOrPut(text) { titleFont.getStringBounds(text, frc).width.toFloat() }

            fun control(text: String): Float = controls.getOrPut(text) { controlFont.getStringBounds(text, frc).width.toFloat() }
        }

        private var headerWidths: HeaderWidths? = null

        /**
         * Widths measured in [paintContext], or, outside a paint, in the last paint's context; before the first paint, in the
         * display transform with the same text hints as paintComponent.
         */
        private fun headerWidths(
            z: Double,
            paintContext: FontRenderContext?,
        ): HeaderWidths {
            val font = headerFont()
            headerWidths
                ?.takeIf { it.zoom == z && it.font == font && (paintContext == null || it.frc == paintContext) }
                ?.let { return it }
            val frc =
                paintContext ?: FontRenderContext(
                    getFontMetrics(font.deriveFont(font.size2D * z.toFloat())).fontRenderContext.transform,
                    AntialiasingType.getKeyForCurrentScope(false),
                    if (z == 1.0) UISettings.getPreferredFractionalMetricsValue() else RenderingHints.VALUE_FRACTIONALMETRICS_ON,
                )
            return HeaderWidths(z, font, frc).also { headerWidths = it }
        }

        /** Where the header's title, stats and switches sit at the current zoom, or null while the header is sketched. */
        private fun headerLayout(
            top: Int = stickyTop,
            paintContext: FontRenderContext? = null,
        ): WallHeaderLayout? {
            val z = zoom
            if (isSketch()) return null
            val widths = headerWidths(z, paintContext)
            val controls =
                buildList {
                    if (canCompact()) add(WallHeaderControl.Kind.COMPACT to compactText())
                    // A file with a summary has one to show; without one, the switch asks for it when the wall can.
                    if (hasSummary(block.path)) add(WallHeaderControl.Kind.SUMMARY to SUMMARY)
                    if (canReview(block.path)) add(WallHeaderControl.Kind.VIEWED to VIEWED)
                }
            return wallHeaderLayout(
                title = block.title,
                stats = block.stats,
                controls = controls,
                // The menu sits at the header's right end, where the title cannot push it away.
                menu = MENU,
                pad = (metrics.padding * z).toFloat(),
                width = (blockWidth * z).toFloat(),
                top = top,
                height = headerHeightPx,
                titleWidth = widths::title,
                controlWidth = widths::control,
                slack = JBUI.scale(2),
                menuPadding = JBUI.scale(4),
            )
        }

        /** Where the Summary switch is, or null when the file has no summary and none can be asked for, or the header is sketched. */
        internal val summaryToggle: Rectangle? get() = headerLayout()?.bounds(WallHeaderControl.Kind.SUMMARY)

        /** Where the Viewed switch is, or null when the file has no viewed state, or the header is sketched. */
        internal val viewedToggle: Rectangle? get() = headerLayout()?.bounds(WallHeaderControl.Kind.VIEWED)
        internal val isViewed: Boolean get() = isViewed(block.path)
        private val summary: String? get() = summaryState.text(block.path)

        /** Whether the file's summary is being written and has not arrived yet. */
        private val writingSummary: Boolean get() = summaryState.isPending(block.path)

        /** Whether the summary, or the note that it is being written, is shown in place of the rows. */
        internal val showsSummary: Boolean get() = summaryState.isShown(block.path)
        private val summaryTooltip: String get() =
            when {
                showsSummary -> labels.bodyTooltip
                summary == null && !writingSummary -> labels.summarizeTooltip
                else -> labels.summaryTooltip
            }

        init {
            name = "${labels.id}-block:${block.path}"
            val drag =
                object : MouseAdapter() {
                    /** Where the block was grabbed at 100%, so it moves with the pointer rather than jumping to it. */
                    private var grab: Point2D.Double? = null

                    override fun mousePressed(e: MouseEvent) {
                        if (!skim) stopAnimation()
                        if (contextMenu(e)) return
                        if (!SwingUtilities.isLeftMouseButton(e)) return
                        surface.requestFocusInWindow()
                        activate(this@BlockView)
                        when (headerControlAt(e.point)) {
                            WallHeaderControl.Kind.COMPACT -> return toggleCompact(this@BlockView)
                            WallHeaderControl.Kind.SUMMARY -> return toggleSummary(this@BlockView)
                            WallHeaderControl.Kind.VIEWED -> return toggleViewed(this@BlockView)
                            WallHeaderControl.Kind.MENU -> return showMenu(e.point)
                            null -> {}
                        }
                        if (onMoreLines(e.point)) {
                            loadMoreLines(block.path)
                            return
                        }
                        // The skim column keeps its order; its blocks do not move.
                        if (skim) return
                        grab = Point2D.Double(e.x / zoom, e.y / zoom)
                    }

                    override fun mouseDragged(e: MouseEvent) {
                        val offset = grab ?: return
                        stopAnimation()
                        cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                        // Measured on the surface, so the block stays under the pointer while the page auto-scrolls.
                        val pointer = SwingUtilities.convertPoint(this@BlockView, e.point, surface)
                        val at =
                            Point(
                                (pointer.x / zoom - offset.x).roundToInt().coerceAtLeast(0),
                                (pointer.y / zoom - offset.y).roundToInt().coerceAtLeast(0),
                            )
                        positions[block.path] = at
                        layoutRects[block.path] = layoutRects[block.path]?.copy(x = at.x, y = at.y)
                            ?: WallRect(at.x, at.y, logical.width, logical.height)
                        // A moved block is the reader's layout; a later viewport size must not repack it.
                        arranged = true
                        location = Point((at.x * zoom).roundToInt(), (at.y * zoom).roundToInt())
                        if (block.path in linkSitesPanels) placeLinkSites()
                        surface.revalidate()
                        surface.scrollRectToVisible(Rectangle(pointer.x, pointer.y, 1, 1))
                    }

                    override fun mouseReleased(e: MouseEvent) {
                        if (contextMenu(e)) return
                        if (grab == null) return
                        grab = null
                        cursor = Cursor.getDefaultCursor()
                    }

                    /** Hands a popup trigger (press or release, by platform) to the host's [onContext]; true when it took the event. */
                    private fun contextMenu(e: MouseEvent): Boolean {
                        val host = onContext
                        if (host == null || !e.isPopupTrigger || onHeaderControl(e.point)) return false
                        surface.requestFocusInWindow()
                        activate(this@BlockView)
                        host(block, lineAt(e.y), RelativePoint(e))
                        e.consume()
                        return true
                    }

                    override fun mouseClicked(e: MouseEvent) {
                        if (!SwingUtilities.isLeftMouseButton(e) || onHeaderControl(e.point) || onMoreLines(e.point)) return
                        if (e.clickCount == 2) {
                            if (!skim) stopAnimation()
                            openLine(block.path, lineAt(e.y))
                        } else if (e.clickCount == 1 && !skim) {
                            focusOnClick(block.path)
                        }
                    }

                    override fun mouseMoved(e: MouseEvent) {
                        cursor =
                            if (onHeaderControl(e.point) ||
                                onMoreLines(e.point)
                            ) {
                                Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                            } else {
                                Cursor.getDefaultCursor()
                            }
                    }
                }
            addMouseListener(drag)
            addMouseMotionListener(drag)
            val pan = Pan(this) { SwingUtilities.isMiddleMouseButton(it) }
            addMouseListener(pan)
            addMouseMotionListener(pan)
            addMouseWheelListener { e ->
                // Skim blocks fit the page, so Shift+wheel can reveal a row wider than the column.
                if (skim && e.isShiftDown && !e.isControlDown && !e.isMetaDown && maxHorizontalScroll > 0) {
                    val first = horizontalScrolls[block.path] ?: 0
                    val moved =
                        (first + (e.preciseWheelRotation * WHEEL_ROWS * metrics.lineHeight).roundToInt())
                            .coerceIn(0, maxHorizontalScroll)
                    if (moved != first) {
                        e.consume()
                        horizontalScrolls[block.path] = moved
                        repaint()
                        return@addMouseWheelListener
                    }
                }
                e.consume()
                surface.dispatchEvent(SwingUtilities.convertMouseEvent(this, e, surface))
            }
            autoscrolls = true
            ToolTipManager.sharedInstance().registerComponent(this)
        }

        /** Scrolls the body (the summary and the rows under it) without moving the canvas or header. */
        internal fun scrollContent(
            dx: Int,
            dy: Int,
        ) {
            cap?.let { scrolls[block.path] = wallBodyScroll(offset, dy, contentHeight, it) }
            horizontalScrolls[block.path] = ((horizontalScrolls[block.path] ?: 0) + dx).coerceIn(0, maxHorizontalScroll)
            // The summary pane is a child, so it moves with the body.
            if (showsSummary) doLayout()
            repaint()
        }

        /** The characters of the block's longest row, its gutter included. */
        private val longest: Int = (block.lines.maxOfOrNull { it.text.length } ?: 0) + gutter
        private val maxHorizontalScroll: Int get() = (longest * metrics.charWidth + 2 * metrics.padding - blockWidth).coerceAtLeast(0)
        val canScrollHorizontally: Boolean get() = maxHorizontalScroll > 0
        val canScrollVertically: Boolean get() = cap != null

        private fun headerControlAt(point: Point): WallHeaderControl.Kind? {
            val top = stickyTop
            if (point.y < top || point.y >= top + headerHeightPx) return null
            return headerLayout(top)?.controlAt(point)?.kind
        }

        private fun onHeaderControl(point: Point) = headerControlAt(point) != null

        private fun viewedTooltip(): String = if (isViewed) "Mark this file as unviewed (V)" else "Mark this file as viewed (V)"

        internal fun canLoadMoreLines(): Boolean = skim && !isFolded && block.hiddenLines > 0 && block.loadMore != null

        internal fun onMoreLines(point: Point): Boolean {
            if (!canLoadMoreLines()) return false
            if (point.y < rowsTop(pinsSummary)) return false
            return wallRowAt(point.y / zoom, offset - lead, metrics)?.let { it >= block.lines.size } == true
        }

        /** Only a block taller than the cap has anything to compact; every block of the skim column folds. */
        private fun canCompact(): Boolean = skim || isCompact || compactCap(metrics)?.let { contentHeight > it } == true

        /** The Compact switch's word, which folds in the skim column. */
        private fun compactText(): String =
            when {
                skim -> if (isFolded) UNFOLD else FOLD
                else -> COMPACT
            }

        private fun compactTooltip(): String =
            when {
                skim -> if (isFolded) "Show this file's rows again (C)" else "Fold this file to its header (C); Shift+C folds every file"
                isCompact -> labels.expandTooltip
                else -> labels.compactTooltip
            }

        /** The 0-based row indices currently emphasized in this block after navigating to a link target. */
        internal fun highlightedRows(): Set<Int> = highlightedRows(block.path)

        /** The block's "..." menu: display switches, context picker, and remove action for added cards. */
        internal fun buildMenu(): JPopupMenu {
            val menu = JPopupMenu().apply { name = "${labels.id}-menu:${block.path}" }

            fun item(
                text: String,
                tooltip: String?,
                enabled: Boolean,
                action: () -> Unit,
            ) {
                menu.add(
                    JMenuItem(text).apply {
                        name = "${labels.id}-menu-item:$text"
                        toolTipText = tooltip
                        isEnabled = enabled
                        addActionListener { action() }
                    },
                )
            }
            item(if (isCompact) "Expand" else compactText(), compactTooltip(), canCompact()) {
                toggleCompact(this@BlockView)
            }
            item(if (showsSummary) "Hide Summary" else SUMMARY, summaryTooltip, hasSummary(block.path)) {
                toggleSummary(this@BlockView)
            }
            if (canReview(block.path)) {
                item(if (isViewed) "Mark Unviewed" else "Mark Viewed", viewedTooltip(), true) {
                    toggleViewed(this@BlockView)
                }
            }
            // The Chat tab scrolls away with a tall skim block's top; its sticky header keeps the chat in reach.
            if (chats != null && skim) {
                item(if (chatShown(block.path)) "Hide Chat" else "Chat", labels.chatTabTooltip, true) {
                    toggleChat(block.path)
                }
            }
            if (canLoadMoreLines()) {
                item("Load Remaining ${block.hiddenLines} Lines", "Show the remaining lines of this file", true) {
                    loadMoreLines(block.path)
                }
            }
            linkSitesPanels[block.path]?.let { panel ->
                item("${panel.sites.title}…", "Jump to one of the listed declarations in this file", true) {
                    showLinkSitesPopup(this@BlockView, panel.sites)
                }
            }
            if (onContext != null) {
                item("Context…", "Explore this file in other views", true) {
                    onContext.invoke(block, null, RelativePoint(this, Point(width - 10, metrics.headerHeight / 2)))
                }
            } else {
                openOnCanvas?.let { open ->
                    item("Open on Canvas", "Explore this file as source cards on a canvas session", true) { open(block.path) }
                }
            }
            onRemoveBlock?.takeIf { linkHost?.isAddedCard(block.path) == true }?.let { remove ->
                item("Remove from Wall", "Remove this added file from the wall", true) {
                    remove(block.path)
                }
            }
            return menu
        }

        private fun showMenu(at: Point) {
            buildMenu().show(this, at.x, at.y)
        }

        /** Ensures [summaryPane] and its inline wrapper match the current zoom and summary visibility. */
        internal fun syncSummary() {
            val activeRich = paintsSummary && !isFolded && richSummaryAvailable()
            if (!activeRich) {
                inlineSummaryHolder?.takeIf { it.parent === this }?.let(::remove)
                if (!showsSummary || block.path !in activeSummaryPaths) {
                    summaryPane = null
                    inlineSummaryHolder = null
                    appliedSummaryPane = null
                    appliedSummaryZoom = Double.NaN
                    invalidateSummaryHeight()
                }
                return
            }
            val created = summaryPane == null
            val pane =
                summaryPane ?: LinkedTextPane(project!!, textScope!!)
                    .apply {
                        name = "${labels.id}-summary:${block.path}"
                        navigator = textNavigator(block.path, fromChat = false)
                        onRendered = { onSummaryRendered() }
                        addMouseListener(
                            object : MouseAdapter() {
                                override fun mousePressed(e: MouseEvent) {
                                    if (SwingUtilities.isLeftMouseButton(e)) {
                                        if (!skim) stopAnimation()
                                        surface.requestFocusInWindow()
                                        activate(this@BlockView)
                                    } else if (SwingUtilities.isMiddleMouseButton(e)) {
                                        this@BlockView.dispatchEvent(SwingUtilities.convertMouseEvent(this@apply, e, this@BlockView))
                                    }
                                    if (e.isPopupTrigger && !e.isConsumed) {
                                        surface.requestFocusInWindow()
                                        activate(this@BlockView)
                                        onContext?.invoke(block, null, RelativePoint(e))
                                        e.consume()
                                    }
                                }

                                override fun mouseReleased(e: MouseEvent) {
                                    if (SwingUtilities.isMiddleMouseButton(e)) {
                                        this@BlockView.dispatchEvent(SwingUtilities.convertMouseEvent(this@apply, e, this@BlockView))
                                    }
                                    if (e.isPopupTrigger && !e.isConsumed) {
                                        surface.requestFocusInWindow()
                                        activate(this@BlockView)
                                        onContext?.invoke(block, null, RelativePoint(e))
                                        e.consume()
                                    }
                                }

                                override fun mouseClicked(e: MouseEvent) {
                                    if (!skim && !e.isConsumed && SwingUtilities.isLeftMouseButton(e) && e.clickCount == 1) {
                                        focusOnClick(block.path)
                                    }
                                }
                            },
                        )
                        addMouseMotionListener(
                            object : MouseAdapter() {
                                override fun mouseDragged(e: MouseEvent) {
                                    if (SwingUtilities.isMiddleMouseButton(e)) {
                                        this@BlockView.dispatchEvent(SwingUtilities.convertMouseEvent(this@apply, e, this@BlockView))
                                    }
                                }
                            },
                        )
                        addMouseWheelListener { e ->
                            e.consume()
                            this@BlockView.dispatchEvent(SwingUtilities.convertMouseEvent(this@apply, e, this@BlockView))
                        }
                    }.also { summaryPane = it }
            updateSummaryPaneAppearance(pane)
            val nextMarkdown = summary.orEmpty()
            val markdownChanged = created || pane.markdown != nextMarkdown
            pane.markdown = nextMarkdown
            if (markdownChanged) invalidateSummaryHeight()
            val holder = inlineSummaryHolder ?: InlineSummaryHolder().also { inlineSummaryHolder = it }
            if (pane.parent !== holder) {
                holder.removeAll()
                holder.add(pane)
            }
            if (holder.parent !== this) add(holder)
            if (width > 0 && height > 0) doLayout()
        }

        private fun updateSummaryPaneAppearance(pane: LinkedTextPane) {
            if (pane === appliedSummaryPane && zoom == appliedSummaryZoom) return
            val base = UIUtil.getLabelFont()
            val targetFont = base.deriveFont(base.size2D * zoom.toFloat())
            if (pane.font != targetFont) pane.font = targetFont
            val pad = (metrics.padding * zoom).roundToInt().coerceAtLeast(1)
            val insets = pane.insets
            if (insets.top != pad || insets.left != pad || insets.bottom != pad || insets.right != pad) {
                pane.border = pixelBorder(pad, pad, pad, pad)
            }
            appliedSummaryPane = pane
            appliedSummaryZoom = zoom
            invalidateSummaryHeight()
        }

        private fun onSummaryRendered() {
            invalidateSummaryHeight()
            // The rendered text sets how much room the summary takes, so the block's height, and the layout, follow it.
            blockResized(this)
            surface.revalidate()
            surface.repaint()
        }

        private fun measureSummaryPaneLogicalHeight(): Int {
            val pane = summaryPane ?: return summaryRows().size * metrics.lineHeight + metrics.padding
            updateSummaryPaneAppearance(pane)
            val docLength = pane.document.length
            if (docLength <= 0) return summaryRows().size * metrics.lineHeight + metrics.padding
            if (cachedSummaryLogicalHeight >= 0 &&
                cachedSummaryPane === pane &&
                cachedSummaryRevision == summaryRevision &&
                cachedSummaryDocLength == docLength &&
                cachedSummaryBlockWidth == blockWidth &&
                cachedSummaryZoom == zoom
            ) {
                return cachedSummaryLogicalHeight
            }
            val targetW = ((blockWidth * zoom).roundToInt() - 2).coerceAtLeast(JBUI.scale(40))
            val root = pane.ui?.getRootView(pane)
            if (root != null) {
                val insets = pane.insets
                val innerW = (targetW - insets.left - insets.right).coerceAtLeast(1).toFloat()
                root.setSize(innerW, Int.MAX_VALUE.toFloat())
                val pxHeight = ceil(root.getPreferredSpan(View.Y_AXIS).toDouble()).toInt() + insets.top + insets.bottom
                val logicalH = ceil(pxHeight / zoom).toInt().coerceAtLeast(metrics.lineHeight + 2 * metrics.padding)
                // Restore RootView to the exact height doLayout() will allocate so painting does not see Int.MAX_VALUE
                // and re-trigger FlowView layout -> preferenceChanged -> revalidate() in an infinite loop.
                val bandInnerH = ((logicalH * zoom).roundToInt().coerceAtLeast(1) - insets.top - insets.bottom).coerceAtLeast(1).toFloat()
                root.setSize(innerW, bandInnerH)
                cachedSummaryPane = pane
                cachedSummaryRevision = summaryRevision
                cachedSummaryDocLength = docLength
                cachedSummaryBlockWidth = blockWidth
                cachedSummaryZoom = zoom
                cachedSummaryLogicalHeight = logicalH
                return logicalH
            }
            return summaryRows().size * metrics.lineHeight + metrics.padding
        }

        override fun doLayout() {
            if (width <= 2 || height <= 2) return
            val z = zoom
            if (paintsSummary && inlineSummaryHolder?.parent === this) {
                val holder = inlineSummaryHolder!!
                val pane = summaryPane!!
                updateSummaryPaneAppearance(pane)
                // The summary stays under the header while the rows scroll, unless it is too tall and scrolls away with them.
                val topPx = summaryTop(pinsSummary)
                val bandH = minOf((measureSummaryPaneLogicalHeight() * z).roundToInt(), (lead * z).roundToInt())
                val bounds = Rectangle(1, topPx, (width - 2).coerceAtLeast(1), bandH)
                if (holder.bounds != bounds) holder.bounds = bounds
                holder.doLayout()
            }
        }

        override fun paintChildren(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                val clipTop = stickyTop + (metrics.headerHeight * zoom).roundToInt()
                g2.clipRect(1, clipTop, (width - 2).coerceAtLeast(0), (height - clipTop - 1).coerceAtLeast(0))
                applyOpacity(g2, summaryMotion.alpha(block.path))
                super.paintChildren(g2)
            } finally {
                g2.dispose()
            }
        }

        /** Hosts the inline [LinkedTextPane] summary above the rows while deferring sticky-header hits to [BlockView]. */
        private inner class InlineSummaryHolder : JComponent() {
            init {
                layout = null
                isOpaque = false
            }

            override fun doLayout() {
                val pane = summaryPane ?: return
                val w = width.coerceAtLeast(1)
                val h = (measureSummaryPaneLogicalHeight() * zoom).roundToInt().coerceAtLeast(1)
                if (pane.x != 0 || pane.y != 0 || pane.width != w || pane.height != h) {
                    pane.setBounds(0, 0, w, h)
                }
            }

            override fun contains(
                x: Int,
                y: Int,
            ): Boolean {
                val clipTop = stickyTop + (metrics.headerHeight * zoom).roundToInt()
                if (summaryMotion.moving(block.path) || this.y + y < clipTop) return false
                return super.contains(x, y)
            }

            override fun paintComponent(g: Graphics) {
                g.color = ColorUtil.mix(UIUtil.getListBackground(), JBUI.CurrentTheme.Link.Foreground.ENABLED, 0.07)
                g.fillRect(0, 0, width, height)
            }
        }

        /** The summary wrapped to the rows this block's width holds. */
        private fun summaryRows(): List<String> =
            wallWrap(
                summary ?: if (writingSummary) labels.summarizing else "",
                (blockWidth - 2 * metrics.padding) / metrics.charWidth.coerceAtLeast(1),
            )

        override fun getToolTipText(event: MouseEvent): String? =
            when (headerControlAt(event.point)) {
                WallHeaderControl.Kind.COMPACT -> compactTooltip()
                WallHeaderControl.Kind.SUMMARY -> summaryTooltip
                WallHeaderControl.Kind.VIEWED -> viewedTooltip()
                WallHeaderControl.Kind.MENU -> "More actions"
                null -> if (onMoreLines(event.point)) "Load the remaining ${block.hiddenLines} lines of this file" else null
            }

        override fun getPreferredSize() = logical.let { Dimension((it.width * zoom).roundToInt(), (it.height * zoom).roundToInt()) }

        override fun contains(
            x: Int,
            y: Int,
        ): Boolean = !cardMotion.moving(block.path) && super.contains(x, y)

        override fun paint(g: Graphics) {
            val alpha = cardMotion.alpha(block.path)
            if (alpha <= 0.0) return
            if (alpha >= 1.0) {
                super.paint(g)
                return
            }
            val faded = g.create() as Graphics2D
            try {
                applyOpacity(faded, alpha)
                super.paint(faded)
            } finally {
                faded.dispose()
            }
        }

        /** The row at [y] (painted, at the current zoom), or null on the header and padding. */
        internal fun lineAt(y: Int): WallLine? {
            if (isFolded) return null
            // The rows the sticky header and a pinned summary cover are not under the pointer; they are.
            if (y < rowsTop(pinsSummary)) return null
            return wallRowAt(y / zoom, offset - lead, metrics)?.let(block.lines::getOrNull)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            val z = zoom
            val arc = (JBUI.scale(8) * z).roundToInt().coerceAtLeast(2)
            try {
                UISettings.setupAntialiasing(g2)
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                // Zoomed text keeps its advance in proportion, so rows stay as wide as the block was sized for.
                if (z != 1.0) g2.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
                val scheme = scheme()
                val background = scheme.defaultBackground
                val muted = UIUtil.getContextHelpForeground()
                g2.color = background
                g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                g2.color = ColorUtil.withAlpha(JBColor.border(), 0.6)
                g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                g2.clipRect(1, 1, width - 2, height - 2)
                val text = textFont().let { it.deriveFont(it.size2D * z.toFloat()) }
                // Below a legible size rows are drawn as their shapes, which reads better in an overview and paints faster.
                val sketch = text.size2D < SKETCH_FONT_SIZE
                // The header stays put while a compact body scrolls beneath it, and sticks to the page's top in the skim column.
                val stick = stickyTop
                paintHeader(g2, scheme, muted, sketch, stick)
                val bodyTop = stick + headerHeightPx
                if (stick > 0) {
                    g2.color = ColorUtil.withAlpha(JBColor.border(), 0.6)
                    g2.drawLine(1, bodyTop - 1, width - 2, bodyTop - 1)
                }
                g2.clipRect(0, bodyTop, width, height - bodyTop)
                g2.font = text
                val ascent = g2.fontMetrics.ascent
                val pad = metrics.padding * z
                val lineHeight = metrics.lineHeight * z
                val inline = inlineSummary
                val pinned = pinsSummary
                if (inline.isNotEmpty() && inlineSummaryHolder?.parent !== this) {
                    val band = g2.create() as Graphics2D
                    try {
                        val bandTop = summaryTop(pinned)
                        band.clipRect(1, bandTop, width - 2, (lead * z).roundToInt())
                        applyOpacity(band, summaryMotion.alpha(block.path))
                        paintInlineSummary(band, inline, scheme, background, sketch, ascent, bandTop)
                    } finally {
                        band.dispose()
                    }
                }
                // A pinned summary stays in view: the rows scroll beneath it rather than over it.
                val rowsTop = rowsTop(pinned)
                if (pinned && rowsTop > bodyTop) {
                    if (offset > 0 || stick > 0) {
                        g2.color = ColorUtil.withAlpha(JBColor.border(), 0.6)
                        g2.drawLine(1, rowsTop - 1, width - 2, rowsTop - 1)
                    }
                    g2.clipRect(0, rowsTop, width, height - rowsTop)
                }
                val top = (metrics.headerHeight + metrics.padding + lead - offset) * z

                fun rowTop(index: Int) = (top + index * lineHeight).roundToInt()
                val clip = g2.clipBounds ?: Rectangle(0, 0, width, height)
                val from = floor((clip.y - top) / lineHeight).toInt().coerceAtLeast(0)
                val to = (ceil((clip.y + clip.height - top) / lineHeight).toInt() + 1).coerceAtMost(block.lines.size)
                val bodyTransform = g2.transform
                val horizontal = horizontalScrolls[block.path] ?: 0
                g2.translate(-horizontal * z, 0.0)
                val spans = rowSpans(block)
                val added = tint(scheme, DiffColors.DIFF_INSERTED, ADDED, background)
                val removed = tint(scheme, DiffColors.DIFF_DELETED, REMOVED, background)
                val highlighted = highlightedRows(block.path)
                val focusColor = JBUI.CurrentTheme.Focus.focusColor()
                for (index in from until to) {
                    val line = block.lines[index]
                    val y = rowTop(index)
                    val next = rowTop(index + 1)
                    val rowX = (horizontal * z).roundToInt() + 1
                    when (line.kind) {
                        WallLine.Kind.ADDED -> added
                        WallLine.Kind.REMOVED -> removed
                        else -> null
                    }?.let {
                        g2.color = it
                        g2.fillRect(rowX, y, width - 2, next - y)
                    }
                    if (index in highlighted) {
                        g2.color = ColorUtil.withAlpha(focusColor, 0.14)
                        g2.fillRect(rowX, y, width - 2, next - y)
                        g2.color = focusColor
                        val barW = (JBUI.scale(3) * z).roundToInt().coerceAtLeast(2)
                        g2.fillRect(rowX, y, barW, next - y)
                    }
                    val baseline = (top + index * lineHeight + ascent).toFloat()
                    if (line.kind == WallLine.Kind.SOURCE) {
                        // A source row has no marker: its number, right-aligned in the gutter, comes before its text.
                        val indent = pad + (gutter - 1) * metrics.charWidth * z
                        if (!sketch) {
                            g2.color = ColorUtil.withAlpha(muted, 0.8)
                            g2.drawString(
                                line.new
                                    ?.toString()
                                    .orEmpty()
                                    .padStart(gutter - 1),
                                pad.toFloat(),
                                baseline,
                            )
                        }
                        g2.color = scheme.defaultForeground
                        if (sketch) {
                            sketch(g2, " " + line.text, indent, y, next - y)
                        } else {
                            drawRow(g2, line.text, (indent + metrics.charWidth * z).toFloat(), baseline, spans?.getOrNull(index))
                        }
                        continue
                    }
                    g2.color =
                        when (line.kind) {
                            WallLine.Kind.HUNK, WallLine.Kind.NOTE -> muted
                            else -> scheme.defaultForeground
                        }
                    if (sketch) {
                        sketch(g2, line.text, pad, y, next - y)
                    } else {
                        drawRow(g2, line.text, pad.toFloat(), baseline, spans?.getOrNull(index))
                    }
                }
                val canExpand = canLoadMoreLines()
                val footer =
                    when {
                        block.lines.isEmpty() -> labels.emptyBlock
                        canExpand -> labels.hiddenSkimLines(block.hiddenLines)
                        block.hiddenLines > 0 -> labels.hiddenLines(block.hiddenLines)
                        else -> null
                    }
                if (footer != null && !sketch) {
                    g2.color = if (canExpand) JBUI.CurrentTheme.Link.Foreground.ENABLED else muted
                    g2.drawString(footer, pad.toFloat(), (top + block.lines.size * lineHeight + ascent).toFloat())
                }
                g2.transform = bodyTransform
                cap?.let { paintScrollIndicator(g2, it, rowsTop, muted) }
                paintHorizontalScrollIndicator(g2, horizontal, muted)
            } finally {
                g2.dispose()
            }
            if (active && surface.isFocusOwner) paintFocus(g, arc)
        }

        /** The summary [rows], painted as text where the rich summary is not available, on a quiet band from [topPx] above the block's rows. */
        private fun paintInlineSummary(
            g2: Graphics2D,
            rows: List<String>,
            scheme: EditorColorsScheme,
            background: Color,
            sketch: Boolean,
            ascent: Int,
            topPx: Int,
        ) {
            val z = zoom
            val pad = metrics.padding * z
            val lineHeight = metrics.lineHeight * z
            val top = topPx.toDouble()
            g2.color = ColorUtil.mix(background, JBUI.CurrentTheme.Link.Foreground.ENABLED, 0.07)
            g2.fillRect(1, top.roundToInt(), width - 2, (rows.size * lineHeight + pad / 2).roundToInt())
            g2.color = scheme.defaultForeground
            val first = top + pad / 2
            val clip = g2.clipBounds ?: Rectangle(0, 0, width, height)
            val from = floor((clip.y - first) / lineHeight).toInt().coerceAtLeast(0)
            val to = (ceil((clip.y + clip.height - first) / lineHeight).toInt() + 1).coerceAtMost(rows.size)
            for (index in from until to) {
                val y = (first + index * lineHeight).roundToInt()
                if (sketch) {
                    sketch(g2, " " + rows[index], pad, y, (first + (index + 1) * lineHeight).roundToInt() - y)
                } else {
                    g2.drawString(rows[index], pad.toFloat(), (first + index * lineHeight + ascent).toFloat())
                }
            }
        }

        /** Fonts in the bold and italic styles of the last row font, which every row of a paint shares. */
        private var styled: Pair<Font, MutableMap<Int, Font>>? = null

        /**
         * [text] in the current font and colour, with its syntax [spans] in their own colours and styles. Each piece advances by
         * its width in the plain font, so columns stay where the plain row has them.
         */
        private fun drawRow(
            g2: Graphics2D,
            text: String,
            x: Float,
            baseline: Float,
            spans: List<WallSpan>?,
        ) {
            if (spans == null) {
                g2.drawString(text, x, baseline)
                return
            }
            val base = g2.font
            val color = g2.color
            val fonts = styled?.takeIf { it.first == base }?.second ?: mutableMapOf<Int, Font>().also { styled = base to it }
            val context = g2.fontRenderContext
            var at = x
            for ((piece, style) in wallSegments(text, spans)) {
                g2.font = style?.fontStyle?.takeIf { it != Font.PLAIN }?.let { fonts.getOrPut(it) { base.deriveFont(it) } } ?: base
                g2.color = style?.color ?: color
                g2.drawString(piece, at, baseline)
                at += base.getStringBounds(piece, context).width.toFloat()
            }
            g2.font = base
            g2.color = color
        }

        /** A thin, quiet thumb at the right edge showing which part of a compact body is in view. */
        private fun paintScrollIndicator(
            g2: Graphics2D,
            cap: Int,
            bodyTop: Int,
            muted: Color,
        ) {
            val inset = (metrics.padding * zoom).roundToInt().coerceAtLeast(1)
            val track = height - bodyTop - 2 * inset
            val body = contentHeight - metrics.headerHeight
            if (track <= 0 || body <= 0) return
            val thumb =
                (track.toDouble() * (cap - metrics.headerHeight) / body).roundToInt().coerceIn(
                    JBUI.scale(8).coerceAtMost(track),
                    track,
                )
            val y = bodyTop + inset + ((track - thumb).toDouble() * offset / (contentHeight - cap)).roundToInt()
            val thickness = JBUI.scale(3)
            g2.color = ColorUtil.withAlpha(muted, 0.35)
            g2.fillRoundRect(width - thickness - JBUI.scale(2), y, thickness, thumb, thickness, thickness)
        }

        private fun paintHorizontalScrollIndicator(
            g2: Graphics2D,
            offset: Int,
            muted: Color,
        ) {
            val max = maxHorizontalScroll
            if (max == 0) return
            val inset = (metrics.padding * zoom).roundToInt().coerceAtLeast(1)
            val track = width - 2 * inset
            if (track <= 0) return
            val thumb = (track.toDouble() * blockWidth / (blockWidth + max)).roundToInt().coerceIn(1, track)
            val x = inset + ((track - thumb).toDouble() * offset / max).roundToInt()
            val thickness = JBUI.scale(3)
            g2.color = ColorUtil.withAlpha(muted, 0.35)
            g2.fillRoundRect(x, height - thickness - JBUI.scale(2), thumb, thickness, thickness, thickness)
        }

        /** A thin focus-coloured outline in place of the border. */
        private fun paintFocus(
            g: Graphics,
            arc: Int,
        ) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val stroke = JBUIScale.scale(1.5f)
                g2.color = JBUI.CurrentTheme.Focus.focusColor()
                g2.stroke = BasicStroke(stroke)
                g2.draw(RoundRectangle2D.Float(stroke / 2, stroke / 2, width - stroke, height - stroke, arc.toFloat(), arc.toFloat()))
            } finally {
                g2.dispose()
            }
        }

        /** [text]'s shape as a soft bar from its indent to its end, for zooms too small to read. */
        private fun sketch(
            g2: Graphics2D,
            text: String,
            pad: Double,
            y: Int,
            height: Int,
        ) {
            val indent = text.drop(1).takeWhile { it == ' ' }.length + 1
            val length = text.trimEnd().length - indent
            if (length <= 0) return
            val char = metrics.charWidth * zoom
            val x = (pad + indent * char).roundToInt()
            val color = g2.color
            g2.color = ColorUtil.withAlpha(color, 0.35)
            g2.fillRect(
                x,
                y + height / 4,
                (length * char).roundToInt().coerceAtMost(width - x).coerceAtLeast(1),
                (height / 2).coerceAtLeast(1),
            )
            g2.color = color
        }

        /** The path with its folder muted, then the block's stats and the Compact and Summary switches, in a smaller editor font. */
        private fun paintHeader(
            g2: Graphics2D,
            scheme: EditorColorsScheme,
            muted: Color,
            sketch: Boolean,
            top: Int,
        ) {
            val z = zoom
            val headerHeight = metrics.headerHeight * z
            val title = block.title
            val layout = if (sketch) null else headerLayout(top, g2.fontRenderContext)
            if (layout == null) {
                g2.color = scheme.defaultForeground
                sketch(
                    g2,
                    " " + title,
                    metrics.padding * z - metrics.charWidth * z,
                    top + (headerHeight / 4).roundToInt(),
                    (
                        headerHeight /
                            2
                    ).roundToInt(),
                )
                return
            }
            val split = title.lastIndexOf('/') + 1
            val titleFont = headerFont().let { it.deriveFont(it.size2D * z.toFloat()) }
            g2.font = titleFont
            val fm = g2.fontMetrics
            val baseline = (top + (headerHeight - fm.height) / 2 + fm.ascent + JBUI.scale(1) * z).toFloat()
            g2.color = muted
            g2.drawString(title.substring(0, split), layout.folderX, baseline)
            // A folded or viewed file reads as set aside.
            g2.color = if (isFolded || isViewed) muted else scheme.defaultForeground
            g2.drawString(title.substring(split), layout.nameX, baseline)
            layout.statsX?.let {
                g2.color = ColorUtil.withAlpha(muted, 0.8)
                g2.drawString(block.stats, it, baseline)
            }
            g2.font = cardHeaderControlFont().let { it.deriveFont(it.size2D * z.toFloat()) }
            val link = JBUI.CurrentTheme.Link.Foreground.ENABLED
            val quiet = ColorUtil.withAlpha(muted, 0.7)
            for (control in layout.controls) {
                val on =
                    when (control.kind) {
                        WallHeaderControl.Kind.COMPACT -> isCompact || isFolded
                        WallHeaderControl.Kind.SUMMARY -> showsSummary
                        WallHeaderControl.Kind.VIEWED -> isViewed
                        WallHeaderControl.Kind.MENU -> false
                    }
                g2.color = if (on) link else quiet
                g2.drawString(control.text, control.textX, baseline)
            }
            // The skim column says where the file sits in it, so a long read keeps its bearings.
            if (skim) {
                g2.font = titleFont.deriveFont(titleFont.size2D * CARD_HEADER_QUIET_SCALE)
                val small = g2.fontMetrics
                val place = "${views.indexOf(this@BlockView) + 1} / ${views.size}"
                val placeX = layout.right - small.stringWidth(place) - small.charWidth(' ') * 2
                if (placeX >= layout.end) {
                    g2.color = quiet
                    g2.drawString(place, placeX, baseline)
                }
            }
        }
    }

    /**
     * Inline continuation card placed on the surface after the loaded blocks when more files remain unloaded.
     */
    internal inner class MoreView : JComponent() {
        init {
            name = "${labels.id}-more"
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(
                object : MouseAdapter() {
                    override fun mouseClicked(e: MouseEvent) {
                        if (SwingUtilities.isLeftMouseButton(e)) loadMore()
                    }
                },
            )
            addMouseWheelListener { e ->
                e.consume()
                surface.dispatchEvent(SwingUtilities.convertMouseEvent(this, e, surface))
            }
            ToolTipManager.sharedInstance().registerComponent(this)
        }

        override fun getToolTipText(event: MouseEvent): String? =
            remainingFilesCount.takeIf { it > 0 }?.let { rem ->
                "${wallMoreCardTitle(listedShownCount, allPaths.size)} — ${wallLoadMoreAction(rem, loadChunk)}"
            }

        fun logicalSize(): Dimension {
            val m = views.firstOrNull()?.metrics ?: metrics()
            val width = views.firstOrNull()?.blockWidth ?: (60 * m.charWidth + 2 * m.padding)
            val height = m.headerHeight + m.lineHeight + 2 * m.padding
            return Dimension(width, height)
        }

        override fun getPreferredSize(): Dimension =
            logicalSize().let { Dimension((it.width * zoom).roundToInt(), (it.height * zoom).roundToInt()) }

        override fun paintComponent(g: Graphics) {
            val rem = remainingFilesCount
            if (rem <= 0) return
            val g2 = g.create() as Graphics2D
            val z = zoom
            val arc = (JBUI.scale(8) * z).roundToInt().coerceAtLeast(2)
            try {
                UISettings.setupAntialiasing(g2)
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                if (z != 1.0) g2.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
                val scheme = scheme()
                val m = views.firstOrNull()?.metrics ?: metrics()
                g2.color = scheme.defaultBackground
                g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                val strokeW = (JBUI.scale(1) * z).toFloat().coerceAtLeast(1f)
                val dash = (JBUI.scale(4) * z).toFloat().coerceAtLeast(2f)
                g2.color = ColorUtil.withAlpha(JBColor.border(), 0.8)
                g2.stroke = BasicStroke(strokeW, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(dash, dash), 0f)
                g2.draw(RoundRectangle2D.Float(strokeW / 2f, strokeW / 2f, width - strokeW, height - strokeW, arc.toFloat(), arc.toFloat()))

                val text = textFont().let { it.deriveFont(it.size2D * z.toFloat()) }
                val pad = m.padding * z
                val headerHeight = m.headerHeight * z
                if (text.size2D < SKETCH_FONT_SIZE) {
                    g2.color = ColorUtil.withAlpha(JBUI.CurrentTheme.Link.Foreground.ENABLED, 0.5)
                    val h = (headerHeight / 2).roundToInt().coerceAtLeast(1)
                    g2.fillRect(
                        pad.roundToInt(),
                        (headerHeight / 4).roundToInt(),
                        ((width - 2 * pad) * 0.6).roundToInt().coerceAtLeast(1),
                        h,
                    )
                    return
                }
                val hFont = headerFont().let { it.deriveFont(it.size2D * z.toFloat()) }
                g2.font = hFont
                val fm = g2.fontMetrics
                val title = wallMoreCardTitle(listedShownCount, allPaths.size)
                val titleY = ((headerHeight - fm.height) / 2 + fm.ascent + JBUI.scale(1) * z).toFloat()
                g2.color = UIUtil.getContextHelpForeground()
                g2.drawString(title, pad.toFloat(), titleY)

                g2.font = hFont
                val action = wallLoadMoreAction(rem, loadChunk)
                val actionY = (headerHeight + m.padding * z + fm.ascent).toFloat()
                g2.color = JBUI.CurrentTheme.Link.Foreground.ENABLED
                g2.drawString(action, pad.toFloat(), actionY)
            } finally {
                g2.dispose()
            }
        }
    }

    /**
     * The tab on [view]'s right edge that folds and unfolds the file's chat window. It reads "Chat" upright at legible zooms,
     * marks a file that has a conversation with a dot, and takes the link colour while its window is open.
     */
    internal inner class ChatTab(
        private val view: BlockView,
    ) : JToggleButton() {
        private val path = view.block.path

        init {
            name = "${labels.id}-chat-tab:$path"
            getAccessibleContext().accessibleName = InsightBundle.message("wall.chat.file.accessible.name", path)
            getAccessibleContext().accessibleDescription = labels.chatTabTooltip
            isSelected = chatShown(path)
            isBorderPainted = false
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            keyboardReachable()
            addActionListener {
                activate(view)
                toggleChat(path)
            }
            ToolTipManager.sharedInstance().registerComponent(this)
        }

        override fun getToolTipText(event: MouseEvent): String =
            if (chatShown(path)) {
                "Fold the chat about this file"
            } else {
                labels.chatTabTooltip +
                    if (chats?.hasConversation(path) == true) " (has earlier chats)" else ""
            }

        override fun contains(
            x: Int,
            y: Int,
        ): Boolean = !cardMotion.moving(path) && super.contains(x, y)

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                applyOpacity(g2, cardMotion.alpha(path))
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                UISettings.setupAntialiasing(g2)
                val open = chatShown(path)
                val link = JBUI.CurrentTheme.Link.Foreground.ENABLED
                val background = scheme().defaultBackground
                val arc = (JBUI.scale(8) * zoom).roundToInt().coerceAtLeast(2)
                // Squared off on the left, where it meets the block, and rounded on the right.
                val shape =
                    java.awt.geom.Area(
                        RoundRectangle2D.Float(-arc.toFloat(), 0f, width + arc - 1f, height - 1f, arc.toFloat(), arc.toFloat()),
                    )
                g2.color = if (open) ColorUtil.mix(background, link, 0.18) else background
                g2.fill(shape)
                g2.color = if (open) ColorUtil.withAlpha(link, 0.7) else ColorUtil.withAlpha(JBColor.border(), 0.6)
                g2.draw(shape)
                paintFocusRing(g2, this, arc = 4)
                val muted = UIUtil.getContextHelpForeground()
                val talked = chats?.hasConversation(path) == true
                val font = headerFont().let { it.deriveFont(it.size2D * 0.85f * zoom.toFloat()) }
                if (font.size2D < MIN_TAB_FONT_SIZE) {
                    // Too small to read: a dot marks a file that has a chat.
                    if (talked || open) {
                        g2.color = link
                        val d = (width / 2).coerceAtLeast(2)
                        g2.fillOval((width - d) / 2, (height - d) / 2, d, d)
                    }
                    return
                }
                g2.font = font
                val fm = g2.fontMetrics
                val label = "Chat"
                val dot = if (talked && !open) (JBUI.scale(5) * zoom).roundToInt().coerceIn(2, (width - 2).coerceAtLeast(2)) else 0
                if (dot > 0) {
                    g2.color = if (chats!!.busy(path)) muted else link
                    g2.fillOval((width - dot) / 2, (JBUI.scale(4) * zoom).roundToInt(), dot, dot)
                }
                g2.color = if (open) link else muted
                // Read top to bottom, as side tabs are: turned a quarter clockwise, glyphs rise to the right of the baseline.
                g2.translate((width - fm.ascent + fm.descent) / 2.0, (height - fm.stringWidth(label) + dot) / 2.0)
                g2.rotate(Math.PI / 2)
                g2.drawString(label, 0f, 0f)
            } finally {
                g2.dispose()
            }
        }
    }

    private companion object {
        const val HEADER_CONTROL_FONT_SCALE = 1.38f
        const val CARD_HEADER_SCALE = 0.92f
        const val CARD_HEADER_QUIET_SCALE = 0.9f
        const val CARD_HEADER_CONTROL_SCALE = CARD_HEADER_QUIET_SCALE * 1.2f
        val CHAT_TAB_WIDTH = JBUI.scale(18)
        val CHAT_TAB_HEIGHT = JBUI.scale(60)
        const val MIN_TAB_FONT_SIZE = 7f
        const val CANVAS_CHAT_HIDE = "Hide chat"
        val ADDED = JBColor(0xDDF5E3, 0x2D4535)
        val REMOVED = JBColor(0xF9DEDE, 0x4D3134)
        const val KEY_ZOOM = 1.25
        const val WHEEL_ZOOM = 1.1
        const val ANIMATION_MS = 180.0
        const val HIGHLIGHT_MS = 2_500
        const val SKETCH_FONT_SIZE = 4.5f
        const val WHEEL_ROWS = 3
        const val COMPACT = "Compact"
        const val FOLD = "Fold"
        const val UNFOLD = "Unfold"
        const val SUMMARY = "Summary"
        const val VIEWED = "Viewed"
        const val MENU = "..."

        fun headerControlFont(): Font = JBFont.small().let { it.deriveFont(it.size2D * HEADER_CONTROL_FONT_SCALE) }

        fun applyOpacity(
            g: Graphics2D,
            opacity: Double,
        ) {
            if (opacity >= 1.0) return
            val inherited = (g.composite as? AlphaComposite)?.alpha ?: 1f
            g.composite = AlphaComposite.SrcOver.derive(inherited * opacity.toFloat())
        }

        /** The scheme's diff colour softened toward the background, so dozens of tinted blocks stay calm. */
        fun tint(
            scheme: EditorColorsScheme,
            key: TextAttributesKey,
            fallback: Color,
            background: Color,
        ): Color = ColorUtil.mix(background, scheme.getAttributes(key)?.backgroundColor ?: fallback, 0.7)
    }
}

/**
 * A thin vertical rule before a header control that shows and hides with it, so the controls read as separate buttons.
 */
private class HeaderDivider(
    control: JComponent,
) : JComponent() {
    init {
        isVisible = control.isVisible
        control.addComponentListener(
            object : ComponentAdapter() {
                override fun componentShown(e: ComponentEvent) {
                    isVisible = true
                }

                override fun componentHidden(e: ComponentEvent) {
                    isVisible = false
                }
            },
        )
    }

    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(1), JBUI.scale(16))

    override fun paintComponent(g: Graphics) {
        g.color = JBColor.border()
        g.fillRect(0, 0, width, height)
    }
}
