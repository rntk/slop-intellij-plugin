package dev.insight.review.ui

import com.intellij.diff.util.Side
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.LineNumberConverter
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Pair as JBPair
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.diff.DiffFileEditor
import dev.insight.diff.ReviewFile
import dev.insight.review.PatchSource
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCodeNavigation
import dev.insight.review.ReviewSource
import dev.insight.review.errors.ErrorDirectoryNode
import dev.insight.review.errors.ErrorFileNode
import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.ErrorHandlingReport
import dev.insight.review.errors.ErrorHandlingResult
import dev.insight.review.errors.ErrorHandlingSide
import dev.insight.review.errors.ErrorSnippet
import dev.insight.review.errors.ErrorTreeNode
import dev.insight.review.errors.FileErrorHandling
import dev.insight.review.errors.buildErrorHandlingTree
import dev.insight.review.errors.extractSnippet
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

/** Snapshot passed from a review tab to [ErrorHandlingPage]. */
internal data class ErrorHandlingCard(
    val files: List<ReviewSource>,
    val result: ErrorHandlingResult,
    val isDiff: Boolean,
    val revision: Int,
)

internal enum class ErrorViewMode(val label: String) {
    DIFF("Diff"),
    FULL_FILE("Full file"),
    SNIPPET("Snippet"),
    ;

    override fun toString(): String = label
}

/**
 * Two-column Errors handling view:
 * - Left: compacted directory/file/range tree with kind and diff filters.
 * - Right: syntax-highlighted source/snippet/diff viewer scrolled and highlighted at the active range,
 *   with Prev/Next stepping across occurrences.
 */
