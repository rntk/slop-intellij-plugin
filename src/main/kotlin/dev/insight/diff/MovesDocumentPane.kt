package dev.insight.diff

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.callgraph.elide
import dev.insight.codereview.DeepTopicsKey
import dev.insight.codereview.DeepTopicsZoom
import dev.insight.model.ReviewFile
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ui.CameraCanvas
import dev.insight.review.ui.DocumentCamera
import dev.insight.review.ui.PatchLineIndex
import dev.insight.review.ui.PatchView
import dev.insight.review.ui.ReviewCodeNavigation
import dev.insight.review.ui.forReviewName
import dev.insight.ui.installContextKeys
import java.awt.BasicStroke
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.MouseEvent
import java.awt.geom.Point2D
import java.awt.geom.Rectangle2D
import kotlin.math.roundToInt

/** A block in main-file patch order. The main file is always on the left. */
internal class MoveItem(
    val index: Int,
    val block: MovedBlock,
    val incoming: Boolean,
) {
    val color = if (incoming) INCOMING else OUTGOING

    fun isRemoval(side: MoveSide) = (side == MoveSide.RELATED) == incoming

    fun path(side: MoveSide) = if (isRemoval(side)) block.from else block.to

    private companion object {
        val INCOMING = JBColor(0x007D83, 0x45C4D0)
        val OUTGOING = JBColor(0x7941BD, 0xBB91F2)
    }

    val description: String =
        InsightBundle.message(
            if (incoming) "diff.moves.document.incoming" else "diff.moves.document.outgoing",
            block.from.substringAfterLast('/'),
            lines(block.fromLines),
            block.to.substringAfterLast('/'),
            lines(block.toLines),
            block.lines,
        )

    private fun lines(range: IntRange) = if (range.first == range.last) "${range.first}" else "${range.first}–${range.last}"
}

/**
 * How strongly a move is painted, depending on what is hovered and selected. Only links step back for another move: code
 * covers most of the view, and dimming all of it would flash.
 */
internal enum class MoveEmphasis(
    val match: Double,
    val context: Double,
    val ribbon: Double,
) {
    IDLE(0.24, 0.10, 0.30),
    ACTIVE(0.40, 0.20, 0.50),
    DIMMED(0.24, 0.10, 0.10),
    ;

    val strength: MoveStrength get() = MoveStrength(match, context, ribbon)
}

/** The opacities a move is painted with now, which fade from one [MoveEmphasis] to another. */
internal data class MoveStrength(
    val match: Double,
    val context: Double,
    val ribbon: Double,
) {
    /** This strength on its way to [next], at [progress] from 0 to 1. */
    fun towards(
        next: MoveStrength,
        progress: Double,
    ) = MoveStrength(
        match + (next.match - match) * progress,
        context + (next.context - context) * progress,
        ribbon + (next.ribbon - ribbon) * progress,
    )
}

/** What the panes ask of the panel that keeps them in step. */
internal interface MovesPaneHost {
    fun cameraOf(side: MoveSide): DocumentCamera

    fun canGoBack(): Boolean

    fun goBack()

    /** The reader moved [pane] to [next] by wheel, drag or scrollbar, or asked it to [fly] there. */
    fun move(
        pane: MovesDocumentPane,
        next: DocumentCamera,
        fly: Boolean,
    )

    fun moveToEnd(
        side: MoveSide,
        last: Boolean,
    )

    /** Shows [camera] in [side]'s pane as one step that Back undoes. */
    fun focus(
        side: MoveSide,
        camera: DocumentCamera,
    )

    /** The reader clicked move [index] at screen [y] of [side]'s pane. */
    fun activate(
        index: Int,
        side: MoveSide,
        y: Double,
    )

    /** The reader moved the pointer onto move [index], or off all moves; not called when scrolling brings one there. */
    fun hover(index: Int?)

    fun strength(index: Int): MoveStrength

    /** What move [index] is, with its verdict once it is verified. */
    fun describe(index: Int): String

    fun selectedIndex(): Int?
}

/**
 * One document of the moves view: the diffs of [files] stacked under headers that stay readable, with the rows of each
 * moved block tinted in its color. It paints and hit-tests; where its camera goes is decided by the [host], which
 * moves the other document along. The document ends in blank room, so any row can be brought to any height.
 */
