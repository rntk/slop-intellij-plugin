package dev.insight.diff

import com.intellij.ide.ui.UISettings
import com.intellij.openapi.ui.JBPopupMenu
import com.intellij.ui.ColorUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.callgraph.elide
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.accessibleAs
import java.awt.BasicStroke
import java.awt.Cursor
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.Rectangle2D
import java.awt.geom.RoundRectangle2D
import javax.swing.JMenuItem
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager

/** What the gutter shows and does; the panel that owns both panes provides it. */
internal interface MovesGutterHost {
    val items: List<MoveItem>

    /** The height both panes show. */
    val viewHeight: Int

    /** The rows of move [index] in [side]'s pane now, in screen pixels, and whether they are out of view. */
    fun endOf(
        index: Int,
        side: MoveSide,
    ): MoveEnd?

    fun emphasis(index: Int): MoveEmphasis

    /** The opacities [emphasis] is fading to. */
    fun strength(index: Int): MoveStrength

    /** The Decisions API's judgment of move [index], once it is verified. */
    fun verdict(index: Int): MoveVerdict?

    /** What move [index] is, with its verdict once it is verified. */
    fun describe(index: Int): String

    fun selectedIndex(): Int?

    /** The reader moved the pointer onto move [index], or off all moves; not called when scrolling brings one there. */
    fun hover(index: Int?)

    /** The reader clicked the ribbon of move [index] at screen [y], nearer to [side]. */
    fun activate(
        index: Int,
        side: MoveSide,
        y: Double,
    )

    /** The reader asked for the off-screen end of move [index] on [side]. */
    fun reveal(
        index: Int,
        side: MoveSide,
    )

    fun wheel(event: MouseWheelEvent)

    fun focusPanes()
}

/**
 * The room between both documents, where a ribbon joins the two ends of each move. A ribbon with an end out of view leads
 * to a chip at that edge naming the file and line it goes to; more chips than fit share one. A verified move's ribbon
 * carries how likely it is a move.
 */
