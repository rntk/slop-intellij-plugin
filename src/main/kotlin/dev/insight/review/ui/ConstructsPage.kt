package dev.insight.review.ui

import com.intellij.diff.tools.fragmented.UnifiedDiffViewer
import com.intellij.diff.tools.util.base.DiffViewerBase
import com.intellij.diff.tools.util.base.DiffViewerListener
import com.intellij.diff.util.Side
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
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
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.RawProgressReporter
import com.intellij.platform.util.progress.reportRawProgress
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.SourceSide
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.projectContextTools
import dev.insight.codereview.CodeExclusions
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.context.installContextKeys
import dev.insight.core.describeFailure
import dev.insight.core.runCatchingReported
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.configuredDecisions
import dev.insight.diff.DiffFileEditor
import dev.insight.diff.ReviewFile
import dev.insight.llm.CompletionFn
import dev.insight.review.PatchSource
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCodeNavigation
import dev.insight.review.ReviewSource
import dev.insight.review.SummaryNode
import dev.insight.review.constructs.ConstructChatScope
import dev.insight.review.constructs.ConstructChatTarget
import dev.insight.review.constructs.ConstructDirectoryNode
import dev.insight.review.constructs.ConstructExportContext
import dev.insight.review.constructs.ConstructExportEntry
import dev.insight.review.constructs.ConstructExportFormat
import dev.insight.review.constructs.ConstructFileNode
import dev.insight.review.constructs.ConstructIgnore
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.ConstructRanker
import dev.insight.review.constructs.ConstructRankingCache
import dev.insight.review.constructs.ConstructReport
import dev.insight.review.constructs.ConstructResult
import dev.insight.review.constructs.ConstructSearch
import dev.insight.review.constructs.ConstructSearchField
import dev.insight.review.constructs.ConstructSide
import dev.insight.review.constructs.ConstructSnippet
import dev.insight.review.constructs.ConstructTreeNode
import dev.insight.review.constructs.FileConstructs
import dev.insight.review.constructs.RankCase
import dev.insight.review.constructs.buildConstructTree
import dev.insight.review.constructs.buildRankCase
import dev.insight.review.constructs.constructChatBackend
import dev.insight.review.constructs.constructChatText
import dev.insight.review.constructs.constructChatWelcome
import dev.insight.review.constructs.extractSnippet
import dev.insight.review.constructs.formatConstructExport
import dev.insight.review.constructs.normalizeRankQuestion
import dev.insight.review.constructs.rankCaseId
import dev.insight.review.constructs.suggestedExportFileName
import dev.insight.review.wall.WallChatPanel
import dev.insight.review.wall.WallChats
import dev.insight.review.wall.releaseInactive
import dev.insight.settings.ChatSettings
import dev.insight.settings.PreferenceKeys
import dev.insight.settings.configuredChatBudget
import dev.insight.ui.firstFocus
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.notifyWorkbench
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Files
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JCheckBoxMenuItem
import javax.swing.JComponent
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JSlider
import javax.swing.JToggleButton
import javax.swing.JTree
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.ToolTipManager
import javax.swing.event.DocumentEvent
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel
import com.intellij.openapi.util.Pair as JBPair

/** Snapshot passed from a review tab to [ConstructsPage]. */
internal data class ConstructsCard(
    val files: List<ReviewSource>,
    val result: ConstructResult,
    val isDiff: Boolean,
    val revision: Int,
) {
    /** First file per path, built on first lookup; not part of equality. */
    val filesByPath: Map<String, ReviewSource> by lazy {
        HashMap<String, ReviewSource>(files.size * 2).also { map -> for (file in files) map.putIfAbsent(file.path, file) }
    }
}

internal enum class ConstructViewMode(
    val label: String,
) {
    DIFF("Diff"),
    FULL_FILE("Full file"),
    SNIPPET("Snippet"),
    ;

    override fun toString(): String = label
}

/**
 * Constructs view: a filter bar (kinds, paths, changed lines, search, and an optional yes/no rank question) whose
 * result every tab and Export share, over three tabs:
 * - Browse: the occurrence list beside a source/snippet/diff viewer with Prev/Next and a docked chat.
 * - Answers: one LLM answer per occurrence ([ConstructAnswersTab]).
 * - Topics: occurrences grouped into topics ([ConstructTopicsTab]).
 */
