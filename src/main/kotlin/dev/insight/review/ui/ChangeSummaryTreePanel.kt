package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.diff.DiffFileEditor
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.review.ReviewSourceBlock
import dev.insight.review.ReviewSourceRange
import dev.insight.review.splitLineCount
import dev.insight.ui.firstFocus
import dev.insight.ui.onThemeChange
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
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

    private val folds = SummaryTreeFolds(root, state)
    private val editors = SummaryTreeEditors(this, ::openEditor, ::replaceRaised)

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
        val frame = editors.frame(key)
        if (!dragging || frame == null || frame.parent !== this) {
            rebuild()
            return
        }
        editors.resize(key, Dimension(scaled(size.width), scaled(size.height)))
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
        if (editors.frame(key) == null) return
        val moved = key in state.treeDiffPositions
        state.treeDiffPositions[key] = Point(unscaled(location.x), unscaled(location.y))
        // The first move frees the leaf's room, which shifts the tree once.
        if (!moved) {
            rebuild()
        } else {
            editors.move(key, location)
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
                val label = entries[node.key]?.label?.bounds ?: Rectangle()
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

    private fun replaceRaised(
        old: JComponent,
        new: JComponent,
    ) {
        val raisedAt = raised.indexOf(old)
        if (raisedAt >= 0) raised[raisedAt] = new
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

    private fun levelSelector(): JComboBox<Int>? {
        val levels = folds.levels ?: return null
        return ComboBox((1..levels).toList().toTypedArray()).apply {
            name = "summary-tree-level-selector"
            selectedItem = folds.level().coerceIn(1, levels)
            toolTipText = "Unfold branches through this level (root is level 1) and fold deeper branches"
            addActionListener {
                folds.showLevel(selectedItem as Int)
                rebuild(animate = true)
            }
        }
    }

    private fun revealUnfolded(node: SummaryLinkNode) {
        val previous = layout.targets.keys
        val opened = editors.openedKeys.toSet()

        fun revealedBounds(
            branch: SummaryLinkNode,
            next: SummaryTreeLayout,
        ): Rectangle? {
            if (branch.file) return editors.boundsOf(branch.key)?.takeIf { branch.key !in opened }?.let(::Rectangle)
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
        val key = folds.openRoutes(keys, withSource)
        if (key != null) state.treeActive = key
        rebuild(animate = true) { it.targets[key] }
        return true
    }

    internal fun navigationControls(
        field: JTextField,
        controlFont: Font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL),
    ): JComponent = summaryTreeControls(field, controlFont, levelSelector(), ::navigate)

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
                    if (state.treeActive !in layout.targets) layout.parts.firstOrNull()?.let { state.treeActive = it.node.key }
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
            bindFocused("${prefix}LEFT") { perform(cursor().left()) }
            bindFocused("${prefix}RIGHT") { perform(cursor().right()) }
            bindFocused("${prefix}UP") { cursor().vertical(-1)?.let(::activate) }
            bindFocused("${prefix}DOWN") { cursor().vertical(1)?.let(::activate) }
        }
        bindFocused("ENTER") { cursor().part?.let { toggle(it.node, it.folded) } }
        bindFocused("SPACE") { cursor().part?.let { toggle(it.node, it.folded) } }
        for (key in listOf("shift F10", "CONTEXT_MENU")) {
            bindFocused(key) {
                state.treeActive
                    ?.let { entries[it] }
                    ?.label
                    ?.let { label -> label.componentPopupMenu?.show(label, 0, label.height) }
            }
        }
        bind("PAGE_UP") { move(0, -(viewport?.height ?: 0)) }
        bind("PAGE_DOWN") { move(0, viewport?.height ?: 0) }
        bind("shift PAGE_UP") { move(-(viewport?.width ?: 0), 0) }
        bind("shift PAGE_DOWN") { move(viewport?.width ?: 0, 0) }
        bind("HOME") { scrollTo(0, 0) }
        bind("END") { scrollTo(0, preferredSize.height) }
    }

    private class Entry(
        val part: SummaryTreePart,
        val label: SummaryTreeNodeButton,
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

    private fun cursor() = SummaryTreeCursor(layout, state.treeActive)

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
        activate(cursor().step(step) ?: return false)
        return true
    }

    private fun perform(move: SummaryTreeMove?) {
        when (move) {
            is SummaryTreeMove.Frame -> activate(move.key)
            is SummaryTreeMove.Toggle -> toggle(move.part.node, move.part.folded)
            null -> Unit
        }
    }

    /** Folds or unfolds [node] as a click does: a branch shows or hides its children, a file leaf its source or diff. */
    private fun toggle(
        node: SummaryLinkNode,
        folded: Boolean,
    ) {
        if (!node.expandable) return
        folds.toggle(node, folded)
        if (folded) {
            revealUnfolded(node)
        } else {
            rebuild(animate = true) { it.targets[node.key] }
        }
    }

    /** The branches to draw now; during a transition they include the ones that are fading in or out. */
    private var edges = emptyList<SummaryTreeEdge>()

    /** The current layout's parts and their buttons, in reading order. */
    private val entries = LinkedHashMap<String, Entry>()
    private var layout = SummaryTreeLayout()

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
        entries.values.forEach { style(it.label, it.part) }
    }

    private fun style(
        label: JButton,
        part: SummaryTreePart,
    ) {
        val node = part.node
        val dimmed = node.key in reviewed
        val help = UIUtil.getContextHelpForeground()
        label.foreground = if (dimmed) help else UIUtil.getLabelForeground()
        // A claim is a segment of its owner's summary, so it is weighted against the owner's child summaries or leaf source, as in the split view.
        // A file leaf with a heading reads as its summary too.
        val cloud =
            if (state.tagsCloud && node.text.isNotEmpty() && (!node.file || node.parts.isNotEmpty() || node.heading.isNotEmpty())) {
                cloudHtml(node.text, wordWeights[node.owner.id], label.font.size2D)
            } else {
                null
            }
        label.text = summaryTreeLabelText(node, part.folded, cloud, help, scaled(WRAP_WIDTH))
    }

    private fun nodeButton(part: SummaryTreePart): SummaryTreeNodeButton {
        val node = part.node
        return SummaryTreeNodeButton().apply {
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
                toggle(node, part.folded)
            }
            menuFactory = { nodeMenu(node) }
        }
    }

    private fun nodeMenu(node: SummaryLinkNode): JPopupMenu =
        (
            entryMenu?.invoke(node.owner)
                ?: summaryEntryMenu(node.owner, card, state, actions, vocabulary, "summary-tree-action", canFold = false)
        ).apply {
            for ((index, text) in listOf("Unfold all", "Unfold all source/diff").withIndex()) {
                insert(
                    JMenuItem(text).apply {
                        name = "summary-tree-action:$text"
                        addActionListener {
                            folds.unfoldAll(node, index == 1)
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

    /** The size of a part's box around its styled [label]. */
    private fun partSize(
        node: SummaryLinkNode,
        label: JButton,
    ): Dimension {
        val width =
            if (node.text.isEmpty() &&
                node.heading.isEmpty()
            ) {
                scaled(20)
            } else {
                minOf(scaled(MAX_WIDTH), maxOf(scaled(MIN_WIDTH), label.preferredSize.width))
            }
        return Dimension(width, heightFor(label, width))
    }

    private fun viewerSize(part: SummaryTreePart): SummaryTreeViewerSize? {
        if (!part.node.file || part.folded) return null
        val file = part.node.owner.file ?: return null
        val size = state.treeDiffSizes[part.node.key] ?: defaultSummaryViewerSize(file)
        return SummaryTreeViewerSize(
            Dimension(scaled(size.width), scaled(size.height)),
            state.treeDiffPositions[part.node.key]?.let { Point(scaled(it.x), scaled(it.y)) },
        )
    }

    /** Lays the tree out with new buttons in [entries], and adds them and the opened files' viewers. */
    private fun placeTree(): SummaryTreeLayout {
        val next =
            summaryTreeLayout(
                root,
                SummaryTreeSpacing(edge = scaled(16), column = scaled(50), gap = scaled(GAP)),
                folds::isFolded,
                measure = { part ->
                    val label = nodeButton(part)
                    entries[part.node.key] = Entry(part, label)
                    style(label, part)
                    partSize(part.node, label)
                },
                viewer = ::viewerSize,
            )
        for ((key, bounds) in next.targets) {
            val entry = entries.getValue(key)
            add(entry.label)
            entry.label.bounds = bounds
            val node = entry.part.node
            val file = node.owner.file ?: continue
            next.viewers[key]?.let { editors.place(node, file, it, zoom) }
        }
        return next
    }

    /** Says why the filter left no tree. */
    private fun placeEmptyMessage(): SummaryTreeLayout {
        val empty =
            JLabel(state.emptyFilterMessage()).apply {
                name = "no-matches"
                font = UIUtil.getLabelFont().deriveFont(Font.ITALIC).zoomed(zoom)
                foreground = UIUtil.getContextHelpForeground()
            }
        val size = empty.preferredSize
        empty.setBounds(scaled(16), scaled(16), size.width, size.height)
        add(empty)
        return SummaryTreeLayout(extent = Dimension(empty.x + empty.width, empty.y + empty.height))
    }

    /**
     * Lays the tree out again. [reveal] can pick a region of the new layout to scroll into view.
     * Animated changes without a reveal keep the part nearest the middle of the viewport in place.
     */
    private fun rebuild(
        animate: Boolean = false,
        reveal: ((SummaryTreeLayout) -> Rectangle?)? = null,
    ) {
        dragRebuild.stop()
        // Every layout uses the current zoom, so a pending wheel zoom has nothing left to lay out.
        zoomRebuild.stop()
        zoomFrom = null
        zoomAnchor = null
        val before = if (animate && canAnimate()) snapshot() else null
        val viewBefore = if (reveal != null) viewport?.viewRect else null
        stopMotion()
        editors.beginLayout()
        // Keep native editor components attached so a layout preserves keyboard focus and active mouse gestures.
        components.filterNot { it is SummaryTreeEditorFrame }.forEach(::remove)
        entries.clear()
        val next =
            if (card.summaries.total > 0 && root.text.isEmpty() && root.children.isEmpty()) placeEmptyMessage() else placeTree()
        editors.endLayout()
        syncLiveEditors()
        placeBlocks()
        raised.retainAll { it.parent === this }
        raised.forEach { setComponentZOrder(it, 0) }
        restyle()
        treeExtent = next.extent
        updateExtent()
        val previous = layout
        layout = next
        // A folded-away active part hands the frame to its nearest shown ancestor.
        state.treeActive = state.treeActive?.let { key -> generateSequence(key) { treeParents[it] }.firstOrNull { it in next.targets } }
        shown.clear()
        shown += next.targets.mapValues { Rectangle(it.value) }
        edges = next.edges()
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

    private fun openEditor(
        node: SummaryLinkNode,
        file: ReviewSource,
    ): SummaryTreeEditorFrame =
        SummaryTreeEditorFrame(
            node.key,
            createViewer(file),
            file.path,
            titleMenu = { entryMenu?.invoke(node.owner) ?: JPopupMenu().also { actions.addEntryItems(it, node.owner) } },
            front = ::raise,
            onMove = { moveDiff(node.key, it) },
            dock = { dockDiff(node.key) },
            onResize = { resizeDiff(node.key, unscaled(it.width), unscaled(it.height), dragging = true) },
            onResizeEnd = ::flushRebuild,
            onDragEnd = { if (!editorSync.isRunning) editorSync.start() },
        ).also {
            // The box scales with the zoom, so its text must too, or a zoomed-out tree shows a few oversized lines.
            it.viewer.zoomText(zoom)
        }

    private fun createViewer(file: ReviewSource): SummaryTreeViewer {
        if (file is ReviewFile) {
            val diff = DiffFileEditor(file, project)
            return SummaryTreeViewer(diff, diff::zoomText) { diff.editors.any { it.selectionModel.hasSelection() } }
        }
        val text = file.text.orEmpty()
        val source =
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
        return SummaryTreeViewer(source, source::zoomText) { source.editor.selectionModel.hasSelection() }
    }

    /**
     * Gives the opened files near the middle of the viewport their live viewers.
     * Skipped while a layout transition is running; [endMotion] syncs once the viewport settles.
     */
    internal fun syncLiveEditors() {
        editorSync.stop()
        if (motion != null) return
        editors.sync(viewport?.viewRect?.takeUnless { it.isEmpty })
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

    /** What is on the canvas before a layout, as a transition's starting point. */
    private class Snapshot(
        val view: SummaryTreeView,
        val labels: Map<String, SummaryTreeNodeButton>,
        val editorAt: Map<SummaryTreeEditorFrame, Point>,
    )

    private fun snapshot() =
        Snapshot(
            SummaryTreeView(
                shown.mapValues { Rectangle(it.value) },
                Rectangle(viewport?.viewPosition ?: Point(), viewport?.extentSize ?: Dimension()),
                preferredSize,
            ),
            entries.mapValues { it.value.label } +
                ghosts.associate { it.part.key to it.label },
            editors.frames.associateWith { Point(it.location) },
        )

    /** The button of a part that is leaving. */
    private class Ghost(
        val part: LeavingSummaryPart,
        val label: SummaryTreeNodeButton,
    )

    /** A transition between two layouts, advanced by [motionFrame]. */
    private inner class Motion(
        val plan: SummaryTreeTransition,
        val ghosts: List<Ghost>,
        val editors: List<Triple<SummaryTreeEditorFrame, Point, Point>>,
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
        previous: SummaryTreeLayout,
        view: Pair<Point, Point>?,
    ): Boolean {
        val plan =
            summaryTreeTransition(before.view, before.labels.keys, previous, layout, preferredSize, view) ?: return false
        val gone = plan.leaving.map { Ghost(it, before.labels.getValue(it.key)) }
        val movingEditors =
            editors.frames.mapNotNull { frame ->
                val was = before.editorAt[frame] ?: return@mapNotNull null
                if (was == frame.location) null else Triple(frame, was, frame.location)
            }
        val next = Motion(plan, gone, movingEditors)
        editorSync.stop()
        motion = next
        for (ghost in gone) {
            ghost.label.leaving = true
            ghost.label.bounds = Rectangle(ghost.part.from, ghost.label.size)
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
        val plan = current.plan
        for ((key, entry) in entries) {
            val target = layout.targets[key] ?: continue
            val bounds = Rectangle(SummaryTreeMotion.lerp(plan.from[key] ?: target.location, target.location, t), target.size)
            entry.label.bounds = bounds
            entry.label.alpha = if (key in plan.appearing) t.toFloat() else 1f
            shown[key] = bounds
        }
        for (ghost in current.ghosts) {
            val bounds = Rectangle(SummaryTreeMotion.lerp(ghost.part.from, ghost.part.to, t), ghost.label.size)
            ghost.label.bounds = bounds
            ghost.label.alpha = (1 - t).toFloat()
            shown[ghost.part.key] = bounds
        }
        for ((frame, from, to) in current.editors) frame.location = SummaryTreeMotion.lerp(from, to, t)
        edges = plan.edgesAt(t)
        val extent = plan.extentAt(t)
        viewport?.let { port ->
            preferredSize = extent
            if (port.viewSize != extent) port.viewSize = extent
            val target = plan.viewAt(t, shown, port.extentSize)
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
            shown.remove(it.part.key)
        }
        edges = layout.edges()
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
        (blocks.values + editors.components).filter { it.parent === this }.forEach {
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
        paintSummaryTreeEdges(graphics, edges, shown, reviewed, scaled(25))
        // Drawn beneath the parts' transparent buttons, so an editor or block over the part also covers its frame.
        val active = state.treeActive?.let { shown[it] }
        if (active != null && isFocusOwner) {
            paintSummaryTreeFrame(graphics, active, maxOf(1, scaled(2)).toFloat(), scaled(8).toDouble())
        }
        graphics.dispose()
    }

    override fun dispose() {
        stopMotion()
        dragRebuild.stop()
        editorSync.stop()
        zoomRebuild.stop()
        editors.dispose()
    }

    private companion object {
        /** The least time between the tree layouts a resize drag triggers. */
        const val DRAG_REBUILD_MS = 100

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
