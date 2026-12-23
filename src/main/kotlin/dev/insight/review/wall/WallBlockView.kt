package dev.insight.review.wall

import com.intellij.ide.ui.AntialiasingType
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.diff.DiffColors
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.ui.LinkedTextPane
import dev.insight.ui.pixelBorder
import java.awt.BasicStroke
import java.awt.Color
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
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import javax.swing.text.View
import kotlin.math.ceil
import kotlin.math.floor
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

    /** The block's width at 100%: the cards' shared width, or the skim column's, which follows the page. */
    internal var blockWidth: Int = initialWidth

    /** The block's whole height at 100%. */
    val fullHeight = wallBlockHeight(block, metrics)

    /** The characters of the line-number gutter source rows paint before their text; none for diff rows. */
    private val gutter = wallGutterChars(block)
    private val skim: Boolean get() = host.mode == WallMode.SKIM

    /** The cap (at 100%) while the block is compact; the skim column never caps. */
    private val cap: Int? get() = if (skim) null else host.compact[block.path]?.takeIf { it < contentHeight }
    internal val capHeight: Int? get() = cap
    internal val isCompact: Boolean get() = cap != null

    /** Whether the skim column shows the block as its header alone. */
    internal val isFolded: Boolean get() = skim && block.path in host.folded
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
    internal val summaryTextPane: LinkedTextPane? get() = summaryPane

    private fun invalidateSummaryHeight() {
        summaryRevision++
        cachedSummaryLogicalHeight = -1
    }

    override fun updateUI() {
        super.updateUI()
        appliedSummaryZoom = Double.NaN
        invalidateSummaryHeight()
    }

    private fun isSketch(): Boolean = WallPaint.textFont().size2D * zoom.toFloat() < WallPaint.SKETCH_FONT_SIZE

    private fun richSummaryAvailable(): Boolean =
        host.project != null &&
            host.textScope != null &&
            summary != null &&
            !isSketch() &&
            (block.path in host.activeSummaryPaths || (!showsSummary && host.summaryMotion.moving(block.path) && summaryPane != null))

    internal val paintsSummary: Boolean
        get() = showsSummary || (!isFolded && host.summaryMotion.moving(block.path))

    /** The summary rows shown above the block's rows when the rich summary is not available, and the height (at 100%) the summary takes. */
    private val inlineSummary: List<String> get() = if (paintsSummary && !richSummaryAvailable()) summaryRows() else emptyList()
    private val fullSummaryHeight: Int get() =
        when {
            !paintsSummary -> 0
            richSummaryAvailable() -> measureSummaryPaneLogicalHeight() + metrics.padding / 2
            else -> inlineSummary.size.takeIf { it > 0 }?.let { it * metrics.lineHeight + metrics.padding } ?: 0
        }
    private val lead: Int get() = (fullSummaryHeight * host.summaryMotion.shown(block.path)).roundToInt()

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
    private val headerHeightPx: Int get() = (metrics.headerHeight * zoom).roundToInt()

    /**
     * Whether the summary stays under the header while the rows scroll beneath it: in a compact card and in the skim column,
     * unless it would leave the rows too little room.
     */
    private val pinsSummary: Boolean get() {
        if (!paintsSummary || isFolded) return false
        val room = cap ?: if (skim) host.viewportHeight?.takeIf { it > 0 }?.let { (it / zoom).roundToInt() } else null
        return wallPinsSummary(fullSummaryHeight, metrics.headerHeight, room)
    }

    /** The height (at the current zoom) the pinned summary covers under the header; zero when the summary scrolls or is hidden. */
    internal val pinnedSummaryPx: Int get() = (pinnedSummary * zoom).roundToInt()

    /** The height (at 100%) the pinned summary covers under the header; zero when the summary scrolls or is hidden. */
    internal val pinnedSummary: Int get() = if (pinsSummary) lead else 0

    /** Where the summary band starts, from the block's top, at the current zoom: under the (sticky) header while pinned. */
    private fun summaryTop(pinned: Boolean): Int {
        val natural = ((metrics.headerHeight + metrics.padding / 2.0 - offset) * zoom).roundToInt()
        if (!pinned) return natural
        val stuck = stickyTop + ((metrics.headerHeight + metrics.padding / 2.0) * zoom).roundToInt()
        return stuck.coerceAtMost((height - (lead * zoom).roundToInt()).coerceAtLeast(natural))
    }

    /** Where the rows show from, at the current zoom: under the (sticky) header, and under the summary while it is pinned. */
    private fun rowsTop(pinned: Boolean): Int {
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
    private fun headerLayout(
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
    private val summary: String? get() = host.summaryState.text(block.path)

    /** Whether the file's summary is being written and has not arrived yet. */
    private val writingSummary: Boolean get() = host.summaryState.isPending(block.path)

    /** Whether the summary, or the note that it is being written, is shown in place of the rows. */
    internal val showsSummary: Boolean get() = host.summaryState.isShown(block.path)
    private val summaryTooltip: String get() =
        when {
            showsSummary -> labels.bodyTooltip
            summary == null && !writingSummary -> labels.summarizeTooltip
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
    private val maxHorizontalScroll: Int get() = (longest * metrics.charWidth + 2 * metrics.padding - blockWidth).coerceAtLeast(0)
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
            item("Context…", "Explore this file in other host.views", true) {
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

    /** Ensures [summaryPane] and its inline wrapper match the current zoom and summary visibility. */
    internal fun syncSummary() {
        val activeRich = paintsSummary && !isFolded && richSummaryAvailable()
        if (!activeRich) {
            inlineSummaryHolder?.takeIf { it.parent === this }?.let(::remove)
            if (!showsSummary || block.path !in host.activeSummaryPaths) {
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
                    name = "${labels.id}-summary:${block.path}"
                    navigator = host.textNavigator(block.path, fromChat = false)
                    onRendered = { onSummaryRendered() }
                    addMouseListener(
                        object : MouseAdapter() {
                            override fun mousePressed(e: MouseEvent) {
                                if (SwingUtilities.isLeftMouseButton(e)) {
                                    if (!skim) host.stopAnimation()
                                    surface.requestFocusInWindow()
                                    host.activate(this@WallBlockView)
                                } else if (SwingUtilities.isMiddleMouseButton(e)) {
                                    this@WallBlockView.dispatchEvent(SwingUtilities.convertMouseEvent(this@apply, e, this@WallBlockView))
                                }
                                if (e.isPopupTrigger && !e.isConsumed) {
                                    surface.requestFocusInWindow()
                                    host.activate(this@WallBlockView)
                                    host.onContext?.invoke(block, null, RelativePoint(e))
                                    e.consume()
                                }
                            }

                            override fun mouseReleased(e: MouseEvent) {
                                if (SwingUtilities.isMiddleMouseButton(e)) {
                                    this@WallBlockView.dispatchEvent(SwingUtilities.convertMouseEvent(this@apply, e, this@WallBlockView))
                                }
                                if (e.isPopupTrigger && !e.isConsumed) {
                                    surface.requestFocusInWindow()
                                    host.activate(this@WallBlockView)
                                    host.onContext?.invoke(block, null, RelativePoint(e))
                                    e.consume()
                                }
                            }

                            override fun mouseClicked(e: MouseEvent) {
                                if (!skim && !e.isConsumed && SwingUtilities.isLeftMouseButton(e) && e.clickCount == 1) {
                                    host.focusOnClick(block.path)
                                }
                            }
                        },
                    )
                    addMouseMotionListener(
                        object : MouseAdapter() {
                            override fun mouseDragged(e: MouseEvent) {
                                if (SwingUtilities.isMiddleMouseButton(e)) {
                                    this@WallBlockView.dispatchEvent(SwingUtilities.convertMouseEvent(this@apply, e, this@WallBlockView))
                                }
                            }
                        },
                    )
                    addMouseWheelListener { e ->
                        e.consume()
                        this@WallBlockView.dispatchEvent(SwingUtilities.convertMouseEvent(this@apply, e, this@WallBlockView))
                    }
                }.also { summaryPane = it }
        updateSummaryPaneAppearance(pane)
        val nextMarkdown = summary.orEmpty()
        val markdownChanged = created || pane.markdown != nextMarkdown
        pane.markdown = nextMarkdown
        if (markdownChanged) invalidateSummaryHeight()
        val holder = inlineSummaryHolder ?: InlineSummaryHolder().also { inlineSummaryHolder = it }
        if (pane.parent !== holder) {
            holder.removeAll()
            holder.add(pane)
        }
        if (holder.parent !== this) add(holder)
        if (width > 0 && height > 0) doLayout()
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
        host.blockResized(this)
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
            cachedSummaryBlockWidth == blockWidth &&
            cachedSummaryZoom == zoom
        ) {
            return cachedSummaryLogicalHeight
        }
        val targetW = ((blockWidth * zoom).roundToInt() - 2).coerceAtLeast(JBUI.scale(40))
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
            cachedSummaryBlockWidth = blockWidth
            cachedSummaryZoom = zoom
            cachedSummaryLogicalHeight = logicalH
            return logicalH
        }
        return summaryRows().size * metrics.lineHeight + metrics.padding
    }

    override fun doLayout() {
        if (width <= 2 || height <= 2) return
        val z = zoom
        if (paintsSummary && inlineSummaryHolder?.parent === this) {
            val holder = inlineSummaryHolder!!
            val pane = summaryPane!!
            updateSummaryPaneAppearance(pane)
            // The summary stays under the header while the rows scroll, unless it is too tall and scrolls away with them.
            val topPx = summaryTop(pinsSummary)
            val bandH = minOf((measureSummaryPaneLogicalHeight() * z).roundToInt(), (lead * z).roundToInt())
            val bounds = Rectangle(1, topPx, (width - 2).coerceAtLeast(1), bandH)
            if (holder.bounds != bounds) holder.bounds = bounds
            holder.doLayout()
        }
    }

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
            val clipTop = stickyTop + (metrics.headerHeight * zoom).roundToInt()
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
            summary ?: if (writingSummary) labels.summarizing else "",
            (blockWidth - 2 * metrics.padding) / metrics.charWidth.coerceAtLeast(1),
        )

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

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        val z = zoom
        val arc = (JBUI.scale(8) * z).roundToInt().coerceAtLeast(2)
        try {
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            // Zoomed text keeps its advance in proportion, so rows stay as wide as the block was sized for.
            if (z != 1.0) g2.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
            val scheme = WallPaint.scheme()
            val background = scheme.defaultBackground
            val muted = UIUtil.getContextHelpForeground()
            g2.color = background
            g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.color = ColorUtil.withAlpha(JBColor.border(), 0.6)
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.clipRect(1, 1, width - 2, height - 2)
            val text = WallPaint.textFont().let { it.deriveFont(it.size2D * z.toFloat()) }
            // Below a legible size rows are drawn as their shapes, which reads better in an overview and paints faster.
            val sketch = text.size2D < WallPaint.SKETCH_FONT_SIZE
            // The header stays put while a compact body scrolls beneath it, and sticks to the page's top in the skim column.
            val stick = stickyTop
            paintHeader(g2, scheme, muted, sketch, stick)
            val bodyTop = stick + headerHeightPx
            if (stick > 0) {
                g2.color = ColorUtil.withAlpha(JBColor.border(), 0.6)
                g2.drawLine(1, bodyTop - 1, width - 2, bodyTop - 1)
            }
            g2.clipRect(0, bodyTop, width, height - bodyTop)
            g2.font = text
            val ascent = g2.fontMetrics.ascent
            val pad = metrics.padding * z
            val lineHeight = metrics.lineHeight * z
            val inline = inlineSummary
            val pinned = pinsSummary
            if (inline.isNotEmpty() && inlineSummaryHolder?.parent !== this) {
                val band = g2.create() as Graphics2D
                try {
                    val bandTop = summaryTop(pinned)
                    band.clipRect(1, bandTop, width - 2, (lead * z).roundToInt())
                    WallPaint.applyOpacity(band, host.summaryMotion.alpha(block.path))
                    paintInlineSummary(band, inline, scheme, background, sketch, ascent, bandTop)
                } finally {
                    band.dispose()
                }
            }
            // A pinned summary stays in view: the rows scroll beneath it rather than over it.
            val rowsTop = rowsTop(pinned)
            if (pinned && rowsTop > bodyTop) {
                if (offset > 0 || stick > 0) {
                    g2.color = ColorUtil.withAlpha(JBColor.border(), 0.6)
                    g2.drawLine(1, rowsTop - 1, width - 2, rowsTop - 1)
                }
                g2.clipRect(0, rowsTop, width, height - rowsTop)
            }
            val top = (metrics.headerHeight + metrics.padding + lead - offset) * z

            fun rowTop(index: Int) = (top + index * lineHeight).roundToInt()
            val clip = g2.clipBounds ?: Rectangle(0, 0, width, height)
            val from = floor((clip.y - top) / lineHeight).toInt().coerceAtLeast(0)
            val to = (ceil((clip.y + clip.height - top) / lineHeight).toInt() + 1).coerceAtMost(block.lines.size)
            val bodyTransform = g2.transform
            val horizontal = host.horizontalScrolls[block.path] ?: 0
            g2.translate(-horizontal * z, 0.0)
            val spans = host.rowSpans(block)
            val added = WallPaint.tint(scheme, DiffColors.DIFF_INSERTED, WallPaint.ADDED, background)
            val removed = WallPaint.tint(scheme, DiffColors.DIFF_DELETED, WallPaint.REMOVED, background)
            val highlighted = host.highlightedRows(block.path)
            val focusColor = JBUI.CurrentTheme.Focus.focusColor()
            for (index in from until to) {
                val line = block.lines[index]
                val y = rowTop(index)
                val next = rowTop(index + 1)
                val rowX = (horizontal * z).roundToInt() + 1
                when (line.kind) {
                    WallLine.Kind.ADDED -> added
                    WallLine.Kind.REMOVED -> removed
                    else -> null
                }?.let {
                    g2.color = it
                    g2.fillRect(rowX, y, width - 2, next - y)
                }
                if (index in highlighted) {
                    g2.color = ColorUtil.withAlpha(focusColor, 0.14)
                    g2.fillRect(rowX, y, width - 2, next - y)
                    g2.color = focusColor
                    val barW = (JBUI.scale(3) * z).roundToInt().coerceAtLeast(2)
                    g2.fillRect(rowX, y, barW, next - y)
                }
                val baseline = (top + index * lineHeight + ascent).toFloat()
                if (line.kind == WallLine.Kind.SOURCE) {
                    // A source row has no marker: its number, right-aligned in the gutter, comes before its text.
                    val indent = pad + (gutter - 1) * metrics.charWidth * z
                    if (!sketch) {
                        g2.color = ColorUtil.withAlpha(muted, 0.8)
                        g2.drawString(
                            line.new
                                ?.toString()
                                .orEmpty()
                                .padStart(gutter - 1),
                            pad.toFloat(),
                            baseline,
                        )
                    }
                    g2.color = scheme.defaultForeground
                    if (sketch) {
                        sketch(g2, " " + line.text, indent, y, next - y)
                    } else {
                        drawRow(g2, line.text, (indent + metrics.charWidth * z).toFloat(), baseline, spans?.getOrNull(index))
                    }
                    continue
                }
                g2.color =
                    when (line.kind) {
                        WallLine.Kind.HUNK, WallLine.Kind.NOTE -> muted
                        else -> scheme.defaultForeground
                    }
                if (sketch) {
                    sketch(g2, line.text, pad, y, next - y)
                } else {
                    drawRow(g2, line.text, pad.toFloat(), baseline, spans?.getOrNull(index))
                }
            }
            val canExpand = canLoadMoreLines()
            val footer =
                when {
                    block.lines.isEmpty() -> labels.emptyBlock
                    canExpand -> labels.hiddenSkimLines(block.hiddenLines)
                    block.hiddenLines > 0 -> labels.hiddenLines(block.hiddenLines)
                    else -> null
                }
            if (footer != null && !sketch) {
                g2.color = if (canExpand) JBUI.CurrentTheme.Link.Foreground.ENABLED else muted
                g2.drawString(footer, pad.toFloat(), (top + block.lines.size * lineHeight + ascent).toFloat())
            }
            g2.transform = bodyTransform
            cap?.let { paintScrollIndicator(g2, it, rowsTop, muted) }
            paintHorizontalScrollIndicator(g2, horizontal, muted)
        } finally {
            g2.dispose()
        }
        if (active && surface.isFocusOwner) paintFocus(g, arc)
    }

    /** The summary [rows], painted as text where the rich summary is not available, on a quiet band from [topPx] above the block's rows. */
    private fun paintInlineSummary(
        g2: Graphics2D,
        rows: List<String>,
        scheme: EditorColorsScheme,
        background: Color,
        sketch: Boolean,
        ascent: Int,
        topPx: Int,
    ) {
        val z = zoom
        val pad = metrics.padding * z
        val lineHeight = metrics.lineHeight * z
        val top = topPx.toDouble()
        g2.color = ColorUtil.mix(background, JBUI.CurrentTheme.Link.Foreground.ENABLED, 0.07)
        g2.fillRect(1, top.roundToInt(), width - 2, (rows.size * lineHeight + pad / 2).roundToInt())
        g2.color = scheme.defaultForeground
        val first = top + pad / 2
        val clip = g2.clipBounds ?: Rectangle(0, 0, width, height)
        val from = floor((clip.y - first) / lineHeight).toInt().coerceAtLeast(0)
        val to = (ceil((clip.y + clip.height - first) / lineHeight).toInt() + 1).coerceAtMost(rows.size)
        for (index in from until to) {
            val y = (first + index * lineHeight).roundToInt()
            if (sketch) {
                sketch(g2, " " + rows[index], pad, y, (first + (index + 1) * lineHeight).roundToInt() - y)
            } else {
                g2.drawString(rows[index], pad.toFloat(), (first + index * lineHeight + ascent).toFloat())
            }
        }
    }

    /** Fonts in the bold and italic styles of the last row font, which every row of a paint shares. */
    private var styled: Pair<Font, MutableMap<Int, Font>>? = null

    /**
     * [text] in the current font and colour, with its syntax [spans] in their own colours and styles. Each piece advances by
     * its width in the plain font, so columns stay where the plain row has them.
     */
    private fun drawRow(
        g2: Graphics2D,
        text: String,
        x: Float,
        baseline: Float,
        spans: List<WallSpan>?,
    ) {
        if (spans == null) {
            g2.drawString(text, x, baseline)
            return
        }
        val base = g2.font
        val color = g2.color
        val fonts = styled?.takeIf { it.first == base }?.second ?: mutableMapOf<Int, Font>().also { styled = base to it }
        val context = g2.fontRenderContext
        var at = x
        for ((piece, style) in wallSegments(text, spans)) {
            g2.font = style?.fontStyle?.takeIf { it != Font.PLAIN }?.let { fonts.getOrPut(it) { base.deriveFont(it) } } ?: base
            g2.color = style?.color ?: color
            g2.drawString(piece, at, baseline)
            at += base.getStringBounds(piece, context).width.toFloat()
        }
        g2.font = base
        g2.color = color
    }

    /** A thin, quiet thumb at the right edge showing which part of a compact body is in view. */
    private fun paintScrollIndicator(
        g2: Graphics2D,
        cap: Int,
        bodyTop: Int,
        muted: Color,
    ) {
        val inset = (metrics.padding * zoom).roundToInt().coerceAtLeast(1)
        val track = height - bodyTop - 2 * inset
        val body = contentHeight - metrics.headerHeight
        if (track <= 0 || body <= 0) return
        val thumb =
            (track.toDouble() * (cap - metrics.headerHeight) / body).roundToInt().coerceIn(
                JBUI.scale(8).coerceAtMost(track),
                track,
            )
        val y = bodyTop + inset + ((track - thumb).toDouble() * offset / (contentHeight - cap)).roundToInt()
        val thickness = JBUI.scale(3)
        g2.color = ColorUtil.withAlpha(muted, 0.35)
        g2.fillRoundRect(width - thickness - JBUI.scale(2), y, thickness, thumb, thickness, thickness)
    }

    private fun paintHorizontalScrollIndicator(
        g2: Graphics2D,
        offset: Int,
        muted: Color,
    ) {
        val max = maxHorizontalScroll
        if (max == 0) return
        val inset = (metrics.padding * zoom).roundToInt().coerceAtLeast(1)
        val track = width - 2 * inset
        if (track <= 0) return
        val thumb = (track.toDouble() * blockWidth / (blockWidth + max)).roundToInt().coerceIn(1, track)
        val x = inset + ((track - thumb).toDouble() * offset / max).roundToInt()
        val thickness = JBUI.scale(3)
        g2.color = ColorUtil.withAlpha(muted, 0.35)
        g2.fillRoundRect(x, height - thickness - JBUI.scale(2), thumb, thickness, thickness, thickness)
    }

    /** A thin focus-coloured outline in place of the border. */
    private fun paintFocus(
        g: Graphics,
        arc: Int,
    ) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val stroke = JBUIScale.scale(1.5f)
            g2.color = JBUI.CurrentTheme.Focus.focusColor()
            g2.stroke = BasicStroke(stroke)
            g2.draw(RoundRectangle2D.Float(stroke / 2, stroke / 2, width - stroke, height - stroke, arc.toFloat(), arc.toFloat()))
        } finally {
            g2.dispose()
        }
    }

    /** [text]'s shape as a soft bar from its indent to its end, for zooms too small to read. */
    private fun sketch(
        g2: Graphics2D,
        text: String,
        pad: Double,
        y: Int,
        height: Int,
    ) {
        val indent = text.drop(1).takeWhile { it == ' ' }.length + 1
        val length = text.trimEnd().length - indent
        if (length <= 0) return
        val char = metrics.charWidth * zoom
        val x = (pad + indent * char).roundToInt()
        val color = g2.color
        g2.color = ColorUtil.withAlpha(color, 0.35)
        g2.fillRect(
            x,
            y + height / 4,
            (length * char).roundToInt().coerceAtMost(width - x).coerceAtLeast(1),
            (height / 2).coerceAtLeast(1),
        )
        g2.color = color
    }

    /** The path with its folder muted, then the block's stats and the Compact and Summary switches, in a smaller editor font. */
    private fun paintHeader(
        g2: Graphics2D,
        scheme: EditorColorsScheme,
        muted: Color,
        sketch: Boolean,
        top: Int,
    ) {
        val z = zoom
        val headerHeight = metrics.headerHeight * z
        val title = block.title
        val layout = if (sketch) null else headerLayout(top, g2.fontRenderContext)
        if (layout == null) {
            g2.color = scheme.defaultForeground
            sketch(
                g2,
                " " + title,
                metrics.padding * z - metrics.charWidth * z,
                top + (headerHeight / 4).roundToInt(),
                (
                    headerHeight /
                        2
                ).roundToInt(),
            )
            return
        }
        val split = title.lastIndexOf('/') + 1
        val titleFont = WallPaint.headerFont().let { it.deriveFont(it.size2D * z.toFloat()) }
        g2.font = titleFont
        val fm = g2.fontMetrics
        val baseline = (top + (headerHeight - fm.height) / 2 + fm.ascent + JBUI.scale(1) * z).toFloat()
        g2.color = muted
        g2.drawString(title.substring(0, split), layout.folderX, baseline)
        // A folded or viewed file reads as set aside.
        g2.color = if (isFolded || isViewed) muted else scheme.defaultForeground
        g2.drawString(title.substring(split), layout.nameX, baseline)
        layout.statsX?.let {
            g2.color = ColorUtil.withAlpha(muted, 0.8)
            g2.drawString(block.stats, it, baseline)
        }
        g2.font = WallPaint.cardHeaderControlFont().let { it.deriveFont(it.size2D * z.toFloat()) }
        val link = JBUI.CurrentTheme.Link.Foreground.ENABLED
        val quiet = ColorUtil.withAlpha(muted, 0.7)
        for (control in layout.controls) {
            val on =
                when (control.kind) {
                    WallHeaderControl.Kind.COMPACT -> isCompact || isFolded
                    WallHeaderControl.Kind.SUMMARY -> showsSummary
                    WallHeaderControl.Kind.VIEWED -> isViewed
                    WallHeaderControl.Kind.MENU -> false
                }
            g2.color = if (on) link else quiet
            g2.drawString(control.text, control.textX, baseline)
        }
        // The skim column says where the file sits in it, so a long read keeps its bearings.
        if (skim) {
            g2.font = titleFont.deriveFont(titleFont.size2D * WallPaint.CARD_HEADER_QUIET_SCALE)
            val small = g2.fontMetrics
            val place = "${host.views.indexOf(this@WallBlockView) + 1} / ${host.views.size}"
            val placeX = layout.right - small.stringWidth(place) - small.charWidth(' ') * 2
            if (placeX >= layout.end) {
                g2.color = quiet
                g2.drawString(place, placeX, baseline)
            }
        }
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
