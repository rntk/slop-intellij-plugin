package dev.insight.diff.walk.ui

import com.intellij.ide.ui.UISettings
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.canvas.CanvasMotion
import dev.insight.canvas.CanvasPlacement
import dev.insight.diff.diffsWallHighlighter
import dev.insight.diff.walk.HunkStatus
import dev.insight.diff.walk.WalkHunk
import dev.insight.diff.walk.WalkLink
import dev.insight.diff.walk.WalkViewedMarks
import dev.insight.diff.walk.Walkthrough
import dev.insight.diff.walk.readingOrder
import dev.insight.linkedtext.openReportFile
import dev.insight.model.ReviewFile
import dev.insight.review.FileSummaries
import dev.insight.review.WallLine
import dev.insight.review.wall.WallHighlights
import dev.insight.review.wall.WallMode
import dev.insight.review.wall.wallFocusZoom
import dev.insight.settings.PreferenceKeys
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.accessibleAs
import dev.insight.ui.firstFocus
import dev.insight.ui.installContextKeys
import dev.insight.ui.itemAnnouncement
import dev.insight.ui.paintFocusRing
import dev.insight.ui.uiCoroutineScope
import dev.insight.ui.useCtrlTabTraversal
import kotlinx.coroutines.cancel
import java.awt.Color
import java.awt.Cursor
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.Point2D
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.Timer
import javax.swing.ToolTipManager
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** What the walkthrough canvas asks its page to do. */
internal class WalkCanvasActions(
    /** Opens the native diff of [hunk]'s file, at [line] when a row was double-clicked. */
    val openDiff: (hunk: WalkHunk, line: WallLine?) -> Unit = { _, _ -> },
    /** The focused card changed, so the trail and the list follow it. */
    val focusChanged: (cardId: String?) -> Unit = {},
    /** Cards were added or removed, so "not on the canvas" lists change. */
    val boardChanged: () -> Unit = {},
    val zoomChanged: (Double) -> Unit = {},
    val showContext: ((WalkHunk, WallLine?, RelativePoint) -> Unit)? = null,
    /** Shows Context for an arrow: its [target] hunk's change, with the [source] hunk's file as a further candidate. */
    val showEdgeContext: ((target: WalkHunk, source: WalkHunk, RelativePoint) -> Unit)? = null,
    /** Opens or folds the chat about a hunk card; null paints no chat chip. */
    val toggleChat: ((hunkId: String) -> Unit)? = null,
    /** How a hunk card's chat chip shows its chats. */
    val chatMark: (hunkId: String) -> WalkChatMark = { WalkChatMark() },
    /** Requests a file summary when the file has none; true when it is being written. */
    val summarize: ((path: String) -> Boolean)? = null,
    /** Whether a summary can be requested for [path]. */
    val canSummarize: ((path: String) -> Boolean)? = null,
    /** A card's summary visibility or available summaries changed. */
    val summaryChanged: () -> Unit = {},
    /** The review's viewed marks; null shows no viewed controls. */
    val viewed: WalkViewedMarks? = null,
    /** The canvas changed which changes it shows, as when a link leads to a change the filter hid. */
    val filterChanged: (WalkViewedFilter) -> Unit = {},
    val modeChanged: (WallMode) -> Unit = {},
    /** Folds the step list away or shows it again. */
    val toggleSteps: () -> Unit = {},
)

/** A hunk card's chats as its chip shows them: [open] beside the canvas, [started] with a question, or [busy] answering. */
internal data class WalkChatMark(
    val open: Boolean = false,
    val started: Boolean = false,
    val busy: Boolean = false,
)

/** Names the walkthrough in the preferences it saves. */
internal const val WALKTHROUGH_PREFERENCES_ID = "walkthrough"

/**
 * The walkthrough's canvas: diff hunks as cards with their link groups as chips, a step's note above its root, and arrows
 * labelled with the relation between open cards. The canvas is unbounded: dragging empty space, or Alt+dragging
 * anywhere, pans it; Ctrl/Cmd+wheel zooms. Moves it makes for the reader glide. A click or Tab focuses a card: the view zooms to
 * it and scrolling moves its rows, until Escape. As a skim column it shows every change whole, in the steps' order. Cards are
 * painted, not components, so hundreds stay cheap; their rows reuse the Diffs wall's parsing and syntax colours.
 */
