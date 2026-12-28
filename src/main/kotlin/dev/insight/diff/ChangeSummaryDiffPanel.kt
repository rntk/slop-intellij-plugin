package dev.insight.diff

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.util.Disposer
import com.intellij.ui.InplaceButton
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.prepareContextPicker
import dev.insight.context.reviewDiffPick
import dev.insight.model.ReviewFile
import dev.insight.model.SummaryKind
import dev.insight.review.ReviewVocabulary
import dev.insight.review.SummaryNode
import dev.insight.review.WallLine
import dev.insight.review.ui.ChangeSummariesViewState
import dev.insight.review.ui.ChangeSummaryActions
import dev.insight.review.ui.SummariesCard
import dev.insight.review.ui.SummaryDiffView
import dev.insight.review.ui.SummaryLead
import dev.insight.review.ui.SummarySection
import dev.insight.review.ui.forSummaryText
import dev.insight.review.ui.summaryEntryMenu
import dev.insight.review.ui.summaryNodeIcon
import dev.insight.review.ui.summaryNodeTitle
import dev.insight.review.wall.wallPinsSummary
import dev.insight.ui.FirstSizeSplitter
import dev.insight.ui.firstFocus
import dev.insight.ui.useCtrlTabTraversal
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BorderLayout
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.KeyboardFocusManager
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.AbstractButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollBar
import javax.swing.JScrollPane
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.SwingUtilities

