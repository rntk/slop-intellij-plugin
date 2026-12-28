package dev.insight.review.ui

import com.intellij.util.ui.JBUI
import dev.insight.review.TreeBoardViewport
import dev.insight.review.clampedFloatingCardOrigin
import dev.insight.review.floatingCardTop
import dev.insight.review.treeCanvasCardScale
import java.awt.Point
import java.awt.Rectangle
import javax.swing.JComponent
import kotlin.math.roundToInt

/**
 * The bounds of a summary card the reader placed at [origin]: [preferredHeight] capped to the view but at least
 * [minHeight], and kept [margin] inside the view.
 */
internal fun placedSummaryBounds(
    origin: Point,
    width: Int,
    preferredHeight: Int,
    viewWidth: Int,
    viewHeight: Int,
    margin: Int,
    minHeight: Int,
): Rectangle {
    val height = preferredHeight.coerceAtMost((viewHeight - 2 * margin).coerceAtLeast(minHeight))
    val (x, y) = clampedFloatingCardOrigin(origin.x, origin.y, width, height, viewWidth, viewHeight, margin)
    return Rectangle(x, y, width, height)
}

/**
 * The bounds of a summary card whose right edge is at [right], beside the anchor spanning [anchor] on screen; null once
 * the anchor leaves the view.
 */
internal fun anchoredSummaryBounds(
    anchor: Pair<Double, Double>,
    right: Double,
    width: Int,
    preferredHeight: Int,
    viewHeight: Int,
    margin: Int,
    minHeight: Int,
): Rectangle? {
    val height = preferredHeight.coerceAtMost((viewHeight - 2.0 * margin).roundToInt().coerceAtLeast(minHeight))
    val top =
        floatingCardTop(anchor.first, anchor.second, height.toDouble(), viewHeight.toDouble(), margin.toDouble())
            ?: return null
    return Rectangle((right - width).roundToInt(), top.roundToInt(), width, height)
}

/** Where the floating summary [panel] sits on the canvas, and whether the reader dismissed or moved it. */
internal class TreeBoardSummaryFloat(
    private val panel: TreeBoardSummaryPanel?,
    private val canvas: () -> JComponent,
    private val viewport: TreeBoardViewport,
    private val remembered: TreeBoardViewState,
    /** Whether the board has any summary to show. */
    private val hasContent: () -> Boolean,
    /** Screen top and bottom of what the summary is anchored to. */
    private val anchorScreenY: () -> Pair<Double, Double>?,
) {
    var dismissed: Boolean = false
        private set
    private var customPosition: Point? = remembered.summaryPosition?.let { Point(it) }

    val isCustomPositioned: Boolean get() = customPosition != null
    val available: Boolean get() = panel != null && hasContent()

    /** Whether the floating summary has anything to show and is not dismissed. */
    private val enabled: Boolean get() = !dismissed && available

    /** Screen width the floating summary and its gap take to the left of the tree at card [scale]. */
    fun laneScreenWidth(scale: Double): Double =
        if (enabled && customPosition == null) {
            (JBUI.scale(TreeBoardSummaryPanel.DEFAULT_WIDTH) + 2 * JBUI.scale(TreeBoardSummaryPanel.GAP)) * scale
        } else {
            0.0
        }

    /** True when the summary was showing until now; the caller refreshes the board. */
    fun dismiss(): Boolean {
        if (dismissed) return false
        dismissed = true
        return true
    }

    /** Undoes [dismiss]; true when the summary was dismissed. */
    fun restore(): Boolean {
        if (!dismissed) return false
        dismissed = false
        return true
    }

    /** Keeps the summary at ([x], [y]) on the canvas, as far as the canvas allows. */
    fun moveTo(
        x: Int,
        y: Int,
    ) {
        val panel = panel ?: return
        val canvas = canvas()
        if (canvas.width <= 0 || canvas.height <= 0) return
        val margin = JBUI.scale(TreeBoardSummaryPanel.MARGIN)
        val width = panel.width.coerceAtLeast(JBUI.scale(TreeBoardSummaryPanel.DEFAULT_WIDTH))
        val height = panel.height.coerceAtLeast(JBUI.scale(60))
        val (cx, cy) = clampedFloatingCardOrigin(x, y, width, height, canvas.width, canvas.height, margin)
        val next = Point(cx, cy)
        if (customPosition == next) return
        customPosition = next
        panel.isCustomPositioned = true
        remembered.summaryPosition = Point(next)
        position()
    }

    /** Puts a moved summary back beside the tree; true when it had been moved, and the caller places it. */
    fun unpin(): Boolean {
        val panel = panel ?: return false
        if (customPosition == null) return false
        customPosition = null
        panel.isCustomPositioned = false
        remembered.summaryPosition = null
        return true
    }

    /** Places the floating summary at its custom canvas location or beside the tree, or hides it. */
    fun position() {
        val panel = panel ?: return
        val canvas = canvas()
        if (!enabled || panel.display == null || canvas.width <= 0 || canvas.height <= 0) {
            panel.isVisible = false
            return
        }
        val customPos = customPosition
        val bounds =
            if (customPos != null) {
                panel.show(panel.display, 1.0)
                val width = JBUI.scale(TreeBoardSummaryPanel.DEFAULT_WIDTH)
                placedSummaryBounds(
                    customPos,
                    width,
                    panel.preferredHeightFor(width),
                    canvas.width,
                    canvas.height,
                    margin = JBUI.scale(TreeBoardSummaryPanel.MARGIN),
                    minHeight = JBUI.scale(60),
                )
            } else {
                val anchor =
                    anchorScreenY() ?: run {
                        panel.isVisible = false
                        return
                    }
                val scale = treeCanvasCardScale(viewport.zoom)
                panel.show(panel.display, scale)
                val width = (JBUI.scale(TreeBoardSummaryPanel.DEFAULT_WIDTH) * scale).roundToInt()
                anchoredSummaryBounds(
                    anchor,
                    right = viewport.worldToScreenX(0.0) - JBUI.scale(TreeBoardSummaryPanel.GAP) * scale,
                    width = width,
                    preferredHeight = panel.preferredHeightFor(width),
                    viewHeight = canvas.height,
                    margin = JBUI.scale(TreeBoardSummaryPanel.MARGIN),
                    minHeight = JBUI.scale(60),
                ) ?: run {
                    panel.isVisible = false
                    return
                }
            }
        if (panel.bounds != bounds) {
            panel.bounds = bounds
            panel.revalidate()
        }
        panel.isVisible = true
        panel.repaint()
    }
}
