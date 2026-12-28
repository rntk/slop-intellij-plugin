package dev.insight.diff

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.codereview.DeepTopicsZoom
import dev.insight.model.ReviewFile
import dev.insight.review.ui.CameraKeys
import dev.insight.review.ui.DocumentCamera
import dev.insight.ui.UiMotion
import dev.insight.ui.accessibleAs
import dev.insight.ui.firstFocus
import dev.insight.ui.itemAnnouncement
import dev.insight.ui.useCtrlTabTraversal
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseWheelEvent
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Timer
import kotlin.math.abs

/** All moves touching a file, grouped once per counterpart even for two-way exchanges. */
internal class DocumentFile(
    val path: String,
    val blocks: List<MovedBlock>,
) {
    val moved = blocks.sumOf { it.lines }
    val related = blocks.groupBy { if (it.from == path) it.to else it.from }
}

internal fun CodeMoves.documentFiles(): List<DocumentFile> {
    val byPath = linkedMapOf<String, MutableList<MovedBlock>>()
    for (block in blocks) {
        byPath.getOrPut(block.from) { mutableListOf() } += block
        byPath.getOrPut(block.to) { mutableListOf() } += block
    }
    return byPath
        .map { (path, blocks) -> DocumentFile(path, blocks) }
        .sortedWith(compareByDescending<DocumentFile> { it.moved }.thenBy { it.path })
}

/** What the reader was looking at, which Back returns to as one step. */
internal class MovesPlace(
    val cameras: MovesCameras,
    val selected: MovedBlock?,
)

/** Where readers are in the moves document, kept by the host so a view built again opens where the last one was. */
internal class MovesDocumentState {
    var mainPath: String? = null
        private set
    var selected: MovedBlock? = null
    var cameras: MovesCameras? = null
    val history = ArrayDeque<MovesPlace>()
    var scrollTogether = true

    /** The files the [cameras] and [history] were laid out for, with hashes of their patches so none is kept alive. */
    private var layout: List<Pair<String, Int?>>? = null

    /** Shows another file, from its start. */
    fun choose(path: String?) {
        if (path != mainPath) open(path, null)
    }

    /** Shows [path] afresh, opening at the move of [block], or at its first move when null. */
    fun open(
        path: String?,
        block: MovedBlock?,
    ) {
        mainPath = path
        selected = block
        forgetPlaces()
    }

    /**
     * Tells which files [mainPath] is about to be shown with. Places in documents that were put together differently mean
     * nothing in these, so they are dropped, and the view opens at the [selected] move if it is still there.
     */
    fun layOut(
        document: DocumentFile,
        files: Map<String, ReviewFile>,
    ) {
        val next = (listOf(document.path) + document.related.keys).map { it to files[it]?.patch?.hashCode() }
        if (next == layout) return
        layout = next
        forgetPlaces()
    }

    private fun forgetPlaces() {
        cameras = null
        history.clear()
    }
}

/**
 * The selected file on the left, related files on the right, and directional ribbons between the moved
 * blocks. Both documents share their zoom, and scroll together unless the reader turns that off. Clicking a move flies
 * both so that its first rows stand at the same height; clicking it again, or Back, returns.
 *
 * This panel owns both cameras: the panes report where the reader wants to go, and it moves them in step.
 */
