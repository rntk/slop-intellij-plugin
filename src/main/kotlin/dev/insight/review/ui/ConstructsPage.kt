package dev.insight.review.ui

import com.intellij.diff.util.Side
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.util.Disposer
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.ChatTool
import dev.insight.agent.projectContextTools
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.decisions.DecisionFn
import dev.insight.diff.DiffFileEditor
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeExclusions
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.review.SummaryNode
import dev.insight.review.constructs.ConstructChatScope
import dev.insight.review.constructs.ConstructChatTarget
import dev.insight.review.constructs.ConstructDirectoryNode
import dev.insight.review.constructs.ConstructExportContext
import dev.insight.review.constructs.ConstructExportEntry
import dev.insight.review.constructs.ConstructFileNode
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.ConstructReport
import dev.insight.review.constructs.ConstructResult
import dev.insight.review.constructs.ConstructSearchField
import dev.insight.review.constructs.ConstructSide
import dev.insight.review.constructs.FileConstructs
import dev.insight.review.constructs.constructSourceText
import dev.insight.review.constructs.normalizeRankQuestion
import dev.insight.review.wall.WallChatPanel
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredDecisions
import dev.insight.settings.configuredPrompts
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.cancel
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath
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

    private var content: ConstructsCard? = null
    private var filteredReport: ConstructReport? = null
    private var syncingMode = false
    private var userChosenMode: ConstructViewMode? = null
    private var disposed = false

    private val summaryLabel =
        JBLabel("Constructs").apply {
            name = "constructs-summary"
            font = JBFont.label().asBold()
        }

    private val filters =
        ConstructFilters(
            project,
            sourceText = ::searchSourceText,
            kindsChanged = { rebuildTreeAndSelection() },
            changedOnlyToggled = { if (!browse.isSyncing) rebuildTreeAndSelection() },
            scopeChanged = ::rescope,
            relayout = ::relayout,
        )

    internal val kindChooser get() = filters.kindChooser
    internal val kindFilterButton: JButton get() = kindChooser.button
    internal val changedOnlyCheckBox get() = filters.changedOnlyCheckBox
    internal val ignorePatternsArea get() = filters.ignorePatternsArea
    internal val clearIgnoreButton get() = filters.clearIgnoreButton
    internal val ignoreConstructLabel get() = filters.ignoreConstructLabel
    internal val ignorePanel: JPanel get() = filters.ignorePanel
    internal val ignoreToggleButton get() = filters.ignoreToggleButton
    internal val searchField get() = filters.searchField
    internal val searchFieldsButton get() = filters.searchFieldsButton

    internal fun searchFieldsMenu(): JPopupMenu = filters.searchFieldsMenu()

    internal fun setIgnorePatterns(text: String) = filters.setIgnorePatterns(text)

    /** Sets the search box to [query] over [fields] and applies it at once, skipping the typing debounce. */
    internal fun setSearch(
        query: String,
        fields: Set<ConstructSearchField> = filters.search.fields,
    ) = filters.setSearch(query, fields)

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

    private val browse =
        ConstructBrowseTree(
            selectionChanged = ::showSelection,
            contextMenu = ::treeContextMenu,
            renderer =
                ConstructTreeRenderer(
                    isDiff = { content?.isDiff == true },
                    isScoring = { ranking.isScoring(it) },
                    scoringFailure = { ranking.scoringFailure(it) },
                ),
        )
    internal val tree get() = browse.tree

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
            if (chatPane.shownKey != null) {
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

    private val sourceViewer = ConstructSourceViewer(project, focusFallback = tree, openDiff = ::openDiff)

    private val chatPane: ConstructChatPane =
        ConstructChatPane(
            project,
            viewer = sourceViewer.component,
            completion = completion,
            chatTools = chatTools,
            target = ::chatTarget,
        )

    // Rank filter: scores occurrences against a yes/no question with the Decisions API.
    private val rankingScope = lazy { uiCoroutineScope(project) }
    private val ranking =
        ConstructRankingController(
            project,
            scope = { rankingScope.value },
            decisions = decisions,
            prompts = ::configuredPrompts,
            input = ::rankingInput,
            changed = ::rebuildTreeAndSelection,
            statusChanged = ::updateRankingStatus,
        )

    /** Counts for the asked question within the current kind and diff filter. */
    private var askStats: ConstructAskStats? = null

    private val rankBar: ConstructRankBar =
        ConstructRankBar(
            rankOrStop = ::rankOrStop,
            clearRank = ::clearRank,
            thresholdChanged = {
                rankBar.showQuestion(ranking.question)
                if (isRankActive()) rebuildTreeAndSelection()
            },
            relayout = ::relayout,
        )

    internal val questionField get() = rankBar.questionField
    internal val rankButton get() = rankBar.rankButton
    internal val clearRankButton get() = rankBar.clearRankButton
    internal val thresholdSlider get() = rankBar.thresholdSlider
    internal val rankingStatusLabel get() = rankBar.statusLabel
    internal val rankPanel: JPanel get() = rankBar.panel
    internal val rankToggleButton get() = rankBar.toggleButton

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
                    add(chatPane.component, BorderLayout.CENTER)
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
        topicsTab.update(ready?.report?.filtered(ignore = filters.ignore), filteredReport, content?.files.orEmpty())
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
        val index = browse.items.indexOfFirst { it.file.path == path && it.range == range }
        if (index >= 0) browse.select(index, syncTree = true)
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
                    add(filters.searchRow, BorderLayout.CENTER)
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

    /** True while a question filters the occurrences in every tab. */
    internal fun isRankActive(): Boolean = ranking.question != null

    /** Stops filtering by the question; cached scores are kept for when it is ranked again. */
    internal fun clearRank() = ranking.clear()

    internal fun threshold(): Double = thresholdSlider.value / 100.0

    private fun rankOrStop() {
        // A stopped run says so and rebuilds the tree itself.
        if (ranking.stop()) return
        rank(questionField.text)
    }

    /** Ranks every occurrence in the current filters against [question], which then filters every tab. */
    internal fun rank(question: String) = ranking.rank(question)

    private fun rankingInput(): ConstructRankingInput? {
        val files = content?.files ?: return null
        return baseFilteredReport()?.let { ConstructRankingInput(it, files) }
    }

    /** Recomputes the status line, the Rank/Stop button, and the rank toggle from the ranking state. */
    private fun updateRankingStatus() {
        rankButton.text = if (ranking.isRunning) "Stop" else "Rank"
        rankBar.showQuestion(ranking.question)
        rankingStatusLabel.text = ranking.status(askStats, thresholdSlider.value)
    }

    /** The rank question in the field, or the last one ranked when the field is empty. */
    private fun currentRankQuestion(): String = normalizeRankQuestion(questionField.text).ifEmpty { ranking.question.orEmpty() }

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
        if (questionField.text != normalized) questionField.text = normalized
        ranking.rankOccurrence(normalized, file, range, searchSourceText(file.path, range.side))
    }

    /** Asks [question] about only [item] in the Answers tab, which it opens on the answer's card. */
    internal fun askChatsAboutOccurrence(
        question: String,
        item: ConstructRangeItem,
    ) {
        mainTabs.selectedComponent = chatsTab.component
        chatsTab.askOccurrence(question, item.file.path, item.range)
    }

    /** Adds the per-occurrence rank score (yes/no) and Answers (LLM answer) actions, each prompting for a question. */
    private fun addAskOccurrenceItems(
        menu: JPopupMenu,
        item: ConstructRangeItem,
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
                        card,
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
                        card,
                    ) {
                        askChatsAboutOccurrence(it, item)
                    }
                }
            },
        )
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
        filters.showDiffControls(next.isDiff)
        syncViewModes(next.isDiff)
        if (preserveSelection) return

        when (val result = next.result) {
            ConstructResult.Loading -> {
                summaryLabel.text = "Constructs · Scanning files…"
                updateKindFilter(null)
                clearTree("Scanning files for constructs…")
                browse.clearSelection()
            }
            is ConstructResult.Failed -> {
                summaryLabel.text = "Constructs · Scan failed"
                updateKindFilter(null)
                clearTree("Scan failed: ${result.message}")
                browse.clearSelection()
            }
            is ConstructResult.Ready -> {
                updateKindFilter(filters.unkinded(result.report))
                rebuildTreeAndSelection()
            }
        }
        syncTopics()
        syncChats()
    }

    internal fun currentItem(): ConstructRangeItem? = browse.currentItem()

    internal fun itemCount(): Int = browse.items.size

    internal fun step(delta: Int) = browse.step(delta)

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

    private fun relayout() {
        card.revalidate()
        card.repaint()
    }

    /** The ignored paths or the search changed, so the kind counts change along with the list. */
    private fun rescope() {
        val ready = content?.result as? ConstructResult.Ready ?: return
        updateKindFilter(filters.unkinded(ready.report))
        rebuildTreeAndSelection()
    }

    private fun searchSourceText(
        path: String,
        side: ConstructSide,
    ): String? = constructSourceText(content?.filesByPath?.get(path), side)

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
                        addActionListener { filters.appendIgnorePattern(CodeExclusions.exact(obj.fullPath, directory = true)) }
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
                        addActionListener { filters.appendIgnorePattern(CodeExclusions.exact(obj.file.path, directory = false)) }
                    },
                )
            }
            is ConstructRangeItem -> {
                addContext(obj.file, obj.range)
                if (project != null) {
                    menu.add(
                        JMenuItem("Chat about occurrence", AllIcons.Toolwindows.ToolWindowMessages).apply {
                            addActionListener {
                                browse.select(obj.globalIndex, syncTree = false)
                                openChat(ConstructChatScope.Occurrence(obj.file, obj.range))
                            }
                        },
                    )
                    menu.add(
                        JMenuItem("Chat about file", AllIcons.Toolwindows.ToolWindowMessages).apply {
                            addActionListener {
                                browse.select(obj.globalIndex, syncTree = false)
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
        return filters.apply(ready.report, cardContent.isDiff)
    }

    private fun isScoringShown(key: Pair<String, ConstructRange>) = ranking.isScoring(key) || ranking.scoringFailure(key) != null

    private fun rebuildTreeAndSelection() {
        val cardContent = content ?: return afterRebuild()
        val ready = cardContent.result as? ConstructResult.Ready ?: return afterRebuild()
        val changedOnly = filters.changedOnly(cardContent.isDiff)
        val base = baseFilteredReport() ?: return afterRebuild()
        val question = ranking.question
        val scores = question?.let { ranking.scores(ConstructRankingInput(base, cardContent.files)) }
        rankBar.showScores(scores.orEmpty().values)
        // Occurrences being scored one at a time, or whose score failed, stay listed so their state shows.
        val listing = constructListing(base, scores, threshold(), listOrderCombo.selectedItem == ListOrder.SCORE, keep = ::isScoringShown)
        askStats = listing.askStats
        val filtered = listing.report
        filteredReport = filtered

        val kindTotal = ready.report.filtered(kinds = kindChooser.selection).totalRanges
        summaryLabel.text = constructSummaryText(filtered.totalRanges, filtered.filesWithConstructs.size, kindTotal)
        summaryLabel.toolTipText = constructSummaryTooltip(ready.report.unsupportedFiles)
        listCountLabel.text = constructListCountText(filtered.totalRanges, question != null)
        listOrderCombo.isVisible = question != null

        val prevSelected = currentItem()
        val items = listing.items
        browse.setListing(listing)
        afterRebuild()

        browse.reload(
            constructTreeEmptyText(
                reportHasNoRanges = ready.report.totalRanges == 0,
                ignoreActive = !filters.ignore.isEmpty,
                allHiddenByIgnore = { ready.report.filtered(ignore = filters.ignore).totalRanges == 0 },
                searchActive = !filters.search.isEmpty,
                searchLeavesNothing = { filters.unkinded(ready.report).totalRanges == 0 },
                noKindsSelected = kindChooser.selection.isEmpty(),
                hasQuestion = question != null,
                ranking = ranking.progress != null,
                thresholdPercent = thresholdSlider.value,
                changedOnly = changedOnly,
            ),
        )

        if (items.isEmpty()) {
            browse.clearSelection()
            return
        }

        browse.select(restoredSelection(items, prevSelected), syncTree = true)
    }

    /** Refreshes what depends on the filtered occurrences: the other tabs, Export, and the rank status. */
    private fun afterRebuild() {
        syncTopics()
        syncChats()
        updateExportEnabled()
        updateRankingStatus()
    }

    private fun clearTree(emptyMessage: String) {
        browse.clear(emptyMessage)
        filteredReport = null
        listCountLabel.text = ""
        listOrderCombo.isVisible = false
        updateExportEnabled()
    }

    /** Updates the toolbar and the viewer for the occurrence selected in the list. */
    private fun showSelection() {
        val item = currentItem()
        if (item == null) {
            prevButton.isEnabled = false
            nextButton.isEnabled = false
            chatButton.isEnabled = false
            openEditorButton.isEnabled = false
            selectionLabel.text = "No selection"
            sourceViewer.clear()
            return
        }
        val count = itemCount()
        prevButton.isEnabled = count > 1
        nextButton.isEnabled = count > 1
        chatButton.isEnabled = project != null
        openEditorButton.isEnabled = true
        selectionLabel.text = "${item.file.path} · ${item.globalIndex + 1} of $count · " +
            "${formatLineSpan(item.range)} · ${item.range.label}" +
            (item.score?.let { " · ${(it * 100).toInt()}% yes" } ?: "")
        renderSelectedRange()
    }

    internal fun toggleChat(scope: ConstructChatScope) = chatPane.toggle(scope)

    internal fun openChat(scope: ConstructChatScope) = chatPane.open(scope)

    internal fun hideChat() = chatPane.hide()

    internal fun shownChatKey(): String? = chatPane.shownKey

    internal fun chatWindow(key: String): WallChatPanel? = chatPane.window(key)

    private fun chatTarget(scope: ConstructChatScope): ConstructChatTarget {
        val cardContent = content
        val source = cardContent?.filesByPath?.get(scope.file.path)
        return ConstructChatTarget(scope, source, cardContent?.isDiff == true)
    }

    private fun openDiff(
        file: ReviewFile,
        side: Side,
        line: Int,
    ): ConstructDiffView {
        val editor = DiffFileEditor(file, project, scrollTo = JBPair.create(side, line))
        return object : ConstructDiffView {
            override val component = editor
            override val panel = editor.panel
            override val isDisposed get() = editor.isDisposed

            override fun editors(side: Side) = editor.editors(side)

            override fun dispose() = Disposer.dispose(editor)
        }
    }

    private fun renderSelectedRange() {
        val cardContent = content ?: return
        val item = currentItem() ?: return
        val requestedMode =
            (viewModeCombo.selectedItem as? ConstructViewMode)
                ?: if (cardContent.isDiff) ConstructViewMode.DIFF else ConstructViewMode.FULL_FILE
        sourceViewer.show(item, cardContent.files.firstOrNull { it.path == item.file.path }, requestedMode, cardContent.revision)
    }

    /** What Export writes: the occurrences the current tab shows, with the filters and rank question that chose them. */
    internal fun currentExport(): Pair<List<ConstructExportEntry>, ConstructExportContext> {
        val cardContent = content
        val isDiff = cardContent?.isDiff == true
        val question = ranking.question
        val browsing = !isTopicsActive() && !isChatsActive()
        val entries =
            if (browsing) {
                browse.items.map { ConstructExportEntry(it.file, it.range, it.score) }
            } else {
                val report = filteredReport
                val scores = if (report != null) ranking.scores(ConstructRankingInput(report, cardContent?.files.orEmpty())) else emptyMap()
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
                changedOnly = filters.changedOnly(isDiff),
                isDiff = isDiff,
                ignorePatterns = filters.ignore.patterns,
                search = filters.search.takeUnless { it.isEmpty },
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
        Disposer.dispose(filters)
        Disposer.dispose(chatPane)
        Disposer.dispose(topicsTab)
        Disposer.dispose(chatsTab)
        Disposer.dispose(ranking)
        if (rankingScope.isInitialized()) rankingScope.value.cancel()
        Disposer.dispose(sourceViewer)
    }
}
