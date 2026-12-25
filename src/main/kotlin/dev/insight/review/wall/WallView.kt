package dev.insight.review.wall

import com.intellij.ide.ui.UISettings
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColorUtil
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.insight.linkedtext.LinkedTextNavigator
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolLinkNavigator
import dev.insight.review.FileSummaries
import dev.insight.review.WallBlock
import dev.insight.review.WallLine
import dev.insight.review.WallScope
import dev.insight.review.ui.AtomRowTransitions
import dev.insight.review.ui.ReviewWorkspace
import dev.insight.settings.PreferenceKeys
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.CardChrome
import dev.insight.ui.UiMotion
import dev.insight.ui.accessibleAs
import dev.insight.ui.firstFocus
import dev.insight.ui.installContextKeys
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.labelListCellRenderer
import dev.insight.ui.paintFocusRing
import dev.insight.ui.uiCoroutineScope
import dev.insight.ui.useCtrlTabTraversal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import org.jetbrains.annotations.TestOnly
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.KeyboardFocusManager
import java.awt.Point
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
import java.awt.geom.RoundRectangle2D
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.ChangeListener
import javax.swing.text.JTextComponent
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

    private val host: Host = Host()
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
            font = WallPaint.headerControlFont()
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
    private val allLink = ActionLink(labels.showAll) { showAll() }.apply { font = WallPaint.headerControlFont() }

    /** Opens the host's context picker over every file open on the wall; there only when the host sets [onContextAll]. */
    internal var onContextAll: ((RelativePoint) -> Unit)? = null
        set(value) {
            field = value
            contextLink.isVisible = value != null
        }
    private val contextLink: ActionLink =
        ActionLink("Context") { onContextAll?.invoke(RelativePoint.getSouthWestOf(contextLink)) }.apply {
            name = "${labels.id}-context"
            font = WallPaint.headerControlFont()
            toolTipText = "Pick a scope over every file open on the wall: summarize, chat, open elsewhere or use Git"
            isVisible = false
        }

    /** Unfolds the wall's own chat about all its files; there only with [chats]. */
    private val canvasChatLink =
        ActionLink(labels.canvasChatLink) { toggleCanvasChat() }.apply {
            name = "${labels.id}-canvas-chat-link"
            font = WallPaint.headerControlFont()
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
            font = WallPaint.headerControlFont()
            toolTipText = modeLinkTooltip()
        }

    /** Filters the wall to unviewed files when [review] is available. */
    internal var showOnlyUnviewed: Boolean = false
        private set
    private val unviewedLink =
        ActionLink(unviewedLinkText()) { setShowOnlyUnviewed(!showOnlyUnviewed) }.apply {
            name = "${labels.id}-unviewed"
            font = WallPaint.headerControlFont()
            toolTipText = unviewedLinkTooltip()
            isVisible = review != null
        }

    /** Marks every reviewable file on the wall viewed, or unviewed when all are already viewed. */
    private val markAllViewedLink =
        ActionLink("Mark all viewed") { toggleAllViewed() }.apply {
            name = "${labels.id}-mark-all-viewed"
            font = WallPaint.headerControlFont()
            toolTipText = "Mark all files on this wall as viewed"
            isVisible = false
        }

    /** Shows the summary of every file that has one above its rows, or hides them again; never asks for new summaries. */
    private val summariesLink =
        ActionLink("Summaries") { toggleAllSummaries() }.apply {
            name = "${labels.id}-summaries"
            font = WallPaint.headerControlFont()
            isVisible = false
        }

    /** Loads the next chunk of files when a large wall is chunked. */
    private val loadMoreLink =
        ActionLink("") { loadMore() }.apply {
            name = "${labels.id}-load-more"
            font = WallPaint.headerControlFont()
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
                add(WallHeaderDivider(control))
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
    private var views: List<WallBlockView> = emptyList()
    private var moreView: WallMoreView? = null
    private var morePosition: Point? = null
    internal val totalFilesCount: Int get() = allPaths.size
    internal val remainingFilesCount: Int get() = (allPaths.size - listedShownCount).coerceAtLeast(0)

    /** Card width locked once blocks are arranged so newly added wider cards never overlap existing columns. */
    private var lockedCardWidth: Int? = null

    /** Keep the overview's slots during filtering, until another layout operation needs to reflow it. */
    private var filteredCardWidth: Int? = null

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
    private val activeBlock: WallBlockView? get() = views.firstOrNull { it.active }
    private val focusedBlock: WallBlockView? get() = if (overview != null) activeBlock else null

    /** The first Tab focuses the initially active block before navigation advances. */
    private var firstStep = true

    /** The zoom and view position from before card focus, restored by Escape. */
    private var overview: Pair<Double, Point>? = null
    private var clickZoom: Timer? = null
    private var animation: Timer? = null
    private var onAnimationDone: (() -> Unit)? = null
    private var watched: JScrollPane? = null
    private val navigation: WallNavigation = WallNavigation(host)

    /** The chats and link lists laid over the cards. */
    private val overlays: WallOverlays =
        WallOverlays(host) { open -> canvasChatLink.text = if (open) CANVAS_CHAT_HIDE else labels.canvasChatLink }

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
            if (overlays.canvasChatShown()) {
                overlays.placeCanvasChat()
                overlays.canvasChatWindow()?.repaint()
            }
            val prevActive = activePath
            if (mode == WallMode.SKIM) {
                overlays.placeFileChats()
                followScroll()
                // Pinned summaries follow their sticky headers down the page.
                views.forEach { if (it.paintsSummary && !it.visibleRect.isEmpty) it.doLayout() }
            }
            overlays.placeLinkSites()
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
    internal val blocks: List<WallBlockView> get() = views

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

    private fun toggleViewed(view: WallBlockView) {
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
            navigation.reset()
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
            overlays.reset()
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
        overlays.refreshLinks()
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
    private fun arrangeBeforeJoin(): () -> Unit {
        if (mode != WallMode.CARDS || arranged || views.isEmpty()) return {}
        ensureLayout()
        val previousLockedWidth = lockedCardWidth
        val previousFilteredWidth = filteredCardWidth
        arranged = true
        lockedCardWidth = views.first().blockWidth
        filteredCardWidth = null
        return {
            arranged = false
            lockedCardWidth = previousLockedWidth
            filteredCardWidth = previousFilteredWidth
        }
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
            overlays.openFileChats.mapNotNull { chatPath ->
                val owner = views.firstOrNull { it.block.path == chatPath } ?: return@mapNotNull null
                val at = positions[chatPath] ?: return@mapNotNull null
                val chatWidthLogical = ((WallChatTab.WIDTH * zoom + overlays.effectiveFileChatWidth(chatPath)) / zoom).roundToInt()
                val chatHeightLogical =
                    (
                        overlays.effectiveFileChatHeight(
                            chatPath,
                            (owner.logical.height * zoom).roundToInt(),
                        ) / zoom
                    ).roundToInt()
                WallRect(at.x + owner.logical.width, at.y, chatWidthLogical, chatHeightLogical)
            }
        val sourceRect =
            navigation.pendingAnchorPath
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
            val more = moreView ?: WallMoreView(host).also { moreView = it }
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
    private fun buildViews(reuse: Boolean = false) = keepFocusWithin(surface) { replaceViews(reuse) }

    private fun replaceViews(reuse: Boolean) {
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
                    ?: WallBlockView(host, block, width, metrics)
            }
        val attached = views.toMutableSet<JComponent>()
        attached += overlays.sync { previous[it.block.path] === it }
        if (reuse) surface.components.filterNot { it in attached || it === moreView }.forEach(surface::remove)
        attached.filter { it.parent !== surface }.forEach(surface::add)
        syncMoreViewAttachment()
        overlays.raiseOverlays()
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
        overlays.modeChanged()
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
    private fun skimTop(view: WallBlockView): Int {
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
    private fun toggleFold(view: WallBlockView) {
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
                    compareBy<WallBlockView> { it.block.path != activePath }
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

    /** Measures at 100%. */
    private fun metrics(): WallMetrics {
        val text = surface.getFontMetrics(WallPaint.textFont())
        val header = surface.getFontMetrics(WallPaint.headerFont())
        val headerControls = surface.getFontMetrics(WallPaint.cardHeaderControlFont())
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

    private fun rect(view: WallBlockView): WallRect {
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
        val tab = if (chats != null) WallChatTab.WIDTH else 0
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
    private fun toggleCompact(view: WallBlockView) {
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
    private fun blockResized(view: WallBlockView) {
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
    private fun toggleSummary(view: WallBlockView) {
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
                val (targetZoom, pos) = cardFocus(view, viewport)
                val rect = rect(view)
                val offset = surfaceOffset(viewport)
                if (rowTarget != null && !view.isCompact && rect.height * targetZoom > viewport.height) {
                    val rowCenterY =
                        offset.y + (
                            rect.y + view.metrics.headerHeight + view.metrics.padding + view.summaryHeight +
                                rowTarget.rowIndex * view.metrics.lineHeight + view.metrics.lineHeight / 2.0
                        ) * targetZoom
                    val minY = (offset.y + rect.y * targetZoom - gap).roundToInt().coerceAtLeast(0)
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

    /** Context-aware link navigator for summaries and chats on this wall. */
    internal fun textNavigator(
        sourcePath: String?,
        fromChat: Boolean = false,
    ): LinkedTextNavigator = navigation.textNavigator(sourcePath, fromChat)

    /** Follows a link to [rawPath] at 1-based [lines], as [WallNavigation.followLink] does. */
    internal fun followLink(
        sourcePath: String?,
        rawPath: String,
        absolutePath: String?,
        lines: IntRange?,
    ) = navigation.followLink(sourcePath, rawPath, absolutePath, lines)

    /** The list of link sites over card [path], when it has one. */
    internal fun linkSitesPanel(path: String): WallLinkSitesPanel? = overlays.linkSitesPanel(path)

    /** Unfolds the wall's own chat about all its files, or folds it. */
    internal fun toggleCanvasChat() = overlays.toggleCanvasChat()

    /** Unfolds [path]'s chat window beside its block, or folds it. */
    internal fun toggleChat(path: String) = overlays.toggleChat(path)

    /** Whether [path]'s chat window is unfolded. */
    internal fun chatShown(path: String): Boolean = overlays.chatShown(path)

    /** [path]'s chat window, while it is unfolded, was toggled last or holds unsent text. */
    internal fun chatWindow(path: String): WallChatPanel? = overlays.chatWindow(path)

    override fun dispose() {
        disposed = true
        navigation.reset()
        ownedScope?.cancel()
        highlights?.clear()
        stopAnimation()
        contentTimer.stop()
        stopHighlightTimer()
        overlays.dispose()
        surface.removeAll()
        watch(null)
    }

    private fun activate(view: WallBlockView) {
        val previous = activeBlock
        activePath = view.block.path
        if (summaryState.openedPaths.size > WALL_ACTIVE_SUMMARY_LIMIT) reconcileActiveSummaries()
        surface.setComponentZOrder(view, 0)
        // Open overlays stay in front of blocks.
        if (mode == WallMode.SKIM || overlays.anyOpen) overlays.raiseOverlays()
        previous?.repaint()
        view.repaint()
        overlays.linkSitesPanel(view.block.path)?.repaint()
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
        view: WallBlockView,
        viewport: JViewport,
    ) {
        val (target, position) = cardFocus(view, viewport)
        zoomTouched = true
        animate(target, position)
    }

    /** The zoom and view position for reading [view] in the part of [viewport] beside the canvas chat. */
    private fun cardFocus(
        view: WallBlockView,
        viewport: JViewport,
    ): Pair<Double, Point> {
        val rect = rect(view)
        val margin = gap
        val width = focusWidth(viewport)
        val target =
            wallFocusZoom(
                rect.width,
                width,
                zoom,
                margin,
                blockHeight = rect.height.takeIf { view.block.path !in expanded },
                viewportHeight = viewport.height,
            )
        val offset = surfaceOffset(viewport)
        return target to wallFocusPosition(rect, target, offset.x, offset.y, width, viewport.height, margin)
    }

    /** The width of [viewport] left of the open canvas chat, or all of it when the chat leaves too little room for a card. */
    private fun focusWidth(viewport: JViewport): Int {
        val chatWidth = overlays.effectiveCanvasChatWidth()
        return if (overlays.canvasChatShown() && viewport.width > chatWidth + JBUI.scale(300)) {
            viewport.width - chatWidth - JBUI.scale(16)
        } else {
            viewport.width
        }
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
            firstFocus { this }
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
                        val delta = (e.preciseWheelRotation * WallBlockView.WHEEL_ROWS * focused.metrics.lineHeight).roundToInt()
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
                overlays.placeChat(view)
            }
            moreView?.let { more ->
                val at = morePosition ?: Point(gap, gap)
                val size = more.preferredSize
                more.setBounds((at.x * zoom).roundToInt(), (at.y * zoom).roundToInt(), size.width, size.height)
            }
            if (mode == WallMode.SKIM) overlays.placeFileChats()
            overlays.placeCanvasChat()
            overlays.placeLinkSites()
        }

        override fun getPreferredSize(): Dimension {
            ensureLayout()
            if (views.isEmpty()) return Dimension(gap, gap)
            val extent = wallExtent(extentRects(), gap)
            return overlays.grow(Dimension((extent.width * zoom).roundToInt(), (extent.height * zoom).roundToInt()))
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

    /** The wall as its parts see it. */
    private inner class Host :
        WallOverlayHost,
        WallNavigationHost,
        WallBlockHost {
        override val labels: WallLabels get() = this@WallView.labels
        override val chats: WallChats? get() = this@WallView.chats
        override val surface: JComponent get() = this@WallView.surface
        override val mode: WallMode get() = this@WallView.mode
        override val zoom: Double get() = this@WallView.zoom
        override val views: List<WallBlockView> get() = this@WallView.views
        override val activePath: String? get() = this@WallView.activePath
        override val cardMotion: AtomRowTransitions get() = this@WallView.cardMotion
        override val loadChunk: Int get() = this@WallView.loadChunk
        override val totalFilesCount: Int get() = this@WallView.totalFilesCount
        override val shownFilesCount: Int get() = listedShownCount
        override val remainingFilesCount: Int get() = this@WallView.remainingFilesCount

        override fun metrics(): WallMetrics = this@WallView.metrics()

        override fun activate(view: WallBlockView) = this@WallView.activate(view)

        override fun loadMore() {
            this@WallView.loadMore()
        }

        override val compact: Map<String, Int> get() = this@WallView.compact
        override val folded: Set<String> get() = this@WallView.folded
        override val scrolls: MutableMap<String, Int> get() = this@WallView.scrolls
        override val horizontalScrolls: MutableMap<String, Int> get() = this@WallView.horizontalScrolls
        override val summaryState: WallSummaryState get() = this@WallView.summaryState
        override val summaryMotion: AtomRowTransitions get() = this@WallView.summaryMotion
        override val activeSummaryPaths: Set<String> get() = this@WallView.activeSummaryPaths
        override val viewportHeight: Int? get() = viewport()?.height
        override val onContext: ((WallBlock, WallLine?, RelativePoint) -> Unit)? get() = this@WallView.onContext
        override val openOnCanvas: ((String) -> Unit)? get() = this@WallView.openOnCanvas
        override val onRemoveBlock: ((String) -> Unit)? get() = this@WallView.onRemoveBlock

        override fun compactCap(metrics: WallMetrics): Int? = this@WallView.compactCap(metrics)

        override fun hasSummary(path: String): Boolean = this@WallView.hasSummary(path)

        override fun canReview(path: String): Boolean = this@WallView.canReview(path)

        override fun isViewed(path: String): Boolean = this@WallView.isViewed(path)

        override fun highlightedRows(path: String): Set<Int> = this@WallView.highlightedRows(path)

        override fun rowSpans(block: WallBlock): List<List<WallSpan>?>? = this@WallView.rowSpans(block)

        override fun openLine(
            path: String,
            line: WallLine?,
        ) = this@WallView.openLine(path, line)

        override fun toggleCompact(view: WallBlockView) = this@WallView.toggleCompact(view)

        override fun toggleSummary(view: WallBlockView) = this@WallView.toggleSummary(view)

        override fun toggleViewed(view: WallBlockView) = this@WallView.toggleViewed(view)

        override fun loadMoreLines(path: String) {
            this@WallView.loadMoreLines(path)
        }

        override fun blockMoved(
            view: WallBlockView,
            at: Point,
        ) {
            val path = view.block.path
            positions[path] = at
            layoutRects[path] = layoutRects[path]?.copy(x = at.x, y = at.y)
                ?: WallRect(at.x, at.y, view.logical.width, view.logical.height)
            // A moved block is the reader's layout; a later viewport size must not repack it.
            arranged = true
        }

        override fun blockResized(view: WallBlockView) = this@WallView.blockResized(view)

        override fun stopAnimation() = this@WallView.stopAnimation()

        override fun focusOnClick(path: String) = this@WallView.focusOnClick(path)

        override fun panOn(
            target: JComponent,
            accepts: (MouseEvent) -> Boolean,
        ): MouseAdapter = Pan(target, accepts)

        override fun linkSitesPanel(path: String): WallLinkSitesPanel? = overlays.linkSitesPanel(path)

        override fun placeLinkSites() = overlays.placeLinkSites()

        override fun showLinkSitesPopup(
            view: WallBlockView,
            sites: WallLinkSites,
        ) = overlays.showLinkSitesPopup(view, sites)

        override val gap: Int get() = this@WallView.gap

        override fun position(path: String): Point? = positions[path]

        override fun textNavigator(
            sourcePath: String?,
            fromChat: Boolean,
        ): LinkedTextNavigator = this@WallView.textNavigator(sourcePath, fromChat)

        override fun followLink(
            path: String,
            lines: IntRange,
        ) = this@WallView.followLink(path, path, null, lines)

        override fun chooseLinkSite(
            sites: WallLinkSites,
            point: RelativePoint,
            onChosen: (WallLinkSite) -> Unit,
        ) = this@WallView.chooseLinkSite(sites, point, onChosen)

        override val project: Project? get() = this@WallView.project
        override val textScope: CoroutineScope? get() = this@WallView.textScope
        override val linkHost: WallLinkHost? get() = this@WallView.linkHost
        override val allPaths: List<String> get() = this@WallView.allPaths

        override fun arrangeBeforeJoin(): () -> Unit = this@WallView.arrangeBeforeJoin()

        override fun ensurePathLoaded(path: String): Boolean = this@WallView.ensurePathLoaded(path)

        override fun revealBlock(
            path: String,
            rowTarget: WallRowTarget?,
            focusSurface: Boolean,
        ) = this@WallView.revealBlock(path, rowTarget, focusSurface)

        override fun showLinkSites(
            sites: WallLinkSites,
            at: RelativePoint?,
        ) = overlays.showLinkSites(sites, offerPopupIfHidden = true, popupAnchor = at)

        override fun chooseDeclaration(
            name: String,
            candidates: List<SymbolCandidate>,
            point: RelativePoint,
            onChosen: (SymbolCandidate) -> Unit,
        ) = this@WallView.chooseDeclaration(name, candidates, point, onChosen)

        override fun whenSettled(action: () -> Unit) {
            if (animation != null) onAnimationDone = action else action()
        }

        override fun chatShown(path: String): Boolean = this@WallView.chatShown(path)

        override fun toggleChat(path: String) = this@WallView.toggleChat(path)
    }

    private companion object {
        const val CANVAS_CHAT_HIDE = "Hide chat"
        const val KEY_ZOOM = 1.25
        const val WHEEL_ZOOM = 1.1
        const val ANIMATION_MS = 180.0
        const val HIGHLIGHT_MS = 2_500
    }
}
