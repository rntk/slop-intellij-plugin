package dev.insight.callgraph

import com.intellij.ui.ColorUtil
import com.intellij.ui.Gray
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.EdgeStyle
import dev.insight.graph.Emphasis
import dev.insight.graph.FileGraphHighlight
import dev.insight.graph.GraphDecorations
import dev.insight.graph.LegendEntry
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import dev.insight.ui.accent
import dev.insight.ui.accessibleAs
import dev.insight.ui.paintFocusRing
import dev.insight.ui.useCtrlTabTraversal
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Area
import java.awt.geom.Path2D
import java.awt.geom.Point2D
import java.awt.geom.Rectangle2D
import java.awt.geom.RoundRectangle2D
import javax.swing.AbstractAction
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.ToolTipManager
import kotlin.math.atan2
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

private val rootFill = JBColor(Color(232, 232, 252), Color(58, 58, 92))

/** Opacity of nodes and edges outside the highlighted file's neighbourhood, so the highlight stands out. */
private const val MUTED_ALPHA = 0.25f

/** Opacity of [Emphasis.FAINT] nodes that are not selected, highlighted or spotlighted. */
private const val FAINT_ALPHA = 0.55f

/** The colour stripe stays at least this opaque, however low the confidence. */
private const val MIN_STRIPE_ALPHA = 0.35

private val errorColor = JBColor(Color(200, 40, 40), Color(235, 95, 95))
private val matchFill = JBColor(Color(255, 236, 150), Color(98, 86, 40))
private val stepText = JBColor(Color.WHITE, Gray._30)

