package dev.insight.diff.walk.ui

import com.intellij.ide.ui.UISettings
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
import dev.insight.diff.walk.Walkthrough
import dev.insight.linkedtext.openReportFile
import dev.insight.model.ReviewFile
import dev.insight.review.FileSummaries
import dev.insight.review.WallLine
import dev.insight.review.wall.WallHighlights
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
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.Point2D
import javax.swing.AbstractAction
import javax.swing.KeyStroke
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
)

/** A hunk card's chats as its chip shows them: [open] beside the canvas, [started] with a question, or [busy] answering. */
internal data class WalkChatMark(
    val open: Boolean = false,
    val started: Boolean = false,
    val busy: Boolean = false,
)

/**
 * The walkthrough's canvas: diff hunks as cards with their link groups as chips, a step's note above its root, and arrows
 * labelled with the relation between open cards. The canvas is unbounded: dragging empty space, or Alt+dragging
 * anywhere, pans it; Ctrl/Cmd+wheel zooms. Moves it makes for the reader glide. Cards are painted, not components, so
 * hundreds stay cheap; their rows reuse the Diffs wall's parsing and syntax colours.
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
    internal val board =
        WalkBoard(
            ::measureHunk,
            ::measureNote,
            WalkSpacing(JBUI.scale(140), JBUI.scale(20), JBUI.scale(14), JBUI.scale(72), JBUI.scale(40), JBUI.scale(40)),
        )

    /** Where links in text about the canvas, such as its chats, lead. */
    internal val linkNavigation: WalkLinkNavigation =
        WalkLinkNavigation(
            board,
            walkthrough = { walkthrough },
            files = { files.values.toList() },
            reviewPaths = { reviewPaths },
            openHunk = ::openHunk,
            openFile = { path, absolutePath, lines, column ->
                project?.let { openReportFile(it, path, lines, column, absolutePath) }
            },
        )
    internal var zoom = 1.0
        private set

    /** The canvas point at the viewport's top left. */
    internal var cameraX = 0.0
        private set
    internal var cameraY = 0.0
        private set
    private val cameraMotion = CanvasMotion(260_000_000L)
    private val cardMotion = CanvasMotion()
    private val animatedCards = HashSet<String>()
    private var gliding = false
    private val frames = Timer(1000 / 60) { frame() }.apply { isCoalesce = true }
    private val hits = WalkHits()
    private var hover: WalkHit? = null
    private var pan: Pan? = null
    private var pendingReveal: String? = null
    private var metricsCache: WalkCardMetrics? = null
    private var codeFont = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scale(12))
    private var uiFont: Font = UIUtil.getLabelFont()
    private var smallFont: Font = uiFont

    private val hunkSources =
        WalkHunkSources(
            layout = ::hunkLayout,
            chatMark = actions.chatMark.takeIf { actions.toggleChat != null },
            summaryChip = { cardId, path ->
                if (hasSummary(path)) WalkSummaryChip(summaries.isPending(path), showsSummary(cardId)) else null
            },
            rowSpans = { hunk, rows -> highlights?.rowSpans(hunk.id, rows.block) },
        )

    private class Pan(
        val start: Point,
        val cameraX: Double,
        val cameraY: Double,
    ) {
        var moved = false
    }

    private fun metrics(): WalkCardMetrics =
        metricsCache
            ?: WalkCardMetrics(
                code = getFontMetrics(codeFont),
                ui = getFontMetrics(uiFont),
                bold = getFontMetrics(uiFont.deriveFont(Font.BOLD)),
                small = getFontMetrics(smallFont),
            ).also { metricsCache = it }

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
                    }
                }
            },
        )
        installKeys()
    }

    override fun updateUI() {
        super.updateUI()
        loadFonts()
        metricsCache = null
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
        }
        val before = board.cards.size
        board.retain(hunks.keys - stale, walkthrough.steps.mapTo(HashSet()) { it.id })
        board.showLinks(walkthrough.links)
        openedSummaries.retainAll { id ->
            board.card(id)?.kind == WalkCard.Kind.HUNK && walkthrough.hunk(id)?.path?.let(summaries::covers) == true
        }
        updateNoteLinks()
        updateSummaryLinks()
        animatedCards.retainAll(board.cards.mapTo(HashSet()) { it.id })
        resizeAllCards() // a run can reword notes, and its notes and links can give cards captions
        if (board.cards.size != before) actions.boardChanged()
        actions.summaryChanged()
        accessibleContext.accessibleDescription =
            "${walkthrough.steps.size} steps and ${walkthrough.hunks.size} changed code blocks of ${files.size} files"
        repaint()
    }

    /** Removes every card. */
    fun clear() {
        board.clear()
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

    /** Open hunk cards on the board whose file has a summary or one being written. */
    internal fun summarizableCards(): List<String> =
        board.cards.mapNotNull { card ->
            if (card.kind != WalkCard.Kind.HUNK) return@mapNotNull null
            val path = walkthrough.hunk(card.ref)?.path ?: return@mapNotNull null
            card.id.takeIf { summaries.covers(path) }
        }

    /** Whether every open hunk card whose file has a summary is currently showing it. */
    internal fun allSummariesShown(): Boolean = summarizableCards().let { it.isNotEmpty() && it.all(::showsSummary) }

    /** Updates available file summaries in place, resizing any open cards whose summary changed. */
    fun updateSummaries(incoming: FileSummaries) {
        if (summaries == incoming) return
        summaries = incoming
        openedSummaries.retainAll { id ->
            board.card(id)?.kind == WalkCard.Kind.HUNK && walkthrough.hunk(id)?.path?.let(summaries::covers) == true
        }
        updateSummaryLinks()
        resizeCards(board.cards.filter { it.kind == WalkCard.Kind.HUNK }.map { it.id })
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
        if (show) openedSummaries.addAll(cards) else openedSummaries.removeAll(cards.toSet())
        updateSummaryLinks()
        resizeCards(cards)
        actions.summaryChanged()
        repaint()
    }

    private fun resizeAllCards() = resizeCards(board.cards.map { it.id })

    private fun resizeHunkCards() = resizeCards(board.cards.filter { it.kind == WalkCard.Kind.HUNK }.map { it.id })

    private fun resizeCards(cardIds: Collection<String>) {
        if (cardIds.isEmpty()) return
        val moved = board.resize(cardIds)
        if (moved.isNotEmpty()) {
            val now = System.nanoTime()
            for (id in moved) {
                if (id in animatedCards) {
                    board.card(id)?.let { cardMotion.target(id, CanvasPlacement(it.rect.x, it.rect.y), now, animate = isShowing) }
                }
            }
            if (isShowing) frames.start()
        }
    }

    private fun updateSummaryLinks() {
        val sources =
            board.cards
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
        apply(board.openStep(step))
    }

    fun openHunk(hunkId: String) {
        if (walkthrough.hunk(hunkId) == null) return
        apply(board.openHunk(hunkId))
    }

    fun openGroup(
        cardId: String,
        key: WalkGroupKey,
    ) {
        val group = walkthrough.linksOf(cardId).firstOrNull { it.key == key } ?: return
        apply(board.openGroup(cardId, group))
    }

    /** Opens a batch of every link group of [cardId]. */
    fun openAllLinked(cardId: String) {
        val opens = walkthrough.linksOf(cardId).map { board.openGroup(cardId, it) }
        apply(
            WalkOpen(
                opens.firstNotNullOfOrNull {
                    it.added.firstOrNull()
                } ?: opens.firstNotNullOfOrNull { it.reveal },
                opens.flatMap { it.added },
            ),
        )
    }

    fun openStepHunks(stepId: String) {
        val step = walkthrough.step(stepId) ?: return
        apply(board.openStepHunks(step, linked = { id -> walkthrough.linksOf(step.rootHunk).firstOrNull { id in it.hunkIds }?.key }))
    }

    /** Leads from card [cardId] back to step [stepId]: its root beside the card, joined by an arrow, with its note. */
    fun openStepOf(
        cardId: String,
        stepId: String,
    ) {
        val step = walkthrough.step(stepId) ?: return
        apply(board.openStepOf(cardId, step, linked = walkthrough.linksOf(step.rootHunk).firstOrNull { cardId in it.hunkIds }?.key))
    }

    private fun apply(open: WalkOpen) {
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
        open.reveal?.let { reveal(it) }
        repaint()
    }

    private fun updateNoteLinks() {
        noteLinks?.show(
            board.cards
                .mapNotNull { card ->
                    if (card.kind != WalkCard.Kind.NOTE) return@mapNotNull null
                    val step = walkthrough.step(card.ref) ?: return@mapNotNull null
                    card.ref to WalkNoteSource(step.explanation, walkthrough.hunk(step.rootHunk)?.path)
                }.toMap(),
            reviewPaths,
        )
    }

    /** Focuses [cardId] and glides the view to it: centred when it fits, else its top left in view. */
    fun reveal(
        cardId: String,
        glide: Boolean = true,
    ) {
        val card = board.card(cardId) ?: return
        focus(cardId)
        if (width <= 0 || height <= 0) {
            pendingReveal = cardId
            return
        }
        val margin = JBUI.scale(24) / zoom
        val viewWidth = width / zoom
        val viewHeight = height / zoom
        val r = card.rect
        val x = if (r.width + 2 * margin <= viewWidth) r.centerX - viewWidth / 2 else r.x - margin
        val y = if (r.height + 2 * margin <= viewHeight) r.centerY - viewHeight / 2 else r.y - margin
        if (glide) {
            glideTo(x, y)
        } else {
            stopGlide()
            cameraX = x
            cameraY = y
            repaint()
        }
    }

    fun focus(cardId: String?) {
        if (board.focused == cardId) return
        board.focused = cardId
        actions.focusChanged(board.focused)
        val cards = board.cards
        val idx = cards.indexOfFirst { it.id == cardId }
        val card = cards.getOrNull(idx)
        val label = card?.let { walkthrough.hunk(it.ref)?.let(::walkHunkTitle) ?: walkthrough.step(it.ref)?.title ?: it.id }
        accessibleContext.accessibleDescription = itemAnnouncement("Walkthrough canvas", label, idx, cards.size)
        repaint()
    }

    private fun glideTo(
        x: Double,
        y: Double,
    ) {
        if (!isShowing) {
            cameraX = x
            cameraY = y
            repaint()
            return
        }
        val now = System.nanoTime()
        cameraMotion.target(CAMERA, CanvasPlacement(cameraX.roundToInt(), cameraY.roundToInt()), now, animate = false)
        cameraMotion.target(CAMERA, CanvasPlacement(x.roundToInt(), y.roundToInt()), now, animate = true)
        gliding = true
        frames.start()
    }

    private fun stopGlide() {
        gliding = false
    }

    private fun frame() {
        val now = System.nanoTime()
        if (gliding) {
            val at = cameraMotion.position(CAMERA, now)
            cameraX = at.x.toDouble()
            cameraY = at.y.toDouble()
            if (!cameraMotion.active(now)) gliding = false
        }
        if (!gliding && !cardMotion.active(now)) frames.stop()
        repaint()
    }

    fun zoomTo(
        target: Double,
        anchor: Point = Point(width / 2, height / 2),
    ) {
        val next = target.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (next == zoom) return
        stopGlide()
        val x = cameraX + anchor.x / zoom
        val y = cameraY + anchor.y / zoom
        zoom = next
        cameraX = x - anchor.x / zoom
        cameraY = y - anchor.y / zoom
        actions.zoomChanged(zoom)
        repaint()
    }

    /** Zooms out, never past 100%, so every card fits, and centres them. */
    fun fit() {
        val bounds = board.bounds() ?: return
        if (width <= 0 || height <= 0) return
        val margin = JBUI.scale(24)
        zoom = walkFitZoom(bounds.width.toDouble(), bounds.height.toDouble(), width, height, margin, MIN_ZOOM, MAX_ZOOM)
        cameraX = bounds.centerX - width / zoom / 2
        cameraY = bounds.centerY - height / zoom / 2
        stopGlide()
        actions.zoomChanged(zoom)
        repaint()
    }

    private fun installKeys() {
        fun bind(
            name: String,
            vararg strokes: String,
            run: () -> Unit,
        ) {
            strokes.forEach { getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(it), name) }
            actionMap.put(
                name,
                object : AbstractAction() {
                    override fun actionPerformed(e: java.awt.event.ActionEvent?) = run()
                },
            )
        }
        bind("walk-escape", "ESCAPE") { focus(null) }
        bind("walk-zoom-reset", "typed 0", "ctrl 0", "ctrl NUMPAD0", "meta 0", "meta NUMPAD0") { zoomTo(1.0) }
        bind(
            "walk-zoom-in",
            "typed +",
            "typed =",
            "ctrl EQUALS",
            "ctrl PLUS",
            "ctrl ADD",
            "meta EQUALS",
            "meta PLUS",
            "meta ADD",
        ) { zoomTo(zoom * KEY_ZOOM) }
        bind("walk-zoom-out", "typed -", "ctrl MINUS", "ctrl SUBTRACT", "meta MINUS", "meta SUBTRACT") { zoomTo(zoom / KEY_ZOOM) }
        bind("walk-fit", "typed f", "typed F") { fit() }
        bind("walk-next", "TAB") { step(forward = true) }
        bind("walk-previous", "shift TAB") { step(forward = false) }
        bind("walk-open-linked", "ENTER") { board.focused?.takeIf { board.card(it)?.kind == WalkCard.Kind.HUNK }?.let(::openAllLinked) }
        installContextKeys(this, ::focusedCardBounds, ::showFocusedContext, ::showFocusedContext)
        bind(
            "walk-summary",
            "typed s",
            "typed S",
        ) { board.focused?.takeIf { board.card(it)?.kind == WalkCard.Kind.HUNK }?.let(::toggleSummary) }
        val step = { JBUI.scale(48) / zoom }

        fun page(vertical: Boolean): Double = walkPageDistance(if (vertical) height else width, zoom, step())

        fun move(
            dx: Double,
            dy: Double,
        ) {
            stopGlide()
            cameraX += dx
            cameraY += dy
            repaint()
        }

        fun edge(
            end: Boolean,
            horizontal: Boolean = false,
        ) {
            val bounds = board.bounds() ?: return
            stopGlide()
            val margin = JBUI.scale(24) / zoom
            cameraY = if (end) bounds.bottom + margin - height / zoom else bounds.y - margin
            if (horizontal) cameraX = if (end) bounds.right + margin - width / zoom else bounds.x - margin
            repaint()
        }
        bind("walk-up", "UP", "KP_UP") { move(0.0, -step()) }
        bind("walk-down", "DOWN", "KP_DOWN") { move(0.0, step()) }
        bind("walk-left", "LEFT", "KP_LEFT", "shift LEFT", "shift KP_LEFT", "shift UP", "shift KP_UP") { move(-step(), 0.0) }
        bind("walk-right", "RIGHT", "KP_RIGHT", "shift RIGHT", "shift KP_RIGHT", "shift DOWN", "shift KP_DOWN") { move(step(), 0.0) }
        bind("walk-page-up", "PAGE_UP", "shift SPACE") { move(0.0, -page(true)) }
        bind("walk-page-down", "PAGE_DOWN", "SPACE") { move(0.0, page(true)) }
        bind("walk-page-left", "shift PAGE_UP") { move(-page(false), 0.0) }
        bind("walk-page-right", "shift PAGE_DOWN") { move(page(false), 0.0) }
        bind("walk-top", "HOME") { edge(end = false) }
        bind("walk-bottom", "END") { edge(end = true) }
        bind("walk-start", "ctrl HOME", "meta HOME") { edge(end = false, horizontal = true) }
        bind("walk-end", "ctrl END", "meta END") { edge(end = true, horizontal = true) }
    }

    private fun step(forward: Boolean) {
        val cards = board.cards
        if (cards.isEmpty()) return
        val index = cards.indexOfFirst { it.id == board.focused }
        reveal(cards[walkNextCardIndex(index, cards.size, forward)].id)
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
        cameraX = pan.cameraX - dx / zoom
        cameraY = pan.cameraY - dy / zoom
        repaint()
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
        val card = board.focused?.let(board::card) ?: return null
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
            null -> focus(null)
            is WalkHit.Chip -> {
                focus(hit.card)
                openGroup(hit.card, hit.group)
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
            is WalkHit.Card -> focus(hit.card)
            is WalkHit.Status -> focus(hit.card)
            is WalkHit.Chat -> {
                focus(hit.card)
                actions.toggleChat?.invoke(hit.card)
            }
            is WalkHit.Summary -> {
                focus(hit.card)
                toggleSummary(hit.card)
            }
            is WalkHit.SummaryLink -> summaryLinks?.follower(hit.path)?.activate(hit.link, e.point, e.isShiftDown)
            is WalkHit.Row -> focus(hit.card)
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
        val step = rotation * JBUI.scale(48) / zoom
        if (e.isShiftDown) cameraX += step else cameraY += step
        repaint()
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
                    reasons(hit.card, group.links, "Click to open $which beside this card")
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
                            ?.let { captionOf(WalkPlace(it.ref, it.parent, it.step)) }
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
        return walkHunkRows(hunk, files[hunk.path]).also { rows[hunk.id] = hunk to it }
    }

    /** What the open summary of [hunk]'s card shows; null while it is closed. */
    private fun summaryText(hunk: WalkHunk): WalkSummaryText? {
        if (!showsSummary(hunk.id)) return null
        val path = hunk.path
        summaryLinks?.content(path)?.let { return WalkSummaryText.Linked(it) }
        summaries.text(path)?.let { return WalkSummaryText.Plain(it) }
        return if (summaries.isPending(path)) WalkSummaryText.Pending else null
    }

    private fun hunkLayout(
        hunk: WalkHunk,
        place: WalkPlace,
    ) = WalkHunkLayout(metrics(), rowsOf(hunk), captionOf(place), summaryText(hunk))

    private fun measureHunk(place: WalkPlace): WalkSize {
        val m = metrics()
        val hunk = walkthrough.hunk(place.hunkId) ?: return WalkSize(m.width, m.pad * 2 + m.title + m.chips)
        return hunkLayout(hunk, place).size
    }

    private fun measureNote(stepId: String): WalkSize =
        WalkNoteLayout.of(metrics(), walkthrough.step(stepId)?.explanation.orEmpty(), noteLinks?.content(stepId)).size

    /** The caption of a hunk card at [place]: its note in the step it shows, else the reason of the link it was opened through. */
    private fun captionOf(place: WalkPlace): WalkCaption? {
        val parent = place.parent?.let(board::card)
        val parentRef = parent?.takeIf { it.kind == WalkCard.Kind.HUNK }?.ref
        val step = place.step ?: parent?.takeIf { it.kind == WalkCard.Kind.NOTE }?.ref
        return walkCardCaption(walkthrough, place.hunkId, parentRef, step)
    }

    // Painting.

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.color = WALK_CANVAS_BACKGROUND
            g2.fillRect(0, 0, width, height)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            UISettings.setupAntialiasing(g2)
            hits.clear()
            if (board.isEmpty) {
                paintWalkHint(g2, walkthrough, uiFont, width, height)
                return
            }
            g2.scale(zoom, zoom)
            g2.translate(-cameraX, -cameraY)
            val visible = Rectangle(cameraX.toInt() - 1, cameraY.toInt() - 1, (width / zoom).toInt() + 2, (height / zoom).toInt() + 2)
            val now = System.nanoTime()
            val cards =
                board.cards.map { card ->
                    val opacity = if (card.id in animatedCards) cardMotion.opacity(card.id, now) else 1f
                    WalkPlacedCard(card, placed(card, now), opacity)
                }
            val frame = WalkPaintFrame(walkthrough, board, metrics(), codeFont, uiFont, smallFont, zoom, hover, hits)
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
        if (card.id !in animatedCards) return Rectangle(card.rect.x, card.rect.y, card.rect.width, card.rect.height)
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
        ToolTipManager.sharedInstance().unregisterComponent(this)
    }

    internal companion object {
        const val CAMERA = "camera"
        const val MIN_ZOOM = 0.15
        const val MAX_ZOOM = 2.5
        const val KEY_ZOOM = 1.25
        const val WHEEL_ZOOM = 1.1

        fun statusColor(status: HunkStatus): Color = walkStatusColor(status)
    }
}
