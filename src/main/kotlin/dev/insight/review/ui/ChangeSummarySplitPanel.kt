package dev.insight.review.ui

import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.linkedtext.summaryTextLinks
import dev.insight.model.SummaryKind
import dev.insight.review.ReviewVocabulary
import dev.insight.review.SummaryNode
import dev.insight.ui.FirstSizeSplitter
import dev.insight.ui.accessibleAs
import dev.insight.ui.firstFocus
import dev.insight.ui.installContextKeys
import dev.insight.ui.itemAnnouncement
import dev.insight.ui.keyboardReachable
import dev.insight.ui.paintFocusRing
import dev.insight.ui.pixelBorder
import dev.insight.ui.showFocusRing
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.AbstractAction
import javax.swing.AbstractButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JToggleButton
import javax.swing.KeyStroke
import javax.swing.ScrollPaneConstants
import javax.swing.Scrollable
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.ViewportLayout
import javax.swing.text.JTextComponent
import kotlin.math.roundToInt

/**
 * The summary tree split in two aligned columns: a foldable file tree on the left and, on the right, each visible entry's
 * summary beside its tree row, optionally wrapping to the viewport width. A resizable divider separates horizontally
 * scrolling panels, with a shared vertical scroll position. Hovering either side highlights both halves of the row;
 * folding a folder hides the rows, and so the summaries, beneath it.
 */