internal class WalkCanvas(
    private val project: Project?,
    private val actions: WalkCanvasActions = WalkCanvasActions(),
    highlight: Boolean = project != null,
) : AccessibleCanvas(),
    Disposable {
    var walkthrough: Walkthrough = Walkthrough(emptyList())
        private set
    private var files: Map<String, ReviewFile> = emptyMap()
    private var reviewPaths = emptyList<String>()
    private val rows = HashMap<String, Pair<WalkHunk, WalkHunkRows>>()
    private val noteLinks =
        project?.let {
            WalkNoteLinks(it, this) { stepId ->
                resizeCards(listOf(walkNoteId(stepId)))
                repaint()
            }
        }
    private var summaries: FileSummaries = FileSummaries()
    private val openedSummaries = HashSet<String>()
    private val summaryLinks =
        project?.let {
            WalkNoteLinks(it, this) { path ->
                resizeCards(openedSummaries.filter { walkthrough.hunk(it)?.path == path })
                repaint()
            }
        }
    private val highlightScope = if (highlight && ApplicationManager.getApplication() != null) uiCoroutineScope(project) else null
    private val highlights = highlightScope?.let { WallHighlights<String>(it) { repaint() } }
    private val highlighter = diffsWallHighlighter(project) { path -> files[path] }

    /** The cards the reader opened, kept while the skim column shows. */
    internal val cardBoard: WalkBoard = newBoard(WallMode.CARDS)

    /** Every change shown, in one column. */
    private val skimBoard: WalkBoard = newBoard(WallMode.SKIM)
    internal var mode = WallMode.CARDS
        private set
    private val skimming: Boolean get() = mode == WallMode.SKIM

    /** The cards of the current [mode]. */
    internal val board: WalkBoard get() = boardOf(mode)

    private fun boardOf(mode: WallMode) = if (mode == WallMode.SKIM) skimBoard else cardBoard

    private fun newBoard(mode: WallMode) =
        WalkBoard(
            { measureHunk(it, mode) },
            { measureNote(it, mode) },
            WalkSpacing(JBUI.scale(140), JBUI.scale(20), JBUI.scale(14), JBUI.scale(72), JBUI.scale(40), JBUI.scale(40)),
        )

    /** Which changes the canvas shows, by their viewed marks. */
    internal var viewedFilter = WalkViewedFilter.ALL
        private set

    /** Cards shown with all their rows instead of scrolling inside. */
    private val expanded = HashSet<String>()

    /** Cards the skim column shows as their header alone. */
    private val folded = HashSet<String>()

    /** The first row each capped card shows, and how far each card's code is scrolled sideways. */
    private val firstRows = HashMap<String, Int>()
    private val sides = HashMap<String, Int>()

    /** Set once the reader asks for every summary, so cards opened later show theirs too. */
    private var summariesWanted = false

    /** The view width and zoom the skim column was last stacked for. */
    private var stackedFor: Pair<Int, Double>? = null

    /** Where the cards were left when the skim column took over. */
    private var cardsView: Triple<Double, Double, Double>? = null

    /** The next Tab focuses the current card before it moves on. */
    private var firstStep = true
    private var clickZoom: Timer? = null

    /** What is left of wheel turns too small for a row. */
    private var wheelRest = 0.0

    /** Where links in text about the canvas, such as its chats, lead. */
    internal val linkNavigation: WalkLinkNavigation =
        WalkLinkNavigation(
            { board },
            walkthrough = { walkthrough },
            files = { files.values.toList() },
            reviewPaths = { reviewPaths },
            openHunk = ::openHunk,
            openFile = { path, absolutePath, lines, column ->
                project?.let { openReportFile(it, path, lines, column, absolutePath) }
            },
        )

    /** What part of the canvas is in view. */
    private val camera =
        WalkCamera(
            viewport = { size },
            isShowing = ::isShowing,
            moved = {
                if (isShowing) frames.start()
                repaint()
            },
            zoomChanged = { actions.zoomChanged(it) },
        )
    internal val zoom: Double get() = camera.zoom

    /** The canvas point at the viewport's top left. */
    internal val cameraX: Double get() = camera.x
    internal val cameraY: Double get() = camera.y

    /** Whether the reader is reading one card, whose rows take the scroll keys and the wheel. */
    internal val focusing: Boolean get() = camera.focusing && !skimming
    private val cardMotion = CanvasMotion()
    private val animatedCards = HashSet<String>()
    private val frames = Timer(1000 / 60) { frame() }.apply { isCoalesce = true }
    private val hits = WalkHits()
    private var hover: WalkHit? = null
    private var pan: Pan? = null
    private var pendingReveal: String? = null
    private var metricsCache: WalkCardMetrics? = null
    private var skimMetricsCache: WalkCardMetrics? = null
    private var codeFont = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scale(12))
    private var uiFont: Font = UIUtil.getLabelFont()
    private var smallFont: Font = uiFont

    private val hunkSources =
        WalkHunkSources(
            layout = { hunk, place -> hunkLayout(hunk, place, mode) },
            chatMark = actions.chatMark.takeIf { actions.toggleChat != null },
            summaryChip = { cardId, path ->
                if (hasSummary(path)) WalkSummaryChip(summaries.isPending(path), showsSummary(cardId)) else null
            },
            rowSpans = { hunk, rows -> highlights?.rowSpans(hunk.id, rows.block) },
            side = { id -> sides[id] ?: 0 },
        )

    private class Pan(
        val start: Point,
        val cameraX: Double,
        val cameraY: Double,
    ) {
        var moved = false
    }

    private fun metrics(mode: WallMode = this.mode): WalkCardMetrics {
        fun build(width: Int?) =
            WalkCardMetrics(
                code = getFontMetrics(codeFont),
                ui = getFontMetrics(uiFont),
                bold = getFontMetrics(uiFont.deriveFont(Font.BOLD)),
                small = getFontMetrics(smallFont),
                cardWidth = width,
            )
        val cards = metricsCache ?: build(null).also { metricsCache = it }
        if (mode == WallMode.CARDS) return cards
        // The column fills the view, but never gets too narrow to read when zoomed in.
        val width =
            if (width <= 0) {
                cards.width
            } else {
                ((width - 2 * MARGIN) / zoom).toInt().coerceAtLeast(cards.gutter + 40 * cards.char + 2 * cards.pad)
            }
        return skimMetricsCache?.takeIf { it.width == width } ?: build(width).also { skimMetricsCache = it }
    }

    init {
        isOpaque = true
        isFocusable = true
        firstFocus { this }
        useCtrlTabTraversal()
        name = "walkthrough-canvas"
        accessibleAs("Walkthrough canvas", "No walkthrough shown")
        addFocusListener(
            object : java.awt.event.FocusAdapter() {
                override fun focusGained(e: java.awt.event.FocusEvent) = repaint()

                override fun focusLost(e: java.awt.event.FocusEvent) = repaint()
            },
        )
        loadFonts()
        ToolTipManager.sharedInstance().registerComponent(this)
        val mouse =
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = pressed(e)

                override fun mouseDragged(e: MouseEvent) = dragged(e)

                override fun mouseReleased(e: MouseEvent) = released(e)

                override fun mouseClicked(e: MouseEvent) = clicked(e)

                override fun mouseMoved(e: MouseEvent) = moved(e)

                override fun mouseExited(e: MouseEvent) {
                    if (hover != null) {
                        hover = null
                        repaint()
                    }
                }

                override fun mouseWheelMoved(e: MouseWheelEvent) = wheel(e)
            }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        addMouseWheelListener(mouse)
        addComponentListener(
            object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) {
                    pendingReveal?.let {
                        pendingReveal = null
                        reveal(it, glide = false)
                        return
                    }
                    if (focusing) board.focused?.let { reveal(it, glide = false) }
                }
            },
        )
        WalkKeys(commands()).install(this)
        installContextKeys(this, ::focusedCardBounds, ::showFocusedContext, ::showFocusedContext)
        mode = loadMode()
    }

    override fun updateUI() {
        super.updateUI()
        loadFonts()
        metricsCache = null
        skimMetricsCache = null
        highlights?.clear()
        resizeAllCards() // JComponent's constructor doesn't call updateUI, so the board exists
        repaint()
    }

    override fun addNotify() {
        super.addNotify()
        noteLinks?.watch()
        summaryLinks?.watch()
    }

    override fun removeNotify() {
        noteLinks?.unwatch()
        summaryLinks?.unwatch()
        super.removeNotify()
    }

    private fun loadFonts() {
        codeFont =
            try {
                EditorColorsManager.getInstance().globalScheme.let { it.getFont(EditorFontType.PLAIN).deriveFont(it.editorFontSize2D) }
            } catch (e: Exception) {
                Font(Font.MONOSPACED, Font.PLAIN, JBUI.scale(12))
            }
        uiFont = UIUtil.getLabelFont()
        smallFont = uiFont.deriveFont(uiFont.size2D * 0.9f)
    }

    /**
     * Shows [walkthrough] of [files] in place: cards, pan and zoom stay; chips and arrows follow its links. A card whose hunk
     * left the walkthrough, or whose patch changed, is removed.
     */
    fun show(
        walkthrough: Walkthrough,
        files: List<ReviewFile>,
    ) {
        this.walkthrough = walkthrough
        this.files = files.associateBy { it.path }
        reviewPaths = files.flatMap { listOfNotNull(it.path, it.previousPath) }.distinct()
        val hunks = walkthrough.hunks.associateBy { it.id }
        val stale = rows.filter { (id, cached) -> hunks[id]?.patch != cached.first.patch }.keys
        stale.forEach {
            rows.remove(it)
            highlights?.remove(it)
            firstRows.remove(it)
            sides.remove(it)
            expanded.remove(it)
            folded.remove(it)
        }
        val before = cardBoard.cards.size
        cardBoard.retain(hunks.keys - stale, walkthrough.steps.mapTo(HashSet()) { it.id })
        cardBoard.showLinks(walkthrough.links)
        openedSummaries.retainAll { id -> walkthrough.hunk(id)?.path?.let(summaries::covers) == true }
        stackedFor = null
        if (skimming) restack()
        updateNoteLinks()
        updateSummaryLinks()
        animatedCards.retainAll(cardBoard.cards.mapTo(HashSet()) { it.id })
        resizeAllCards() // a run can reword notes, and its notes and links can give cards captions
        if (cardBoard.cards.size != before) actions.boardChanged()
        actions.summaryChanged()
        accessibleContext.accessibleDescription =
            "${walkthrough.steps.size} steps and ${walkthrough.hunks.size} changed code blocks of ${files.size} files"
        repaint()
    }

    /** Removes every card the reader opened. */
    fun clear() {
        cardBoard.clear()
        camera.forgetFocus()
        firstStep = true
        openedSummaries.clear()
        updateNoteLinks()
        updateSummaryLinks()
        animatedCards.clear()
        cardMotion.clear()
        actions.boardChanged()
        actions.summaryChanged()
        actions.focusChanged(null)
        repaint()
    }

    /** Whether [path] has a file summary (or one being written) or can ask for one. */
    internal fun hasSummary(path: String): Boolean =
        summaries.covers(path) || (actions.summarize != null && (actions.canSummarize?.invoke(path) ?: true))

    /** Whether hunk card [cardId] is currently showing its file summary. */
    internal fun showsSummary(cardId: String): Boolean =
        cardId in openedSummaries && walkthrough.hunk(cardId)?.path?.let(summaries::covers) == true

    /** Shown hunk cards whose file has a summary or one being written; the skim column needs a file's only once. */
    internal fun summarizableCards(): List<String> {
        val hunks =
            shownCards().mapNotNull { card ->
                if (card.kind != WalkCard.Kind.HUNK) return@mapNotNull null
                walkthrough.hunk(card.ref)?.takeIf { summaries.covers(it.path) }
            }
        return (if (skimming) hunks.distinctBy { it.path } else hunks).map { it.id }
    }

    /** Whether every open hunk card whose file has a summary is currently showing it. */
    internal fun allSummariesShown(): Boolean = summarizableCards().let { it.isNotEmpty() && it.all(::showsSummary) }

    /** Updates available file summaries in place, resizing any open cards whose summary changed. */
    fun updateSummaries(incoming: FileSummaries) {
        if (summaries == incoming) return
        val previous = summaries
        summaries = incoming
        openedSummaries.retainAll { id -> walkthrough.hunk(id)?.path?.let(summaries::covers) == true }
        if (summariesWanted) {
            openedSummaries +=
                summarizableCards().filter { id -> walkthrough.hunk(id)?.path?.let(previous::covers) == false }
        }
        updateSummaryLinks()
        resizeHunkCards()
        actions.summaryChanged()
        repaint()
    }

    /** Toggles the file summary above [cardId]'s diff, requesting one if the file has none yet. */
    fun toggleSummary(cardId: String) {
        val hunk = walkthrough.hunk(cardId) ?: return
        val path = hunk.path
        if (openedSummaries.remove(cardId)) {
            updateSummaryLinks()
            resizeCards(listOf(cardId))
            actions.summaryChanged()
            repaint()
            return
        }
        if (!summaries.covers(path)) {
            if (actions.canSummarize?.invoke(path) == false || actions.summarize?.invoke(path) != true) return
        }
        openedSummaries += cardId
        updateSummaryLinks()
        resizeCards(listOf(cardId))
        actions.summaryChanged()
        repaint()
    }

    /** Shows every open card's available summary, or hides them all when every one is already shown. */
    fun toggleAllSummaries() {
        val cards = summarizableCards()
        if (cards.isEmpty()) return
        val show = !allSummariesShown()
        summariesWanted = show
        if (show) openedSummaries.addAll(cards) else openedSummaries.clear()
        updateSummaryLinks()
        resizeCards(cards)
        actions.summaryChanged()
        repaint()
    }

    private fun resizeAllCards() = resizeCards(cardBoard.cards.map { it.id })

    private fun resizeHunkCards() = resizeCards(cardBoard.cards.filter { it.kind == WalkCard.Kind.HUNK }.map { it.id })

    /** Measures [cardIds] again on the cards' board, and the whole column while that is shown. */
    private fun resizeCards(cardIds: Collection<String>) {
        stackedFor = null
        if (skimming) restack()
        val moved = cardBoard.resize(cardIds)
        if (moved.isNotEmpty()) {
            val now = System.nanoTime()
            val animate = isShowing && !skimming
            for (id in moved) {
                if (id in animatedCards) {
                    cardBoard.card(id)?.let { cardMotion.target(id, CanvasPlacement(it.rect.x, it.rect.y), now, animate) }
                }
            }
            if (animate) frames.start()
        }
    }

    // The skim column.

    /** Lays the column out again for the view's width, keeping the current card, or the one at the top, where it is on screen. */
    private fun restack() {
        if (!skimming) return
        val anchorId = skimBoard.focused ?: skimBoard.cards.firstOrNull { it.rect.bottom > cameraY }?.id
        val before = anchorId?.let(skimBoard::card)?.rect?.y
        stackedFor = width to zoom
        skimBoard.stack(
            walkthrough
                .readingOrder()
                .map { section -> section.copy(hunks = section.hunks.filter(::shows)) }
                .filter { it.hunks.isNotEmpty() },
        )
        val after = anchorId?.let(skimBoard::card)?.rect?.y
        if (width <= 0 || height <= 0) return
        camera.stop()
        placeSkim(cameraY + if (before != null && after != null) after - before else 0)
    }

    private fun skimX(): Double = -MARGIN / zoom

    /** [y] kept where the column fills the view. */
    private fun skimY(y: Double): Double {
        val margin = MARGIN / zoom
        val bottom = (skimBoard.bounds()?.bottom ?: 0) + margin
        return y.coerceIn(-margin, maxOf(-margin, bottom - height / zoom))
    }

    private fun placeSkim(y: Double) = camera.place(skimX(), skimY(y))

    /** Puts [card]'s top just under the view's. */
    private fun skimTo(
        card: WalkCard,
        glide: Boolean = true,
    ) {
        val y = skimY(card.rect.y - MARGIN / zoom)
        if (glide) camera.glideTo(skimX(), y) else camera.place(skimX(), y)
    }

    /** The card under the top of the column's view becomes the current one, which the keys act on. */
    private fun followScroll() {
        val top = cameraY + 2 * MARGIN / zoom
        val cards = skimBoard.cards
        focus((cards.lastOrNull { it.rect.y <= top } ?: cards.firstOrNull() ?: return).id)
    }

    /** Shows the cards the reader opened, or every change in one column. The current change stays current where both have it. */
    fun switchMode(next: WallMode) {
        if (next == mode) return
        val current = board.focused
        stopGlide()
        if (next == WallMode.SKIM) {
            cardsView = camera.leaveOverview() ?: Triple(cameraX, cameraY, zoom)
            mode = next
            camera.place(0.0, 0.0, 1.0)
            restack()
            val card = current?.let(skimBoard::card) ?: skimBoard.cards.firstOrNull()
            skimBoard.focused = card?.id
            card?.let { skimTo(it, glide = false) }
        } else {
            mode = next
            val (x, y, zoom) = cardsView ?: Triple(0.0, 0.0, 1.0)
            camera.place(x, y, zoom)
            if (current != null && current in cardBoard && current != cardBoard.focused) reveal(current, glide = false)
        }
        saveMode()
        firstStep = true
        updateNoteLinks()
        updateSummaryLinks()
        actions.modeChanged(mode)
        actions.zoomChanged(zoom)
        actions.summaryChanged()
        actions.focusChanged(board.focused)
        repaint()
    }

    private fun loadMode(): WallMode {
        if (ApplicationManager.getApplication() == null) return WallMode.CARDS
        val saved = PropertiesComponent.getInstance().getValue(PreferenceKeys.wallMode(WALKTHROUGH_PREFERENCES_ID))
        return WallMode.entries.firstOrNull { it.name == saved } ?: WallMode.CARDS
    }

    private fun saveMode() {
        if (ApplicationManager.getApplication() == null) return
        val key = PreferenceKeys.wallMode(WALKTHROUGH_PREFERENCES_ID)
        PropertiesComponent.getInstance().setValue(key, mode.name, WallMode.CARDS.name)
    }

    // Viewed marks.

    internal fun isViewed(hunkId: String): Boolean = walkthrough.hunk(hunkId)?.let { actions.viewed?.isViewed?.invoke(it) } == true

    /** Whether the filter lets hunk [hunkId] show. */
    private fun shows(hunkId: String): Boolean = viewedFilter == WalkViewedFilter.ALL || viewedFilter.matches(isViewed(hunkId))

    private fun shows(card: WalkCard): Boolean =
        when (card.kind) {
            WalkCard.Kind.HUNK -> shows(card.ref)
            WalkCard.Kind.NOTE -> walkthrough.step(card.ref)?.hunks?.any(::shows) != false
        }

    /** The cards of [board] the filter lets show, in its order. */
    internal fun shownCards(): List<WalkCard> = if (viewedFilter == WalkViewedFilter.ALL) board.cards else board.cards.filter(::shows)

    /** Shows only the changes [filter] matches; the other cards keep their places for when they are shown again. */
    fun showOnly(filter: WalkViewedFilter) {
        if (viewedFilter == filter) return
        viewedFilter = filter
        actions.filterChanged(filter)
        shownChanged()
    }

    /** The marks changed, here or in another view. */
    fun syncViewed() {
        if (viewedFilter != WalkViewedFilter.ALL) shownChanged() else repaint()
    }

    /** Follows a change of the shown cards; a current card that went leaves its place to the next one still shown. */
    private fun shownChanged() {
        val before = board.cards
        val current = board.focused
        if (skimming) restack()
        val shown = shownCards()
        val ids = shown.mapTo(HashSet()) { it.id }
        if (current != null && current !in ids) {
            val at = before.indexOfFirst { it.id == current }
            val next =
                (before.drop(at + 1).filter { it.kind == WalkCard.Kind.HUNK } + before.take(maxOf(at, 0)).asReversed())
                    .firstOrNull { it.id in ids }
            if (next != null && at >= 0) {
                reveal(next.id)
            } else {
                camera.forgetFocus()
                board.focused = null
                actions.focusChanged(null)
            }
        }
        updateNoteLinks()
        updateSummaryLinks()
        actions.summaryChanged()
        repaint()
    }

    /** Shows every change again when the filter hides all of [cardIds]. */
    private fun ensureShown(cardIds: List<String>) {
        if (viewedFilter == WalkViewedFilter.ALL || cardIds.isEmpty()) return
        val visible =
            cardIds.any { id -> if (walkthrough.hunk(id) != null) shows(id) else cardBoard.card(id)?.let(::shows) != false }
        if (!visible) showOnly(WalkViewedFilter.ALL)
    }

    /** Marks card [cardId]'s change viewed or not: every change of the step for a note, of the file with [wholeFile]. */
    fun toggleViewed(
        cardId: String,
        wholeFile: Boolean = false,
    ) {
        val marks = actions.viewed ?: return
        val hunk = walkthrough.hunk(cardId)
        if (hunk != null && wholeFile) {
            marks.setFiles(listOf(hunk.path), !walkthrough.hunksOf(hunk.path).all(marks.isViewed))
            return
        }
        val ids =
            if (hunk != null) {
                listOf(cardId)
            } else {
                board
                    .card(cardId)
                    ?.let { walkthrough.step(it.ref) }
                    ?.hunks
                    .orEmpty()
            }
        val hunks = ids.mapNotNull(walkthrough::hunk)
        if (hunks.isNotEmpty()) marks.setHunks(ids, !hunks.all(marks.isViewed))
    }

    // Rows.

    /** Shows card [cardId] whole or capped, and in the skim column as its header alone or whole. */
    fun toggleRows(cardId: String) {
        if (walkthrough.hunk(cardId) == null) return
        val set = if (skimming) folded else expanded
        if (!set.add(cardId)) set.remove(cardId)
        rowsChanged(listOf(cardId))
    }

    /** Folds or expands every card alike; when all are already, undoes it. */
    fun toggleAllRows() {
        val ids = board.cards.filter { it.kind == WalkCard.Kind.HUNK }.map { it.id }
        val set = if (skimming) folded else expanded
        if (set.containsAll(ids)) set.removeAll(ids.toSet()) else set.addAll(ids)
        rowsChanged(ids)
    }

    private fun rowsChanged(cardIds: List<String>) {
        resizeCards(cardIds)
        val current = board.focused?.let(board::card)
        if (skimming) {
            // A card folded while its header was stuck at the top leaves the reader at its header, not past it.
            if (current != null && current.rect.y < cameraY) skimTo(current, glide = false)
        } else if (focusing && current != null) {
            reveal(current.id)
        }
        repaint()
    }

    /** The longest side scroll of [hunk]'s card. */
    private fun maxSide(hunk: WalkHunk): Int {
        val m = metrics()
        return ((rowsOf(hunk).columns + 1) * m.char - (m.width - m.pad - m.gutter)).coerceAtLeast(0)
    }

    private fun scrollSide(
        hunk: WalkHunk,
        by: Int,
    ) {
        sides[hunk.id] = ((sides[hunk.id] ?: 0) + by).coerceIn(0, maxSide(hunk))
        repaint()
    }

    /** How many rows down [hunk]'s capped card can scroll; 0 when it shows them all. */
    private fun maxFirstRow(hunk: WalkHunk): Int = if (skimming || hunk.id in expanded) 0 else rowsOf(hunk).lastFirst(WALK_CARD_ROWS)

    private fun scrollRows(
        hunk: WalkHunk,
        by: Int,
    ) {
        firstRows[hunk.id] = ((firstRows[hunk.id] ?: 0) + by).coerceIn(0, maxFirstRow(hunk))
        repaint()
    }

    /** The first row card [cardId] shows; for tests. */
    internal fun firstRow(cardId: String): Int = firstRows[cardId] ?: 0

    /** The focused card's hunk, whose scrollable axes take the keys and the wheel. */
    private fun scrolledHunk(): WalkHunk? = board.focused?.takeIf { focusing || skimming }?.let(walkthrough::hunk)

    private fun updateSummaryLinks() {
        val sources =
            shownCards()
                .mapNotNull { card ->
                    if (card.kind != WalkCard.Kind.HUNK || !showsSummary(card.id)) return@mapNotNull null
                    val path = walkthrough.hunk(card.ref)?.path ?: return@mapNotNull null
                    val text = summaries.text(path) ?: return@mapNotNull null
                    path to WalkNoteSource(text, path)
                }.toMap()
        summaryLinks?.show(sources, reviewPaths)
    }

    fun openStep(stepId: String) {
        val step = walkthrough.step(stepId) ?: return
        open(step.hunks, note = walkNoteId(stepId)) { cardBoard.openStep(step) }
    }

    fun openHunk(hunkId: String) {
        if (walkthrough.hunk(hunkId) == null) return
        open(listOf(hunkId)) { cardBoard.openHunk(hunkId) }
    }

    /** Opens the hunks of a link group beside card [cardId]; the skim column has them all, so there it goes to one, asking which [at] a click. */
    fun openGroup(
        cardId: String,
        key: WalkGroupKey,
        at: Point? = null,
    ) {
        val group = walkthrough.linksOf(cardId).firstOrNull { it.key == key } ?: return
        if (skimming && at != null && group.hunkIds.size > 1) {
            chooseHunk(group.hunkIds, at)
            return
        }
        open(group.hunkIds) { cardBoard.openGroup(cardId, group) }
    }

    private fun chooseHunk(
        hunkIds: List<String>,
        at: Point,
    ) {
        val menu = JPopupMenu()
        hunkIds.mapNotNull(walkthrough::hunk).forEach { hunk ->
            val text = "${walkHunkName(hunk)} · ${walkHunkPlace(hunk)}" + if (isViewed(hunk.id)) " · viewed" else ""
            menu.add(JMenuItem(text).apply { addActionListener { openHunk(hunk.id) } })
        }
        menu.show(this, at.x, at.y)
    }

    /** Opens a batch of every link group of [cardId]. */
    fun openAllLinked(cardId: String) {
        if (skimming) return
        val groups = walkthrough.linksOf(cardId)
        open(groups.flatMap { it.hunkIds }) { allLinked(cardId) }
    }

    private fun allLinked(cardId: String): WalkOpen {
        val opens = walkthrough.linksOf(cardId).map { cardBoard.openGroup(cardId, it) }
        return WalkOpen(
            opens.firstNotNullOfOrNull {
                it.added.firstOrNull()
            } ?: opens.firstNotNullOfOrNull { it.reveal },
            opens.flatMap { it.added },
        )
    }

    /** Opens the picked [hunkIds] with what they are linked to, and shows the first. */
    fun openPick(hunkIds: List<String>) {
        val picked = hunkIds.filter { walkthrough.hunk(it) != null }
        if (picked.isEmpty()) return
        open(picked.take(1)) {
            val opens = picked.flatMap { listOf(cardBoard.openHunk(it), allLinked(it)) }
            WalkOpen(picked.first(), opens.flatMap { it.added })
        }
    }

    fun openStepHunks(stepId: String) {
        val step = walkthrough.step(stepId) ?: return
        open(step.hunks) {
            cardBoard.openStepHunks(step, linked = { id -> walkthrough.linksOf(step.rootHunk).firstOrNull { id in it.hunkIds }?.key })
        }
    }

    /** Leads from card [cardId] back to step [stepId]: its root beside the card, joined by an arrow, with its note. */
    fun openStepOf(
        cardId: String,
        stepId: String,
    ) {
        val step = walkthrough.step(stepId) ?: return
        open(step.hunks, note = walkNoteId(stepId)) {
            cardBoard.openStepOf(cardId, step, linked = walkthrough.linksOf(step.rootHunk).firstOrNull { cardId in it.hunkIds }?.key)
        }
    }

    /**
     * Brings [hunkIds] to the reader: opens their cards with [onCards], or scrolls the skim column to their step's [note] or
     * the first of them it has. A filter hiding every one of them is dropped.
     */
    private fun open(
        hunkIds: List<String>,
        note: String? = null,
        onCards: () -> WalkOpen,
    ) {
        ensureShown(hunkIds)
        if (skimming) {
            (listOfNotNull(note) + hunkIds).firstOrNull { it in skimBoard }?.let { reveal(it) }
        } else {
            apply(onCards(), note)
        }
    }

    /** Shows what [open] did, ending at its card to reveal, or at another one or the [note] when the filter hides that. */
    private fun apply(
        open: WalkOpen,
        note: String?,
    ) {
        val now = System.nanoTime()
        open.added.forEach { id ->
            val card = board.card(id) ?: return@forEach
            animatedCards += id
            cardMotion.target(id, CanvasPlacement(card.rect.x, card.rect.y), now, animate = isShowing)
        }
        if (open.added.isNotEmpty()) {
            resizeHunkCards() // a root joined to its step's note may caption its note in that step
            board.showLinks(walkthrough.links)
            updateNoteLinks()
            updateSummaryLinks()
            if (isShowing) frames.start()
            actions.boardChanged()
            actions.summaryChanged()
        }
        if (summariesWanted) {
            val covered = open.added.filter { id -> walkthrough.hunk(id)?.path?.let(summaries::covers) == true }
            if (openedSummaries.addAll(covered)) {
                updateSummaryLinks()
                resizeCards(covered)
                actions.summaryChanged()
            }
        }
        (listOfNotNull(open.reveal) + open.added + listOfNotNull(note))
            .firstOrNull { id -> board.card(id)?.let(::shows) == true }
            ?.let { reveal(it) }
        repaint()
    }

    private fun updateNoteLinks() {
        noteLinks?.show(
            (if (skimming) cardBoard.cards + skimBoard.cards else cardBoard.cards)
                .mapNotNull { card ->
                    if (card.kind != WalkCard.Kind.NOTE) return@mapNotNull null
                    val step = walkthrough.step(card.ref) ?: return@mapNotNull null
                    card.ref to WalkNoteSource(step.explanation, walkthrough.hunk(step.rootHunk)?.path)
                }.toMap(),
            reviewPaths,
        )
    }

    /**
     * Focuses [cardId] and glides the view to it: centred when it fits, else its top left in view. While a card is read, this
     * one is zoomed to instead; the skim column puts it at the top.
     */
    fun reveal(
        cardId: String,
        glide: Boolean = true,
    ) {
        if (skimming && stackedFor != (width to zoom)) restack()
        val card = board.card(cardId) ?: return
        focus(cardId)
        if (width <= 0 || height <= 0) {
            pendingReveal = cardId
            return
        }
        clickZoom?.stop()
        if (skimming) return skimTo(card, glide)
        val target = if (focusing) focusZoom(card) else zoom
        val (x, y) = camera.viewOf(card.rect, MARGIN, target)
        if (glide) camera.glideTo(x, y, target) else camera.place(x, y, target)
    }

    /** The zoom to read [card] at: its width fitting, and its height too unless it was expanded. */
    private fun focusZoom(card: WalkCard): Double =
        wallFocusZoom(
            card.rect.width,
            width,
            zoom,
            MARGIN,
            blockHeight = card.rect.height.takeIf { card.id !in expanded },
            viewportHeight = height,
        ).coerceIn(MIN_ZOOM, MAX_ZOOM)

    /** Reads card [cardId]: the view zooms to it, and scrolling moves its rows until [leaveFocus]. */
    fun read(cardId: String) {
        if (board.card(cardId) == null) return
        if (!skimming) {
            firstStep = false
            camera.beginFocus()
        }
        reveal(cardId)
    }

    /** Waits before zooming to a clicked card, so a second click can still open the row under the pointer. */
    private fun readOnClick(cardId: String) {
        focus(cardId)
        if (skimming) return
        val delay = (Toolkit.getDefaultToolkit().getDesktopProperty("awt.multiClickInterval") as? Int) ?: 500
        clickZoom?.stop()
        clickZoom =
            Timer(delay) { if (board.focused == cardId) read(cardId) }.apply {
                isRepeats = false
                start()
            }
    }

    fun focus(cardId: String?) {
        if (board.focused == cardId) return
        board.focused = cardId
        actions.focusChanged(board.focused)
        val cards = shownCards()
        val idx = cards.indexOfFirst { it.id == cardId }
        val card = cards.getOrNull(idx)
        val viewed = if (card != null && isViewed(card.ref)) ", viewed" else ""
        val label = card?.let { walkthrough.hunk(it.ref)?.let(::walkHunkTitle) ?: walkthrough.step(it.ref)?.title ?: it.id }?.plus(viewed)
        accessibleContext.accessibleDescription = itemAnnouncement("Walkthrough canvas", label, idx, cards.size)
        repaint()
    }

    private fun stopGlide() {
        clickZoom?.stop()
        camera.stop()
    }

    private fun frame() {
        val gliding = camera.frame()
        if (!gliding && !cardMotion.active(System.nanoTime())) frames.stop()
        repaint()
    }

    fun zoomTo(
        target: Double,
        anchor: Point = Point(width / 2, height / 2),
    ) {
        clickZoom?.stop()
        camera.zoomTo(target.coerceIn(MIN_ZOOM, MAX_ZOOM), anchor)
        if (skimming) restack()
    }

    /** Zooms out, never past 100%, so every card fits, and centres them. */
    fun fit() {
        if (skimming) return
        val bounds = shownCards().map { it.rect }.reduceOrNull(WalkRect::union) ?: return
        if (width <= 0 || height <= 0) return
        stopGlide()
        camera.forgetFocus()
        val zoom = walkFitZoom(bounds.width.toDouble(), bounds.height.toDouble(), width, height, MARGIN, MIN_ZOOM, MAX_ZOOM)
        camera.place(bounds.centerX - width / zoom / 2, bounds.centerY - height / zoom / 2, zoom)
    }

    private fun focusedHunkCard(): String? = board.focused?.takeIf { board.card(it)?.kind == WalkCard.Kind.HUNK }

    private fun commands() =
        object : WalkCommands {
            override fun navigate(
                dx: Int,
                dy: Int,
                page: Boolean,
                edge: Boolean,
            ) = this@WalkCanvas.navigate(dx, dy, page, edge)

            override fun step(forward: Boolean) = this@WalkCanvas.step(forward)

            override fun stepUnviewed(forward: Boolean) = this@WalkCanvas.stepUnviewed(forward)

            override fun escape() = this@WalkCanvas.escape()

            override fun resetZoom() = zoomTo(1.0)

            override fun zoomBy(factor: Double) = zoomTo(zoom * factor)

            override fun fit() = this@WalkCanvas.fit()

            override fun switchMode() = toggleMode()

            override fun openFocused() {
                val id = focusedHunkCard() ?: return
                if (skimming) walkthrough.hunk(id)?.let { actions.openDiff(it, firstChangedRow(it)) } else openAllLinked(id)
            }

            override fun toggleFocusedSummary() {
                focusedHunkCard()?.let(::toggleSummary)
            }

            override fun toggleFocusedRows() {
                focusedHunkCard()?.let(::toggleRows)
            }

            override fun toggleAllRows() = this@WalkCanvas.toggleAllRows()

            override fun toggleFocusedViewed(wholeFile: Boolean) {
                board.focused?.let { toggleViewed(it, wholeFile) }
            }

            override fun toggleSteps() = actions.toggleSteps()
        }

    fun toggleMode() = switchMode(if (skimming) WallMode.CARDS else WallMode.SKIM)

    /** Leaves the card being read on the first Escape, and clears the current card on the next. */
    private fun escape() {
        clickZoom?.stop()
        if (!skimming && camera.leaveFocus()) return
        firstStep = true
        if (!skimming) focus(null)
    }

    /** Scrolls in direction [dx], [dy]. Each axis belongs to the card being read where it can scroll, and else to the canvas. */
    private fun navigate(
        dx: Int,
        dy: Int,
        page: Boolean,
        edge: Boolean,
    ) {
        var sideways = dx
        var down = dy
        scrolledHunk()?.let { hunk ->
            val m = metrics()
            if (dx != 0 && maxSide(hunk) > 0) {
                val by =
                    when {
                        edge -> maxSide(hunk)
                        page -> m.width / 2
                        else -> m.char * SIDE_COLUMNS
                    }
                scrollSide(hunk, dx * by)
                sideways = 0
            }
            if (dy != 0 && maxFirstRow(hunk) > 0) {
                val by =
                    when {
                        edge -> maxFirstRow(hunk)
                        page -> WALK_CARD_ROWS - 1
                        else -> WHEEL_ROWS
                    }
                scrollRows(hunk, dy * by)
                down = 0
            }
        }
        if (sideways == 0 && down == 0) return
        val step = JBUI.scale(48) / zoom
        if (skimming) {
            if (down == 0) return
            val by =
                when {
                    edge -> (skimBoard.bounds()?.height ?: 0) + 2.0 * height / zoom
                    page -> walkPageDistance(height, zoom, step)
                    else -> step
                }
            scrollSkim(camera.targetY + down * by)
            return
        }
        stopGlide()
        if (!edge) {
            fun distance(
                direction: Int,
                extent: Int,
            ) = direction * if (page) walkPageDistance(extent, zoom, step) else step
            camera.moveBy(distance(sideways, width), distance(down, height))
            return
        }
        val bounds = shownCards().map { it.rect }.reduceOrNull(WalkRect::union) ?: return
        val margin = MARGIN / zoom
        camera.place(
            when {
                sideways < 0 -> bounds.x - margin
                sideways > 0 -> bounds.right + margin - width / zoom
                else -> cameraX
            },
            when {
                down < 0 -> bounds.y - margin
                down > 0 -> bounds.bottom + margin - height / zoom
                else -> cameraY
            },
        )
    }

    private fun scrollSkim(y: Double) {
        placeSkim(y)
        followScroll()
    }

    private fun step(forward: Boolean) {
        val cards = shownCards()
        if (cards.isEmpty()) return
        val index = cards.indexOfFirst { it.id == board.focused }
        val next = if (firstStep && index >= 0 && !skimming) index else walkNextCardIndex(index, cards.size, forward)
        read(cards[next].id)
    }

    private fun stepUnviewed(forward: Boolean) {
        val cards = shownCards()
        val index = cards.indexOfFirst { it.id == board.focused }
        val after =
            if (forward) {
                cards.drop(index + 1) + cards.take(index + 1)
            } else {
                (
                    cards.drop(maxOf(index, 0)) +
                        cards.take(maxOf(index, 0))
                ).asReversed()
            }
        after.firstOrNull { it.kind == WalkCard.Kind.HUNK && it.id != board.focused && !isViewed(it.id) }?.let { read(it.id) }
    }

    // Pointer handling. Screen points become canvas points through the camera and zoom.

    private fun canvasPoint(e: MouseEvent) = Point2D.Double(cameraX + e.x / zoom, cameraY + e.y / zoom)

    private fun hitAt(e: MouseEvent): WalkHit? = hits.at(canvasPoint(e), JBUI.scale(5) / zoom)

    private fun pressed(e: MouseEvent) {
        requestFocusInWindow()
        stopGlide()
        if (showContext(e)) return
        val hit = hitAt(e)
        val panAnywhere = e.isAltDown || javax.swing.SwingUtilities.isMiddleMouseButton(e)
        if (panAnywhere || (javax.swing.SwingUtilities.isLeftMouseButton(e) && (hit == null || hit is WalkHit.Edge))) {
            pan = Pan(e.point, cameraX, cameraY)
            cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
        }
    }

    private fun dragged(e: MouseEvent) {
        val pan = pan ?: return
        val dx = e.x - pan.start.x
        val dy = e.y - pan.start.y
        if (abs(dx) + abs(dy) > JBUI.scale(3)) pan.moved = true
        if (skimming) scrollSkim(pan.cameraY - dy / zoom) else camera.place(pan.cameraX - dx / zoom, pan.cameraY - dy / zoom)
    }

    private fun released(e: MouseEvent) {
        val moved = pan?.moved == true
        pan = null
        cursor = Cursor.getDefaultCursor()
        if (moved) e.consume() else showContext(e)
    }

    private fun showContext(e: MouseEvent): Boolean {
        if (!e.isPopupTrigger || e.isAltDown || e.isConsumed) return false
        val hit = hitAt(e)
        if (hit is WalkHit.NoteLink) {
            noteLinks?.follower(hit.step)?.showContext(hit.link, e.point)
            e.consume()
            return true
        }
        if (hit is WalkHit.SummaryLink) {
            summaryLinks?.follower(hit.path)?.showContext(hit.link, e.point)
            e.consume()
            return true
        }
        val show = actions.showContext ?: return false
        if (hit is WalkHit.Edge) {
            val target = hunkOfCard(hit.edge.to)
            val source = hunkOfCard(hit.edge.from)
            val edgeShow = actions.showEdgeContext
            when {
                target == null && source == null -> return false
                target == null || source == null || target.id == source.id || edgeShow == null -> {
                    val only = target ?: source ?: return false
                    show(only, firstChangedRow(only), RelativePoint(e))
                }
                else -> edgeShow(target, source, RelativePoint(e))
            }
            e.consume()
            return true
        }
        val id =
            when (hit) {
                is WalkHit.Card -> hit.card
                is WalkHit.Row -> hit.card
                is WalkHit.Status -> hit.card
                is WalkHit.Chat -> hit.card
                is WalkHit.Summary -> hit.card
                is WalkHit.Viewed -> hit.card
                is WalkHit.Expand -> hit.card
                is WalkHit.Step -> hit.card
                is WalkHit.Chip -> hit.card
                is WalkHit.More -> hit.card
                is WalkHit.OpenAll -> hit.card
                is WalkHit.StepMore -> walkNoteId(hit.step)
                else -> return false
            }
        val hunk = hunkOfCard(id) ?: return false
        focus(id)
        val line = (hit as? WalkHit.Row)?.line?.takeIf { it.old != null || it.new != null } ?: firstChangedRow(hunk)
        show(hunk, line, RelativePoint(e))
        e.consume()
        return true
    }

    /** The hunk a card stands for: a hunk card's own, or the root hunk of the step a note card introduces. */
    private fun hunkOfCard(id: String): WalkHunk? =
        walkthrough.hunk(id)
            ?: board
                .card(id)
                ?.takeIf { it.kind == WalkCard.Kind.NOTE }
                ?.let { walkthrough.step(it.ref)?.rootHunk }
                ?.let(walkthrough::hunk)

    /** Where the focused card is on screen, kept within the view, for anchoring keyboard-opened popups. */
    private fun focusedCardBounds(): Rectangle? {
        val card = board.focused?.let(board::card)?.takeIf(::shows) ?: return null
        val rect = card.rect
        val onScreen =
            Rectangle(
                ((rect.x - cameraX) * zoom).roundToInt(),
                ((rect.y - cameraY) * zoom).roundToInt(),
                (rect.width * zoom).roundToInt(),
                (rect.height * zoom).roundToInt(),
            ).intersection(Rectangle(0, 0, width, height))
        return onScreen.takeIf { !it.isEmpty }
    }

    /** Opens Context for the focused card, as right-clicking it would; [at] anchors the popup. */
    private fun showFocusedContext(at: RelativePoint) {
        val show = actions.showContext ?: return
        val id = board.focused ?: return
        val hunk = hunkOfCard(id) ?: return
        show(hunk, firstChangedRow(hunk), at)
    }

    internal fun firstChangedRow(hunk: WalkHunk): WallLine? =
        rows[hunk.id]?.second?.lines?.firstOrNull { it.kind == WallLine.Kind.ADDED || it.kind == WallLine.Kind.REMOVED }

    private fun clicked(e: MouseEvent) {
        if (e.isConsumed || !javax.swing.SwingUtilities.isLeftMouseButton(e) || e.isAltDown) return
        val hit = hitAt(e)
        if (e.clickCount >= 2) {
            when (hit) {
                is WalkHit.Row -> walkthrough.hunk(hit.card)?.let { actions.openDiff(it, hit.line) }
                is WalkHit.Card ->
                    walkthrough.hunk(hit.card)?.let { hunk ->
                        actions.openDiff(hunk, firstChangedRow(hunk))
                    }
                else -> {}
            }
            return
        }
        when (hit) {
            null ->
                if (!skimming) {
                    camera.forgetFocus()
                    firstStep = true
                    focus(null)
                }
            is WalkHit.Chip -> {
                focus(hit.card)
                openGroup(hit.card, hit.group, e.point)
            }
            is WalkHit.More -> {
                focus(hit.card)
                openGroup(hit.card, hit.group)
            }
            is WalkHit.OpenAll -> {
                focus(hit.card)
                openAllLinked(hit.card)
            }
            is WalkHit.StepMore -> openStepHunks(hit.step)
            is WalkHit.NoteLink -> noteLinks?.follower(hit.step)?.activate(hit.link, e.point, e.isShiftDown)
            is WalkHit.Step -> {
                focus(hit.card)
                openStepOf(hit.card, hit.step)
            }
            is WalkHit.Card -> readOnClick(hit.card)
            is WalkHit.Status -> readOnClick(hit.card)
            is WalkHit.Viewed -> {
                focus(hit.card)
                toggleViewed(hit.card, wholeFile = e.isShiftDown)
            }
            is WalkHit.Expand -> {
                focus(hit.card)
                toggleRows(hit.card)
            }
            is WalkHit.Chat -> {
                focus(hit.card)
                actions.toggleChat?.invoke(hit.card)
            }
            is WalkHit.Summary -> {
                focus(hit.card)
                toggleSummary(hit.card)
            }
            is WalkHit.SummaryLink -> summaryLinks?.follower(hit.path)?.activate(hit.link, e.point, e.isShiftDown)
            is WalkHit.Row -> readOnClick(hit.card)
            is WalkHit.Edge -> reveal(hit.edge.to)
        }
    }

    private fun moved(e: MouseEvent) {
        val hit = hitAt(e)
        if (hit != hover) {
            val old = hover
            hover = hit
            repaintHover(old)
            repaintHover(hit)
            cursor =
                when (hit) {
                    is WalkHit.Chip,
                    is WalkHit.More,
                    is WalkHit.OpenAll,
                    is WalkHit.StepMore,
                    is WalkHit.NoteLink,
                    is WalkHit.Step,
                    is WalkHit.Chat,
                    is WalkHit.Summary,
                    is WalkHit.SummaryLink,
                    is WalkHit.Viewed,
                    is WalkHit.Expand,
                    is WalkHit.Edge,
                    -> Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                    else -> Cursor.getDefaultCursor()
                }
        }
    }

    /**
     * Repaints the screen area of [hit] when its look depends on hover (chips and edges); cards and rows don't change. The
     * paint still lays out every visible card, so [hits] stays complete; only the clip shrinks.
     */
    private fun repaintHover(hit: WalkHit?) {
        if (hit == null || hit is WalkHit.Card || hit is WalkHit.Row) return
        val margin = JBUI.scale(if (hit is WalkHit.Edge) 12 else 2)
        val r = hit.rect
        val x = floor((r.x - margin - cameraX) * zoom).toInt()
        val y = floor((r.y - margin - cameraY) * zoom).toInt()
        val w = ceil((r.width + 2 * margin) * zoom).toInt() + 2
        val h = ceil((r.height + 2 * margin) * zoom).toInt() + 2
        repaint(x, y, w, h)
    }

    private fun wheel(e: MouseWheelEvent) {
        val rotation = e.preciseWheelRotation
        if (e.isControlDown || e.isMetaDown) {
            zoomTo(zoom * Math.pow(WHEEL_ZOOM, -rotation), e.point)
            return
        }
        stopGlide()
        val hunk = scrolledHunk()
        if (hunk != null && (if (e.isShiftDown) maxSide(hunk) else maxFirstRow(hunk)) > 0) {
            if (e.isShiftDown) {
                scrollSide(hunk, (rotation * SIDE_COLUMNS * metrics().char).roundToInt())
            } else {
                wheelRest += rotation * WHEEL_ROWS
                val whole = wheelRest.toInt()
                wheelRest -= whole
                if (whole != 0) scrollRows(hunk, whole)
            }
            return
        }
        val step = rotation * JBUI.scale(48) / zoom
        when {
            skimming -> if (!e.isShiftDown) scrollSkim(cameraY + step)
            e.isShiftDown -> camera.moveBy(step, 0.0)
            else -> camera.moveBy(0.0, step)
        }
    }

    override fun getToolTipText(event: MouseEvent): String? {
        val hit = hitAt(event) ?: return null

        fun name(id: String) = walkthrough.hunk(id)?.let(::walkHunkName) ?: id

        fun reasons(
            from: String,
            links: List<WalkLink>,
            title: String? = null,
        ): String? = if (links.isEmpty()) null else walkReasonsTooltip(walkLinkReasons(from, links, ::name), title)
        return when (hit) {
            is WalkHit.Chip ->
                walkthrough.linksOf(hit.card).firstOrNull { it.key == hit.group }?.let { group ->
                    val which = if (board.opened(hit.card, hit.group)) "the rest" else "them"
                    reasons(hit.card, group.links, if (skimming) "Click to go to one of them" else "Click to open $which beside this card")
                }
            is WalkHit.More -> "Open the next ${WALK_OPEN_BATCH} linked changes"
            is WalkHit.OpenAll -> "Open the linked changes of every chip (Enter)"
            is WalkHit.StepMore -> "Open the step's next ${WALK_OPEN_BATCH} changes beside its root"
            is WalkHit.NoteLink -> noteLinks?.follower(hit.step)?.tooltip(hit.link)
            is WalkHit.Step ->
                walkthrough.step(hit.step)?.let { walkStepTooltip(it.title, atRoot = it.rootHunk == hit.card) }
            is WalkHit.Status -> walkStatusTooltip(walkthrough.statusOf(hit.card))
            is WalkHit.Chat -> walkChatTooltip(actions.chatMark(hit.card))
            is WalkHit.Summary ->
                walkSummaryTooltip(
                    showsSummary(hit.card),
                    walkthrough.hunk(hit.card)?.path?.let { summaries.text(it) == null && !summaries.isPending(it) } == true,
                )
            is WalkHit.SummaryLink -> summaryLinks?.follower(hit.path)?.tooltip(hit.link)
            is WalkHit.Viewed -> {
                val note = board.card(hit.card)?.takeIf { it.kind == WalkCard.Kind.NOTE }
                val viewed =
                    if (note == null) {
                        isViewed(hit.card)
                    } else {
                        walkthrough
                            .step(note.ref)
                            ?.hunks
                            .orEmpty()
                            .all(::isViewed)
                    }
                walkViewedTooltip(viewed, note != null)
            }
            is WalkHit.Expand -> "Show all of this change's rows (C)"
            is WalkHit.Row -> "Double-click to open the diff at this line"
            is WalkHit.Edge -> {
                val from = board.card(hit.edge.from)?.ref ?: return null
                val to = board.card(hit.edge.to)?.ref ?: return null
                reasons(from, walkthrough.linksTouching(from).filter { it.other(from) == to })
                    ?: "In the same step as ${StringUtil.escapeXmlEntities(name(from))}"
            }
            is WalkHit.Card ->
                walkthrough.hunk(hit.card)?.let { hunk ->
                    val title =
                        StringUtil.escapeXmlEntities(
                            "${walkHunkTitle(hunk)} · ${walkHunkPlace(hunk)} · double-click to open the diff",
                        )
                    val caption =
                        board
                            .card(hit.card)
                            ?.let { captionOf(WalkPlace(it.ref, it.parent, it.step), mode) }
                            ?.let { "<br><i>${StringUtil.escapeXmlEntities(it.lead)}</i> ${StringUtil.escapeXmlEntities(it.text)}" }
                            .orEmpty()
                    "<html><body style='width: 420px'>$title$caption</body></html>"
                }
                    ?: walkthrough.step(hit.card.removePrefix("note:"))?.title
        }
    }

    // Sizes. Cards keep the size they were placed with.

    private fun rowsOf(hunk: WalkHunk): WalkHunkRows {
        val cached = rows[hunk.id]
        if (cached != null && cached.first.patch == hunk.patch) return cached.second
        return walkHunkRows(hunk, files[hunk.path], WALK_MAX_ROWS).also { rows[hunk.id] = hunk to it }
    }

    /** What the open summary of [hunk]'s card shows; null while it is closed. */
    private fun summaryText(hunk: WalkHunk): WalkSummaryText? {
        if (!showsSummary(hunk.id)) return null
        val path = hunk.path
        summaryLinks?.content(path)?.let { return WalkSummaryText.Linked(it) }
        summaries.text(path)?.let { return WalkSummaryText.Plain(it) }
        return if (summaries.isPending(path)) WalkSummaryText.Pending else null
    }

    /** The rows [hunk]'s card shows in [mode]. */
    private fun shownRows(
        hunk: WalkHunk,
        mode: WallMode,
    ): WalkHunkRows {
        val all = rowsOf(hunk)
        return if (mode == WallMode.SKIM || hunk.id in expanded) all else all.window(firstRows[hunk.id] ?: 0, WALK_CARD_ROWS)
    }

    private fun hunkLayout(
        hunk: WalkHunk,
        place: WalkPlace,
        mode: WallMode,
    ) = WalkHunkLayout(
        metrics(mode),
        shownRows(hunk, mode),
        captionOf(place, mode),
        summaryText(hunk),
        folded = mode == WallMode.SKIM && hunk.id in folded,
    )

    private fun measureHunk(
        place: WalkPlace,
        mode: WallMode,
    ): WalkSize {
        val m = metrics(mode)
        val hunk = walkthrough.hunk(place.hunkId) ?: return WalkSize(m.width, m.pad * 2 + m.title + m.chips)
        return hunkLayout(hunk, place, mode).size
    }

    private fun measureNote(
        stepId: String,
        mode: WallMode,
    ): WalkSize {
        val text = walkthrough.step(stepId)?.explanation.orEmpty()
        val content = noteLinks?.content(stepId)
        val m = metrics(mode)
        return (if (mode == WallMode.SKIM) WalkNoteLayout.of(m, text, content, Int.MAX_VALUE) else WalkNoteLayout.of(m, text, content)).size
    }

    /** The caption of a hunk card at [place]: its note in the step it shows, else the reason of the link it was opened through. */
    private fun captionOf(
        place: WalkPlace,
        mode: WallMode,
    ): WalkCaption? {
        val parent = place.parent?.let(boardOf(mode)::card)
        val parentRef = parent?.takeIf { it.kind == WalkCard.Kind.HUNK }?.ref
        val step = place.step ?: parent?.takeIf { it.kind == WalkCard.Kind.NOTE }?.ref
        return walkCardCaption(walkthrough, place.hunkId, parentRef, step)
    }

    // Painting.

    override fun paintComponent(g: Graphics) {
        if (skimming && stackedFor != (width to zoom)) restack()
        val g2 = g.create() as Graphics2D
        try {
            g2.color = WALK_CANVAS_BACKGROUND
            g2.fillRect(0, 0, width, height)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            UISettings.setupAntialiasing(g2)
            hits.clear()
            val shown = shownCards()
            if (shown.isEmpty()) {
                val hides = viewedFilter.takeIf { skimming || !board.isEmpty } ?: WalkViewedFilter.ALL
                paintWalkHint(g2, walkthrough, uiFont, width, height, hides)
                return
            }
            g2.scale(zoom, zoom)
            g2.translate(-cameraX, -cameraY)
            val visible = Rectangle(cameraX.toInt() - 1, cameraY.toInt() - 1, (width / zoom).toInt() + 2, (height / zoom).toInt() + 2)
            val now = System.nanoTime()
            val cards =
                shown.map { card ->
                    val opacity = if (!skimming && card.id in animatedCards) cardMotion.opacity(card.id, now) else 1f
                    WalkPlacedCard(card, placed(card, now), opacity)
                }
            val frame =
                WalkPaintFrame(
                    walkthrough,
                    board,
                    metrics(),
                    codeFont,
                    uiFont,
                    smallFont,
                    zoom,
                    hover,
                    hits,
                    visible,
                    skimming,
                    actions.viewed?.isViewed,
                )
            val painter = WalkCanvasPainter(frame, hunkSources) { noteLinks?.content(it) }
            val toHighlight = painter.paint(g2, cards, visible)
            requestHighlights(toHighlight)
        } finally {
            g2.dispose()
        }
        // Frames the viewport, so it takes the graphics without the camera's pan and zoom.
        if (board.focused == null) paintFocusRing(g, this, 4)
    }

    private fun placed(
        card: WalkCard,
        now: Long,
    ): Rectangle {
        if (skimming || card.id !in animatedCards) return Rectangle(card.rect.x, card.rect.y, card.rect.width, card.rect.height)
        val at = cardMotion.position(card.id, now)
        return Rectangle(at.x, at.y, card.rect.width, card.rect.height)
    }

    /** Works out the syntax colours of [hunkIds]' rows in the background, as the Diffs wall does; each card repaints when done. */
    private fun requestHighlights(hunkIds: List<String>) {
        val queue = highlights ?: return
        queue.request(hunkIds.mapNotNull { id -> rows[id]?.second?.block?.let { id to it } }, highlighter)
    }

    override fun dispose() {
        noteLinks?.dispose()
        summaryLinks?.dispose()
        highlightScope?.cancel()
        highlights?.clear()
        frames.stop()
        clickZoom?.stop()
        ToolTipManager.sharedInstance().unregisterComponent(this)
    }

    internal companion object {
        /** Rows a wheel notch or an arrow key scrolls a card by, and columns sideways. */
        const val WHEEL_ROWS = 3
        const val SIDE_COLUMNS = 8

        /** Pixels kept free around what the view moves to. */
        val MARGIN: Int get() = JBUI.scale(24)
        const val MIN_ZOOM = 0.15
        const val MAX_ZOOM = 2.5
        const val KEY_ZOOM = 1.25
        const val WHEEL_ZOOM = 1.1

        fun statusColor(status: HunkStatus): Color = walkStatusColor(status)
    }
}
