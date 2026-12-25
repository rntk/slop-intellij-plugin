package dev.insight.review.wall

import com.intellij.ide.ui.AntialiasingType
import com.intellij.ide.ui.UISettings
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBUI
import dev.insight.linkedtext.LinkedTextPane
import dev.insight.review.WallBlock
import dev.insight.review.WallLine
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.font.FontRenderContext
import java.awt.geom.Point2D
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import kotlin.math.roundToInt

/**
 * One file, painted as a diff's `git diff` rows or a source file's numbered lines under a quiet path header; dragging it
 * anywhere moves it. A compact block is capped in height and its body scrolls under the fixed header.
 */
internal class WallBlockView(
    private val host: WallBlockHost,
    val block: WallBlock,
    initialWidth: Int,
    internal val metrics: WallMetrics,
) : JComponent() {
    private val labels: WallLabels get() = host.labels
    private val surface: JComponent get() = host.surface
    private val zoom: Double get() = host.zoom
    private val summary = WallBlockSummary(host, this)
    private val painter = WallBlockPainter(host, this, summary)

    /** The block's width at 100%: the cards' shared width, or the skim column's, which follows the page. */
    internal var blockWidth: Int = initialWidth

    /** The block's whole height at 100%. */
    val fullHeight = wallBlockHeight(block, metrics)

    /** The characters of the line-number gutter source rows paint before their text; none for diff rows. */
    private val gutter = wallGutterChars(block)
    internal val skim: Boolean get() = host.mode == WallMode.SKIM

    /** The cap (at 100%) while the block is compact; the skim column never caps. */
    private val cap: Int? get() = if (skim) null else host.compact[block.path]?.takeIf { it < contentHeight }
    internal val capHeight: Int? get() = cap
    internal val isCompact: Boolean get() = cap != null

    /** Whether the skim column shows the block as its header alone. */
    internal val isFolded: Boolean get() = skim && block.path in host.folded

    override fun updateUI() {
        super.updateUI()
        summary.updateUI()
    }

    internal fun isSketch(): Boolean = WallPaint.textFont().size2D * zoom.toFloat() < WallPaint.SKETCH_FONT_SIZE

    internal val summaryTextPane: LinkedTextPane? get() = summary.textPane

    /** Whether the summary, or the note that it is being written, is shown in place of the rows. */
    internal val showsSummary: Boolean get() = summary.isShown
    internal val paintsSummary: Boolean get() = summary.isPainted

    /** Makes the summary pane match the current zoom and summary visibility. */
    internal fun syncSummary() = summary.sync()

    private val lead: Int get() = (summary.fullHeight * host.summaryMotion.shown(block.path)).roundToInt()

    /** The height (at 100%) the summary takes above the rows; zero while it is hidden. */
    internal val summaryHeight: Int get() = lead

    /** The height (at 100%) of everything the block holds: its summary, when shown, and its rows. */
    internal val contentHeight: Int get() = fullHeight + lead

    /** The block's painted size at 100%. */
    val logical: Dimension get() {
        val h =
            if (isFolded) {
                metrics.headerHeight
            } else {
                val full = contentHeight
                (if (skim) null else host.compact[block.path]?.takeIf { it < full }) ?: full
            }
        val paintedHeight = if (skim) (h * host.cardMotion.shown(block.path)).roundToInt() else h
        return Dimension(blockWidth, paintedHeight)
    }

    /** Whether Tab, Enter, C and the focus outline are on this block. */
    internal val active: Boolean get() = host.activePath == block.path
    private val offset: Int get() = if (isCompact) host.scrolls[block.path] ?: 0 else 0

    /** Current body scroll at 100%. */
    internal val bodyScroll: Point get() = Point(host.horizontalScrolls[block.path] ?: 0, offset)

    /** Where the header paints from the block's top: under the viewport's top edge while the skim column scrolls past it. */
    internal val stickyTop: Int get() {
        if (!skim) return 0
        val visible = visibleRect.takeIf { !it.isEmpty } ?: return 0
        return wallStickyOffset(visible.y, height, headerHeightPx)
    }
    internal val headerHeightPx: Int get() = (metrics.headerHeight * zoom).roundToInt()

    /**
     * Whether the summary stays under the header while the rows scroll beneath it: in a compact card and in the skim column,
     * unless it would leave the rows too little room.
     */
    internal val pinsSummary: Boolean get() {
        if (!paintsSummary || isFolded) return false
        val room = cap ?: if (skim) host.viewportHeight?.takeIf { it > 0 }?.let { (it / zoom).roundToInt() } else null
        return wallPinsSummary(summary.fullHeight, metrics.headerHeight, room)
    }

    /** The height (at the current zoom) the pinned summary covers under the header; zero when the summary scrolls or is hidden. */
    internal val pinnedSummaryPx: Int get() = (pinnedSummary * zoom).roundToInt()

    /** The height (at 100%) the pinned summary covers under the header; zero when the summary scrolls or is hidden. */
    internal val pinnedSummary: Int get() = if (pinsSummary) lead else 0

    /** Where the summary band starts, from the block's top, at the current zoom: under the (sticky) header while pinned. */
    internal fun summaryTop(pinned: Boolean): Int {
        val natural = ((metrics.headerHeight + metrics.padding / 2.0 - offset) * zoom).roundToInt()
        if (!pinned) return natural
        val stuck = stickyTop + ((metrics.headerHeight + metrics.padding / 2.0) * zoom).roundToInt()
        return stuck.coerceAtMost((height - (lead * zoom).roundToInt()).coerceAtLeast(natural))
    }

    /** Where the rows show from, at the current zoom: under the (sticky) header, and under the summary while it is pinned. */
    internal fun rowsTop(pinned: Boolean): Int {
        val bodyTop = stickyTop + (metrics.headerHeight * zoom).roundToInt()
        return if (pinned) maxOf(bodyTop, summaryTop(true) + ((lead - metrics.padding / 2.0) * zoom).roundToInt()) else bodyTop
    }

    /** Where row [index] is painted, from the block's top, at the current zoom. */
    internal fun rowTop(index: Int): Int =
        ((metrics.headerHeight + metrics.padding + lead - offset + index * metrics.lineHeight) * zoom).roundToInt()

    /** Header text widths at one zoom, font and render context; paints and pointer moves lay the header out many times. */
    private inner class HeaderWidths(
        val zoom: Double,
        val font: Font,
        val frc: FontRenderContext,
    ) {
        private val titleFont = font.deriveFont(font.size2D * zoom.toFloat())
        private val controlFont = WallPaint.cardHeaderControlFont().let { it.deriveFont(it.size2D * zoom.toFloat()) }
        private val titles = HashMap<String, Float>()
        private val controls = HashMap<String, Float>()

        fun title(text: String): Float = titles.getOrPut(text) { titleFont.getStringBounds(text, frc).width.toFloat() }

        fun control(text: String): Float = controls.getOrPut(text) { controlFont.getStringBounds(text, frc).width.toFloat() }
    }

    private var headerWidths: HeaderWidths? = null

    /**
     * Widths measured in [paintContext], or, outside a paint, in the last paint's context; before the first paint, in the
     * display transform with the same text hints as paintComponent.
     */
    private fun headerWidths(
        z: Double,
        paintContext: FontRenderContext?,
    ): HeaderWidths {
        val font = WallPaint.headerFont()
        headerWidths
            ?.takeIf { it.zoom == z && it.font == font && (paintContext == null || it.frc == paintContext) }
            ?.let { return it }
        val frc =
            paintContext ?: FontRenderContext(
                getFontMetrics(font.deriveFont(font.size2D * z.toFloat())).fontRenderContext.transform,
                AntialiasingType.getKeyForCurrentScope(false),
                if (z == 1.0) UISettings.getPreferredFractionalMetricsValue() else RenderingHints.VALUE_FRACTIONALMETRICS_ON,
            )
        return HeaderWidths(z, font, frc).also { headerWidths = it }
    }

    /** Where the header's title, stats and switches sit at the current zoom, or null while the header is sketched. */
    internal fun headerLayout(
        top: Int = stickyTop,
        paintContext: FontRenderContext? = null,
    ): WallHeaderLayout? {
        val z = zoom
        if (isSketch()) return null
        val widths = headerWidths(z, paintContext)
        val controls =
            buildList {
                if (canCompact()) add(WallHeaderControl.Kind.COMPACT to compactText())
                // A file with a summary has one to show; without one, the switch asks for it when the wall can.
                if (host.hasSummary(block.path)) add(WallHeaderControl.Kind.SUMMARY to SUMMARY)
                if (host.canReview(block.path)) add(WallHeaderControl.Kind.VIEWED to VIEWED)
            }
        return wallHeaderLayout(
            title = block.title,
            stats = block.stats,
            controls = controls,
            // The menu sits at the header's right end, where the title cannot push it away.
            menu = MENU,
            pad = (metrics.padding * z).toFloat(),
            width = (blockWidth * z).toFloat(),
            top = top,
            height = headerHeightPx,
            titleWidth = widths::title,
            controlWidth = widths::control,
            slack = JBUI.scale(2),
            menuPadding = JBUI.scale(4),
        )
    }

    /** Where the Summary switch is, or null when the file has no summary and none can be asked for, or the header is sketched. */
    internal val summaryToggle: Rectangle? get() = headerLayout()?.bounds(WallHeaderControl.Kind.SUMMARY)

    /** Where the Viewed switch is, or null when the file has no viewed state, or the header is sketched. */
    internal val viewedToggle: Rectangle? get() = headerLayout()?.bounds(WallHeaderControl.Kind.VIEWED)
    internal val isViewed: Boolean get() = host.isViewed(block.path)

    private val summaryTooltip: String get() =
        when {
            showsSummary -> labels.bodyTooltip
            summary.text == null && !summary.isPending -> labels.summarizeTooltip
            else -> labels.summaryTooltip
        }

    init {
        name = "${labels.id}-block:${block.path}"
        val drag =
            object : MouseAdapter() {
                /** Where the block was grabbed at 100%, so it moves with the pointer rather than jumping to it. */
                private var grab: Point2D.Double? = null

                override fun mousePressed(e: MouseEvent) {
                    if (!skim) host.stopAnimation()
                    if (contextMenu(e)) return
                    if (!SwingUtilities.isLeftMouseButton(e)) return
                    surface.requestFocusInWindow()
                    host.activate(this@WallBlockView)
                    when (headerControlAt(e.point)) {
                        WallHeaderControl.Kind.COMPACT -> return host.toggleCompact(this@WallBlockView)
                        WallHeaderControl.Kind.SUMMARY -> return host.toggleSummary(this@WallBlockView)
                        WallHeaderControl.Kind.VIEWED -> return host.toggleViewed(this@WallBlockView)
                        WallHeaderControl.Kind.MENU -> return showMenu(e.point)
                        null -> {}
                    }
                    if (onMoreLines(e.point)) {
                        host.loadMoreLines(block.path)
                        return
                    }
                    // The skim column keeps its order; its blocks do not move.
                    if (skim) return
                    grab = Point2D.Double(e.x / zoom, e.y / zoom)
                }

                override fun mouseDragged(e: MouseEvent) {
                    val offset = grab ?: return
                    host.stopAnimation()
                    cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                    // Measured on the surface, so the block stays under the pointer while the page auto-scrolls.
                    val pointer = SwingUtilities.convertPoint(this@WallBlockView, e.point, surface)
                    val at =
                        Point(
                            (pointer.x / zoom - offset.x).roundToInt().coerceAtLeast(0),
                            (pointer.y / zoom - offset.y).roundToInt().coerceAtLeast(0),
                        )
                    host.blockMoved(this@WallBlockView, at)
                    location = Point((at.x * zoom).roundToInt(), (at.y * zoom).roundToInt())
                    if (host.linkSitesPanel(block.path) != null) host.placeLinkSites()
                    surface.revalidate()
                    surface.scrollRectToVisible(Rectangle(pointer.x, pointer.y, 1, 1))
                }

                override fun mouseReleased(e: MouseEvent) {
                    if (contextMenu(e)) return
                    if (grab == null) return
                    grab = null
                    cursor = Cursor.getDefaultCursor()
                }

                /** Hands a popup trigger (press or release, by platform) to [WallBlockHost.onContext]; true when it took the event. */
                private fun contextMenu(e: MouseEvent): Boolean {
                    val open = host.onContext
                    if (open == null || !e.isPopupTrigger || onHeaderControl(e.point)) return false
                    surface.requestFocusInWindow()
                    host.activate(this@WallBlockView)
                    open(block, lineAt(e.y), RelativePoint(e))
                    e.consume()
                    return true
                }

                override fun mouseClicked(e: MouseEvent) {
                    if (!SwingUtilities.isLeftMouseButton(e) || onHeaderControl(e.point) || onMoreLines(e.point)) return
                    if (e.clickCount == 2) {
                        if (!skim) host.stopAnimation()
                        host.openLine(block.path, lineAt(e.y))
                    } else if (e.clickCount == 1 && !skim) {
                        host.focusOnClick(block.path)
                    }
                }

                override fun mouseMoved(e: MouseEvent) {
                    cursor =
                        if (onHeaderControl(e.point) ||
                            onMoreLines(e.point)
                        ) {
                            Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                        } else {
                            Cursor.getDefaultCursor()
                        }
                }
            }
        addMouseListener(drag)
        addMouseMotionListener(drag)
        val pan = host.panOn(this) { SwingUtilities.isMiddleMouseButton(it) }
        addMouseListener(pan)
        addMouseMotionListener(pan)
        addMouseWheelListener { e ->
            // Skim blocks fit the page, so Shift+wheel can reveal a row wider than the column.
            if (skim && e.isShiftDown && !e.isControlDown && !e.isMetaDown && maxHorizontalScroll > 0) {
                val first = host.horizontalScrolls[block.path] ?: 0
                val moved =
                    (first + (e.preciseWheelRotation * WHEEL_ROWS * metrics.lineHeight).roundToInt())
                        .coerceIn(0, maxHorizontalScroll)
                if (moved != first) {
                    e.consume()
                    host.horizontalScrolls[block.path] = moved
                    repaint()
                    return@addMouseWheelListener
                }
            }
            e.consume()
            surface.dispatchEvent(SwingUtilities.convertMouseEvent(this, e, surface))
        }
        autoscrolls = true
        ToolTipManager.sharedInstance().registerComponent(this)
    }

    /** Scrolls the body (the summary and the rows under it) without moving the canvas or header. */
    internal fun scrollContent(
        dx: Int,
        dy: Int,
    ) {
        cap?.let { host.scrolls[block.path] = wallBodyScroll(offset, dy, contentHeight, it) }
        host.horizontalScrolls[block.path] = ((host.horizontalScrolls[block.path] ?: 0) + dx).coerceIn(0, maxHorizontalScroll)
        // The summary pane is a child, so it moves with the body.
        if (showsSummary) doLayout()
        repaint()
    }

    /** The characters of the block's longest row, its gutter included. */
    private val longest: Int = (block.lines.maxOfOrNull { it.text.length } ?: 0) + gutter
    internal val maxHorizontalScroll: Int get() = (longest * metrics.charWidth + 2 * metrics.padding - blockWidth).coerceAtLeast(0)
    val canScrollHorizontally: Boolean get() = maxHorizontalScroll > 0
    val canScrollVertically: Boolean get() = cap != null

    private fun headerControlAt(point: Point): WallHeaderControl.Kind? {
        val top = stickyTop
        if (point.y < top || point.y >= top + headerHeightPx) return null
        return headerLayout(top)?.controlAt(point)?.kind
    }

    private fun onHeaderControl(point: Point) = headerControlAt(point) != null

    private fun viewedTooltip(): String = if (isViewed) "Mark this file as unviewed (V)" else "Mark this file as viewed (V)"

    internal fun canLoadMoreLines(): Boolean = skim && !isFolded && block.hiddenLines > 0 && block.loadMore != null

    internal fun onMoreLines(point: Point): Boolean {
        if (!canLoadMoreLines()) return false
        if (point.y < rowsTop(pinsSummary)) return false
        return wallRowAt(point.y / zoom, offset - lead, metrics)?.let { it >= block.lines.size } == true
    }

    /** Only a block taller than the cap has anything to compact; every block of the skim column folds. */
    private fun canCompact(): Boolean = skim || isCompact || host.compactCap(metrics)?.let { contentHeight > it } == true

    /** The Compact switch's word, which folds in the skim column. */
    private fun compactText(): String =
        when {
            skim -> if (isFolded) UNFOLD else FOLD
            else -> COMPACT
        }

    private fun compactTooltip(): String =
        when {
            skim -> if (isFolded) "Show this file's rows again (C)" else "Fold this file to its header (C); Shift+C folds every file"
            isCompact -> labels.expandTooltip
            else -> labels.compactTooltip
        }

    /** The 0-based row indices currently emphasized in this block after navigating to a link target. */
    internal fun highlightedRows(): Set<Int> = host.highlightedRows(block.path)

    /** The block's "..." menu: display switches, context picker, and remove action for added cards. */
    internal fun buildMenu(): JPopupMenu {
        val menu = JPopupMenu().apply { name = "${labels.id}-menu:${block.path}" }

        fun item(
            text: String,
            tooltip: String?,
            enabled: Boolean,
            action: () -> Unit,
        ) {
            menu.add(
                JMenuItem(text).apply {
                    name = "${labels.id}-menu-item:$text"
                    toolTipText = tooltip
                    isEnabled = enabled
                    addActionListener { action() }
                },
            )
        }
        item(if (isCompact) "Expand" else compactText(), compactTooltip(), canCompact()) {
            host.toggleCompact(this@WallBlockView)
        }
        item(if (showsSummary) "Hide Summary" else SUMMARY, summaryTooltip, host.hasSummary(block.path)) {
            host.toggleSummary(this@WallBlockView)
        }
        if (host.canReview(block.path)) {
            item(if (isViewed) "Mark Unviewed" else "Mark Viewed", viewedTooltip(), true) {
                host.toggleViewed(this@WallBlockView)
            }
        }
        // The Chat tab scrolls away with a tall skim block's top; its sticky header keeps the chat in reach.
        if (host.chats != null && skim) {
            item(if (host.chatShown(block.path)) "Hide Chat" else "Chat", labels.chatTabTooltip, true) {
                host.toggleChat(block.path)
            }
        }
        if (canLoadMoreLines()) {
            item("Load Remaining ${block.hiddenLines} Lines", "Show the remaining lines of this file", true) {
                host.loadMoreLines(block.path)
            }
        }
        host.linkSitesPanel(block.path)?.let { panel ->
            item("${panel.sites.title}…", "Jump to one of the listed declarations in this file", true) {
                host.showLinkSitesPopup(this@WallBlockView, panel.sites)
            }
        }
        val openContext = host.onContext
        if (openContext != null) {
            item("Context…", "Explore this file in other views", true) {
                openContext(block, null, RelativePoint(this, Point(width - 10, metrics.headerHeight / 2)))
            }
        } else {
            host.openOnCanvas?.let { open ->
                item("Open on Canvas", "Explore this file as source cards on a canvas session", true) { open(block.path) }
            }
        }
        host.onRemoveBlock?.takeIf { host.linkHost?.isAddedCard(block.path) == true }?.let { remove ->
            item("Remove from Wall", "Remove this added file from the wall", true) {
                remove(block.path)
            }
        }
        return menu
    }

    private fun showMenu(at: Point) {
        buildMenu().show(this, at.x, at.y)
    }

    override fun doLayout() {
        if (width <= 2 || height <= 2) return
        // The summary stays under the header while the rows scroll, unless it is too tall and scrolls away with them.
        if (paintsSummary && summary.isAttached) summary.layout(summaryTop(pinsSummary), (lead * zoom).roundToInt())
    }

    override fun paintComponent(g: Graphics) = painter.paint(g)

    override fun paintChildren(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            val clipTop = stickyTop + (metrics.headerHeight * zoom).roundToInt()
            g2.clipRect(1, clipTop, (width - 2).coerceAtLeast(0), (height - clipTop - 1).coerceAtLeast(0))
            WallPaint.applyOpacity(g2, host.summaryMotion.alpha(block.path))
            super.paintChildren(g2)
        } finally {
            g2.dispose()
        }
    }

    override fun getToolTipText(event: MouseEvent): String? =
        when (headerControlAt(event.point)) {
            WallHeaderControl.Kind.COMPACT -> compactTooltip()
            WallHeaderControl.Kind.SUMMARY -> summaryTooltip
            WallHeaderControl.Kind.VIEWED -> viewedTooltip()
            WallHeaderControl.Kind.MENU -> "More actions"
            null -> if (onMoreLines(event.point)) "Load the remaining ${block.hiddenLines} lines of this file" else null
        }

    override fun getPreferredSize() = logical.let { Dimension((it.width * zoom).roundToInt(), (it.height * zoom).roundToInt()) }

    override fun contains(
        x: Int,
        y: Int,
    ): Boolean = !host.cardMotion.moving(block.path) && super.contains(x, y)

    override fun paint(g: Graphics) {
        val alpha = host.cardMotion.alpha(block.path)
        if (alpha <= 0.0) return
        if (alpha >= 1.0) {
            super.paint(g)
            return
        }
        val faded = g.create() as Graphics2D
        try {
            WallPaint.applyOpacity(faded, alpha)
            super.paint(faded)
        } finally {
            faded.dispose()
        }
    }

    /** The row at [y] (painted, at the current zoom), or null on the header and padding. */
    internal fun lineAt(y: Int): WallLine? {
        if (isFolded) return null
        // The rows the sticky header and a pinned summary cover are not under the pointer; they are.
        if (y < rowsTop(pinsSummary)) return null
        return wallRowAt(y / zoom, offset - lead, metrics)?.let(block.lines::getOrNull)
    }

    companion object {
        /** How many rows one notch of the wheel scrolls. */
        const val WHEEL_ROWS = 3
        private const val COMPACT = "Compact"
        private const val FOLD = "Fold"
        private const val UNFOLD = "Unfold"
        private const val SUMMARY = "Summary"
        private const val VIEWED = "Viewed"
        private const val MENU = "..."
    }
}