internal class ErrorHandlingPage(
    private val project: Project?,
    private val onClose: () -> Unit,
    private val onOpenInEditor: (path: String, line: Int) -> Unit,
) : Disposable {

    /** Marker card class so [NoteCanvas] gives this splitter page the full viewport without outer scrollbars. */
    internal class Card : JPanel(BorderLayout())

    internal data class RangeItem(
        val file: FileErrorHandling,
        val range: ErrorHandlingRange,
        val globalIndex: Int,
    )

    internal data class KindFilterOption(val kind: ErrorHandlingKind?, val label: String) {
        override fun toString(): String = label
    }

    private data class ViewerKey(
        val path: String,
        val side: ErrorHandlingSide,
        val mode: ErrorViewMode,
        val revision: Int,
        val snippetRange: IntRange?,
    )

    private var content: ErrorHandlingCard? = null
    private var filteredReport: ErrorHandlingReport? = null
    private var flatItems: List<RangeItem> = emptyList()
    private var selectedIndex: Int = -1
    private var syncingSelection = false
    private var syncingMode = false
    private var selectionChangedByPress = false
    private var userChosenMode: ErrorViewMode? = null

    private val summaryLabel = JBLabel("Errors handling").apply {
        name = "error-handling-summary"
        font = JBFont.label().asBold()
    }

    private val kindModel = DefaultComboBoxModel<KindFilterOption>()
    internal val kindFilterCombo = ComboBox(kindModel).apply {
        name = "error-handling-kind-filter"
        toolTipText = "Filter occurrences by error-handling category"
        addActionListener {
            if (!syncingSelection) rebuildTreeAndSelection()
        }
    }

    internal val changedOnlyCheckBox = JBCheckBox("Changed lines only").apply {
        name = "error-handling-changed-only"
        toolTipText = "Show only error-handling occurrences touching added or modified diff lines"
        isVisible = false
        addActionListener {
            if (!syncingSelection) rebuildTreeAndSelection()
        }
    }

    private val closeButton = InplaceButton(
        IconButton("Remove Errors handling", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered),
    ) { onClose() }.apply {
        name = "error-handling-close"
        cursor = Cursor.getDefaultCursor()
    }

    private val rootNode = DefaultMutableTreeNode("root")
    private val treeModel = DefaultTreeModel(rootNode)
    internal val tree = Tree(treeModel).apply {
        name = "error-handling-tree"
        isRootVisible = false
        showsRootHandles = true
        selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        emptyText.text = "No error-handling occurrences found"
        cellRenderer = TreeRenderer()
        addTreeSelectionListener {
            if (syncingSelection) return@addTreeSelectionListener
            selectionChangedByPress = true
            activateNode(lastSelectedPathComponent as? DefaultMutableTreeNode)
        }
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                selectionChangedByPress = false
            }

            override fun mouseClicked(e: MouseEvent) {
                // Clicking the already-selected node fires no selection event; re-scroll to its range anyway.
                if (!SwingUtilities.isLeftMouseButton(e) || selectionChangedByPress) return
                val path = getPathForLocation(e.x, e.y) ?: return
                if (!isPathSelected(path)) return
                activateNode(path.lastPathComponent as? DefaultMutableTreeNode)
            }
        })
    }

    private val selectionLabel = JBLabel("No selection").apply {
        name = "error-handling-selection"
        foreground = UIUtil.getContextHelpForeground()
    }

    internal val prevButton = JButton(AllIcons.Actions.PreviousOccurence).apply {
        name = "error-handling-prev"
        toolTipText = "Previous error-handling occurrence"
        accessibleContext.accessibleName = toolTipText
        isEnabled = false
        addActionListener { step(-1) }
    }

    internal val nextButton = JButton(AllIcons.Actions.NextOccurence).apply {
        name = "error-handling-next"
        toolTipText = "Next error-handling occurrence"
        accessibleContext.accessibleName = toolTipText
        isEnabled = false
        addActionListener { step(1) }
    }

    private val viewModeModel = DefaultComboBoxModel<ErrorViewMode>()
    internal val viewModeCombo = ComboBox(viewModeModel).apply {
        name = "error-handling-view-mode"
        toolTipText = "Switch between diff, full file, and snippet view"
        addActionListener {
            if (syncingMode) return@addActionListener
            val chosen = selectedItem as? ErrorViewMode ?: return@addActionListener
            userChosenMode = chosen
            renderSelectedRange()
        }
    }

    internal val openEditorButton = JButton("Open in Editor", AllIcons.Actions.EditSource).apply {
        name = "error-handling-open-editor"
        toolTipText = "Open this file at the selected line in the IDE editor"
        isEnabled = false
        addActionListener {
            currentItem()?.let { item -> onOpenInEditor(item.file.path, item.range.startLine) }
        }
    }

    private val viewerHost = JPanel(BorderLayout()).apply {
        name = "error-handling-viewer-host"
    }

    private var activeViewerKey: ViewerKey? = null
    private var activeEditor: EditorEx? = null
    private var activeDiffEditor: DiffFileEditor? = null
    private val activeHighlighters = mutableListOf<RangeHighlighter>()
    private var diffHighlightTimer: Timer? = null
    private val emptyViewerLabel = JBLabel("Select an error-handling occurrence on the left to inspect its source.", SwingConstants.CENTER).apply {
        foreground = UIUtil.getContextHelpForeground()
    }

    val card: JPanel = Card().apply {
        name = "error-handling"
        preferredSize = Dimension(JBUI.scale(720), JBUI.scale(480))
        add(buildHeader(), BorderLayout.NORTH)
        val leftColumn = JBScrollPane(tree).apply {
            border = JBUI.Borders.customLineRight(JBColor.border())
            minimumSize = Dimension(JBUI.scale(180), 0)
        }
        val rightColumn = JPanel(BorderLayout()).apply {
            minimumSize = Dimension(JBUI.scale(260), 0)
            add(buildToolbar(), BorderLayout.NORTH)
            add(viewerHost.apply { add(emptyViewerLabel, BorderLayout.CENTER) }, BorderLayout.CENTER)
        }
        val splitter = JBSplitter(false, 0.30f).apply {
            firstComponent = leftColumn
            secondComponent = rightColumn
        }
        add(splitter, BorderLayout.CENTER)
    }

    private fun buildHeader(): JComponent = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        border = JBUI.Borders.compound(
            JBUI.Borders.customLineBottom(JBColor.border()),
            JBUI.Borders.empty(6, 10, 6, 8),
        )
        add(summaryLabel, BorderLayout.WEST)
        val controls = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(changedOnlyCheckBox)
            add(kindFilterCombo)
            add(closeButton)
        }
        add(controls, BorderLayout.EAST)
    }

    private fun buildToolbar(): JComponent = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        border = JBUI.Borders.compound(
            JBUI.Borders.customLineBottom(JBColor.border()),
            JBUI.Borders.empty(4, 8, 4, 8),
        )
        add(selectionLabel, BorderLayout.CENTER)
        val nav = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
            isOpaque = false
            add(prevButton)
            add(nextButton)
            add(viewModeCombo)
            add(openEditorButton)
        }
        add(nav, BorderLayout.EAST)
    }

    fun show(next: ErrorHandlingCard) {
        val previous = content
        if (previous == next) return
        val preserveSelection = previous != null &&
            previous.revision == next.revision &&
            previous.isDiff == next.isDiff &&
            previous.result == next.result
        content = next
        changedOnlyCheckBox.isVisible = next.isDiff
        if (!next.isDiff) changedOnlyCheckBox.isSelected = false
        syncViewModes(next.isDiff)
        if (preserveSelection) return

        when (val result = next.result) {
            ErrorHandlingResult.Loading -> {
                summaryLabel.text = "Errors handling · Scanning files…"
                updateKindFilter(null)
                clearTree("Scanning files for error-handling constructs…")
                clearSelection()
            }
            is ErrorHandlingResult.Failed -> {
                summaryLabel.text = "Errors handling · Scan failed"
                updateKindFilter(null)
                clearTree("Scan failed: ${result.message}")
                clearSelection()
            }
            is ErrorHandlingResult.Ready -> {
                updateKindFilter(result.report)
                rebuildTreeAndSelection()
            }
        }
    }

    internal fun currentItem(): RangeItem? = flatItems.getOrNull(selectedIndex)

    internal fun itemCount(): Int = flatItems.size

    internal fun step(delta: Int) {
        if (flatItems.isEmpty()) return
        val current = if (selectedIndex in flatItems.indices) selectedIndex else 0
        val next = Math.floorMod(current + delta, flatItems.size)
        selectFlatIndex(next, syncTree = true)
    }

    internal fun setKindFilter(kind: ErrorHandlingKind?) {
        for (i in 0 until kindModel.size) {
            if (kindModel.getElementAt(i).kind == kind) {
                kindFilterCombo.selectedIndex = i
                return
            }
        }
    }

    internal fun setViewMode(mode: ErrorViewMode) {
        for (i in 0 until viewModeModel.size) {
            if (viewModeModel.getElementAt(i) == mode) {
                viewModeCombo.selectedIndex = i
                return
            }
        }
    }

    private fun syncViewModes(isDiff: Boolean) {
        val desired = if (isDiff) listOf(ErrorViewMode.DIFF, ErrorViewMode.FULL_FILE, ErrorViewMode.SNIPPET)
        else listOf(ErrorViewMode.FULL_FILE, ErrorViewMode.SNIPPET)
        val current = (0 until viewModeModel.size).map { viewModeModel.getElementAt(it) }
        if (current == desired) return
        syncingMode = true
        try {
            viewModeModel.removeAllElements()
            desired.forEach(viewModeModel::addElement)
            val preferred = userChosenMode?.takeIf { it in desired } ?: desired.first()
            viewModeCombo.selectedItem = preferred
        } finally {
            syncingMode = false
        }
    }

    private fun updateKindFilter(report: ErrorHandlingReport?) {
        val prevKind = (kindFilterCombo.selectedItem as? KindFilterOption)?.kind
        syncingSelection = true
        try {
            kindModel.removeAllElements()
            if (report == null) {
                kindModel.addElement(KindFilterOption(null, "All kinds"))
                kindFilterCombo.selectedIndex = 0
                return
            }
            val counts = report.countsByKind
            kindModel.addElement(KindFilterOption(null, "All kinds (${report.totalRanges})"))
            for (kind in ErrorHandlingKind.entries) {
                val count = counts[kind] ?: 0
                if (count > 0) {
                    kindModel.addElement(KindFilterOption(kind, "${kind.label} ($count)"))
                }
            }
            val matchIndex = (0 until kindModel.size).firstOrNull { kindModel.getElementAt(it).kind == prevKind } ?: 0
            kindFilterCombo.selectedIndex = matchIndex
        } finally {
            syncingSelection = false
        }
    }

    private fun rebuildTreeAndSelection() {
        val cardContent = content ?: return
        val ready = cardContent.result as? ErrorHandlingResult.Ready ?: return
        val selectedKind = (kindFilterCombo.selectedItem as? KindFilterOption)?.kind
        val changedOnly = cardContent.isDiff && changedOnlyCheckBox.isSelected
        val filtered = ready.report.filtered(selectedKind, changedOnly)
        filteredReport = filtered

        val total = filtered.totalRanges
        val fileCount = filtered.filesWithErrors.size
        val unsupportedNote = if (ready.report.unsupportedFiles > 0) {
            " · ${ready.report.unsupportedFiles} unsupported"
        } else ""
        summaryLabel.text = "Errors handling · $total ${if (total == 1) "occurrence" else "occurrences"} in " +
            "$fileCount ${if (fileCount == 1) "file" else "files"}$unsupportedNote"

        val prevSelected = currentItem()
        val items = mutableListOf<RangeItem>()
        rootNode.removeAllChildren()

        val treeNodes = buildErrorHandlingTree(filtered.files)
        val rangeTreePaths = mutableListOf<TreePath>()
        fun populate(parent: DefaultMutableTreeNode, nodes: List<ErrorTreeNode>) {
            for (node in nodes) {
                when (node) {
                    is ErrorDirectoryNode -> {
                        val dirTreeNode = DefaultMutableTreeNode(node)
                        parent.add(dirTreeNode)
                        populate(dirTreeNode, node.children)
                    }
                    is ErrorFileNode -> {
                        val fileTreeNode = DefaultMutableTreeNode(node)
                        parent.add(fileTreeNode)
                        for (range in node.file.ranges) {
                            val item = RangeItem(node.file, range, items.size)
                            items += item
                            val leaf = DefaultMutableTreeNode(item)
                            fileTreeNode.add(leaf)
                            rangeTreePaths += TreePath(leaf.path)
                        }
                    }
                }
            }
        }
        populate(rootNode, treeNodes)
        flatItems = items

        syncingSelection = true
        try {
            tree.emptyText.text = when {
                ready.report.totalRanges == 0 -> "No error-handling occurrences found in scope"
                changedOnly -> "No error-handling occurrences on changed lines"
                else -> "No matching error-handling occurrences"
            }
            treeModel.reload()
            expandDirectories(rootNode)
        } finally {
            syncingSelection = false
        }

        if (items.isEmpty()) {
            clearSelection()
            return
        }

        val restoredIndex = prevSelected?.let { prev ->
            items.indexOfFirst {
                it.file.path == prev.file.path &&
                    it.range.startLine == prev.range.startLine &&
                    it.range.endLine == prev.range.endLine &&
                    it.range.kind == prev.range.kind
            }
        }?.takeIf { it >= 0 } ?: 0
        selectFlatIndex(restoredIndex, syncTree = true)
    }

    private fun clearTree(emptyMessage: String) {
        flatItems = emptyList()
        filteredReport = null
        syncingSelection = true
        try {
            tree.emptyText.text = emptyMessage
            rootNode.removeAllChildren()
            treeModel.reload()
        } finally {
            syncingSelection = false
        }
    }

    private fun expandDirectories(node: DefaultMutableTreeNode) {
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i) as? DefaultMutableTreeNode ?: continue
            if (child.userObject is ErrorDirectoryNode) {
                tree.expandPath(TreePath(child.path))
                expandDirectories(child)
            }
        }
    }

    private fun selectFlatIndex(index: Int, syncTree: Boolean) {
        if (index !in flatItems.indices) {
            clearSelection()
            return
        }
        selectedIndex = index
        val item = flatItems[index]
        prevButton.isEnabled = flatItems.size > 1
        nextButton.isEnabled = flatItems.size > 1
        openEditorButton.isEnabled = true
        selectionLabel.text = "${item.file.path} · Range ${index + 1} / ${flatItems.size} · " +
            "${formatLineSpan(item.range)} · ${item.range.label}"

        if (syncTree) {
            findTreePath(rootNode, item)?.let { path ->
                syncingSelection = true
                try {
                    path.parentPath?.let { tree.expandPath(it) }
                    tree.selectionPath = path
                    tree.scrollPathToVisible(path)
                } finally {
                    syncingSelection = false
                }
            }
        }
        renderSelectedRange()
    }

    /** Shows the first range at or below [node] (range leaf, file, or directory). */
    private fun activateNode(node: DefaultMutableTreeNode?) {
        if (node == null) return
        val first = firstRangeItem(node) ?: return
        selectFlatIndex(first.globalIndex, syncTree = node.userObject !is RangeItem)
    }

    private fun firstRangeItem(node: DefaultMutableTreeNode): RangeItem? {
        (node.userObject as? RangeItem)?.let { return it }
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i) as? DefaultMutableTreeNode ?: continue
            firstRangeItem(child)?.let { return it }
        }
        return null
    }

    private fun findTreePath(node: DefaultMutableTreeNode, target: RangeItem): TreePath? {
        val obj = node.userObject
        if (obj is RangeItem && obj.globalIndex == target.globalIndex) {
            return TreePath(node.path)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i) as? DefaultMutableTreeNode ?: continue
            findTreePath(child, target)?.let { return it }
        }
        return null
    }

    private fun clearSelection() {
        selectedIndex = -1
        prevButton.isEnabled = false
        nextButton.isEnabled = false
        openEditorButton.isEnabled = false
        selectionLabel.text = "No selection"
        releaseViewer()
        viewerHost.removeAll()
        viewerHost.add(emptyViewerLabel, BorderLayout.CENTER)
        viewerHost.revalidate()
        viewerHost.repaint()
    }

    private fun renderSelectedRange() {
        val cardContent = content ?: return
        val item = currentItem() ?: return
        val source = cardContent.files.firstOrNull { it.path == item.file.path }
        val requestedMode = (viewModeCombo.selectedItem as? ErrorViewMode)
            ?: if (cardContent.isDiff) ErrorViewMode.DIFF else ErrorViewMode.FULL_FILE

        val reviewFile = source as? ReviewFile
        val effectiveMode = if (requestedMode == ErrorViewMode.DIFF &&
            (reviewFile == null || reviewFile.before == null || reviewFile.after == null)
        ) {
            ErrorViewMode.FULL_FILE
        } else {
            requestedMode
        }

        when (effectiveMode) {
            ErrorViewMode.DIFF -> showDiffViewer(reviewFile!!, item, cardContent.revision)
            ErrorViewMode.FULL_FILE -> showSourceViewer(source, item, cardContent.revision, snippet = false)
            ErrorViewMode.SNIPPET -> showSourceViewer(source, item, cardContent.revision, snippet = true)
        }
    }

    private fun sourceText(source: ReviewSource?, side: ErrorHandlingSide): String? = when (source) {
        null -> null
        is PatchSource -> if (side == ErrorHandlingSide.BEFORE) source.before else source.after
        else -> source.text
    }

    private fun showSourceViewer(source: ReviewSource?, item: RangeItem, revision: Int, snippet: Boolean) {
        val rawText = sourceText(source, item.range.side)
        if (rawText == null) {
            releaseViewer()
            viewerHost.removeAll()
            viewerHost.add(JBLabel("Source text unavailable for ${item.file.path}", SwingConstants.CENTER).apply {
                foreground = UIUtil.getContextHelpForeground()
            }, BorderLayout.CENTER)
            viewerHost.revalidate()
            viewerHost.repaint()
            return
        }

        val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n')
        val mode = if (snippet) ErrorViewMode.SNIPPET else ErrorViewMode.FULL_FILE
        val snippetData: ErrorSnippet? = if (snippet) {
            extractSnippet(normalized, item.range.startLine, item.range.endLine, SNIPPET_CONTEXT_LINES)
        } else null

        val key = ViewerKey(
            path = item.file.path,
            side = item.range.side,
            mode = mode,
            revision = revision,
            snippetRange = snippetData?.let { it.firstLine..it.lastLine },
        )

        val editor = if (key == activeViewerKey && activeEditor?.isDisposed == false) {
            activeEditor!!
        } else {
            releaseViewer()
            val shownText = snippetData?.text ?: normalized
            val document = EditorFactory.getInstance().createDocument(shownText)
            val created = EditorFactory.getInstance().createViewer(document, project) as EditorEx
            created.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, item.file.path)
            created.settings.apply {
                isLineNumbersShown = true
                isFoldingOutlineShown = false
                isLineMarkerAreaShown = false
                isUseSoftWraps = false
                additionalLinesCount = 0
                additionalColumnsCount = 0
            }
            if (snippetData != null) {
                created.gutter.setLineNumberConverter(object : LineNumberConverter {
                    override fun convert(editor: Editor, lineNumber: Int): Int = snippetData.firstLine + lineNumber - 1
                    override fun getMaxLineNumber(editor: Editor): Int = snippetData.lastLine
                })
            }
            ReviewCodeNavigation.install(created, project) { line, column ->
                if (line !in 0 until created.document.lineCount) null
                else {
                    val fileLine = (snippetData?.firstLine ?: 1) + line
                    val sourceSide = if (source is PatchSource) {
                        if (item.range.side == ErrorHandlingSide.BEFORE) SourceSide.BEFORE else SourceSide.AFTER
                    } else SourceSide.CURRENT
                    ReviewCodeLocation(
                        path = item.file.path,
                        text = normalized,
                        line = fileLine,
                        column = column,
                        absolutePath = item.file.absolutePath.takeIf { it.isNotEmpty() },
                        side = sourceSide,
                        reviewFile = source as? ReviewFile,
                    )
                }
            }
            activeEditor = created
            activeViewerKey = key
            viewerHost.removeAll()
            viewerHost.add(created.component, BorderLayout.CENTER)
            viewerHost.revalidate()
            viewerHost.repaint()
            created
        }

        highlightEditorRanges(editor, item, snippetData)
    }

    private fun highlightEditorRanges(editor: EditorEx, active: RangeItem, snippetData: ErrorSnippet?) {
        clearHighlighters()
        val document = editor.document
        if (document.lineCount == 0) return

        val firstVisibleLine = snippetData?.firstLine ?: 1
        val fileRanges = active.file.ranges.filter { it.side == active.range.side }
        for (range in fileRanges) {
            val isSelected = range == active.range
            val startZero = (range.startLine - firstVisibleLine).coerceIn(0, document.lineCount - 1)
            val endZero = (range.endLine - firstVisibleLine).coerceIn(startZero, document.lineCount - 1)
            if (snippetData != null && (range.endLine < snippetData.firstLine || range.startLine > snippetData.lastLine)) {
                continue
            }
            val startOffset = document.getLineStartOffset(startZero)
            val endOffset = document.getLineEndOffset(endZero)
            val layer = if (isSelected) HighlighterLayer.SELECTION - 1 else HighlighterLayer.SELECTION - 2
            val attrs = if (isSelected) activeHighlightAttributes() else passiveHighlightAttributes()
            activeHighlighters += editor.markupModel.addRangeHighlighter(
                startOffset,
                endOffset,
                layer,
                attrs,
                HighlighterTargetArea.LINES_IN_RANGE,
            )
        }

        val targetLine = (active.range.startLine - firstVisibleLine).coerceIn(0, document.lineCount - 1)
        editor.caretModel.moveToOffset(document.getLineStartOffset(targetLine))
        editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
    }

    private fun showDiffViewer(file: ReviewFile, item: RangeItem, revision: Int) {
        val diffSide = if (item.range.side == ErrorHandlingSide.BEFORE) Side.LEFT else Side.RIGHT
        val key = ViewerKey(item.file.path, item.range.side, ErrorViewMode.DIFF, revision, null)
        val diffEditor = if (key == activeViewerKey && activeDiffEditor?.isDisposed == false) {
            activeDiffEditor!!
        } else {
            releaseViewer()
            val created = DiffFileEditor(
                file = file,
                project = project,
                scrollTo = JBPair.create(diffSide, (item.range.startLine - 1).coerceAtLeast(0)),
            )
            activeDiffEditor = created
            activeViewerKey = key
            viewerHost.removeAll()
            viewerHost.add(created, BorderLayout.CENTER)
            viewerHost.revalidate()
            viewerHost.repaint()
            created
        }

        scheduleDiffHighlightAndScroll(diffEditor, diffSide, item)
    }

    private fun scheduleDiffHighlightAndScroll(diffEditor: DiffFileEditor, diffSide: Side, item: RangeItem) {
        diffHighlightTimer?.stop()
        diffHighlightTimer = null

        fun applyToEditors(): Boolean {
            if (diffEditor.isDisposed || activeDiffEditor !== diffEditor) return true
            val editors = diffEditor.editors(diffSide)
            if (editors.isEmpty()) return false
            clearHighlighters()
            for (editor in editors) {
                val doc = editor.document
                if (doc.lineCount == 0) continue
                for (range in item.file.ranges.filter { it.side == item.range.side }) {
                    val startZero = (range.startLine - 1).coerceIn(0, doc.lineCount - 1)
                    val endZero = (range.endLine - 1).coerceIn(startZero, doc.lineCount - 1)
                    val isSelected = range == item.range
                    val layer = if (isSelected) HighlighterLayer.SELECTION - 1 else HighlighterLayer.SELECTION - 2
                    val attrs = if (isSelected) activeHighlightAttributes() else passiveHighlightAttributes()
                    activeHighlighters += editor.markupModel.addRangeHighlighter(
                        doc.getLineStartOffset(startZero),
                        doc.getLineEndOffset(endZero),
                        layer,
                        attrs,
                        HighlighterTargetArea.LINES_IN_RANGE,
                    )
                }
                val targetLine = (item.range.startLine - 1).coerceIn(0, doc.lineCount - 1)
                editor.caretModel.moveToOffset(doc.getLineStartOffset(targetLine))
                editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
            }
            return true
        }

        if (applyToEditors()) return
        var attempts = 0
        diffHighlightTimer = Timer(50, null).apply {
            addActionListener {
                if (applyToEditors() || ++attempts >= 20) {
                    stop()
                    if (diffHighlightTimer === this) diffHighlightTimer = null
                }
            }
            initialDelay = 0
            start()
        }
    }

    private fun clearHighlighters() {
        for (highlighter in activeHighlighters) {
            if (highlighter.isValid) highlighter.dispose()
        }
        activeHighlighters.clear()
    }

    private fun releaseViewer() {
        diffHighlightTimer?.stop()
        diffHighlightTimer = null
        clearHighlighters()
        activeViewerKey = null
        activeEditor?.let { editor ->
            activeEditor = null
            if (!editor.isDisposed) EditorFactory.getInstance().releaseEditor(editor)
        }
        activeDiffEditor?.let { diffEditor ->
            activeDiffEditor = null
            Disposer.dispose(diffEditor)
        }
    }

    override fun dispose() {
        releaseViewer()
    }

    private inner class TreeRenderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(
            tree: JTree,
            value: Any?,
            selected: Boolean,
            expanded: Boolean,
            leaf: Boolean,
            row: Int,
            hasFocus: Boolean,
        ) {
            val node = value as? DefaultMutableTreeNode ?: return
            when (val obj = node.userObject) {
                is ErrorDirectoryNode -> {
                    icon = AllIcons.Nodes.Folder
                    append(obj.label, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    append("  ${obj.rangeCount}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                is ErrorFileNode -> {
                    icon = FileTypeManager.getInstance().getFileTypeByFileName(obj.label).icon
                    append(obj.label, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    append("  ${obj.rangeCount}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                is RangeItem -> {
                    icon = iconForKind(obj.range.kind)
                    append(formatLineSpan(obj.range), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    append(" [${obj.range.label}]", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    if (content?.isDiff == true && obj.range.inDiff) {
                        append(" [diff]", DIFF_TAG_ATTRIBUTES)
                    }
                    if (obj.range.summary.isNotEmpty()) {
                        append("  ${obj.range.summary}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                }
            }
        }
    }

    companion object {
        private const val SNIPPET_CONTEXT_LINES = 5

        private val DIFF_TAG_ATTRIBUTES = SimpleTextAttributes(
            SimpleTextAttributes.STYLE_BOLD,
            JBColor(Color(0x2E, 0x7D, 0x32), Color(0x6A, 0xBF, 0x69)),
        )

        private val PASSIVE_BG = JBColor(Color(0xFF, 0xF3, 0xC4, 140), Color(0x4E, 0x43, 0x24, 160))
        private val ACTIVE_BG = JBColor(Color(0xFF, 0xD5, 0x4F, 190), Color(0x6B, 0x54, 0x1E, 210))

        private fun passiveHighlightAttributes(): TextAttributes =
            EditorColorsManager.getInstance().globalScheme.getAttributes(EditorColors.SEARCH_RESULT_ATTRIBUTES)
                ?: TextAttributes().apply { backgroundColor = PASSIVE_BG }

        private fun activeHighlightAttributes(): TextAttributes =
            EditorColorsManager.getInstance().globalScheme.getAttributes(EditorColors.TEXT_SEARCH_RESULT_ATTRIBUTES)
                ?: TextAttributes().apply { backgroundColor = ACTIVE_BG }

        private fun formatLineSpan(range: ErrorHandlingRange): String =
            if (range.startLine == range.endLine) "L${range.startLine}" else "L${range.startLine}–${range.endLine}"

        private fun iconForKind(kind: ErrorHandlingKind) = when (kind) {
            ErrorHandlingKind.TRY_CATCH -> AllIcons.Nodes.ExceptionClass
            ErrorHandlingKind.THROW_RAISE -> AllIcons.General.Warning
            ErrorHandlingKind.PANIC_RECOVER -> AllIcons.General.Error
            ErrorHandlingKind.ERROR_CHECK -> AllIcons.Actions.Checked
            ErrorHandlingKind.RESULT_OPTION -> AllIcons.Nodes.Type
            ErrorHandlingKind.ASSERTION -> AllIcons.General.InspectionsOK
        }
    }
}