internal class MovesDocumentPane(
    val side: MoveSide,
    files: List<FileEntry>,
    private val items: List<MoveItem>,
    private val project: Project?,
    private val actions: MovesDocumentActions,
    private val host: MovesPaneHost,
) : CameraCanvas() {
    /** A file of the document; [file] is null when the comparison no longer has its diff. */
    class FileEntry(
        val path: String,
        val file: ReviewFile?,
        blocks: List<MovedBlock>,
    ) {
        val movedLines = blocks.sumOf { it.lines }
        val index = PatchLineIndex(file?.patch?.takeIf { it.isNotBlank() } ?: InsightBundle.message("diff.moves.document.missing"))
        val rows: Map<MovedBlock, MoveRows>

        init {
            val old = HashMap<Int, Int>()
            val new = HashMap<Int, Int>()
            for (row in 0 until index.lineCount) {
                index.oldLine(row)?.let { old.putIfAbsent(it, row + 1) }
                index.newLine(row)?.let { new.putIfAbsent(it, row + 1) }
            }
            rows =
                blocks.associateWith { block ->
                    if (block.from == path) {
                        MoveRows.of(block.fromLines, block.fromMatches, old::get)
                    } else {
                        MoveRows.of(block.toLines, block.toMatches, new::get)
                    }
                }
        }
    }

    private class Section(
        val entry: FileEntry,
        val view: PatchView,
        val top: Int,
        val height: Int,
        val bodyTop: Int,
        val rows: Map<Int, MoveRows>,
        /** The move each tinted patch row belongs to. */
        val moveByRow: Map<Int, Int>,
    )

    private val pad = JBUI.scale(PAD)
    private val sectionGap = JBUI.scale(SECTION_GAP)
    private val headerFont = JBFont.label().asBold().forReviewName()
    private val smallFont = JBFont.small()
    private val headerHeight = maxOf(getFontMetrics(headerFont).height + JBUI.scale(8), JBUI.scale(24))
    private val sections: List<Section>
    private val naturalWidth: Int
    private var sectionWidth: Int
    private val documentHeight: Int
    private val spans = HashMap<Int, MoveSpan>()

    /** The section each move's rows are in; looked up for every move in every frame. */
    private val sectionOf = HashMap<Int, Section>()

    /** File name links painted in the last frame, in screen pixels. */
    private val links = mutableListOf<Pair<Rectangle2D, Section>>()

    /** Viewed switches painted in the last frame, in screen pixels. */
    private val viewedSwitches = mutableListOf<Pair<Rectangle2D, Section>>()
    private var pointer: Point? = null

    /** The keys work on both documents alike, so which one has the focus is not worth a frame. */
    override val showsFocusRing: Boolean get() = false

    override val contentSize: Dimension get() = Dimension(sectionWidth + 2 * pad, documentHeight)

    init {
        name = if (side == MoveSide.MAIN) "moves-document-main" else "moves-document-related"
        var y = pad
        val itemsByFile = items.groupBy { it.path(side) }
        sections =
            files.map { entry ->
                val index = entry.index
                val view = PatchView(index.patch, 0, 1.0, maxLines = Int.MAX_VALUE, index = index)
                if (!entry.file?.patch.isNullOrBlank()) view.enableNavigation(project, entry.file)
                val rows = itemsByFile.getValue(entry.path).associate { it.index to entry.rows.getValue(it.block) }
                val moveByRow = HashMap<Int, Int>()
                rows.forEach { (move, part) -> part.context.forEach { run -> run.forEach { moveByRow.putIfAbsent(it, move) } } }
                rows.forEach { (move, part) -> part.matched.forEach { run -> run.forEach { moveByRow[it] = move } } }
                val bodyTop = y + SECTION_BORDER + headerHeight
                val height = headerHeight + view.preferredSize.height + 2 * SECTION_BORDER
                Section(entry, view, y, height, bodyTop, rows, moveByRow).also { y += height + sectionGap }
            }
        documentHeight = y - sectionGap + pad
        naturalWidth =
            (sections.maxOfOrNull { it.view.preferredSize.width } ?: 0).coerceAtMost(JBUI.scale(MAX_WIDTH)) + 2 * SECTION_BORDER
        sectionWidth = maxOf(naturalWidth, JBUI.scale(MIN_WIDTH))
        fitWidth()
        for (section in sections) {
            for ((move, rows) in section.rows) {
                sectionOf[move] = section
                // A move whose rows the diff doesn't show leads to the top of its file.
                val first = rows.first ?: 1
                val last = rows.last ?: 1
                spans[move] =
                    MoveSpan(
                        (section.bodyTop + section.view.rowTop(first)).toDouble(),
                        (section.bodyTop + section.view.rowTop(last + 1)).toDouble(),
                    )
            }
        }
        if (project != null) ReviewCodeNavigation.install(this, project, ::codeAt, keys = false)
        actions.context?.let { request ->
            onContextClick(::contextAt, request)
            installContextKeys(
                this,
                { keyTarget()?.second },
                { at -> keyTarget()?.let { request(it.first, at, false) } },
                { at -> keyTarget()?.let { request(it.first, at, true) } },
            )
        }
    }

    /** Sections fill the pane at 100%, and are wider when their code is. */
    private fun fitWidth() {
        sectionWidth = maxOf(naturalWidth, JBUI.scale(MIN_WIDTH), width - 2 * pad)
        for (section in sections) section.view.setSize(sectionWidth - 2 * SECTION_BORDER, section.view.preferredSize.height)
    }

    override fun setBounds(
        x: Int,
        y: Int,
        width: Int,
        height: Int,
    ) {
        val resized = width != this.width
        super.setBounds(x, y, width, height)
        if (resized) fitWidth()
    }

    // Camera, shared with the other pane

    override val targetCamera: DocumentCamera get() = host.cameraOf(side)

    override val hasReturnPoint: Boolean get() = host.canGoBack()

    override fun back() = host.goBack()

    override fun moveTo(next: DocumentCamera) = host.move(this, next, fly = false)

    override fun flyTo(target: DocumentCamera) = host.move(this, target, fly = true)

    override fun navigate(key: DeepTopicsKey) {
        when (key) {
            DeepTopicsKey.HOME -> host.moveToEnd(side, last = false)
            DeepTopicsKey.END -> host.moveToEnd(side, last = true)
            else -> super.navigate(key)
        }
    }

    /** Blank room below the document lets its last row rise to just below a sticky header. */
    override fun scrollableHeight(zoom: Double): Double =
        maxOf(documentHeight - clearTop(zoom) / zoom, 0.0) + height.coerceAtLeast(0) / zoom

    /** How far down the camera can go at [zoom]. */
    fun last(zoom: Double): Double = maxOf(0.0, scrollableHeight(zoom) - height / zoom)

    /** The camera y that shows the document's end at the bottom of the view, without the blank room. */
    fun endY(zoom: Double): Double = maxOf(0.0, documentHeight - height / zoom)

    fun within(camera: DocumentCamera): DocumentCamera = clamp(camera)

    fun place(camera: DocumentCamera) = placeCamera(camera)

    fun animates(): Boolean = isAnimated()

    /** Whether Back can be used changed without the camera moving. */
    fun historyChanged() = notifyChanged()

    public override fun stickyInset(zoom: Double): Double = headerHeight * headerScale(zoom)

    /** The screen y below which code is clear of the sticky header. */
    fun clearTop(zoom: Double): Double = stickyInset(zoom) + JBUI.scale(CLEAR_MARGIN)

    private fun headerScale(zoom: Double) = maxOf(zoom, HEADER_MIN_SCALE)

    /** Where move [index] is in the document, in document pixels. */
    fun spanOf(index: Int): MoveSpan? = spans[index]

    /**
     * The screen span of move [index] through [camera], and the edge it lies beyond. Rows under a header that sticks are
     * out of view; one that still stands at its section's top only covers them in an overview, with nothing to scroll to.
     */
    fun endOf(
        index: Int,
        camera: DocumentCamera,
    ): MoveEnd? {
        val span = spans[index] ?: return null
        val section = sectionOf.getValue(index)
        val top = if (section.top < camera.y) stickyInset(camera.zoom) else 0.0
        return MoveEnd.of(span.toScreen(camera), top, height.toDouble())
    }

    internal fun sectionPaths(): List<String> = sections.map { it.entry.path }

    /** The file whose section is at the top of the view. */
    fun fileInView(): String? = sectionInView()?.entry?.path

    private fun sectionInView(): Section? {
        val y = targetCamera.y + clearTop(targetCamera.zoom) / targetCamera.zoom
        return sections.lastOrNull { it.top <= y } ?: sections.firstOrNull()
    }

    // Hit testing

    private fun boundsOf(section: Section) = Rectangle(pad, section.top, sectionWidth, section.height)

    private fun headerOf(section: Section): Rectangle2D.Double? =
        stickyHeader(toScreen(boundsOf(section)), width.toDouble(), height.toDouble(), stickyInset(camera.zoom))

    private fun headerAt(point: Point2D): Section? = sections.lastOrNull { headerOf(it)?.contains(point) == true }

    /** The section and patch row whose stretch across the pane holds [screen]; the row reaches past the section's sides. */
    private fun rowAt(screen: Point2D): Pair<Section, Int>? {
        if (headerAt(screen) != null) return null
        val y = toDocument(screen).y
        val section = sections.firstOrNull { y >= it.bodyTop && y < it.top + it.height } ?: return null
        return section.view.rowAt((y - section.bodyTop).toInt())?.let { section to it }
    }

    /** The file under the pointer now, by its header or its code, if the pointer is here. */
    fun pointedFile(): String? {
        val point = pointer ?: return null
        val y = toDocument(point).y
        val section = headerAt(point) ?: sections.firstOrNull { y >= it.top && y < it.top + it.height }
        return section?.entry?.path
    }

    /** Whether the file of [section] is marked as viewed, or null when it can't be marked. */
    private fun viewedMark(section: Section): Boolean? {
        if (actions.setViewed == null || section.entry.file == null) return null
        return actions.isViewed()?.invoke(section.entry.path)
    }

    fun markablePaths(): List<String> = sections.filter { viewedMark(it) != null }.map { it.entry.path }

    /** Whether no file that can be marked is still unviewed. */
    fun allViewed(): Boolean = sections.none { viewedMark(it) == false }

    /** Marks the file at [path] as viewed, or as unviewed when it is; does nothing when it can't be marked. */
    fun toggleViewed(path: String) {
        val viewed = sections.firstOrNull { it.entry.path == path }?.let(::viewedMark) ?: return
        // With the unviewed filter on, this may replace the whole panel.
        actions.setViewed?.invoke(listOf(path), !viewed)
    }

    private fun viewedSwitchAt(screen: Point): Section? = viewedSwitches.lastOrNull { it.first.contains(screen) }?.second

    /** The move under the pointer now, if the pointer is here. */
    fun pointedMove(): Int? = pointer?.let(::moveAt)

    internal fun moveAt(screen: Point2D): Int? = rowAt(screen)?.let { (section, row) -> section.moveByRow[row] }

    private fun codeAt(screen: Point): ReviewCodeLocation? {
        if (moveAt(screen) != null) return null
        val section = rowAt(screen)?.first ?: return null
        val at = toDocument(screen)
        return section.view.locator?.invoke(Point((at.x - pad - SECTION_BORDER).toInt(), (at.y - section.bodyTop).toInt()))
    }

    private fun contextAt(screen: Point): MoveContext? =
        headerAt(screen)?.let { MoveContext.File(it.entry.path) }
            ?: moveAt(screen)?.let(::contextOf)
            ?: rowAt(screen)?.takeIf { codeAt(screen) == null }?.let { MoveContext.File(it.first.entry.path) }

    private fun contextOf(move: Int): MoveContext = items[move].block.let { MoveContext.Move(MoveSelection(it.from, it.to), it) }

    /** What the menu key and the picker act on, and where: under the pointer, else the selected move in view, else the file in view. */
    internal fun keyTarget(): Pair<MoveContext, Rectangle>? {
        val view = Rectangle(0, 0, width, height)
        pointer?.takeIf { view.contains(it) }?.let { point ->
            contextAt(point)?.let { return it to Rectangle(point.x, point.y, 0, 0) }
        }
        host.selectedIndex()?.let { move ->
            val span = spans[move]?.toScreen(camera)
            if (span != null && span.bottom > clearTop(camera.zoom) && span.top < height) {
                val top = span.top.coerceAtLeast(clearTop(camera.zoom)).roundToInt()
                return contextOf(move) to Rectangle(0, top, width, (span.bottom.roundToInt() - top).coerceAtMost(height - top))
            }
        }
        val section = sectionInView() ?: return null
        return MoveContext.File(section.entry.path) to (headerOf(section)?.bounds ?: return null)
    }

    override fun hover(
        document: Point2D.Double?,
        screen: Point?,
    ) {
        // Also called when the document moves under a resting pointer.
        val pointed = screen != pointer
        pointer = screen
        val move = screen?.let(::moveAt)
        cursor =
            if (move != null || (screen != null && (viewedSwitchAt(screen) != null || links.any { it.first.contains(screen) }))) {
                Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            } else {
                Cursor.getDefaultCursor()
            }
        if (pointed) host.hover(move)
    }

    override fun click(
        document: Point2D.Double,
        screen: Point,
    ) {
        viewedSwitchAt(screen)?.let {
            toggleViewed(it.entry.path)
            return
        }
        links.lastOrNull { it.first.contains(screen) }?.let { (_, section) ->
            if (section.entry.file != null) actions.open(section.entry.path)
            return
        }
        headerAt(screen)?.let { section ->
            focusOnSection(boundsOf(section), screen)
            return
        }
        moveAt(screen)?.let { move ->
            host.activate(move, side, screen.y.toDouble())
            return
        }
        val section = sections.firstOrNull { boundsOf(it).contains(document) } ?: return
        if (targetCamera.zoom < DeepTopicsZoom.FOCUS - ZOOM_EPSILON) {
            // Zoom into what was clicked, not to the top of a long file.
            val band = JBUI.scale(FOCUS_BAND)
            val top = (document.y - band / 2.0).toInt().coerceIn(section.top, maxOf(section.top, section.top + section.height - band))
            focusOnSection(Rectangle(pad, top, sectionWidth, minOf(band, section.height)), screen)
        }
    }

    private fun focusOnSection(
        target: Rectangle,
        at: Point,
    ) {
        host.focus(side, focusCamera(target, at, targetCamera))
        outline(target)
    }

    override fun getToolTipText(event: MouseEvent): String? =
        viewedSwitchAt(event.point)?.let(::viewedMark)?.let { viewed ->
            InsightBundle.message(if (viewed) "diff.moves.document.viewed.unmark" else "diff.moves.document.viewed.mark")
        } ?: links.lastOrNull { it.first.contains(event.point) }?.let {
            InsightBundle.message("diff.moves.document.open.tooltip", it.second.entry.path)
        }
            ?: headerAt(event.point)?.entry?.path
            ?: moveAt(event.point)?.let(host::describe)

    // Painting

    /** Tints the rows of each move as strongly as the host now shows it. */
    fun updateBands() {
        for (section in sections) {
            fun bands(
                runs: (MoveRows) -> List<IntRange>,
                opacity: (MoveStrength) -> Double,
            ) = section.rows.flatMap { (move, rows) ->
                val color = ColorUtil.withAlpha(items[move].color, opacity(host.strength(move)))
                runs(rows).map { PatchView.RowBand(it, color) }
            }
            // Matched rows last, so they win over another move's context on the same row.
            section.view.bands = bands(MoveRows::context, MoveStrength::context) + bands(MoveRows::matched, MoveStrength::match)
        }
        repaint()
    }

    /**
     * [camera] of the document [from] as built with other fonts, showing the same rows here: the first row of [move] keeps its
     * place on screen when it is in view, else the row at the top does.
     */
    fun carried(
        from: MovesDocumentPane,
        camera: DocumentCamera,
        move: Int?,
    ): DocumentCamera {
        val top = camera.y + from.clearTop(camera.zoom) / camera.zoom
        val bottom = camera.y + from.height / camera.zoom
        val anchor = move?.let(from::spanOf)?.top?.takeIf { it in top..maxOf(top, bottom) } ?: top
        val index = from.sections.indexOfLast { it.top <= anchor }.coerceAtLeast(0)
        val old = from.sections.getOrNull(index) ?: return camera
        val new = sections.getOrNull(index) ?: return camera
        val row = (anchor - old.bodyTop - old.view.rowTop(1)) / old.view.rowHeight
        val y = new.bodyTop + new.view.rowTop(1) + row * new.view.rowHeight
        return camera.copy(y = y - (anchor - camera.y))
    }

    override fun paintDocument(
        g: Graphics2D,
        visible: Rectangle2D,
        zoom: Double,
    ) {
        UISettings.setupAntialiasing(g)
        for (section in sections) {
            if (section.top > visible.maxY || section.top + section.height < visible.y) continue
            val view = section.view
            view.simplified = view.rowHeight * zoom < JBUI.scale(MIN_READABLE_ROW)
            val code = g.create() as Graphics2D
            try {
                code.translate(pad + SECTION_BORDER, section.bodyTop)
                code.clip(Rectangle(0, 0, view.width, view.height))
                view.paintTo(code)
            } finally {
                code.dispose()
            }
            paintTowardsGutter(g, section, visible)
            g.color = JBColor.border()
            g.stroke = BasicStroke((1 / zoom).toFloat())
            g.draw(Rectangle2D.Double(pad.toDouble(), section.top.toDouble(), sectionWidth - 1 / zoom, section.height - 1 / zoom))
        }
    }

    /** Carries each move's color from its rows to the pane's edge, where its ribbon starts. */
    private fun paintTowardsGutter(
        g: Graphics2D,
        section: Section,
        visible: Rectangle2D,
    ) {
        val from = if (side == MoveSide.LEFT) (pad + sectionWidth).toDouble() else visible.x
        val to = if (side == MoveSide.LEFT) visible.maxX else pad.toDouble()
        if (to <= from) return
        for ((move, rows) in section.rows) {
            val span = spans.getValue(move)
            if (rows.first == null || span.top > visible.maxY || span.bottom < visible.y) continue
            g.color = ColorUtil.withAlpha(items[move].color, host.strength(move).ribbon)
            g.fill(Rectangle2D.Double(from, span.top, to - from, span.height))
        }
    }

    override fun paintScreen(g: Graphics2D) {
        UISettings.setupAntialiasing(g)
        links.clear()
        viewedSwitches.clear()
        for (section in sections) headerOf(section)?.let { paintHeader(g, section, it) }
    }

    private fun paintHeader(
        g: Graphics2D,
        section: Section,
        area: Rectangle2D.Double,
    ) {
        if (area.height < JBUI.scale(MIN_HEADER)) return
        val scale = area.height / headerHeight
        val entry = section.entry
        val inner = g.create() as Graphics2D
        try {
            inner.clip(area)
            inner.color = UIUtil.getPanelBackground()
            inner.fill(area)
            inner.color = JBColor.border()
            inner.draw(Rectangle2D.Double(area.x, area.y, area.width - 1, area.height - 1))
            val inset = JBUI.scale(8) * scale
            val centerY = area.y + area.height / 2
            val small = smallFont.deriveFont((smallFont.size2D * scale).toFloat())
            val smallMetrics = inner.getFontMetrics(small)
            val smallBaseline = (centerY + (smallMetrics.ascent - smallMetrics.descent) / 2.0).toFloat()
            val name = entry.path.substringAfterLast('/')
            val icon = FileTypeManager.getInstance().getFileTypeByFileName(name).icon ?: AllIcons.FileTypes.Any_type
            icon.paintIcon(this, inner, (area.x + inset).roundToInt(), (centerY - icon.iconHeight / 2.0).roundToInt())

            val switchLeft = paintViewedSwitch(inner, section, area, scale, small)
            var right = (switchLeft ?: area.maxX) - inset

            val title = headerFont.deriveFont((headerFont.size2D * scale).toFloat())
            val titleMetrics = inner.getFontMetrics(title)
            val titleX = area.x + inset + icon.iconWidth + JBUI.scale(6) * scale
            val shownName = elide(name, (right - titleX).toInt().coerceAtLeast(0), titleMetrics::stringWidth)
            val titleWidth = titleMetrics.stringWidth(shownName).toDouble()
            inner.font = title
            inner.color = if (entry.file != null) JBUI.CurrentTheme.Link.Foreground.ENABLED else UIUtil.getLabelForeground()
            inner.drawString(
                shownName,
                titleX.toFloat(),
                (centerY + (titleMetrics.ascent - titleMetrics.descent) / 2.0).toFloat(),
            )
            links += Rectangle2D.Double(titleX, area.y, titleWidth, area.height) to section

            inner.font = small
            inner.color = UIUtil.getContextHelpForeground()
            var left = titleX + titleWidth + inset
            val count = InsightBundle.message("diff.moves.document.moved.lines", entry.movedLines)
            val countWidth = smallMetrics.stringWidth(count)
            if (right - countWidth >= left) {
                right -= countWidth
                inner.drawString(count, right.toFloat(), smallBaseline)
                right -= inset
            }
            val folder = entry.path.substringBeforeLast('/', "")
            val details = (listOf(folder) + entry.file?.facts.orEmpty()).filter { it.isNotEmpty() }.joinToString(" · ")
            val shown = elide(details, (right - left).toInt().coerceAtLeast(0), smallMetrics::stringWidth)
            if (shown.length > 1) inner.drawString(shown, left.toFloat(), smallBaseline)
        } finally {
            inner.dispose()
        }
    }

    /** Paints the Viewed switch at the right end of a header; returns its left edge, or null when there is none or no room. */
    private fun paintViewedSwitch(
        g: Graphics2D,
        section: Section,
        area: Rectangle2D.Double,
        scale: Double,
        font: Font,
    ): Double? {
        val viewed = viewedMark(section) ?: return null
        val metrics = g.getFontMetrics(font)
        val text = InsightBundle.message("diff.moves.document.viewed")
        val check = AllIcons.Actions.Checked
        val inset = JBUI.scale(8) * scale
        val gap = JBUI.scale(2) * scale
        // The check's room is kept while unchecked, so the header stands still.
        val width = check.iconWidth + gap + metrics.stringWidth(text) + inset
        if (area.width < width * MIN_HEADER_SWITCHES) return null
        val left = area.maxX - width
        val centerY = area.y + area.height / 2
        if (viewed) check.paintIcon(this, g, left.roundToInt(), (centerY - check.iconHeight / 2.0).roundToInt())
        g.font = font
        g.color = if (viewed) JBUI.CurrentTheme.Link.Foreground.ENABLED else UIUtil.getContextHelpForeground()
        g.drawString(
            text,
            (left + check.iconWidth + gap).toFloat(),
            (centerY + (metrics.ascent - metrics.descent) / 2.0).toFloat(),
        )
        viewedSwitches += Rectangle2D.Double(left, area.y, width, area.height) to section
        return left
    }

    /** Where the Viewed switch of the file at [path] was painted, for tests. */
    internal fun viewedSwitchArea(path: String): Rectangle2D? = viewedSwitches.lastOrNull { it.second.entry.path == path }?.first

    /** Where the name of the file at [path] was painted, for tests. */
    internal fun linkArea(path: String): Rectangle2D? = links.lastOrNull { it.second.entry.path == path }?.first

    private companion object {
        const val PAD = 12
        const val SECTION_GAP = 12
        const val SECTION_BORDER = 1
        const val MIN_WIDTH = 480

        /** Files wider than this are cut at the right edge rather than widening the whole document. */
        const val MAX_WIDTH = 4000
        const val CLEAR_MARGIN = 8
        const val FOCUS_BAND = 160

        /** Headers shrink with the document only down to this scale, so they stay readable in an overview. */
        const val HEADER_MIN_SCALE = 0.85
        const val MIN_HEADER = 8

        /** A header narrower than this many Viewed switches leaves its room to the file name. */
        const val MIN_HEADER_SWITCHES = 2.5

        /** Below this many screen pixels per line, code is drawn as bars instead of unreadable text. */
        const val MIN_READABLE_ROW = 6
        const val ZOOM_EPSILON = 1e-6
    }
}
