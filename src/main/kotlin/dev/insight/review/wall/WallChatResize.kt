package dev.insight.review.wall

import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics2D
import java.awt.Point
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.SwingUtilities

/** Corner a floating wall chat stays anchored to; resizing drags the opposite edges and corner. */
internal enum class WallChatResizeAnchor {
    NONE,
    TOP_LEFT,
    TOP_RIGHT,
}

/** Resize edges and corners available on a floating wall chat window. */
internal enum class WallChatResizeEdge(
    val cursor: Int,
    val width: Boolean,
    val height: Boolean,
    val leftEdge: Boolean,
) {
    RIGHT(Cursor.E_RESIZE_CURSOR, width = true, height = false, leftEdge = false),
    LEFT(Cursor.W_RESIZE_CURSOR, width = true, height = false, leftEdge = true),
    BOTTOM(Cursor.S_RESIZE_CURSOR, width = false, height = true, leftEdge = false),
    BOTTOM_RIGHT(Cursor.SE_RESIZE_CURSOR, width = true, height = true, leftEdge = false),
    BOTTOM_LEFT(Cursor.SW_RESIZE_CURSOR, width = true, height = true, leftEdge = true),
}

internal const val WALL_CHAT_MIN_WIDTH = 280
internal const val WALL_CHAT_MIN_HEIGHT = 220
internal const val WALL_CHAT_RESIZE_ZONE = 6

/**
 * Returns the resize handle under ([x], [y]) in a panel of [width] by [height] pixels with edge depth [zone],
 * or null if the point is not on an active handle for [anchor]. Corners use `2 * zone` for easier grabbing.
 */
internal fun wallChatResizeEdge(
    x: Int,
    y: Int,
    width: Int,
    height: Int,
    zone: Int,
    anchor: WallChatResizeAnchor,
): WallChatResizeEdge? {
    if (anchor == WallChatResizeAnchor.NONE || x !in 0 until width || y !in 0 until height || zone <= 0) return null
    val bottom = y >= height - zone
    return when (anchor) {
        WallChatResizeAnchor.TOP_LEFT ->
            when {
                x >= width - 2 * zone && y >= height - 2 * zone -> WallChatResizeEdge.BOTTOM_RIGHT
                x >= width - zone -> WallChatResizeEdge.RIGHT
                bottom -> WallChatResizeEdge.BOTTOM
                else -> null
            }
        WallChatResizeAnchor.TOP_RIGHT ->
            when {
                x < 2 * zone && y >= height - 2 * zone -> WallChatResizeEdge.BOTTOM_LEFT
                x < zone -> WallChatResizeEdge.LEFT
                bottom -> WallChatResizeEdge.BOTTOM
                else -> null
            }
        WallChatResizeAnchor.NONE -> null
    }
}

/**
 * Computes the clamped size of a chat panel dragged from [edge] by ([dx], [dy]) pixels starting from
 * [startWidth] x [startHeight]. Dragging a [WallChatResizeEdge.leftEdge] left (`dx < 0`) widens the panel.
 */
internal fun wallChatResizedSize(
    startWidth: Int,
    startHeight: Int,
    edge: WallChatResizeEdge,
    dx: Int,
    dy: Int,
    minWidth: Int = JBUI.scale(WALL_CHAT_MIN_WIDTH),
    minHeight: Int = JBUI.scale(WALL_CHAT_MIN_HEIGHT),
    maxWidth: Int = JBUI.scale(960),
    maxHeight: Int = JBUI.scale(900),
): Dimension {
    val rawW = if (edge.width) startWidth + (if (edge.leftEdge) -dx else dx) else startWidth
    val rawH = if (edge.height) startHeight + dy else startHeight
    val boundedMaxW = maxOf(maxWidth, minWidth)
    val boundedMaxH = maxOf(maxHeight, minHeight)
    return Dimension(rawW.coerceIn(minWidth, boundedMaxW), rawH.coerceIn(minHeight, boundedMaxH))
}