/** A summary tree beside full-height unified diff blocks: one for a selected file, or each matching file of a selected directory in turn. */
internal class ChangeSummaryDiffPanel(
    private val card: SummariesCard,
    private val state: ChangeSummariesViewState,
    private val zoom: Double,
    private val actions: ChangeSummaryActions,
    private val project: Project? = null,
    private val openDiff: ((ReviewFile, WallLine?) -> Unit)? = null,
    private val directory: SummaryNode?,
) : SummaryDiffView {
    constructor(
        card: SummariesCard,
        state: ChangeSummariesViewState,
        zoom: Double,
        actions: ChangeSummaryActions,
        project: Project? = null,
        openDiff: ((ReviewFile, WallLine?) -> Unit)? = null,
    ) : this(card, state, zoom, actions, project, openDiff, directory = null)

    private val tree = card.summaries.tree

    private fun scaled(value: Int) = zoomScaled(value, zoom)

    private data class DiffBlockEntry(
        val node: SummaryNode,
        val anchor: JComponent,
        val view: SummaryDiffBlockView,
        /** Whether [anchor] is the file header, which sticks to the top while its diff scrolls under it. */
        val hasHeader: Boolean = false,
        val titleHeader: JComponent? = null,
        val summaryBand: JComponent? = null,
    )

    private data class FileHeaderParts(
        val panel: JComponent,
        val title: JComponent?,
        val summary: JComponent?,
    )

    private val visible = linkedMapOf<Int, SummaryNode>()
    private val treeRows =
        JPanel(VerticalLayout(0)).apply {
            name = "summary-diff-tree"
            background = UIUtil.getListBackground()
            isFocusable = true
            firstFocus { this }
            accessibleContext.accessibleName = "Diff files"
            useCtrlTabTraversal()
        }
    private val heading =
        JPanel(BorderLayout()).apply {
            name = "summary-diff-heading"
            background = UIUtil.getListBackground()
        }
    private val content =
        JPanel(BorderLayout()).apply {
            name = "summary-diff-content"
            background = UIUtil.getListBackground()
            if (directory == null) add(heading, BorderLayout.NORTH)
        }

    private val highlights = DiffBlockHighlights(project).also { Disposer.register(this, it) }
    private val blocks = linkedMapOf<String, SummaryDiffBlockView>()
    internal val viewers: List<SummaryDiffBlockView> get() = blocks.values.toList()
    internal var isDisposed = false
        private set
    private var shown: List<ReviewFile>? = null
    private var blockEntries: List<DiffBlockEntry> = emptyList()
    private var activeBlockIndex: Int = 0
    internal val currentBlockIndex: Int get() = activeBlockIndex
    private var diffScrollPane: JBScrollPane? = null
    private var diffListPanel: JPanel? = null
    private var displayedNodes: List<SummaryNode> = emptyList()
    private val rowComponents = linkedMapOf<String, JComponent>()

    /** File summaries above their diffs wrap to the viewport; the sticky directory summary wraps to the content width. */
    private val blockProses = mutableListOf<SummaryDiffProse>()
    private val headingProses = mutableListOf<SummaryDiffProse>()
    private val stickyProses = mutableListOf<SummaryDiffProse>()
    private var stickyLayers: StickyLayers? = null
    private var stickyIndex = -1
    private var stickyClampedSummary = false
    private var positionLabel: JLabel? = null

    init {
        if (directory == null) installTreeKeyboardSupport()
        content.addComponentListener(
            object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) = rewrap()
            },
        )

        fun collect(node: SummaryNode) {
            if (node.kind == SummaryKind.CHUNK || (directory == null && !state.shows(node, card.summaries))) return
            visible[node.id] = node
            if (node.file == null) tree.shownChildren(node).forEach(::collect)
        }
        collect(directory ?: tree.root)
        if (directory != null) {
            showFiles(fileNodes(directory))
        } else {
            val initial =
                visible.values.firstOrNull { it.identity == state.selected }
                    ?: visible.values.firstOrNull { it.file is ReviewFile }
            if (initial != null) {
                select(initial)
            } else {
                val emptyMessage =
                    if (state.showOnlyUnviewed && state.fuzzy.isBlank() && state.crumbs.isEmpty()) {
                        "No unviewed files."
                    } else {
                        "No matching file diffs"
                    }
                content.add(JLabel(emptyMessage, SwingConstants.CENTER), BorderLayout.CENTER)
                rebuildTree()
            }
        }
    }

    /** The matching file nodes under [node] in tree order. */
    private fun fileNodes(node: SummaryNode): List<SummaryNode> {
        if (node.id !in visible) return emptyList()
        if (node.file is ReviewFile) return listOf(node)
        return tree.shownChildren(node).flatMap(::fileNodes)
    }

    private fun select(node: SummaryNode) {
        state.selected = node.identity
        // A directory, or All changes at the root, shows each matching file's diff one after another.
        val nodes = fileNodes(node)
        showFiles(nodes)
        updateHeading(node, nodes)
        rebuildTree()
        content.revalidate()
        content.repaint()
    }

    /** The file stack for a reader that supplies its own directory header. */
    internal fun directoryDiffs(): JComponent? = content.takeIf { directory != null && blockEntries.isNotEmpty() }

    private fun showFiles(nodes: List<SummaryNode>) {
        val files = nodes.map { it.file as ReviewFile }
        if (files != shown) {
            shown = files
            activeBlockIndex = 0
            stickyIndex = -1
            stickyClampedSummary = false
            stickyLayers = null
            stickyProses.clear()
            val keep = files.map { it.path }.toSet()
            blocks.keys.filter { it !in keep }.forEach(blocks::remove)
            content.components.filter { it !== heading }.forEach(content::remove)
            if (nodes.isNotEmpty()) {
                val scroll = scrollableBlocks(nodes)
                content.add(StickyLayers(scroll), BorderLayout.CENTER)
                scroll.verticalScrollBar.value = 0
                scroll.horizontalScrollBar.value = 0
            } else {
                blockEntries = emptyList()
                blockProses.clear()
                diffScrollPane = null
                diffListPanel = null
            }
        }
    }

    private fun updateHeading(
        node: SummaryNode,
        nodes: List<SummaryNode>,
    ) {
        heading.removeAll()
        headingProses.clear()
        positionLabel = null
        if (nodes.isNotEmpty()) {
            // The heading stays above the scrolling diffs: a directory's name, its summary, and which of its files is in view.
            val entry = if (nodes.size == 1) nodes.single() else node
            val title =
                JLabel(
                    if (nodes.size == 1) entry.path else "${summaryNodeTitle(entry, tree)} · ${nodes.size} files",
                    summaryNodeIcon(entry),
                    JLabel.LEADING,
                ).apply {
                    name = "summary-diff:${entry.identity}"
                    font = JBFont.label().asBold().zoomed(zoom)
                    border = JBUI.Borders.empty(6, 8)
                    installMenu(this, entry)
                }
            val titleRow =
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(title, BorderLayout.CENTER)
                    if (nodes.size > 1) add(positionControls(), BorderLayout.EAST)
                }
            heading.add(titleRow, BorderLayout.NORTH)
            if (nodes.size > 1) directoryLead(node)?.let { heading.add(it, BorderLayout.CENTER) }
            heading.border = JBUI.Borders.customLineBottom(JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground())
            updatePosition()
        } else {
            heading.border = null
        }
    }

    private fun blockView(node: SummaryNode): SummaryDiffBlockView {
        val file = node.file as ReviewFile
        return blocks.getOrPut(file.path) {
            SummaryDiffBlockView(file, zoom, highlights::attach, onContext = {
                line,
                at,
                ->
                showBlockContext(node, file, line, at)
            }) { clickedFile, line ->
                openDiff?.invoke(clickedFile, line) ?: actions.openNode(node)
            }.apply {
                name = "summary-diff-viewer:${file.path}"
                addFocusListener(
                    object : FocusAdapter() {
                        override fun focusGained(e: FocusEvent) {
                            val idx = blockEntries.indexOfFirst { it.view === this@apply }
                            if (idx >= 0) activeBlockIndex = idx
                        }
                    },
                )
            }
        }
    }

    /** Opens the Context picker for [file]'s block at [line], carrying the summaries view's destinations, summaries and openers. */
    private fun showBlockContext(
        node: SummaryNode,
        file: ReviewFile,
        line: WallLine?,
        at: RelativePoint,
    ) {
        val project = actions.contextProject ?: project ?: return
        val data = ContextData()
        actions.reviewDestinations().takeIf { it.isNotEmpty() }?.let { data.put(ContextKeys.REVIEW_DESTINATIONS, it) }
        actions.contextSummaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
        actions.openOnCanvas?.let { open ->
            data.put(ContextKeys.OPEN_ON_CANVAS) { context -> open(node.copy(lines = context.lines ?: node.lines)) }
        }
        actions.openOnWall?.let { open -> data.put(ContextKeys.OPEN_ON_DIFFS_WALL) { _ -> open(node) } }
        val (side, number) = wallLineSide(line)
        val reviewFiles = actions.contextSources.filterIsInstance<ReviewFile>().ifEmpty { listOf(file) }
        prepareContextPicker(project, at.component, at) {
            reviewDiffPick(project, ContextOrigin.OTHER, file, number, side, reviewFiles, data)
        }
    }

    /** Full-height diff blocks in a single outer scroll pane, with a heading before each file when showing multiple files. */
    private fun scrollableBlocks(nodes: List<SummaryNode>): JBScrollPane {
        val entries = mutableListOf<DiffBlockEntry>()
        blockProses.clear()
        val list =
            object : JPanel(VerticalLayout(scaled(8))) {
                // Headings move only on layout; the file in view follows them without waiting for a scroll.
                override fun doLayout() {
                    super.doLayout()
                    updatePosition()
                    placeSticky()
                }
            }.apply {
                name = "summary-diff-files"
                background = UIUtil.getListBackground()
                border = JBUI.Borders.emptyBottom(8)
                val titled = directory != null || nodes.size > 1
                nodes.forEach { node ->
                    val view = blockView(node)
                    val header = buildFileHeader(node, titled, sticky = false)
                    entries +=
                        DiffBlockEntry(
                            node,
                            header?.panel ?: view,
                            view,
                            header != null,
                            header?.title,
                            header?.summary,
                        )
                    header?.panel?.let(::add)
                    add(view)
                }
            }
        blockEntries = entries
        diffListPanel = list
        return JBScrollPane(list).apply {
            name = "summary-diff-scroll"
            border = null
            isFocusable = true
            accessibleContext.accessibleName = "Diff content"
            useCtrlTabTraversal()
            viewport.scrollMode = JViewport.SIMPLE_SCROLL_MODE
            verticalScrollBar.unitIncrement = scaled(24)
            horizontalScrollBar.unitIncrement = scaled(24)
            diffScrollPane = this
            installDiffScrollKeyboardSupport(this)
            viewport.addChangeListener {
                updatePosition()
                placeSticky()
            }
        }
    }

    private fun rebuildTree() {
        treeRows.removeAll()
        val ordered = mutableListOf<SummaryNode>()
        rowComponents.clear()
        val treeFocused = treeRows.isFocusOwner

        fun add(
            node: SummaryNode,
            depth: Int,
        ) {
            if (node.id !in visible) return
            ordered += node
            val branch = node.file == null && node.children.isNotEmpty()
            val open = branch && state.isOpen(node, card.summaries)
            val row =
                JPanel(BorderLayout()).apply {
                    name = "summary-diff-tree:${node.identity}"
                    background =
                        if (state.selected == node.identity) UIUtil.getListSelectionBackground(treeFocused) else UIUtil.getListBackground()
                    border = JBUI.Borders.empty(6, 4 + depth * 16, 6, 8)
                    add(
                        JLabel(
                            if (branch) {
                                if (open) {
                                    "▾"
                                } else {
                                    "▸"
                                }
                            } else {
                                " "
                            },
                        ).apply {
                            name = "summary-diff-toggle:${node.identity}"
                            addMouseListener(
                                object : MouseAdapter() {
                                    override fun mouseClicked(e: MouseEvent) {
                                        if (branch && SwingUtilities.isLeftMouseButton(e)) {
                                            treeRows.requestFocusInWindow()
                                            state.toggle(node.identity)
                                            rebuildTree()
                                        }
                                    }
                                },
                            )
                        },
                        BorderLayout.WEST,
                    )
                    val label =
                        JLabel(summaryNodeTitle(node, tree), summaryNodeIcon(node), JLabel.LEADING).apply {
                            font = JBFont.label().zoomed(zoom)
                            toolTipText = node.location
                            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                        }
                    val navigate =
                        object : MouseAdapter() {
                            override fun mouseClicked(e: MouseEvent) {
                                if (!SwingUtilities.isLeftMouseButton(e)) return
                                treeRows.requestFocusInWindow()
                                select(node)
                            }
                        }
                    label.addMouseListener(navigate)
                    addMouseListener(navigate)
                    add(label, BorderLayout.CENTER)
                    actions.review?.control(node, JBFont.small().zoomed(zoom))?.let {
                        (it as? AbstractButton)?.text = null
                        add(it, BorderLayout.EAST)
                    }
                }
            installMenu(row, node)
            rowComponents[node.identity] = row
            treeRows.add(row)
            if (open) tree.shownChildren(node).forEach { add(it, depth + 1) }
        }
        add(tree.root, 0)
        displayedNodes = ordered
        treeRows.revalidate()
        treeRows.doLayout()
        treeRows.repaint()
    }

    /** Summary actions stay on the tree and heading; editor menus belong to the IDE. */
    private fun installMenu(
        component: JComponent,
        node: SummaryNode,
    ) {
        component.componentPopupMenu =
            summaryEntryMenu(
                node,
                card,
                state,
                actions,
                ReviewVocabulary.DIFF,
                "summary-diff-action",
                canFold = node.file == null && node.children.isNotEmpty(),
                toggle = { identity ->
                    state.toggle(identity)
                    rebuildTree()
                },
            )

        fun inherit(parent: Container) {
            parent.components.forEach { child ->
                (child as? JComponent)?.inheritsPopupMenu = true
                if (child is Container) inherit(child)
            }
        }
        inherit(component)
    }

    override fun withTree(
        width: Int,
        height: Int,
        treeWidth: Int?,
        rememberTreeWidth: (Int) -> Unit,
    ): JComponent =
        FirstSizeSplitter(
            JBScrollPane(treeRows).apply {
                name = "summary-diff-tree-scroll"
                verticalScrollBar.unitIncrement = scaled(16)
                minimumSize = Dimension(scaled(120), 0)
            },
            content,
            initialFirstSize = treeWidth ?: (width * 0.3).toInt(),
            onFirstSizeChanged = {
                if (it >
                    0
                ) {
                    rememberTreeWidth(it)
                }
            },
        ).apply {
            name = "summary-diff-panels"
            border = null
            preferredSize = Dimension(width, height)
            bindKey(
                this,
                JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT,
                KeyStroke.getKeyStroke(KeyEvent.VK_F6, 0),
                "summary-diff-switch-pane",
            ) {
                val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                if (owner != null && SwingUtilities.isDescendingFrom(owner, treeRows)) {
                    focusDiffPane()
                } else {
                    treeRows.requestFocusInWindow()
                }
            }
        }

    internal fun switchDiffBlock(delta: Int): Boolean {
        if (blockEntries.isEmpty()) return false
        if (blockEntries.size == 1) {
            treeRows.requestFocusInWindow()
            return true
        }
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        val focusedIndex = blockEntries.indexOfFirst { it.view === owner }
        val baseIndex = if (focusedIndex >= 0) focusedIndex else activeBlockIndex.coerceIn(0, blockEntries.lastIndex)
        revealBlock(Math.floorMod(baseIndex + delta, blockEntries.size))
        return true
    }

    /** Focuses the diff block at [index] and scrolls its heading to the top of the pane. */
    private fun revealBlock(index: Int) {
        val target = blockEntries.getOrNull(index) ?: return
        activeBlockIndex = index
        target.view.requestFocusInWindow()
        val scroll = diffScrollPane ?: return
        val list = diffListPanel ?: return
        val bar = scroll.verticalScrollBar
        val max = (bar.maximum - bar.visibleAmount).coerceAtLeast(bar.minimum)
        bar.value = anchorY(target, list).coerceIn(bar.minimum, max)
        updatePosition()
    }

    private fun anchorY(
        entry: DiffBlockEntry,
        list: JPanel,
    ): Int = if (entry.anchor.parent === list) entry.anchor.y else SwingUtilities.convertPoint(entry.anchor, 0, 0, list).y

    /** The block whose heading last passed the top of the pane: the file the reader is in. */
    internal fun blockInView(): Int {
        val scroll = diffScrollPane ?: return 0
        val list = diffListPanel ?: return 0
        // Until the list lays out, every heading sits at the top, which would put the reader in the last file.
        if (blockEntries.size > 1 && anchorY(blockEntries.last(), list) == 0) return 0
        val top = scroll.viewport.viewPosition.y + scaled(IN_VIEW_SLACK)
        return blockEntries.indices.lastOrNull { anchorY(blockEntries[it], list) <= top } ?: 0
    }

    private fun updatePosition() {
        val label = positionLabel ?: return
        val index = blockInView()
        val entry = blockEntries.getOrNull(index) ?: return
        val text = "${entry.node.label} · ${index + 1} of ${blockEntries.size}"
        if (label.text != text) {
            label.text = text
            label.icon = summaryNodeIcon(entry.node)
            label.toolTipText = "Showing ${entry.node.path}"
        }
    }

    /** The file in view, with buttons to step to the previous and next file of the directory. */
    private fun positionControls(): JComponent {
        fun step(
            tooltip: String,
            icon: javax.swing.Icon,
            delta: Int,
            key: String,
        ) = InplaceButton(IconButton(tooltip, icon), { revealBlock((blockInView() + delta).coerceIn(0, blockEntries.lastIndex)) }).apply {
            name = "summary-diff-$key"
            accessibleContext.accessibleName = tooltip
        }
        val label =
            JLabel("", JLabel.LEADING).apply {
                name = "summary-diff-position"
                font = JBFont.small().zoomed(zoom)
                foreground = UIUtil.getContextHelpForeground()
            }
        positionLabel = label
        return JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, scaled(4), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, 8)
            add(label)
            add(step("Previous file (Shift+Tab)", AllIcons.Actions.PreviousOccurence, -1, "previous"))
            add(step("Next file (Tab)", AllIcons.Actions.NextOccurence, 1, "next"))
        }
    }

    private fun summaryText(node: SummaryNode): String? =
        card.summaries.reading
            .text(node.id)
            ?.takeIf { it.isNotBlank() }

    private val missingSummary get() = if (card.running) "Summarizing…" else "No summary yet"

    /** A file's summary between its heading and its diff, as the Diffs wall shows it above a file's rows. */
    private fun fileSummaryBand(
        node: SummaryNode,
        sticky: Boolean,
        forceClampSummary: Boolean = false,
    ): JComponent? {
        if (!state.diffSummaries) return null
        val text = summaryText(node)
        val body: JComponent =
            if (text != null) {
                SummaryDiffProse(
                    node,
                    text,
                    FILE_SUMMARY_LINES,
                    JBFont.label().zoomed(zoom),
                    blockWrapWidth(),
                    state,
                    actions,
                    zoom,
                    if (sticky) "summary-diff-sticky" else "summary-diff",
                    ::syncProses,
                    forceClamped = forceClampSummary,
                ).also { (if (sticky) stickyProses else blockProses).add(it) }
            } else {
                actions.fillLink(node, JBFont.small().zoomed(zoom))
                    ?: JLabel(missingSummary).apply {
                        font = JBFont.label().asItalic().zoomed(zoom)
                        foreground = UIUtil.getContextHelpForeground()
                    }
            }
        return SummarySection(BorderLayout(), scaled(8), 0)
            .apply {
                name = (if (sticky) "summary-diff-sticky-summary:" else "summary-diff-summary:") + node.identity
                border = JBUI.Borders.empty(6, 10)
                add(body, BorderLayout.WEST)
                installMenu(this, node)
            }.let { band ->
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(2, 8, 4, 8)
                    add(band, BorderLayout.WEST)
                }
            }
    }

    /**
     * A file's header above its diff: its name when the pane stacks several files, then its summary when summaries are on.
     * Null when there is nothing to show. The [sticky] copy pins to the top of the pane while the diff scrolls under it.
     */
    private fun fileHeader(
        node: SummaryNode,
        titled: Boolean,
        sticky: Boolean,
        includeSummary: Boolean = true,
        forceClampSummary: Boolean = false,
    ): JComponent? = buildFileHeader(node, titled, sticky, includeSummary, forceClampSummary)?.panel

    private fun buildFileHeader(
        node: SummaryNode,
        titled: Boolean,
        sticky: Boolean,
        includeSummary: Boolean = true,
        forceClampSummary: Boolean = false,
    ): FileHeaderParts? {
        val band = if (includeSummary) fileSummaryBand(node, sticky, forceClampSummary) else null
        if (!titled && band == null) return null
        val titleLabel =
            if (titled) {
                JLabel(node.path, summaryNodeIcon(node), JLabel.LEADING).apply {
                    name = (if (sticky) "summary-diff-sticky:" else "summary-diff:") + node.identity
                    font = JBFont.label().asBold().zoomed(zoom)
                    border =
                        if (sticky) {
                            JBUI.Borders.empty(6, 8)
                        } else {
                            JBUI.Borders.compound(
                                JBUI.Borders.customLineTop(JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground()),
                                JBUI.Borders.empty(6, 8),
                            )
                        }
                }
            } else {
                null
            }
        val panel =
            JPanel(VerticalLayout(0)).apply {
                name = (if (sticky) "summary-diff-sticky-header:" else "summary-diff-header:") + node.identity
                background = UIUtil.getListBackground()
                titleLabel?.let(::add)
                band?.let(::add)
                if (sticky) border = JBUI.Borders.customLineBottom(JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground())
                installMenu(this, node)
            }
        return FileHeaderParts(panel, titleLabel, band)
    }

    /** Keeps every copy of a summary clamped or whole alike, after the reader toggled one of them. */
    private fun syncProses() {
        (blockProses + stickyProses).forEach(SummaryDiffProse::sync)
        diffListPanel?.revalidate()
        placeSticky()
        stickyLayers?.revalidate()
        stickyLayers?.repaint()
    }

    /** The scroll pane with the sticky file header floating over the top of its viewport. */
    private inner class StickyLayers(
        private val scroll: JBScrollPane,
    ) : javax.swing.JLayeredPane() {
        val slot =
            JPanel(BorderLayout()).apply {
                name = "summary-diff-sticky"
                isOpaque = false
                isVisible = false
                // The header covers the rows under it, so clicks do not fall through and the wheel still scrolls the diffs.
                addMouseListener(object : MouseAdapter() {})
                addMouseWheelListener { e -> scroll.dispatchEvent(SwingUtilities.convertMouseEvent(this, e, scroll)) }
            }

        init {
            name = "summary-diff-layers"
            // Kotlin would read an Int here as a child index, so set the layers explicitly: the slot must paint over the scroll pane.
            add(scroll)
            add(slot)
            setLayer(scroll, DEFAULT_LAYER)
            setLayer(slot, PALETTE_LAYER)
            stickyLayers = this
        }

        override fun getPreferredSize(): Dimension = scroll.preferredSize

        override fun getMinimumSize(): Dimension = scroll.minimumSize

        override fun isOptimizedDrawingEnabled(): Boolean = false

        override fun doLayout() {
            scroll.setBounds(0, 0, width, height)
            scroll.doLayout()
            placeSticky()
        }
    }

    /** The index of the file whose header has scrolled past the top while its diff is still in view, or -1. */
    internal fun stickyFile(): Int {
        val scroll = diffScrollPane ?: return -1
        val list = diffListPanel ?: return -1
        if (blockEntries.size > 1 && anchorY(blockEntries.last(), list) == 0) return -1
        val top = scroll.viewport.viewPosition.y
        val index = blockEntries.indices.lastOrNull { anchorY(blockEntries[it], list) < top } ?: return -1
        return index.takeIf { blockEntries[it].hasHeader }
            ?: -1
    }

    /**
     * Pins a copy of the header (title and summary) of the file in view to the top of the pane, as an editor's sticky
     * lines do; the next file's header pushes it up and out, and an expanded tall summary stays clamped in the sticky copy
     * so the diff keeps space to be read.
     */
    private fun placeSticky() {
        val layers = stickyLayers ?: return
        val slot = layers.slot
        val scroll = diffScrollPane ?: return
        val list = diffListPanel ?: return
        val index = stickyFile()
        if (index < 0) {
            if (slot.isVisible) {
                slot.isVisible = false
                layers.repaint()
            }
            return
        }
        val entry = blockEntries[index]
        val viewport = scroll.viewport
        val hasSummary = entry.summaryBand != null
        val titleH = entry.titleHeader?.preferredSize?.height ?: 0
        val summaryH = entry.summaryBand?.preferredSize?.height ?: 0
        val clampStickySummary =
            hasSummary &&
                entry.node.identity in state.unclamped &&
                !wallPinsSummary(summaryH, titleH, viewport.height.takeIf { it > 0 })
        if (index != stickyIndex || clampStickySummary != stickyClampedSummary) {
            stickyIndex = index
            stickyClampedSummary = clampStickySummary
            slot.removeAll()
            stickyProses.clear()
            fileHeader(
                entry.node,
                directory != null || blockEntries.size > 1,
                sticky = true,
                includeSummary = hasSummary,
                forceClampSummary = clampStickySummary,
            )?.let {
                slot.add(it, BorderLayout.CENTER)
            }
        }
        if (slot.componentCount == 0) {
            if (slot.isVisible) {
                slot.isVisible = false
                layers.repaint()
            }
            return
        }
        val width = viewport.width
        val height = slot.preferredSize.height
        val top = viewport.viewPosition.y
        val next = blockEntries.getOrNull(index + 1)?.let { anchorY(it, list) - top } ?: Int.MAX_VALUE
        // The diff's last rows push the header out too, so it never floats over the next file or past its own diff.
        val end = blockEntries[index].view.let { it.y + it.height } - top
        val y = minOf(0, minOf(next, end) - height)
        slot.setBounds(viewport.x, viewport.y + y, width, height)
        slot.isVisible = true
        layoutSubtree(slot)
        layers.repaint()
    }

    private fun layoutSubtree(root: Container) {
        if (root.isDisplayable) {
            root.validate()
        } else {
            root.doLayout()
            root.components.forEach { if (it is Container) layoutSubtree(it) }
        }
    }

    /** The selected directory's summary under the sticky heading, set apart as the lead of the files below. */
    private fun directoryLead(node: SummaryNode): JComponent? {
        if (!state.diffSummaries) return null
        val text = summaryText(node)
        val body: JComponent =
            if (text != null) {
                SummaryDiffProse(
                    node,
                    text,
                    DIRECTORY_SUMMARY_LINES,
                    JBFont.label().zoomed(zoom).forSummaryText(),
                    headingWrapWidth(),
                    state,
                    actions,
                    zoom,
                ).also(headingProses::add)
            } else {
                actions.fillLink(node, JBFont.small().zoomed(zoom)) ?: return null
            }
        val bar = scaled(3)
        return SummaryLead(BorderLayout(), bar, scaled(8), 0)
            .apply {
                name = "summary-diff-directory-summary:${node.identity}"
                border = JBUI.Borders.empty(6, 3 + 8, 6, 8)
                add(body, BorderLayout.CENTER)
                installMenu(this, node)
            }.let { lead ->
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(0, 8, 8, 8)
                    add(lead, BorderLayout.CENTER)
                }
            }
    }

    private fun blockWrapWidth(): Int {
        val visible = diffScrollPane?.viewport?.width?.takeIf { it > 0 } ?: content.width.takeIf { it > 0 } ?: scaled(DEFAULT_WRAP)
        return (visible - scaled(BAND_INSET)).coerceAtLeast(scaled(MIN_WRAP))
    }

    private fun headingWrapWidth(): Int {
        val width = content.width.takeIf { it > 0 } ?: scaled(DEFAULT_WRAP)
        return (width - scaled(LEAD_INSET)).coerceAtLeast(scaled(MIN_WRAP))
    }

    private fun rewrap() {
        val block = blockWrapWidth()
        blockProses.forEach { it.wrapAt(block) }
        stickyProses.forEach { it.wrapAt(block) }
        val lead = headingWrapWidth()
        headingProses.forEach { it.wrapAt(lead) }
        diffListPanel?.revalidate()
        heading.revalidate()
        placeSticky()
        stickyLayers?.repaint()
    }

    private fun focusDiffPane() {
        val target = blockEntries.getOrNull(activeBlockIndex)?.view ?: blockEntries.firstOrNull()?.view ?: diffScrollPane
        target?.requestFocusInWindow()
    }

    private fun installTreeKeyboardSupport() {
        treeRows.addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) = updateSelectionBackgrounds(true)

                override fun focusLost(e: FocusEvent) = updateSelectionBackgrounds(false)
            },
        )

        fun moveBy(delta: Int) {
            if (displayedNodes.isEmpty()) return
            val current = displayedNodes.indexOfFirst { it.identity == state.selected }.let { if (it < 0) 0 else it }
            val next = (current + delta).coerceIn(0, displayedNodes.lastIndex)
            selectAndScrollTree(displayedNodes[next])
        }

        fun pageRows(): Int {
            val scroll = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, treeRows) as? JScrollPane
            val viewportHeight = scroll?.viewport?.height ?: 0
            val rowHeight =
                rowComponents.values
                    .firstOrNull()
                    ?.height
                    ?.takeIf { it > 0 } ?: scaled(26)
            return (viewportHeight / rowHeight).coerceAtLeast(1)
        }
        for (code in listOf(KeyEvent.VK_UP, KeyEvent.VK_KP_UP)) {
            bindKey(treeRows, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(code, 0), "summary-diff-tree-up:$code") { moveBy(-1) }
        }
        for (code in listOf(KeyEvent.VK_DOWN, KeyEvent.VK_KP_DOWN)) {
            bindKey(treeRows, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(code, 0), "summary-diff-tree-down:$code") { moveBy(1) }
        }
        bindKey(treeRows, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_HOME, 0), "summary-diff-tree-home") {
            displayedNodes.firstOrNull()?.let(::selectAndScrollTree)
        }
        bindKey(treeRows, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_END, 0), "summary-diff-tree-end") {
            displayedNodes.lastOrNull()?.let(::selectAndScrollTree)
        }
        bindKey(treeRows, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_UP, 0), "summary-diff-tree-page-up") {
            moveBy(-pageRows())
        }
        bindKey(treeRows, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_DOWN, 0), "summary-diff-tree-page-down") {
            moveBy(pageRows())
        }
        for (code in listOf(KeyEvent.VK_RIGHT, KeyEvent.VK_KP_RIGHT)) {
            bindKey(treeRows, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(code, 0), "summary-diff-tree-right:$code") {
                val current = displayedNodes.firstOrNull { it.identity == state.selected } ?: return@bindKey
                val branch = current.file == null && current.children.isNotEmpty()
                if (branch && !state.isOpen(current, card.summaries)) {
                    state.toggle(current.identity)
                    rebuildTree()
                } else if (branch) {
                    val idx = displayedNodes.indexOf(current)
                    val next = displayedNodes.getOrNull(idx + 1)
                    if (next != null && next in tree.shownChildren(current)) {
                        selectAndScrollTree(next)
                    } else {
                        focusDiffPane()
                    }
                } else {
                    focusDiffPane()
                }
            }
        }
        for (code in listOf(KeyEvent.VK_LEFT, KeyEvent.VK_KP_LEFT)) {
            bindKey(treeRows, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(code, 0), "summary-diff-tree-left:$code") {
                val current = displayedNodes.firstOrNull { it.identity == state.selected } ?: return@bindKey
                val branch = current.file == null && current.children.isNotEmpty()
                if (branch && state.isOpen(current, card.summaries)) {
                    state.toggle(current.identity)
                    rebuildTree()
                } else {
                    val parent =
                        displayedNodes.firstOrNull { candidate ->
                            candidate.file == null && current in tree.shownChildren(candidate)
                        }
                    if (parent != null) selectAndScrollTree(parent)
                }
            }
        }
        bindKey(treeRows, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "summary-diff-tree-toggle") {
            val current = displayedNodes.firstOrNull { it.identity == state.selected } ?: return@bindKey
            if (current.file == null && current.children.isNotEmpty()) {
                state.toggle(current.identity)
                rebuildTree()
            }
        }
        for (stroke in listOf(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), KeyStroke.getKeyStroke(KeyEvent.VK_TAB, 0))) {
            bindKey(treeRows, JComponent.WHEN_FOCUSED, stroke, "summary-diff-tree-focus-diff:$stroke") {
                focusDiffPane()
            }
        }
        for (stroke in listOf(
            KeyStroke.getKeyStroke(KeyEvent.VK_F10, InputEvent.SHIFT_DOWN_MASK),
            KeyStroke.getKeyStroke(KeyEvent.VK_CONTEXT_MENU, 0),
        )) {
            bindKey(treeRows, JComponent.WHEN_FOCUSED, stroke, "summary-diff-tree-menu:$stroke") {
                val row = rowComponents[state.selected] ?: return@bindKey
                showComponentMenu(row)
            }
        }
    }

    private fun updateSelectionBackgrounds(focused: Boolean) {
        val selectedId = state.selected
        rowComponents.forEach { (identity, row) ->
            row.background = if (identity == selectedId) UIUtil.getListSelectionBackground(focused) else UIUtil.getListBackground()
        }
        treeRows.repaint()
    }

    private fun selectAndScrollTree(node: SummaryNode) {
        select(node)
        val row = rowComponents[node.identity] ?: return
        row.scrollRectToVisible(Rectangle(0, 0, row.width.coerceAtLeast(1), row.height.coerceAtLeast(1)))
    }

    private fun installDiffScrollKeyboardSupport(scroll: JBScrollPane) {
        fun scrollBarBy(
            bar: JScrollBar,
            delta: Int,
        ) {
            val max = (bar.maximum - bar.visibleAmount).coerceAtLeast(bar.minimum)
            bar.value = (bar.value.toLong() + delta.toLong()).coerceIn(bar.minimum.toLong(), max.toLong()).toInt()
        }

        fun pageAmount(
            bar: JScrollBar,
            viewportExtent: Int,
        ): Int {
            val extent = if (viewportExtent > 0) viewportExtent else bar.visibleAmount
            val unit = bar.unitIncrement.coerceAtLeast(1)
            return (extent - unit).coerceAtLeast(unit)
        }

        fun bindBoth(
            stroke: KeyStroke,
            name: String,
            action: () -> Unit,
        ) {
            bindKey(scroll, JComponent.WHEN_FOCUSED, stroke, name, action)
            bindKey(scroll, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, stroke, name, action)
        }

        for (code in listOf(KeyEvent.VK_UP, KeyEvent.VK_KP_UP)) {
            bindBoth(KeyStroke.getKeyStroke(code, 0), "summary-diff-up:$code") {
                scrollBarBy(scroll.verticalScrollBar, -scroll.verticalScrollBar.unitIncrement)
            }
            bindBoth(KeyStroke.getKeyStroke(code, InputEvent.SHIFT_DOWN_MASK), "summary-diff-shift-up:$code") {
                scrollBarBy(scroll.horizontalScrollBar, -scroll.horizontalScrollBar.unitIncrement)
            }
        }
        for (code in listOf(KeyEvent.VK_DOWN, KeyEvent.VK_KP_DOWN)) {
            bindBoth(KeyStroke.getKeyStroke(code, 0), "summary-diff-down:$code") {
                scrollBarBy(scroll.verticalScrollBar, scroll.verticalScrollBar.unitIncrement)
            }
            bindBoth(KeyStroke.getKeyStroke(code, InputEvent.SHIFT_DOWN_MASK), "summary-diff-shift-down:$code") {
                scrollBarBy(scroll.horizontalScrollBar, scroll.horizontalScrollBar.unitIncrement)
            }
        }
        for (code in listOf(KeyEvent.VK_LEFT, KeyEvent.VK_KP_LEFT)) {
            bindBoth(KeyStroke.getKeyStroke(code, 0), "summary-diff-left:$code") {
                scrollBarBy(scroll.horizontalScrollBar, -scroll.horizontalScrollBar.unitIncrement)
            }
        }
        for (code in listOf(KeyEvent.VK_RIGHT, KeyEvent.VK_KP_RIGHT)) {
            bindBoth(KeyStroke.getKeyStroke(code, 0), "summary-diff-right:$code") {
                scrollBarBy(scroll.horizontalScrollBar, scroll.horizontalScrollBar.unitIncrement)
            }
        }
        for (stroke in listOf(
            KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_UP, 0),
            KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, InputEvent.SHIFT_DOWN_MASK),
        )) {
            bindBoth(stroke, "summary-diff-page-up:$stroke") {
                scrollBarBy(scroll.verticalScrollBar, -pageAmount(scroll.verticalScrollBar, scroll.viewport.height))
            }
        }
        for (stroke in listOf(
            KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_DOWN, 0),
            KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0),
        )) {
            bindBoth(stroke, "summary-diff-page-down:$stroke") {
                scrollBarBy(scroll.verticalScrollBar, pageAmount(scroll.verticalScrollBar, scroll.viewport.height))
            }
        }
        bindBoth(KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_UP, InputEvent.SHIFT_DOWN_MASK), "summary-diff-page-left") {
            scrollBarBy(scroll.horizontalScrollBar, -pageAmount(scroll.horizontalScrollBar, scroll.viewport.width))
        }
        bindBoth(KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_DOWN, InputEvent.SHIFT_DOWN_MASK), "summary-diff-page-right") {
            scrollBarBy(scroll.horizontalScrollBar, pageAmount(scroll.horizontalScrollBar, scroll.viewport.width))
        }
        bindBoth(KeyStroke.getKeyStroke(KeyEvent.VK_HOME, 0), "summary-diff-home") {
            scroll.verticalScrollBar.value = scroll.verticalScrollBar.minimum
        }
        bindBoth(KeyStroke.getKeyStroke(KeyEvent.VK_END, 0), "summary-diff-end") {
            val bar = scroll.verticalScrollBar
            bar.value = (bar.maximum - bar.visibleAmount).coerceAtLeast(bar.minimum)
        }
        for (modifier in listOf(InputEvent.CTRL_DOWN_MASK, InputEvent.META_DOWN_MASK)) {
            bindBoth(KeyStroke.getKeyStroke(KeyEvent.VK_HOME, modifier), "summary-diff-top-left:$modifier") {
                scroll.verticalScrollBar.value = scroll.verticalScrollBar.minimum
                scroll.horizontalScrollBar.value = scroll.horizontalScrollBar.minimum
            }
            bindBoth(KeyStroke.getKeyStroke(KeyEvent.VK_END, modifier), "summary-diff-bottom-left:$modifier") {
                val vBar = scroll.verticalScrollBar
                vBar.value = (vBar.maximum - vBar.visibleAmount).coerceAtLeast(vBar.minimum)
                scroll.horizontalScrollBar.value = scroll.horizontalScrollBar.minimum
            }
        }
        bindBoth(KeyStroke.getKeyStroke(KeyEvent.VK_TAB, 0), "summary-diff-next-block") { switchDiffBlock(1) }
        bindBoth(KeyStroke.getKeyStroke(KeyEvent.VK_TAB, InputEvent.SHIFT_DOWN_MASK), "summary-diff-prev-block") {
            switchDiffBlock(-1)
        }
        if (directory == null) {
            bindBoth(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "summary-diff-focus-tree") {
                treeRows.requestFocusInWindow()
            }
        }
        for (stroke in listOf(
            KeyStroke.getKeyStroke(KeyEvent.VK_F10, InputEvent.SHIFT_DOWN_MASK),
            KeyStroke.getKeyStroke(KeyEvent.VK_CONTEXT_MENU, 0),
        )) {
            bindBoth(stroke, "summary-diff-context-menu:$stroke") {
                val anchor =
                    blockEntries.getOrNull(activeBlockIndex)?.anchor?.takeIf { it.componentPopupMenu != null }
                        ?: heading.components.filterIsInstance<JComponent>().firstOrNull { it.componentPopupMenu != null }
                        ?: return@bindBoth
                showComponentMenu(anchor)
            }
        }
    }

    private fun showComponentMenu(target: JComponent) {
        val menu = target.componentPopupMenu ?: return
        menu.show(target, scaled(8), (target.height / 2).coerceAtLeast(0))
    }

    private fun bindKey(
        component: JComponent,
        condition: Int,
        stroke: KeyStroke,
        actionKey: String,
        action: () -> Unit,
    ) {
        component.getInputMap(condition).put(stroke, actionKey)
        component.actionMap.put(
            actionKey,
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) = action()
            },
        )
    }

    override fun dispose() {
        if (isDisposed) return
        isDisposed = true
        blocks.clear()
    }

    private companion object {
        // A heading counts as passed a little before it reaches the top, so stepping to a file shows it as the one in view.
        const val IN_VIEW_SLACK = 24
        const val FILE_SUMMARY_LINES = 3
        const val DIRECTORY_SUMMARY_LINES = 2
        const val DEFAULT_WRAP = 640
        const val MIN_WRAP = 160

        // Padding around a file summary band, and its room for the vertical scroll bar.
        const val BAND_INSET = 52

        // Padding around the directory lead and its accent bar.
        const val LEAD_INSET = 40
    }
}