internal class ConstructsPage(
    private val project: Project?,
    private val onClose: () -> Unit,
    private val onOpenInEditor: (path: String, line: Int) -> Unit,
    private val decisions: suspend () -> DecisionFn? = { configuredDecisions() },
    private val completion: suspend () -> CompletionFn? = { ChatSettings.getInstance().deferredCompletion() },
    private val openOnCanvas: ((SummaryNode) -> Unit)? = null,
    private val openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    private val reviewDestinations: () -> Map<ReviewDestination, () -> Unit> = { emptyMap() },
    private val summaryActions: ContextSummaryActions? = null,
    private val chatTools: () -> List<ChatTool> = { project?.let(::projectContextTools).orEmpty() },
) : Disposable {
    /** Marker card class so [NoteCanvas] gives this splitter page the full viewport without outer scrollbars. */
    internal class Card : JPanel(BorderLayout())

    internal data class RangeItem(
        val file: FileConstructs,
        val range: ConstructRange,
        val globalIndex: Int,
        /** Probability that the asked question holds, shown while a rank question filters. */
        val score: Double? = null,
        /** True in the flat ranked list, where no file node names the file. */
        val showPath: Boolean = false,
    )

    private data class ViewerKey(
        val path: String,
        val side: ConstructSide,
        val mode: ConstructViewMode,
        val revision: Int,
        val snippetRange: IntRange?,
    )

    private var content: ConstructsCard? = null
    private var filteredReport: ConstructReport? = null
    private var flatItems: List<RangeItem> = emptyList()
    private var selectedIndex: Int = -1
    private var syncingSelection = false
    private var syncingMode = false
    private var selectionChangedByPress = false
    private var userChosenMode: ConstructViewMode? = null
    private var activeIgnore: ConstructIgnore = ConstructIgnore.NONE
    private var activeSearch: ConstructSearch = ConstructSearch.NONE
    private var syncingSearchText = false
    private var syncingIgnoreText = false
    private var disposed = false

    private val summaryLabel =
        JBLabel("Constructs").apply {
            name = "constructs-summary"
            font = JBFont.label().asBold()
        }

    /** Multi-select chooser of construct categories and kinds; starts with the error-handling category. */
    internal val kindChooser = ConstructKindChooser { rebuildTreeAndSelection() }

    internal val kindFilterButton: JButton get() = kindChooser.button

    internal val changedOnlyCheckBox =
        JBCheckBox("Changed lines only").apply {
            name = "constructs-changed-only"
            toolTipText = "Show only construct occurrences touching added or modified diff lines"
            isVisible = false
            addActionListener {
                if (!syncingSelection) rebuildTreeAndSelection()
            }
        }

    internal val ignorePatternsArea =
        JBTextArea(3, 40).apply {
            name = "constructs-ignore-patterns"
            font = JBFont.regular()
            emptyText.text = "e.g. test/, *Test.kt, legacy-module/, **/__tests__/**"
            toolTipText = "<html>Gitignore-style patterns (one per line or comma-separated; <code>#</code> for comments):<br>" +
                "<code>test/</code> or <code>legacy-module/</code> ignores a folder or module at any depth;<br>" +
                "<code>*Test.kt</code> or <code>*.spec.ts</code> ignores matching file names;<br>" +
                "<code>src/test/**</code> or <code>**/__tests__/**</code> matches paths.<br>" +
                "Hidden paths are left out of every tab, ranking, and export.</html>"
            document.addDocumentListener(
                object : DocumentAdapter() {
                    override fun textChanged(e: DocumentEvent) {
                        if (!syncingIgnoreText) onIgnoreTextChanged()
                    }
                },
            )
        }

    internal val clearIgnoreButton =
        JButton("Clear").apply {
            name = "constructs-ignore-clear"
            toolTipText = "Clear all ignore patterns"
            isEnabled = false
            addActionListener { ignorePatternsArea.text = "" }
        }

    internal val ignoreConstructLabel =
        JBLabel().apply {
            name = "constructs-ignore-error"
            foreground = NamedColorUtil.getErrorForeground()
            isVisible = false
        }

    internal val ignorePanel: JPanel =
        JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            name = "constructs-ignore-panel"
            isVisible = false
            border =
                JBUI.Borders.compound(
                    JBUI.Borders.customLineTop(JBColor.border()),
                    JBUI.Borders.empty(6, 0, 2, 0),
                )
            add(
                JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    isOpaque = false
                    add(
                        JBLabel("Ignore patterns (gitignore-style, one per line or comma-separated)").apply {
                            foreground = UIUtil.getContextHelpForeground()
                            font = JBFont.small()
                        },
                        BorderLayout.WEST,
                    )
                    add(clearIgnoreButton, BorderLayout.EAST)
                },
                BorderLayout.NORTH,
            )
            add(JBScrollPane(ignorePatternsArea), BorderLayout.CENTER)
            add(ignoreConstructLabel, BorderLayout.SOUTH)
        }

    /** Debounces typing in [searchField] so source searches don't run on every keystroke. */
    private val searchDebounce = Timer(SEARCH_DEBOUNCE_MS) { applySearch() }.apply { isRepeats = false }

    internal val searchField =
        SearchTextField(false).apply {
            name = "constructs-search"
            textEditor.emptyText.text = "Search occurrences (fuzzy; -word excludes)"
            textEditor.toolTipText = "<html>Every word must match the fields chosen on the right, as a substring, " +
                "as letters of one word in order (<code>ioex</code> for <code>IOException</code>), or with one typo.<br>" +
                "A word starting with <code>-</code> hides occurrences containing it.<br>" +
                "Hidden occurrences are left out of every tab, ranking, and export.</html>"
            addDocumentListener(
                object : DocumentAdapter() {
                    override fun textChanged(e: DocumentEvent) {
                        if (!syncingSearchText) searchDebounce.restart()
                    }
                },
            )
        }

    internal val searchFieldsButton =
        JButton(searchFieldsText(ConstructSearchField.DEFAULT), AllIcons.General.ArrowDown).apply {
            name = "constructs-search-fields"
            toolTipText = "Choose where the search looks: construct, code line, source, or path"
            horizontalTextPosition = SwingConstants.LEADING
            addActionListener { searchFieldsMenu().show(this, 0, height) }
        }

    internal fun searchFieldsMenu(): JPopupMenu =
        JPopupMenu().apply {
            for (field in ConstructSearchField.entries) {
                add(
                    JCheckBoxMenuItem(field.label, field in activeSearch.fields).apply {
                        toolTipText = field.description
                        addActionListener {
                            val fields = if (isSelected) activeSearch.fields + field else activeSearch.fields - field
                            setSearch(searchField.text, fields)
                        }
                    },
                )
            }
        }

    private val searchRow: JPanel =
        JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            name = "constructs-search-row"
            isOpaque = false
            add(searchField, BorderLayout.CENTER)
            add(searchFieldsButton, BorderLayout.EAST)
        }

    internal val ignoreToggleButton =
        JToggleButton(pathsButtonText(0), AllIcons.General.Filter).apply {
            name = "constructs-ignore-toggle"
            toolTipText = "Hide tests, files, folders, or modules with gitignore-style patterns. " +
                "Hidden paths are left out of every tab, ranking, and export."
            addActionListener {
                ignorePanel.isVisible = isSelected
                card.revalidate()
                card.repaint()
                if (isSelected) ignorePatternsArea.requestFocusInWindow()
            }
        }

    internal val exportButton =
        JButton("Export", AllIcons.ToolbarDecorator.Export).apply {
            name = "constructs-export"
            toolTipText = "Copy or save the occurrences the current tab shows, with their files and line ranges"
            isEnabled = false
            addActionListener { exportMenu().show(this, 0, height) }
        }

    private val closeButton =
        InplaceButton(
            IconButton("Remove Constructs", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered),
        ) { onClose() }.apply {
            name = "constructs-close"
            cursor = Cursor.getDefaultCursor()
        }

    private val rootNode = DefaultMutableTreeNode("root")
    private val treeModel = DefaultTreeModel(rootNode)
    internal val tree =
        Tree(treeModel).apply {
            name = "constructs-tree"
            firstFocus { this }
            ToolTipManager.sharedInstance().registerComponent(this)
            isRootVisible = false
            showsRootHandles = true
            selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
            emptyText.text = "No construct occurrences found"
            cellRenderer = TreeRenderer()
            addTreeSelectionListener {
                if (syncingSelection) return@addTreeSelectionListener
                selectionChangedByPress = true
                activateNode(lastSelectedPathComponent as? DefaultMutableTreeNode)
            }
            installContextKeys(
                this,
                focusedBounds = { selectionPath?.let { getRowForPath(it) }?.takeIf { it >= 0 }?.let { getRowBounds(it) } },
                showMenu = { at -> keyboardTreeMenu(at)?.show(this, at.originalPoint.x, at.originalPoint.y) },
                showPicker = { at -> keyboardTreeMenu(at)?.runContextItem(this, at.originalPoint.x, at.originalPoint.y) },
            )
            addMouseListener(
                object : MouseAdapter() {
                    override fun mousePressed(e: MouseEvent) {
                        selectionChangedByPress = false
                        if (e.isPopupTrigger) showTreeContextMenu(e)
                    }

                    override fun mouseReleased(e: MouseEvent) {
                        if (e.isPopupTrigger) showTreeContextMenu(e)
                    }

                    override fun mouseClicked(e: MouseEvent) {
                        // Clicking the already-selected node fires no selection event; re-scroll to its range anyway.
                        if (!SwingUtilities.isLeftMouseButton(e) || selectionChangedByPress) return
                        val path = getPathForLocation(e.x, e.y) ?: return
                        if (!isPathSelected(path)) return
                        activateNode(path.lastPathComponent as? DefaultMutableTreeNode)
                    }
                },
            )
        }

    private val selectionLabel =
        JBLabel("No selection").apply {
            name = "constructs-selection"
            foreground = UIUtil.getContextHelpForeground()
        }

    internal val prevButton =
        JButton(AllIcons.Actions.PreviousOccurence).apply {
            name = "constructs-prev"
            toolTipText = "Previous occurrence"
            accessibleContext.accessibleName = toolTipText
            isEnabled = false
            addActionListener { step(-1) }
        }

    internal val nextButton =
        JButton(AllIcons.Actions.NextOccurence).apply {
            name = "constructs-next"
            toolTipText = "Next occurrence"
            accessibleContext.accessibleName = toolTipText
            isEnabled = false
            addActionListener { step(1) }
        }

    private val viewModeModel = DefaultComboBoxModel<ConstructViewMode>()
    internal val viewModeCombo =
        ComboBox(viewModeModel).apply {
            name = "constructs-view-mode"
            toolTipText = "Switch between diff, full file, and snippet view"
            addActionListener {
                if (syncingMode) return@addActionListener
                val chosen = selectedItem as? ConstructViewMode ?: return@addActionListener
                userChosenMode = chosen
                renderSelectedRange()
            }
        }

    internal val openEditorButton =
        JButton(AllIcons.Actions.EditSource).apply {
            name = "constructs-open-editor"
            toolTipText = "Open in Editor at the selected line"
            accessibleContext.accessibleName = toolTipText
            isEnabled = false
            addActionListener {
                currentItem()?.let { item -> onOpenInEditor(item.file.path, item.range.startLine) }
            }
        }

    /** Opens the interactive chat about the selected occurrence or its whole file, docked beside the source. */
    internal val chatButton =
        JButton("Chat", AllIcons.Toolwindows.ToolWindowMessages).apply {
            name = "constructs-chat"
            toolTipText = "Chat with the LLM about the selected occurrence or its whole file"
            isVisible = project != null
            isEnabled = false
            addActionListener { chatMenu()?.show(this, 0, height) }
        }

    /** The Chat button's menu for the selected occurrence, or null without a selection. */
    internal fun chatMenu(): JPopupMenu? {
        val item = currentItem() ?: return null
        return JPopupMenu().apply {
            add(
                JMenuItem("Chat about this occurrence", AllIcons.Toolwindows.ToolWindowMessages).apply {
                    name = "constructs-chat-occurrence"
                    addActionListener { openChat(ConstructChatScope.Occurrence(item.file, item.range)) }
                },
            )
            add(
                JMenuItem("Chat about this file", AllIcons.Toolwindows.ToolWindowMessages).apply {
                    name = "constructs-chat-file"
                    addActionListener { openChat(ConstructChatScope.File(item.file)) }
                },
            )
            if (shownChatKey != null) {
                addSeparator()
                add(
                    JMenuItem("Close chat", AllIcons.Actions.Close).apply {
                        name = "constructs-chat-close"
                        addActionListener { hideChat() }
                    },
                )
            }
        }
    }

    private val viewerHost =
        JPanel(BorderLayout()).apply {
            name = "constructs-viewer-host"
        }

    // Docked LLM chat: scoped to either the selected occurrence or its file, with project read/list tools.
    private val chatScope = lazy { uiCoroutineScope(project) }
    private val chatScopes = LinkedHashMap<String, ConstructChatScope>()
    private val chats =
        lazy {
            project?.let { p ->
                WallChats(
                    project = p,
                    scope = chatScope.value,
                    backend = ::chatBackend,
                    welcome = { key -> chatScopes[key]?.let(::constructChatWelcome) ?: "Ask about these constructs." },
                    subject = { key -> chatScopes[key]?.subject ?: key },
                )
            }
        }
    private val chatPanels = HashMap<String, WallChatPanel>()
    private var shownChatKey: String? = null
    private val chatTitle =
        JBLabel().apply {
            name = "constructs-chat-title"
            font = JBFont.label().asBold()
            border = JBUI.Borders.empty(6, 10, 0, 10)
        }
    private val chatDock =
        JPanel(BorderLayout()).apply {
            name = "constructs-chat-dock"
            minimumSize = Dimension(JBUI.scale(260), 0)
            add(chatTitle, BorderLayout.NORTH)
        }
    private val viewerSplit =
        JBSplitter(false, 0.58f).apply {
            firstComponent = viewerHost
        }

    private var activeViewerKey: ViewerKey? = null
    private var activeEditor: EditorEx? = null
    private var activeDiffEditor: DiffFileEditor? = null
    private val activeHighlighters = mutableListOf<RangeHighlighter>()
    private val emptyViewerLabel =
        JBLabel("Select an occurrence on the left to inspect its source.", SwingConstants.CENTER).apply {
            foreground = UIUtil.getContextHelpForeground()
        }

    // Rank filter: score occurrences against a yes/no question with the Decisions API; answers are cached per question.
    private val rankingScope = lazy { uiCoroutineScope(project) }
    private val rankingCache = ConstructRankingCache()
    private var rankingJob: Job? = null

    /** The question whose cached scores filter the tree; null until one is asked. */
    private var askedQuestion: String? = null
    private var rankingProgress: Pair<Int, Int>? = null
    private val rankingFailures = LinkedHashMap<String, String>()
    private var rankingNotice: String? = null
    private var rankingRun = 0

    /** Set when a ranking batch arrived while [rankingRefresh] held the tree rebuild back. */
    private var rankingRefreshPending = false

    /** Throttles the tree rebuilds of a ranking run, as each saved batch rebuilds the tree, to one per [RANKING_REFRESH_MS]. */
    private val rankingRefresh =
        Timer(RANKING_REFRESH_MS) { event ->
            if (rankingRefreshPending && !disposed) {
                rankingRefreshPending = false
                rebuildTreeAndSelection()
            } else {
                (event.source as Timer).stop()
            }
        }

    /** Rebuilds the tree after a ranking batch: at once, then at most once per [RANKING_REFRESH_MS] while batches keep coming. */
    private fun refreshRankingTree() {
        if (rankingRefresh.isRunning) {
            rankingRefreshPending = true
        } else {
            rebuildTreeAndSelection()
            rankingRefresh.start()
        }
    }

    private fun stopRankingRefresh() {
        rankingRefresh.stop()
        rankingRefreshPending = false
    }

    /**
     * Occurrences scored one at a time for the asked question: the requests in flight, and failures with their reason. Both
     * belong to [askedQuestion] only; [stopScoring] drops them when the question changes or is cleared.
     */
    private val scoringJobs = HashMap<Pair<String, ConstructRange>, Job>()
    private val scoringFailures = HashMap<Pair<String, ConstructRange>, String>()

    /** Counts for the asked question within the current kind and diff filter. */
    private var askStats: ConstructAskStats? = null

    internal val questionField =
        JBTextField().apply {
            name = "constructs-question"
            emptyText.text = "Yes/no question, e.g. Is the caught exception ignored?"
            toolTipText = "Scored once per occurrence; only occurrences likely to be a yes stay in every tab"
            addActionListener { rankOrStop() }
        }

    internal val rankButton =
        JButton("Rank").apply {
            name = "constructs-rank"
            toolTipText = "Score every occurrence in the current filters against the question"
            addActionListener { rankOrStop() }
        }

    internal val clearRankButton =
        JButton("Clear", AllIcons.Actions.Close).apply {
            name = "constructs-rank-clear"
            toolTipText = "Stop filtering by the question; scores stay cached if you rank with it again"
            isEnabled = false
            addActionListener { clearRank() }
        }

    internal val thresholdSlider =
        JSlider(0, 100, DEFAULT_THRESHOLD).apply {
            name = "constructs-threshold"
            toolTipText = "Keep occurrences whose probability of a yes is at least this value"
            addChangeListener {
                thresholdLabel.text = "≥ $value%"
                updateRankToggleText()
                if (isRankActive()) rebuildTreeAndSelection()
            }
        }

    private val thresholdPanel = ThresholdSliderPanel(thresholdSlider)

    private val thresholdLabel =
        JBLabel("≥ $DEFAULT_THRESHOLD%").apply {
            name = "constructs-threshold-label"
            preferredSize = Dimension(JBUI.scale(44), preferredSize.height)
        }

    internal val rankingStatusLabel =
        JBLabel().apply {
            name = "constructs-ranking-status"
            foreground = UIUtil.getContextHelpForeground()
            setAllowAutoWrapping(true)
            setCopyable(true)
        }

    /** Inline rank editor under the filter bar: question, threshold, and progress. */
    internal val rankPanel: JPanel by lazy { buildRankPanel() }

    internal val rankToggleButton =
        JToggleButton(rankButtonText(null, DEFAULT_THRESHOLD), AllIcons.Actions.Find).apply {
            name = "constructs-rank-toggle"
            toolTipText = "Filter by a yes/no question: the LLM scores each occurrence and every tab keeps the likely yeses"
            addActionListener {
                rankPanel.isVisible = isSelected
                card.revalidate()
                card.repaint()
                if (isSelected) questionField.requestFocusInWindow()
            }
        }

    /** List order while a rank filter is active. */
    internal enum class ListOrder(
        val label: String,
    ) {
        SCORE("By score"),
        FOLDERS("By folder"),
        ;

        override fun toString(): String = label
    }

    internal val listOrderCombo =
        ComboBox(ListOrder.entries.toTypedArray()).apply {
            name = "constructs-list-order"
            toolTipText = "Order ranked occurrences by score or group them by folder"
            isVisible = false
            addActionListener { if (isRankActive()) rebuildTreeAndSelection() }
        }

    private val listCountLabel =
        JBLabel().apply {
            name = "constructs-list-count"
            foreground = UIUtil.getContextHelpForeground()
        }

    private val treeScroll = JBScrollPane(tree)

    // Topics tab: the model classifies each site in the current filter into a hierarchical topic.
    internal val topicsTab =
        ConstructTopicsTab(
            project,
            onOpenInEditor,
            ::revealSite,
            completion,
            openOnCanvas = openOnCanvas,
            openOnWall = openOnWall,
            reviewDestinations = reviewDestinations,
            summaryActions = summaryActions,
            onChatOccurrence =
                if (project != null) {
                    { file, range ->
                        revealSite(file.path, range)
                        openChat(ConstructChatScope.Occurrence(file, range))
                    }
                } else {
                    null
                },
        )

    // Answers tab: asks the LLM separately about each filtered site and lets readers continue per-item chats.
    internal val chatsTab =
        ConstructAnswersTab(
            project,
            onOpenInEditor,
            ::revealSite,
            completion,
            chatTools,
            ConstructContextHost(openOnCanvas, openOnWall, reviewDestinations, summaryActions),
        )

    internal val mainTabs = JBTabbedPane().apply { name = "constructs-main-tabs" }

    val card: JPanel =
        Card().apply {
            name = "constructs"
            preferredSize = Dimension(JBUI.scale(720), JBUI.scale(480))
            add(buildHeader(), BorderLayout.NORTH)
            val leftColumn =
                JPanel(BorderLayout()).apply {
                    name = "constructs-list"
                    border = JBUI.Borders.customLineRight(JBColor.border())
                    minimumSize = Dimension(JBUI.scale(180), 0)
                    add(buildListHeader(), BorderLayout.NORTH)
                    add(treeScroll, BorderLayout.CENTER)
                }
            val rightColumn =
                JPanel(BorderLayout()).apply {
                    minimumSize = Dimension(JBUI.scale(260), 0)
                    add(buildToolbar(), BorderLayout.NORTH)
                    viewerHost.add(emptyViewerLabel, BorderLayout.CENTER)
                    add(viewerSplit, BorderLayout.CENTER)
                }
            val splitter =
                JBSplitter(false, 0.30f).apply {
                    firstComponent = leftColumn
                    secondComponent = rightColumn
                }
            mainTabs.addTab("Browse", splitter)
            mainTabs.setToolTipTextAt(0, "List the occurrences and read each one in its source")
            mainTabs.addTab("Answers", chatsTab.component)
            mainTabs.setToolTipTextAt(1, "Ask one question about every occurrence and read the LLM's answer for each")
            mainTabs.addTab("Topics", topicsTab.component)
            mainTabs.setToolTipTextAt(2, "Group the occurrences into topics with the LLM")
            chatsTab.onVisibleCasesChanged = { if (isChatsActive()) updateExportEnabled() }
            mainTabs.addChangeListener {
                syncTopics()
                syncChats()
                updateExportEnabled()
            }
            add(mainTabs, BorderLayout.CENTER)
        }

    internal fun isTopicsActive(): Boolean = mainTabs.selectedComponent === topicsTab.component

    internal fun isChatsActive(): Boolean = mainTabs.selectedComponent === chatsTab.component

    /** Passes the scan and the current filters, including the rank filter, to the Topics tab while it is shown. */
    private fun syncTopics() {
        if (!isTopicsActive()) return
        val ready = content?.result as? ConstructResult.Ready
        topicsTab.update(ready?.report?.filtered(ignore = activeIgnore), filteredReport, content?.files.orEmpty())
    }

    /** Passes the current filtered scan, including the rank filter, and sources to the Answers tab while it is shown. */
    private fun syncChats() {
        if (!isChatsActive()) return
        val cardContent = content
        val ready = cardContent?.result as? ConstructResult.Ready
        chatsTab.update(filteredReport, cardContent?.files.orEmpty(), cardContent?.isDiff == true, ready?.report)
    }

    /** Shows the occurrence at [path] and [range] in the Browse tab, when the current filters list it. */
    private fun revealSite(
        path: String,
        range: ConstructRange,
    ) {
        mainTabs.selectedIndex = 0
        val index = flatItems.indexOfFirst { it.file.path == path && it.range == range }
        if (index >= 0) selectFlatIndex(index, syncTree = true)
    }

    /**
     * Header: the result count with Export, then one filter bar whose filters apply to every tab and to Export,
     * then the expandable path and rank editors.
     */
    private fun buildHeader(): JComponent =
        JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            border =
                JBUI.Borders.compound(
                    JBUI.Borders.customLineBottom(JBColor.border()),
                    JBUI.Borders.empty(6, 10, 6, 8),
                )
            val topBar =
                JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    isOpaque = false
                    add(summaryLabel, BorderLayout.WEST)
                    val controls =
                        JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
                            isOpaque = false
                            add(exportButton)
                            add(closeButton)
                        }
                    add(controls, BorderLayout.EAST)
                }
            add(topBar, BorderLayout.NORTH)
            val filterBar =
                JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                    name = "constructs-filter-bar"
                    isOpaque = false
                    add(
                        JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                            isOpaque = false
                            add(kindChooser.button)
                            add(ignoreToggleButton)
                            add(changedOnlyCheckBox)
                        },
                        BorderLayout.WEST,
                    )
                    add(searchRow, BorderLayout.CENTER)
                    add(rankToggleButton, BorderLayout.EAST)
                }
            add(
                JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                    isOpaque = false
                    add(filterBar, BorderLayout.NORTH)
                    add(ignorePanel, BorderLayout.CENTER)
                    add(rankPanel, BorderLayout.SOUTH)
                },
                BorderLayout.CENTER,
            )
        }

    init {
        val saved =
            project
                ?.let {
                    PropertiesComponent
                        .getInstance(
                            it,
                        ).getValue(PreferenceKeys.CONSTRUCT_IGNORE_PATTERNS, "")
                }.orEmpty()
        if (saved.isNotBlank()) {
            syncingIgnoreText = true
            try {
                ignorePatternsArea.text = saved
            } finally {
                syncingIgnoreText = false
            }
            activeIgnore = runCatching { ConstructIgnore.parse(saved) }.getOrDefault(ConstructIgnore.NONE)
            clearIgnoreButton.isEnabled = true
            ignoreToggleButton.text = pathsButtonText(activeIgnore.size)
        }
    }

    private fun buildToolbar(): JComponent =
        JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border =
                JBUI.Borders.compound(
                    JBUI.Borders.customLineBottom(JBColor.border()),
                    JBUI.Borders.empty(4, 8, 4, 8),
                )
            add(selectionLabel, BorderLayout.CENTER)
            val nav =
                JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                    isOpaque = false
                    add(prevButton)
                    add(nextButton)
                    add(viewModeCombo)
                    add(chatButton)
                    add(openEditorButton)
                }
            add(nav, BorderLayout.EAST)
        }

    /** Count and order above the occurrence list. */
    private fun buildListHeader(): JComponent =
        JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            border =
                JBUI.Borders.compound(
                    JBUI.Borders.customLineBottom(JBColor.border()),
                    JBUI.Borders.empty(4, 8),
                )
            add(listCountLabel, BorderLayout.CENTER)
            add(listOrderCombo, BorderLayout.EAST)
        }

    private fun buildRankPanel(): JPanel =
        JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            name = "constructs-rank-panel"
            isOpaque = false
            isVisible = false
            border =
                JBUI.Borders.compound(
                    JBUI.Borders.customLineTop(JBColor.border()),
                    JBUI.Borders.empty(6, 0, 2, 0),
                )
            add(
                JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    isOpaque = false
                    add(
                        JBLabel("Rank by a yes/no question (scored by the LLM; every tab and Export keep only likely yeses)").apply {
                            foreground = UIUtil.getContextHelpForeground()
                            font = JBFont.small()
                        },
                        BorderLayout.WEST,
                    )
                },
                BorderLayout.NORTH,
            )
            add(
                JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                    isOpaque = false
                    add(
                        JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                            isOpaque = false
                            add(questionField, BorderLayout.CENTER)
                            add(
                                JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                                    isOpaque = false
                                    add(rankButton)
                                    add(clearRankButton)
                                },
                                BorderLayout.EAST,
                            )
                        },
                        BorderLayout.NORTH,
                    )
                    add(
                        JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                            isOpaque = false
                            add(JBLabel("Threshold"), BorderLayout.WEST)
                            add(thresholdPanel, BorderLayout.CENTER)
                            add(thresholdLabel, BorderLayout.EAST)
                        },
                        BorderLayout.CENTER,
                    )
                },
                BorderLayout.CENTER,
            )
            add(rankingStatusLabel, BorderLayout.SOUTH)
        }

    /** True while a question filters the occurrences in every tab. */
    internal fun isRankActive(): Boolean = askedQuestion != null

    /** Stops filtering by the question; cached scores are kept for when it is ranked again. */
    internal fun clearRank() {
        rankingJob?.cancel()
        rankingRun++
        rankingJob = null
        stopRankingRefresh()
        rankingProgress = null
        askedQuestion = null
        rankingFailures.clear()
        stopScoring()
        rankingNotice = null
        rebuildTreeAndSelection()
    }

    private fun updateRankToggleText() {
        rankToggleButton.text = rankButtonText(askedQuestion, thresholdSlider.value)
        rankToggleButton.toolTipText =
            askedQuestion?.let { "Ranked by “$it”, keeping occurrences ≥ ${thresholdSlider.value}%. Click to edit." }
                ?: "Filter by a yes/no question: the LLM scores each occurrence and every tab keeps the likely yeses"
        clearRankButton.isEnabled = askedQuestion != null
    }

    internal fun threshold(): Double = thresholdSlider.value / 100.0

    private fun rankOrStop() {
        if (rankingJob?.isActive == true) {
            rankingJob?.cancel()
            return
        }
        rank(questionField.text)
    }

    /**
     * Ranks every occurrence in the current filters against [question], which then filters every tab. Cached scores are
     * reused, so only new cases are sent; the list updates as each request returns.
     */
    internal fun rank(question: String) {
        val normalized = normalizeRankQuestion(question)
        if (normalized.isEmpty()) {
            rankingNotice = "Type a question first."
            updateRankingStatus()
            return
        }
        rankingJob?.cancel()
        askedQuestion = normalized
        rankingFailures.clear()
        stopScoring()
        rankingNotice = null
        val cardContent = content
        val report = baseFilteredReport()
        if (cardContent == null || report == null) {
            rankingNotice = "Wait for the scan to finish, then rank."
            rebuildTreeAndSelection()
            return
        }
        val cached = rankingCache.scores(normalized)
        val files = cardContent.files
        val run = ++rankingRun

        fun current() = run == rankingRun
        rankingProgress = 0 to 0
        rebuildTreeAndSelection()
        rankingJob =
            rankingScope.value.launch {
                suspend fun rankPending(progress: RawProgressReporter?) {
                    progress?.text("Preparing cases…")
                    val pending: List<RankCase> =
                        withContext(Dispatchers.Default) {
                            val context = currentCoroutineContext()
                            val sources = files.associateBy { it.path }
                            report.files.flatMap { file ->
                                file.ranges.mapNotNull { range ->
                                    context.ensureActive()
                                    val text = sourceText(sources[file.path], range.side)
                                    if (rankCaseId(file, range, text) in cached) null else buildRankCase(file, range, text)
                                }
                            }
                        }
                    if (pending.isEmpty()) return
                    val decide = decisions()
                    if (decide == null) {
                        if (current()) rankingNotice = "The Decisions API is not configured. Set it up in Insight Chat settings."
                        return
                    }
                    progress?.text("Ranking occurrences…")
                    progress?.fraction(0.0)
                    if (current()) {
                        rankingProgress = 0 to pending.size
                        updateRankingStatus()
                    }
                    var done = 0
                    ConstructRanker(decide).rank(normalized, pending) { result ->
                        currentCoroutineContext().ensureActive()
                        if (!current()) return@rank
                        rankingCache.record(normalized, result.scores)
                        rankingFailures.putAll(result.failures)
                        done += result.scores.size + result.failures.size
                        progress?.fraction(done.toDouble() / pending.size)
                        rankingProgress = done to pending.size
                        refreshRankingTree()
                    }
                }

                try {
                    if (project == null) {
                        rankPending(null)
                    } else {
                        withBackgroundProgress(project, "Ranking construct occurrences", cancellable = true) {
                            reportRawProgress { rankPending(it) }
                        }
                    }
                } catch (e: CancellationException) {
                    if (current()) rankingNotice = "Stopped. Rank again to score the remaining cases."
                    throw e
                } finally {
                    if (current()) {
                        rankingProgress = null
                        rankingJob = null
                        stopRankingRefresh()
                        rebuildTreeAndSelection()
                    }
                }
            }
        updateRankingStatus()
    }

    /** Cancels the single-occurrence scoring requests and forgets their failures, which belong to the previous question. */
    private fun stopScoring() {
        scoringJobs.values.forEach { it.cancel() }
        scoringJobs.clear()
        scoringFailures.clear()
    }

    /** Recomputes the status line, the Rank/Stop button, and the rank toggle from the ranking state. */
    private fun updateRankingStatus() {
        val running = rankingJob?.isActive == true
        rankButton.text = if (running) "Stop" else "Rank"
        updateRankToggleText()
        rankingStatusLabel.text =
            constructRankingStatus(rankingProgress, askedQuestion, askStats, thresholdSlider.value, rankingFailures.values, rankingNotice)
    }

    /** The rank question in the field, or the last one ranked when the field is empty. */
    private fun currentRankQuestion(): String = normalizeRankQuestion(questionField.text).ifEmpty { askedQuestion.orEmpty() }

    /**
     * Scores only [range] in [file] against [question] and shows the score on its row. A new question this way becomes
     * the rank filter, so the list shows the occurrences scored so far; scores cached for other occurrences are kept.
     */
    internal fun rankOccurrence(
        question: String,
        file: FileConstructs,
        range: ConstructRange,
    ) {
        val normalized = normalizeRankQuestion(question)
        if (normalized.isEmpty()) return
        val key = file.path to range
        if (normalized != askedQuestion) {
            rankingJob?.cancel()
            askedQuestion = normalized
            rankingFailures.clear()
            stopScoring()
            rankingNotice = null
        }
        if (questionField.text != normalized) questionField.text = normalized
        scoringFailures.remove(key)
        val text = sourceText(content?.filesByPath?.get(file.path), range.side)
        val case = buildRankCase(file, range, text)
        val batchWillRank = rankingJob?.isActive == true
        if (case.id in rankingCache.scores(normalized) || batchWillRank || key in scoringJobs) {
            rebuildTreeAndSelection()
            return
        }
        val job =
            rankingScope.value.launch(start = CoroutineStart.LAZY) {
                try {
                    val decide = decisions()
                    if (decide == null) {
                        scoringFailures[key] = "The Decisions API is not configured. Set it up in Insight Chat settings."
                        return@launch
                    }
                    ConstructRanker(decide).rank(normalized, listOf(case)) { result ->
                        // A request whose question was replaced or cleared is cancelled; drop a result that arrives late.
                        currentCoroutineContext().ensureActive()
                        rankingCache.record(normalized, result.scores)
                        result.failures[case.id]?.let { scoringFailures[key] = it }
                    }
                } finally {
                    if (scoringJobs[key] === coroutineContext[Job]) scoringJobs -= key
                    // Skip the refresh when cancelled: a new question or clear rebuilds itself, and disposal needs none.
                    if (isActive) rebuildTreeAndSelection()
                }
            }
        scoringJobs[key] = job
        rebuildTreeAndSelection()
        job.start()
    }

    /** Asks [question] about only [item] in the Answers tab, which it opens on the answer's card. */
    internal fun askChatsAboutOccurrence(
        question: String,
        item: RangeItem,
    ) {
        mainTabs.selectedComponent = chatsTab.component
        chatsTab.askOccurrence(question, item.file.path, item.range)
    }

    /** Adds the per-occurrence rank score (yes/no) and Answers (LLM answer) actions, each prompting for a question. */
    private fun addAskOccurrenceItems(
        menu: JPopupMenu,
        item: RangeItem,
        at: RelativePoint?,
    ) {
        menu.add(
            JMenuItem("Score with a yes/no question…", AllIcons.Actions.Find).apply {
                name = "constructs-score-occurrence"
                toolTipText = "Try a rank question on this occurrence only before ranking them all"
                addActionListener {
                    promptQuestion(
                        "Score This Occurrence",
                        "Yes/no question, e.g. Is the caught exception ignored?",
                        currentRankQuestion(),
                        at,
                    ) {
                        rankOccurrence(it, item.file, item.range)
                    }
                }
            },
        )
        menu.add(
            JMenuItem("Get an answer in Answers…", AllIcons.Toolwindows.ToolWindowMessages).apply {
                name = "constructs-ask-chats-occurrence"
                toolTipText = "Send one LLM request about this occurrence and show the answer in the Answers tab"
                addActionListener {
                    promptQuestion(
                        "Ask the LLM About This Occurrence",
                        "Question, e.g. Could this swallow an error?",
                        chatsTab.currentQuestion(),
                        at,
                    ) {
                        askChatsAboutOccurrence(it, item)
                    }
                }
            },
        )
    }

    /** Shows a one-line question popup prefilled with [initial]; Enter submits a non-blank question. */
    private fun promptQuestion(
        title: String,
        hint: String,
        initial: String,
        at: RelativePoint?,
        onSubmit: (String) -> Unit,
    ) {
        val field =
            JBTextField(initial, 42).apply {
                emptyText.text = hint
                selectAll()
            }
        val panel =
            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                border = JBUI.Borders.empty(8)
                add(field, BorderLayout.CENTER)
                add(
                    JBLabel("Enter to ask · Esc to cancel").apply {
                        foreground = UIUtil.getContextHelpForeground()
                        font = JBUI.Fonts.smallFont()
                    },
                    BorderLayout.SOUTH,
                )
            }
        val popup =
            JBPopupFactory
                .getInstance()
                .createComponentPopupBuilder(panel, field)
                .setTitle(title)
                .setRequestFocus(true)
                .setFocusable(true)
                .setMovable(true)
                .setCancelOnClickOutside(true)
                .createPopup()
        field.addActionListener {
            val question = normalizeRankQuestion(field.text)
            if (question.isEmpty()) return@addActionListener
            popup.closeOk(null)
            onSubmit(question)
        }
        if (at != null) popup.show(at) else popup.showInCenterOf(card)
    }

    fun show(next: ConstructsCard) {
        val previous = content
        if (previous == next) return
        val preserveSelection =
            previous != null &&
                previous.revision == next.revision &&
                previous.isDiff == next.isDiff &&
                previous.result == next.result
        content = next
        changedOnlyCheckBox.isVisible = next.isDiff
        if (!next.isDiff) changedOnlyCheckBox.isSelected = false
        syncViewModes(next.isDiff)
        if (preserveSelection) return

        when (val result = next.result) {
            ConstructResult.Loading -> {
                summaryLabel.text = "Constructs · Scanning files…"
                updateKindFilter(null)
                clearTree("Scanning files for constructs…")
                clearSelection()
            }
            is ConstructResult.Failed -> {
                summaryLabel.text = "Constructs · Scan failed"
                updateKindFilter(null)
                clearTree("Scan failed: ${result.message}")
                clearSelection()
            }
            is ConstructResult.Ready -> {
                updateKindFilter(unkindedReport(result.report))
                rebuildTreeAndSelection()
            }
        }
        syncTopics()
        syncChats()
    }

    internal fun currentItem(): RangeItem? = flatItems.getOrNull(selectedIndex)

    internal fun itemCount(): Int = flatItems.size

    internal fun step(delta: Int) {
        if (flatItems.isEmpty()) return
        val current = if (selectedIndex in flatItems.indices) selectedIndex else 0
        val next = Math.floorMod(current + delta, flatItems.size)
        selectFlatIndex(next, syncTree = true)
    }

    /** Shows only occurrences whose kind is in [kinds]. */
    internal fun setKindSelection(kinds: Set<ConstructKind>) = kindChooser.setSelection(kinds)

    /** Shows only [kind], or every kind when null. */
    internal fun setKindFilter(kind: ConstructKind?) = setKindSelection(kind?.let(::setOf) ?: ConstructKind.entries.toSet())

    internal fun setViewMode(mode: ConstructViewMode) {
        for (i in 0 until viewModeModel.size) {
            if (viewModeModel.getElementAt(i) == mode) {
                viewModeCombo.selectedIndex = i
                return
            }
        }
    }

    private fun syncViewModes(isDiff: Boolean) {
        val desired =
            if (isDiff) {
                listOf(ConstructViewMode.DIFF, ConstructViewMode.FULL_FILE, ConstructViewMode.SNIPPET)
            } else {
                listOf(ConstructViewMode.FULL_FILE, ConstructViewMode.SNIPPET)
            }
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

    private fun updateKindFilter(report: ConstructReport?) {
        kindChooser.updateCounts(report?.countsByKind)
    }

    internal fun setIgnorePatterns(text: String) {
        syncingIgnoreText = true
        try {
            ignorePatternsArea.text = text
        } finally {
            syncingIgnoreText = false
        }
        onIgnoreTextChanged()
    }

    private fun onIgnoreTextChanged() {
        val raw = ignorePatternsArea.text
        clearIgnoreButton.isEnabled = raw.isNotEmpty()
        val parsed =
            try {
                ConstructIgnore.parse(raw)
            } catch (e: IllegalArgumentException) {
                ignoreConstructLabel.text = e.message ?: "Invalid ignore pattern"
                ignoreConstructLabel.isVisible = true
                return
            }
        ignoreConstructLabel.isVisible = false
        ignoreConstructLabel.text = ""
        project?.let {
            PropertiesComponent.getInstance(it).setValue(PreferenceKeys.CONSTRUCT_IGNORE_PATTERNS, raw, "")
        }
        if (parsed == activeIgnore) return
        activeIgnore = parsed
        ignoreToggleButton.text = pathsButtonText(parsed.size)
        val ready = content?.result as? ConstructResult.Ready ?: return
        updateKindFilter(unkindedReport(ready.report))
        rebuildTreeAndSelection()
    }

    /** Sets the search box to [query] over [fields] and applies it at once, skipping the typing debounce. */
    internal fun setSearch(
        query: String,
        fields: Set<ConstructSearchField> = activeSearch.fields,
    ) {
        if (searchField.text != query) {
            syncingSearchText = true
            try {
                searchField.text = query
            } finally {
                syncingSearchText = false
            }
        }
        applySearch(fields)
    }

    private fun applySearch(fields: Set<ConstructSearchField> = activeSearch.fields) {
        searchDebounce.stop()
        val next = ConstructSearch(searchField.text, fields)
        searchFieldsButton.text = searchFieldsText(fields)
        if (next == activeSearch) return
        val visibleBefore = activeSearch.takeUnless { it.isEmpty }
        activeSearch = next
        // Changing only the fields of an empty search hides nothing, so there is nothing to rebuild.
        if (visibleBefore == null && next.isEmpty) return
        val ready = content?.result as? ConstructResult.Ready ?: return
        updateKindFilter(unkindedReport(ready.report))
        rebuildTreeAndSelection()
    }

    /** [report] narrowed by the ignore list and the search, before the kind and changed-lines filters. */
    private fun unkindedReport(report: ConstructReport): ConstructReport =
        report.filtered(ignore = activeIgnore, search = activeSearch, sourceText = ::searchSourceText)

    private fun searchSourceText(
        path: String,
        side: ConstructSide,
    ): String? = sourceText(content?.filesByPath?.get(path), side)

    private fun appendIgnorePattern(pattern: String) {
        val current = ignorePatternsArea.text.trimEnd()
        ignorePatternsArea.text = if (current.isEmpty()) pattern else "$current\n$pattern"
        if (!ignoreToggleButton.isSelected) {
            ignoreToggleButton.isSelected = true
            ignorePanel.isVisible = true
            card.revalidate()
            card.repaint()
        }
    }

    /** The menu of the selected tree row, for the menu keys and the Context shortcut. */
    private fun keyboardTreeMenu(at: RelativePoint): JPopupMenu? = tree.selectionPath?.let { treeContextMenu(it, at) }

    private fun showTreeContextMenu(e: MouseEvent) {
        val path = tree.getPathForLocation(e.x, e.y) ?: return
        tree.selectionPath = path
        treeContextMenu(path, RelativePoint(tree, e.point))?.show(tree, e.x, e.y)
    }

    internal fun treeContextMenu(
        path: TreePath,
        at: RelativePoint? = null,
    ): JPopupMenu? {
        val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return null
        val menu = JPopupMenu()

        fun addContext(
            file: FileConstructs,
            occurrence: ConstructRange? = null,
        ) {
            val source = content?.filesByPath?.get(file.path) ?: return
            addSummaryContextItem(
                menu,
                project,
                fileContextNode(source, occurrence?.let { it.startLine..it.endLine }),
                listOf(source),
                openOnCanvas = openOnCanvas,
                openOnWall = openOnWall,
                reviewDestinations = reviewDestinations(),
                summaryActions = summaryActions,
                at = at,
                occurrence = occurrence,
            )
        }
        when (val obj = node.userObject) {
            is ConstructDirectoryNode -> {
                if (obj.fullPath.isEmpty()) return null
                val files = constructDirectoryFiles(obj).mapNotNull { error -> content?.filesByPath?.get(error.path) }
                addSummaryContextItem(
                    menu,
                    project,
                    directoryContextNode(obj.fullPath, obj.label, files.map { it.path }),
                    files,
                    openOnCanvas = openOnCanvas,
                    openOnWall = openOnWall,
                    reviewDestinations = reviewDestinations(),
                    summaryActions = summaryActions,
                    at = at,
                )
                if (menu.componentCount > 0) menu.addSeparator()
                menu.add(
                    JMenuItem("Ignore folder \"${obj.label}\"").apply {
                        addActionListener { appendIgnorePattern(CodeExclusions.exact(obj.fullPath, directory = true)) }
                    },
                )
            }
            is ConstructFileNode -> {
                addContext(obj.file)
                if (project != null) {
                    menu.add(
                        JMenuItem("Chat about file", AllIcons.Toolwindows.ToolWindowMessages).apply {
                            addActionListener { openChat(ConstructChatScope.File(obj.file)) }
                        },
                    )
                }
                if (menu.componentCount > 0) menu.addSeparator()
                menu.add(
                    JMenuItem("Ignore file \"${obj.label}\"").apply {
                        addActionListener { appendIgnorePattern(CodeExclusions.exact(obj.file.path, directory = false)) }
                    },
                )
            }
            is RangeItem -> {
                addContext(obj.file, obj.range)
                if (project != null) {
                    menu.add(
                        JMenuItem("Chat about occurrence", AllIcons.Toolwindows.ToolWindowMessages).apply {
                            addActionListener {
                                selectFlatIndex(obj.globalIndex, syncTree = false)
                                openChat(ConstructChatScope.Occurrence(obj.file, obj.range))
                            }
                        },
                    )
                    menu.add(
                        JMenuItem("Chat about file", AllIcons.Toolwindows.ToolWindowMessages).apply {
                            addActionListener {
                                selectFlatIndex(obj.globalIndex, syncTree = false)
                                openChat(ConstructChatScope.File(obj.file))
                            }
                        },
                    )
                }
                if (menu.componentCount > 0) menu.addSeparator()
                addAskOccurrenceItems(menu, obj, at)
            }
            else -> return null
        }
        return menu.takeIf { it.componentCount > 0 }
    }

    /** The scan result narrowed by the ignore list, search, kind, and changed-lines filters, or null before the scan is ready. */
    private fun baseFilteredReport(): ConstructReport? {
        val cardContent = content ?: return null
        val ready = cardContent.result as? ConstructResult.Ready ?: return null
        val selectedKinds = kindChooser.selection
        val changedOnly = cardContent.isDiff && changedOnlyCheckBox.isSelected
        return ready.report.filtered(selectedKinds, changedOnly, activeIgnore, activeSearch, ::searchSourceText)
    }

    /** Scores of [report]'s cases for the asked question, by file path and range; unranked cases are absent. */
    private fun askScores(
        report: ConstructReport,
        question: String,
    ): Map<Pair<String, ConstructRange>, Double> {
        val cached = rankingCache.scores(question)
        if (cached.isEmpty()) return emptyMap()
        val sources = content?.files.orEmpty().associateBy { it.path }
        val texts = HashMap<Pair<String, ConstructSide>, String?>()
        val scores = HashMap<Pair<String, ConstructRange>, Double>()
        for (file in report.files) {
            for (range in file.ranges) {
                val text = texts.getOrPut(file.path to range.side) { sourceText(sources[file.path], range.side) }
                cached[rankCaseId(file, range, text)]?.let { scores[file.path to range] = it }
            }
        }
        return scores
    }

    private fun rebuildTreeAndSelection() {
        val cardContent = content ?: return afterRebuild()
        val ready = cardContent.result as? ConstructResult.Ready ?: return afterRebuild()
        val changedOnly = cardContent.isDiff && changedOnlyCheckBox.isSelected
        val base = baseFilteredReport() ?: return afterRebuild()
        val question = askedQuestion
        val scores = question?.let { askScores(base, it) }.orEmpty()
        thresholdPanel.setScores(scores.values)
        val threshold = threshold()
        // Occurrences being scored one at a time, or whose score failed, stay listed so their state shows.
        val pending = scoringJobs.keys + scoringFailures.keys
        val filtered = if (question == null) base else filterReportByScore(base, scores, threshold, keep = pending::contains)
        askStats = question?.let { ConstructAskStats(scores.size, filtered.totalRanges, base.totalRanges - scores.size) }
        filteredReport = filtered

        val kindTotal = ready.report.filtered(kinds = kindChooser.selection).totalRanges
        summaryLabel.text = constructSummaryText(filtered.totalRanges, filtered.filesWithConstructs.size, kindTotal)
        summaryLabel.toolTipText = constructSummaryTooltip(ready.report.unsupportedFiles)
        listCountLabel.text = constructListCountText(filtered.totalRanges, question != null)
        listOrderCombo.isVisible = question != null

        val prevSelected = currentItem()
        val items = mutableListOf<RangeItem>()
        rootNode.removeAllChildren()

        if (question != null && listOrderCombo.selectedItem == ListOrder.SCORE) {
            val ranked =
                filtered.files
                    .flatMap { file -> file.ranges.map { file to it } }
                    .sortedWith(
                        compareByDescending<Pair<FileConstructs, ConstructRange>> { scores[it.first.path to it.second] }
                            .thenBy { it.first.path }
                            .thenBy { it.second.startLine },
                    )
            for ((file, range) in ranked) {
                val item = RangeItem(file, range, items.size, scores[file.path to range], showPath = true)
                items += item
                rootNode.add(DefaultMutableTreeNode(item))
            }
        } else {
            fun populate(
                parent: DefaultMutableTreeNode,
                nodes: List<ConstructTreeNode>,
            ) {
                for (node in nodes) {
                    when (node) {
                        is ConstructDirectoryNode -> {
                            val dirTreeNode = DefaultMutableTreeNode(node)
                            parent.add(dirTreeNode)
                            populate(dirTreeNode, node.children)
                        }
                        is ConstructFileNode -> {
                            val fileTreeNode = DefaultMutableTreeNode(node)
                            parent.add(fileTreeNode)
                            for (range in node.file.ranges) {
                                val item = RangeItem(node.file, range, items.size, scores[node.file.path to range])
                                items += item
                                fileTreeNode.add(DefaultMutableTreeNode(item))
                            }
                        }
                    }
                }
            }
            populate(rootNode, buildConstructTree(filtered.files))
        }
        flatItems = items
        afterRebuild()

        syncingSelection = true
        try {
            tree.emptyText.text =
                constructTreeEmptyText(
                    reportHasNoRanges = ready.report.totalRanges == 0,
                    ignoreActive = !activeIgnore.isEmpty,
                    allHiddenByIgnore = { ready.report.filtered(ignore = activeIgnore).totalRanges == 0 },
                    searchActive = !activeSearch.isEmpty,
                    searchLeavesNothing = { unkindedReport(ready.report).totalRanges == 0 },
                    noKindsSelected = kindChooser.selection.isEmpty(),
                    hasQuestion = question != null,
                    ranking = rankingProgress != null,
                    thresholdPercent = thresholdSlider.value,
                    changedOnly = changedOnly,
                )
            treeModel.reload()
            expandDirectories(rootNode)
        } finally {
            syncingSelection = false
        }

        if (items.isEmpty()) {
            clearSelection()
            return
        }

        val restoredIndex =
            prevSelected
                ?.let { prev ->
                    items.indexOfFirst {
                        it.file.path == prev.file.path &&
                            it.range.startLine == prev.range.startLine &&
                            it.range.endLine == prev.range.endLine &&
                            it.range.kind == prev.range.kind
                    }
                }?.takeIf { it >= 0 } ?: 0
        selectFlatIndex(restoredIndex, syncTree = true)
    }

    /** Refreshes what depends on the filtered occurrences: the other tabs, Export, and the rank status. */
    private fun afterRebuild() {
        syncTopics()
        syncChats()
        updateExportEnabled()
        updateRankingStatus()
    }

    private fun clearTree(emptyMessage: String) {
        flatItems = emptyList()
        filteredReport = null
        listCountLabel.text = ""
        listOrderCombo.isVisible = false
        updateExportEnabled()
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
            if (child.userObject is ConstructDirectoryNode) {
                tree.expandPath(TreePath(child.path))
                expandDirectories(child)
            }
        }
    }

    private fun selectFlatIndex(
        index: Int,
        syncTree: Boolean,
    ) {
        if (index !in flatItems.indices) {
            clearSelection()
            return
        }
        selectedIndex = index
        val item = flatItems[index]
        prevButton.isEnabled = flatItems.size > 1
        nextButton.isEnabled = flatItems.size > 1
        chatButton.isEnabled = project != null
        openEditorButton.isEnabled = true
        selectionLabel.text = "${item.file.path} · ${index + 1} of ${flatItems.size} · " +
            "${formatLineSpan(item.range)} · ${item.range.label}" +
            (item.score?.let { " · ${(it * 100).toInt()}% yes" } ?: "")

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
        selectFlatIndex(first.globalIndex, syncTree = false)
    }

    private fun firstRangeItem(node: DefaultMutableTreeNode): RangeItem? {
        (node.userObject as? RangeItem)?.let { return it }
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i) as? DefaultMutableTreeNode ?: continue
            firstRangeItem(child)?.let { return it }
        }
        return null
    }

    private fun findTreePath(
        node: DefaultMutableTreeNode,
        target: RangeItem,
    ): TreePath? {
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
        chatButton.isEnabled = false
        openEditorButton.isEnabled = false
        selectionLabel.text = "No selection"
        keepFocusWithin(viewerHost, fallback = tree) {
            releaseViewer()
            viewerHost.removeAll()
            viewerHost.add(emptyViewerLabel, BorderLayout.CENTER)
        }
        viewerHost.revalidate()
        viewerHost.repaint()
    }

    private fun renderSelectedRange() = keepFocusWithin(viewerHost, fallback = tree) { showSelectedRange() }

    private fun showSelectedRange() {
        val cardContent = content ?: return
        val item = currentItem() ?: return
        val source = cardContent.files.firstOrNull { it.path == item.file.path }
        val requestedMode =
            (viewModeCombo.selectedItem as? ConstructViewMode)
                ?: if (cardContent.isDiff) ConstructViewMode.DIFF else ConstructViewMode.FULL_FILE

        val reviewFile = source as? ReviewFile
        val effectiveMode =
            if (requestedMode == ConstructViewMode.DIFF &&
                (reviewFile == null || reviewFile.before == null || reviewFile.after == null)
            ) {
                ConstructViewMode.FULL_FILE
            } else {
                requestedMode
            }

        when (effectiveMode) {
            ConstructViewMode.DIFF -> showDiffViewer(reviewFile!!, item, cardContent.revision)
            ConstructViewMode.FULL_FILE -> showSourceViewer(source, item, cardContent.revision, snippet = false)
            ConstructViewMode.SNIPPET -> showSourceViewer(source, item, cardContent.revision, snippet = true)
        }
    }

    private fun sourceText(
        source: ReviewSource?,
        side: ConstructSide,
    ): String? =
        when (source) {
            null -> null
            is PatchSource -> if (side == ConstructSide.BEFORE) source.before else source.after
            else -> source.text
        }

    private fun showSourceViewer(
        source: ReviewSource?,
        item: RangeItem,
        revision: Int,
        snippet: Boolean,
    ) {
        val rawText = sourceText(source, item.range.side)
        if (rawText == null) {
            releaseViewer()
            viewerHost.removeAll()
            viewerHost.add(
                JBLabel("Source text unavailable for ${item.file.path}", SwingConstants.CENTER).apply {
                    foreground = UIUtil.getContextHelpForeground()
                },
                BorderLayout.CENTER,
            )
            viewerHost.revalidate()
            viewerHost.repaint()
            return
        }

        val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n')
        val mode = if (snippet) ConstructViewMode.SNIPPET else ConstructViewMode.FULL_FILE
        val snippetData: ConstructSnippet? =
            if (snippet) {
                extractSnippet(normalized, item.range.startLine, item.range.endLine, SNIPPET_CONTEXT_LINES)
            } else {
                null
            }

        val key =
            ViewerKey(
                path = item.file.path,
                side = item.range.side,
                mode = mode,
                revision = revision,
                snippetRange = snippetData?.let { it.firstLine..it.lastLine },
            )

        val editor =
            if (key == activeViewerKey && activeEditor?.isDisposed == false) {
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
                    created.gutter.setLineNumberConverter(
                        object : LineNumberConverter {
                            override fun convert(
                                editor: Editor,
                                lineNumber: Int,
                            ): Int = snippetData.firstLine + lineNumber - 1

                            override fun getMaxLineNumber(editor: Editor): Int = snippetData.lastLine
                        },
                    )
                }
                ReviewCodeNavigation.install(created, project) { line, column ->
                    if (line !in 0 until created.document.lineCount) {
                        null
                    } else {
                        val fileLine = (snippetData?.firstLine ?: 1) + line
                        val sourceSide =
                            if (source is PatchSource) {
                                if (item.range.side == ConstructSide.BEFORE) SourceSide.BEFORE else SourceSide.AFTER
                            } else {
                                SourceSide.CURRENT
                            }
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

    private fun highlightEditorRanges(
        editor: EditorEx,
        active: RangeItem,
        snippetData: ConstructSnippet?,
    ) {
        clearHighlighters()
        val document = editor.document
        if (document.lineCount == 0) return

        val firstVisibleLine = snippetData?.firstLine ?: 1
        val fileRanges = active.file.ranges.filter { it.side == active.range.side }
        for (range in fileRanges) {
            val isSelected = range == active.range
            // A passive range enclosing the selected one would tint the whole area around it and hide where it is.
            if (!isSelected && range.startLine <= active.range.startLine && range.endLine >= active.range.endLine) continue
            val startZero = (range.startLine - firstVisibleLine).coerceIn(0, document.lineCount - 1)
            val endZero = (range.endLine - firstVisibleLine).coerceIn(startZero, document.lineCount - 1)
            if (snippetData != null && (range.endLine < snippetData.firstLine || range.startLine > snippetData.lastLine)) {
                continue
            }
            val startOffset = document.getLineStartOffset(startZero)
            val endOffset = document.getLineEndOffset(endZero)
            val layer = if (isSelected) HighlighterLayer.SELECTION - 1 else HighlighterLayer.SELECTION - 2
            val attrs = if (isSelected) activeHighlightAttributes() else passiveHighlightAttributes()
            activeHighlighters +=
                editor.markupModel.addRangeHighlighter(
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
        // A viewer created for this selection has no size until it is laid out, so the scroll above may not take;
        // repeat it once layout has run.
        SwingUtilities.invokeLater {
            if (editor.isDisposed || activeEditor !== editor || currentItem() != active) return@invokeLater
            editor.scrollingModel.disableAnimation()
            editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
            editor.scrollingModel.enableAnimation()
        }
    }

    private fun showDiffViewer(
        file: ReviewFile,
        item: RangeItem,
        revision: Int,
    ) {
        val diffSide = if (item.range.side == ConstructSide.BEFORE) Side.LEFT else Side.RIGHT
        val key = ViewerKey(item.file.path, item.range.side, ConstructViewMode.DIFF, revision, null)
        val diffEditor =
            if (key == activeViewerKey && activeDiffEditor?.isDisposed == false) {
                activeDiffEditor!!
            } else {
                releaseViewer()
                val created =
                    DiffFileEditor(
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

                fun listenForRediff() {
                    val viewer = created.panel.activeViewer as? DiffViewerBase ?: return
                    viewer.addListener(
                        object : DiffViewerListener() {
                            override fun onAfterRediff() {
                                if (created.panel.activeViewer === viewer) showDiffSelection(created)
                            }
                        },
                    )
                }
                created.panel.addViewerChangedListener(created) {
                    listenForRediff()
                    showDiffSelection(created)
                }
                listenForRediff()
                created
            }

        showDiffSelection(diffEditor)
    }

    private fun showDiffSelection(diffEditor: DiffFileEditor) {
        if (activeDiffEditor !== diffEditor || diffEditor.isDisposed) return
        val item = currentItem() ?: return
        val viewer = diffEditor.panel.activeViewer ?: return
        if (viewer is DiffViewerBase && viewer.hasPendingRediff()) return
        if (viewer is UnifiedDiffViewer && !viewer.isContentGood) return

        val side = if (item.range.side == ConstructSide.BEFORE) Side.LEFT else Side.RIGHT
        val editors = if (viewer is UnifiedDiffViewer) listOf(viewer.editor) else diffEditor.editors(side)
        clearHighlighters()
        for (editor in editors) {
            val doc = editor.document

            fun toEditorLine(sourceLine: Int): Int? {
                val line = sourceLine - 1
                val mapped = if (viewer is UnifiedDiffViewer) viewer.transferLineToOnesideStrict(side, line) else line
                return mapped.takeIf { it in 0 until doc.lineCount }
            }

            for (range in item.file.ranges.filter { it.side == item.range.side }) {
                val start = toEditorLine(range.startLine) ?: continue
                val end = toEditorLine(range.endLine) ?: start
                val selected = range == item.range
                activeHighlighters +=
                    editor.markupModel.addRangeHighlighter(
                        doc.getLineStartOffset(start),
                        doc.getLineEndOffset(end.coerceAtLeast(start)),
                        if (selected) HighlighterLayer.SELECTION - 1 else HighlighterLayer.SELECTION - 2,
                        if (selected) activeHighlightAttributes() else passiveHighlightAttributes(),
                        HighlighterTargetArea.LINES_IN_RANGE,
                    )
            }
            val targetLine = toEditorLine(item.range.startLine) ?: continue
            val offset = doc.getLineStartOffset(targetLine)
            val folding = editor.foldingModel
            folding.getCollapsedRegionAtOffset(offset)?.let { region ->
                folding.runBatchFoldingOperation { region.isExpanded = true }
            }
            editor.caretModel.moveToOffset(offset)
            editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
        }
    }

    private fun clearHighlighters() {
        for (highlighter in activeHighlighters) {
            if (highlighter.isValid) highlighter.dispose()
        }
        activeHighlighters.clear()
    }

    private fun releaseViewer() {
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

    internal fun toggleChat(scope: ConstructChatScope) {
        if (shownChatKey == scope.key) hideChat() else openChat(scope)
    }

    internal fun openChat(scope: ConstructChatScope) {
        val wallChats = chats.value ?: return
        chatScopes[scope.key] = scope
        val panel =
            chatPanels.getOrPut(scope.key) {
                WallChatPanel(
                    path = scope.key,
                    chats = wallChats,
                    words = constructChatText(scope),
                    id = "constructs",
                    onClose = { if (shownChatKey == scope.key) hideChat() },
                )
            }
        chatDock.components.filterIsInstance<WallChatPanel>().forEach(chatDock::remove)
        chatPanels.releaseInactive { it == scope.key }
        chatDock.add(panel, BorderLayout.CENTER)
        shownChatKey = scope.key
        val text = constructChatText(scope)
        chatTitle.text = text.title
        chatTitle.toolTipText = text.titleTooltip
        if (viewerSplit.secondComponent !== chatDock) viewerSplit.secondComponent = chatDock
        chatDock.revalidate()
        chatDock.repaint()
        SwingUtilities.invokeLater { if (shownChatKey == scope.key) panel.input.requestFocusInWindow() }
    }

    internal fun hideChat() {
        shownChatKey = null
        chatDock.components.filterIsInstance<WallChatPanel>().forEach(chatDock::remove)
        viewerSplit.secondComponent = null
        viewerSplit.revalidate()
        viewerSplit.repaint()
    }

    internal fun shownChatKey(): String? = shownChatKey

    internal fun chatWindow(key: String): WallChatPanel? = chatPanels[key]

    private fun chatBackend(key: String): ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String {
                val target =
                    withContext(Dispatchers.EDT) {
                        val scope = chatScopes[key] ?: return@withContext null
                        val cardContent = content
                        val source = cardContent?.filesByPath?.get(scope.file.path)
                        ConstructChatTarget(scope, source, cardContent?.isDiff == true)
                    } ?: return "The selected construct context is no longer available."
                val complete =
                    completion()
                        ?: return "No LLM model is configured. Set one up in Insight Chat settings."
                val budget = configuredChatBudget(ChatProfile.FOCUSED)
                return constructChatBackend(target, complete, chatTools(), budget).reply(messages, onToolCall)
            }
        }

    /** What Export writes: the occurrences the current tab shows, with the filters and rank question that chose them. */
    internal fun currentExport(): Pair<List<ConstructExportEntry>, ConstructExportContext> {
        val cardContent = content
        val isDiff = cardContent?.isDiff == true
        val question = askedQuestion
        val browsing = !isTopicsActive() && !isChatsActive()
        val entries =
            if (browsing) {
                flatItems.map { ConstructExportEntry(it.file, it.range, it.score) }
            } else {
                val report = filteredReport
                val scores = if (question != null && report != null) askScores(report, question) else emptyMap()
                val cases =
                    if (isChatsActive()) {
                        chatsTab.visibleCases().map { it.file to it.range }
                    } else {
                        report
                            ?.files
                            .orEmpty()
                            .sortedBy { it.path }
                            .flatMap { file -> file.ranges.map { file to it } }
                    }
                cases.map { (file, range) -> ConstructExportEntry(file, range, scores[file.path to range]) }
            }
        return entries to
            ConstructExportContext(
                kinds = kindChooser.selection,
                changedOnly = isDiff && changedOnlyCheckBox.isSelected,
                isDiff = isDiff,
                ignorePatterns = activeIgnore.patterns,
                search = activeSearch.takeUnless { it.isEmpty },
                question = question,
                thresholdPercent = if (question != null) thresholdSlider.value else null,
                rankedByScore = browsing && question != null && listOrderCombo.selectedItem == ListOrder.SCORE,
            )
    }

    private fun updateExportEnabled() {
        val count = if (isChatsActive()) chatsTab.visibleCases().size else currentExport().first.size
        exportButton.isEnabled = count > 0
        exportButton.text = exportButtonText(count)
    }

    internal fun exportMenu(): JPopupMenu =
        JPopupMenu().apply {
            populateConstructExportMenu(
                addItem = ::add,
                addSeparator = ::addSeparator,
                project = project,
                scope = { rankingScope.value },
                isDisposed = { disposed },
                entriesProvider = ::currentExport,
            )
        }

    override fun dispose() {
        disposed = true
        searchDebounce.stop()
        stopRankingRefresh()
        kindChooser.dispose()
        chatPanels.values.forEach(Disposer::dispose)
        chatPanels.clear()
        if (chats.isInitialized()) chats.value?.let(Disposer::dispose)
        if (chatScope.isInitialized()) chatScope.value.cancel()
        Disposer.dispose(topicsTab)
        Disposer.dispose(chatsTab)
        rankingRun++
        if (rankingScope.isInitialized()) rankingScope.value.cancel()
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
                is ConstructDirectoryNode -> {
                    icon = AllIcons.Nodes.Folder
                    append(obj.label, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    append("  ${obj.rangeCount}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                is ConstructFileNode -> {
                    icon = FileTypeManager.getInstance().getFileTypeByFileName(obj.label).icon
                    append(obj.label, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    append("  ${obj.rangeCount}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                is RangeItem -> {
                    icon = iconForKind(obj.range.kind)
                    val key = obj.file.path to obj.range
                    val scoreFailure = scoringFailures[key]
                    when {
                        obj.score != null -> append("${(obj.score * 100).toInt()}%  ", SCORE_ATTRIBUTES)
                        key in scoringJobs -> append("scoring…  ", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                        scoreFailure != null -> {
                            append("score failed  ", SimpleTextAttributes.ERROR_ATTRIBUTES)
                            toolTipText = scoreFailure
                        }
                    }
                    if (obj.showPath) append("${obj.file.path.substringAfterLast('/')}:", SimpleTextAttributes.REGULAR_ATTRIBUTES)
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
        private const val SEARCH_DEBOUNCE_MS = 200

        /** At most one tree rebuild per this interval while a ranking run saves batches. */
        private const val RANKING_REFRESH_MS = 400

        /** Label of the search-fields button, e.g. `In: Construct, Code line, Path`. */
        private fun searchFieldsText(fields: Set<ConstructSearchField>): String =
            if (fields.isEmpty()) "In: nothing" else "In: " + fields.sortedBy { it.ordinal }.joinToString(", ") { it.label }

        /** Starting Noul threshold: above 0.7 reads as yes. */
        private const val DEFAULT_THRESHOLD = 70

        private val SCORE_ATTRIBUTES =
            SimpleTextAttributes(
                SimpleTextAttributes.STYLE_BOLD,
                JBColor(Color(0x1E, 0x5A, 0xA8), Color(0x6F, 0xA8, 0xE8)),
            )

        private val DIFF_TAG_ATTRIBUTES =
            SimpleTextAttributes(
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

        private fun formatLineSpan(range: ConstructRange): String =
            if (range.startLine == range.endLine) "L${range.startLine}" else "L${range.startLine}–${range.endLine}"
    }
}

private val EXPORT_LOG = logger<ConstructsPage>()

internal fun populateConstructExportMenu(
    menu: JMenu,
    project: Project?,
    scope: () -> CoroutineScope,
    isDisposed: () -> Boolean,
    entriesProvider: () -> Pair<List<ConstructExportEntry>, ConstructExportContext>,
) = populateConstructExportMenu(
    addItem = menu::add,
    addSeparator = menu::addSeparator,
    project = project,
    scope = scope,
    isDisposed = isDisposed,
    entriesProvider = entriesProvider,
)

internal fun populateConstructExportMenu(
    addItem: (JMenuItem) -> JMenuItem,
    addSeparator: () -> Unit,
    project: Project?,
    scope: () -> CoroutineScope,
    isDisposed: () -> Boolean,
    entriesProvider: () -> Pair<List<ConstructExportEntry>, ConstructExportContext>,
) {
    for (format in ConstructExportFormat.entries) {
        addItem(
            JMenuItem("Copy as ${format.label}", AllIcons.Actions.Copy).apply {
                addActionListener {
                    val (entries, context) = entriesProvider()
                    val text = formatConstructExport(entries, format, context)
                    CopyPasteManager.getInstance().setContents(StringSelection(text))
                    if (project != null) {
                        val count = entries.size
                        val fileCount = entries.map { it.file.path }.distinct().size
                        notifyWorkbench(
                            project,
                            "Constructs export",
                            "Copied $count ${if (count == 1) "occurrence" else "occurrences"} in " +
                                "$fileCount ${if (fileCount == 1) "file" else "files"} as ${format.label}.",
                        )
                    }
                }
            },
        )
    }
    addSeparator()
    for (format in ConstructExportFormat.entries) {
        addItem(
            JMenuItem("Save as ${format.label}…", AllIcons.Actions.MenuSaveall).apply {
                addActionListener {
                    val (entries, context) = entriesProvider()
                    val descriptor =
                        FileSaverDescriptor(
                            "Export Construct Locations",
                            "Save as ${format.label}",
                            format.extension,
                        )
                    val target =
                        FileChooserFactory
                            .getInstance()
                            .createSaveFileDialog(descriptor, project)
                            .save(suggestedExportFileName(format, context.topicLabel)) ?: return@addActionListener
                    val text = formatConstructExport(entries, format, context)
                    val count = entries.size
                    val fileCount = entries.map { it.file.path }.distinct().size
                    scope().launch(Dispatchers.EDT) {
                        runCatchingReported(EXPORT_LOG, "Could not export construct locations") {
                            if (project == null) {
                                withContext(Dispatchers.IO) { Files.writeString(target.file.toPath(), text) }
                            } else {
                                withBackgroundProgress(project, "Exporting construct locations", cancellable = false) {
                                    withContext(Dispatchers.IO) { Files.writeString(target.file.toPath(), text) }
                                }
                            }
                        }.onSuccess {
                            if (!isDisposed() && project != null) {
                                notifyWorkbench(
                                    project,
                                    "Constructs export",
                                    "Saved $count ${if (count == 1) "occurrence" else "occurrences"} in " +
                                        "$fileCount ${if (fileCount == 1) "file" else "files"} to ${target.file.name}.",
                                )
                            }
                        }.onFailure {
                            if (!isDisposed() && project != null) {
                                notifyWorkbench(
                                    project,
                                    "Constructs export",
                                    "Could not export locations: ${describeFailure(it)}",
                                    NotificationType.ERROR,
                                )
                            }
                        }
                    }
                }
            },
        )
    }
}
