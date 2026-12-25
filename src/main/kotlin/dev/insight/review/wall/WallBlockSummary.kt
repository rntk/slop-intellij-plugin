package dev.insight.review.wall

import com.intellij.ui.ColorUtil
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.linkedtext.LinkedTextPane
import dev.insight.review.WallBlock
import dev.insight.ui.pixelBorder
import java.awt.Graphics
import java.awt.Rectangle
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.SwingUtilities
import javax.swing.text.View
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * The summary pane inside a [WallBlockView], above its rows: rich text with links at legible zooms, plain rows otherwise. Measuring
 * rich text is slow, so its height is kept until the text, width or zoom changes.
 */
internal class WallBlockSummary(
    private val host: WallBlockHost,
    private val view: WallBlockView,
) {
    private val block: WallBlock get() = view.block
    private val metrics: WallMetrics get() = view.metrics
    private val surface: JComponent get() = host.surface
    private val zoom: Double get() = host.zoom
    private var summaryPane: LinkedTextPane? = null
    private var inlineSummaryHolder: InlineSummaryHolder? = null
    private var appliedSummaryPane: LinkedTextPane? = null
    private var appliedSummaryZoom: Double = Double.NaN
    private var cachedSummaryPane: LinkedTextPane? = null
    private var cachedSummaryRevision: Int = -1
    private var cachedSummaryDocLength: Int = -1
    private var cachedSummaryBlockWidth: Int = -1
    private var cachedSummaryZoom: Double = Double.NaN
    private var cachedSummaryLogicalHeight: Int = -1
    private var summaryRevision: Int = 0

    /** The summary itself, or null before one is written. */
    val text: String? get() = host.summaryState.text(block.path)

    /** Whether the file's summary is being written and has not arrived yet. */
    val isPending: Boolean get() = host.summaryState.isPending(block.path)

    /** Whether the summary, or the note that it is being written, is shown in place of the rows. */
    val isShown: Boolean get() = host.summaryState.isShown(block.path)

    /** The rich text, while there is one. */
    val textPane: LinkedTextPane? get() = summaryPane

    /** Whether the rich text is in the card, so its rows need not be painted. */
    val isAttached: Boolean get() = inlineSummaryHolder?.parent === view

    private fun isRich(): Boolean =
        host.project != null &&
            host.textScope != null &&
            text != null &&
            !view.isSketch() &&
            (block.path in host.activeSummaryPaths || (!isShown && host.summaryMotion.moving(block.path) && summaryPane != null))

    /** Whether any of the summary paints: while it is shown, and while it folds away. */
    val isPainted: Boolean
        get() = isShown || (!view.isFolded && host.summaryMotion.moving(block.path))

    /** The summary rows shown above the block's rows when the rich summary is not available. */
    val inlineRows: List<String> get() = if (isPainted && !isRich()) summaryRows() else emptyList()

    /** The height (at 100%) of the whole summary with its padding; zero while it is not painted. */
    val fullHeight: Int get() =
        when {
            !isPainted -> 0
            isRich() -> measureSummaryPaneLogicalHeight() + metrics.padding / 2
            else -> inlineRows.size.takeIf { it > 0 }?.let { it * metrics.lineHeight + metrics.padding } ?: 0
        }

    private fun invalidateSummaryHeight() {
        summaryRevision++
        cachedSummaryLogicalHeight = -1
    }

    /** Ensures [summaryPane] and its inline wrapper match the current zoom and summary visibility. */
    fun sync() {
        val activeRich = isPainted && !view.isFolded && isRich()
        if (!activeRich) {
            inlineSummaryHolder?.takeIf { it.parent === view }?.let(view::remove)
            if (!isShown || block.path !in host.activeSummaryPaths) {
                summaryPane = null
                inlineSummaryHolder = null
                appliedSummaryPane = null
                appliedSummaryZoom = Double.NaN
                invalidateSummaryHeight()
            }
            return
        }
        val created = summaryPane == null
        val pane =
            summaryPane ?: LinkedTextPane(host.project!!, host.textScope!!)
                .apply {
                    name = "${host.labels.id}-summary:${block.path}"
                    navigator = host.textNavigator(block.path, fromChat = false)
                    onRendered = { onSummaryRendered() }
                    addMouseListener(
                        object : MouseAdapter() {
                            override fun mousePressed(e: MouseEvent) {
                                if (SwingUtilities.isLeftMouseButton(e)) {
                                    if (!view.skim) host.stopAnimation()
                                    surface.requestFocusInWindow()
                                    host.activate(view)
                                } else if (SwingUtilities.isMiddleMouseButton(e)) {
                                    view.dispatchEvent(SwingUtilities.convertMouseEvent(this@apply, e, view))
                                }
                                if (e.isPopupTrigger && !e.isConsumed) {
                                    surface.requestFocusInWindow()
                                    host.activate(view)
                                    host.onContext?.invoke(block, null, RelativePoint(e))
                                    e.consume()
                                }
                            }

                            override fun mouseReleased(e: MouseEvent) {
                                if (SwingUtilities.isMiddleMouseButton(e)) {
                                    view.dispatchEvent(SwingUtilities.convertMouseEvent(this@apply, e, view))
                                }
                                if (e.isPopupTrigger && !e.isConsumed) {
                                    surface.requestFocusInWindow()
                                    host.activate(view)
                                    host.onContext?.invoke(block, null, RelativePoint(e))
                                    e.consume()
                                }
                            }

                            override fun mouseClicked(e: MouseEvent) {
                                if (!view.skim && !e.isConsumed && SwingUtilities.isLeftMouseButton(e) && e.clickCount == 1) {
                                    host.focusOnClick(block.path)
                                }
                            }
                        },
                    )
                    addMouseMotionListener(
                        object : MouseAdapter() {
                            override fun mouseDragged(e: MouseEvent) {
                                if (SwingUtilities.isMiddleMouseButton(e)) {
                                    view.dispatchEvent(SwingUtilities.convertMouseEvent(this@apply, e, view))
                                }
                            }
                        },
                    )
                    addMouseWheelListener { e ->
                        e.consume()
                        view.dispatchEvent(SwingUtilities.convertMouseEvent(this@apply, e, view))
                    }
                }.also { summaryPane = it }
        updateSummaryPaneAppearance(pane)
        val nextMarkdown = text.orEmpty()
        val markdownChanged = created || pane.markdown != nextMarkdown
        pane.markdown = nextMarkdown
        if (markdownChanged) invalidateSummaryHeight()
        val holder = inlineSummaryHolder ?: InlineSummaryHolder().also { inlineSummaryHolder = it }
        if (pane.parent !== holder) {
            holder.removeAll()
            holder.add(pane)
        }
        if (holder.parent !== view) view.add(holder)
        if (view.width > 0 && view.height > 0) view.doLayout()
    }

    private fun updateSummaryPaneAppearance(pane: LinkedTextPane) {
        if (pane === appliedSummaryPane && zoom == appliedSummaryZoom) return
        val base = UIUtil.getLabelFont()
        val targetFont = base.deriveFont(base.size2D * zoom.toFloat())
        if (pane.font != targetFont) pane.font = targetFont
        val pad = (metrics.padding * zoom).roundToInt().coerceAtLeast(1)
        val insets = pane.insets
        if (insets.top != pad || insets.left != pad || insets.bottom != pad || insets.right != pad) {
            pane.border = pixelBorder(pad, pad, pad, pad)
        }
        appliedSummaryPane = pane
        appliedSummaryZoom = zoom
        invalidateSummaryHeight()
    }

    private fun onSummaryRendered() {
        invalidateSummaryHeight()
        // The rendered text sets how much room the summary takes, so the block's height, and the layout, follow it.
        host.blockResized(view)
        surface.revalidate()
        surface.repaint()
    }

    private fun measureSummaryPaneLogicalHeight(): Int {
        val pane = summaryPane ?: return summaryRows().size * metrics.lineHeight + metrics.padding
        updateSummaryPaneAppearance(pane)
        val docLength = pane.document.length
        if (docLength <= 0) return summaryRows().size * metrics.lineHeight + metrics.padding
        if (cachedSummaryLogicalHeight >= 0 &&
            cachedSummaryPane === pane &&
            cachedSummaryRevision == summaryRevision &&
            cachedSummaryDocLength == docLength &&
            cachedSummaryBlockWidth == view.blockWidth &&
            cachedSummaryZoom == zoom
        ) {
            return cachedSummaryLogicalHeight
        }
        val targetW = ((view.blockWidth * zoom).roundToInt() - 2).coerceAtLeast(JBUI.scale(40))
        val root = pane.ui?.getRootView(pane)
        if (root != null) {
            val insets = pane.insets
            val innerW = (targetW - insets.left - insets.right).coerceAtLeast(1).toFloat()
            root.setSize(innerW, Int.MAX_VALUE.toFloat())
            val pxHeight = ceil(root.getPreferredSpan(View.Y_AXIS).toDouble()).toInt() + insets.top + insets.bottom
            val logicalH = ceil(pxHeight / zoom).toInt().coerceAtLeast(metrics.lineHeight + 2 * metrics.padding)
            // Restore RootView to the exact height doLayout() will allocate so painting does not see Int.MAX_VALUE
            // and re-trigger FlowView layout -> preferenceChanged -> revalidate() in an infinite loop.
            val bandInnerH = ((logicalH * zoom).roundToInt().coerceAtLeast(1) - insets.top - insets.bottom).coerceAtLeast(1).toFloat()
            root.setSize(innerW, bandInnerH)
            cachedSummaryPane = pane
            cachedSummaryRevision = summaryRevision
            cachedSummaryDocLength = docLength
            cachedSummaryBlockWidth = view.blockWidth
            cachedSummaryZoom = zoom
            cachedSummaryLogicalHeight = logicalH
            return logicalH
        }
        return summaryRows().size * metrics.lineHeight + metrics.padding
    }

    /** Hosts the inline [LinkedTextPane] summary above the rows while deferring sticky-header hits to [WallBlockView]. */
    private inner class InlineSummaryHolder : JComponent() {
        init {
            layout = null
            isOpaque = false
        }

        override fun doLayout() {
            val pane = summaryPane ?: return
            val w = width.coerceAtLeast(1)
            val h = (measureSummaryPaneLogicalHeight() * zoom).roundToInt().coerceAtLeast(1)
            if (pane.x != 0 || pane.y != 0 || pane.width != w || pane.height != h) {
                pane.setBounds(0, 0, w, h)
            }
        }

        override fun contains(
            x: Int,
            y: Int,
        ): Boolean {
            val clipTop = view.stickyTop + (metrics.headerHeight * zoom).roundToInt()
            if (host.summaryMotion.moving(block.path) || this.y + y < clipTop) return false
            return super.contains(x, y)
        }

        override fun paintComponent(g: Graphics) {
            g.color = ColorUtil.mix(UIUtil.getListBackground(), JBUI.CurrentTheme.Link.Foreground.ENABLED, 0.07)
            g.fillRect(0, 0, width, height)
        }
    }

    /** The summary wrapped to the rows this block's width holds. */
    private fun summaryRows(): List<String> =
        wallWrap(
            text ?: if (isPending) host.labels.summarizing else "",
            (view.blockWidth - 2 * metrics.padding) / metrics.charWidth.coerceAtLeast(1),
        )

    /** Measures again, as after a look and feel change. */
    fun updateUI() {
        appliedSummaryZoom = Double.NaN
        invalidateSummaryHeight()
    }

    /** Lays the rich text over the card from [topPx], showing at most [maxHeight] pixels of it. */
    fun layout(
        topPx: Int,
        maxHeight: Int,
    ) {
        val holder = inlineSummaryHolder ?: return
        updateSummaryPaneAppearance(summaryPane!!)
        val bandH = minOf((measureSummaryPaneLogicalHeight() * zoom).roundToInt(), maxHeight)
        val bounds = Rectangle(1, topPx, (view.width - 2).coerceAtLeast(1), bandH)
        if (holder.bounds != bounds) holder.bounds = bounds
        holder.doLayout()
    }
}
