package dev.insight.diff.walk.ui

import com.intellij.ide.ui.UISettings
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.canvas.CanvasMotion
import dev.insight.canvas.CanvasPlacement
import dev.insight.context.installContextKeys
import dev.insight.diff.ReviewFile
import dev.insight.diff.diffsWallHighlighter
import dev.insight.diff.walk.HunkStatus
import dev.insight.diff.walk.WalkHunk
import dev.insight.diff.walk.WalkLink
import dev.insight.diff.walk.WalkRelation
import dev.insight.diff.walk.WalkStep
import dev.insight.diff.walk.WalkStepKind
import dev.insight.diff.walk.Walkthrough
import dev.insight.diff.walk.walkLinkFile
import dev.insight.diff.walk.walkLinkHunk
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolHints
import dev.insight.links.SymbolMention
import dev.insight.review.FileSummaries
import dev.insight.review.ReportLink
import dev.insight.review.ReportTargetKind
import dev.insight.review.WrappedSummaryLine
import dev.insight.review.formatLinkLocation
import dev.insight.review.lineLinkSpans
import dev.insight.review.ui.ContextualLinkedTextNavigator
import dev.insight.review.ui.openReportFile
import dev.insight.review.wall.WALL_MENU_KEY
import dev.insight.review.wall.WallHighlights
import dev.insight.review.wall.WallLine
import dev.insight.review.wall.wallSegments
import dev.insight.review.wrapSummaryText
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.accessibleAs
import dev.insight.ui.contrastTextOn
import dev.insight.ui.itemAnnouncement
import dev.insight.ui.paintFocusRing
import dev.insight.ui.uiCoroutineScope
import dev.insight.ui.useCtrlTabTraversal
import kotlinx.coroutines.cancel
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Font
import java.awt.FontMetrics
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
import java.awt.geom.Path2D
import java.awt.geom.Point2D
import java.awt.geom.RoundRectangle2D
import javax.swing.AbstractAction
import javax.swing.KeyStroke
import javax.swing.Timer
import javax.swing.ToolTipManager
import kotlin.math.abs
import kotlin.math.atan2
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
    private val noteLinks = project?.let { WalkNoteLinks(it, this) }
    private var summaries: FileSummaries = FileSummaries()
    private val openedSummaries = HashSet<String>()
    private val summaryLinks =
        project?.let {
            WalkNoteLinks(it, this) {
                resizeOpenedSummaries()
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
    private val hits = mutableListOf<Hit>()
    private var hover: Hit? = null
    private var pan: Pan? = null
    private var pendingReveal: String? = null
    private var metricsCache: Metrics? = null
    private var codeFont = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scale(12))
    private var uiFont: Font = UIUtil.getLabelFont()
    private var smallFont: Font = uiFont

    private class Pan(
        val start: Point,
        val cameraX: Double,
        val cameraY: Double,
    ) {
        var moved = false
    }

    /** A painted region the pointer can act on, in canvas pixels. */
    private sealed interface Hit {
        val rect: Rectangle

        data class Card(
            val card: String,
            override val rect: Rectangle,
        ) : Hit

        data class Chip(
            val card: String,
            val group: WalkGroupKey,
            override val rect: Rectangle,
        ) : Hit

        data class More(
            val card: String,
            val group: WalkGroupKey,
            override val rect: Rectangle,
        ) : Hit

        data class OpenAll(
            val card: String,
            override val rect: Rectangle,
        ) : Hit

        data class StepMore(
            val step: String,
            override val rect: Rectangle,
        ) : Hit

        data class NoteLink(
            val step: String,
            val link: ReportLink,
            override val rect: Rectangle,
        ) : Hit

        /** Leads from a card back to a step showing it. */
        data class Step(
            val card: String,
            val step: String,
            override val rect: Rectangle,
        ) : Hit

        data class Status(
            val card: String,
            override val rect: Rectangle,
        ) : Hit

        /** Opens or folds the chat about a hunk card. */
        data class Chat(
            val card: String,
            override val rect: Rectangle,
        ) : Hit

        /** Toggles the file summary above a hunk card's diff. */
        data class Summary(
            val card: String,
            override val rect: Rectangle,
        ) : Hit

        data class SummaryLink(
            val path: String,
            val link: ReportLink,
            override val rect: Rectangle,
        ) : Hit

        data class Row(
            val card: String,
            val line: WallLine,
            override val rect: Rectangle,
        ) : Hit

        data class Edge(
            val edge: WalkEdge,
            val points: List<Point2D.Double>,
            override val rect: Rectangle,
        ) : Hit
    }

    private inner class Metrics {
        val code: FontMetrics = getFontMetrics(codeFont)
        val ui: FontMetrics = getFontMetrics(uiFont)
        val bold: FontMetrics = getFontMetrics(uiFont.deriveFont(Font.BOLD))
        val small: FontMetrics = getFontMetrics(smallFont)
        val pad = JBUI.scale(8)
        val line = code.height
        val char = maxOf(1, code.charWidth('m'))
        val gutter = char * 10 + JBUI.scale(6)
        val title = ui.height + JBUI.scale(4)
        val place = small.height + JBUI.scale(4)
        val chips = small.height + JBUI.scale(10)
        val width = (pad + gutter + char * 84 + pad) * 6 / 5
        val noteLines = 12

        /** Wrapped lines by text, width and line limit, so painting and measuring don't re-wrap and re-measure each frame. */
        private val wraps = WrapCache<List<String>>()
        private val linkedWraps = WrapCache<List<WrappedSummaryLine>>()

        /** [text] (as plain text when [plain]) wrapped by [walkWrap] in the UI font. */
        fun wrap(
            text: String,
            width: Int,
            maxLines: Int = Int.MAX_VALUE,
            plain: Boolean = false,
        ): List<String> =
            wraps.get(text, width, maxLines, plain) {
                walkWrap(if (plain) walkPlainText(text) else text, width, ui::stringWidth, maxLines)
            }

        /** [text] wrapped by [wrapSummaryText] in the UI font. */
        fun linkedWrap(
            text: String,
            width: Int,
        ): List<WrappedSummaryLine> = linkedWraps.get(text, width, Int.MAX_VALUE, false) { wrapSummaryText(text, width, ui::stringWidth) }
    }

    /** A small least-recently-used cache of wrapped text, dropped with its [Metrics] when fonts change. */
    private class WrapCache<V : Any> {
        private data class Key(
            val text: String,
            val width: Int,
            val maxLines: Int,
            val plain: Boolean,
        )

        private val map =
            object : LinkedHashMap<Key, V>(64, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, V>): Boolean = size > WRAP_CACHE_SIZE
            }

        fun get(
            text: String,
            width: Int,
            maxLines: Int,
            plain: Boolean,
            compute: () -> V,
        ): V = map.getOrPut(Key(text, width, maxLines, plain), compute)
    }

    private fun metrics(): Metrics = metricsCache ?: Metrics().also { metricsCache = it }

    init {
        isOpaque = true
        isFocusable = true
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
        resizeHunkCards() // a run's notes and links can give cards captions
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

    private fun resizeOpenedSummaries() {
        if (openedSummaries.isEmpty()) return
        resizeCards(openedSummaries.toList())
    }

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

    /** The steps a hunk card leads back to: those showing it, the unlinked list left out. */
    private fun backSteps(hunkId: String): List<WalkStep> = walkthrough.stepsOf(hunkId).filter { it.kind != WalkStepKind.UNLINKED }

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

    /** The paths of the hunk cards on the canvas, in board order. */
    private fun canvasPaths(): List<String> =
        board.cards.mapNotNull { card -> if (card.kind == WalkCard.Kind.HUNK) walkthrough.hunk(card.ref)?.path else null }.distinct()

    /** The hunk a link to [path] at [lines] leads to, preferring cards already on the canvas; null outside the diff's hunks. */
    internal fun linkHunk(
        path: String,
        absolutePath: String?,
        lines: IntRange?,
    ): WalkHunk? =
        walkLinkHunk(
            walkthrough,
            files.values.toList(),
            path,
            absolutePath,
            lines,
            preferred = board.cards.filter { it.kind == WalkCard.Kind.HUNK }.mapTo(HashSet()) { it.ref },
        )

    /**
     * Follows a link to [path] at [lines] on the canvas: reveals the hunk card spanning them, opening it below the others when
     * it is not on the canvas yet, or opens the editor when no hunk of the diff shows those lines.
     */
    internal fun followLink(
        path: String,
        absolutePath: String?,
        lines: IntRange?,
        column: Int?,
    ) {
        val hunk = linkHunk(path, absolutePath, lines)
        if (hunk != null) {
            openHunk(hunk.id)
            return
        }
        project?.let { openReportFile(it, path, lines, column, absolutePath) }
    }

    /**
     * Where links in text about the canvas lead, such as its chats: to the diff's hunk cards, opening them on the canvas when
     * needed, and to the editor for anything no hunk shows. [sourceHunk] is the card the text is about, if any.
     */
    internal fun textNavigator(sourceHunk: String?): ContextualLinkedTextNavigator =
        object : ContextualLinkedTextNavigator {
            private fun sourcePath(): String? = sourceHunk?.let(walkthrough::hunk)?.path

            /** How relevant [path] is: the source card's file, files on the canvas, other changed files, then the rest. */
            private fun tier(path: String): Int {
                val file = walkLinkFile(files.values.toList(), path, null)?.path
                return when {
                    file == null -> 3
                    file == sourcePath() -> 0
                    file in canvasPaths() -> 1
                    else -> 2
                }
            }

            override fun defaultFile(): String? = sourcePath()

            override fun extraFiles(): List<String> = reviewPaths

            override fun contextFiles(): List<String> = (listOfNotNull(sourcePath()) + canvasPaths()).distinct()

            override fun rankFiles(candidates: List<String>): List<String> = candidates.sortedBy(::tier)

            override fun preferredFile(candidates: List<String>): String? {
                val best = rankFiles(candidates).firstOrNull() ?: return null
                val bestTier = tier(best)
                return best.takeIf { bestTier < 3 && candidates.count { tier(it) == bestTier } == 1 }
            }

            override fun shown(candidates: List<SymbolCandidate>): SymbolCandidate? =
                candidates.firstOrNull { c ->
                    linkHunk(c.path, c.absolutePath, c.line..c.line)?.id?.let(board::card) != null
                }

            override fun shown(
                candidates: List<SymbolCandidate>,
                hints: SymbolHints,
            ): SymbolCandidate? = shown(candidates)

            override fun linkTooltip(link: ReportLink): String? {
                val editor = "${WALL_MENU_KEY}Click for editor · Right-click for Context…"
                return when (link.kind) {
                    ReportTargetKind.SYMBOL -> {
                        val name = link.symbol?.let { (it.qualifier + it.name).joinToString(".") } ?: link.displayText
                        "Symbol: $name · Click to show its change or declaration · $editor"
                    }
                    ReportTargetKind.FILE -> {
                        val path = (if (link.isAmbiguous) preferredFile(link.candidates) else link.primaryPath) ?: return null
                        val hunk = linkHunk(path, null, link.lines)
                        val action =
                            when {
                                hunk == null -> "Click to open"
                                board.card(hunk.id) != null -> "on canvas · Click to show"
                                else -> "in diff · Click to add card"
                            }
                        "${formatLinkLocation(path, link.lines, link.column)} · $action · $editor"
                    }
                    else -> null
                }
            }

            override fun openFile(
                path: String,
                absolutePath: String?,
                lines: IntRange?,
                column: Int?,
            ) = followLink(path, absolutePath, lines, column)

            override fun openDeclaration(
                declaration: SymbolCandidate,
                mention: SymbolMention,
            ) = followLink(declaration.path, declaration.absolutePath, declaration.line..declaration.line, declaration.column)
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

    private fun hitAt(e: MouseEvent): Hit? {
        val p = canvasPoint(e)
        val px = p.x.roundToInt()
        val py = p.y.roundToInt()
        hits.asReversed().firstOrNull { it !is Hit.Edge && it.rect.contains(px, py) }?.let { return it }
        val tolerance = JBUI.scale(5) / zoom
        return hits.asReversed().filterIsInstance<Hit.Edge>().firstOrNull { hit ->
            Rectangle(hit.rect).apply { grow(tolerance.toInt() + 1, tolerance.toInt() + 1) }.contains(px, py) &&
                walkDistanceToPolyline(hit.points, p) <= tolerance
        }
    }

    private fun pressed(e: MouseEvent) {
        requestFocusInWindow()
        stopGlide()
        if (showContext(e)) return
        val hit = hitAt(e)
        val panAnywhere = e.isAltDown || javax.swing.SwingUtilities.isMiddleMouseButton(e)
        if (panAnywhere || (javax.swing.SwingUtilities.isLeftMouseButton(e) && (hit == null || hit is Hit.Edge))) {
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
        if (hit is Hit.NoteLink) {
            noteLinks?.follower(hit.step)?.showContext(hit.link, e.point)
            e.consume()
            return true
        }
        if (hit is Hit.SummaryLink) {
            summaryLinks?.follower(hit.path)?.showContext(hit.link, e.point)
            e.consume()
            return true
        }
        val show = actions.showContext ?: return false
        if (hit is Hit.Edge) {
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
                is Hit.Card -> hit.card
                is Hit.Row -> hit.card
                is Hit.Status -> hit.card
                is Hit.Chat -> hit.card
                is Hit.Summary -> hit.card
                is Hit.Step -> hit.card
                is Hit.Chip -> hit.card
                is Hit.More -> hit.card
                is Hit.OpenAll -> hit.card
                is Hit.StepMore -> walkNoteId(hit.step)
                else -> return false
            }
        val hunk = hunkOfCard(id) ?: return false
        focus(id)
        val line = (hit as? Hit.Row)?.line?.takeIf { it.old != null || it.new != null } ?: firstChangedRow(hunk)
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
                is Hit.Row -> walkthrough.hunk(hit.card)?.let { actions.openDiff(it, hit.line) }
                is Hit.Card ->
                    walkthrough.hunk(hit.card)?.let { hunk ->
                        actions.openDiff(hunk, firstChangedRow(hunk))
                    }
                else -> {}
            }
            return
        }
        when (hit) {
            null -> focus(null)
            is Hit.Chip -> {
                focus(hit.card)
                openGroup(hit.card, hit.group)
            }
            is Hit.More -> {
                focus(hit.card)
                openGroup(hit.card, hit.group)
            }
            is Hit.OpenAll -> {
                focus(hit.card)
                openAllLinked(hit.card)
            }
            is Hit.StepMore -> openStepHunks(hit.step)
            is Hit.NoteLink -> noteLinks?.follower(hit.step)?.activate(hit.link, e.point, e.isShiftDown)
            is Hit.Step -> {
                focus(hit.card)
                openStepOf(hit.card, hit.step)
            }
            is Hit.Card -> focus(hit.card)
            is Hit.Status -> focus(hit.card)
            is Hit.Chat -> {
                focus(hit.card)
                actions.toggleChat?.invoke(hit.card)
            }
            is Hit.Summary -> {
                focus(hit.card)
                toggleSummary(hit.card)
            }
            is Hit.SummaryLink -> summaryLinks?.follower(hit.path)?.activate(hit.link, e.point, e.isShiftDown)
            is Hit.Row -> focus(hit.card)
            is Hit.Edge -> reveal(hit.edge.to)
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
                    is Hit.Chip,
                    is Hit.More,
                    is Hit.OpenAll,
                    is Hit.StepMore,
                    is Hit.NoteLink,
                    is Hit.Step,
                    is Hit.Chat,
                    is Hit.Summary,
                    is Hit.SummaryLink,
                    is Hit.Edge,
                    -> Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                    else -> Cursor.getDefaultCursor()
                }
        }
    }

    /**
     * Repaints the screen area of [hit] when its look depends on hover (chips and edges); cards and rows don't change. The
     * paint still lays out every visible card, so [hits] stays complete; only the clip shrinks.
     */
    private fun repaintHover(hit: Hit?) {
        if (hit == null || hit is Hit.Card || hit is Hit.Row) return
        val margin = JBUI.scale(if (hit is Hit.Edge) 12 else 2)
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
        ): String? {
            if (links.isEmpty()) return null
            val lines = walkLinkReasons(from, links, ::name)
            val shown = lines.take(MAX_TOOLTIP_REASONS).joinToString("<br>") { StringUtil.escapeXmlEntities(it) }
            val more = (lines.size - MAX_TOOLTIP_REASONS).takeIf { it > 0 }?.let { "<br><i>and $it more</i>" }.orEmpty()
            return "<html><body style='width: 420px'>$shown$more</body></html>"
        }
        return when (hit) {
            is Hit.Chip ->
                walkthrough.linksOf(hit.card).firstOrNull { it.key == hit.group }?.let { group ->
                    reasons(hit.card, group.links)?.let {
                        it.replace(
                            "<html><body style='width: 420px'>",
                            "<html><body style='width: 420px'><b>Click to open ${if (board.opened(
                                    hit.card,
                                    hit.group,
                                )
                            ) {
                                "the rest"
                            } else {
                                "them"
                            }} beside this card</b><br>",
                        )
                    }
                }
            is Hit.More -> "Open the next ${WALK_OPEN_BATCH} linked changes"
            is Hit.OpenAll -> "Open the linked changes of every chip (Enter)"
            is Hit.StepMore -> "Open the step's next ${WALK_OPEN_BATCH} changes beside its root"
            is Hit.NoteLink -> noteLinks?.follower(hit.step)?.tooltip(hit.link)
            is Hit.Step ->
                walkthrough.step(hit.step)?.let { step ->
                    val what = if (step.rootHunk == hit.card) "Show this step's note" else "Open this step's root and note beside this card"
                    "<html><b>$what</b><br>${StringUtil.escapeXmlEntities(step.title)}</html>"
                }
            is Hit.Status -> walkStatusTooltip(walkthrough.statusOf(hit.card))
            is Hit.Chat ->
                actions.chatMark(hit.card).let { mark ->
                    when {
                        mark.open -> "Fold this change's chat"
                        mark.busy -> "Answering · open the chat about this change and what it is linked to"
                        mark.started -> "Open the chat about this change and what it is linked to"
                        else -> "Chat about this change and what it is linked to"
                    }
                }
            is Hit.Summary ->
                when {
                    showsSummary(hit.card) -> "Hide this file's summary (S)"
                    walkthrough.hunk(hit.card)?.path?.let { summaries.text(it) == null && !summaries.isPending(it) } == true ->
                        "Write this file's summary and show it; it is saved with the review's summaries (S)"
                    else -> "Show this file's summary above its diff (S)"
                }
            is Hit.SummaryLink -> summaryLinks?.follower(hit.path)?.tooltip(hit.link)
            is Hit.Row -> "Double-click to open the diff at this line"
            is Hit.Edge -> {
                val from = board.card(hit.edge.from)?.ref ?: return null
                val to = board.card(hit.edge.to)?.ref ?: return null
                reasons(from, walkthrough.linksTouching(from).filter { it.other(from) == to })
                    ?: "In the same step as ${StringUtil.escapeXmlEntities(name(from))}"
            }
            is Hit.Card ->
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

    private fun summaryLineCount(
        path: String,
        textWidth: Int,
    ): Int {
        val m = metrics()
        summaryLinks?.content(path)?.let { return m.linkedWrap(it.text, textWidth).size }
        summaries.text(path)?.let { return m.wrap(it, textWidth, plain = true).size }
        return if (summaries.isPending(path)) 1 else 0
    }

    private fun summaryBandHeight(hunk: WalkHunk): Int {
        if (!showsSummary(hunk.id)) return 0
        val m = metrics()
        val textWidth = m.width - 2 * m.pad - JBUI.scale(8)
        val lines = summaryLineCount(hunk.path, textWidth)
        if (lines <= 0) return 0
        return JBUI.scale(6) * 2 + lines * m.ui.height + JBUI.scale(4)
    }

    private fun measureHunk(place: WalkPlace): WalkSize {
        val m = metrics()
        val hunk = walkthrough.hunk(place.hunkId) ?: return WalkSize(m.width, m.pad * 2 + m.title + m.chips)
        val rows = rowsOf(hunk)
        val body = (rows.lines.size + if (rows.hidden > 0) 1 else 0) * m.line
        return WalkSize(
            m.width,
            m.pad + m.title + m.place + captionBandHeight(captionOf(place)) + summaryBandHeight(hunk) + body +
                JBUI.scale(6) + m.chips + m.pad,
        )
    }

    /** The caption of a hunk card at [place]: its note in the step it shows, else the reason of the link it was opened through. */
    private fun captionOf(place: WalkPlace): WalkCaption? {
        val parent = place.parent?.let(board::card)
        val parentRef = parent?.takeIf { it.kind == WalkCard.Kind.HUNK }?.ref
        val step = place.step ?: parent?.takeIf { it.kind == WalkCard.Kind.NOTE }?.ref
        return walkCardCaption(walkthrough, place.hunkId, parentRef, step)
    }

    private fun captionLines(caption: WalkCaption): List<String> {
        val m = metrics()
        return m.wrap("${caption.lead}  ${caption.text}", m.width - 2 * m.pad - JBUI.scale(12), CAPTION_LINES)
    }

    private fun captionBandHeight(caption: WalkCaption?): Int =
        if (caption == null) 0 else JBUI.scale(5) * 2 + captionLines(caption).size * metrics().ui.height + JBUI.scale(4)

    private fun noteLines(
        stepId: String,
        maxLines: Int,
    ): List<String> {
        val m = metrics()
        val step = walkthrough.step(stepId) ?: return emptyList()
        return m.wrap(step.explanation, m.width - 2 * m.pad, maxLines, plain = true)
    }

    private fun measureNote(stepId: String): WalkSize {
        val m = metrics()
        val lines = noteLines(stepId, m.noteLines).size.coerceAtLeast(1)
        return WalkSize(m.width, m.pad + m.title + lines * m.ui.height + JBUI.scale(4) + m.chips + m.pad)
    }

    // Painting.

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.color = CANVAS_BACKGROUND
            g2.fillRect(0, 0, width, height)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            UISettings.setupAntialiasing(g2)
            hits.clear()
            if (board.isEmpty) {
                paintHint(g2)
                return
            }
            g2.scale(zoom, zoom)
            g2.translate(-cameraX, -cameraY)
            val visible = Rectangle(cameraX.toInt() - 1, cameraY.toInt() - 1, (width / zoom).toInt() + 2, (height / zoom).toInt() + 2)
            val now = System.nanoTime()
            val placed = board.cards.associate { it.id to placed(it, now) }
            paintNoteConnectors(g2, placed)
            board.edges.forEach { paintEdge(g2, it, placed) }
            val toHighlight = mutableListOf<String>()
            board.cards.forEach { card ->
                val rect = placed.getValue(card.id)
                if (!rect.intersects(visible)) return@forEach
                val opacity = if (card.id in animatedCards) cardMotion.opacity(card.id, now) else 1f
                val cg = g2.create() as Graphics2D
                try {
                    if (opacity < 1f) cg.composite = AlphaComposite.SrcOver.derive(opacity.coerceIn(0f, 1f))
                    when (card.kind) {
                        WalkCard.Kind.HUNK ->
                            walkthrough.hunk(card.ref)?.let {
                                paintHunk(cg, card, rect, it)
                                toHighlight += it.id
                            }
                        WalkCard.Kind.NOTE -> paintNote(cg, card, rect)
                    }
                } finally {
                    cg.dispose()
                }
            }
            requestHighlights(toHighlight)
            if (hasFocus() && board.focused == null) {
                paintFocusRing(g2, this, 4)
            }
        } finally {
            g2.dispose()
        }
    }

    private fun placed(
        card: WalkCard,
        now: Long,
    ): Rectangle {
        if (card.id !in animatedCards) return Rectangle(card.rect.x, card.rect.y, card.rect.width, card.rect.height)
        val at = cardMotion.position(card.id, now)
        return Rectangle(at.x, at.y, card.rect.width, card.rect.height)
    }

    private fun paintHint(g2: Graphics2D) {
        g2.font = uiFont
        g2.color = UIUtil.getContextHelpForeground()
        val text =
            if (walkthrough.hunks.isEmpty()) {
                "No changes to walk through."
            } else {
                "Pick a step or a change on the left to open it here; its chips open what it is linked to."
            }
        val fm = g2.fontMetrics
        g2.drawString(text, ((width - fm.stringWidth(text)) / 2).coerceAtLeast(JBUI.scale(12)), height / 2)
    }

    private fun paintNoteConnectors(
        g2: Graphics2D,
        placed: Map<String, Rectangle>,
    ) {
        g2.color = NOTE_BORDER
        g2.stroke = BasicStroke(JBUI.scale(1).toFloat(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 1f, floatArrayOf(3f, 3f), 0f)
        board.cards.filter { it.kind == WalkCard.Kind.HUNK && it.parent?.startsWith("note:") == true }.forEach { card ->
            val note = placed[card.parent] ?: return@forEach
            val root = placed[card.id] ?: return@forEach
            g2.drawLine(note.centerX.toInt(), note.y + note.height, root.centerX.toInt(), root.y)
        }
    }

    private fun anchorY(rect: Rectangle): Int = rect.y + metrics().pad + metrics().title / 2

    private fun paintEdge(
        g2: Graphics2D,
        edge: WalkEdge,
        placed: Map<String, Rectangle>,
    ) {
        val a = placed[edge.from] ?: return
        val b = placed[edge.to] ?: return
        val fromRef = board.card(edge.from)?.ref ?: return
        val toRef = board.card(edge.to)?.ref ?: return
        val links = walkthrough.linksTouching(fromRef).filter { it.other(fromRef) == toRef }
        val relation = edge.group?.relation ?: links.firstOrNull()?.relation
        val color = relation?.let(::relationColor) ?: STEP_EDGE
        val weak = links.isNotEmpty() && links.all { it.weak }
        val stacked = a.x == b.x
        val (start, end) =
            when {
                stacked -> Point2D.Double(a.maxX, anchorY(a).toDouble()) to Point2D.Double(b.maxX, anchorY(b).toDouble())
                b.x >= a.x + a.width ->
                    Point2D.Double((a.x + a.width).toDouble(), anchorY(a).toDouble()) to
                        Point2D.Double(b.x.toDouble(), anchorY(b).toDouble())
                b.x + b.width <= a.x ->
                    Point2D.Double(a.x.toDouble(), anchorY(a).toDouble()) to
                        Point2D.Double((b.x + b.width).toDouble(), anchorY(b).toDouble())
                b.y >= a.y -> Point2D.Double(a.centerX, (a.y + a.height).toDouble()) to Point2D.Double(b.centerX, b.y.toDouble())
                else -> Point2D.Double(a.centerX, a.y.toDouble()) to Point2D.Double(b.centerX, (b.y + b.height).toDouble())
            }
        val horizontal = abs(end.x - start.x) >= abs(end.y - start.y) / 4
        val bend = if (horizontal) (end.x - start.x) / 2 else 0.0
        val vbend = if (horizontal) 0.0 else (end.y - start.y) / 2
        val stackedBend = (abs(end.y - start.y) / 4).coerceIn(JBUI.scale(36).toDouble(), JBUI.scale(120).toDouble())
        val c1 = if (stacked) Point2D.Double(start.x + stackedBend, start.y) else Point2D.Double(start.x + bend, start.y + vbend)
        val c2 = if (stacked) Point2D.Double(end.x + stackedBend, end.y) else Point2D.Double(end.x - bend, end.y - vbend)
        val points = (0..SEGMENTS).map { i -> walkBezier(start, c1, c2, end, i.toDouble() / SEGMENTS) }
        val hovered = (hover as? Hit.Edge)?.edge == edge
        val width =
            JBUI
                .scale(
                    if (hovered) {
                        3
                    } else if (board.focused == edge.from || board.focused == edge.to) {
                        2
                    } else {
                        1
                    },
                ).toFloat() + 0.5f
        g2.color = color
        g2.stroke =
            if (weak || edge.group == null && links.isEmpty()) {
                BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 1f, floatArrayOf(6f, 5f), 0f)
            } else {
                BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            }
        val path =
            Path2D.Double().apply {
                moveTo(start.x, start.y)
                curveTo(c1.x, c1.y, c2.x, c2.y, end.x, end.y)
            }
        g2.draw(path)
        g2.stroke = BasicStroke(width)
        val arrowAtTo = links.any { !it.relation.symmetric && it.from == fromRef }
        val arrowAtFrom = links.any { !it.relation.symmetric && it.from == toRef }
        if (arrowAtTo) arrow(g2, points[SEGMENTS - 1], end)
        if (arrowAtFrom) arrow(g2, points[1], start)
        val label =
            edge.group?.label ?: links.firstOrNull()?.let { link ->
                WalkGroupKey(
                    link.relation,
                    if (link.relation.symmetric) {
                        dev.insight.diff.walk.LinkDirection.SYMMETRIC
                    } else if (link.from ==
                        fromRef
                    ) {
                        dev.insight.diff.walk.LinkDirection.OUTGOING
                    } else {
                        dev.insight.diff.walk.LinkDirection.INCOMING
                    },
                ).label
            } ?: "in step"
        if (smallFont.size2D * zoom >= MIN_TEXT_SIZE) {
            val mid = points[SEGMENTS / 2]
            g2.font = smallFont
            val fm = g2.fontMetrics
            // Only the relation: the reason is in the opened card's caption and the arrow's tooltip.
            val w = fm.stringWidth(label) + JBUI.scale(8)
            val h = fm.height
            val box = Rectangle((mid.x - w / 2).toInt(), (mid.y - h / 2).toInt(), w, h)
            g2.color = CANVAS_BACKGROUND
            g2.fillRoundRect(box.x, box.y, box.width, box.height, h, h)
            g2.color = color
            g2.drawString(label, box.x + JBUI.scale(4), box.y + fm.ascent)
        }
        val xs = points.map { it.x }
        val ys = points.map { it.y }
        val bounds =
            Rectangle(
                xs.min().toInt() - 6,
                ys.min().toInt() - 6,
                (xs.max() - xs.min()).toInt() + 12,
                (ys.max() - ys.min()).toInt() + 12,
            )
        hits += Hit.Edge(edge, points, bounds)
    }

    private fun arrow(
        g2: Graphics2D,
        from: Point2D.Double,
        to: Point2D.Double,
    ) {
        val angle = atan2(to.y - from.y, to.x - from.x)
        val size = JBUI.scale(8).toDouble()
        val head =
            Path2D.Double().apply {
                moveTo(to.x, to.y)
                lineTo(to.x - size * Math.cos(angle - 0.45), to.y - size * Math.sin(angle - 0.45))
                lineTo(to.x - size * Math.cos(angle + 0.45), to.y - size * Math.sin(angle + 0.45))
                closePath()
            }
        g2.fill(head)
    }

    private fun cardFrame(
        g2: Graphics2D,
        rect: Rectangle,
        fill: Color,
        border: Color,
        focused: Boolean,
    ) {
        val arc = JBUI.scale(10).toDouble()
        val shape = RoundRectangle2D.Double(rect.x.toDouble(), rect.y.toDouble(), rect.width.toDouble(), rect.height.toDouble(), arc, arc)
        g2.color = fill
        g2.fill(shape)
        g2.color = if (focused) FOCUS_BORDER else border
        g2.stroke = BasicStroke(JBUI.scale(if (focused) 2 else 1).toFloat())
        g2.draw(shape)
    }

    private fun paintHunk(
        g2: Graphics2D,
        card: WalkCard,
        rect: Rectangle,
        hunk: WalkHunk,
    ) {
        val m = metrics()
        val status = walkthrough.statusOf(hunk.id)
        val focused = board.focused == card.id
        hits += Hit.Card(card.id, rect)
        cardFrame(g2, rect, codeBackground(), JBColor.border(), focused)
        g2.color = statusColor(status)
        g2.fillRect(rect.x + 1, rect.y + JBUI.scale(6), JBUI.scale(4), rect.height - JBUI.scale(12))
        val text = uiFont.size2D * zoom >= MIN_TEXT_SIZE
        val left = rect.x + m.pad
        val right = rect.x + rect.width - m.pad
        var y = rect.y + m.pad
        // Title row: the status chip and counts on the right, the path in what is left.
        g2.font = smallFont
        val statusText = walkStatusLabel(status)
        val chipWidth = m.small.stringWidth(statusText) + JBUI.scale(12)
        val chip =
            Rectangle(
                right - chipWidth,
                y + (m.title - m.small.height - JBUI.scale(4)) / 2,
                chipWidth,
                m.small.height + JBUI.scale(4),
            )
        g2.color = statusColor(status)
        g2.fillRoundRect(chip.x, chip.y, chip.width, chip.height, chip.height, chip.height)
        hits += Hit.Status(card.id, chip)
        val stats = "+${hunk.added} −${hunk.removed}"
        val statsWidth = m.small.stringWidth(stats)
        val chatWidth = if (actions.toggleChat != null) paintChatChip(g2, card.id, chip.x - JBUI.scale(8) - statsWidth, chip, text) else 0
        val summaryRight = chip.x - JBUI.scale(8) - statsWidth - chatWidth
        val summaryWidth = if (hasSummary(hunk.path)) paintSummaryChip(g2, card.id, hunk.path, summaryRight, chip, text) else 0
        if (text) {
            g2.font = smallFont
            g2.color = contrastTextOn(statusColor(status))
            g2.drawString(statusText, chip.x + JBUI.scale(6), chip.y + JBUI.scale(2) + m.small.ascent)
            g2.color = UIUtil.getContextHelpForeground()
            g2.drawString(stats, chip.x - JBUI.scale(8) - statsWidth, y + (m.title + m.small.ascent) / 2)
            val titleRoom = chip.x - JBUI.scale(16) - statsWidth - chatWidth - summaryWidth - left
            paintPath(
                g2,
                walkHunkTitle(hunk) + " #${hunk.index}",
                left + JBUI.scale(4),
                y + (m.title + m.ui.ascent) / 2 - JBUI.scale(1),
                titleRoom,
            )
        }
        y += m.title
        if (text) {
            g2.font = smallFont
            g2.color = UIUtil.getContextHelpForeground()
            g2.drawString(
                walkFitEnd(walkHunkPlace(hunk), right - left - JBUI.scale(4), m.small::stringWidth),
                left + JBUI.scale(4),
                y + m.small.ascent,
            )
        }
        y += m.place
        captionOf(WalkPlace(card.ref, card.parent, card.step))?.let { caption ->
            paintCaption(g2, caption, rect, y)
            y += captionBandHeight(caption)
        }
        val summaryHeight = summaryBandHeight(hunk)
        if (summaryHeight > 0) {
            paintSummary(g2, hunk, rect, y)
            y += summaryHeight
        }
        paintRows(g2, card.id, hunk, rect, y)
        val rowsOf = rowsOf(hunk)
        y += (rowsOf.lines.size + if (rowsOf.hidden > 0) 1 else 0) * m.line + JBUI.scale(6)
        paintChips(g2, card.id, hunk, status, left + JBUI.scale(4), right, y)
    }

    /**
     * Paints a hunk card's chat chip ending at [right] (before the counts), as tall as the status [chip]: outlined until a chat
     * has a question, marked while it answers and filled while it is open. Returns the room it takes, gap included.
     */
    private fun paintChatChip(
        g2: Graphics2D,
        cardId: String,
        right: Int,
        chip: Rectangle,
        text: Boolean,
    ): Int {
        val mark = actions.chatMark(cardId)
        val label =
            when {
                mark.busy -> "chat …"
                mark.started -> "chat ●"
                else -> "chat"
            }
        return paintActionChip(g2, label, right, chip, text, mark.open) { Hit.Chat(cardId, it) }
    }

    /** Paints a hunk card's summary chip ending at [right], filled while its summary is open. Returns the room it takes, gap included. */
    private fun paintSummaryChip(
        g2: Graphics2D,
        cardId: String,
        path: String,
        right: Int,
        chip: Rectangle,
        text: Boolean,
    ): Int {
        val label = if (summaries.isPending(path)) "summary …" else "summary"
        return paintActionChip(g2, label, right, chip, text, showsSummary(cardId)) { Hit.Summary(cardId, it) }
    }

    private fun paintActionChip(
        g2: Graphics2D,
        label: String,
        right: Int,
        chip: Rectangle,
        text: Boolean,
        active: Boolean,
        hit: (Rectangle) -> Hit,
    ): Int {
        val m = metrics()
        val width = m.small.stringWidth(label) + JBUI.scale(12)
        val rect = Rectangle(right - JBUI.scale(8) - width, chip.y, width, chip.height)
        val color = JBUI.CurrentTheme.Link.Foreground.ENABLED
        val hovered = hover?.rect == rect
        if (active || hovered) {
            g2.color = withAlpha(color, if (active) 60 else 35)
            g2.fillRoundRect(rect.x, rect.y, rect.width, rect.height, rect.height, rect.height)
        }
        g2.color = color
        g2.stroke = BasicStroke(1f)
        g2.drawRoundRect(rect.x, rect.y, rect.width, rect.height, rect.height, rect.height)
        if (text) {
            g2.font = smallFont
            g2.drawString(label, rect.x + JBUI.scale(6), rect.y + JBUI.scale(2) + m.small.ascent)
        }
        hits += hit(rect)
        return width + JBUI.scale(8)
    }

    /**
     * Paints a hunk card's caption band at [top]: its part of the step's story, or why the card it was opened from links to
     * it. The lead (step id or relation) is muted; an accent on the left takes the step's or the relation's colour.
     */
    private fun paintCaption(
        g2: Graphics2D,
        caption: WalkCaption,
        rect: Rectangle,
        top: Int,
    ) {
        val m = metrics()
        val boxHeight = captionBandHeight(caption) - JBUI.scale(4)
        val accent = caption.relation?.let(::relationColor) ?: STEP_CHIP
        g2.color = ColorUtil.mix(codeBackground(), accent, 0.08)
        g2.fillRect(rect.x + JBUI.scale(5), top, rect.width - JBUI.scale(6), boxHeight)
        g2.color = accent
        g2.fillRect(rect.x + m.pad, top + JBUI.scale(3), JBUI.scale(2), boxHeight - JBUI.scale(6))
        val textLeft = rect.x + m.pad + JBUI.scale(8)
        val textTop = top + JBUI.scale(5)
        val lines = captionLines(caption)
        if (uiFont.size2D * zoom < MIN_TEXT_SIZE) {
            g2.color = SKETCH_TEXT
            lines.forEachIndexed { index, line ->
                g2.fillRect(textLeft, textTop + index * m.ui.height + m.ui.height / 3, m.ui.stringWidth(line), maxOf(1, m.ui.height / 3))
            }
            return
        }
        g2.font = uiFont
        lines.forEachIndexed { index, line ->
            val baseline = textTop + index * m.ui.height + m.ui.ascent
            if (index == 0 && line.startsWith(caption.lead)) {
                g2.color = UIUtil.getContextHelpForeground()
                g2.drawString(caption.lead, textLeft, baseline)
                g2.color = UIUtil.getLabelForeground()
                g2.drawString(line.substring(caption.lead.length), textLeft + m.ui.stringWidth(caption.lead), baseline)
            } else {
                g2.color = UIUtil.getLabelForeground()
                g2.drawString(line, textLeft, baseline)
            }
        }
    }

    private fun paintSummary(
        g2: Graphics2D,
        hunk: WalkHunk,
        rect: Rectangle,
        top: Int,
    ) {
        val m = metrics()
        val bandHeight = summaryBandHeight(hunk)
        if (bandHeight <= 0) return
        val boxHeight = bandHeight - JBUI.scale(4)
        g2.color = ColorUtil.mix(codeBackground(), JBUI.CurrentTheme.Link.Foreground.ENABLED, 0.07)
        g2.fillRect(rect.x + JBUI.scale(5), top, rect.width - JBUI.scale(6), boxHeight)
        g2.color = ColorUtil.withAlpha(JBColor.border(), 0.5)
        g2.drawLine(rect.x + JBUI.scale(5), top + boxHeight, rect.x + rect.width - JBUI.scale(2), top + boxHeight)
        val textLeft = rect.x + m.pad + JBUI.scale(4)
        val textRight = rect.x + rect.width - m.pad - JBUI.scale(4)
        val textWidth = textRight - textLeft
        val textTop = top + JBUI.scale(6)
        if (uiFont.size2D * zoom < MIN_TEXT_SIZE) {
            val count = summaryLineCount(hunk.path, textWidth)
            g2.color = SKETCH_TEXT
            val barHeight = maxOf(1, m.ui.height / 3)
            repeat(count) { index ->
                g2.fillRect(textLeft, textTop + index * m.ui.height + m.ui.height / 3, textWidth * 3 / 4, barHeight)
            }
            return
        }
        val content = summaryLinks?.content(hunk.path)
        if (content != null) {
            g2.font = uiFont
            paintLinkedText(g2, content, textLeft, textRight, textTop) { link, linkRect ->
                Hit.SummaryLink(hunk.path, link, linkRect)
            }
            return
        }
        val text = summaries.text(hunk.path)
        if (text != null) {
            g2.font = uiFont
            g2.color = UIUtil.getLabelForeground()
            m.wrap(text, textWidth, plain = true).forEachIndexed { index, line ->
                g2.drawString(line, textLeft, textTop + index * m.ui.height + m.ui.ascent)
            }
            return
        }
        if (summaries.isPending(hunk.path)) {
            g2.font = uiFont.deriveFont(Font.ITALIC)
            g2.color = UIUtil.getContextHelpForeground()
            g2.drawString(SUMMARIZING_TEXT, textLeft, textTop + m.ui.ascent)
        }
    }

    private fun paintPath(
        g2: Graphics2D,
        path: String,
        x: Int,
        baseline: Int,
        room: Int,
    ) {
        val m = metrics()
        val name = path.substringAfterLast('/')
        val folder = path.dropLast(name.length)
        val nameWidth = m.bold.stringWidth(name)
        g2.font = uiFont.deriveFont(Font.BOLD)
        g2.color = UIUtil.getLabelForeground()
        if (nameWidth >= room) {
            g2.drawString(walkFitEnd(name, room, m.bold::stringWidth), x, baseline)
            return
        }
        g2.font = uiFont
        g2.color = UIUtil.getContextHelpForeground()
        val folderText = walkFitStart(folder, room - nameWidth, m.ui::stringWidth)
        g2.drawString(folderText, x, baseline)
        g2.font = uiFont.deriveFont(Font.BOLD)
        g2.color = UIUtil.getLabelForeground()
        g2.drawString(name, x + m.ui.stringWidth(folderText), baseline)
    }

    private fun paintRows(
        g2: Graphics2D,
        cardId: String,
        hunk: WalkHunk,
        rect: Rectangle,
        top: Int,
    ) {
        val m = metrics()
        val rows = rowsOf(hunk)
        val rowSpans = highlights?.rowSpans(hunk.id, rows.block)
        val sketch = codeFont.size2D * zoom < MIN_TEXT_SIZE
        val clip = g2.create() as Graphics2D
        try {
            clip.clipRect(rect.x + 1, top, rect.width - 2, (rows.lines.size + 1) * m.line)
            clip.font = codeFont
            val textX = rect.x + m.pad + m.gutter
            rows.lines.forEachIndexed { index, line ->
                val y = top + index * m.line
                val row = Rectangle(rect.x + 1, y, rect.width - 2, m.line)
                hits += Hit.Row(cardId, line, row)
                rowTint(line.kind)?.let {
                    clip.color = it
                    clip.fillRect(row.x, row.y, row.width, row.height)
                }
                if (sketch) {
                    clip.color = SKETCH_TEXT
                    val length = minOf(line.text.trimEnd().length, 84) * m.char
                    clip.fillRect(textX, y + m.line / 3, length, maxOf(1, m.line / 3))
                    return@forEachIndexed
                }
                clip.color = UIUtil.getContextHelpForeground()
                line.old?.let { clip.drawString(it.toString().padStart(4), rect.x + m.pad, y + m.code.ascent) }
                line.new?.let { clip.drawString(it.toString().padStart(4), rect.x + m.pad + m.char * 5, y + m.code.ascent) }
                var x = textX
                val plain = codeForeground(line.kind)
                wallSegments(line.text, rowSpans?.getOrNull(index)).forEach { (piece, style) ->
                    clip.color = style?.color ?: plain
                    clip.font = if (style == null || style.fontStyle == Font.PLAIN) codeFont else codeFont.deriveFont(style.fontStyle)
                    clip.drawString(piece, x, y + m.code.ascent)
                    x += clip.fontMetrics.stringWidth(piece)
                }
                clip.font = codeFont
            }
            if (rows.hidden > 0 && !sketch) {
                clip.font = smallFont
                clip.color = UIUtil.getContextHelpForeground()
                clip.drawString(
                    "… ${rows.hidden} more rows · double-click to open the diff",
                    textX,
                    top + rows.lines.size * m.line + m.code.ascent,
                )
            }
        } finally {
            clip.dispose()
        }
    }

    private fun paintChips(
        g2: Graphics2D,
        cardId: String,
        hunk: WalkHunk,
        status: HunkStatus,
        left: Int,
        right: Int,
        top: Int,
    ) {
        val m = metrics()
        val text = smallFont.size2D * zoom >= MIN_TEXT_SIZE
        g2.font = smallFont
        val height = m.small.height + JBUI.scale(4)
        val groups = walkthrough.linksOf(hunk.id)
        val steps = backSteps(hunk.id)
        if (groups.isEmpty() && steps.isEmpty()) {
            if (text) {
                g2.color = UIUtil.getContextHelpForeground()
                g2.drawString(
                    if (status ==
                        HunkStatus.PENDING
                    ) {
                        "Not walked yet"
                    } else {
                        "No links"
                    },
                    left,
                    top + JBUI.scale(2) + m.small.ascent,
                )
            }
            return
        }
        val unopened = groups.sumOf { board.remaining(it) }
        val openAllWidth = if (groups.size > 1 && unopened > 0) m.small.stringWidth(OPEN_ALL) + JBUI.scale(14) else 0
        var x = left
        val limit = right - openAllWidth - JBUI.scale(6)

        fun chip(
            label: String,
            color: Color,
            filled: Boolean,
            dashed: Boolean,
            hit: (Rectangle) -> Hit,
        ): Boolean {
            val width = m.small.stringWidth(label) + JBUI.scale(14)
            if (x + width > limit) return false
            val rect = Rectangle(x, top, width, height)
            val hovered = hover?.rect == rect
            if (filled || hovered) {
                g2.color = withAlpha(color, if (hovered) 70 else 40)
                g2.fillRoundRect(rect.x, rect.y, rect.width, rect.height, height, height)
            }
            g2.color = color
            g2.stroke =
                if (dashed) {
                    BasicStroke(
                        1f,
                        BasicStroke.CAP_ROUND,
                        BasicStroke.JOIN_ROUND,
                        1f,
                        floatArrayOf(3f, 3f),
                        0f,
                    )
                } else {
                    BasicStroke(1f)
                }
            g2.drawRoundRect(rect.x, rect.y, rect.width, rect.height, height, height)
            if (text) g2.drawString(label, rect.x + JBUI.scale(7), rect.y + JBUI.scale(2) + m.small.ascent)
            hits += hit(rect)
            x += width + JBUI.scale(6)
            return true
        }
        // Steps first, so a card can always lead back to the story it is part of.
        for (step in steps) {
            val label = if (step.rootHunk == hunk.id) "step ${step.id} note" else "in step ${step.id}"
            if (step.rootHunk == hunk.id && board.stepShownFor(cardId, step)) continue
            if (!chip(label, STEP_CHIP, board.stepShownFor(cardId, step), false) { Hit.Step(cardId, step.id, it) }) break
        }
        for (group in groups) {
            val key = group.key
            val opened = board.opened(cardId, key)
            val color = relationColor(group.relation)
            if (!chip(walkChipLabel(group), color, opened, group.links.all { it.weak }) { Hit.Chip(cardId, key, it) }) break
            val remaining = board.remaining(group)
            if (opened && remaining > 0 && !chip(walkMoreLabel(remaining), color, false, false) { Hit.More(cardId, key, it) }) break
        }
        if (openAllWidth > 0) {
            x = right - openAllWidth
            chip(OPEN_ALL, UIUtil.getLabelForeground(), false, false) { Hit.OpenAll(cardId, it) }
        }
    }

    private fun paintNote(
        g2: Graphics2D,
        card: WalkCard,
        rect: Rectangle,
    ) {
        val m = metrics()
        val step = walkthrough.step(card.ref) ?: return
        hits += Hit.Card(card.id, rect)
        cardFrame(g2, rect, NOTE_BACKGROUND, NOTE_BORDER, board.focused == card.id)
        if (uiFont.size2D * zoom < MIN_TEXT_SIZE) return
        val left = rect.x + m.pad
        val right = rect.x + rect.width - m.pad
        var y = rect.y + m.pad
        val badge =
            when (step.kind) {
                WalkStepKind.CHAIN -> "Step ${step.id}"
                WalkStepKind.STANDALONE -> "Standalone ${step.id}"
                WalkStepKind.UNLINKED -> "Not linked"
            }
        g2.font = smallFont
        g2.color = UIUtil.getContextHelpForeground()
        val badgeWidth = m.small.stringWidth(badge)
        g2.drawString(badge, right - badgeWidth, y + (m.title + m.small.ascent) / 2)
        g2.font = uiFont.deriveFont(Font.BOLD)
        g2.color = if (step.kind == WalkStepKind.UNLINKED) statusColor(HunkStatus.UNLINKED) else UIUtil.getLabelForeground()
        g2.drawString(
            walkFitEnd(step.title, right - left - badgeWidth - JBUI.scale(12), m.bold::stringWidth),
            left,
            y + (m.title + m.ui.ascent) / 2,
        )
        y += m.title
        g2.font = uiFont
        g2.color = UIUtil.getLabelForeground()
        val room = (rect.height - m.pad * 2 - m.title - m.chips - JBUI.scale(4)) / m.ui.height
        val content = noteLinks?.content(step.id)
        val maxLines = room.coerceAtLeast(1)
        if (content == null) {
            noteLines(step.id, maxLines).forEach { line ->
                g2.drawString(line, left, y + m.ui.ascent)
                y += m.ui.height
            }
        } else {
            paintLinkedText(g2, content, left, right, y, maxLines) { link, linkRect ->
                Hit.NoteLink(step.id, link, linkRect)
            }
        }
        val top = rect.y + rect.height - m.pad - m.chips + JBUI.scale(4)
        g2.font = smallFont
        val others = step.hunks.size - 1
        val remaining = board.remaining(step)
        if (others <= 0) return
        if (remaining > 0) {
            val label =
                "open ${if (board.stepOpened(step.id)) walkMoreLabel(remaining).removePrefix("show ") else "$remaining"} " +
                    "change${if (remaining == 1) "" else "s"} of this step"
            val width = m.small.stringWidth(label) + JBUI.scale(14)
            val chip = Rectangle(left, top, width, m.small.height + JBUI.scale(4))
            g2.color = if (hover?.rect == chip) withAlpha(NOTE_BORDER, 90) else withAlpha(NOTE_BORDER, 40)
            g2.fillRoundRect(chip.x, chip.y, chip.width, chip.height, chip.height, chip.height)
            g2.color = UIUtil.getLabelForeground()
            g2.drawString(label, chip.x + JBUI.scale(7), chip.y + JBUI.scale(2) + m.small.ascent)
            hits += Hit.StepMore(step.id, chip)
        } else {
            g2.color = UIUtil.getContextHelpForeground()
            g2.drawString("All ${step.hunks.size} changes of this step are on the canvas", left, top + JBUI.scale(2) + m.small.ascent)
        }
    }

    private fun paintLinkedText(
        g2: Graphics2D,
        content: WalkNoteContent,
        left: Int,
        right: Int,
        top: Int,
        maxLines: Int = Int.MAX_VALUE,
        hit: (ReportLink, Rectangle) -> Hit,
    ) {
        val fm = metrics().ui
        val lines = metrics().linkedWrap(content.text, right - left)
        lines.take(maxLines).forEachIndexed { index, line ->
            val y = top + index * fm.height
            val baseline = y + fm.ascent
            var start = 0
            for (span in lineLinkSpans(line, content.links)) {
                val x = left + fm.stringWidth(line.text.substring(0, span.startCol))
                val end = left + fm.stringWidth(line.text.substring(0, span.endCol))
                g2.color = UIUtil.getLabelForeground()
                g2.drawString(line.text.substring(start, span.startCol), left + fm.stringWidth(line.text.take(start)), baseline)
                g2.color = JBUI.CurrentTheme.Link.Foreground.ENABLED
                g2.drawString(line.text.substring(span.startCol, span.endCol), x, baseline)
                g2.drawLine(x, baseline + 1, end - 1, baseline + 1)
                hits += hit(span.match.link, Rectangle(x, y, end - x, fm.height))
                start = span.endCol
            }
            g2.color = UIUtil.getLabelForeground()
            val tail = line.text.substring(start) + if (index == maxLines - 1 && lines.size > maxLines) "…" else ""
            g2.drawString(tail, left + fm.stringWidth(line.text.take(start)), baseline)
        }
    }

    private fun codeBackground(): Color =
        try {
            EditorColorsManager.getInstance().globalScheme.defaultBackground
        } catch (e: Exception) {
            UIUtil.getPanelBackground()
        }

    private fun codeForeground(kind: WallLine.Kind): Color =
        when (kind) {
            WallLine.Kind.HUNK, WallLine.Kind.NOTE -> UIUtil.getContextHelpForeground()
            else ->
                try {
                    EditorColorsManager.getInstance().globalScheme.defaultForeground
                } catch (
                    e: Exception,
                ) {
                    UIUtil.getLabelForeground()
                }
        }

    private fun rowTint(kind: WallLine.Kind): Color? =
        when (kind) {
            WallLine.Kind.ADDED -> ADDED
            WallLine.Kind.REMOVED -> REMOVED
            else -> null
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
        const val SEGMENTS = 24
        const val MIN_TEXT_SIZE = 4.5f
        const val MAX_TOOLTIP_REASONS = 12
        const val WRAP_CACHE_SIZE = 512

        /** Lines of a card caption before it is cut; the tooltip and chats keep the whole note. */
        const val CAPTION_LINES = 3
        const val OPEN_ALL = "open all"
        const val SUMMARIZING_TEXT = "Summarizing this file…"
        val CANVAS_BACKGROUND = JBColor(0xF2F3F5, 0x1E1F22)
        val NOTE_BACKGROUND = JBColor(0xFFF8E1, 0x3A3524)
        val NOTE_BORDER = JBColor(0xE0C46C, 0x8C7A3C)

        /** Step chips on hunk cards: the note colour, dark enough for text. */
        val STEP_CHIP = JBColor(0xA0822A, 0xC8AE5C)
        val FOCUS_BORDER = JBColor(0x3574F0, 0x548AF7)
        val STEP_EDGE = JBColor(0x9A9A9A, 0x7A7A7A)
        val SKETCH_TEXT = JBColor(0xC0C0C0, 0x606060)
        val ADDED = JBColor(0xDDF5E3, 0x2D4535)
        val REMOVED = JBColor(0xF9DEDE, 0x4D3134)

        fun statusColor(status: HunkStatus): Color =
            when (status) {
                HunkStatus.LINKED -> JBColor(0x3F9E5A, 0x5FB878)
                HunkStatus.COVERED -> JBColor(0x5A9BD5, 0x4F86B0)
                HunkStatus.STANDALONE -> JBColor(0x9575CD, 0x8E7CC3)
                HunkStatus.UNLINKED -> JBColor(0xE0902A, 0xC08A2A)
                HunkStatus.PENDING -> JBColor(0xA8A8A8, 0x5E5E5E)
            }

        fun relationColor(relation: WalkRelation): Color =
            when (relation) {
                WalkRelation.CAUSES -> JBColor(0x3574F0, 0x548AF7)
                WalkRelation.SAME_EDIT -> JBColor(0x8A6FC9, 0x9D86D9)
                WalkRelation.TESTS -> JBColor(0x2E9E59, 0x57B579)
                WalkRelation.DOCUMENTS -> JBColor(0xC77D1A, 0xD69A45)
                WalkRelation.RELATED -> JBColor(0x8C8C8C, 0x9A9A9A)
            }
    }
}

private fun withAlpha(
    color: Color,
    alpha: Int,
): Color = Color(color.red, color.green, color.blue, alpha.coerceIn(0, 255))
