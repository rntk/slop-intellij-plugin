package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.xml.util.XmlStringUtil
import dev.insight.agent.SourceSide
import dev.insight.diff.DiffFileEditor
import dev.insight.diff.ReviewFile
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSourceBlock
import dev.insight.review.ReviewSourceRange
import dev.insight.review.splitLineCount
import dev.insight.ui.firstFocus
import dev.insight.ui.onThemeChange
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.CubicCurve2D
import java.awt.geom.RoundRectangle2D
import javax.swing.AbstractAction
import javax.swing.AbstractButton
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.plaf.basic.BasicHTML
import javax.swing.text.View
import kotlin.math.pow
import kotlin.math.roundToInt

/** Left-to-right claim tree, with native source or diff viewers unfolded at file leaves. */
internal class ChangeSummaryTreePanel(
    private val card: SummariesCard,
    private val state: ChangeSummariesViewState,
    zoom: Double,
    private val actions: ChangeSummaryActions,
    private val project: Project?,
    private val vocabulary: dev.insight.review.ReviewVocabulary = dev.insight.review.ReviewVocabulary.DIFF,
    /** The tree to show; by default the claims of [card]'s summaries. */
    linkRoot: SummaryLinkNode? = null,
    /** Each entry's context menu; by default the summary entry menu. */
    private val entryMenu: ((dev.insight.review.SummaryNode) -> JPopupMenu)? = null,
) : JPanel(null),
    Disposable {
    private val root = linkRoot ?: summaryLinkTree(card.summaries) { state.shows(it, card.summaries) }
    private val wordWeights = SummaryWordWeights(card.summaries)
    internal var zoom = state.treeZoom ?: zoom
        private set

    /** Live native viewers, at most [MAX_LIVE_EDITORS]; the other opened files show a [placeholders] entry of the same bounds. */
    private val editors = mutableMapOf<String, EditorFrame>()

    /** Every opened file leaf of the current layout, in tree order, with the bounds its viewer takes. */
    private val editorSlots = LinkedHashMap<String, EditorSlot>()
    private val placeholders = mutableMapOf<String, JComponent>()

    private class EditorSlot(
        val node: SummaryLinkNode,
        val file: ReviewSource,
        val bounds: Rectangle,
    )

    /** Swaps viewers and placeholders after scrolling, at most once per [DRAG_REBUILD_MS]. */
    private val editorSync = Timer(DRAG_REBUILD_MS) { syncLiveEditors() }.apply { isRepeats = false }
    private val viewportListener =
        javax.swing.event.ChangeListener {
            if (motion == null && !editorSync.isRunning) editorSync.start()
        }
    private var watchedViewport: JViewport? = null

    /** Coalesces the rebuilds a resize drag asks for; a full layout per mouse event recreates every part each time. */
    private val dragRebuild = Timer(DRAG_REBUILD_MS) { rebuild() }.apply { isRepeats = false }

    /** The zoom and view position of the current layout while a coalesced wheel zoom waits for its rebuild. */
    private var zoomFrom: Pair<Double, Point>? = null

    /** The viewport point the pending wheel zoom keeps in place. */
    private var zoomAnchor: Point? = null

    /** Coalesces wheel zoom notches; a full layout per notch recreates every part each time. */
    private val zoomRebuild = Timer(DRAG_REBUILD_MS) { flushZoom() }.apply { isRepeats = false }

    /** Retained while moving and resizing so the native editor and active drag keep their state. */
    private inner class EditorFrame(
        val key: String,
        val editor: JComponent,
        title: String,
        titleMenu: (() -> JPopupMenu?)? = null,
    ) : JPanel(BorderLayout()) {
        private var dragging = false

        fun inUse(focusOwner: Component?): Boolean =
            dragging ||
                (focusOwner != null && SwingUtilities.isDescendingFrom(focusOwner, this)) ||
                when (editor) {
                    is DiffFileEditor -> editor.editors.any { it.selectionModel.hasSelection() }
                    is DiffSourceEditor -> editor.editor.selectionModel.hasSelection()
                    else -> false
                }

        private fun endDrag() {
            dragging = false
            if (!editorSync.isRunning) editorSync.start()
        }

        init {
            add(editor, BorderLayout.CENTER)
            add(
                JLabel(title).apply {
                    name = "summary-diff-move:$key"
                    font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL)
                    foreground = UIUtil.getContextHelpForeground()
                    background = UIUtil.getPanelBackground()
                    isOpaque = true
                    border = JBUI.Borders.empty(2, 6)
                    toolTipText = "Drag to move the editor; double-click to return it beside its file"
                    cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                    installTitleMenu(titleMenu)
                    val move =
                        object : MouseAdapter() {
                            private var pressed: Point? = null
                            private var initial = Point()

                            override fun mousePressed(e: MouseEvent) {
                                raise(this@EditorFrame)
                                if (!SwingUtilities.isLeftMouseButton(e)) return
                                dragging = true
                                pressed = e.locationOnScreen
                                initial = this@EditorFrame.location
                                e.consume()
                            }

                            override fun mouseDragged(e: MouseEvent) {
                                val start = pressed ?: return
                                moveDiff(
                                    key,
                                    Point(
                                        maxOf(0, initial.x + e.locationOnScreen.x - start.x),
                                        maxOf(0, initial.y + e.locationOnScreen.y - start.y),
                                    ),
                                )
                                e.consume()
                            }

                            override fun mouseReleased(e: MouseEvent) {
                                if (!SwingUtilities.isLeftMouseButton(e) || pressed == null) return
                                pressed = null
                                endDrag()
                            }

                            override fun mouseClicked(e: MouseEvent) {
                                if (SwingUtilities.isLeftMouseButton(e) && e.clickCount == 2) dockDiff(key)
                            }
                        }
                    addMouseListener(move)
                    addMouseMotionListener(move)
                },
                BorderLayout.NORTH,
            )
            add(
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(
                        JLabel("◢").apply {
                            name = "summary-diff-resize:$key"
                            toolTipText = "Drag to resize the editor"
                            cursor = Cursor.getPredefinedCursor(Cursor.SE_RESIZE_CURSOR)
                            val resize =
                                object : MouseAdapter() {
                                    private var pressed: Point? = null
                                    private var initial = Dimension()

                                    override fun mousePressed(e: MouseEvent) {
                                        raise(this@EditorFrame)
                                        if (!SwingUtilities.isLeftMouseButton(e)) return
                                        dragging = true
                                        pressed = e.locationOnScreen
                                        initial = Dimension(this@EditorFrame.size)
                                        e.consume()
                                    }

                                    override fun mouseDragged(e: MouseEvent) {
                                        val start = pressed ?: return
                                        val now = e.locationOnScreen
                                        val scale = scaled(1000) / 1000.0
                                        resizeDiff(
                                            key,
                                            ((initial.width + now.x - start.x) / scale).roundToInt(),
                                            ((initial.height + now.y - start.y) / scale).roundToInt(),
                                            dragging = true,
                                        )
                                        e.consume()
                                    }

                                    override fun mouseReleased(e: MouseEvent) {
                                        if (!SwingUtilities.isLeftMouseButton(e) || pressed == null) return
                                        pressed = null
                                        flushRebuild()
                                        endDrag()
                                    }
                                }
                            addMouseListener(resize)
                            addMouseMotionListener(resize)
                        },
                        BorderLayout.EAST,
                    )
                },
                BorderLayout.SOUTH,
            )
        }
    }

    /**
     * Stores the editor's new size in unzoomed pixels. While [dragging], the frame follows at once and the tree,
     * whose layout a docked editor shifts, lays out again at most every [DRAG_REBUILD_MS].
     */
    internal fun resizeDiff(
        key: String,
        width: Int,
        height: Int,
        dragging: Boolean = false,
    ) {
        val size = Dimension(width.coerceAtLeast(320), height.coerceAtLeast(160))
        state.treeDiffSizes[key] = size
        val frame = editors[key]
        if (!dragging || frame == null || frame.parent !== this) {
            rebuild()
            return
        }
        frame.setSize(scaled(size.width), scaled(size.height))
        editorSlots[key]?.bounds?.size = frame.size
        frame.revalidate()
        updateExtent()
        rebuildSoon()
    }

    private fun rebuildSoon() {
        if (!dragRebuild.isRunning) dragRebuild.start()
    }

    /** Runs a pending drag rebuild now, so a drag ends on the final layout. */
    private fun flushRebuild() {
        if (dragRebuild.isRunning) rebuild()
    }

    /** Moves without rebuilding the tree; a moved editor no longer takes room beside its file leaf. */
    private fun moveDiff(
        key: String,
        location: Point,
    ) {
        val frame = editors[key] ?: return
        val moved = key in state.treeDiffPositions
        state.treeDiffPositions[key] = Point(unscaled(location.x), unscaled(location.y))
        // The first move frees the leaf's room, which shifts the tree once.
        if (!moved) {
            rebuild()
        } else {
            frame.location = location
            editorSlots[key]?.bounds?.location = location
            updateExtent()
        }
    }

    private fun dockDiff(key: String) {
        if (state.treeDiffPositions.remove(key) != null) rebuild()
    }

    private val blocks = mutableMapOf<String, FullSummaryBlock>()

    /** Blocks and editors raised by a click, bottom to top. */
    private val raised = mutableListOf<JComponent>()

    /** The tree and its editors, without the blocks. */
    private var treeExtent = Dimension()

    /** Opens the full summary of [node] beside its part, or raises it when it is already open. */
    internal fun showFullSummary(node: SummaryLinkNode) {
        val bounds =
            state.treeSummaryBlocks.remove(node.key) ?: run {
                val label = entries.firstOrNull { it.node.key == node.key }?.label?.bounds ?: Rectangle()
                Rectangle(unscaled(label.x + label.width + scaled(50)), unscaled(label.y), FULL_SUMMARY_WIDTH, 0)
            }
        state.treeSummaryBlocks[node.key] = bounds
        rebuild()
        viewport?.viewSize = preferredSize
        blocks[node.key]?.let { scrollRectToVisible(it.bounds) }
    }

    private fun raise(component: JComponent) {
        if (component.parent !== this) return
        (component as? FullSummaryBlock)?.key?.let { key ->
            state.treeSummaryBlocks.remove(key)?.let { state.treeSummaryBlocks[key] = it }
        }
        raised.remove(component)
        raised.add(component)
        setComponentZOrder(component, 0)
        repaint()
    }

    /** Moves without rebuilding the tree, so dragging stays smooth over open editors. */
    private fun moveBlock(
        key: String,
        location: Point,
    ) {
        val bounds = state.treeSummaryBlocks[key] ?: return
        val block = blocks[key] ?: return
        bounds.location = Point(unscaled(location.x), unscaled(location.y))
        block.location = location
        updateExtent()
    }

    private fun resizeBlock(
        key: String,
        size: Dimension,
    ) {
        val bounds = state.treeSummaryBlocks[key] ?: return
        bounds.size = Dimension(JBUI.unscale(size.width).coerceAtLeast(240), JBUI.unscale(size.height).coerceAtLeast(120))
        // The block follows the pointer at once; its text rewraps to the new width when the coalesced rebuild runs.
        blocks[key]?.takeIf { it.parent === this }?.let {
            it.setSize(JBUI.scale(bounds.width), JBUI.scale(bounds.height))
            it.revalidate()
            updateExtent()
        }
        rebuildSoon()
    }

    private fun closeBlock(key: String) {
        state.treeSummaryBlocks.remove(key)
        rebuild()
    }

    private fun scaled(n: Int) = zoomScaled(n, zoom)

    private fun unscaled(n: Int) = (n / (scaled(1000) / 1000.0)).roundToInt()

    private fun folded(
        node: SummaryLinkNode,
        depth: Int,
    ): Boolean =
        if (node.file) {
            node.key !in state.treeOpenedFiles
        } else {
            node.key in state.treeFolded || depth >= state.treeLevel && node.key !in state.treeExpanded
        }

    private fun levelSelector(): JComboBox<Int>? {
        val branches = mutableListOf<Pair<SummaryLinkNode, Int>>()

        fun collect(
            node: SummaryLinkNode,
            depth: Int,
        ) {
            if (!node.file && node.children.isNotEmpty()) branches += node to depth
            node.children.forEach { collect(it, depth + 1) }
        }
        collect(root, 0)
        val levels = branches.maxOfOrNull { it.second + 1 } ?: return null
        return ComboBox((1..levels).toList().toTypedArray()).apply {
            name = "summary-tree-level-selector"
            selectedItem =
                (
                    (1..levels).firstOrNull { level ->
                        branches.all { (node, depth) -> !folded(node, depth) == (depth < level) }
                    } ?: state.treeLevel
                ).coerceIn(1, levels)
            toolTipText = "Unfold branches through this level (root is level 1) and fold deeper branches"
            addActionListener {
                state.treeLevel = selectedItem as Int
                state.treeExpanded.clear()
                state.treeFolded.clear()
                rebuild(animate = true)
            }
        }
    }

    private fun unfold(
        node: SummaryLinkNode,
        withSource: Boolean,
    ) {
        if (node.file) {
            if (withSource) state.treeOpenedFiles.add(node.key)
        } else {
            state.treeFolded.remove(node.key)
            state.treeExpanded.add(node.key)
        }
        node.children.forEach { unfold(it, withSource) }
    }

    private fun revealUnfolded(node: SummaryLinkNode) {
        val previous = layout.targets.keys
        val opened = editorSlots.keys.toSet()

        fun revealedBounds(
            branch: SummaryLinkNode,
            next: Layout,
        ): Rectangle? {
            if (branch.file) return editorSlots[branch.key]?.bounds?.takeIf { branch.key !in opened }?.let(::Rectangle)
            val children = branch.children.mapNotNull { child -> next.targets[child.key]?.takeIf { child.key !in previous } }
            return children.reduceOrNull(Rectangle::union) ?: branch.children.firstNotNullOfOrNull { revealedBounds(it, next) }
        }
        rebuild(animate = true) { revealedBounds(node, it) }
    }

    internal fun navigate(
        path: String,
        withSource: Boolean,
    ): Boolean {
        val keys = root.pathKeys(path)
        if (keys.isEmpty()) return false

        fun reveal(
            node: SummaryLinkNode,
            depth: Int,
            hidden: Boolean,
        ) {
            if (node.key !in keys) return
            val childrenHidden = hidden || folded(node, depth)
            // A level can implicitly open hidden siblings. Revealing this route must not unfold them too.
            if (childrenHidden) {
                node.children
                    .filter { it.key !in keys && !it.file && it.key !in state.treeExpanded }
                    .forEach { state.treeFolded.add(it.key) }
            }
            if (node.file) {
                if (withSource) state.treeOpenedFiles.add(node.key)
            } else {
                state.treeFolded.remove(node.key)
                state.treeExpanded.add(node.key)
            }
            node.children.forEach { reveal(it, depth + 1, childrenHidden) }
        }
        reveal(root, 0, false)

        fun leaf(node: SummaryLinkNode): String? =
            if (node.file && node.key in keys) node.key else node.children.firstNotNullOfOrNull(::leaf)
        val key = leaf(root)
        if (key != null) state.treeActive = key
        rebuild(animate = true) { it.targets[key] }
        return true
    }

    internal fun navigationControls(
        field: JTextField,
        controlFont: Font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL),
    ): JComponent =
        JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
            name = "summary-tree-controls"
            isOpaque = false
            val leading =
                JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
                    isOpaque = false
                    val selector = levelSelector()
                    if (selector != null) {
                        add(
                            JLabel("Level").apply {
                                font = controlFont
                                labelFor = selector
                            },
                        )
                        add(selector.apply { font = controlFont })
                    }
                    add(
                        JLabel("Navigate").apply {
                            font = controlFont
                            labelFor = field
                        },
                    )
                }
            add(leading, BorderLayout.WEST)
            val status =
                JLabel().apply {
                    font = controlFont
                    foreground = UIUtil.getContextHelpForeground()
                    isVisible = false
                }

            fun go(withSource: Boolean) {
                val found = navigate(field.text, withSource)
                status.text = if (found) "" else "Path not found in this tree"
                status.isVisible = !found
                revalidate()
                repaint()
            }
            add(
                field.apply {
                    name = "summary-tree-navigate"
                    font = controlFont
                    columns = 12
                    minimumSize = Dimension(JBUI.scale(80), preferredSize.height)
                    toolTipText = "Paste a relative or absolute file path"
                    addActionListener { go(false) }
                },
                BorderLayout.CENTER,
            )
            add(
                JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
                    isOpaque = false
                    add(
                        JButton("Unfold").apply {
                            name = "summary-tree-navigate-unfold"
                            font = controlFont
                            addActionListener { go(false) }
                        },
                    )
                    add(
                        JButton("Unfold source/diff").apply {
                            name = "summary-tree-navigate-source"
                            font = controlFont
                            addActionListener { go(true) }
                        },
                    )
                },
                BorderLayout.EAST,
            )
            add(status, BorderLayout.SOUTH)
        }

    private val viewport get() = SwingUtilities.getAncestorOfClass(JViewport::class.java, this) as? JViewport
    private var start: Point? = null
    private var origin: Point? = null
    private var panned = false
    private val pointer =
        object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e) && !SwingUtilities.isMiddleMouseButton(e)) return
                panned = false
                start = e.locationOnScreen
                origin = viewport?.viewPosition
                requestFocusInWindow()
            }

            override fun mouseDragged(e: MouseEvent) {
                val a = start ?: return
                val b = origin ?: return
                val now = e.locationOnScreen
                if (!panned && a.distance(now) < JBUI.scale(3)) return
                panned = true
                (e.component as? AbstractButton)?.model?.isArmed = false
                cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                scrollTo(b.x + a.x - now.x, b.y + a.y - now.y)
            }

            override fun mouseReleased(e: MouseEvent) {
                start = null
                origin = null
                cursor = Cursor.getDefaultCursor()
            }
        }

    private fun installPointer(c: JComponent) {
        c.addMouseListener(pointer)
        c.addMouseMotionListener(pointer)
    }

    private fun scrollTo(
        x: Int,
        y: Int,
    ) {
        val v = viewport ?: return
        v.viewPosition =
            Point(
                x.coerceIn(0, maxOf(0, preferredSize.width - v.width)),
                y.coerceIn(0, maxOf(0, preferredSize.height - v.height)),
            )
    }

    /** Zooms to [requested] and lays out at once, keeping [anchor] (a viewport point, by default its middle) in place. */
    internal fun zoomTo(
        requested: Double,
        anchor: Point? = null,
    ) {
        if (setZoom(requested, anchor)) flushZoom()
    }

    /** Zooms for a wheel notch; the tree lays out again at most every [DRAG_REBUILD_MS]. */
    private fun wheelZoomTo(
        requested: Double,
        anchor: Point?,
    ) {
        if (setZoom(requested, anchor) && !zoomRebuild.isRunning) zoomRebuild.start()
    }

    /** Records the new zoom and, for the pending layout, the zoom and view position it scales from; false when unchanged. */
    private fun setZoom(
        requested: Double,
        anchor: Point?,
    ): Boolean {
        if (!requested.isFinite()) return false
        val next = requested.coerceIn(0.25, 3.0)
        if (next == zoom) return false
        val v = viewport
        if (zoomFrom == null) zoomFrom = zoom to (v?.viewPosition ?: Point())
        zoomAnchor = anchor ?: Point((v?.width ?: 0) / 2, (v?.height ?: 0) / 2)
        zoom = next
        state.treeZoom = next
        return true
    }

    /** Lays out a pending zoom and scrolls so its anchor stays in place. */
    private fun flushZoom() {
        val (from, old) = zoomFrom ?: return
        val a = zoomAnchor ?: Point()
        val ratio = zoom / from
        rebuild()
        viewport?.viewSize = preferredSize
        scrollTo(
            ((old.x + a.x) * ratio - a.x).roundToInt(),
            ((old.y + a.y) * ratio - a.y).roundToInt(),
        )
    }

    private fun installNavigation() {
        isFocusable = true
        firstFocus { this }
        installPointer(this)
        toolTipText =
            "Drag to move; Ctrl/⌘ + wheel to zoom; +/− zoom, 0 resets; Tab and arrows move between parts, " +
            "Enter folds or unfolds; Shift + arrows and Page Up/Down scroll."
        // Tab steps through the parts and leaves the tree only past its first or last part.
        focusTraversalKeysEnabled = false
        addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) {
                    if (state.treeActive !in layout.targets) entries.firstOrNull()?.let { state.treeActive = it.node.key }
                    repaint()
                }

                override fun focusLost(e: FocusEvent) = repaint()
            },
        )
        addMouseWheelListener { e ->
            if (e.isControlDown || e.isMetaDown) {
                wheelZoomTo(
                    zoom * 1.15.pow(-e.preciseWheelRotation),
                    viewport?.let { SwingUtilities.convertPoint(this, e.point, it) },
                )
                e.consume()
            } else {
                val scroll = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, this) as? JScrollPane
                scroll?.dispatchEvent(SwingUtilities.convertMouseEvent(this, e, scroll))
            }
        }

        fun bind(
            key: String,
            action: () -> Unit,
        ) {
            for (condition in listOf(WHEN_FOCUSED, WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)) {
                getInputMap(condition).put(KeyStroke.getKeyStroke(key), key)
            }
            actionMap.put(
                key,
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent?) = action()
                },
            )
        }

        fun move(
            x: Int,
            y: Int,
        ) {
            val p = viewport?.viewPosition ?: return
            scrollTo(p.x + x, p.y + y)
        }
        bind("typed +") { zoomTo(zoom * 1.2) }
        bind("typed =") { zoomTo(zoom * 1.2) }
        bind("typed -") { zoomTo(zoom / 1.2) }
        bind("typed 0") { zoomTo(1.0) }
        for (prefix in listOf("", "KP_")) {
            bind("shift ${prefix}LEFT") { move(-scaled(48), 0) }
            bind("shift ${prefix}RIGHT") { move(scaled(48), 0) }
            bind("shift ${prefix}UP") { move(0, -scaled(48)) }
            bind("shift ${prefix}DOWN") { move(0, scaled(48)) }
        }

        /** Part navigation reacts only while the tree itself has focus, not inside an open editor or block. */
        fun bindFocused(
            key: String,
            action: () -> Unit,
        ) {
            getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key), key)
            actionMap.put(
                key,
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent?) = action()
                },
            )
        }
        bindFocused("TAB") { if (!stepActive(1)) transferFocus() }
        bindFocused("shift TAB") { if (!stepActive(-1)) transferFocusBackward() }
        for (prefix in listOf("", "KP_")) {
            bindFocused("${prefix}LEFT") { activeLeft() }
            bindFocused("${prefix}RIGHT") { activeRight() }
            bindFocused("${prefix}UP") { activeVertical(-1) }
            bindFocused("${prefix}DOWN") { activeVertical(1) }
        }
        bindFocused("ENTER") { activeEntry()?.let { toggle(it.node, it.folded) } }
        bindFocused("SPACE") { activeEntry()?.let { toggle(it.node, it.folded) } }
        for (key in listOf("shift F10", "CONTEXT_MENU")) {
            bindFocused(key) {
                activeEntry()?.label?.let { label -> label.componentPopupMenu?.show(label, 0, label.height) }
            }
        }
        bind("PAGE_UP") { move(0, -(viewport?.height ?: 0)) }
        bind("PAGE_DOWN") { move(0, viewport?.height ?: 0) }
        bind("shift PAGE_UP") { move(-(viewport?.width ?: 0), 0) }
        bind("shift PAGE_DOWN") { move(viewport?.width ?: 0, 0) }
        bind("HOME") { scrollTo(0, 0) }
        bind("END") { scrollTo(0, preferredSize.height) }
    }

    /** A branch from a part to one of its children, drawn between their currently shown positions. */
    private data class Edge(
        val parent: String,
        val child: String,
        val alpha: Double = 1.0,
    )

    /** A part's button; [alpha] fades it while it appears or leaves, and a [leaving] button no longer reacts. */
    private class NodeButton : JButton() {
        var alpha = 1f
        var leaving = false

        /**
         * Makes this part's context menu when it is first asked for. Every resize or zoom tick makes the buttons again,
         * so building each menu eagerly made (and dropped) one popup per node per tick.
         */
        var menuFactory: (() -> JPopupMenu)? = null
        private var menu: JPopupMenu? = null

        override fun getComponentPopupMenu(): JPopupMenu? =
            menu ?: menuFactory?.invoke()?.also {
                menu = it
                menuFactory = null
            } ?: super.getComponentPopupMenu()

        override fun paint(g: Graphics) {
            if (alpha >= 1f) return super.paint(g)
            val faded = g.create() as Graphics2D
            faded.composite = AlphaComposite.SrcOver.derive(alpha.coerceIn(0f, 1f))
            super.paint(faded)
            faded.dispose()
        }
    }

    private class Entry(
        val node: SummaryLinkNode,
        val label: NodeButton,
        val folded: Boolean,
        val depth: Int,
    )

    /** The keyboard-active part, framed while the tree has focus; Tab, arrows and Enter act on it. */
    internal val activeKey get() = state.treeActive

    /** Every part's parent in the whole tree, so a part hidden by a fold can hand the frame to its shown ancestor. */
    private val treeParents: Map<String, String> by lazy {
        buildMap {
            fun walk(node: SummaryLinkNode) {
                node.children.forEach {
                    put(it.key, node.key)
                    walk(it)
                }
            }
            walk(root)
        }
    }

    private fun activeEntry() = entries.firstOrNull { it.node.key == state.treeActive }

    private fun expandable(node: SummaryLinkNode) = node.file || node.children.isNotEmpty()

    /** Frames [key] and scrolls it into view. */
    private fun activate(key: String) {
        state.treeActive = key
        if (motion != null) motionFrame(1.0)
        layout.targets[key]?.let { bounds ->
            val margin = scaled(REVEAL_MARGIN)
            scrollRectToVisible(Rectangle(bounds.x - margin, bounds.y - margin, bounds.width + 2 * margin, bounds.height + 2 * margin))
        }
        repaint()
    }

    /** Moves the frame [step] parts along the reading order; false past either end. */
    private fun stepActive(step: Int): Boolean {
        if (entries.isEmpty()) return false
        val index = entries.indexOfFirst { it.node.key == state.treeActive }
        val next = if (index < 0) 0 else index + step
        if (next !in entries.indices) return false
        activate(entries[next].node.key)
        return true
    }

    /** Moves the frame to the nearest shown part above or below at the same depth, across branches. */
    private fun activeVertical(direction: Int) {
        val current = activeEntry() ?: return run { entries.firstOrNull()?.let { activate(it.node.key) } }
        val y = layout.targets[current.node.key]?.centerY ?: return
        entries
            .filter { it.depth == current.depth && it !== current }
            .mapNotNull { entry -> layout.targets[entry.node.key]?.let { entry to (it.centerY - y) * direction } }
            .filter { it.second > 0 }
            .minByOrNull { it.second }
            ?.let { activate(it.first.node.key) }
    }

    /** Folds an unfolded part, or moves the frame to its parent. */
    private fun activeLeft() {
        val current = activeEntry() ?: return
        if (expandable(current.node) && !current.folded) {
            toggle(current.node, false)
        } else {
            layout.parents[current.node.key]?.let(::activate)
        }
    }

    /** Unfolds a folded part, or moves the frame to its first child. */
    private fun activeRight() {
        val current = activeEntry() ?: return
        if (expandable(current.node) && current.folded) {
            toggle(current.node, true)
        } else {
            entries.firstOrNull { layout.parents[it.node.key] == current.node.key }?.let { activate(it.node.key) }
        }
    }

    /** Folds or unfolds [node] as a click does: a branch shows or hides its children, a file leaf its source or diff. */
    private fun toggle(
        node: SummaryLinkNode,
        folded: Boolean,
    ) {
        if (!expandable(node)) return
        if (node.file) {
            if (!state.treeOpenedFiles.add(node.key)) state.treeOpenedFiles.remove(node.key)
        } else if (folded) {
            state.treeFolded.remove(node.key)
            state.treeExpanded.add(node.key)
        } else {
            state.treeExpanded.remove(node.key)
            state.treeFolded.add(node.key)
        }
        if (folded) {
            revealUnfolded(node)
        } else {
            rebuild(animate = true) { it.targets[node.key] }
        }
    }

    /** One layout's parts: where each ends up and its parent, which is what a transition to the next layout is built from. */
    private class Layout {
        val targets = mutableMapOf<String, Rectangle>()
        val parents = mutableMapOf<String, String?>()
        val branches = mutableListOf<Pair<String, String>>()
    }

    /** The branches to draw now; during a transition they include the ones that are fading in or out. */
    private var edges = emptyList<Edge>()
    private val entries = mutableListOf<Entry>()
    private var layout = Layout()

    /** Every shown part's current bounds, mid-transition included, so a new transition starts from what the reader sees. */
    private val shown = mutableMapOf<String, Rectangle>()
    private var reviewed = emptySet<String>()

    init {
        name = "summary-link-tree"
        background = UIUtil.getListBackground()
        installNavigation()
        rebuild()
        installReviewPresentationUpdate(this) {
            restyle()
            repaint()
        }
        // Labels embed the help color in their HTML, so restyle them after a theme switch.
        onThemeChange(this) {
            restyle()
            repaint()
        }
    }

    /** Reviewed parts and branches dim; the marks are read live, so the tree keeps its folds and viewport. */
    private fun restyle() {
        val review = actions.review
        reviewed = if (review == null) emptySet() else root.reviewedKeys(review::isReviewed)
        entries.forEach { style(it.label, it.node, it.folded) }
    }

    private fun style(
        label: JButton,
        node: SummaryLinkNode,
        folded: Boolean,
    ) {
        val dimmed = node.key in reviewed
        val help = UIUtil.getContextHelpForeground()
        label.foreground = if (dimmed) help else UIUtil.getLabelForeground()
        val marker =
            if (node.children.isNotEmpty() || node.file) {
                if (folded) {
                    "▸ "
                } else {
                    "▾ "
                }
            } else {
                ""
            }
        val directory = node.directory().let { if (it.length > MAX_DIRECTORY) "…" + it.takeLast(MAX_DIRECTORY - 1) else it }
        // A claim is a segment of its owner's summary, so it is weighted against the owner's child summaries or leaf source, as in the split view.
        // A file leaf with a heading reads as its summary too.
        val cloud =
            if (state.tagsCloud && node.text.isNotEmpty() && (!node.file || node.parts.isNotEmpty() || node.heading.isNotEmpty())) {
                cloudHtml(node.text, wordWeights[node.owner.id], label.font.size2D)
            } else {
                null
            }
        if (directory.isEmpty() &&
            node.text.length <= 60 &&
            cloud == null &&
            node.heading.isEmpty()
        ) {
            label.text = marker + node.text
            return
        }
        val width = if (node.text.length > 60) " style='width:${scaled(WRAP_WIDTH)}px'" else ""
        val below =
            if (directory.isEmpty()) {
                ""
            } else {
                "<br><small><font color='" + ColorUtil.toHtmlColor(help) + "'>" +
                    XmlStringUtil.escapeString(directory) + "</font></small>"
            }
        val heading =
            if (node.heading.isEmpty()) {
                ""
            } else {
                "<b>" + XmlStringUtil.escapeString(node.heading) + "</b>" +
                    if (node.text.isEmpty()) "" else "<br>"
            }
        label.text =
            "<html><div" + width + ">" + marker + heading + (cloud ?: XmlStringUtil.escapeString(node.text)) + below + "</div></html>"
    }

    /**
     * Lays the tree out again. [reveal] can pick a region of the new layout to scroll into view.
     * Animated changes without a reveal keep the part nearest the middle of the viewport in place.
     */
    private fun rebuild(
        animate: Boolean = false,
        reveal: ((Layout) -> Rectangle?)? = null,
    ) {
        dragRebuild.stop()
        // Every layout uses the current zoom, so a pending wheel zoom has nothing left to lay out.
        zoomRebuild.stop()
        zoomFrom = null
        zoomAnchor = null
        val before = if (animate && canAnimate()) snapshot() else null
        val viewBefore = if (reveal != null) viewport?.viewRect else null
        stopMotion()
        val unused = editors.keys.toMutableSet()
        val unusedPlaceholders = placeholders.keys.toMutableSet()
        editorSlots.clear()
        // Keep native editor components attached so a layout preserves keyboard focus and active mouse gestures.
        components.filterNot { it is EditorFrame }.forEach(::remove)
        entries.clear()
        val next = Layout()
        val branches = next.branches
        var bottom = 0
        var right = 0

        fun place(
            node: SummaryLinkNode,
            x: Int,
            top: Int,
            depth: Int,
            parent: String?,
        ): Pair<Rectangle, Int> {
            val folded = folded(node, depth)
            val label =
                NodeButton().apply {
                    name = "summary-tree:${node.key}"
                    font = UIUtil.getLabelFont().zoomed(zoom * FONT_SCALE)
                    horizontalAlignment = SwingConstants.LEFT
                    isContentAreaFilled = false
                    isBorderPainted = false
                    // The tree holds focus and frames its active part, so the parts themselves are not focus stops.
                    isFocusable = false
                    toolTipText = node.owner.location + if (node.text.isEmpty()) "" else " — " + node.text
                    installPointer(this)
                    addMouseListener(
                        object : MouseAdapter() {
                            override fun mousePressed(e: MouseEvent) {
                                if (leaving) return
                                state.treeActive = node.key
                                this@ChangeSummaryTreePanel.requestFocusInWindow()
                                this@ChangeSummaryTreePanel.repaint()
                            }
                        },
                    )
                    addActionListener {
                        if (panned || leaving) return@addActionListener
                        toggle(node, folded)
                    }
                }
            entries += Entry(node, label, folded, depth)
            style(label, node, folded)
            label.menuFactory = {
                (
                    entryMenu?.invoke(node.owner)
                        ?: summaryEntryMenu(node.owner, card, state, actions, vocabulary, "summary-tree-action", canFold = false)
                ).apply {
                    for ((index, text) in listOf("Unfold all", "Unfold all source/diff").withIndex()) {
                        insert(
                            JMenuItem(text).apply {
                                name = "summary-tree-action:$text"
                                addActionListener {
                                    unfold(node, index == 1)
                                    revealUnfolded(node)
                                }
                            },
                            index,
                        )
                    }
                    insert(
                        JMenuItem("Full summary").apply {
                            name = "summary-tree-action:Full summary"
                            toolTipText = "Open a movable block with every summary from the root down to this part"
                            addActionListener { showFullSummary(node) }
                        },
                        2,
                    )
                }
            }
            val width =
                if (node.text.isEmpty() &&
                    node.heading.isEmpty()
                ) {
                    scaled(20)
                } else {
                    minOf(scaled(MAX_WIDTH), maxOf(scaled(MIN_WIDTH), label.preferredSize.width))
                }
            val height = heightFor(label, width)
            var y = top
            val children = if (folded) emptyList() else node.children
            for (child in children) y = place(child, x + width + scaled(50), y, depth + 1, node.key).second + scaled(GAP)
            var end = maxOf(top + height, y - scaled(GAP))
            val rect = Rectangle(x, top + (end - top - height) / 2, width, height)
            add(label)
            label.bounds = rect
            next.targets[node.key] = rect
            next.parents[node.key] = parent
            children.forEach { branches += node.key to it.key }
            right = maxOf(right, x + width)
            if (node.file && !folded && node.key in state.treeOpenedFiles) {
                val file = node.owner.file
                if (file != null) {
                    val size = state.treeDiffSizes[node.key] ?: defaultEditorSize(file)
                    val moved = state.treeDiffPositions[node.key]
                    val bounds =
                        Rectangle(
                            moved?.let { scaled(it.x) } ?: (x + width + scaled(50)),
                            moved?.let { scaled(it.y) } ?: top,
                            scaled(size.width),
                            scaled(size.height),
                        )
                    editorSlots[node.key] = EditorSlot(node, file, Rectangle(bounds))
                    unused.remove(node.key)
                    unusedPlaceholders.remove(node.key)
                    // A live viewer keeps its place; [syncLiveEditors] decides below which files get one.
                    val editor = editors[node.key]?.also(::zoomEditorText) ?: placeholder(node.key, file)
                    if (editor.parent === this) setComponentZOrder(editor, componentCount - 1) else add(editor)
                    editor.bounds = bounds
                    right = maxOf(right, editor.x + editor.width)
                    if (moved == null) {
                        end = maxOf(end, top + editor.height)
                    } else {
                        bottom = maxOf(bottom, editor.y + editor.height)
                    }
                }
            }
            bottom = maxOf(bottom, end)
            return rect to end
        }
        if (card.summaries.total > 0 && root.text.isEmpty() && root.children.isEmpty()) {
            val empty =
                JLabel(state.emptyFilterMessage()).apply {
                    name = "no-matches"
                    font = UIUtil.getLabelFont().deriveFont(Font.ITALIC).zoomed(zoom)
                    foreground = UIUtil.getContextHelpForeground()
                }
            val size = empty.preferredSize
            empty.setBounds(scaled(16), scaled(16), size.width, size.height)
            add(empty)
            right = empty.x + empty.width
            bottom = empty.y + empty.height
        } else {
            place(root, scaled(16), scaled(16), 0, null)
        }
        unused.forEach { key ->
            editors.remove(key)?.let { frame ->
                remove(frame)
                Disposer.dispose(frame.editor as Disposable)
            }
        }
        unusedPlaceholders.forEach { placeholders.remove(it) }
        syncLiveEditors()
        placeBlocks()
        raised.retainAll { it.parent === this }
        raised.forEach { setComponentZOrder(it, 0) }
        restyle()
        treeExtent = Dimension(right, bottom)
        updateExtent()
        val previous = layout
        layout = next
        // A folded-away active part hands the frame to its nearest shown ancestor.
        state.treeActive = state.treeActive?.let { key -> generateSequence(key) { treeParents[it] }.firstOrNull { it in next.targets } }
        shown.clear()
        shown += next.targets.mapValues { Rectangle(it.value) }
        edges = branches.map { Edge(it.first, it.second) }
        val view =
            viewBefore?.let { start ->
                reveal?.invoke(next)?.let { bounds ->
                    start.location to SummaryTreeMotion.reveal(bounds, start.location, start.size, preferredSize, scaled(REVEAL_MARGIN))
                }
            }
        if (before != null && beginMotion(before, previous, view)) return
        if (view != null) {
            viewport?.let {
                it.viewSize = preferredSize
                it.viewPosition = view.second
            }
        }
    }

    /** The box scales with the zoom, so its text must too, or a zoomed-out tree shows a few oversized lines. */
    private fun zoomEditorText(frame: EditorFrame) {
        when (val content = frame.editor) {
            is DiffFileEditor -> content.zoomText(zoom)
            is DiffSourceEditor -> content.zoomText(zoom)
        }
    }

    private fun createFrame(slot: EditorSlot): EditorFrame {
        val file = slot.file
        val node = slot.node
        val content =
            if (file is ReviewFile) {
                DiffFileEditor(file, project)
            } else {
                val text = file.text.orEmpty()
                DiffSourceEditor(
                    ReviewSourceBlock(
                        ReviewSourceRange(file.path, 1, splitLineCount(text), SourceSide.CURRENT),
                        text,
                        fullText =
                            dev.insight.review.SourceFullText
                                .of(text),
                        absolutePath = file.absolutePath,
                    ),
                    project,
                )
            }
        return EditorFrame(node.key, content, file.path) {
            entryMenu?.invoke(node.owner) ?: JPopupMenu().also { actions.addEntryItems(it, node.owner) }
        }.also(::zoomEditorText)
    }

    /** Stands in for an opened file's viewer while it is beyond the editor budget; it opens when scrolled near. */
    private fun placeholder(
        key: String,
        file: ReviewSource,
    ): JComponent =
        placeholders.getOrPut(key) {
            JPanel(BorderLayout()).apply {
                name = "summary-diff-placeholder:$key"
                border = JBUI.Borders.customLine(JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground())
                add(
                    JLabel("${file.path} — scroll here to open").apply {
                        font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL)
                        foreground = UIUtil.getContextHelpForeground()
                        border = JBUI.Borders.empty(2, 6)
                    },
                    BorderLayout.NORTH,
                )
            }
        }

    /**
     * Keeps viewers in use, then fills the remaining [MAX_LIVE_EDITORS] slots nearest the viewport center (or in tree
     * order without a viewport). The other files show placeholders of the same bounds.
     * Skipped while a layout transition is running; [endMotion] syncs once the viewport settles.
     */
    internal fun syncLiveEditors() {
        editorSync.stop()
        if (motion != null) return
        val view = viewport?.viewRect?.takeUnless { it.isEmpty }
        val wanted =
            if (editorSlots.size <= MAX_LIVE_EDITORS) {
                editorSlots.keys
            } else {
                val center = view?.let { Point(it.centerX.roundToInt(), it.centerY.roundToInt()) }
                val focusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                val pinned = editors.keys.filterTo(LinkedHashSet()) { key -> key in editorSlots && editors.getValue(key).inUse(focusOwner) }
                editorSlots.entries
                    .filter { it.key !in pinned }
                    .sortedBy { (_, slot) -> center?.let { distanceSq(slot.bounds, it) } ?: 0L }
                    .take(MAX_LIVE_EDITORS - pinned.size)
                    .mapTo(pinned) { it.key }
            }
        var changed = false
        for (key in editors.keys.filter { it !in wanted }) {
            val slot = editorSlots[key]
            val frame = editors.remove(key) ?: continue
            if (slot != null && frame.parent === this) swap(frame, placeholder(key, slot.file), slot.bounds)
            Disposer.dispose(frame.editor as Disposable)
            changed = true
        }
        for (key in wanted) {
            if (key in editors) continue
            val slot = editorSlots[key] ?: continue
            val frame = createFrame(slot)
            editors[key] = frame
            val shown = placeholders.remove(key)
            if (shown != null && shown.parent === this) swap(shown, frame, slot.bounds) else add(frame).also { frame.bounds = slot.bounds }
            changed = true
        }
        if (changed) {
            revalidate()
            repaint()
        }
    }

    private fun swap(
        old: JComponent,
        new: JComponent,
        bounds: Rectangle,
    ) {
        val z = getComponentZOrder(old)
        remove(old)
        add(new, z)
        new.bounds = Rectangle(bounds)
        val raisedAt = raised.indexOf(old)
        if (raisedAt >= 0) raised[raisedAt] = new
    }

    override fun addNotify() {
        super.addNotify()
        watchedViewport?.removeChangeListener(viewportListener)
        watchedViewport = viewport?.also { it.addChangeListener(viewportListener) }
    }

    override fun removeNotify() {
        watchedViewport?.removeChangeListener(viewportListener)
        watchedViewport = null
        editorSync.stop()
        super.removeNotify()
    }

    /** The bounds of every shown part, and the viewport and extent they are seen in, as a transition's starting point. */
    private class Snapshot(
        val shown: Map<String, Rectangle>,
        val labels: Map<String, NodeButton>,
        val editorAt: Map<String, Point>,
        val view: Point,
        val port: Dimension,
        val extent: Dimension,
    )

    private fun snapshot() =
        Snapshot(
            shown.mapValues { Rectangle(it.value) },
            entries.associate { it.node.key to it.label } +
                ghosts.associate { it.key to it.label },
            editors.mapValues { Point(it.value.location) },
            viewport?.viewPosition ?: Point(),
            viewport?.extentSize ?: Dimension(),
            preferredSize,
        )

    /** A part that is leaving: it glides toward the part that absorbs it while fading out. */
    private class Ghost(
        val key: String,
        val label: NodeButton,
        val from: Point,
        val to: Point,
    )

    /** A transition between two layouts, advanced by [motionFrame]. */
    private inner class Motion(
        val from: Map<String, Point>,
        val ghosts: List<Ghost>,
        val appearing: Set<String>,
        val branches: List<Edge>,
        val editors: List<Triple<EditorFrame, Point, Point>>,
        val extent: Pair<Dimension, Dimension>,
        val anchor: String?,
        val anchorOffset: Point,
        val reveal: Pair<Point, Point>?,
    ) {
        val started = System.nanoTime()
        val timer = Timer(SummaryTreeMotion.FRAME_MS) { tick() }.apply { isCoalesce = true }

        private fun tick() {
            val elapsed = (System.nanoTime() - started) / 1_000_000.0
            motionFrame(elapsed / SummaryTreeMotion.DURATION_MS)
        }
    }

    private var motion: Motion? = null
    private val ghosts get() = motion?.ghosts.orEmpty()

    /** Animations need a visible tree; a hidden one, including in headless tests, shows each layout at once. */
    internal var animated: Boolean? = null

    private fun canAnimate() = animated ?: (isShowing && viewport != null)

    private fun beginMotion(
        before: Snapshot,
        previous: Layout,
        view: Pair<Point, Point>?,
    ): Boolean {
        val targets = layout.targets
        val stays = targets.keys.filter { it in before.shown }.toSet()
        val leaving = before.shown.keys.filter { it !in targets && it in before.labels }
        val appearing = targets.keys - stays
        if (appearing.isEmpty() &&
            leaving.isEmpty() &&
            stays.all { before.shown[it]!!.location == targets[it]!!.location } &&
            before.extent == preferredSize &&
            (view == null || view.first == view.second)
        ) {
            return false
        }
        val port = before.port
        val anchor = if (view == null) SummaryTreeMotion.pickAnchor(before.shown, stays, Rectangle(before.view, port)) else null
        val offset = anchor?.let { Point(before.shown[it]!!.x - before.view.x, before.shown[it]!!.y - before.view.y) } ?: Point()
        val from =
            targets.mapValues { (key, rect) ->
                before.shown[key]?.location ?: SummaryTreeMotion.origin(key, rect.location, layout.parents, before.shown)
            }
        val gone =
            leaving.map { key ->
                val here = before.shown[key]!!
                Ghost(
                    key,
                    before.labels.getValue(key),
                    here.location,
                    SummaryTreeMotion.destination(key, here.location, previous.parents, targets),
                )
            }
        val staying = previous.branches.toSet()
        val fading = previous.branches.filter { it.second !in targets }.map { Edge(it.first, it.second, 0.0) }
        val branches = layout.branches.map { Edge(it.first, it.second, if (it in staying) 1.0 else 0.0) } + fading
        val movingEditors =
            editors.values.mapNotNull { frame ->
                val was = before.editorAt[frame.key] ?: return@mapNotNull null
                if (was == frame.location) null else Triple(frame, was, frame.location)
            }
        val next =
            Motion(
                from,
                gone,
                appearing,
                branches,
                movingEditors,
                before.extent to Dimension(preferredSize),
                anchor,
                offset,
                view,
            )
        editorSync.stop()
        motion = next
        for (ghost in gone) {
            ghost.label.leaving = true
            ghost.label.bounds = Rectangle(ghost.from, ghost.label.size)
            add(ghost.label)
        }
        motionFrame(0.0)
        if (motion === next) next.timer.start()
        return true
    }

    /** Shows the transition at [progress] from 0 to 1; at 1 it ends and the final layout stays. */
    internal fun motionFrame(progress: Double) {
        val current = motion ?: return
        val t = SummaryTreeMotion.ease(progress)
        for (entry in entries) {
            val key = entry.node.key
            val target = layout.targets[key] ?: continue
            val bounds = Rectangle(SummaryTreeMotion.lerp(current.from[key] ?: target.location, target.location, t), target.size)
            entry.label.bounds = bounds
            entry.label.alpha = if (key in current.appearing) t.toFloat() else 1f
            shown[key] = bounds
        }
        for (ghost in current.ghosts) {
            val bounds = Rectangle(SummaryTreeMotion.lerp(ghost.from, ghost.to, t), ghost.label.size)
            ghost.label.bounds = bounds
            ghost.label.alpha = (1 - t).toFloat()
            shown[ghost.key] = bounds
        }
        for ((frame, from, to) in current.editors) frame.location = SummaryTreeMotion.lerp(from, to, t)
        edges =
            current.branches.map { edge ->
                if (edge.alpha == 1.0) edge else Edge(edge.parent, edge.child, if (edge.child in layout.targets) t else 1 - t)
            }
        val extent = SummaryTreeMotion.lerp(current.extent.first, current.extent.second, t)
        viewport?.let { port ->
            preferredSize = extent
            if (port.viewSize != extent) port.viewSize = extent
            val target =
                current.reveal?.let { SummaryTreeMotion.lerp(it.first, it.second, t) }
                    ?: current.anchor?.let { key ->
                        shown[key]?.let { SummaryTreeMotion.followAnchor(it.location, current.anchorOffset, extent, port.extentSize) }
                    }
            if (target != null && port.viewPosition != target) port.viewPosition = target
        }
        if (t >= 1.0) endMotion()
        repaint()
    }

    private fun endMotion() {
        val current = motion ?: return
        current.timer.stop()
        motion = null
        current.ghosts.forEach {
            remove(it.label)
            shown.remove(it.key)
        }
        edges = layout.branches.map { Edge(it.first, it.second) }
        updateExtent()
        syncLiveEditors()
    }

    /** Ends a running transition at once, leaving the parts of its target layout where they are going. */
    private fun stopMotion() {
        val current = motion ?: return
        current.timer.stop()
        motion = null
        current.ghosts.forEach { remove(it.label) }
    }

    /** A button tall enough for its text wrapped at [width], with room above and below, so nothing hides behind its edges. */
    private fun heightFor(
        label: JButton,
        width: Int,
    ): Int {
        val insets = label.insets
        val view = label.getClientProperty(BasicHTML.propertyKey) as? View
        val text =
            if (view == null) {
                label.getFontMetrics(label.font).height
            } else {
                view.setSize((width - insets.left - insets.right).coerceAtLeast(1).toFloat(), 0f)
                Math.ceil(view.getPreferredSpan(View.Y_AXIS).toDouble()).toInt()
            }
        return maxOf(scaled(MIN_HEIGHT), maxOf(text + insets.top + insets.bottom, label.preferredSize.height) + 2 * scaled(PADDING))
    }

    /** Blocks stay open while their part is filtered out, and come back with it. */
    private fun placeBlocks() {
        val unused = blocks.keys.toMutableSet()
        for ((key, bounds) in state.treeSummaryBlocks) {
            val full = root.fullSummary(card.summaries.tree, key).ifEmpty { null } ?: continue
            val block =
                blocks.getOrPut(key) {
                    FullSummaryBlock(
                        key,
                        front = { blocks[key]?.let(::raise) },
                        onMove = { moveBlock(key, it) },
                        onResize = { resizeBlock(key, it) },
                        onResizeEnd = ::flushRebuild,
                        close = { closeBlock(key) },
                    )
                }
            unused.remove(key)
            // Only the position follows the zoom: like the native editors, the text stays readable when zoomed out.
            val width = JBUI.scale(bounds.width)
            val fits =
                block.fill(full, card, width, 1.0, actions, vocabulary, if (state.tagsCloud) wordWeights else null, entryMenu)
            // Later blocks sit on top: Swing paints lower indices last.
            add(block, 0)
            block.bounds =
                Rectangle(
                    scaled(bounds.x),
                    scaled(bounds.y),
                    width,
                    if (bounds.height > 0) JBUI.scale(bounds.height) else minOf(fits, JBUI.scale(FULL_SUMMARY_HEIGHT)),
                )
            block.revalidate()
        }
        unused.forEach { blocks.remove(it) }
    }

    private fun updateExtent() {
        var right = treeExtent.width
        var bottom = treeExtent.height
        (blocks.values + editors.values + placeholders.values).filter { it.parent === this }.forEach {
            right = maxOf(right, it.x + it.width)
            bottom =
                maxOf(bottom, it.y + it.height)
        }
        preferredSize = Dimension(right + scaled(20), bottom + scaled(20))
        viewport?.let {
            if (it.viewSize.width < preferredSize.width ||
                it.viewSize.height < preferredSize.height
            ) {
                it.viewSize = preferredSize
            }
        }
        revalidate()
        repaint()
    }

    /** Blocks and editors may overlap. */
    override fun isOptimizedDrawingEnabled(): Boolean = false

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val graphics = g.create() as Graphics2D
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val branch = JBUI.CurrentTheme.Link.Foreground.ENABLED
        val dimmed = ColorUtil.withAlpha(branch, 0.3)
        edges.forEach { (parent, child, alpha) ->
            val from = shown[parent] ?: return@forEach
            val to = shown[child] ?: return@forEach
            val color = if (child in reviewed) dimmed else branch
            graphics.color = if (alpha >= 1.0) color else ColorUtil.withAlpha(color, alpha.coerceIn(0.0, 1.0) * (color.alpha / 255.0))
            val x = (from.x + from.width).toDouble()
            val y = from.centerY
            graphics.draw(
                CubicCurve2D.Double(x, y, x + scaled(25), y, to.x - scaled(25).toDouble(), to.centerY, to.x.toDouble(), to.centerY),
            )
        }
        // Drawn beneath the parts' transparent buttons, so an editor or block over the part also covers its frame.
        val active = state.treeActive?.let { shown[it] }
        if (active != null && isFocusOwner) {
            val stroke = maxOf(1, scaled(2)).toFloat()
            val arc = scaled(8).toDouble()
            graphics.color = JBUI.CurrentTheme.Focus.focusColor()
            graphics.stroke = BasicStroke(stroke)
            graphics.draw(
                RoundRectangle2D.Double(
                    active.x + stroke / 2.0,
                    active.y + stroke / 2.0,
                    active.width - stroke.toDouble(),
                    active.height - stroke.toDouble(),
                    arc,
                    arc,
                ),
            )
        }
        graphics.dispose()
    }

    override fun dispose() {
        stopMotion()
        dragRebuild.stop()
        editorSync.stop()
        zoomRebuild.stop()
        editors.values.forEach { Disposer.dispose(it.editor as Disposable) }
        editors.clear()
        placeholders.clear()
        editorSlots.clear()
    }

    private companion object {
        /** The least time between the tree layouts a resize drag triggers. */
        const val DRAG_REBUILD_MS = 100

        /** Native viewers kept live at once; "Unfold all source/diff" on a large subtree shows placeholders beyond this. */
        const val MAX_LIVE_EDITORS = 10

        /** Squared distance from [point] to [rect], 0 inside it. */
        fun distanceSq(
            rect: Rectangle,
            point: Point,
        ): Long {
            val dx = maxOf(rect.x - point.x, 0, point.x - (rect.x + rect.width)).toLong()
            val dy = maxOf(rect.y - point.y, 0, point.y - (rect.y + rect.height)).toLong()
            return dx * dx + dy * dy
        }

        /** An editor's size in unzoomed pixels before the reader resizes it: wide enough for a side-by-side diff, tall enough for much of the file. */
        fun defaultEditorSize(file: ReviewSource): Dimension {
            val lines =
                maxOf(
                    splitLineCount(file.text.orEmpty()),
                    splitLineCount((file as? PatchSource)?.patch.orEmpty()),
                )
            val width = if (file is ReviewFile) DIFF_WIDTH else SOURCE_WIDTH
            return Dimension(width, (lines * LINE_HEIGHT + EDITOR_CHROME).coerceIn(MIN_EDITOR_HEIGHT, MAX_EDITOR_HEIGHT))
        }

        const val DIFF_WIDTH = 960
        const val SOURCE_WIDTH = 800
        const val LINE_HEIGHT = 20

        /** Title bar, resize handle and editor margins. */
        const val EDITOR_CHROME = 72
        const val MIN_EDITOR_HEIGHT = 300
        const val MAX_EDITOR_HEIGHT = 640
        const val MAX_DIRECTORY = 48
        const val FULL_SUMMARY_WIDTH = 520
        const val FULL_SUMMARY_HEIGHT = 560

        /** The tree's text is 10% larger than the IDE's label font; the box sizes below follow it. */
        const val FONT_SCALE = 1.1
        const val WRAP_WIDTH = 330
        const val MIN_WIDTH = 120
        const val MAX_WIDTH = 484
        const val MIN_HEIGHT = 33

        /** Space above and below a part's text, inside its box. */
        const val PADDING = 4

        /** Space between sibling parts. */
        const val GAP = 14
        const val REVEAL_MARGIN = 40
    }
}