internal class ChangeSummarySplitPanel(
    private val card: SummariesCard,
    private val state: ChangeSummariesViewState,
    private val zoom: Double,
    private val actions: ChangeSummaryActions,
    private val vocabulary: ReviewVocabulary = ReviewVocabulary.DIFF,
    private val project: Project? = null,
    private val extension: CanvasExtension?,
) {
    constructor(
        card: SummariesCard,
        state: ChangeSummariesViewState,
        zoom: Double,
        actions: ChangeSummaryActions,
        vocabulary: ReviewVocabulary = ReviewVocabulary.DIFF,
        project: Project? = null,
    ) : this(card, state, zoom, actions, vocabulary, project, extension = null)

    private val summaries = card.summaries
    private val wordWeights = SummaryWordWeights(summaries)
    private val tree = summaries.tree

    private fun scaled(n: Int) = zoomScaled(n, zoom)

    private fun font(base: Font) = base.zoomed(1.08 * zoom)

    private val help get() = UIUtil.getContextHelpForeground()
    private val trace = state.resultTrace
    private val matches = trace?.related.orEmpty().associateBy { it.identity }
    private val best = trace?.best?.identity

    private class RowEntry(
        val node: SummaryNode,
        val left: SplitRow,
        val right: SplitRow,
        val branch: Boolean,
        val open: Boolean,
        val parentIndex: Int?,
        val activate: () -> Unit,
        val navigate: (() -> Unit)?,
        val summaryClick: (() -> Unit)?,
    )

    private val pairs = mutableListOf<Pair<SplitRow, SplitRow>>()
    private val rowEntries = mutableListOf<RowEntry>()
    private var focusedIndex = -1
    private var summaryScrollPane: JScrollPane? = null
    private val treeRows = SplitColumn("summary-split-tree")
    private val summaryRows = SplitColumn("summary-split-summaries", state.softWrap)

    /** Each summary shares its full height with the corresponding tree row. */
    val summariesColumn: JComponent get() = summaryRows

    init {
        state.update(tree)
        when {
            summaries.total == 0 -> message(vocabulary.noFiles)
            !state.shows(tree.root, summaries) -> message(state.emptyFilterMessage())
            else -> addNode(tree.root, 0, null)
        }
        treeRows.rows += pairs.map { it.first }
        summaryRows.rows += pairs.map { it.second }
        pairs.forEach { (left, right) ->
            treeRows.add(left.apply { trackHover() })
            summaryRows.add(right.apply { trackHover() })
        }
        focusedIndex =
            listOfNotNull(state.cursor, state.selected)
                .firstNotNullOfOrNull { key -> rowEntries.indexOfFirst { it.node.identity == key }.takeIf { it >= 0 } } ?: -1
        treeRows.firstFocus { treeRows.takeIf { rowEntries.isNotEmpty() } }
        installTreeKeyboardSupport()
    }

    /** Both horizontal bars reserve the same height, keeping the two vertical viewports exactly aligned. */
    fun withTree(
        summaryScroll: JScrollPane,
        width: Int,
        treeWidth: Int?,
        treeScrollX: Int,
        rememberTreeWidth: (Int) -> Unit,
        rememberTreeScrollX: (Int) -> Unit,
    ): FirstSizeSplitter {
        summaryScrollPane = summaryScroll
        summaryScroll.name = "summary-split-summary-scroll"
        summaryScroll.horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_ALWAYS
        summaryScroll.minimumSize = Dimension(scaled(180), 0)
        val treeScroll =
            JBScrollPane(treeRows).apply {
                name = "summary-split-tree-scroll"
                border = JBUI.Borders.customLineRight(JBColor.border())
                isOpaque = false
                viewport.isOpaque = false
                horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_ALWAYS
                verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER
                // IntelliJ's viewport fits the view to its height when the vertical bar is hidden, clipping the lower rows.
                // The standard layout keeps the tree at its full height, so it can follow the summaries to the bottom.
                viewport.layout = ViewportLayout()
                horizontalScrollBar.unitIncrement = scaled(16)
                verticalScrollBar.unitIncrement = summaryScroll.verticalScrollBar.unitIncrement
                minimumSize = Dimension(scaled(120), 0)
                horizontalScrollBar.addAdjustmentListener { rememberTreeScrollX(it.value) }
                // A hidden vertical bar makes Swing send ordinary wheel events sideways. Forward them to the summaries.
                isWheelScrollingEnabled = false
                addMouseWheelListener { event ->
                    if (event.isShiftDown) {
                        val increment =
                            if (event.scrollType == MouseWheelEvent.WHEEL_BLOCK_SCROLL) {
                                horizontalScrollBar.blockIncrement
                            } else {
                                horizontalScrollBar.unitIncrement * event.scrollAmount
                            }
                        horizontalScrollBar.value += (event.preciseWheelRotation * increment).roundToInt()
                    } else {
                        summaryScroll.dispatchEvent(SwingUtilities.convertMouseEvent(this, event, summaryScroll))
                    }
                    event.consume()
                }
            }
        if (state.softWrap) {
            var wrapWidth = 0

            fun resizeRows() {
                val available = summaryScroll.viewport.extentSize.width
                if (available <= 0 || available == wrapWidth) return
                wrapWidth = available
                pairs.forEach { (_, right) ->
                    val insets = right.insets
                    right.components.filterIsInstance<WrappedSummaryText>().forEach {
                        it.wrapAt(available - insets.left - insets.right)
                    }
                }
                // Both preferred heights derive from the same pairs, including the newly wrapped text.
                treeRows.revalidate()
                summaryRows.revalidate()
                summaryScroll.parent?.revalidate()
                treeRows.repaint()
                summaryRows.repaint()
            }
            summaryScroll.viewport.addChangeListener { resizeRows() }
            resizeRows()
        }
        // The summaries own vertical scrolling. Swing can reset a hidden scrollbar during layout, so the tree follows
        // the summary viewport even when its own layout changes. Horizontal positions remain independent.
        var synchronizing = false

        fun synchronize(
            source: JScrollPane,
            target: JScrollPane,
        ) {
            if (synchronizing || source.viewport.viewPosition.y == target.viewport.viewPosition.y) return
            synchronizing = true
            try {
                target.viewport.viewPosition = Point(target.viewport.viewPosition.x, source.viewport.viewPosition.y)
            } finally {
                synchronizing = false
            }
        }
        summaryScroll.viewport.addChangeListener { synchronize(summaryScroll, treeScroll) }
        treeScroll.viewport.addChangeListener { synchronize(summaryScroll, treeScroll) }
        SwingUtilities.invokeLater { treeScroll.horizontalScrollBar.value = treeScrollX }
        val dividerSize = scaled(5)
        val initialTreeWidth =
            (treeWidth ?: minOf(treeRows.preferredSize.width, (width * 0.3).roundToInt()))
                .coerceIn(scaled(120), (width - scaled(180) - dividerSize).coerceAtLeast(scaled(120)))
        return object : FirstSizeSplitter(
            treeScroll,
            summaryScroll,
            initialTreeWidth,
            onFirstSizeChanged = { if (it > 0) rememberTreeWidth(it) },
        ) {
            override fun getPreferredSize(): Dimension = Dimension(width, summaryScroll.preferredSize.height)
        }.apply {
            name = "summary-split-panels"
            border = null
            isOpaque = false
            this.dividerWidth = dividerSize
        }
    }

    private fun addNode(
        node: SummaryNode,
        depth: Int,
        parentIndex: Int?,
    ) {
        val currentIndex = rowEntries.size
        pairs += row(node, depth, parentIndex)
        if (!isFolderBranch(node) || !state.isOpen(node, summaries)) return
        val children = tree.shownChildren(node).filter { state.shows(it, summaries) }
        for (child in children) addNode(child, depth + 1, currentIndex)
    }

    private fun row(
        node: SummaryNode,
        depth: Int,
        parentIndex: Int?,
    ): Pair<SplitRow, SplitRow> {
        val branch = isFolderBranch(node)
        val isDirectory = node.kind == SummaryKind.DIRECTORY
        val open = branch && state.isOpen(node, summaries)
        val activate = { if (branch) actions.toggle(node.identity) else actions.select(node.identity) }
        val match = matches[node.identity]
        val mark =
            when {
                match == null -> null
                match.identity == best -> TraceStyle.BEST_MATCH
                else -> TraceStyle.RELATED
            }
        val selected = node.identity == state.selected
        val navigate = if (node.file != null) ({ actions.openNode(node) }) else actions.directoryAction(node)
        val clickDelay = (Toolkit.getDefaultToolkit().getDesktopProperty("awt.multiClickInterval") as? Int) ?: 500
        val activateLater = Timer(clickDelay) { activate() }.apply { isRepeats = false }
        val left =
            SplitRow("summary-tree:${node.identity}", selected, mark).apply {
                border = pixelBorder(scaled(ROW_PAD_Y), scaled(4) + depth * scaled(INDENT), scaled(ROW_PAD_Y), scaled(6))
                toolTipText =
                    "${node.location} · Level ${tree.shownDepth(node.id) + 1}" + (match?.let { " · " + matchLabel(it, trace!!) } ?: "")
                add(
                    JLabel(
                        if (!branch) {
                            ""
                        } else if (open) {
                            "▾"
                        } else {
                            "▸"
                        },
                    ).apply {
                        font = font(JBFont.label())
                        foreground = help
                        preferredSize = Dimension(scaled(TOGGLE), preferredSize.height)
                        if (branch) {
                            name = "toggle:${node.identity}"
                            toolTipText = if (open) "Fold" else "Unfold"
                            addMouseListener(
                                object : MouseAdapter() {
                                    override fun mouseClicked(e: MouseEvent) {
                                        if (SwingUtilities.isLeftMouseButton(e) && e.clickCount == 1) {
                                            activateLater.stop()
                                            activate()
                                        }
                                    }
                                },
                            )
                        }
                    },
                    BorderLayout.WEST,
                )
                add(
                    JLabel(summaryNodeTitle(node, tree), summaryNodeIcon(node), JLabel.LEADING).apply {
                        name = "summary-name:${node.identity}"
                        font = font(if (branch) JBFont.label().asBold() else JBFont.label())
                        iconTextGap = scaled(4)
                        border = pixelBorder(0, 0, 0, scaled(12))
                    },
                    BorderLayout.CENTER,
                )
                val badge =
                    match?.let {
                        val label = if (node.identity == best) "● Best match" else "● Related"
                        JLabel("$label · ${levelsBelow(it)}").apply {
                            name = "match:${node.identity}"
                            font = font(JBFont.small())
                            foreground = TraceStyle.MATCH_TEXT
                            border = pixelBorder(0, 0, 0, scaled(6))
                            installTraceDecorationReset(this) {
                                preferredSize = preferredSize
                                text = ""
                                name = null
                            }
                        }
                    }
                val summaryToggle =
                    if (isDirectory && !state.showDirectorySummaries) {
                        directorySummaryToggle(node.identity, node.identity in state.shownDirectorySummaries)
                    } else {
                        null
                    }
                // A bare checkbox keeps the column narrow; its tooltip says what it marks.
                val review =
                    actions.review?.control(node, font(JBFont.small()))?.apply {
                        (this as? AbstractButton)?.text = null
                        accessibleContext?.accessibleName = "Reviewed"
                    }
                if (badge != null || summaryToggle != null || review != null) {
                    add(
                        JPanel(FlowLayout(FlowLayout.RIGHT, scaled(4), 0)).apply {
                            isOpaque = false
                            badge?.let { add(it) }
                            summaryToggle?.let { add(it) }
                            review?.let { add(it) }
                        },
                        BorderLayout.EAST,
                    )
                }
                componentPopupMenu = menu(node)
                descendants(this).filterIsInstance<JComponent>().filter { it !== this }.forEach { it.inheritsPopupMenu = true }
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                onClick { clicks ->
                    activateLater.stop()
                    if (clicks == 2) {
                        navigate?.invoke()
                    } else if (clicks == 1) {
                        activateLater.start()
                    }
                }
                addHierarchyListener { if (!isShowing) activateLater.stop() }
                if (state.softWrap) alignTop()
            }
        val repeated = open && tree.holdsOnlyFile(node.id) && state.shows(tree.shownChildren(node).single(), summaries)
        val showSummary =
            when {
                !isDirectory -> !repeated
                state.showDirectorySummaries -> !repeated
                else -> node.identity in state.shownDirectorySummaries
            }
        val summary = summaries.text(node.id)
        val read =
            Timer(clickDelay) {
                if (summary != null) {
                    SummaryTextDialog(
                        summaryRows,
                        node,
                        summary,
                        font(JBFont.label()).forSummaryText(),
                        state,
                        actions,
                        tree,
                        { menu(node) },
                        project,
                        directoryDiffs = { owner -> extension?.summaryDirectoryDiffs(card, node, zoom, actions, owner) },
                    ).show()
                }
            }.apply { isRepeats = false }

        fun summaryClick(clicks: Int) {
            read.stop()
            when (clicks) {
                1 -> if (showSummary && summary != null) read.start()
                2 -> navigate?.invoke()
            }
        }
        // Replace each break with one character so tracing and review offsets still refer to the original prose.
        val text: JComponent =
            if (!showSummary) {
                JLabel(" ").apply { font = font(JBFont.label()).forSummaryText() }
            } else if (summary != null) {
                WrappedSummaryText(
                    summary
                        .replace('\n', ' ')
                        .replace('\r', ' ')
                        .replace('\u2028', ' ')
                        .replace('\u2029', ' '),
                    null,
                    font(JBFont.label().asPlain()).forSummaryText(),
                    if (state.tagsCloud) wordWeights[node.id] else emptyMap(),
                    breakLongWords = state.softWrap,
                ).also { area ->
                    // Links come before the entry menu, which a linked summary shows within its link menu.
                    actions.installTextLinks(area, node, area.text)
                    if (!state.traced(node)) installSummaryEntryMenu(area) { menu(node) }
                    actions.review?.decorate(area, node)
                    if (state.traced(node)) {
                        installWordTracing(
                            area,
                            node.identity,
                            summary,
                            state,
                            actions.trace,
                            actions.searchSelection,
                            actions.searchTab.takeIf { branch },
                            actions.follow,
                            click = { summaryClick(it.clickCount) },
                            entryMenu = { menu(node) },
                        )
                    }
                }
            } else {
                actions.fillLink(node, font(JBFont.small())) ?: JLabel(if (card.running) "summarizing…" else "no summary yet").apply {
                    font = font(JBFont.label()).let { it.deriveFont(it.style or Font.ITALIC) }
                    foreground = help
                }
            }
        val right =
            SplitRow("summary:${node.identity}", selected, mark).apply {
                layout = GridBagLayout()
                border = pixelBorder(scaled(ROW_PAD_Y), scaled(8), scaled(ROW_PAD_Y), scaled(12))
                add(
                    text,
                    GridBagConstraints().apply {
                        anchor = GridBagConstraints.NORTHWEST
                        weightx = 1.0
                        weighty = 1.0
                        if (state.softWrap) fill = GridBagConstraints.HORIZONTAL
                    },
                )
                componentPopupMenu = menu(node)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                // A linked or traced summary shows the row's items within its own menu.
                text.inheritsPopupMenu = text !is JTextComponent || summaryTextLinks(text) == null
                onClick(
                    listOf(text).filter { it !is ActionLink && (!showSummary || summary == null || !state.traced(node)) },
                    ::summaryClick,
                )
                addHierarchyListener { if (!isShowing) read.stop() }
            }
        left.partner = right
        right.partner = left
        rowEntries +=
            RowEntry(
                node = node,
                left = left,
                right = right,
                branch = branch,
                open = open,
                parentIndex = parentIndex,
                activate = activate,
                navigate = navigate,
                summaryClick = if (showSummary && summary != null) ({ summaryClick(1) }) else null,
            )
        return left to right
    }

    private fun installTreeKeyboardSupport() {
        treeRows.isFocusable = true
        treeRows.accessibleAs("Summary files", "Summary file tree")
        treeRows.addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) {
                    if (focusedIndex !in rowEntries.indices && rowEntries.isNotEmpty()) {
                        moveFocus(0, reveal = false)
                    } else {
                        repaintFocusedRow()
                    }
                }

                override fun focusLost(e: FocusEvent) = repaintFocusedRow()
            },
        )

        fun bind(
            key: Int,
            id: String,
            action: () -> Unit,
        ) {
            treeRows.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), id)
            treeRows.actionMap.put(
                id,
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent) = action()
                },
            )
        }

        fun pageRows(): Int {
            val viewportHeight = summaryScrollPane?.viewport?.extentSize?.height ?: return 10
            val avgRow = (treeRows.height / rowEntries.size.coerceAtLeast(1)).coerceAtLeast(scaled(24))
            return (viewportHeight / avgRow).coerceAtLeast(1)
        }
        bind(KeyEvent.VK_UP, "split-up") { moveFocus(focusedIndex - 1) }
        bind(KeyEvent.VK_KP_UP, "split-kp-up") { moveFocus(focusedIndex - 1) }
        bind(KeyEvent.VK_DOWN, "split-down") { moveFocus(focusedIndex + 1) }
        bind(KeyEvent.VK_KP_DOWN, "split-kp-down") { moveFocus(focusedIndex + 1) }
        bind(KeyEvent.VK_PAGE_UP, "split-page-up") { moveFocus(focusedIndex - pageRows()) }
        bind(KeyEvent.VK_PAGE_DOWN, "split-page-down") { moveFocus(focusedIndex + pageRows()) }
        bind(KeyEvent.VK_HOME, "split-home") { moveFocus(0) }
        bind(KeyEvent.VK_END, "split-end") { moveFocus(rowEntries.lastIndex) }
        bind(KeyEvent.VK_LEFT, "split-left") { stepLeft() }
        bind(KeyEvent.VK_KP_LEFT, "split-kp-left") { stepLeft() }
        bind(KeyEvent.VK_RIGHT, "split-right") { stepRight() }
        bind(KeyEvent.VK_KP_RIGHT, "split-kp-right") { stepRight() }
        bind(KeyEvent.VK_SPACE, "split-space") {
            val entry = rowEntries.getOrNull(focusedIndex) ?: return@bind
            if (entry.branch) entry.activate() else (entry.summaryClick ?: entry.activate)()
        }
        bind(KeyEvent.VK_ENTER, "split-enter") {
            val entry = rowEntries.getOrNull(focusedIndex) ?: return@bind
            (entry.navigate ?: entry.activate)()
        }
        installContextKeys(
            treeRows,
            focusedBounds = { rowEntries.getOrNull(focusedIndex)?.left?.bounds },
            showMenu = { at ->
                val entry = rowEntries.getOrNull(focusedIndex) ?: return@installContextKeys
                val point = at.getPoint(treeRows)
                menu(entry.node).show(treeRows, point.x, point.y)
            },
            showPicker = { at ->
                val entry = rowEntries.getOrNull(focusedIndex) ?: return@installContextKeys
                menu(entry.node).pickContext(treeRows, at)
            },
        )
    }

    private fun stepLeft() {
        val entry = rowEntries.getOrNull(focusedIndex) ?: return
        if (entry.branch && entry.open) {
            entry.activate()
        } else {
            entry.parentIndex?.let { moveFocus(it) }
        }
    }

    private fun stepRight() {
        val entry = rowEntries.getOrNull(focusedIndex) ?: return
        if (entry.branch && !entry.open) {
            entry.activate()
        } else if (rowEntries.getOrNull(focusedIndex + 1)?.parentIndex == focusedIndex) {
            moveFocus(focusedIndex + 1)
        }
    }

    private fun moveFocus(
        index: Int,
        reveal: Boolean = true,
    ) {
        if (rowEntries.isEmpty()) return
        val next = index.coerceIn(0, rowEntries.lastIndex)
        val previous = focusedIndex
        focusedIndex = next
        rowEntries.getOrNull(previous)?.let {
            it.left.repaint()
            it.right.repaint()
        }
        val entry = rowEntries[next]
        state.cursor = entry.node.identity
        entry.left.repaint()
        entry.right.repaint()
        treeRows.accessibleContext.accessibleDescription =
            itemAnnouncement("Summary file tree", summaryNodeTitle(entry.node, tree), next, rowEntries.size)
        if (reveal) {
            val scroll = summaryScrollPane ?: SwingUtilities.getAncestorOfClass(JScrollPane::class.java, summaryRows) as? JScrollPane
            val bounds = entry.right.bounds
            if (scroll != null && bounds.height > 0) {
                summaryRows.scrollRectToVisible(Rectangle(scroll.viewport.viewPosition.x, bounds.y, 1, bounds.height))
            } else {
                entry.left.scrollRectToVisible(Rectangle(0, 0, entry.left.width.coerceAtLeast(1), entry.left.height.coerceAtLeast(1)))
            }
        }
    }

    private fun repaintFocusedRow() {
        rowEntries.getOrNull(focusedIndex)?.let {
            it.left.repaint()
            it.right.repaint()
        }
    }

    private fun directorySummaryToggle(
        identity: String,
        active: Boolean,
    ): JToggleButton =
        object : JToggleButton("S", active) {
            private var hovered = false

            init {
                name = "summary-dir-toggle:$identity"
                toolTipText = if (active) "Hide directory summary" else "Show directory summary"
                accessibleAs(toolTipText)
                font = font(if (active) JBFont.small().asBold() else JBFont.small())
                keyboardReachable()
                showFocusRing()
                isOpaque = false
                isContentAreaFilled = false
                isBorderPainted = false
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                val size = maxOf(scaled(18), getFontMetrics(font).height + scaled(2))
                preferredSize = Dimension(size, size)
                minimumSize = preferredSize
                maximumSize = preferredSize
                addMouseListener(
                    object : MouseAdapter() {
                        override fun mouseEntered(e: MouseEvent) {
                            hovered = true
                            repaint()
                        }

                        override fun mouseExited(e: MouseEvent) {
                            hovered = false
                            repaint()
                        }
                    },
                )
                addActionListener {
                    state.toggleDirectorySummary(identity)
                    actions.refresh()
                }
            }

            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                try {
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
                    val arc = scaled(5).toDouble()
                    val rect = RoundRectangle2D.Double(0.5, 0.5, width - 1.0, height - 1.0, arc, arc)
                    val accent = JBUI.CurrentTheme.Focus.focusColor()
                    val bright = JBColor.isBright()
                    val border = JBColor.border()
                    val (fill, stroke, textColor) =
                        when {
                            isSelected ->
                                Triple(
                                    Color(accent.red, accent.green, accent.blue, if (bright) 34 else 52),
                                    Color(accent.red, accent.green, accent.blue, 130),
                                    UIUtil.getLabelForeground(),
                                )
                            hovered ->
                                Triple(
                                    JBUI.CurrentTheme.ActionButton.hoverBackground(),
                                    Color(border.red, border.green, border.blue, 160),
                                    UIUtil.getLabelForeground(),
                                )
                            else ->
                                Triple(
                                    null,
                                    Color(border.red, border.green, border.blue, 95),
                                    UIUtil.getContextHelpForeground(),
                                )
                        }
                    fill?.let {
                        g2.color = it
                        g2.fill(rect)
                    }
                    g2.stroke = BasicStroke(1f)
                    g2.color = stroke
                    g2.draw(rect)
                    g2.font = font
                    g2.color = textColor
                    val fm = g2.fontMetrics
                    val x = (width - fm.stringWidth(text)) / 2
                    val y = (height - fm.height) / 2 + fm.ascent
                    g2.drawString(text, x, y)
                } finally {
                    g2.dispose()
                }
            }
        }

    /** Entry actions are available from either half of the row. */
    private fun menu(node: SummaryNode): JPopupMenu =
        summaryEntryMenu(
            node,
            card,
            state,
            actions,
            vocabulary,
            "summary-split-action",
            canFold = isFolderBranch(node),
        )

    private fun message(
        text: String,
        name: String = "no-matches",
    ) {
        val left =
            SplitRow(name, false, null).apply {
                border = pixelBorder(scaled(ROW_PAD_Y), scaled(4), scaled(ROW_PAD_Y), scaled(6))
                add(
                    JLabel(text).apply {
                        font = font(JBFont.label()).let { it.deriveFont(it.style or Font.ITALIC) }
                        foreground = help
                    },
                )
            }
        pairs += left to SplitRow("$name:summary", false, null)
    }

    /** Hovering either half of a row, or anything inside it, highlights both halves. */
    private inner class SplitRow(
        name: String,
        private val selected: Boolean,
        private var mark: Color?,
    ) : JPanel(BorderLayout()) {
        var partner: SplitRow? = null
        private var hovered = false

        init {
            this.name = name
            paintBackground()
            if (mark != null) {
                installTraceDecorationReset(this) {
                    mark = null
                    paintBackground()
                }
            }
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            if (treeRows.hasFocus() && rowEntries.getOrNull(focusedIndex)?.let { it.left === this || it.right === this } == true) {
                paintFocusRing(g, this, 4)
            }
        }

        /** Keep the filename, fold control and review marker beside the summary's first line. */
        fun alignTop() {
            val layout = layout as BorderLayout
            val entries = components.map { it to layout.getConstraints(it) }
            removeAll()
            add(
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    inheritsPopupMenu = true
                    entries.forEach { (component, position) -> add(component, position) }
                },
                BorderLayout.NORTH,
            )
        }

        fun hover(on: Boolean) {
            if (hovered == on) return
            hovered = on
            paintBackground()
            partner?.hover(on)
        }

        private fun paintBackground() {
            val color =
                when {
                    hovered ->
                        JBUI.CurrentTheme.List.Hover
                            .background(true)
                    mark != null -> mark
                    selected -> UIUtil.getListSelectionBackground(false)
                    else -> null
                }
            isOpaque = color != null
            color?.let { background = it }
            repaint()
        }

        /** Clicks on the row itself, its labels and [also]; traced summary text handles its own clicks. */
        fun onClick(
            also: List<Component> = emptyList(),
            handle: (Int) -> Unit,
        ) {
            val click =
                object : MouseAdapter() {
                    override fun mousePressed(e: MouseEvent) {
                        if (!SwingUtilities.isLeftMouseButton(e)) return
                        val index = rowEntries.indexOfFirst { it.left === this@SplitRow || it.right === this@SplitRow }
                        moveFocus(index, reveal = false)
                        // Not away from summary text, which takes focus itself so it can be selected and copied.
                        if (e.component !is JTextComponent) treeRows.requestFocusInWindow()
                    }

                    override fun mouseClicked(e: MouseEvent) {
                        if (SwingUtilities.isLeftMouseButton(e)) handle(e.clickCount)
                    }
                }
            (listOf(this) + components.filterIsInstance<JLabel>().filter { it.name?.startsWith("toggle:") != true } + also)
                .distinct()
                .forEach { it.addMouseListener(click) }
        }

        /** Called once the row is complete. */
        fun trackHover() {
            // Children receive their own mouse events, so each of them reports hover for the whole row.
            val tracker =
                object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) = hover(true)

                    override fun mouseExited(e: MouseEvent) {
                        if (!isShowing || !contains(SwingUtilities.convertPoint(e.component, e.point, this@SplitRow))) hover(false)
                    }
                }
            descendants(this).forEach { it.addMouseListener(tracker) }
        }
    }

    /** Rows stacked at their shared heights and stretched to the column's width, so both columns line up exactly. */
    private inner class SplitColumn(
        name: String,
        private val wrap: Boolean = false,
    ) : JPanel(null),
        Scrollable {
        val rows = mutableListOf<JComponent>()

        init {
            this.name = name
            isOpaque = false
        }

        override fun getPreferredSize(): Dimension {
            val insets = insets
            val gaps = (pairs.size - 1).coerceAtLeast(0) * scaled(ROW_GAP)
            return Dimension(
                (rows.maxOfOrNull { it.preferredSize.width } ?: 0) + insets.left + insets.right,
                pairs.sumOf { (left, right) -> maxOf(left.preferredSize.height, right.preferredSize.height) } + gaps + insets.top +
                    insets.bottom,
            )
        }

        override fun doLayout() {
            val insets = insets
            val gap = scaled(ROW_GAP)
            var y = insets.top
            val width = maxOf(width - insets.left - insets.right, 0)
            for ((index, row) in rows.withIndex()) {
                val (left, right) = pairs[index]
                val height = maxOf(left.preferredSize.height, right.preferredSize.height)
                row.setBounds(insets.left, y, width, height)
                y += height + gap
            }
        }

        override fun getScrollableTracksViewportWidth(): Boolean = wrap

        override fun getScrollableTracksViewportHeight(): Boolean = false

        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

        override fun getScrollableUnitIncrement(
            visibleRect: Rectangle,
            orientation: Int,
            direction: Int,
        ): Int = scaled(16)

        override fun getScrollableBlockIncrement(
            visibleRect: Rectangle,
            orientation: Int,
            direction: Int,
        ): Int = if (orientation == SwingUtilities.VERTICAL) visibleRect.height else visibleRect.width
    }

    companion object {
        const val INDENT = 16
        const val TOGGLE = 14
        const val ROW_PAD_Y = 6
        const val ROW_GAP = 6

        private fun descendants(root: Container): List<Component> =
            listOf<Component>(root) + root.components.flatMap { if (it is Container) descendants(it) else listOf(it) }
    }
}
