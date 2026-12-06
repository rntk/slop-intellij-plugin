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
import dev.insight.review.errors.ConstructSearch
import dev.insight.review.errors.ConstructSearchField
import dev.insight.review.errors.ErrorChatScope
import dev.insight.review.errors.ErrorChatTarget
import dev.insight.review.errors.ErrorDirectoryNode
import dev.insight.review.errors.ErrorExportContext
import dev.insight.review.errors.ErrorExportEntry
import dev.insight.review.errors.ErrorFileNode
import dev.insight.review.errors.ErrorHandlingExportFormat
import dev.insight.review.errors.ErrorHandlingIgnore
import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.ErrorHandlingRanker
import dev.insight.review.errors.ErrorHandlingReport
import dev.insight.review.errors.ErrorHandlingResult
import dev.insight.review.errors.ErrorHandlingSide
import dev.insight.review.errors.ErrorRankingCache
import dev.insight.review.errors.ErrorSnippet
import dev.insight.review.errors.ErrorTreeNode
import dev.insight.review.errors.FileErrorHandling
import dev.insight.review.errors.RankCase
import dev.insight.review.errors.buildErrorHandlingTree
import dev.insight.review.errors.buildRankCase
import dev.insight.review.errors.errorChatText
import dev.insight.review.errors.errorChatWelcome
import dev.insight.review.errors.errorHandlingChatBackend
import dev.insight.review.errors.extractSnippet
import dev.insight.review.errors.formatErrorExport
import dev.insight.review.errors.normalizeRankQuestion
import dev.insight.review.errors.rankCaseId
import dev.insight.review.errors.suggestedExportFileName
import dev.insight.review.wall.WallChatPanel
import dev.insight.review.wall.WallChats
import dev.insight.settings.ChatSettings
import dev.insight.settings.PreferenceKeys
import dev.insight.settings.configuredChatBudget
import dev.insight.ui.notifyWorkbench
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
import java.awt.Point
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

/** Snapshot passed from a review tab to [ErrorHandlingPage]. */
internal data class ErrorHandlingCard(
    val files: List<ReviewSource>,
    val result: ErrorHandlingResult,
    val isDiff: Boolean,
    val revision: Int,
)

internal enum class ErrorViewMode(
    val label: String,
) {
    DIFF("Diff"),
    FULL_FILE("Full file"),
    SNIPPET("Snippet"),
    ;

    override fun toString(): String = label
}

/**
 * Two-column Constructs view:
 * - Left: compacted directory/file/range tree with kind and diff filters.
 * - Right: syntax-highlighted source/snippet/diff viewer scrolled and highlighted at the active range,
 *   with Prev/Next stepping across occurrences.
 */
