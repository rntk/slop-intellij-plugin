package dev.insight.canvas

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import dev.insight.ui.paintFocusRing
import dev.insight.ui.zoomScaled
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Polygon
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.geom.CubicCurve2D
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.Timer
import kotlin.math.roundToInt

/** The space kept free above the cards for the bars floating over the canvas. */
internal const val CANVAS_FLOATING_ROW_SPACE = 34

/** The least space the canvas keeps beyond what it shows, and grows by where the reader pans past its edge. */
internal const val CANVAS_MARGIN = 512

/**
 * The scrollable canvas: lays out the root file and the [cards] with their views, the root card's first, and the
 * continuation [stubs], and draws the arrows between them. [onLaidOut] follows each layout.
 */
internal class CanvasSurface(
    private val model: CanvasSessionModel,
    private val presentation: CanvasSessionPresentation,
    private val cards: Map<String, CanvasCardView>,
    private val stubs: Map<String, CanvasMoreCard>,
    private val onLaidOut: () -> Unit,
) : JPanel(null),
    Scrollable {
    /** The zoom the canvas is laid out and drawn at. */
    var zoom = 1.0

    /** Stands in for the root file while it loads or cannot be shown. */
    var message: JComponent? = null
        set(value) {
            field?.let(::remove)
            field = value
            value?.let(::add)
        }

    /** Each card's anchor, in its parent's y, as last laid out; arrows start there. */
    private val anchorYs = HashMap<String, Int>()
    private val space = Dimension()
    private var extent = Dimension()
    private var placements: Map<String, CanvasPlacement> = emptyMap()
    private val motion = CanvasMotion()
    val entering = HashSet<String>()

    /**
     * Where the layout's (0, 0) sits in the canvas. It grows when the reader pans past the left or top edge, so
     * the canvas has no wall there; layouts, motion and saved views stay relative to it.
     */
    val origin = Point()

    fun destination(id: String) = placements[id]?.let { CanvasPlacement(it.x + origin.x, it.y + origin.y) }

    /** Moves everything [dx], [dy] further from the top left, adding that much space before it. */
    fun growOrigin(
        dx: Int,
        dy: Int,
    ) {
        if (dx <= 0 && dy <= 0) return
        val x = maxOf(dx, 0)
        val y = maxOf(dy, 0)
        origin.translate(x, y)
        space.setSize(
            (space.width.toLong() + x).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            (space.height.toLong() + y).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
        extent = Dimension(extent.width + x, extent.height + y)
        components.forEach { it.setLocation(it.x + x, it.y + y) }
        revalidate()
        repaint()
    }

    /** Keeps the origin at the same content after a zoom by [ratio]. */
    fun scaleOrigin(ratio: Double) {
        origin.setLocation((origin.x * ratio).roundToInt(), (origin.y * ratio).roundToInt())
    }

    private var layoutZoom = zoom
    private val frames = Timer(16) { animateFrame() }

    fun stopMotion() {
        frames.stop()
    }

    fun resetMotion() {
        frames.stop()
        placements = emptyMap()
        motion.clear()
    }

    private fun animateFrame() {
        val now = System.nanoTime()
        for ((id, view) in cards) {
            if (id !in placements) continue
            val at = motion.position(id, now)
            view.setLocation(at.x + origin.x, at.y + origin.y)
            view.appearance = motion.opacity(id, now)
        }
        for ((id, stub) in stubs) {
            if (id !in placements) continue
            val at = motion.position(id, now)
            stub.setLocation(at.x + origin.x, at.y + origin.y)
        }
        repaint()
        if (!motion.active(now)) frames.stop()
    }

    init {
        background = CANVAS_BACKGROUND
        isOpaque = true
    }

    override fun getPreferredSize(): Dimension {
        reserve(extent.width.toLong(), extent.height.toLong())
        return Dimension(space)
    }

    /** Keeps [right] by [bottom] scrollable, so the reader never loses space they panned to. */
    fun reserve(
        right: Long,
        bottom: Long,
    ) {
        val margin = zoomScaled(CANVAS_MARGIN, zoom)
        val width = (right + margin).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val height = (bottom + margin).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (width > space.width || height > space.height) {
            space.setSize(maxOf(space.width, width), maxOf(space.height, height))
            revalidate()
        }
    }

    override fun doLayout() {
        val margin = zoomScaled(24, zoom)
        val top = JBUI.scale(CANVAS_FLOATING_ROW_SPACE) + zoomScaled(12, zoom)
        var right = 0
        var bottom = 0
        message?.let {
            val size = it.preferredSize
            it.setBounds(origin.x + margin, origin.y + top, size.width, size.height)
            right = origin.x + margin + size.width
            bottom = origin.y + top + size.height
        }
        val root = cards[CANVAS_ROOT]
        if (root != null) {
            // The root stays in its place; the cards opened from it follow in columns to its right.
            root.layOut()
            root.setLocation(origin.x + margin, origin.y + top)
            right = maxOf(right, root.x + root.width)
            bottom = maxOf(bottom, root.y + root.height)
            val cardItems =
                model.cards.mapNotNull { card ->
                    val parentId = card.parentId ?: return@mapNotNull null
                    val view = cards[card.id] ?: return@mapNotNull null
                    view.layOut()
                    val anchor = (cards[parentId] ?: root).anchorY(card.anchor)
                    anchorYs[card.id] = anchor
                    CanvasLayoutItem(card.id, parentId.takeIf { it in cards && it != CANVAS_ROOT }, anchor, view.width, view.height)
                }
            val stubItems =
                stubs.values.mapNotNull { stub ->
                    val parentId = stub.branch.parentId
                    val parentView = cards[parentId] ?: return@mapNotNull null
                    stub.layOut(zoom)
                    val anchor = maxOf(parentView.height, 0)
                    CanvasLayoutItem(stub.branch.id, parentId.takeIf { it != CANVAS_ROOT }, anchor, stub.width, stub.height)
                }
            val items = cardItems + stubItems
            val animate = isShowing && layoutZoom == zoom
            layoutZoom = zoom
            val placed =
                canvasLayout(
                    items,
                    root.width,
                    CanvasLayoutOptions(
                        left = margin,
                        top = top,
                        arrowGap = zoomScaled(64, zoom),
                        gap = zoomScaled(14, zoom),
                        anchorLift = zoomScaled(12, zoom),
                    ),
                )
            val now = System.nanoTime()
            motion.retain(placed.keys)
            for (item in items) {
                val at = placed[item.id] ?: continue
                // A card being resized follows the pointer at once; the cards it moves may glide.
                val view = cards[item.id]
                if (view != null) {
                    val glide = animate && !view.resizing && (item.id in placements || item.id in entering)
                    motion.target(item.id, at, now, glide, zoomScaled(12, zoom))
                    val shown = motion.position(item.id, now)
                    view.setBounds(shown.x + origin.x, shown.y + origin.y, item.width, item.height)
                    view.appearance = motion.opacity(item.id, now)
                } else {
                    val stub = stubs[item.id] ?: continue
                    val glide = animate && item.id in placements
                    motion.target(item.id, at, now, glide, zoomScaled(12, zoom))
                    val shown = motion.position(item.id, now)
                    stub.setBounds(shown.x + origin.x, shown.y + origin.y, item.width, item.height)
                }
                right = maxOf(right, at.x + origin.x + item.width)
                bottom = maxOf(bottom, at.y + origin.y + item.height)
            }
            entering.clear()
            placements = placed
            if (motion.active(now) && !frames.isRunning) frames.start()
        }
        extent = Dimension(right, bottom)
        reserve(right.toLong(), bottom.toLong())
        onLaidOut()
    }

    override fun paintChildren(g: Graphics) {
        super.paintChildren(g)
        val root = cards[CANVAS_ROOT] ?: return
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.stroke = BasicStroke(zoomScaled(2, zoom).toFloat() * 0.75f)
            for (card in model.cards) {
                if (card.parentId == null || card.isDirectorySeed) continue
                val view = cards[card.id] ?: continue
                val parent: JComponent = card.parentId?.let(cards::get) ?: root
                val anchor = anchorYs[card.id] ?: continue
                g2.composite =
                    java.awt.AlphaComposite.SrcOver
                        .derive(view.appearance)
                arrow(
                    g2,
                    Point(parent.x + parent.width, parent.y + anchor),
                    Point(view.x, view.y + view.headerMiddle()),
                    if (card.id == presentation.revealedId || card.id == presentation.focusedId) ARROW_ACTIVE else ARROW,
                )
            }
            g2.stroke =
                BasicStroke(
                    zoomScaled(2, zoom).toFloat() * 0.75f,
                    BasicStroke.CAP_BUTT,
                    BasicStroke.JOIN_MITER,
                    10f,
                    floatArrayOf(zoomScaled(6, zoom).toFloat().coerceAtLeast(2f), zoomScaled(4, zoom).toFloat().coerceAtLeast(2f)),
                    0f,
                )
            g2.composite = java.awt.AlphaComposite.SrcOver
            for (stub in stubs.values) {
                if (stub.branch.parentId == CANVAS_ROOT && stub.branch.isDirectoryFiles) continue
                val parent: JComponent = cards[stub.branch.parentId] ?: continue
                val anchorY =
                    (parent.height - zoomScaled(16, zoom)).coerceAtLeast(
                        (parent as? CanvasCardView)?.headerMiddle() ?: zoomScaled(12, zoom),
                    )
                arrow(g2, Point(parent.x + parent.width, parent.y + anchorY), Point(stub.x, stub.y + stub.height / 2), ARROW)
            }
        } finally {
            g2.dispose()
        }
        if (hasFocus() && presentation.focusedId == null) {
            val area = visibleRect
            val ring = g.create(area.x, area.y, area.width, area.height)
            try {
                paintFocusRing(ring, this, 4)
            } finally {
                ring.dispose()
            }
        }
    }

    private fun arrow(
        g: Graphics2D,
        from: Point,
        to: Point,
        color: Color,
    ) {
        g.color = color
        val dot = zoomScaled(3, zoom)
        g.fillOval(from.x - dot, from.y - dot, 2 * dot, 2 * dot)
        val head = zoomScaled(7, zoom)
        val bend = maxOf((to.x - from.x) / 2, head)
        g.draw(
            CubicCurve2D.Double(
                from.x.toDouble(),
                from.y.toDouble(),
                (from.x + bend).toDouble(),
                from.y.toDouble(),
                (to.x - bend).toDouble(),
                to.y.toDouble(),
                (to.x - head).toDouble(),
                to.y.toDouble(),
            ),
        )
        g.fillPolygon(
            Polygon(intArrayOf(to.x, to.x - head, to.x - head), intArrayOf(to.y, to.y - head / 2 - 1, to.y + head / 2 + 1), 3),
        )
    }

    override fun getPreferredScrollableViewportSize() = preferredSize

    override fun getScrollableUnitIncrement(
        visibleRect: Rectangle,
        orientation: Int,
        direction: Int,
    ) = zoomScaled(24, zoom)

    override fun getScrollableBlockIncrement(
        visibleRect: Rectangle,
        orientation: Int,
        direction: Int,
    ) = if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width

    override fun getScrollableTracksViewportWidth() = false

    override fun getScrollableTracksViewportHeight() = false

    /** Takes [view] off the canvas; its owner disposes it. */
    fun removeCard(view: CanvasCardView) {
        remove(view)
        anchorYs.remove(view.id)
    }

    private companion object {
        val ARROW = JBColor(Color(130, 150, 200), Color(110, 130, 175))
        val ARROW_ACTIVE = JBColor(Color(76, 112, 220), Color(110, 150, 240))
    }
}