internal class MovesDocumentPanel(
    project: Project?,
    document: DocumentFile,
    files: Map<String, ReviewFile>,
    private val state: MovesDocumentState,
    private val actions: MovesDocumentActions,
) : JPanel(null),
    MovesPaneHost,
    MovesGutterHost,
    Disposable {
    private val main = MovesDocumentPane.FileEntry(document.path, files[document.path], document.blocks)
    override val items =
        document.blocks
            .sortedBy { main.rows.getValue(it).first ?: Int.MAX_VALUE }
            .mapIndexed { index, block -> MoveItem(index, block, block.to == document.path) }
    val relatedPane =
        MovesDocumentPane(
            MoveSide.RELATED,
            items.map { it.path(MoveSide.RELATED) }.distinct().map { path ->
                MovesDocumentPane.FileEntry(path, files[path], document.related.getValue(path))
            },
            items,
            project,
            actions,
            this,
        )
    val mainPane = MovesDocumentPane(MoveSide.MAIN, listOf(main), items, project, actions, this)
    val gutter = MovesDocumentGutter(this, actions.context)
    private val mainView = mainPane.withScrollbars(verticalOnLeft = true)
    private val relatedView = relatedPane.withScrollbars()

    /** Where both cameras are or are flying to; what the panes show of it is [shown]. */
    private var cameras = state.cameras ?: overview()
    private var selected: Int? = state.selected?.let { block -> items.firstOrNull { it.block == block }?.index }
    internal val hover =
        MovesHover({ relatedPane.pointedMove() ?: mainPane.pointedMove() ?: gutter.pointedMove() }, ::highlightChanged)

    /** How strongly each move is painted now, and what it fades from while [fade] runs. */
    private var strengths = items.map { MoveEmphasis.IDLE.strength }
    private var fadeFrom = strengths
    private var fadeStarted = 0L
    private val fade = Timer(1000 / 60) { fadeStep() }.apply { isCoalesce = true }

    /** The checks as last read for each move; kept because they are asked for in every frame. */
    private var checked: List<MoveCheck?> = readChecks()
    private var flight: MovesFlight? = null
    private var flightStarted = 0L
    private val timer = Timer(1000 / 60) { tick() }.apply { isCoalesce = true }

    /** Set until the move to open at could be aligned, which needs the panes' sizes. */
    private var opening = state.cameras == null
    private var gutterScroll = false
    private var lastFocused = mainPane
    private val selectionListeners = mutableListOf<() -> Unit>()

    internal val keys =
        CameraKeys(
            this,
            listOf(
                Triple("moves-document-next", listOf("N", "TAB")) { step(1) },
                Triple("moves-document-previous", listOf("P", "shift TAB")) { step(-1) },
                Triple("moves-document-align", listOf("ENTER", "SPACE")) { activateCurrent() },
                Triple("moves-document-open", listOf("F4")) { openInView(actions) },
                Triple("moves-document-viewed", listOf("V")) { toggleViewed() },
            ),
        )

    init {
        name = "moves-document-panel"
        isOpaque = true
        background = UIUtil.getPanelBackground()
        add(mainView)
        add(gutter)
        add(relatedView)
        keys.target = mainPane
        // Tab steps through the moves; the panes inherit these traversal keys.
        useCtrlTabTraversal()
        firstFocus { mainPane }
        for (pane in panes()) {
            pane.addFocusListener(
                object : FocusAdapter() {
                    override fun focusGained(e: FocusEvent) {
                        lastFocused = pane
                        keys.target = pane
                    }
                },
            )
        }
        selectionChanged()
    }

    private fun panes() = listOf(mainPane, relatedPane)

    private fun pane(side: MoveSide) = if (side == MoveSide.MAIN) mainPane else relatedPane

    override fun doLayout() {
        val gutterWidth = JBUI.scale(GUTTER_WIDTH).coerceAtMost(width / 3)
        val left = (width - gutterWidth) / 2
        mainView.setBounds(0, 0, left, height)
        gutter.setBounds(left, 0, gutterWidth, height)
        relatedView.setBounds(left + gutterWidth, 0, width - left - gutterWidth, height)
        mainView.doLayout()
        relatedView.doLayout()
        if (!sized()) return
        if (opening) {
            opening = false
            place(overview())
            if (items.isNotEmpty()) align(selected ?: 0, null, null)
        } else if (flight == null) {
            place(cameras)
        }
        gutter.refresh()
    }

    private fun sized() = panes().all { it.width > 0 && it.height > 0 }

    // Cameras

    private fun overview() = MovesCameras(START, START)

    private fun last(zoom: Double): (MoveSide) -> Double = { side -> pane(side).last(zoom) }

    private fun shown(at: MovesCameras = cameras): MovesCameras {
        val inside = MovesScrolling.shown(at, last(at.zoom))
        return inside.map { side, camera -> pane(side).within(camera) }
    }

    private fun settled(
        at: MovesCameras,
        together: Boolean = state.scrollTogether,
    ): MovesCameras {
        val limited = MovesScrolling.limit(at, together, last(at.zoom))
        // Only the ys may lie outside their documents.
        return limited.map { side, camera -> camera.copy(x = pane(side).within(camera).x) }
    }

    /** Shows [next] at once, ending a flight. */
    private fun place(next: MovesCameras) {
        flight = null
        timer.stop()
        remember(settled(next))
        showInPanes(shown())
        hover.viewMoved()
        gutter.settled()
    }

    private fun remember(next: MovesCameras) {
        cameras = next
        // A panel that never had a size has not shown anything worth coming back to.
        if (!opening) state.cameras = next
    }

    private fun showInPanes(at: MovesCameras) {
        panes().forEach { it.place(at[it.side]) }
        gutter.refresh()
    }

    private fun fly(next: MovesCameras) {
        val from = MovesCameras(pane(MoveSide.LEFT).camera, pane(MoveSide.RIGHT).camera)
        remember(settled(next))
        val to = shown()
        if (from == to || !panes().all { it.animates() } || !sized()) {
            place(cameras)
            return
        }
        flight = MovesFlight(from, to, relatedPane.width.toDouble(), viewHeight.toDouble())
        flightStarted = System.nanoTime()
        hover.viewMoved()
        panes().forEach { it.historyChanged() }
        timer.start()
    }

    private fun tick() {
        val flight = flight
        if (flight == null) {
            timer.stop()
            return
        }
        val progress = (System.nanoTime() - flightStarted) / 1e6 / flight.durationMs
        if (progress >= 1) place(cameras) else showInPanes(flight.at(progress))
    }

    /** Whether both documents are flying; for tests. */
    internal val isFlying: Boolean get() = flight != null

    override fun cameraOf(side: MoveSide): DocumentCamera = shown()[side]

    override fun move(
        pane: MovesDocumentPane,
        next: DocumentCamera,
        fly: Boolean,
    ) {
        val side = pane.side
        // A flown-to camera was computed from where the pane is heading, others from what it shows.
        val from = if (fly) cameraOf(side) else pane.camera
        if (next == from) {
            // Resized: what fits may have changed.
            if (flight == null && sized()) place(cameras)
            return
        }
        val together = state.scrollTogether || gutterScroll
        val moved =
            if (abs(next.zoom / from.zoom - 1) > ZOOM_EPSILON) {
                // The gesture as a zoom around a screen point, applied to where both documents are heading.
                val gain = 1 / from.zoom - 1 / next.zoom
                val zoom = DeepTopicsZoom.clamp(cameras.zoom * next.zoom / from.zoom)
                MovesScrolling.zoom(cameras, (next.x - from.x) / gain, (next.y - from.y) / gain, zoom)
            } else {
                val sideways = cameras.with(side, cameras[side].let { it.copy(x = it.x + next.x - from.x) })
                MovesScrolling.scroll(sideways, side, next.y - from.y, together, last(cameras.zoom))
            }
        if (fly) fly(moved) else place(moved)
    }

    override fun moveToEnd(
        side: MoveSide,
        last: Boolean,
    ) {
        val goal = if (last) pane(side).endY(cameras.zoom) else 0.0
        val from = if (last) cameras else cameras.with(side, cameras[side].copy(x = 0.0))
        fly(MovesScrolling.scroll(from, side, goal - cameras[side].y, state.scrollTogether, last(cameras.zoom)))
    }

    /** Turns scrolling together on from where both documents are now, or off. */
    fun setScrollTogether(together: Boolean) {
        val now = shown()
        state.scrollTogether = together
        remember(now)
    }

    /** Carries the reader's place over from [old], the same documents as laid out with other fonts. */
    fun carryPlaces(old: MovesDocumentPanel) {
        fun carried(at: MovesCameras) = at.map { side, camera -> pane(side).carried(old.pane(side), camera, old.selected) }
        val history = state.history.map { MovesPlace(carried(it.cameras), it.selected) }
        state.history.clear()
        state.history.addAll(history)
        remember(carried(old.cameras))
    }

    // Back

    override fun canGoBack(): Boolean = state.history.isNotEmpty()

    override fun goBack() {
        val place = state.history.removeLastOrNull() ?: return
        hover.clear()
        select(place.selected?.let { block -> items.firstOrNull { it.block == block }?.index })
        fly(place.cameras)
        panes().forEach { it.historyChanged() }
    }

    /** Flies to [next] as a step that Back undoes, if it leads anywhere. */
    private fun jump(
        next: MovesCameras,
        select: Int? = selected,
    ) {
        val from = MovesPlace(cameras, selected?.let { items[it].block })
        if (shown(settled(next)) != shown()) {
            state.history.addLast(from)
            while (state.history.size > MAX_HISTORY) state.history.removeFirst()
        }
        // The chosen move is what counts now, not what the pointer was on.
        hover.clear()
        select(select)
        fly(next)
        panes().forEach { it.historyChanged() }
    }

    override fun focus(
        side: MoveSide,
        camera: DocumentCamera,
    ) {
        val now = shown()
        val zoomed = abs(camera.zoom / now.zoom - 1) > ZOOM_EPSILON
        val base = if (state.scrollTogether) cameras else now
        val dy = camera.y - now[side].y
        val other = base[side.other]
        val followed =
            DocumentCamera(
                camera.zoom,
                MovesAlignment.alignedX(other, camera.zoom),
                if (state.scrollTogether || zoomed) other.y + dy else other.y,
            )
        val led = camera.copy(y = base[side].y + dy)
        jump(base.with(side, led).with(side.other, followed))
    }

    // Moves

    /** Selects move [index] and brings its first rows to the same height, near [clickY] or its end on [side] if in view. */
    fun align(
        index: Int,
        side: MoveSide?,
        clickY: Double?,
    ) {
        val item = items.getOrNull(index) ?: return
        val left = pane(MoveSide.LEFT).spanOf(item.index) ?: return
        val right = pane(MoveSide.RIGHT).spanOf(item.index) ?: return
        val now = shown()
        val zoom = DeepTopicsZoom.clamp(maxOf(now.zoom, DeepTopicsZoom.FOCUS))
        val lookedAt =
            (side ?: MoveSide.MAIN)
                .let { listOf(it, it.other) }
                .firstOrNull { pane(it).endOf(index, now[it])?.edge == null }
        val row = lookedAt?.let { spanOf(index, it).toScreen(now[it]).top }
        val lowest = relatedPane.clearTop(zoom)
        val tallest = maxOf(left.height, right.height) * zoom
        val clicked = clickY.takeIf { lookedAt == side }
        val room = viewHeight * if (clicked != null) CLICKED_ROOM else ALIGNED_ROOM
        val y = MovesAlignment.preferredY(row, clicked, zoom / now.zoom, lowest, viewHeight - minOf(tallest, room))
        jump(MovesAlignment.align(now, left.top, right.top, y, zoom), index)
    }

    private fun spanOf(
        index: Int,
        side: MoveSide,
    ): MoveSpan = pane(side).spanOf(index)!!

    /** Whether move [index] is selected with both ends at the same height and readable. */
    internal fun isAligned(index: Int): Boolean {
        if (selected != index || cameras.zoom < DeepTopicsZoom.FOCUS - ZOOM_EPSILON) return false
        return MovesAlignment.isAligned(shown(), spanOf(index, MoveSide.LEFT).top, spanOf(index, MoveSide.RIGHT).top)
    }

    override fun activate(
        index: Int,
        side: MoveSide,
        y: Double,
    ) {
        if (isAligned(index)) goBack() else align(index, side, y)
    }

    override fun reveal(
        index: Int,
        side: MoveSide,
    ) = align(index, side.other, null)

    /** Aligns the move [by] places from the selected one, in main-file patch order. */
    fun step(by: Int) {
        if (items.isEmpty()) return
        val from = selected ?: if (by > 0) -1 else items.size
        align((from + by).coerceIn(items.indices), null, null)
    }

    private fun activateCurrent() {
        val index = selected ?: 0
        if (isAligned(index)) goBack() else align(index, null, null)
    }

    private fun openInView(actions: MovesDocumentActions) {
        lastFocused.fileInView()?.let(actions.open)
    }

    /** Toggles the viewed mark of the file under the pointer on either side, else of the one in view where the focus is. */
    private fun toggleViewed() {
        val pane = panes().firstOrNull { it.pointedFile() != null } ?: lastFocused
        (pane.pointedFile() ?: pane.fileInView())?.let(pane::toggleViewed)
    }

    /** The files on both sides that can be marked as viewed. */
    fun markablePaths(): List<String> = panes().flatMap { it.markablePaths() }

    fun allViewed(): Boolean = panes().all { it.allViewed() }

    /** Marks the files on both sides as viewed, or as unviewed when all are. */
    fun toggleAllViewed() {
        val paths = markablePaths()
        if (paths.isNotEmpty()) actions.setViewed?.invoke(paths, !allViewed())
    }

    /** Files were marked as viewed or not. */
    fun viewedChanged() = panes().forEach { it.repaint() }

    override fun selectedIndex(): Int? = selected

    fun onSelectionChange(listener: () -> Unit) {
        selectionListeners += listener
    }

    private fun select(index: Int?) {
        if (selected == index) return
        selected = index
        state.selected = index?.let { items[it].block }
        selectionChanged()
    }

    private fun selectionChanged() {
        state.selected = selected?.let { items[it].block }
        val current = selected
        for ((pane, title) in listOf(relatedPane to "diff.moves.document.related", mainPane to "diff.moves.document.main")) {
            pane.accessibleAs(
                InsightBundle.message(title),
                itemAnnouncement(
                    InsightBundle.message("diff.moves.document.description", items.size, pane.sectionPaths().joinToString(", ")),
                    current?.let { items[it].description },
                    current ?: -1,
                    items.size,
                ),
            )
        }
        highlightChanged()
        selectionListeners.forEach { it() }
    }

    override fun hover(index: Int?) {
        // Moves passing under the pointer in flight are not what the reader points at.
        if (flight == null || index == null) hover.point(index)
    }

    override fun emphasis(index: Int): MoveEmphasis =
        when {
            hover.lit == index -> MoveEmphasis.ACTIVE
            hover.lit != null -> MoveEmphasis.DIMMED
            selected == index -> MoveEmphasis.ACTIVE
            else -> MoveEmphasis.IDLE
        }

    override fun strength(index: Int): MoveStrength = strengths[index]

    /** Fades to the emphasis the moves have now, from whatever they show. */
    private fun highlightChanged() {
        fadeFrom = strengths
        fadeStarted = System.nanoTime()
        if (panes().all { it.animates() }) fade.start() else showStrengths(1.0)
    }

    private fun fadeStep() = showStrengths(((System.nanoTime() - fadeStarted) / 1e6 / FADE_MS).coerceIn(0.0, 1.0))

    private fun showStrengths(progress: Double) {
        if (progress >= 1) fade.stop()
        val eased = UiMotion.easeOutCubic(progress)
        strengths = items.map { fadeFrom[it.index].towards(emphasis(it.index).strength, eased) }
        panes().forEach { it.updateBands() }
        gutter.refresh()
    }

    // Checks

    private fun readChecks() = items.map { actions.checks?.get(it.block.selection) }

    /** The Decisions API's checks changed. */
    fun checksChanged() {
        checked = readChecks()
        gutter.refresh()
    }

    override fun verdict(index: Int): MoveVerdict? = (checked[index] as? MoveCheck.Done)?.verdicts?.get(items[index].block)

    override fun describe(index: Int): String {
        val item = items[index]
        val check = checked[index] as? MoveCheck.Done ?: return item.description
        return "${item.description} · ${moveBlockSummary(check, item.block)}"
    }

    // Gutter

    override val viewHeight: Int get() = minOf(relatedPane.height, mainPane.height)

    override fun endOf(
        index: Int,
        side: MoveSide,
    ): MoveEnd? = pane(side).let { it.endOf(index, it.camera) }

    /** Scrolling over the gutter moves both documents, whether they scroll together or not. */
    override fun wheel(event: MouseWheelEvent) {
        gutterScroll = true
        try {
            relatedPane.dispatchEvent(
                MouseWheelEvent(
                    relatedPane,
                    event.id,
                    event.`when`,
                    event.modifiersEx,
                    relatedPane.width / 2,
                    event.y,
                    event.xOnScreen,
                    event.yOnScreen,
                    0,
                    false,
                    event.scrollType,
                    event.scrollAmount,
                    event.wheelRotation,
                    event.preciseWheelRotation,
                ),
            )
        } finally {
            gutterScroll = false
        }
        event.consume()
    }

    override fun focusPanes() {
        lastFocused.requestFocusInWindow()
    }

    /** `Back | − 100% + | 100%` for both panes. */
    fun controls(): JComponent = relatedPane.controls()

    override fun removeNotify() {
        if (flight != null) place(cameras)
        hover.clear()
        if (fade.isRunning) showStrengths(1.0)
        super.removeNotify()
    }

    override fun dispose() {
        timer.stop()
        fade.stop()
        hover.dispose()
        flight = null
        keys.dispose()
        panes().forEach { it.dispose() }
    }

    companion object {
        private const val GUTTER_WIDTH = 160
        private const val MAX_HISTORY = 50
        private const val FADE_MS = 140
        private const val ZOOM_EPSILON = 1e-6

        /** The share of the view a tall move gets for its rows; less after a click, so what was clicked moves little. */
        private const val ALIGNED_ROOM = 0.75
        private const val CLICKED_ROOM = 0.35
        private val START = DocumentCamera(DeepTopicsZoom.INITIAL, 0.0, 0.0)
    }
}