internal class ErrorHandlingPage(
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
        val file: FileErrorHandling,
        val range: ErrorHandlingRange,
        val globalIndex: Int,
        /** Probability that the asked question holds, shown while the Ask tab filters. */
        val score: Double? = null,
        /** True in the flat ranked list, where no file node names the file. */
        val showPath: Boolean = false,
    )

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
    private var activeIgnore: ErrorHandlingIgnore = ErrorHandlingIgnore.NONE
    private var activeSearch: ConstructSearch = ConstructSearch.NONE
    private var syncingSearchText = false
    private var syncingIgnoreText = false
    private var disposed = false

    private val summaryLabel =
        JBLabel("Constructs").apply {
            name = "error-handling-summary"
            font = JBFont.label().asBold()
        }

    /** Multi-select chooser of construct categories and kinds; starts with the error-handling kinds. */
    internal val kindChooser = ConstructKindChooser { rebuildTreeAndSelection() }

    internal val kindFilterButton: JButton get() = kindChooser.button

    internal val changedOnlyCheckBox =
        JBCheckBox("Changed lines only").apply {
            name = "error-handling-changed-only"
            toolTipText = "Show only construct occurrences touching added or modified diff lines"
            isVisible = false
            addActionListener {
                if (!syncingSelection) rebuildTreeAndSelection()
            }
        }

    internal val ignorePatternsArea =
        JBTextArea(3, 40).apply {
            name = "error-handling-ignore-patterns"
            font = JBFont.regular()
            emptyText.text = "e.g. test/, *Test.kt, legacy-module/, **/__tests__/**"
            toolTipText = "<html>Gitignore-style patterns (one per line or comma-separated; <code>#</code> for comments):<br>" +
                "<code>test/</code> or <code>legacy-module/</code> ignores a folder or module at any depth;<br>" +
                "<code>*Test.kt</code> or <code>*.spec.ts</code> ignores matching file names;<br>" +
                "<code>src/test/**</code> or <code>**/__tests__/**</code> matches paths.<br>" +
                "Ignored paths are hidden from the list and skipped when ranking with Ask.</html>"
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
            name = "error-handling-ignore-clear"
            toolTipText = "Clear all ignore patterns"
            isEnabled = false
            addActionListener { ignorePatternsArea.text = "" }
        }

    internal val ignoreErrorLabel =
        JBLabel().apply {
            name = "error-handling-ignore-error"
            foreground = NamedColorUtil.getErrorForeground()
            isVisible = false
        }

    internal val ignorePanel: JPanel =
        JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            name = "error-handling-ignore-panel"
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
            add(ignoreErrorLabel, BorderLayout.SOUTH)
        }

    /** Debounces typing in [searchField] so source searches don't run on every keystroke. */
    private val searchDebounce = Timer(SEARCH_DEBOUNCE_MS) { applySearch() }.apply { isRepeats = false }

    internal val searchField =
        SearchTextField(false).apply {
            name = "error-handling-search"
            textEditor.emptyText.text = "Search occurrences (fuzzy; -word excludes)"
            textEditor.toolTipText = "<html>Every word must match the fields chosen on the right, as a substring, " +
                "as letters of one word in order (<code>ioex</code> for <code>IOException</code>), or with one typo.<br>" +
                "A word starting with <code>-</code> hides occurrences containing it.<br>" +
                "Hidden occurrences are skipped by Ask, Chats, Topics, and Export.</html>"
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
            name = "error-handling-search-fields"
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
            name = "error-handling-search-row"
            isOpaque = false
            add(searchField, BorderLayout.CENTER)
            add(searchFieldsButton, BorderLayout.EAST)
        }

    internal val ignoreToggleButton =
        JToggleButton("Ignore", AllIcons.General.Filter).apply {
            name = "error-handling-ignore-toggle"
            toolTipText = "Filter out tests, files, folders, or modules using gitignore-style patterns (also skipped by Ask)"
            addActionListener {
                ignorePanel.isVisible = isSelected
                card.revalidate()
                card.repaint()
                if (isSelected) ignorePatternsArea.requestFocusInWindow()
            }
        }

    internal val exportButton =
        JButton("Export", AllIcons.ToolbarDecorator.Export).apply {
            name = "error-handling-export"
            toolTipText = "Copy or save the current filtered list of files and line ranges"
            isEnabled = false
            addActionListener { exportMenu().show(this, 0, height) }
        }

    private val closeButton =
        InplaceButton(
            IconButton("Remove Constructs", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered),
        ) { onClose() }.apply {
            name = "error-handling-close"
            cursor = Cursor.getDefaultCursor()
        }

    private val rootNode = DefaultMutableTreeNode("root")
    private val treeModel = DefaultTreeModel(rootNode)
    internal val tree =
        Tree(treeModel).apply {
            name = "error-handling-tree"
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
            name = "error-handling-selection"
            foreground = UIUtil.getContextHelpForeground()
        }

    internal val prevButton =
        JButton(AllIcons.Actions.PreviousOccurence).apply {
            name = "error-handling-prev"
            toolTipText = "Previous occurrence"
            accessibleContext.accessibleName = toolTipText
            isEnabled = false
            addActionListener { step(-1) }
        }

    internal val nextButton =
        JButton(AllIcons.Actions.NextOccurence).apply {
            name = "error-handling-next"
            toolTipText = "Next occurrence"
            accessibleContext.accessibleName = toolTipText
            isEnabled = false
            addActionListener { step(1) }
        }

    private val viewModeModel = DefaultComboBoxModel<ErrorViewMode>()
    internal val viewModeCombo =
        ComboBox(viewModeModel).apply {
            name = "error-handling-view-mode"
            toolTipText = "Switch between diff, full file, and snippet view"
            addActionListener {
                if (syncingMode) return@addActionListener
                val chosen = selectedItem as? ErrorViewMode ?: return@addActionListener
                userChosenMode = chosen
                renderSelectedRange()
            }
        }

    internal val openEditorButton =
        JButton("Open in Editor", AllIcons.Actions.EditSource).apply {
            name = "error-handling-open-editor"
            toolTipText = "Open this file at the selected line in the IDE editor"
            isEnabled = false
            addActionListener {
                currentItem()?.let { item -> onOpenInEditor(item.file.path, item.range.startLine) }
            }
        }

    internal val chatOccurrenceButton =
        JButton("Chat", AllIcons.Toolwindows.ToolWindowMessages).apply {
            name = "error-handling-chat-occurrence"
            toolTipText = "Chat with the LLM about the selected construct occurrence"
            isVisible = project != null
            isEnabled = false
            addActionListener {
                currentItem()?.let { item -> toggleChat(ErrorChatScope.Occurrence(item.file, item.range)) }
            }
        }

    internal val chatFileButton =
        JButton("Chat file", AllIcons.Toolwindows.ToolWindowMessages).apply {
            name = "error-handling-chat-file"
            toolTipText = "Chat with the LLM about the selected constructs in this file"
            isVisible = project != null
            isEnabled = false
            addActionListener {
                currentItem()?.let { item -> toggleChat(ErrorChatScope.File(item.file)) }
            }
        }

    internal val askOccurrenceButton =
        JButton("Ask", AllIcons.General.ArrowDown).apply {
            name = "error-handling-ask-occurrence"
            toolTipText = "Score the selected occurrence with a yes/no question, or ask the LLM about it in Chats"
            horizontalTextPosition = SwingConstants.LEFT
            isEnabled = false
            addActionListener {
                val item = currentItem() ?: return@addActionListener
                val menu = JPopupMenu()
                addAskOccurrenceItems(menu, item, RelativePoint(this, Point(0, height)))
                menu.show(this, 0, height)
            }
        }

    private val viewerHost =
        JPanel(BorderLayout()).apply {
            name = "error-handling-viewer-host"
        }

    // Docked LLM chat: scoped to either the selected occurrence or its file, with project read/list tools.
    private val chatScope = lazy { uiCoroutineScope(project) }
    private val chatScopes = LinkedHashMap<String, ErrorChatScope>()
    private val chats =
        lazy {
            project?.let { p ->
                WallChats(
                    project = p,
                    scope = chatScope.value,
                    backend = ::chatBackend,
                    welcome = { key -> chatScopes[key]?.let(::errorChatWelcome) ?: "Ask about these constructs." },
                    subject = { key -> chatScopes[key]?.subject ?: key },
                )
            }
        }
    private val chatPanels = HashMap<String, WallChatPanel>()
    private var shownChatKey: String? = null
    private val chatTitle =
        JBLabel().apply {
            name = "error-handling-chat-title"
            font = JBFont.label().asBold()
            border = JBUI.Borders.empty(6, 10, 0, 10)
        }
    private val chatDock =
        JPanel(BorderLayout()).apply {
            name = "error-handling-chat-dock"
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

    // Ask tab: rank occurrences against a question with the Decisions API; answers are cached per question.
    private val rankingScope = lazy { uiCoroutineScope(project) }
    private val rankingCache = ErrorRankingCache()
    private var rankingJob: Job? = null

    /** The question whose cached scores filter the tree; null until one is asked. */
    private var askedQuestion: String? = null
    private var rankingProgress: Pair<Int, Int>? = null
    private val rankingFailures = LinkedHashMap<String, String>()
    private var rankingNotice: String? = null
    private var rankingRun = 0

    /** Occurrences scored one at a time for the asked question: those in flight, and failures with their reason. */
    private val scoringItems = HashSet<Pair<String, ErrorHandlingRange>>()
    private val scoringFailures = HashMap<Pair<String, ErrorHandlingRange>, String>()

    private data class AskStats(
        val ranked: Int,
        val matching: Int,
        val unranked: Int,
    )

    /** Counts for the asked question within the current kind and diff filter. */
    private var askStats: AskStats? = null

    internal val questionField =
        JBTextField().apply {
            name = "error-handling-question"
            emptyText.text = "Ask about each case, e.g. Is the caught exception ignored?"
            toolTipText = "A yes/no question asked about every occurrence in the current filter"
            addActionListener { askOrStop() }
        }

    internal val askButton =
        JButton("Ask").apply {
            name = "error-handling-ask"
            toolTipText = "Rank the occurrences in the current filter against the question"
            addActionListener { askOrStop() }
        }

    internal val thresholdSlider =
        JSlider(0, 100, DEFAULT_THRESHOLD).apply {
            name = "error-handling-threshold"
            toolTipText = "Show cases whose probability of a yes is at least this value"
            addChangeListener {
                thresholdLabel.text = "≥ $value%"
                if (isAskActive()) rebuildTreeAndSelection()
            }
        }

    private val thresholdLabel =
        JBLabel("≥ $DEFAULT_THRESHOLD%").apply {
            name = "error-handling-threshold-label"
            preferredSize = Dimension(JBUI.scale(44), preferredSize.height)
        }

    internal val sortByScoreCheckBox =
        JBCheckBox("Rank by score", true).apply {
            name = "error-handling-sort-by-score"
            toolTipText = "List matching cases by probability instead of by folder"
            addActionListener { if (isAskActive()) rebuildTreeAndSelection() }
        }

    internal val rankingStatusLabel =
        JBLabel().apply {
            name = "error-handling-ranking-status"
            foreground = UIUtil.getContextHelpForeground()
            setAllowAutoWrapping(true)
            setCopyable(true)
        }

    private val treeScroll = JBScrollPane(tree)
    private val allTab = JPanel(BorderLayout())
    private val askTab = JPanel(BorderLayout()).apply { add(buildAskControls(), BorderLayout.NORTH) }

    internal val leftTabs =
        JBTabbedPane().apply {
            name = "error-handling-left-tabs"
            addTab("All", allTab)
            addTab("Ask", askTab)
            addChangeListener { onLeftTabChanged() }
        }

    // Topics tab: the model classifies each site in the current filter into a hierarchical topic.
    internal val topicsTab =
        ErrorTopicsTab(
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
                        openChat(ErrorChatScope.Occurrence(file, range))
                    }
                } else {
                    null
                },
        )

    // Chats tab: asks the LLM separately about each filtered site and lets readers continue per-item chats.
    internal val chatsTab = ErrorChatsTab(project, onOpenInEditor, ::revealSite, completion, chatTools)

    internal val mainTabs = JBTabbedPane().apply { name = "error-handling-main-tabs" }

    val card: JPanel =
        Card().apply {
            name = "error-handling"
            preferredSize = Dimension(JBUI.scale(720), JBUI.scale(480))
            add(buildHeader(), BorderLayout.NORTH)
            allTab.add(treeScroll, BorderLayout.CENTER)
            val leftColumn =
                leftTabs.apply {
                    border = JBUI.Borders.customLineRight(JBColor.border())
                    minimumSize = Dimension(JBUI.scale(180), 0)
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
            mainTabs.addTab("Occurrences", splitter)
            mainTabs.addTab("Topics", topicsTab.component)
            mainTabs.addTab("Chats", chatsTab.component)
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

    /** Passes the scan and the current filters to the Topics tab while it is shown. */
    private fun syncTopics() {
        if (!isTopicsActive()) return
        val ready = content?.result as? ErrorHandlingResult.Ready
        topicsTab.update(ready?.report?.filtered(ignore = activeIgnore), baseFilteredReport(), content?.files.orEmpty())
    }

    /** Passes the current filtered scan and sources to the Chats tab while it is shown. */
    private fun syncChats() {
        if (!isChatsActive()) return
        val cardContent = content
        val ready = cardContent?.result as? ErrorHandlingResult.Ready
        chatsTab.update(baseFilteredReport(), cardContent?.files.orEmpty(), cardContent?.isDiff == true, ready?.report)
    }

    /** Shows the occurrence at [path] and [range] in the Occurrences tab, when the current filters list it. */
    private fun revealSite(
        path: String,
        range: ErrorHandlingRange,
    ) {
        mainTabs.selectedIndex = 0
        if (isAskActive()) leftTabs.selectedComponent = allTab
        val index = flatItems.indexOfFirst { it.file.path == path && it.range == range }
        if (index >= 0) selectFlatIndex(index, syncTree = true)
    }

    private fun buildHeader(): JComponent =
        JPanel(BorderLayout(0, JBUI.scale(4))).apply {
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
                            add(changedOnlyCheckBox)
                            add(kindChooser.button)
                            add(ignoreToggleButton)
                            add(exportButton)
                            add(closeButton)
                        }
                    add(controls, BorderLayout.EAST)
                }
            add(topBar, BorderLayout.NORTH)
            add(
                JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                    isOpaque = false
                    add(searchRow, BorderLayout.NORTH)
                    add(ignorePanel, BorderLayout.CENTER)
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
                        ).getValue(PreferenceKeys.ERROR_HANDLING_IGNORE_PATTERNS, "")
                }.orEmpty()
        if (saved.isNotBlank()) {
            syncingIgnoreText = true
            try {
                ignorePatternsArea.text = saved
            } finally {
                syncingIgnoreText = false
            }
            activeIgnore = runCatching { ErrorHandlingIgnore.parse(saved) }.getOrDefault(ErrorHandlingIgnore.NONE)
            clearIgnoreButton.isEnabled = true
            ignoreToggleButton.text = if (activeIgnore.isEmpty) "Ignore" else "Ignore (${activeIgnore.size})"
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
                    add(askOccurrenceButton)
                    add(chatOccurrenceButton)
                    add(chatFileButton)
                    add(openEditorButton)
                }
            add(nav, BorderLayout.EAST)
        }

    private fun buildAskControls(): JComponent =
        JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            border =
                JBUI.Borders.compound(
                    JBUI.Borders.customLineBottom(JBColor.border()),
                    JBUI.Borders.empty(6, 8),
                )
            add(
                JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                    isOpaque = false
                    add(questionField, BorderLayout.CENTER)
                    add(askButton, BorderLayout.EAST)
                },
                BorderLayout.NORTH,
            )
            add(
                JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                    isOpaque = false
                    add(JBLabel("Threshold"), BorderLayout.WEST)
                    add(thresholdSlider, BorderLayout.CENTER)
                    add(thresholdLabel, BorderLayout.EAST)
                },
                BorderLayout.CENTER,
            )
            add(
                JPanel(BorderLayout(0, JBUI.scale(2))).apply {
                    isOpaque = false
                    add(sortByScoreCheckBox, BorderLayout.NORTH)
                    add(rankingStatusLabel, BorderLayout.CENTER)
                },
                BorderLayout.SOUTH,
            )
            updateRankingStatus()
        }

    internal fun isAskActive(): Boolean = leftTabs.selectedComponent === askTab

    /** Moves the one tree into the selected tab, then re-filters it for that tab. */
    private fun onLeftTabChanged() {
        val host = if (isAskActive()) askTab else allTab
        if (treeScroll.parent !== host) {
            treeScroll.parent?.remove(treeScroll)
            host.add(treeScroll, BorderLayout.CENTER)
            host.revalidate()
            host.repaint()
        }
        if (isAskActive()) questionField.requestFocusInWindow()
        rebuildTreeAndSelection()
    }

    internal fun threshold(): Double = thresholdSlider.value / 100.0

    private fun askOrStop() {
        if (rankingJob?.isActive == true) {
            rankingJob?.cancel()
            return
        }
        ask(questionField.text)
    }

    /**
     * Asks [question] about every occurrence in the current kind and diff filter. Cached answers are reused, so only
     * new cases are sent; the tree updates as each request returns.
     */
    internal fun ask(question: String) {
        val normalized = normalizeRankQuestion(question)
        if (normalized.isEmpty()) {
            rankingNotice = "Type a question first."
            updateRankingStatus()
            return
        }
        rankingJob?.cancel()
        askedQuestion = normalized
        rankingFailures.clear()
        scoringFailures.clear()
        rankingNotice = null
        if (!isAskActive()) leftTabs.selectedComponent = askTab
        val cardContent = content
        val report = baseFilteredReport()
        if (cardContent == null || report == null) {
            rankingNotice = "Wait for the scan to finish, then ask."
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
                    ErrorHandlingRanker(decide).rank(normalized, pending) { result ->
                        currentCoroutineContext().ensureActive()
                        if (!current()) return@rank
                        rankingCache.record(normalized, result.scores)
                        rankingFailures.putAll(result.failures)
                        done += result.scores.size + result.failures.size
                        progress?.fraction(done.toDouble() / pending.size)
                        rankingProgress = done to pending.size
                        rebuildTreeAndSelection()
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
                    if (current()) rankingNotice = "Stopped. Ask again to rank the remaining cases."
                    throw e
                } finally {
                    if (current()) {
                        rankingProgress = null
                        rankingJob = null
                        rebuildTreeAndSelection()
                    }
                }
            }
        updateRankingStatus()
    }

    /** Recomputes the status line and the Ask/Stop button from the ranking state. */
    private fun updateRankingStatus() {
        val running = rankingJob?.isActive == true
        askButton.text = if (running) "Stop" else "Ask"
        val question = askedQuestion
        val progress = rankingProgress
        val parts = mutableListOf<String>()
        when {
            progress != null && progress.second == 0 -> parts += "Preparing cases…"
            progress != null -> parts += "Ranking ${progress.first} / ${progress.second}…"
        }
        if (question != null && progress?.second != 0) {
            val stats = askStats
            if (stats != null) {
                parts += "${stats.matching} of ${stats.ranked} ranked cases ≥ ${thresholdSlider.value}%"
                if (stats.unranked > 0 && progress == null) parts += "${stats.unranked} not ranked"
            }
        }
        if (rankingFailures.isNotEmpty()) {
            parts += "${rankingFailures.size} failed (${rankingFailures.values.last()}); ask again to retry"
        }
        rankingNotice?.let { parts += it }
        if (question == null && parts.isEmpty()) parts += "Ask a yes/no question to keep only the cases it fits."
        rankingStatusLabel.text = parts.joinToString(" · ")
    }

    /** The Ask question in the field, or the last one asked when the field is empty. */
    private fun currentAskQuestion(): String = normalizeRankQuestion(questionField.text).ifEmpty { askedQuestion.orEmpty() }

    /**
     * Scores only [range] in [file] against [question] and shows the score on its row in either tab. Asking a new
     * question this way makes it the Ask tab's question; scores cached for other occurrences are kept.
     */
    internal fun rankOccurrence(
        question: String,
        file: FileErrorHandling,
        range: ErrorHandlingRange,
    ) {
        val normalized = normalizeRankQuestion(question)
        if (normalized.isEmpty()) return
        val key = file.path to range
        if (normalized != askedQuestion) {
            rankingJob?.cancel()
            askedQuestion = normalized
            rankingFailures.clear()
            scoringFailures.clear()
            rankingNotice = null
        }
        if (questionField.text != normalized) questionField.text = normalized
        scoringFailures.remove(key)
        val text = sourceText(content?.files?.firstOrNull { it.path == file.path }, range.side)
        val case = buildRankCase(file, range, text)
        val batchWillRank = rankingJob?.isActive == true
        if (case.id in rankingCache.scores(normalized) || batchWillRank || key in scoringItems) {
            rebuildTreeAndSelection()
            return
        }
        scoringItems += key
        rebuildTreeAndSelection()
        rankingScope.value.launch {
            try {
                val decide = decisions()
                if (decide == null) {
                    scoringFailures[key] = "The Decisions API is not configured. Set it up in Insight Chat settings."
                    return@launch
                }
                ErrorHandlingRanker(decide).rank(normalized, listOf(case)) { result ->
                    rankingCache.record(normalized, result.scores)
                    result.failures[case.id]?.let { scoringFailures[key] = it }
                }
            } finally {
                scoringItems -= key
                // Skip the refresh when the page was disposed and cancelled this scope.
                if (isActive) rebuildTreeAndSelection()
            }
        }
    }

    /** Asks [question] about only [item] in the Chats tab, which it opens on the answer's card. */
    internal fun askChatsAboutOccurrence(
        question: String,
        item: RangeItem,
    ) {
        mainTabs.selectedComponent = chatsTab.component
        chatsTab.askOccurrence(question, item.file.path, item.range)
    }

    /** Adds the per-occurrence Ask (yes/no score) and Chats (LLM answer) actions, each prompting for a question. */
    private fun addAskOccurrenceItems(
        menu: JPopupMenu,
        item: RangeItem,
        at: RelativePoint?,
    ) {
        menu.add(
            JMenuItem("Ask: score this occurrence…", AllIcons.Actions.Find).apply {
                name = "error-handling-score-occurrence"
                toolTipText = "Estimate how likely a yes/no question holds for this occurrence only"
                addActionListener {
                    promptQuestion(
                        "Score This Occurrence",
                        "Yes/no question, e.g. Is the caught exception ignored?",
                        currentAskQuestion(),
                        at,
                    ) {
                        rankOccurrence(it, item.file, item.range)
                    }
                }
            },
        )
        menu.add(
            JMenuItem("Chats: ask the LLM about this occurrence…", AllIcons.Toolwindows.ToolWindowMessages).apply {
                name = "error-handling-ask-chats-occurrence"
                toolTipText = "Send one LLM request about this occurrence and show the answer in the Chats tab"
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

    fun show(next: ErrorHandlingCard) {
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
            ErrorHandlingResult.Loading -> {
                summaryLabel.text = "Constructs · Scanning files…"
                updateKindFilter(null)
                clearTree("Scanning files for constructs…")
                clearSelection()
            }
            is ErrorHandlingResult.Failed -> {
                summaryLabel.text = "Constructs · Scan failed"
                updateKindFilter(null)
                clearTree("Scan failed: ${result.message}")
                clearSelection()
            }
            is ErrorHandlingResult.Ready -> {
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
    internal fun setKindSelection(kinds: Set<ErrorHandlingKind>) = kindChooser.setSelection(kinds)

    /** Shows only [kind], or every kind when null. */
    internal fun setKindFilter(kind: ErrorHandlingKind?) = setKindSelection(kind?.let(::setOf) ?: ErrorHandlingKind.entries.toSet())

    internal fun setViewMode(mode: ErrorViewMode) {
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
                listOf(ErrorViewMode.DIFF, ErrorViewMode.FULL_FILE, ErrorViewMode.SNIPPET)
            } else {
                listOf(ErrorViewMode.FULL_FILE, ErrorViewMode.SNIPPET)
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

    private fun updateKindFilter(report: ErrorHandlingReport?) {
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
                ErrorHandlingIgnore.parse(raw)
            } catch (e: IllegalArgumentException) {
                ignoreErrorLabel.text = e.message ?: "Invalid ignore pattern"
                ignoreErrorLabel.isVisible = true
                return
            }
        ignoreErrorLabel.isVisible = false
        ignoreErrorLabel.text = ""
        project?.let {
            PropertiesComponent.getInstance(it).setValue(PreferenceKeys.ERROR_HANDLING_IGNORE_PATTERNS, raw, "")
        }
        if (parsed == activeIgnore) return
        activeIgnore = parsed
        ignoreToggleButton.text = if (parsed.isEmpty) "Ignore" else "Ignore (${parsed.size})"
        val ready = content?.result as? ErrorHandlingResult.Ready ?: return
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
        val ready = content?.result as? ErrorHandlingResult.Ready ?: return
        updateKindFilter(unkindedReport(ready.report))
        rebuildTreeAndSelection()
    }

    /** [report] narrowed by the ignore list and the search, before the kind and changed-lines filters. */
    private fun unkindedReport(report: ErrorHandlingReport): ErrorHandlingReport =
        report.filtered(ignore = activeIgnore, search = activeSearch, sourceText = ::searchSourceText)

    private fun searchSourceText(
        path: String,
        side: ErrorHandlingSide,
    ): String? = sourceText(content?.files?.firstOrNull { it.path == path }, side)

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
            file: FileErrorHandling,
            occurrence: ErrorHandlingRange? = null,
        ) {
            val source = content?.files?.firstOrNull { it.path == file.path } ?: return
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
            is ErrorDirectoryNode -> {
                if (obj.fullPath.isEmpty()) return null
                menu.add(
                    JMenuItem("Ignore folder \"${obj.label}\"").apply {
                        addActionListener { appendIgnorePattern(CodeExclusions.exact(obj.fullPath, directory = true)) }
                    },
                )
            }
            is ErrorFileNode -> {
                addContext(obj.file)
                if (project != null) {
                    menu.add(
                        JMenuItem("Chat about file", AllIcons.Toolwindows.ToolWindowMessages).apply {
                            addActionListener { openChat(ErrorChatScope.File(obj.file)) }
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
                                openChat(ErrorChatScope.Occurrence(obj.file, obj.range))
                            }
                        },
                    )
                    menu.add(
                        JMenuItem("Chat about file", AllIcons.Toolwindows.ToolWindowMessages).apply {
                            addActionListener {
                                selectFlatIndex(obj.globalIndex, syncTree = false)
                                openChat(ErrorChatScope.File(obj.file))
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
    private fun baseFilteredReport(): ErrorHandlingReport? {
        val cardContent = content ?: return null
        val ready = cardContent.result as? ErrorHandlingResult.Ready ?: return null
        val selectedKinds = kindChooser.selection
        val changedOnly = cardContent.isDiff && changedOnlyCheckBox.isSelected
        return ready.report.filtered(selectedKinds, changedOnly, activeIgnore, activeSearch, ::searchSourceText)
    }

    /** Scores of [report]'s cases for the asked question, by file path and range; unranked cases are absent. */
    private fun askScores(
        report: ErrorHandlingReport,
        question: String,
    ): Map<Pair<String, ErrorHandlingRange>, Double> {
        val cached = rankingCache.scores(question)
        if (cached.isEmpty()) return emptyMap()
        val sources = content?.files.orEmpty().associateBy { it.path }
        val texts = HashMap<Pair<String, ErrorHandlingSide>, String?>()
        val scores = HashMap<Pair<String, ErrorHandlingRange>, Double>()
        for (file in report.files) {
            for (range in file.ranges) {
                val text = texts.getOrPut(file.path to range.side) { sourceText(sources[file.path], range.side) }
                cached[rankCaseId(file, range, text)]?.let { scores[file.path to range] = it }
            }
        }
        return scores
    }

    private fun rebuildTreeAndSelection() {
        syncTopics()
        syncChats()
        val cardContent = content ?: return updateRankingStatus()
        val ready = cardContent.result as? ErrorHandlingResult.Ready ?: return updateRankingStatus()
        val changedOnly = cardContent.isDiff && changedOnlyCheckBox.isSelected
        val base = baseFilteredReport() ?: return
        val question = askedQuestion?.takeIf { isAskActive() }
        val asking = isAskActive()
        // The All tab also shows cached scores, so occurrences scored one at a time stay visible with their score.
        val scores = askedQuestion?.let { askScores(base, it) }.orEmpty()
        val threshold = threshold()
        val filtered =
            when {
                !asking -> base
                question == null -> ErrorHandlingReport(emptyList(), base.totalFilesScanned, base.unsupportedFiles)
                else ->
                    ErrorHandlingReport(
                        base.files.mapNotNull { file ->
                            val matching = file.ranges.filter { range -> scores[file.path to range]?.let { it >= threshold } == true }
                            if (matching.isEmpty()) null else file.copy(ranges = matching)
                        },
                        base.totalFilesScanned,
                        base.unsupportedFiles,
                    )
            }
        askStats = question?.let { AskStats(scores.size, filtered.totalRanges, base.totalRanges - scores.size) }
        filteredReport = filtered

        val total = filtered.totalRanges
        val fileCount = filtered.filesWithErrors.size
        val ignoredFiles = if (activeIgnore.isEmpty) 0 else ready.report.filesWithErrors.count { activeIgnore.isIgnored(it.path) }
        val ignoredNote =
            if (ignoredFiles > 0) {
                " · $ignoredFiles ${if (ignoredFiles == 1) "file" else "files"} ignored"
            } else {
                ""
            }
        val searchNote = if (activeSearch.isEmpty) "" else " · search on"
        val unsupportedNote =
            if (ready.report.unsupportedFiles > 0) {
                " · ${ready.report.unsupportedFiles} unsupported"
            } else {
                ""
            }
        summaryLabel.text = "Constructs · $total ${if (total == 1) "occurrence" else "occurrences"} in " +
            "$fileCount ${if (fileCount == 1) "file" else "files"}" +
            (if (question != null) " match the question" else "") + ignoredNote + searchNote + unsupportedNote

        val prevSelected = currentItem()
        val items = mutableListOf<RangeItem>()
        rootNode.removeAllChildren()

        if (question != null && sortByScoreCheckBox.isSelected) {
            val ranked =
                filtered.files
                    .flatMap { file -> file.ranges.map { file to it } }
                    .sortedWith(
                        compareByDescending<Pair<FileErrorHandling, ErrorHandlingRange>> { scores[it.first.path to it.second] }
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
                nodes: List<ErrorTreeNode>,
            ) {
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
                                val item = RangeItem(node.file, range, items.size, scores[node.file.path to range])
                                items += item
                                fileTreeNode.add(DefaultMutableTreeNode(item))
                            }
                        }
                    }
                }
            }
            populate(rootNode, buildErrorHandlingTree(filtered.files))
        }
        flatItems = items
        updateExportEnabled()
        updateRankingStatus()

        syncingSelection = true
        try {
            tree.emptyText.text =
                when {
                    ready.report.totalRanges == 0 -> "No constructs found in scope"
                    !activeIgnore.isEmpty && ready.report.filtered(ignore = activeIgnore).totalRanges == 0 ->
                        "All construct occurrences are hidden by the ignore list"
                    !activeSearch.isEmpty && unkindedReport(ready.report).totalRanges == 0 ->
                        "No occurrences match the search"
                    kindChooser.selection.isEmpty() -> "No constructs selected; choose some with the constructs button"
                    asking && question == null -> "Ask a question above to filter occurrences"
                    asking && rankingProgress != null -> "Ranking occurrences…"
                    asking -> "No ranked occurrences at or above ${thresholdSlider.value}%"
                    changedOnly -> "No selected constructs on changed lines"
                    else -> "No occurrences of the selected constructs"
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

    private fun clearTree(emptyMessage: String) {
        flatItems = emptyList()
        filteredReport = null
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
            if (child.userObject is ErrorDirectoryNode) {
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
        chatOccurrenceButton.isEnabled = project != null
        chatFileButton.isEnabled = project != null
        askOccurrenceButton.isEnabled = true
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
        chatOccurrenceButton.isEnabled = false
        chatFileButton.isEnabled = false
        askOccurrenceButton.isEnabled = false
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
        val requestedMode =
            (viewModeCombo.selectedItem as? ErrorViewMode)
                ?: if (cardContent.isDiff) ErrorViewMode.DIFF else ErrorViewMode.FULL_FILE

        val reviewFile = source as? ReviewFile
        val effectiveMode =
            if (requestedMode == ErrorViewMode.DIFF &&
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

    private fun sourceText(
        source: ReviewSource?,
        side: ErrorHandlingSide,
    ): String? =
        when (source) {
            null -> null
            is PatchSource -> if (side == ErrorHandlingSide.BEFORE) source.before else source.after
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
        val mode = if (snippet) ErrorViewMode.SNIPPET else ErrorViewMode.FULL_FILE
        val snippetData: ErrorSnippet? =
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
                                if (item.range.side == ErrorHandlingSide.BEFORE) SourceSide.BEFORE else SourceSide.AFTER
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
        snippetData: ErrorSnippet?,
    ) {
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
    }

    private fun showDiffViewer(
        file: ReviewFile,
        item: RangeItem,
        revision: Int,
    ) {
        val diffSide = if (item.range.side == ErrorHandlingSide.BEFORE) Side.LEFT else Side.RIGHT
        val key = ViewerKey(item.file.path, item.range.side, ErrorViewMode.DIFF, revision, null)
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

        val side = if (item.range.side == ErrorHandlingSide.BEFORE) Side.LEFT else Side.RIGHT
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

    internal fun toggleChat(scope: ErrorChatScope) {
        if (shownChatKey == scope.key) hideChat() else openChat(scope)
    }

    internal fun openChat(scope: ErrorChatScope) {
        val wallChats = chats.value ?: return
        chatScopes[scope.key] = scope
        val panel =
            chatPanels.getOrPut(scope.key) {
                WallChatPanel(
                    path = scope.key,
                    chats = wallChats,
                    words = errorChatText(scope),
                    id = "error-handling",
                    onClose = { if (shownChatKey == scope.key) hideChat() },
                )
            }
        chatDock.components.filterIsInstance<WallChatPanel>().forEach(chatDock::remove)
        chatDock.add(panel, BorderLayout.CENTER)
        shownChatKey = scope.key
        val text = errorChatText(scope)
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
                        val source = cardContent?.files?.firstOrNull { it.path == scope.file.path }
                        ErrorChatTarget(scope, source, cardContent?.isDiff == true)
                    } ?: return "The selected construct context is no longer available."
                val complete =
                    completion()
                        ?: return "No LLM model is configured. Set one up in Insight Chat settings."
                val budget = configuredChatBudget(ChatProfile.FOCUSED)
                return errorHandlingChatBackend(target, complete, chatTools(), budget).reply(messages, onToolCall)
            }
        }

    internal fun currentExport(): Pair<List<ErrorExportEntry>, ErrorExportContext> {
        val cardContent = content
        val selectedKinds = kindChooser.selection
        val isDiff = cardContent?.isDiff == true
        val changedOnly = isDiff && changedOnlyCheckBox.isSelected
        if (isTopicsActive() || isChatsActive()) {
            val entries =
                if (isChatsActive()) {
                    chatsTab.visibleCases().map { ErrorExportEntry(it.file, it.range) }
                } else {
                    baseFilteredReport()
                        ?.files
                        .orEmpty()
                        .sortedBy { it.path }
                        .flatMap { file -> file.ranges.map { ErrorExportEntry(file, it) } }
                }
            return entries to
                ErrorExportContext(
                    kinds = selectedKinds,
                    changedOnly = changedOnly,
                    isDiff = isDiff,
                    ignorePatterns = activeIgnore.patterns,
                    search = activeSearch.takeUnless { it.isEmpty },
                )
        }
        val question = askedQuestion?.takeIf { isAskActive() }
        val entries = flatItems.map { ErrorExportEntry(it.file, it.range, it.score?.takeIf { question != null }) }
        return entries to
            ErrorExportContext(
                kinds = selectedKinds,
                changedOnly = changedOnly,
                isDiff = isDiff,
                ignorePatterns = activeIgnore.patterns,
                search = activeSearch.takeUnless { it.isEmpty },
                question = question,
                thresholdPercent = if (question != null) thresholdSlider.value else null,
                rankedByScore = question != null && sortByScoreCheckBox.isSelected,
            )
    }

    private fun updateExportEnabled() {
        exportButton.isEnabled = if (isChatsActive()) chatsTab.cardCount() > 0 else currentExport().first.isNotEmpty()
    }

    internal fun exportMenu(): JPopupMenu =
        JPopupMenu().apply {
            populateErrorExportMenu(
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
                    val key = obj.file.path to obj.range
                    val scoreFailure = scoringFailures[key]
                    when {
                        obj.score != null -> append("${(obj.score * 100).toInt()}%  ", SCORE_ATTRIBUTES)
                        key in scoringItems -> append("scoring…  ", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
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

        private fun formatLineSpan(range: ErrorHandlingRange): String =
            if (range.startLine == range.endLine) "L${range.startLine}" else "L${range.startLine}–${range.endLine}"
    }
}

private val EXPORT_LOG = logger<ErrorHandlingPage>()

internal fun populateErrorExportMenu(
    menu: JMenu,
    project: Project?,
    scope: () -> CoroutineScope,
    isDisposed: () -> Boolean,
    entriesProvider: () -> Pair<List<ErrorExportEntry>, ErrorExportContext>,
) = populateErrorExportMenu(
    addItem = menu::add,
    addSeparator = menu::addSeparator,
    project = project,
    scope = scope,
    isDisposed = isDisposed,
    entriesProvider = entriesProvider,
)

internal fun populateErrorExportMenu(
    addItem: (JMenuItem) -> JMenuItem,
    addSeparator: () -> Unit,
    project: Project?,
    scope: () -> CoroutineScope,
    isDisposed: () -> Boolean,
    entriesProvider: () -> Pair<List<ErrorExportEntry>, ErrorExportContext>,
) {
    for (format in ErrorHandlingExportFormat.entries) {
        addItem(
            JMenuItem("Copy as ${format.label}", AllIcons.Actions.Copy).apply {
                addActionListener {
                    val (entries, context) = entriesProvider()
                    val text = formatErrorExport(entries, format, context)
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
    for (format in ErrorHandlingExportFormat.entries) {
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
                    val text = formatErrorExport(entries, format, context)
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