internal class MovesDocumentGutter(
    private val host: MovesGutterHost,
    context: ContextRequest<MoveContext>?,
) : AccessibleCanvas() {
    private class PaintedChip(
        val chip: MovesChip,
        val text: String,
        val area: Rectangle2D.Double,
    )

    /** The verdict of a move on its ribbon. */
    private class Badge(
        val move: Int,
        val verdict: MoveVerdict,
        val area: Rectangle2D.Double,
    ) {
        val text: String get() = percentText(verdict)
    }

    private class Frame(
        val ribbons: List<MovesRibbon>,
        val chips: List<PaintedChip>,
        val badges: List<Badge>,
    )

    private val chipFont: Font = JBFont.small()
    private val metrics: FontMetrics = getFontMetrics(chipFont)
    private val chipHeight = metrics.height + JBUI.scale(4)
    private var pointer: Point? = null

    /** The layout for the cameras as they are now, built once per frame. */
    private var frame: Frame? = null

    init {
        name = "moves-document-gutter"
        isOpaque = true
        background = UIUtil.getPanelBackground()
        accessibleAs(
            InsightBundle.message("diff.moves.document.gutter"),
            InsightBundle.message("diff.moves.document.gutter.description", host.items.size),
        )
        ToolTipManager.sharedInstance().registerComponent(this)
        val mouse =
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) host.focusPanes()
                }

                override fun mouseReleased(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e) && !e.isPopupTrigger && e.clickCount <= 1 && contains(e.point)) click(e)
                }

                override fun mouseMoved(e: MouseEvent) {
                    if (e.point == pointer) return
                    pointer = e.point
                    updateCursor()
                    host.hover(pointedMove())
                }

                override fun mouseExited(e: MouseEvent) {
                    pointer = null
                    updateCursor()
                    host.hover(null)
                }

                override fun mouseWheelMoved(e: MouseWheelEvent) = host.wheel(e)
            }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        addMouseWheelListener(mouse)
        if (context != null) {
            onContextClick({ point -> moveAt(point)?.let { contextOf(it) } }, context)
        }
    }

    private fun contextOf(move: Int): MoveContext = host.items[move].block.let { MoveContext.Move(MoveSelection(it.from, it.to), it) }

    /** The cameras, the selection or the hovered move changed. */
    fun refresh() {
        frame = null
        repaint()
    }

    /** The view came to rest somewhere else, possibly with another ribbon under the pointer. */
    fun settled() {
        if (pointer != null) updateCursor()
    }

    /** The move under the pointer now, if the pointer is here. */
    fun pointedMove(): Int? = pointer?.let(::moveAt)

    private fun updateCursor() {
        val at = pointer
        val move = pointedMove()
        cursor =
            if (move != null || at?.let(::chipAt) != null) {
                Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            } else {
                Cursor.getDefaultCursor()
            }
    }

    private fun click(e: MouseEvent) {
        val chip = chipAt(e.point)?.chip
        when {
            chip == null -> {
                val move = moveAt(e.point) ?: return
                host.activate(move, if (e.x < width / 2) MoveSide.SOURCE else MoveSide.TARGET, e.y.toDouble())
            }
            chip.collapsed -> hiddenMoves(chip).show(this, e.x, e.y)
            else -> host.reveal(chip.blocks.single(), chip.side)
        }
    }

    /** The moves a collapsed chip stands for, to choose one from. */
    private fun hiddenMoves(chip: MovesChip): JBPopupMenu =
        JBPopupMenu().apply {
            for (move in chip.blocks.take(MAX_MENU_ITEMS)) {
                add(JMenuItem(host.items[move].description).apply { addActionListener { host.reveal(move, chip.side) } })
            }
        }

    private fun moveAt(point: Point): Int? {
        val chip = chipAt(point)
        if (chip != null) return chip.chip.blocks.singleOrNull()
        return frame().badges.firstOrNull { it.area.contains(point) }?.move ?: ribbonAt(point)
    }

    private fun chipAt(point: Point): PaintedChip? = frame().chips.lastOrNull { it.area.contains(point) }

    private fun ribbonAt(point: Point): Int? {
        if (point.y >= host.viewHeight) return null
        return MovesRibbon
            .hit(frame().ribbons, point.x.toDouble(), point.y.toDouble(), width.toDouble(), JBUI.scale(HIT_SLACK).toDouble())
            ?.block
    }

    override fun getToolTipText(event: MouseEvent): String? {
        val chip = chipAt(event.point)?.chip
        return if (chip?.collapsed == true) {
            InsightBundle.message("diff.moves.document.chip.more.tooltip", chip.blocks.size)
        } else {
            moveAt(event.point)?.let(host::describe)
        }
    }

    // Layout

    private fun frame(): Frame = frame ?: layOut().also { frame = it }

    private fun layOut(): Frame {
        val bottom = host.viewHeight.toDouble()
        val selected = host.selectedIndex()
        val shown =
            host.items.mapNotNull { item ->
                val source = host.endOf(item.index, MoveSide.SOURCE) ?: return@mapNotNull null
                val target = host.endOf(item.index, MoveSide.TARGET) ?: return@mapNotNull null
                // A move with neither end in view has nothing to link here, unless readers are following it.
                if (source.edge != null && target.edge != null && item.index != selected) return@mapNotNull null
                Triple(item.index, source, target)
            }
        val requests =
            shown.flatMap { (move, source, target) ->
                listOf(MoveSide.SOURCE to (source to target), MoveSide.TARGET to (target to source)).mapNotNull { (side, ends) ->
                    val (end, other) = ends
                    val edge = end.edge ?: return@mapNotNull null
                    val distance = if (edge == MoveEdge.ABOVE) -end.span.bottom else end.span.top - bottom
                    ChipRequest(move, side, edge, distance, other.span.middle, pinned = move == selected)
                }
            }

        fun textWidth(
            blocks: List<Int>,
            side: MoveSide,
        ) = metrics.stringWidth(chipText(blocks, side, MoveEdge.ABOVE, Int.MAX_VALUE)) + 2 * JBUI.scale(CHIP_PAD)
        val chips =
            MovesChips
                .stack(requests) { source, target ->
                    textWidth(source, MoveSide.SOURCE) + textWidth(target, MoveSide.TARGET) + JBUI.scale(CHIP_GAP) <= width
                }.map { chip -> place(chip, bottom) }
        val chipSpans =
            chips
                .flatMap { painted -> painted.chip.blocks.map { (it to painted.chip.side) to painted.area } }
                .associate { (key, area) -> key to MoveSpan(area.centerY - CHIP_RIBBON / 2, area.centerY + CHIP_RIBBON / 2) }
        val thinnest = JBUI.scale(MIN_RIBBON).toDouble()
        val ribbons =
            shown.map { (move, source, target) ->
                MovesRibbon(
                    move,
                    (chipSpans[move to MoveSide.SOURCE] ?: source.span).atLeast(thinnest),
                    (chipSpans[move to MoveSide.TARGET] ?: target.span).atLeast(thinnest),
                    clamped = source.edge != null || target.edge != null,
                )
            }
        return Frame(ribbons, chips, badges(ribbons, chips, selected, bottom))
    }

    /**
     * The verdicts there is room for, those of the selected and longest moves first. They stand where their ribbon leaves the
     * source, or else where it arrives: ribbons cross between the two, where a verdict could belong to any of them.
     */
    private fun badges(
        ribbons: List<MovesRibbon>,
        chips: List<PaintedChip>,
        selected: Int?,
        bottom: Double,
    ): List<Badge> {
        val badges = mutableListOf<Badge>()
        val height = metrics.height.toDouble()
        for (ribbon in ribbons.sortedWith(compareBy({ it.block != selected }, { -host.items[it.block].block.lines }))) {
            val verdict = host.verdict(ribbon.block) ?: continue
            val badgeWidth = metrics.stringWidth(percentText(verdict)) + 2.0 * JBUI.scale(CHIP_PAD)
            val gap = JBUI.scale(CHIP_GAP).toDouble()
            val area =
                listOf(gap, width - 1 - gap - badgeWidth).firstNotNullOfOrNull { x ->
                    val span = ribbon.at(x + badgeWidth / 2, width.toDouble())
                    val top = maxOf(span.top, 0.0)
                    val end = minOf(span.bottom, bottom)
                    val y = ((top + end - height) / 2).coerceIn(0.0, maxOf(0.0, bottom - height))
                    Rectangle2D.Double(x, y, badgeWidth, height).takeIf { area ->
                        top < end && chips.none { it.area.intersects(area) } && badges.none { it.area.intersects(area) }
                    }
                }
            if (area != null) badges += Badge(ribbon.block, verdict, area)
        }
        return badges
    }

    private fun place(
        chip: MovesChip,
        bottom: Double,
    ): PaintedChip {
        val gap = JBUI.scale(CHIP_GAP)
        val inner = JBUI.scale(CHIP_PAD)
        val text = chipText(chip.blocks, chip.side, chip.edge, width - 1 - 2 * inner)
        val chipWidth = metrics.stringWidth(text) + 2 * inner
        val x = if (chip.side == MoveSide.SOURCE) 0 else width - 1 - chipWidth
        val offset = gap + chip.row * (chipHeight + gap)
        val y = if (chip.edge == MoveEdge.ABOVE) offset.toDouble() else bottom - offset - chipHeight
        return PaintedChip(chip, text, Rectangle2D.Double(x.toDouble(), y, chipWidth.toDouble(), chipHeight.toDouble()))
    }

    private fun chipText(
        blocks: List<Int>,
        side: MoveSide,
        edge: MoveEdge,
        room: Int,
    ): String {
        val arrow = if (edge == MoveEdge.ABOVE) "↑" else "↓"
        val single = blocks.singleOrNull() ?: return "$arrow +${blocks.size}"
        val block = host.items[single].block
        val (path, line) = if (side == MoveSide.SOURCE) block.from to block.fromLines.first else block.to to block.toLines.first
        // A long name is cut, never the line.
        val name = elide(path.substringAfterLast('/'), room - metrics.stringWidth("$arrow :$line"), metrics::stringWidth)
        return "$arrow $name:$line"
    }

    /** The areas of the chips now, with the moves they stand for; for tests. */
    internal fun chipAreas(): List<Pair<MovesChip, Rectangle2D>> = frame().chips.map { it.chip to it.area }

    /** The verdicts shown now by move, with their areas; for tests. */
    internal fun badgeAreas(): Map<Int, Pair<String, Rectangle2D>> = frame().badges.associate { it.move to (it.text to it.area) }

    /** The ribbons now; for tests. */
    internal fun ribbons(): List<MovesRibbon> = frame().ribbons

    // Painting

    override fun setBounds(
        x: Int,
        y: Int,
        width: Int,
        height: Int,
    ) {
        frame = null
        super.setBounds(x, y, width, height)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.color = background
            g2.fillRect(0, 0, width, height)
            g2.clipRect(0, 0, width, host.viewHeight)
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val frame = frame()
            val selected = host.selectedIndex()
            // What the reader is after is drawn over the rest.
            for (ribbon in frame.ribbons.sortedWith(compareBy({ host.emphasis(it.block).ribbon }, { it.block == selected }))) {
                val color = host.items[ribbon.block].color
                val alpha = host.strength(ribbon.block).ribbon * if (ribbon.clamped) CLAMPED else 1.0
                val path = ribbon.path(width.toDouble())
                g2.color = ColorUtil.withAlpha(color, alpha)
                g2.fill(path)
                if (ribbon.block == selected) {
                    g2.color = ColorUtil.withAlpha(color, (alpha * 1.6).coerceAtMost(1.0))
                    g2.stroke = BasicStroke(JBUI.scale(1).toFloat())
                    g2.draw(ribbon.edges(width.toDouble()))
                }
            }
            frame.badges.forEach { paintBadge(g2, it) }
            frame.chips.forEach { paintChip(g2, it) }
        } finally {
            g2.dispose()
        }
    }

    private fun paintBadge(
        g: Graphics2D,
        badge: Badge,
    ) {
        val dimmed = host.emphasis(badge.move) == MoveEmphasis.DIMMED
        val color = if (badge.verdict.likely) MOVED else NOT_MOVED
        val shape = badge.area.let { RoundRectangle2D.Double(it.x, it.y, it.width, it.height, it.height, it.height) }
        g.color = UIUtil.getListBackground()
        g.fill(shape)
        g.color = ColorUtil.withAlpha(color, if (dimmed) 0.35 else 0.9)
        // A dashed outline tells doubtful moves apart without relying on color.
        val dash = JBUI.scale(3).toFloat()
        g.stroke =
            if (badge.verdict.likely) {
                BasicStroke(JBUI.scale(1).toFloat())
            } else {
                BasicStroke(JBUI.scale(1).toFloat(), BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f, floatArrayOf(dash, dash), 0f)
            }
        g.draw(shape)
        g.font = chipFont
        g.color = if (dimmed) UIUtil.getContextHelpForeground() else color
        g.drawString(
            badge.text,
            (badge.area.x + JBUI.scale(CHIP_PAD)).toFloat(),
            (badge.area.centerY + (metrics.ascent - metrics.descent) / 2.0).toFloat(),
        )
    }

    private fun paintChip(
        g: Graphics2D,
        chip: PaintedChip,
    ) {
        val single = chip.chip.blocks.singleOrNull()
        val emphasis = single?.let(host::emphasis) ?: MoveEmphasis.IDLE
        val color = single?.let { host.items[it].color } ?: UIUtil.getContextHelpForeground()
        val arc = JBUI.scale(8).toDouble()
        val shape = chip.area.let { RoundRectangle2D.Double(it.x, it.y, it.width, it.height, arc, arc) }
        g.color = UIUtil.getListBackground()
        g.fill(shape)
        g.color = ColorUtil.withAlpha(color, (single?.let(host::strength) ?: MoveEmphasis.IDLE.strength).context)
        g.fill(shape)
        g.color = ColorUtil.withAlpha(color, if (emphasis == MoveEmphasis.DIMMED) 0.35 else 0.9)
        g.stroke = BasicStroke(JBUI.scale(1).toFloat())
        g.draw(shape)
        g.font = chipFont
        g.color = if (emphasis == MoveEmphasis.DIMMED) UIUtil.getContextHelpForeground() else UIUtil.getLabelForeground()
        g.drawString(
            chip.text,
            (chip.area.x + JBUI.scale(CHIP_PAD)).toFloat(),
            (chip.area.centerY + (metrics.ascent - metrics.descent) / 2.0).toFloat(),
        )
    }

    private companion object {
        const val CHIP_PAD = 6
        const val CHIP_GAP = 4
        const val CHIP_RIBBON = 6.0
        const val MIN_RIBBON = 2
        const val HIT_SLACK = 3
        const val MAX_MENU_ITEMS = 40

        /** Ribbons leading out of view are this much fainter. */
        const val CLAMPED = 0.55
    }
}