/** Theme-aware Java2D rendering of a [CallGraph]: callers on the left, callees on the right. */
class CallGraphCanvas(
    private val onSelect: (Int?) -> Unit,
    private val onOpen: (Int) -> Unit,
    private val popup: ((Int) -> JPopupMenu?)? = null,
    private val menuOnClick: Boolean = false,
) : JPanel(),
    Scrollable {
    private var graph: CallGraph? = null
    private var weights: Map<CallGraphEdge, Int> = emptyMap()
    private var layout: GraphLayout? = null
    private var highlight = FileGraphHighlight(emptySet(), emptySet())
    private var decorations = GraphDecorations.NONE

    /** Search matches; when set, other nodes are muted and the file highlight and spotlight give way. */
    private var matches: Set<Int>? = null
    private var currentMatch: Int? = null
    private var scale = 1.0
    var zoom: Double
        get() = scale
        set(value) {
            zoomAt(value)
        }

    private val viewport: JViewport?
        get() = SwingUtilities.getAncestorOfClass(JViewport::class.java, this) as? JViewport

    /** Keeps the graph point under the cursor (or viewport centre) stationary while scaling. */
    fun zoomAt(
        value: Double,
        anchor: Point? = null,
    ) {
        val next = value.coerceIn(0.15, 2.0)
        if (next == scale) return
        val view = viewport
        val position = view?.viewPosition ?: Point()
        val point =
            anchor ?: Point(
                position.x + (view?.extentSize?.width ?: width) / 2,
                position.y + (view?.extentSize?.height ?: height) / 2,
            )
        val old = scale
        scale = next
        revalidate()
        if (view != null) {
            view.viewSize = preferredSize
            moveViewport(zoomedViewPosition(point, position, old, next))
        }
        firePropertyChange("zoom", old, next)
        repaint()
    }

    private fun moveViewport(position: Point) {
        val view = viewport ?: return
        view.viewPosition = clampedViewPosition(position, preferredSize, view.extentSize)
    }

    fun highlight(value: FileGraphHighlight) {
        highlight = value
        repaint()
    }

    /**
     * Paints the enrichment overlay on top of the graph. The overlay refers to displayed ids, so the caller sets it
     * again (or [GraphDecorations.NONE]) after every [show].
     */
    fun decorate(value: GraphDecorations) {
        decorations = value
        updateScrollMode()
        repaint()
    }

    /** The legend is painted at a fixed spot of the viewport, which blit scrolling would smear. */
    private fun updateScrollMode() {
        viewport?.scrollMode = if (decorations.legend.isEmpty()) JViewport.BLIT_SCROLL_MODE else JViewport.SIMPLE_SCROLL_MODE
    }

    override fun addNotify() {
        super.addNotify()
        updateScrollMode()
    }

    fun revealFile() {
        val boxes = layout?.boxes.orEmpty()
        val id =
            graph?.nodes?.firstOrNull { it.id in highlight.owned && it.kind == SymbolKind.FILE && it.id in boxes }?.id
                ?: highlight.owned.firstOrNull { it in boxes }
        reveal(id ?: return)
    }

    fun reveal(id: Int) {
        val box = layout?.boxes?.get(id) ?: return
        scrollRectToVisible(scaledBox(box, zoom))
    }

    /** Centres the node in the viewport, first zooming in to [minZoom] if the graph is shown smaller. */
    fun zoomTo(
        id: Int,
        minZoom: Double = 1.0,
    ) {
        val box = layout?.boxes?.get(id) ?: return
        if (zoom < minZoom) zoomAt(minZoom)
        val view = viewport ?: return reveal(id)
        moveViewport(
            Point(
                (box.centerX * zoom - view.extentSize.width / 2.0).roundToInt(),
                (box.centerY * zoom - view.extentSize.height / 2.0).roundToInt(),
            ),
        )
        repaint()
    }

    /**
     * Marks search [matches] (displayed ids) and the [current] one; null clears the marks. Like [decorate], the
     * caller sets them again after every [show].
     */
    fun markMatches(
        matches: Set<Int>?,
        current: Int? = null,
    ) {
        this.matches = matches
        currentMatch = current
        repaint()
    }

    var selected: Int? = null
        private set

    init {
        isFocusable = true
        useCtrlTabTraversal()
        accessibleAs("Call graph", "No call graph shown")
        addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) = repaint()

                override fun focusLost(e: FocusEvent) = repaint()
            },
        )
        ToolTipManager.sharedInstance().registerComponent(this)
        val mouse =
            object : MouseAdapter() {
                private var start: Point? = null
                private var startPosition = Point()
                private var dragged = false

                override fun mousePressed(e: MouseEvent) {
                    if (showPopup(e)) return
                    if (!SwingUtilities.isLeftMouseButton(e) && !SwingUtilities.isMiddleMouseButton(e)) return
                    requestFocusInWindow()
                    start = viewport?.let { SwingUtilities.convertPoint(this@CallGraphCanvas, e.point, it) }
                    startPosition = viewport?.viewPosition ?: Point()
                    dragged = false
                }

                override fun mouseDragged(e: MouseEvent) {
                    val origin = start ?: return
                    val view = viewport ?: return
                    val point = SwingUtilities.convertPoint(this@CallGraphCanvas, e.point, view)
                    if (!dragged && origin.distance(point) < JBUI.scale(4)) return
                    dragged = true
                    cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                    moveViewport(Point(startPosition.x + origin.x - point.x, startPosition.y + origin.y - point.y))
                }

                override fun mouseReleased(e: MouseEvent) {
                    if (showPopup(e)) return
                    if (start == null) return
                    if (!dragged && SwingUtilities.isLeftMouseButton(e)) {
                        select(nodeAt(e.point))
                        if (e.clickCount == 2) {
                            selected?.let(onOpen)
                        } else if (menuOnClick) {
                            selected?.let { popup?.invoke(it)?.show(this@CallGraphCanvas, e.x, e.y) }
                        }
                    }
                    start = null
                    cursor = Cursor.getDefaultCursor()
                }
            }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        addMouseWheelListener { event ->
            zoomAt(zoom * 1.15.pow(-event.preciseWheelRotation), event.point)
            event.consume()
        }
        getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke("ENTER"), "open")
        getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke("SPACE"), "open")
        actionMap.put(
            "open",
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) {
                    selected?.let(onOpen)
                }
            },
        )

        fun bind(
            strokes: List<String>,
            id: String,
            action: () -> Unit,
        ) {
            strokes.forEach { getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(it), id) }
            actionMap.put(
                id,
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent?) = action()
                },
            )
        }
        bind(listOf("ESCAPE"), "clear-selection") { select(null) }
        bind(listOf("TAB"), "next-node") { stepNode(forward = true) }
        bind(listOf("shift TAB"), "prev-node") { stepNode(forward = false) }
        bind(listOf("PAGE_UP"), "page-up") {
            val view = viewport ?: return@bind
            val step = (view.extentSize.height - JBUI.scale(40)).coerceAtLeast(JBUI.scale(40))
            moveViewport(Point(view.viewPosition.x, view.viewPosition.y - step))
        }
        bind(listOf("PAGE_DOWN"), "page-down") {
            val view = viewport ?: return@bind
            val step = (view.extentSize.height - JBUI.scale(40)).coerceAtLeast(JBUI.scale(40))
            moveViewport(Point(view.viewPosition.x, view.viewPosition.y + step))
        }
        bind(listOf("shift PAGE_UP"), "page-left") {
            val view = viewport ?: return@bind
            val step = (view.extentSize.width - JBUI.scale(40)).coerceAtLeast(JBUI.scale(40))
            moveViewport(Point(view.viewPosition.x - step, view.viewPosition.y))
        }
        bind(listOf("shift PAGE_DOWN"), "page-right") {
            val view = viewport ?: return@bind
            val step = (view.extentSize.width - JBUI.scale(40)).coerceAtLeast(JBUI.scale(40))
            moveViewport(Point(view.viewPosition.x + step, view.viewPosition.y))
        }
        bind(listOf("HOME"), "scroll-top") {
            val view = viewport ?: return@bind
            moveViewport(Point(view.viewPosition.x, 0))
        }
        bind(listOf("END"), "scroll-bottom") {
            val view = viewport ?: return@bind
            moveViewport(Point(view.viewPosition.x, preferredSize.height - view.extentSize.height))
        }
        bind(listOf("ctrl HOME", "meta HOME"), "scroll-start") { moveViewport(Point(0, 0)) }
        bind(listOf("ctrl END", "meta END"), "scroll-end") {
            val view = viewport ?: return@bind
            moveViewport(Point(preferredSize.width - view.extentSize.width, preferredSize.height - view.extentSize.height))
        }
        bind(listOf("ctrl EQUALS", "ctrl PLUS", "ctrl ADD", "meta EQUALS", "meta PLUS", "meta ADD", "typed +", "typed ="), "zoom-in") {
            zoomAt(zoom * 1.15)
        }
        bind(listOf("ctrl MINUS", "ctrl SUBTRACT", "meta MINUS", "meta SUBTRACT", "typed -"), "zoom-out") {
            zoomAt(zoom / 1.15)
        }
        bind(listOf("ctrl 0", "ctrl NUMPAD0", "meta 0", "meta NUMPAD0", "typed 0"), "zoom-reset") {
            zoomAt(1.0)
        }
        for ((key, delta) in mapOf(
            "LEFT" to Point(-1, 0),
            "RIGHT" to Point(1, 0),
            "UP" to Point(0, -1),
            "DOWN" to Point(0, 1),
        )) {
            for (fast in listOf(false, true)) {
                val stroke = if (fast) "shift $key" else key
                getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(stroke), stroke)
                actionMap.put(
                    stroke,
                    object : AbstractAction() {
                        override fun actionPerformed(e: ActionEvent?) {
                            val position = viewport?.viewPosition ?: return
                            val step = JBUI.scale(if (fast) 160 else 40)
                            moveViewport(Point(position.x + delta.x * step, position.y + delta.y * step))
                        }
                    },
                )
            }
        }
    }

    /**
     * Edges with a [weights] entry above 1 stand for several merged relationships and are drawn thicker.
     */
    fun show(
        graph: CallGraph?,
        weights: Map<CallGraphEdge, Int> = emptyMap(),
    ) {
        this.graph = graph
        this.weights = weights
        layout =
            graph?.let {
                layoutCallGraph(
                    it,
                    LayoutMetrics(
                        nodeWidth = JBUI.scale(220),
                        nodeHeight = JBUI.scale(46),
                        columnGap = JBUI.scale(180),
                        rowGap = JBUI.scale(48),
                        margin = JBUI.scale(20),
                    ),
                )
            }
        highlight = FileGraphHighlight(emptySet(), emptySet())
        matches = null
        currentMatch = null
        describe()
        select(null)
        revalidate()
        repaint()
    }

    /** Shows the context menu for the node under a popup-trigger click; returns whether the event was handled. */
    private fun showPopup(e: MouseEvent): Boolean {
        if (!e.isPopupTrigger || popup == null) return false
        val id = nodeAt(e.point) ?: return true
        requestFocusInWindow()
        select(id)
        popup.invoke(id)?.show(this, e.x, e.y)
        return true
    }

    fun select(id: Int?) {
        if (id == selected) return
        selected = id
        describe()
        onSelect(id)
        repaint()
    }

    /** Keeps the accessible description in step with the graph shown and the selected node. */
    private fun describe() {
        val shown = graph
        val picked = shown?.nodes?.firstOrNull { it.id == selected }
        accessibleContext.accessibleDescription =
            if (shown == null) {
                "No call graph shown"
            } else {
                "${shown.nodes.size} nodes and ${shown.edges.size} calls" + (
                    shown.nodes.firstOrNull()?.let {
                        " around ${it.name}"
                    } ?: ""
                ) +
                    (picked?.let { "; selected ${it.name}" } ?: "")
            }
    }

    /** The bounds of node [id] in this component's coordinates, for anchoring keyboard-opened popups. */
    fun nodeBounds(id: Int): Rectangle? =
        layout?.boxes?.get(id)?.let {
            Rectangle(
                (it.x * zoom).roundToInt(),
                (it.y * zoom).roundToInt(),
                (it.width * zoom).roundToInt(),
                (it.height * zoom).roundToInt(),
            )
        }

    private fun nodeAt(point: Point) =
        layout
            ?.boxes
            ?.entries
            ?.firstOrNull { it.value.contains(point.x / zoom, point.y / zoom) }
            ?.key

    private fun stepNode(forward: Boolean) {
        val boxes = layout?.boxes ?: return
        val ordered =
            boxes.entries
                .sortedWith(compareBy<Map.Entry<Int, Rectangle>> { it.value.x }.thenBy { it.value.y })
                .map { it.key }
        if (ordered.isEmpty()) return
        val idx = ordered.indexOf(selected)
        val next =
            when {
                idx < 0 -> if (forward) ordered.first() else ordered.last()
                forward -> ordered[(idx + 1).mod(ordered.size)]
                else -> ordered[(idx - 1).mod(ordered.size)]
            }
        select(next)
        reveal(next)
    }

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

    override fun getScrollableUnitIncrement(
        visibleRect: Rectangle,
        orientation: Int,
        direction: Int,
    ): Int = JBUI.scale(40)

    override fun getScrollableBlockIncrement(
        visibleRect: Rectangle,
        orientation: Int,
        direction: Int,
    ): Int =
        if (orientation == SwingConstants.VERTICAL) {
            (visibleRect.height - JBUI.scale(40)).coerceAtLeast(JBUI.scale(40))
        } else {
            (visibleRect.width - JBUI.scale(40)).coerceAtLeast(JBUI.scale(40))
        }

    override fun getScrollableTracksViewportWidth(): Boolean = false

    override fun getScrollableTracksViewportHeight(): Boolean = false

    override fun getPreferredSize(): Dimension = scaledSize(layout?.size, zoom)

    override fun getToolTipText(event: MouseEvent): String? {
        val node = nodeAt(event.point)?.let { graph?.nodes?.get(it) } ?: return null
        return nodeTooltipHtml(node, decorations.nodes[node.id]?.tooltip)
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val graph = graph ?: return
        val boxes = layout?.boxes ?: return
        val canvas = g.create() as Graphics2D
        try {
            canvas.scale(zoom, zoom)
            val clip = canvas.clipBounds
            canvas.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val base = canvas.composite
            val muted = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, MUTED_ALPHA)
            val faint = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, FAINT_ALPHA)
            val emphasis = emphasis()
            val focus = emphasis.focus(graph.edges)
            // Muted edges first, so highlighted ones are drawn on top of them. Bucketing by rank keeps the original
            // order within a rank, like a stable sort, and edges outside the clip are skipped before any work.
            val ranked = List(3) { ArrayList<CallGraphEdge>() }
            for (edge in graph.edges) {
                if (edge in decorations.hiddenEdges) continue
                val from = boxes[edge.caller] ?: continue
                val to = boxes[edge.callee] ?: continue
                if (clip != null && !clip.intersects(edgeBounds(from, to))) continue
                ranked[emphasis.edgeRank(edge, focus)] += edge
            }
            for (edge in ranked.flatten()) {
                val highlighted = emphasis.isHighlighted(edge)
                val spotlit = emphasis.isSpotlit(edge)
                val style = decorations.edges[edge]?.takeIf { edge.kind != RelationKind.CONTAINS }
                canvas.composite = if (emphasis.edgeMuted(edge, focus)) muted else base
                canvas.color =
                    when {
                        highlighted || spotlit -> accent
                        edge.kind == RelationKind.CONTAINS -> JBColor.border()
                        style == EdgeStyle.ERROR -> errorColor
                        style == EdgeStyle.MAIN -> JBColor.foreground()
                        style == EdgeStyle.INCIDENTAL -> ColorUtil.withAlpha(JBColor.GRAY, 0.5)
                        else -> JBColor.GRAY
                    }
                // Merged relationships get up to three extra pixels, growing with the logarithm of their count.
                val merged = min(3, log2((weights[edge] ?: 1).toDouble()).toInt())
                val main = if (style == EdgeStyle.MAIN) 1 else 0
                var width = JBUI.scale((if (highlighted || spotlit) 2 else 1) + merged + main).toFloat()
                if (style == EdgeStyle.INCIDENTAL && !highlighted && !spotlit) width *= 0.7f
                canvas.stroke =
                    when {
                        style == EdgeStyle.ERROR ->
                            BasicStroke(
                                width,
                                BasicStroke.CAP_BUTT,
                                BasicStroke.JOIN_MITER,
                                10f,
                                floatArrayOf(6f, 4f),
                                0f,
                            )
                        edge.kind == RelationKind.IMPORT ->
                            BasicStroke(
                                width,
                                BasicStroke.CAP_BUTT,
                                BasicStroke.JOIN_MITER,
                                10f,
                                floatArrayOf(8f, 4f),
                                0f,
                            )
                        edge.kind == RelationKind.REFERENCE ->
                            BasicStroke(
                                width,
                                BasicStroke.CAP_BUTT,
                                BasicStroke.JOIN_MITER,
                                10f,
                                floatArrayOf(2f, 4f),
                                0f,
                            )
                        else -> BasicStroke(width)
                    }
                drawEdge(canvas, boxes.getValue(edge.caller), boxes.getValue(edge.callee))
            }
            // Step markers and stacked cards reach slightly outside the box.
            val reach = JBUI.scale(8)
            for (node in graph.nodes) {
                val box = boxes[node.id] ?: continue
                if (clip != null && !clip.intersects(Rectangle(box).apply { grow(reach, reach) })) continue
                canvas.composite =
                    when {
                        emphasis.nodeMuted(node.id, focus) -> muted
                        emphasis.isFaint(node.id) -> faint
                        else -> base
                    }
                drawNode(canvas, node, box)
            }
        } finally {
            canvas.dispose()
        }
        if (decorations.legend.isNotEmpty()) {
            val overlay = g.create() as Graphics2D
            try {
                overlay.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                drawLegend(overlay, decorations.legend)
            } finally {
                overlay.dispose()
            }
        }
        if (hasFocus() && selected == null) {
            val area = visibleRect
            val ringGraphics = g.create(area.x, area.y, area.width, area.height)
            try {
                paintFocusRing(ringGraphics, this, 4)
            } finally {
                ringGraphics.dispose()
            }
        }
    }

    /**
     * Muting combines the file highlight ([focus]) and the spotlight: a node is kept when either set includes it,
     * and the selection stays readable while a spotlight is set. Without either, nothing is muted.
     */
    private fun emphasis() = CanvasEmphasis(matches, selected, highlight, decorations)

    /** Fonts derived from the component font, reused until the font changes (theme or IDE zoom). */
    private class DerivedFonts(
        val base: Font,
    ) {
        val bold: Font = base.deriveFont(Font.BOLD)
        val small: Font = base.deriveFont(base.size2D - 1f)
        val smallBold: Font = base.deriveFont(Font.BOLD, base.size2D - 1f)
        val tinyBold: Font = base.deriveFont(Font.BOLD, base.size2D - 2f)
    }

    private var derivedFonts: DerivedFonts? = null

    private fun fonts(): DerivedFonts = derivedFonts?.takeIf { it.base == font } ?: DerivedFonts(font).also { derivedFonts = it }

    /** Area an edge between [from] and [to] can paint, including its arrow head and the widest stroke. */
    private fun edgeBounds(
        from: Rectangle,
        to: Rectangle,
    ): Rectangle = edgeCurve(from, to, JBUI.scale(40).toDouble()).bounds.apply { grow(JBUI.scale(8), JBUI.scale(8)) }

    private fun drawEdge(
        g: Graphics2D,
        from: Rectangle,
        to: Rectangle,
    ) {
        val curve = edgeCurve(from, to, JBUI.scale(40).toDouble())
        g.draw(curve)
        arrowHead(g, curve.ctrlP2, curve.p2)
    }

    private fun arrowHead(
        g: Graphics2D,
        from: Point2D,
        tip: Point2D,
    ) {
        val angle = atan2(tip.y - from.y, tip.x - from.x)
        val size = JBUI.scale(8).toDouble()
        val head =
            Path2D.Double().apply {
                moveTo(tip.x, tip.y)
                lineTo(tip.x - size * Math.cos(angle - 0.4), tip.y - size * Math.sin(angle - 0.4))
                lineTo(tip.x - size * Math.cos(angle + 0.4), tip.y - size * Math.sin(angle + 0.4))
                closePath()
            }
        g.fill(head)
    }

    private fun drawNode(
        g: Graphics2D,
        node: CallGraphNode,
        box: Rectangle,
    ) {
        val arc = JBUI.scale(10)
        val decoration = decorations.nodes[node.id]
        if (node.hidden > 0) {
            // Collapsed groups look like a stack of cards.
            val offset = JBUI.scale(4)
            g.color = UIUtil.getPanelBackground()
            g.fillRoundRect(box.x + offset, box.y + offset, box.width, box.height, arc, arc)
            g.color = JBColor.border()
            g.stroke = BasicStroke(1f)
            g.drawRoundRect(box.x + offset, box.y + offset, box.width, box.height, arc, arc)
        }
        val isRoot = graph?.projectGraph != true && node.level == 0
        val owned = node.id in highlight.owned
        val related = node.id in highlight.related
        val matched = matches?.contains(node.id) == true
        val start = decoration?.entryPoint == true
        g.color =
            if (matched) {
                matchFill
            } else if (isRoot || owned || start) {
                rootFill
            } else {
                UIUtil.getPanelBackground()
            }
        g.fillRoundRect(box.x, box.y, box.width, box.height, arc, arc)
        val stripe = decoration?.colors.orEmpty().filter { it.second > 0.0 }
        if (decoration != null && stripe.isNotEmpty()) drawStripe(g, box, arc, stripe, decoration.confidence)
        val strong = decoration?.emphasis == Emphasis.STRONG || start
        val marked = node.id == selected || owned || related || matched
        g.color =
            if (marked || isRoot || start) {
                accent
            } else if (strong) {
                JBColor.foreground()
            } else {
                JBColor.border()
            }
        val current = if (node.id == currentMatch) 2 else 0
        val borderWidth = JBUI.scale((if (marked) 2 else 1) + (if (strong) 1 else 0) + current).toFloat()
        g.stroke =
            if (node.inProject) {
                BasicStroke(borderWidth)
            } else {
                BasicStroke(borderWidth, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(4f, 4f), 0f)
            }
        g.drawRoundRect(box.x, box.y, box.width, box.height, arc, arc)

        val padding = JBUI.scale(8)
        val left = box.x + padding + if (stripe.isNotEmpty()) JBUI.scale(3) else 0
        var right = box.maxX.toInt() - padding
        val line = box.y + box.height / 2 - JBUI.scale(3)
        val badge =
            when {
                node.hidden > 0 -> "+${node.hidden}"
                node.expanded -> "−"
                else -> null
            }
        g.color = UIUtil.getContextHelpForeground()
        if (badge != null) {
            g.font = fonts().small
            val badgeWidth = g.fontMetrics.stringWidth(badge)
            g.drawString(badge, right - badgeWidth, line)
            right -= badgeWidth + padding
        }
        val badges = decoration?.badges.orEmpty()
        if (badges.isNotEmpty()) {
            g.font = fonts().smallBold
            val badgesWidth = g.fontMetrics.stringWidth(badges)
            g.drawString(badges, right - badgesWidth, line)
            right -= badgesWidth + padding
        }
        g.font = fonts().bold
        var nameLeft = left
        if (start) {
            val marker = if (g.font.canDisplay('▶')) "▶ Start" else "> Start"
            g.color = accent
            g.drawString(marker, nameLeft, line)
            nameLeft += g.fontMetrics.stringWidth(marker) + JBUI.scale(4)
        }
        g.color = if (node.inProject) JBColor.foreground() else UIUtil.getContextHelpForeground()
        g.drawString(fit(node.name, g.fontMetrics, right - nameLeft), nameLeft, line)
        g.font = fonts().small
        g.color = UIUtil.getContextHelpForeground()
        val detail =
            decoration?.label
                ?: if (graph?.projectGraph ==
                    true
                ) {
                    "${node.kind.name.lowercase()} · ${node.location}"
                } else {
                    node.container.ifEmpty { node.location }
                }
        g.drawString(fit(detail, g.fontMetrics, box.maxX.toInt() - padding - left), left, box.y + box.height / 2 + g.fontMetrics.ascent)
        decoration?.step?.let { drawStep(g, box, it) }
    }

    /** A vertical stripe on the node's left edge, split by share and clipped to the rounded box. */
    private fun drawStripe(
        g: Graphics2D,
        box: Rectangle,
        arc: Int,
        colors: List<Pair<Color, Double>>,
        confidence: Double,
    ) {
        val alpha = confidence.coerceIn(MIN_STRIPE_ALPHA, 1.0)
        val outline =
            Area(
                RoundRectangle2D.Double(
                    box.x.toDouble(),
                    box.y.toDouble(),
                    box.width.toDouble(),
                    box.height.toDouble(),
                    arc.toDouble(),
                    arc.toDouble(),
                ),
            )
        val total = colors.sumOf { it.second }
        val width = JBUI.scale(5).toDouble()
        var top = box.y.toDouble()
        for ((index, entry) in colors.withIndex()) {
            val bottom = if (index == colors.lastIndex) box.maxY else top + box.height * entry.second / total
            val part = Area(Rectangle2D.Double(box.x.toDouble(), top, width, bottom - top)).apply { intersect(outline) }
            g.color = ColorUtil.withAlpha(entry.first, alpha * entry.first.alpha / 255.0)
            g.fill(part)
            top = bottom
        }
    }

    /** Numbered accent circle centred on the node's top-left corner. */
    private fun drawStep(
        g: Graphics2D,
        box: Rectangle,
        step: Int,
    ) {
        g.font = fonts().tinyBold
        val text = step.toString()
        val metrics = g.fontMetrics
        val diameter = max(JBUI.scale(16), metrics.stringWidth(text) + JBUI.scale(6))
        val x = box.x - diameter / 2
        val y = box.y - diameter / 2
        g.color = accent
        g.fillOval(x, y, diameter, diameter)
        g.color = stepText
        g.drawString(text, x + (diameter - metrics.stringWidth(text)) / 2, y + (diameter - metrics.height) / 2 + metrics.ascent)
    }

    /** Colour swatch and label per entry in the top-left corner of the visible area, unaffected by zoom and scrolling. */
    private fun drawLegend(
        g: Graphics2D,
        legend: List<LegendEntry>,
    ) {
        val area = visibleRect
        if (area.isEmpty) return
        g.font = fonts().small
        val metrics = g.fontMetrics
        val margin = JBUI.scale(8)
        val padding = JBUI.scale(6)
        val swatch = JBUI.scale(10)
        val row = max(metrics.height, swatch) + JBUI.scale(2)
        val entries = legend.take(max(1, (area.height - 2 * margin - 2 * padding) / row))
        val width = padding * 2 + swatch + JBUI.scale(6) + entries.maxOf { metrics.stringWidth(it.label) }
        val height = padding * 2 + row * entries.size
        val x = area.x + margin
        val y = area.y + margin
        val arc = JBUI.scale(8)
        g.color = ColorUtil.withAlpha(UIUtil.getPanelBackground(), 0.85)
        g.fillRoundRect(x, y, width, height, arc, arc)
        g.color = JBColor.border()
        g.stroke = BasicStroke(1f)
        g.drawRoundRect(x, y, width, height, arc, arc)
        for ((index, entry) in entries.withIndex()) {
            val top = y + padding + index * row
            g.color = entry.color
            g.fillRoundRect(x + padding, top + (row - swatch) / 2, swatch, swatch, JBUI.scale(3), JBUI.scale(3))
            g.color = JBColor.foreground()
            g.drawString(entry.label, x + padding + swatch + JBUI.scale(6), top + (row - metrics.height) / 2 + metrics.ascent)
        }
    }

    private fun fit(
        text: String,
        metrics: FontMetrics,
        width: Int,
    ): String {
        if (metrics.stringWidth(text) <= width) return text
        var end = text.length
        while (end > 0 && metrics.stringWidth(text.take(end) + "…") > width) end--
        return text.take(end) + "…"
    }
}