/** Paints subtle diagonal grip lines in the active bottom resize corner of [WallChatPanel]. */
internal fun paintWallChatResizeGrip(
    g2: Graphics2D,
    width: Int,
    height: Int,
    anchor: WallChatResizeAnchor,
) {
    if (anchor == WallChatResizeAnchor.NONE) return
    val prevStroke = g2.stroke
    val prevColor = g2.color
    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g2.color = JBColor.border()
    g2.stroke = BasicStroke(JBUIScale.scale(1.2f))
    val inset = JBUI.scale(4)
    val step = JBUI.scale(4)
    if (anchor == WallChatResizeAnchor.TOP_LEFT) {
        for (i in 0..1) {
            val offset = inset + i * step
            g2.drawLine(width - offset - step, height - inset, width - inset, height - offset - step)
        }
    } else if (anchor == WallChatResizeAnchor.TOP_RIGHT) {
        for (i in 0..1) {
            val offset = inset + i * step
            g2.drawLine(inset, height - offset - step, offset + step, height - inset)
        }
    }
    g2.stroke = prevStroke
    g2.color = prevColor
}

/**
 * Installs edge/corner drag resizing and double-click size reset on a floating [WallChatPanel].
 */
internal class WallChatResizeHandler(
    private val panel: JComponent,
    private val anchor: () -> WallChatResizeAnchor,
    private val maxSize: () -> Dimension,
    private val onRaise: () -> Unit,
    private val onResize: (Dimension) -> Unit,
    private val onResetSize: () -> Unit,
) : MouseAdapter() {
    private var edge: WallChatResizeEdge? = null
    private var startScreen: Point? = null
    private var startWidth = 0
    private var startHeight = 0
    private var moved = false
    private var cursorShown = false

    fun install() {
        panel.addMouseListener(this)
        panel.addMouseMotionListener(this)
    }

    private fun edgeAt(point: Point): WallChatResizeEdge? =
        wallChatResizeEdge(point.x, point.y, panel.width, panel.height, JBUI.scale(WALL_CHAT_RESIZE_ZONE), anchor())

    override fun mouseMoved(e: MouseEvent) = hover(e.point)

    override fun mouseEntered(e: MouseEvent) = hover(e.point)

    override fun mouseExited(e: MouseEvent) {
        if (edge == null) showCursor(null)
    }

    override fun mousePressed(e: MouseEvent) {
        if (edge != null || e.component !== panel || !SwingUtilities.isLeftMouseButton(e)) return
        val hit = edgeAt(e.point) ?: return
        onRaise()
        edge = hit
        startScreen = e.locationOnScreen
        startWidth = panel.width
        startHeight = panel.height
        moved = false
        e.consume()
    }

    override fun mouseDragged(e: MouseEvent) {
        val dragged = edge ?: return
        val from = startScreen ?: return
        val dx = e.locationOnScreen.x - from.x
        val dy = e.locationOnScreen.y - from.y
        if (!moved && maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) < JBUI.scale(2)) return
        moved = true
        val max = maxSize()
        val next =
            wallChatResizedSize(
                startWidth = startWidth,
                startHeight = startHeight,
                edge = dragged,
                dx = dx,
                dy = dy,
                maxWidth = max.width,
                maxHeight = max.height,
            )
        onResize(next)
        e.consume()
    }

    override fun mouseReleased(e: MouseEvent) {
        if (edge == null) return
        edge = null
        startScreen = null
        moved = false
        hover(e.point)
        e.consume()
    }

    override fun mouseClicked(e: MouseEvent) {
        if (e.clickCount != 2 || !SwingUtilities.isLeftMouseButton(e)) return
        if (edgeAt(e.point) == null) return
        onResetSize()
        e.consume()
    }

    private fun hover(point: Point) {
        if (edge != null) return
        showCursor(edgeAt(point)?.cursor?.let(Cursor::getPredefinedCursor))
    }

    private fun showCursor(cursor: Cursor?) {
        if (cursor == null) {
            if (!cursorShown) return
            cursorShown = false
            panel.cursor = Cursor.getDefaultCursor()
        } else {
            cursorShown = true
            panel.cursor = cursor
        }
    }
}
