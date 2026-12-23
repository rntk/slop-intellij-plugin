package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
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
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.RawProgressReporter
import com.intellij.platform.util.progress.reportRawProgress
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatRole
import dev.insight.agent.ChatTool
import dev.insight.agent.SourceSide
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.projectContextTools
import dev.insight.chat.ChatBusyRow
import dev.insight.chat.ChatTranscriptPanel
import dev.insight.chat.DeferredBody
import dev.insight.chat.ViewportBodies
import dev.insight.chat.WidthPropagatingStackLayout
import dev.insight.chat.containWheel
import dev.insight.chat.createCopyMessageButton
import dev.insight.chat.scrollBarCanScroll
import dev.insight.context.installContextKeys
import dev.insight.core.WHITESPACE_RUN
import dev.insight.diff.ReviewFile
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolMention
import dev.insight.llm.CompletionFn
import dev.insight.review.PatchSource
import dev.insight.review.ReportLink
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCodeNavigation
import dev.insight.review.ReviewSource
import dev.insight.review.constructs.BatchChatAnswer
import dev.insight.review.constructs.BatchChatCase
import dev.insight.review.constructs.BatchChatCaseOutcome
import dev.insight.review.constructs.ConstructBatchChatCache
import dev.insight.review.constructs.ConstructBatchChatRunner
import dev.insight.review.constructs.ConstructChatScope
import dev.insight.review.constructs.ConstructChatTarget
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.ConstructReport
import dev.insight.review.constructs.ConstructSide
import dev.insight.review.constructs.batchChatMatchesFilter
import dev.insight.review.constructs.batchChatPreviewLine
import dev.insight.review.constructs.batchChatThreadKey
import dev.insight.review.constructs.buildBatchChatCase
import dev.insight.review.constructs.constructChatBackend
import dev.insight.review.constructs.constructChatText
import dev.insight.review.constructs.constructChatWelcome
import dev.insight.review.constructs.constructSourceText
import dev.insight.review.constructs.extractSnippet
import dev.insight.review.constructs.formatConstructLineSpan
import dev.insight.review.constructs.normalizeRankQuestion
import dev.insight.review.wall.WallChatPanel
import dev.insight.review.wall.WallChats
import dev.insight.review.wall.releaseInactive
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredChatBudget
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.keyboardReachable
import dev.insight.ui.paintFocusRing
import dev.insight.ui.showFocusRing
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.MouseWheelListener
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JProgressBar
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.DocumentEvent

/**
 * The Answers tab of the Constructs view: sends the user's question to the LLM once per filtered construct
 * occurrence, displays each answer in a structured card with clickable Report Viewer links, and lets the reader
 * click any item to continue an interactive follow-up chat thread for that occurrence.
 */
internal class ConstructAnswersTab(
    private val project: Project?,
    private val onOpenInEditor: (path: String, line: Int) -> Unit,
    private val revealSite: (path: String, range: ConstructRange) -> Unit,
    private val completion: suspend () -> CompletionFn? = { ChatSettings.getInstance().deferredCompletion() },
    private val chatTools: () -> List<ChatTool> = { project?.let(::projectContextTools).orEmpty() },
    private val contextHost: ConstructContextHost? = null,
) : Disposable {
    internal enum class StateFilter(
        val label: String,
    ) {
        ALL("All"),
        ANSWERED("Answered"),
        WITH_CHAT("With chat"),
        FAILED("Failed"),
        ;

        override fun toString(): String = label
    }

    internal enum class CardTab {
        RESPONSE,
        SOURCE,
    }

    private data class RenderedState(
        val question: String?,
        val answer: BatchChatAnswer?,
        val failure: String?,
        val running: Boolean,
        val pending: Boolean,
        val toolNote: String?,
        val collapsed: Boolean,
        val tab: CardTab,
        val fullFileSource: Boolean,
        val batchRunning: Boolean,
        val followUps: Int,
    )

    private val scope = lazy { uiCoroutineScope(project) }
    private var disposed = false

    private var filteredReport: ConstructReport? = null
    private var sources: List<ReviewSource> = emptyList()
    private var isDiff: Boolean = false
    private var currentCases: List<BatchChatCase> = emptyList()
    private var casesById: Map<String, BatchChatCase> = emptyMap()

    private val cache = ConstructBatchChatCache()
    private var activeQuestion: String? = null
    private var activeJob: Job? = null
    private var activeRun = 0
    private var runTotal = 0
    private var runDone = 0
    private var runNotice: String? = null
    private val pendingIds = HashSet<String>()
    private val runningIds = HashSet<String>()
    private val runningToolNote = HashMap<String, String>()
    private val failures = LinkedHashMap<String, String>()
    private val collapsedIds = HashSet<String>()
    private val activeCardTabs = HashMap<String, CardTab>()
    private val fullFileSourceIds = HashSet<String>()
    private var allCollapsed = false

    // Interactive follow-up chat threads keyed by `batchChatThreadKey(question, caseId)`.
    private val threadCases = LinkedHashMap<String, BatchChatCase>()
    private val chatPanels = HashMap<String, WallChatPanel>()
    private var shownChatKey: String? = null
    private var shownChatCaseId: String? = null
    private var chatSub: Disposable? = null
    private val wallChats =
        lazy {
            project?.let { p ->
                val created =
                    WallChats(
                        project = p,
                        scope = scope.value,
                        backend = ::followUpBackend,
                        welcome = { key ->
                            threadCases[key]?.let { constructChatWelcome(ConstructChatScope.Occurrence(it.file, it.range)) }
                                ?: "Ask follow-up questions about this construct occurrence."
                        },
                        subject = { key ->
                            threadCases[key]?.let { "${it.file.path.substringAfterLast('/')}:${formatConstructLineSpan(it.range)}" }
                                ?: key
                        },
                    )
                chatSub = created.subscribe { key -> onThreadChanged(key) }
                created
            }
        }

    internal val questionField =
        JBTextField().apply {
            name = "construct-answers-question"
            emptyText.text = "Question for every occurrence, e.g. Could this swallow an error?"
            toolTipText = "Sends one focused LLM request per occurrence in the current filter"
            addActionListener { askOrStop() }
        }

    internal val askButton =
        JButton("Get answers").apply {
            name = "construct-answers-ask"
            toolTipText = "Send the question to the LLM once per occurrence in the current filters"
            keyboardReachable()
            addActionListener { askOrStop() }
        }

    internal val historyButton =
        JButton("History", AllIcons.Vcs.History).apply {
            name = "construct-answers-history"
            toolTipText = "Revisit earlier questions"
            isEnabled = false
            keyboardReachable()
            addActionListener { showHistoryPopup() }
        }

    internal val progressBar =
        JProgressBar(0, 1).apply {
            name = "construct-answers-progress"
            isVisible = false
            preferredSize = Dimension(JBUI.scale(110), JBUI.scale(14))
        }

    internal val statusLabel =
        JBLabel().apply {
            name = "construct-answers-status"
            foreground = UIUtil.getContextHelpForeground()
            setAllowAutoWrapping(true)
            setCopyable(true)
        }

    /** Rebuilds the cards once typing in [filterField] pauses, as each rebuild remakes every card. */
    private val filterDebounce = Timer(FILTER_DEBOUNCE_MS) { if (!disposed) rebuildCards() }.apply { isRepeats = false }

    internal val filterField =
        JBTextField(16).apply {
            name = "construct-answers-filter"
            emptyText.text = "Filter answers…"
            toolTipText = "Filter the answer cards by file path, construct kind, or answer text"
            document.addDocumentListener(
                object : DocumentAdapter() {
                    override fun textChanged(e: DocumentEvent) {
                        filterDebounce.restart()
                    }
                },
            )
        }

    internal val stateFilterCombo =
        ComboBox(StateFilter.entries.toTypedArray()).apply {
            name = "construct-answers-state-filter"
            toolTipText = "Filter occurrences by answer or follow-up state"
            addActionListener { rebuildCards() }
        }

    internal val groupByFileCheckBox =
        JBCheckBox("Group by file", true).apply {
            name = "construct-answers-group-by-file"
            toolTipText = "Group occurrence cards under their file header"
            addActionListener { rebuildCards() }
        }

    internal val expandToggleButton =
        JButton("Collapse all").apply {
            name = "construct-answers-expand-toggle"
            toolTipText = "Collapse or expand all visible result cards"
            keyboardReachable()
            addActionListener { toggleExpandAll() }
        }

    private val listPanel =
        ChatTranscriptPanel(JBUI.scale(10)).apply {
            name = "construct-answers-list"
            border = JBUI.Borders.empty(10, 12)
        }

    private val listScroll =
        JBScrollPane(listPanel).apply {
            containWheel()
            border = JBUI.Borders.empty()
            horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED
        }

    /** Builds the answers of cards near the viewport only, as a scan can list thousands of occurrences. */
    private val answerBodies =
        ViewportBodies(listScroll, listPanel, followEnd = false, active = { !disposed }) { (it as? ResultCard)?.answerBody }

    private val listHost =
        JPanel(BorderLayout()).apply {
            add(listScroll, BorderLayout.CENTER)
        }

    private val cardViews = LinkedHashMap<String, ResultCard>()

    /**
     * Cards the filter or grouping hides now, kept so showing them again re-adds them instead of rendering their answers anew.
     * Oldest parked first; at most [MAX_PARKED_CARDS] are kept, since a parked card is cheap to rebuild from the answer cache.
     */
    private val parkedCards = LinkedHashMap<String, ResultCard>()
    private val groupHeaders = HashMap<String, FileGroupHeader>()
    internal var onVisibleCasesChanged: () -> Unit = {}

    private val chatTitle =
        JBLabel().apply {
            name = "construct-answers-chat-title"
            font = JBFont.label().asBold()
        }

    private val viewCodeFromChatButton =
        compactIconButton(
            AllIcons.Actions.Preview,
            "Show this occurrence in the Browse tab",
        ) {
            shownChatCaseId?.let { casesById[it] }?.let { c -> revealSite(c.file.path, c.range) }
        }.apply { name = "construct-answers-chat-view-code" }

    private val openEditorFromChatButton =
        compactIconButton(
            AllIcons.Actions.EditSource,
            "Open this occurrence in the IDE editor",
        ) {
            shownChatCaseId?.let { casesById[it] }?.let { c -> onOpenInEditor(c.file.path, c.range.startLine) }
        }.apply { name = "construct-answers-chat-open-editor" }

    private val chatDock =
        JPanel(BorderLayout()).apply {
            name = "construct-answers-chat-dock"
            minimumSize = Dimension(JBUI.scale(280), 0)
            border = JBUI.Borders.customLineLeft(JBColor.border())
            val header =
                JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                    border =
                        JBUI.Borders.compound(
                            JBUI.Borders.customLineBottom(JBColor.border()),
                            JBUI.Borders.empty(6, 10),
                        )
                    add(chatTitle, BorderLayout.CENTER)
                    add(
                        JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(2), 0)).apply {
                            isOpaque = false
                            add(viewCodeFromChatButton)
                            add(openEditorFromChatButton)
                        },
                        BorderLayout.EAST,
                    )
                }
            add(header, BorderLayout.NORTH)
        }

    internal val splitter =
        JBSplitter(false, 0.56f).apply {
            name = "construct-answers-splitter"
            firstComponent = listHost
        }

    val component: JPanel =
        JPanel(BorderLayout()).apply {
            name = "construct-answers-tab"
            add(buildControls(), BorderLayout.NORTH)
            add(splitter, BorderLayout.CENTER)
            updateStatus()
            rebuildCards()
        }

    private fun buildControls(): JComponent =
        JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            border =
                JBUI.Borders.compound(
                    JBUI.Borders.customLineBottom(JBColor.border()),
                    JBUI.Borders.empty(8, 10),
                )
            add(
                JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                    isOpaque = false
                    add(questionField, BorderLayout.CENTER)
                    add(
                        JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                            isOpaque = false
                            add(askButton)
                            add(historyButton)
                        },
                        BorderLayout.EAST,
                    )
                },
                BorderLayout.NORTH,
            )
            add(
                JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    isOpaque = false
                    add(
                        JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                            isOpaque = false
                            add(progressBar)
                            add(statusLabel)
                        },
                        BorderLayout.CENTER,
                    )
                    add(
                        JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
                            isOpaque = false
                            add(filterField)
                            add(stateFilterCombo)
                            add(groupByFileCheckBox)
                            add(expandToggleButton)
                        },
                        BorderLayout.EAST,
                    )
                },
                BorderLayout.SOUTH,
            )
        }

    /** Updates the cases from the filtered scan while retaining the full file context for each request. */
    fun update(
        filtered: ConstructReport?,
        files: List<ReviewSource>,
        isDiff: Boolean,
        unfiltered: ConstructReport? = filtered,
    ) {
        this.filteredReport = filtered
        this.sources = files
        this.isDiff = isDiff
        val byPath = files.associateBy { it.path }
        val contextByPath = unfiltered?.files.orEmpty().associateBy { it.path }
        val built =
            if (filtered == null) {
                emptyList()
            } else {
                filtered.files.flatMap { file ->
                    val contextFile = contextByPath[file.path] ?: file
                    file.ranges.map { range ->
                        buildBatchChatCase(contextFile, range, byPath[file.path], isDiff)
                    }
                }
            }
        currentCases = built
        casesById = built.associateBy { it.id }
        val validIds = casesById.keys
        pendingIds.retainAll(validIds)
        runningIds.retainAll(validIds)
        runningToolNote.keys.retainAll(validIds)
        failures.keys.retainAll(validIds)
        activeCardTabs.keys.retainAll(validIds)
        fullFileSourceIds.retainAll(validIds)
        if (shownChatCaseId != null && shownChatCaseId !in validIds) hideChat()
        rebuildCards()
        updateStatus()
    }

    internal fun isRunning(): Boolean = activeJob?.isActive == true

    internal fun shownChatCaseId(): String? = shownChatCaseId

    internal fun activeChatPanel(): WallChatPanel? = shownChatKey?.let { chatPanels[it] }

    internal fun cardCount(): Int = cardViews.size

    /** The card shown for [caseId]; for tests. */
    internal fun cardView(caseId: String): JComponent? = cardViews[caseId]

    internal fun visibleCases(): List<BatchChatCase> = cardViews.keys.map { casesById.getValue(it) }

    internal fun cardAnswerText(caseId: String): String? = cardViews[caseId]?.answer?.markdown

    internal fun cardLinks(caseId: String): List<ReportLink> = cardViews[caseId]?.renderedLinks().orEmpty()

    internal fun cardFollowUpCount(caseId: String): Int = followUpCount(caseId)

    internal fun cardTab(caseId: String): CardTab? = cardViews[caseId]?.activeTab()

    internal fun selectCardTab(
        caseId: String,
        tab: CardTab,
    ) {
        cardViews[caseId]?.selectTab(tab)
    }

    internal fun cardSourceText(caseId: String): String? = cardViews[caseId]?.sourceViewerText()

    internal fun activeSourceEditorCount(): Int = cardViews.values.count { it.hasLiveSourceEditor() }

    private fun askOrStop() {
        if (isRunning()) {
            stop()
            return
        }
        ask(questionField.text)
    }

    private fun invalidateRun() {
        activeRun++
        activeJob?.cancel()
        activeJob = null
        pendingIds.clear()
        runningIds.clear()
        runningToolNote.clear()
    }

    internal fun stop() {
        invalidateRun()
        runNotice = "Stopped. Get answers again to answer the remaining occurrences."
        updateStatus()
        refreshAllCards()
    }

    /**
     * Queries the LLM separately for each filtered occurrence not yet cached for [question].
     * Cached answers appear immediately; remaining cases stream in as their requests finish.
     */
    internal fun ask(question: String) {
        val normalized = normalizeRankQuestion(question)
        if (normalized.isEmpty()) {
            runNotice = "Type a question first."
            updateStatus()
            return
        }
        if (questionField.text != normalized) questionField.text = normalized
        invalidateRun()
        if (normalized != activeQuestion && shownChatKey != null) hideChat()
        activeQuestion = normalized
        failures.clear()
        runNotice = null
        val cases = currentCases
        if (filteredReport == null) {
            runNotice = "Wait for the scan to finish, then get answers."
            rebuildCards()
            updateStatus()
            return
        }
        if (cases.isEmpty()) {
            runNotice = "No construct occurrences in the current filter."
            rebuildCards()
            updateStatus()
            return
        }

        val cached = cache.answers(normalized)
        val pending = cases.filter { it.id !in cached }
        historyButton.isEnabled = cache.questions().isNotEmpty()
        if (pending.isEmpty()) {
            rebuildCards()
            updateStatus()
            return
        }
        runCases(normalized, pending)
    }

    /** Re-runs the LLM request for a single failed or uncached occurrence. */
    internal fun retryCase(caseId: String) {
        if (isRunning()) return
        val question = activeQuestion ?: return
        val case = casesById[caseId] ?: return
        failures.remove(caseId)
        cache.remove(question, caseId)
        runNotice = null
        runCases(question, listOf(case))
    }

    /** The question shown in the field, or the last one asked when the field is empty. */
    internal fun currentQuestion(): String = normalizeRankQuestion(questionField.text).ifEmpty { activeQuestion.orEmpty() }

    /**
     * Asks [question] about only the occurrence at [path] and [range] and reveals its card; other occurrences keep
     * their cached answers and are not sent. Returns false when the current filter does not list the occurrence.
     */
    internal fun askOccurrence(
        question: String,
        path: String,
        range: ConstructRange,
    ): Boolean {
        val case = currentCases.firstOrNull { it.file.path == path && it.range == range }
        if (case == null) {
            runNotice = "That occurrence is not in the current filter."
            updateStatus()
            return false
        }
        askCase(question, case.id)
        return true
    }

    /**
     * Answers [question] for one case, reusing a cached answer. A running batch stops first unless it is already
     * answering this case; its answers stay cached, so Get answers resumes the rest.
     */
    private fun askCase(
        question: String,
        caseId: String,
    ) {
        val normalized = normalizeRankQuestion(question)
        if (normalized.isEmpty()) {
            runNotice = "Type a question first."
            updateStatus()
            return
        }
        val case = casesById[caseId] ?: return
        if (questionField.text != normalized) questionField.text = normalized
        val sameQuestion = normalized == activeQuestion
        if (sameQuestion && isRunning() && (caseId in pendingIds || caseId in runningIds)) {
            revealCase(caseId)
            return
        }
        val stoppedBatch = isRunning()
        invalidateRun()
        if (!sameQuestion) {
            if (shownChatKey != null) hideChat()
            activeQuestion = normalized
            failures.clear()
        }
        failures.remove(caseId)
        runNotice = if (stoppedBatch) "Stopped the batch to ask about one occurrence; Get answers resumes the rest." else null
        if (caseId in cache.answers(normalized)) {
            rebuildCards()
            updateStatus()
        } else {
            runCases(normalized, listOf(case))
        }
        revealCase(caseId)
    }

    /** Expands and scrolls to [caseId]'s card, clearing card filters that hide it. */
    private fun revealCase(caseId: String) {
        if (caseId !in cardViews) {
            if (filterField.text.isNotEmpty()) filterField.text = ""
            flushFilter()
            if (stateFilterCombo.selectedItem != StateFilter.ALL) stateFilterCombo.selectedItem = StateFilter.ALL
        }
        val card = cardViews[caseId] ?: return
        if (collapsedIds.remove(caseId)) card.syncExpandedState()
        relayoutList()
        scrollCardIntoView(card)
    }

    private fun runCases(
        question: String,
        pending: List<BatchChatCase>,
    ) {
        val run = activeRun

        fun isCurrent() = !disposed && run == activeRun
        pending.forEach { pendingIds += it.id }
        runTotal = pending.size
        runDone = 0
        val tools = chatTools()
        val budget = runCatching { configuredChatBudget(ChatProfile.FOCUSED) }.getOrElse { ChatBudget.of(ChatProfile.FOCUSED) }

        val job =
            scope.value.launch(Dispatchers.EDT, start = CoroutineStart.LAZY) {
                suspend fun execute(progress: RawProgressReporter?) {
                    val complete = completion()
                    if (complete == null) {
                        if (isCurrent()) {
                            pendingIds.clear()
                            runningIds.clear()
                            runningToolNote.clear()
                            runNotice = "No LLM model is configured. Set one up in Insight Chat settings."
                        }
                        return
                    }
                    val defaultLabel =
                        runCatching {
                            ChatSettings
                                .getInstance()
                                .state.defaultModel
                                ?.label
                        }.getOrNull()
                    progress?.text(
                        if (pending.size ==
                            1
                        ) {
                            "Asking LLM about 1 occurrence…"
                        } else {
                            "Asking LLM about ${pending.size} occurrences…"
                        },
                    )
                    progress?.fraction(0.0)
                    ConstructBatchChatRunner(
                        complete = complete,
                        tools = tools,
                        budget = budget,
                        defaultModelLabel = defaultLabel,
                    ).run(
                        question = question,
                        cases = pending,
                        onCaseStarted = { caseId ->
                            withContext(Dispatchers.EDT) {
                                if (isCurrent()) {
                                    pendingIds.remove(caseId)
                                    runningIds.add(caseId)
                                    cardViews[caseId]?.refreshState()
                                }
                            }
                        },
                        onToolCall = { caseId, event ->
                            currentCoroutineContext().ensureActive()
                            withContext(Dispatchers.EDT) {
                                if (!isCurrent()) return@withContext
                                val note = "Using ${event.name}…"
                                runningToolNote[caseId] = note
                                cardViews[caseId]?.updateBusyLabel(note)
                            }
                        },
                    ) { outcome ->
                        currentCoroutineContext().ensureActive()
                        withContext(Dispatchers.EDT) {
                            if (!isCurrent()) return@withContext
                            runningIds.remove(outcome.caseId)
                            runningToolNote.remove(outcome.caseId)
                            when (outcome) {
                                is BatchChatCaseOutcome.Answered -> {
                                    failures.remove(outcome.caseId)
                                    cache.record(question, outcome.answer)
                                    historyButton.isEnabled = cache.questions().isNotEmpty()
                                }
                                is BatchChatCaseOutcome.Failed -> {
                                    failures[outcome.caseId] = outcome.error
                                }
                            }
                            runDone++
                            progress?.fraction(runDone.toDouble() / runTotal.coerceAtLeast(1))
                            refreshFilteredCase(outcome.caseId)
                            updateStatus()
                        }
                    }
                }

                try {
                    if (project == null) {
                        execute(null)
                    } else {
                        withBackgroundProgress(project, "Asking LLM about construct occurrences", cancellable = true) {
                            reportRawProgress { execute(it) }
                        }
                    }
                } catch (e: CancellationException) {
                    if (isCurrent()) {
                        pendingIds.clear()
                        runningIds.clear()
                        runningToolNote.clear()
                        runNotice = "Stopped. Get answers again to answer the remaining occurrences."
                    }
                    throw e
                } finally {
                    if (isCurrent()) {
                        pendingIds.clear()
                        runningIds.clear()
                        runningToolNote.clear()
                        activeJob = null
                        updateStatus()
                        refreshAllCards()
                    }
                }
            }
        activeJob = job
        job.start()
        rebuildCards()
        updateStatus()
    }

    /** Opens or focuses the docked follow-up chat thread for [caseId]. */
    internal fun openThread(caseId: String) {
        val chats = wallChats.value ?: return
        val case = casesById[caseId] ?: return
        val question = activeQuestion ?: return
        val threadKey = batchChatThreadKey(question, case.id)
        threadCases[threadKey] = case

        val answer = cache.answers(question)[case.id]
        if (answer != null) {
            chats.ensureSeeded(
                threadKey,
                listOf(
                    ChatMessage(ChatRole.USER, question),
                    ChatMessage(ChatRole.ASSISTANT, answer.markdown, model = answer.model),
                ),
            )
        }

        val scopeTarget = ConstructChatScope.Occurrence(case.file, case.range)
        val panel =
            chatPanels.getOrPut(threadKey) {
                WallChatPanel(
                    path = threadKey,
                    chats = chats,
                    words = constructChatText(scopeTarget),
                    id = "construct-answers",
                    onClose = { if (shownChatKey == threadKey) hideChat() },
                    navigator = linkNavigatorFor(case),
                )
            }
        chatDock.components.filterIsInstance<WallChatPanel>().forEach(chatDock::remove)
        chatPanels.releaseInactive { it == threadKey }
        chatDock.add(panel, BorderLayout.CENTER)
        val previousCaseId = shownChatCaseId
        shownChatKey = threadKey
        shownChatCaseId = caseId
        val text = constructChatText(scopeTarget)
        chatTitle.text = text.title
        chatTitle.toolTipText = text.titleTooltip
        if (splitter.secondComponent !== chatDock) splitter.secondComponent = chatDock
        previousCaseId?.let { cardViews[it]?.repaint() }
        cardViews[caseId]?.let { card ->
            card.repaint()
            scrollCardIntoView(card)
        }
        chatDock.revalidate()
        chatDock.repaint()
        SwingUtilities.invokeLater { if (shownChatKey == threadKey) panel.input.requestFocusInWindow() }
    }

    internal fun hideChat() {
        val previousCaseId = shownChatCaseId
        shownChatKey = null
        shownChatCaseId = null
        chatDock.components.filterIsInstance<WallChatPanel>().forEach(chatDock::remove)
        splitter.secondComponent = null
        splitter.revalidate()
        splitter.repaint()
        previousCaseId?.let { cardViews[it]?.repaint() }
    }

    private fun onThreadChanged(threadKey: String) {
        val case = threadCases[threadKey] ?: return
        val question = activeQuestion ?: return
        if (threadKey != batchChatThreadKey(question, case.id) || case.id !in casesById) return
        if (stateFilterCombo.selectedItem == StateFilter.WITH_CHAT) {
            refreshFilteredCase(case.id, ResultCard::refreshBadge)
        } else {
            cardViews[case.id]?.refreshBadge()
        }
        updateStatus()
    }

    private fun followUpCount(caseId: String): Int {
        if (!wallChats.isInitialized()) return 0
        val chats = wallChats.value ?: return 0
        val question = activeQuestion ?: return 0
        return chats.followUpCount(batchChatThreadKey(question, caseId))
    }

    private fun followUpBackend(threadKey: String): ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String {
                val target =
                    withContext(Dispatchers.EDT) {
                        val case = threadCases[threadKey] ?: return@withContext null
                        val liveSource = sources.firstOrNull { it.path == case.file.path } ?: case.source
                        ConstructChatTarget(ConstructChatScope.Occurrence(case.file, case.range), liveSource, isDiff)
                    } ?: return "The selected construct context is no longer available."
                val complete =
                    completion()
                        ?: return "No LLM model is configured. Set one up in Insight Chat settings."
                val budget = configuredChatBudget(ChatProfile.FOCUSED)
                return constructChatBackend(target, complete, chatTools(), budget).reply(messages, onToolCall)
            }
        }

    private fun linkNavigatorFor(case: BatchChatCase): ContextualLinkedTextNavigator? {
        val owner = project ?: return null
        val scopeFiles = sources.map { it.path }.ifEmpty { listOf(case.file.path) }
        val scopeSet = scopeFiles.toSet()
        val entrySet = setOf(case.file.path)
        return object : ContextualLinkedTextNavigator {
            override fun defaultFile(): String = case.file.path

            override fun extraFiles(): List<String> = scopeFiles

            override fun contextFiles(): List<String> = (listOf(case.file.path) + scopeFiles).distinct()

            override fun preferredFile(candidates: List<String>): String? =
                summaryPreferredFile(candidates, case.file.path, entrySet, scopeSet)

            override fun rankFiles(candidates: List<String>): List<String> =
                summaryRankFiles(candidates, case.file.path, entrySet, scopeSet)

            override fun linkTooltip(link: ReportLink): String =
                dev.insight.review.linkTooltip(link, inReviewScope = link.primaryPath in scopeSet, isDiffReview = isDiff)

            override fun openFile(
                path: String,
                absolutePath: String?,
                lines: IntRange?,
                column: Int?,
            ) {
                openReportFile(owner, path, lines, column, absolutePath)
            }

            override fun openDeclaration(
                declaration: SymbolCandidate,
                mention: SymbolMention,
            ) {
                openReportFile(owner, declaration.path, declaration.line..declaration.line, declaration.column, declaration.absolutePath)
            }
        }
    }

    private fun showHistoryPopup() {
        val questions = cache.questions()
        if (questions.isEmpty()) return
        JBPopupFactory
            .getInstance()
            .createPopupChooserBuilder(questions)
            .setTitle("Previous Questions")
            .setItemChosenCallback { chosen ->
                questionField.text = chosen
                ask(chosen)
            }.createPopup()
            .showUnderneathOf(historyButton)
    }

    private fun toggleExpandAll() {
        allCollapsed = !allCollapsed
        if (allCollapsed) {
            cardViews.keys.forEach { collapsedIds += it }
        } else {
            collapsedIds.clear()
        }
        expandToggleButton.text = if (allCollapsed) "Expand all" else "Collapse all"
        cardViews.values.forEach { it.syncExpandedState() }
        relayoutList()
    }

    private fun disposeCards() {
        cardViews.values.forEach { it.dispose() }
        cardViews.clear()
        parkedCards.values.forEach { it.dispose() }
        parkedCards.clear()
    }

    /**
     * The card for [case]: one shown or parked before for the same case and title, brought up to date, else a new one. Reusing
     * cards keeps filter, grouping and answer changes from re-rendering every answer's markdown.
     */
    private fun cardFor(
        case: BatchChatCase,
        showFileName: Boolean,
        previous: Map<String, ResultCard>,
    ): ResultCard {
        val reused =
            listOfNotNull(previous[case.id], parkedCards[case.id])
                .firstOrNull { it.case == case && it.showFileName == showFileName }
                ?: return ResultCard(case, showFileName)
        if (parkedCards[case.id] === reused) parkedCards.remove(case.id)
        reused.refreshIfStale()
        return reused
    }

    /** Parks the cards of [previous] that are no longer shown while their case is current, and releases the rest. */
    private fun retireCards(previous: Map<String, ResultCard>) {
        for ((id, card) in previous) {
            if (cardViews[id] === card) continue
            if (casesById[id] == card.case) {
                // Re-insert so the most recently parked card is evicted last.
                parkedCards.remove(id)?.takeIf { it !== card }?.dispose()
                parkedCards[id] = card
                card.park()
            } else {
                card.dispose()
            }
        }
        val stale = parkedCards.filter { (id, card) -> casesById[id] != card.case }
        stale.forEach { (id, card) ->
            parkedCards.remove(id)
            card.dispose()
        }
        val oldest = parkedCards.values.iterator()
        repeat((parkedCards.size - MAX_PARKED_CARDS).coerceAtLeast(0)) {
            oldest.next().dispose()
            oldest.remove()
        }
    }

    /** Applies a typed filter now, as revealing a card or a test needs, instead of after the typing pause. */
    internal fun flushFilter() {
        if (filterDebounce.isRunning) rebuildCards()
    }

    private fun rebuildCards() = keepFocusWithin(listHost) { replaceCards() }

    private fun replaceCards() {
        filterDebounce.stop()
        listPanel.removeAll()
        val previous = LinkedHashMap(cardViews)
        cardViews.clear()
        groupHeaders.clear()
        listHost.removeAll()
        buildCardList(previous)
        retireCards(previous)
    }

    private fun buildCardList(previous: Map<String, ResultCard>) {
        val question = activeQuestion
        val report = filteredReport
        if (report == null) {
            listHost.add(emptyState("Answers appear once the scan finishes."), BorderLayout.CENTER)
            refreshListHost()
            return
        }
        if (currentCases.isEmpty()) {
            listHost.add(emptyState("No construct occurrences in the current filter."), BorderLayout.CENTER)
            refreshListHost()
            return
        }
        if (question == null) {
            listHost.add(
                emptyState(
                    "Type a question above and click Get answers to ask the LLM about each of the ${currentCases.size} occurrences individually.",
                ),
                BorderLayout.CENTER,
            )
            refreshListHost()
            return
        }

        val cached = cache.answers(question)
        val visible = currentCases.filter { matchesCardFilters(it, cached[it.id]) }

        if (visible.isEmpty()) {
            listHost.add(emptyState("No results match the current filter."), BorderLayout.CENTER)
            refreshListHost()
            return
        }

        val grouped = groupByFileCheckBox.isSelected
        if (grouped) {
            val byFile = visible.groupBy { it.file.path }
            for ((path, fileCases) in byFile) {
                val answeredInFile = fileCases.count { it.id in cached }
                val header = FileGroupHeader(path, answeredInFile, fileCases.size) { at -> contextMenu(path, null, at) }
                groupHeaders[path] = header
                listPanel.add(header)
                for (case in fileCases) {
                    val card = cardFor(case, showFileName = false, previous)
                    cardViews[case.id] = card
                    listPanel.add(card)
                }
            }
        } else {
            for (case in visible) {
                val card = cardFor(case, showFileName = true, previous)
                cardViews[case.id] = card
                listPanel.add(card)
            }
        }

        listHost.add(listScroll, BorderLayout.CENTER)
        refreshListHost()
    }

    private fun matchesCardFilters(
        case: BatchChatCase,
        answer: BatchChatAnswer?,
    ): Boolean {
        val error = failures[case.id]
        val matchesState =
            when (stateFilterCombo.selectedItem as? StateFilter ?: StateFilter.ALL) {
                StateFilter.ALL -> true
                StateFilter.ANSWERED -> answer != null
                StateFilter.WITH_CHAT -> followUpCount(case.id) > 0
                StateFilter.FAILED -> error != null
            }
        return matchesState && batchChatMatchesFilter(case, answer, error, filterField.text)
    }

    private fun refreshFilteredCase(
        caseId: String,
        refresh: (ResultCard) -> Unit = ResultCard::refreshState,
    ) {
        val case = casesById[caseId] ?: return
        val question = activeQuestion ?: return
        val cached = cache.answers(question)
        val card = cardViews[caseId]
        if (matchesCardFilters(case, cached[caseId]) != (card != null)) {
            rebuildCards()
            return
        }
        if (card == null) return
        refresh(card)
        relayoutList()
        groupHeaders[case.file.path]?.let { header ->
            val fileCases = visibleCases().filter { it.file.path == case.file.path }
            header.updateAnswered(fileCases.count { it.id in cached }, fileCases.size)
        }
    }

    private fun refreshAllCards() {
        cardViews.values.forEach { it.refreshState() }
        relayoutList()
    }

    private fun relayoutList(keepPosition: Boolean = true) {
        listPanel.revalidate()
        listScroll.revalidate()
        listPanel.repaint()
        answerBodies.update(keepPosition = keepPosition)
    }

    private fun refreshListHost() {
        listHost.revalidate()
        listHost.repaint()
        relayoutList(keepPosition = false)
        onVisibleCasesChanged()
    }

    private fun scrollCardIntoView(card: ResultCard) {
        SwingUtilities.invokeLater {
            if (!card.isDisplayable) return@invokeLater
            listPanel.scrollRectToVisible(card.bounds)
        }
    }

    private fun updateStatus() {
        val running = isRunning()
        askButton.text = if (running) "Stop" else "Get answers"
        progressBar.isVisible = running && runTotal > 0
        if (running && runTotal > 0) {
            progressBar.maximum = runTotal
            progressBar.value = runDone.coerceIn(0, runTotal)
        }
        val question = activeQuestion
        val total = currentCases.size
        val parts = mutableListOf<String>()
        if (running) {
            parts += if (runTotal > 0) "Answering $runDone / $runTotal…" else "Preparing requests…"
        }
        if (question != null) {
            val cached = cache.answers(question)
            val answeredCount = currentCases.count { it.id in cached }
            val failedCount = currentCases.count { it.id in failures }
            val followUpTotal = currentCases.count { followUpCount(it.id) > 0 }
            parts += "$answeredCount of $total answered"
            if (failedCount > 0) parts += "$failedCount failed"
            if (followUpTotal > 0) parts += "$followUpTotal with follow-ups"
        } else if (total > 0) {
            parts += "$total ${if (total == 1) "occurrence" else "occurrences"} ready (1 LLM request each)"
        }
        runNotice?.let { parts += it }
        statusLabel.text = parts.joinToString(" · ")
        val hasCards = currentCases.isNotEmpty() && question != null
        expandToggleButton.isEnabled = hasCards
        filterField.isEnabled = hasCards
        stateFilterCombo.isEnabled = hasCards
        historyButton.isEnabled = cache.questions().isNotEmpty()
    }

    private fun emptyState(message: String) =
        JBLabel(message, SwingConstants.CENTER).apply {
            foreground = UIUtil.getContextHelpForeground()
            border = JBUI.Borders.empty(24)
        }

    override fun dispose() {
        disposed = true
        filterDebounce.stop()
        activeRun++
        activeJob?.cancel()
        activeJob = null
        disposeCards()
        chatSub?.dispose()
        chatSub = null
        chatPanels.values.forEach(Disposer::dispose)
        chatPanels.clear()
        if (wallChats.isInitialized()) wallChats.value?.let(Disposer::dispose)
        if (scope.isInitialized()) scope.value.cancel()
    }

    /** Context… for the occurrence [occurrence] of [path], or for the whole file; empty when the file is not in the scope. */
    private fun contextMenu(
        path: String,
        occurrence: ConstructRange?,
        at: RelativePoint,
    ): JPopupMenu {
        val menu = JPopupMenu()
        val source = sources.firstOrNull { it.path == path } ?: return menu
        addSummaryContextItem(
            menu,
            project,
            fileContextNode(source, occurrence?.let { it.startLine..it.endLine }),
            listOf(source),
            openOnCanvas = contextHost?.openOnCanvas,
            openOnWall = contextHost?.openOnWall,
            reviewDestinations = contextHost?.reviewDestinations?.invoke().orEmpty(),
            summaryActions = contextHost?.summaryActions,
            at = at,
            occurrence = occurrence,
        )
        return menu
    }

    /** Clean file section header shown when cards are grouped by file. */
    private class FileGroupHeader(
        path: String,
        answered: Int,
        total: Int,
        /** The right-click menu of the file, shown at the given point. */
        menu: (RelativePoint) -> JPopupMenu? = { null },
    ) : JPanel(BorderLayout(JBUI.scale(6), 0)) {
        private val countLabel =
            JBLabel().apply {
                foreground = UIUtil.getContextHelpForeground()
                font = JBFont.small()
            }

        init {
            isOpaque = false
            border = JBUI.Borders.empty(6, 2, 2, 2)
            val fileName = path.substringAfterLast('/')
            val parentDir = path.substringBeforeLast('/', "")
            val left =
                JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                    isOpaque = false
                    add(
                        JBLabel(fileName, FileTypeManager.getInstance().getFileTypeByFileName(fileName).icon, SwingConstants.LEFT).apply {
                            font = JBFont.label().asBold()
                        },
                    )
                    if (parentDir.isNotEmpty()) {
                        add(
                            JBLabel(parentDir).apply {
                                foreground = UIUtil.getContextHelpForeground()
                                font = JBFont.small()
                            },
                        )
                    }
                }
            updateAnswered(answered, total)
            add(left, BorderLayout.CENTER)
            add(countLabel, BorderLayout.EAST)
            for (target in listOf(this, left, countLabel)) installContextPopup(target, menu)
        }

        fun updateAnswered(
            answered: Int,
            total: Int,
        ) {
            countLabel.text = "$answered / $total answered"
        }
    }

    /**
     * Structured card for a single construct occurrence with a tabbed header to switch inline
     * between the LLM response and the occurrence's source code.
     * Uses [WidthPropagatingStackLayout] so wrapped Markdown/links measure accurately at the card width.
     */
    private inner class ResultCard(
        val case: BatchChatCase,
        val showFileName: Boolean,
    ) : JPanel(WidthPropagatingStackLayout(0)) {
        var answer: BatchChatAnswer? = null
            private set

        private var hovered = false
        private val toggleButton =
            compactIconButton(AllIcons.General.ArrowDown, "Collapse or expand answer") {
                if (case.id in collapsedIds) collapsedIds.remove(case.id) else collapsedIds.add(case.id)
                syncExpandedState()
                relayoutList()
            }.apply { name = "construct-answers-card-toggle" }

        private val responseTabButton =
            HeaderTabButton(
                "Response",
                AllIcons.Toolwindows.ToolWindowMessages,
            ) {
                selectTab(CardTab.RESPONSE)
            }.apply {
                name = "construct-answers-card-tab-response"
                toolTipText = "Show the LLM response"
            }

        private val sourceTabButton =
            HeaderTabButton(
                "Source",
                FileTypeManager.getInstance().getFileTypeByFileName(case.file.path.substringAfterLast('/')).icon,
            ) {
                selectTab(CardTab.SOURCE)
            }.apply {
                name = "construct-answers-card-tab-source"
                toolTipText = "Show the source code for this occurrence"
            }

        private val chatButton =
            compactIconButton(
                AllIcons.Toolwindows.ToolWindowMessages,
                "Continue interactive follow-up chat for this occurrence",
            ) {
                openThread(case.id)
            }.apply {
                name = "construct-answers-card-chat"
                isVisible = project != null
            }

        private val viewButton =
            compactIconButton(AllIcons.Actions.Preview, "Show in Browse tab") {
                revealSite(case.file.path, case.range)
            }.apply { name = "construct-answers-card-view" }

        private val openButton =
            compactIconButton(AllIcons.Actions.EditSource, "Open in Editor") {
                onOpenInEditor(case.file.path, case.range.startLine)
            }.apply { name = "construct-answers-card-open" }

        private val copyHost = JPanel(BorderLayout()).apply { isOpaque = false }
        private val statusBadge =
            JBLabel().apply {
                font = JBUI.Fonts.smallFont().deriveFont(Font.BOLD)
                border = JBUI.Borders.empty(1, 6)
            }

        private val bodyPanel =
            JPanel(WidthPropagatingStackLayout(JBUI.scale(6))).apply {
                isOpaque = false
                border = JBUI.Borders.empty(8, 12, 10, 12)
            }

        /** The shown answer; null while the card shows something else. */
        var answerBody: DeferredBody? = null
            private set
        private var busyRow: ChatBusyRow? = null
        private var sourceEditor: EditorEx? = null
        private var sourceEditorFullFile: Boolean = false
        private var sourceContainer: JComponent? = null

        /** What the card was last rendered from; [refreshIfStale] skips rendering while it still matches. */
        private var renderedState: RenderedState? = null

        init {
            name = "construct-answers-card:${case.id}"
            isOpaque = false
            add(buildHeader())
            add(bodyPanel)
            installCardContext()
            refreshState()
        }

        fun activeTab(): CardTab = activeCardTabs[case.id] ?: CardTab.RESPONSE

        fun selectTab(tab: CardTab) {
            val wasCollapsed = collapsedIds.remove(case.id)
            if (!wasCollapsed && activeTab() == tab) return
            activeCardTabs[case.id] = tab
            renderBody(answer, failures[case.id], case.id in runningIds, case.id in pendingIds)
            revalidate()
            repaint()
            relayoutList()
        }

        fun hasLiveSourceEditor(): Boolean = sourceEditor?.isDisposed == false

        fun sourceViewerText(): String? = sourceEditor?.takeIf { !it.isDisposed }?.document?.text

        fun dispose() {
            releaseSourceEditor()
        }

        private fun releaseSourceEditor() {
            sourceContainer = null
            sourceEditor?.let { editor ->
                sourceEditor = null
                if (!editor.isDisposed) EditorFactory.getInstance().releaseEditor(editor)
            }
        }

        private fun buildHeader(): JComponent {
            val header =
                JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    isOpaque = false
                    border =
                        JBUI.Borders.compound(
                            JBUI.Borders.customLineBottom(CARD_DIVIDER),
                            JBUI.Borders.empty(0, 10, 0, 10),
                        )
                }
            val tags =
                JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(6, 0)
                    add(toggleButton)
                    add(JBLabel(iconForKind(case.range.kind)))
                    val titleText =
                        if (showFileName) {
                            "${case.file.path.substringAfterLast('/')}:${formatConstructLineSpan(case.range)}"
                        } else {
                            formatConstructLineSpan(case.range)
                        }
                    add(
                        JBLabel(titleText).apply {
                            font = JBFont.label().asBold()
                            toolTipText = "${case.file.path}:${formatConstructLineSpan(case.range)}"
                            installContextPopup(this, ::cardMenu)
                        },
                    )
                    add(PillLabel("${case.range.kind.label} · ${case.range.label}", KIND_PILL_BG, KIND_PILL_FG))
                    if (isDiff && case.range.inDiff) {
                        add(PillLabel("diff", DIFF_PILL_BG, DIFF_PILL_FG))
                    }
                }
            val tabDivider =
                JPanel().apply {
                    isOpaque = true
                    background = CARD_DIVIDER
                    preferredSize = Dimension(JBUI.scale(1), JBUI.scale(16))
                    minimumSize = preferredSize
                    maximumSize = preferredSize
                }
            val tabBar =
                JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                    isOpaque = false
                    add(responseTabButton)
                    add(sourceTabButton)
                }
            val west =
                JPanel(GridBagLayout()).apply {
                    isOpaque = false
                    add(
                        tags,
                        GridBagConstraints().apply {
                            gridx = 0
                            gridy = 0
                            anchor = GridBagConstraints.CENTER
                        },
                    )
                    add(
                        tabDivider,
                        GridBagConstraints().apply {
                            gridx = 1
                            gridy = 0
                            insets = JBUI.insets(0, 4, 0, 2)
                            anchor = GridBagConstraints.CENTER
                        },
                    )
                    add(
                        tabBar,
                        GridBagConstraints().apply {
                            gridx = 2
                            gridy = 0
                            fill = GridBagConstraints.VERTICAL
                            weighty = 1.0
                        },
                    )
                }
            val left =
                JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                    isOpaque = false
                    add(west, BorderLayout.WEST)
                    if (case.range.summary.isNotBlank()) {
                        val trimmed =
                            case.range.summary
                                .replace(WHITESPACE_RUN, " ")
                                .trim()
                        add(
                            JBLabel(trimmed).apply {
                                foreground = UIUtil.getContextHelpForeground()
                                font = JBFont.small()
                                border = JBUI.Borders.empty(6, 0)
                                toolTipText = case.range.summary
                                minimumSize = Dimension(0, preferredSize.height)
                            },
                            BorderLayout.CENTER,
                        )
                    }
                }
            val right =
                JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(6, 0)
                    add(statusBadge)
                    add(copyHost)
                    add(chatButton)
                    add(viewButton)
                    add(openButton)
                }
            val east =
                JPanel(GridBagLayout()).apply {
                    isOpaque = false
                    add(
                        right,
                        GridBagConstraints().apply {
                            anchor = GridBagConstraints.CENTER
                        },
                    )
                }
            header.add(left, BorderLayout.CENTER)
            header.add(east, BorderLayout.EAST)
            installThreadClickTarget(header)
            installThreadClickTarget(tags)
            installThreadClickTarget(west)
            installThreadClickTarget(left)
            return header
        }

        /** The card's menu: Context… for its occurrence, then the actions of its header buttons. */
        private fun cardMenu(at: RelativePoint): JPopupMenu {
            val menu = contextMenu(case.file.path, case.range, at)
            if (project != null) {
                menu.add(
                    JMenuItem(
                        "Follow-up chat",
                        AllIcons.Toolwindows.ToolWindowMessages,
                    ).apply { addActionListener { openThread(case.id) } },
                )
            }
            menu.add(
                JMenuItem(
                    "Show in Browse tab",
                    AllIcons.Actions.Preview,
                ).apply { addActionListener { revealSite(case.file.path, case.range) } },
            )
            return menu
        }

        private fun installCardContext() {
            installContextKeys(
                this,
                focusedBounds = { Rectangle(0, 0, width, minOf(height, JBUI.scale(40))) },
                showMenu = { at -> cardMenu(at).show(at.component, at.originalPoint.x, at.originalPoint.y) },
                showPicker = { at -> cardMenu(at).runContextItem(at.component as JComponent, at.originalPoint.x, at.originalPoint.y) },
            )
        }

        private fun installThreadClickTarget(component: JComponent) {
            if (project == null) return
            installContextPopup(component, ::cardMenu)
            component.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            component.addMouseListener(
                object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) {
                        hovered = true
                        repaint()
                    }

                    override fun mouseExited(e: MouseEvent) {
                        hovered = false
                        repaint()
                    }

                    override fun mouseClicked(e: MouseEvent) {
                        if (SwingUtilities.isLeftMouseButton(e)) openThread(case.id)
                    }
                },
            )
        }

        private fun currentState(): RenderedState {
            val question = activeQuestion
            return RenderedState(
                question = question,
                answer = question?.let { cache.answers(it)[case.id] },
                failure = failures[case.id],
                running = case.id in runningIds,
                pending = case.id in pendingIds,
                toolNote = runningToolNote[case.id],
                collapsed = case.id in collapsedIds,
                tab = activeTab(),
                fullFileSource = case.id in fullFileSourceIds,
                batchRunning = isRunning(),
                followUps = followUpCount(case.id),
            )
        }

        /** Renders the card again only if its answer, run state or view changed since it was last rendered. */
        fun refreshIfStale() {
            if (renderedState != currentState()) refreshState()
        }

        /** Releases the source viewer while the card is hidden; showing the card again renders it anew. */
        fun park() {
            if (!hasLiveSourceEditor()) return
            releaseSourceEditor()
            renderedState = null
        }

        fun refreshState() {
            renderedState = currentState()
            val question = activeQuestion
            answer = question?.let { cache.answers(it)[case.id] }
            val error = failures[case.id]
            val isRunningCase = case.id in runningIds
            val isPendingCase = case.id in pendingIds

            copyHost.removeAll()
            answer?.let { ans ->
                if (ans.markdown.isNotBlank()) {
                    copyHost.add(createCopyMessageButton(ans.markdown, "construct-answers-card"), BorderLayout.CENTER)
                }
            }

            refreshBadge()
            renderBody(answer, error, isRunningCase, isPendingCase)
            revalidate()
            repaint()
        }

        fun refreshBadge() {
            val followUps = followUpCount(case.id)
            renderedState = renderedState?.copy(followUps = followUps)
            val isRunningCase = case.id in runningIds
            val isPendingCase = case.id in pendingIds
            val error = failures[case.id]
            when {
                followUps > 0 -> {
                    statusBadge.isVisible = true
                    statusBadge.text = if (followUps == 1) "1 follow-up" else "$followUps follow-ups"
                    statusBadge.foreground = ACTIVE_ACCENT
                }
                isRunningCase -> {
                    statusBadge.isVisible = true
                    statusBadge.text = "Asking…"
                    statusBadge.foreground = UIUtil.getContextHelpForeground()
                }
                isPendingCase -> {
                    statusBadge.isVisible = true
                    statusBadge.text = "Queued"
                    statusBadge.foreground = UIUtil.getContextHelpForeground()
                }
                error != null -> {
                    statusBadge.isVisible = true
                    statusBadge.text = "Failed"
                    statusBadge.foreground = NamedColorUtil.getErrorForeground()
                }
                else -> {
                    statusBadge.isVisible = false
                    statusBadge.text = ""
                }
            }
        }

        fun syncExpandedState() {
            renderBody(answer, failures[case.id], case.id in runningIds, case.id in pendingIds)
            revalidate()
            repaint()
        }

        fun renderedLinks(): List<ReportLink> = (answerBody?.content as? LinkedTextPane)?.renderedLinks.orEmpty()

        fun updateBusyLabel(text: String) {
            busyRow?.let {
                it.setLabel(text)
                renderedState = renderedState?.copy(toolNote = text)
            }
        }

        private fun syncTabButtons() {
            val tab = activeTab()
            responseTabButton.active = tab == CardTab.RESPONSE
            sourceTabButton.active = tab == CardTab.SOURCE
        }

        private fun renderBody(
            currentAnswer: BatchChatAnswer?,
            error: String?,
            isRunningCase: Boolean,
            isPendingCase: Boolean,
        ) {
            bodyPanel.removeAll()
            busyRow = null
            val previousBody = answerBody
            answerBody = null
            syncTabButtons()
            val collapsed = case.id in collapsedIds
            renderedState =
                renderedState?.copy(
                    answer = currentAnswer,
                    failure = error,
                    running = isRunningCase,
                    pending = isPendingCase,
                    toolNote = runningToolNote[case.id],
                    collapsed = collapsed,
                    tab = activeTab(),
                    fullFileSource = case.id in fullFileSourceIds,
                    batchRunning = isRunning(),
                )
            toggleButton.icon = if (collapsed) AllIcons.General.ArrowRight else AllIcons.General.ArrowDown

            if (collapsed) {
                releaseSourceEditor()
                val preview =
                    when {
                        currentAnswer != null -> batchChatPreviewLine(currentAnswer.markdown).ifEmpty { "(Empty reply)" }
                        isRunningCase -> runningToolNote[case.id] ?: "Asking LLM about this occurrence…"
                        isPendingCase -> "Waiting in queue…"
                        error != null -> "Request failed: $error"
                        else -> "Not answered yet."
                    }
                val label =
                    JBLabel(preview).apply {
                        foreground = if (error != null) NamedColorUtil.getErrorForeground() else UIUtil.getContextHelpForeground()
                        font = JBUI.Fonts.smallFont()
                        toolTipText = "Click to open follow-up chat or expand card"
                    }
                installThreadClickTarget(label)
                bodyPanel.add(label)
                return
            }

            if (activeTab() == CardTab.SOURCE) {
                renderSourceBody()
                return
            }

            releaseSourceEditor()
            when {
                currentAnswer != null -> {
                    // The same answer keeps its body, so a state change neither renders it again nor loses its height.
                    val body =
                        previousBody?.takeIf { it.text == currentAnswer.markdown }
                            ?: DeferredBody(currentAnswer.markdown) { answerComponent(currentAnswer.markdown) }
                    answerBody = body
                    bodyPanel.add(body)
                    val footer =
                        JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                            isOpaque = false
                            border = JBUI.Borders.emptyTop(2)
                            val modelText = currentAnswer.model?.let { "Answered by $it" } ?: "Answered"
                            add(
                                JBLabel(modelText).apply {
                                    foreground = UIUtil.getContextHelpForeground()
                                    font = JBUI.Fonts.smallFont()
                                },
                                BorderLayout.WEST,
                            )
                            if (project != null) {
                                add(
                                    JBLabel("Click to continue chat →").apply {
                                        foreground = ACTIVE_ACCENT
                                        font = JBUI.Fonts.smallFont()
                                    },
                                    BorderLayout.EAST,
                                )
                                installThreadClickTarget(this)
                            }
                        }
                    bodyPanel.add(footer)
                }
                isRunningCase -> {
                    val label = runningToolNote[case.id] ?: "Asking LLM about this occurrence…"
                    bodyPanel.add(ChatBusyRow(label).also { busyRow = it })
                }
                isPendingCase -> {
                    bodyPanel.add(
                        JBLabel("Waiting in queue…").apply {
                            foreground = UIUtil.getContextHelpForeground()
                            font = JBUI.Fonts.smallFont()
                        },
                    )
                }
                error != null -> {
                    val constructRow =
                        JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                            isOpaque = false
                            add(
                                JBLabel("Request failed: $error").apply {
                                    foreground = NamedColorUtil.getErrorForeground()
                                },
                                BorderLayout.CENTER,
                            )
                            add(
                                JButton("Retry", AllIcons.Actions.Refresh).apply {
                                    name = "construct-answers-card-retry"
                                    isEnabled = !isRunning()
                                    keyboardReachable()
                                    addActionListener { retryCase(case.id) }
                                },
                                BorderLayout.EAST,
                            )
                        }
                    bodyPanel.add(constructRow)
                }
                else -> {
                    val askRow =
                        JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                            isOpaque = false
                            add(
                                JBLabel("Not answered yet. Answer this occurrence only, or click Get answers for all.").apply {
                                    foreground = UIUtil.getContextHelpForeground()
                                    font = JBUI.Fonts.smallFont()
                                },
                                BorderLayout.CENTER,
                            )
                            add(
                                JButton("Answer this one").apply {
                                    name = "construct-answers-card-ask"
                                    toolTipText = "Ask the current question about this occurrence only"
                                    isEnabled = !isRunning()
                                    keyboardReachable()
                                    addActionListener { activeQuestion?.let { askCase(it, case.id) } }
                                },
                                BorderLayout.EAST,
                            )
                        }
                    bodyPanel.add(askRow)
                }
            }
        }

        private fun answerComponent(text: String): JComponent =
            if (project != null) {
                LinkedTextPane(project, scope.value).apply {
                    border = JBUI.Borders.empty()
                    navigator = linkNavigatorFor(case)
                    onRendered = {
                        revalidate()
                        repaint()
                        relayoutList()
                    }
                    markdown = text
                }
            } else {
                JBTextArea(text).apply {
                    isEditable = false
                    lineWrap = true
                    wrapStyleWord = true
                    isOpaque = false
                    font = UIUtil.getLabelFont()
                    border = JBUI.Borders.empty()
                }
            }

        private fun renderSourceBody() {
            val liveSource = sources.firstOrNull { it.path == case.file.path } ?: case.source
            val rawText = constructSourceText(liveSource, case.range.side)
            if (rawText == null) {
                releaseSourceEditor()
                bodyPanel.add(
                    JBLabel("Source text unavailable for ${case.file.path}").apply {
                        foreground = UIUtil.getContextHelpForeground()
                        font = JBUI.Fonts.smallFont()
                    },
                )
                return
            }

            val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n')
            val fullFile = case.id in fullFileSourceIds
            val cachedContainer = sourceContainer
            if (sourceEditor != null && !sourceEditor!!.isDisposed && sourceEditorFullFile == fullFile && cachedContainer != null) {
                bodyPanel.add(cachedContainer)
                return
            }

            releaseSourceEditor()
            val snippetData =
                if (fullFile) {
                    null
                } else {
                    extractSnippet(normalized, case.range.startLine, case.range.endLine, SOURCE_SNIPPET_CONTEXT_LINES)
                }
            val totalLines = countNormalizedLines(normalized)
            val shownText = snippetData?.text ?: normalized
            val document = EditorFactory.getInstance().createDocument(shownText)
            val created = EditorFactory.getInstance().createViewer(document, project) as EditorEx
            created.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, case.file.path)
            created.settings.apply {
                isLineNumbersShown = true
                isFoldingOutlineShown = false
                isLineMarkerAreaShown = false
                isUseSoftWraps = false
                additionalLinesCount = 0
                additionalColumnsCount = 0
                isCaretRowShown = false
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

            if (document.lineCount > 0) {
                val firstVisibleLine = snippetData?.firstLine ?: 1
                val startZero = (case.range.startLine - firstVisibleLine).coerceIn(0, document.lineCount - 1)
                val endZero = (case.range.endLine - firstVisibleLine).coerceIn(startZero, document.lineCount - 1)
                val attrs =
                    EditorColorsManager
                        .getInstance()
                        .globalScheme
                        .getAttributes(EditorColors.TEXT_SEARCH_RESULT_ATTRIBUTES)
                        ?: TextAttributes().apply { backgroundColor = SOURCE_HIGHLIGHT_BG }
                created.markupModel.addRangeHighlighter(
                    document.getLineStartOffset(startZero),
                    document.getLineEndOffset(endZero),
                    HighlighterLayer.SELECTION - 1,
                    attrs,
                    HighlighterTargetArea.LINES_IN_RANGE,
                )
                created.caretModel.moveToOffset(document.getLineStartOffset(startZero))
                created.scrollingModel.scrollToCaret(ScrollType.CENTER)
            }

            if (project != null) {
                ReviewCodeNavigation.install(created, project) { line, column ->
                    if (line !in 0 until created.document.lineCount) {
                        null
                    } else {
                        val fileLine = (snippetData?.firstLine ?: 1) + line
                        val sourceSide =
                            if (liveSource is PatchSource) {
                                if (case.range.side == ConstructSide.BEFORE) SourceSide.BEFORE else SourceSide.AFTER
                            } else {
                                SourceSide.CURRENT
                            }
                        ReviewCodeLocation(
                            path = case.file.path,
                            text = normalized,
                            line = fileLine,
                            column = column,
                            absolutePath = case.file.absolutePath.takeIf { it.isNotEmpty() },
                            side = sourceSide,
                            reviewFile = liveSource as? ReviewFile,
                        )
                    }
                }
            }

            val forwardWheel =
                MouseWheelListener { event ->
                    val canScrollVertically = scrollBarCanScroll(created.scrollPane.verticalScrollBar)
                    if (!event.isShiftDown && !canScrollVertically) {
                        listScroll.dispatchEvent(SwingUtilities.convertMouseEvent(event.component, event, listScroll) as MouseWheelEvent)
                        event.consume()
                    }
                }
            listOf(created.contentComponent, created.gutterComponentEx, created.scrollPane).forEach {
                it.addMouseWheelListener(forwardWheel)
            }

            val lineHeight = created.lineHeight.coerceAtLeast(JBUI.scale(16))
            val rawHeight = document.lineCount.coerceAtLeast(1) * lineHeight + JBUI.scale(10)
            val minH = if (fullFile) JBUI.scale(120) else JBUI.scale(60)
            val maxH = if (fullFile) JBUI.scale(420) else JBUI.scale(340)
            val viewerHeight = rawHeight.coerceIn(minH, maxH)

            val editorFrame =
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    border = JBUI.Borders.customLine(CARD_BORDER, 1)
                    preferredSize = Dimension(0, viewerHeight)
                    add(created.component, BorderLayout.CENTER)
                }

            val footer =
                JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    isOpaque = false
                    val shownCount = snippetData?.let { it.lastLine - it.firstLine + 1 } ?: totalLines
                    val infoText =
                        if (snippetData != null) {
                            "Lines ${snippetData.firstLine}–${snippetData.lastLine} of $totalLines"
                        } else {
                            "Full file · $totalLines ${if (totalLines == 1) "line" else "lines"}"
                        }
                    add(
                        JBLabel(infoText).apply {
                            foreground = UIUtil.getContextHelpForeground()
                            font = JBUI.Fonts.smallFont()
                            toolTipText = case.file.path
                        },
                        BorderLayout.WEST,
                    )

                    val snippetWouldTrim = totalLines > shownCount || fullFile
                    if (snippetWouldTrim) {
                        val modeButton =
                            JButton(if (fullFile) "Show snippet" else "Show full file").apply {
                                name = "construct-answers-card-source-mode"
                                isContentAreaFilled = false
                                isBorderPainted = false
                                isFocusPainted = false
                                font = JBUI.Fonts.smallFont()
                                foreground = ACTIVE_ACCENT
                                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                                border = JBUI.Borders.empty(1, 4)
                                keyboardReachable()
                                showFocusRing()
                                addActionListener {
                                    if (case.id in fullFileSourceIds) fullFileSourceIds.remove(case.id) else fullFileSourceIds.add(case.id)
                                    renderBody(answer, failures[case.id], case.id in runningIds, case.id in pendingIds)
                                    this@ResultCard.revalidate()
                                    this@ResultCard.repaint()
                                    relayoutList()
                                }
                            }
                        add(modeButton, BorderLayout.EAST)
                    }
                }

            val container =
                JPanel(WidthPropagatingStackLayout(JBUI.scale(6))).apply {
                    isOpaque = false
                    add(editorFrame)
                    add(footer)
                }

            sourceEditor = created
            sourceEditorFullFile = fullFile
            sourceContainer = container
            bodyPanel.add(container)
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val arc = JBUI.scale(8)
                val isSelected = shownChatCaseId == case.id
                g2.color =
                    when {
                        isSelected -> CARD_SELECTED_BG
                        hovered -> CARD_HOVER_BG
                        else -> CARD_BG
                    }
                g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                g2.color = if (isSelected) ACTIVE_ACCENT else CARD_BORDER
                g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                if (isSelected) {
                    val stripeWidth = JBUI.scale(3)
                    g2.color = ACTIVE_ACCENT
                    g2.fillRoundRect(0, 0, stripeWidth, height - 1, arc, arc)
                }
            } finally {
                g2.dispose()
            }
        }
    }

    private class HeaderTabButton(
        label: String,
        icon: Icon?,
        onSelect: () -> Unit,
    ) : JButton(label, icon) {
        var active: Boolean = false
            set(value) {
                if (field == value) return
                field = value
                syncStyle()
                repaint()
            }

        private var hovered: Boolean = false

        init {
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = false
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            border = JBUI.Borders.empty(7, 10, 8, 10)
            iconTextGap = JBUI.scale(5)
            keyboardReachable()
            syncStyle()
            addActionListener { onSelect() }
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
        }

        private fun syncStyle() {
            font = if (active) JBFont.label().asBold() else JBFont.label()
            foreground = if (active) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
        }

        override fun paintComponent(g: Graphics) {
            if (hovered && !active) {
                val g2 = g.create() as Graphics2D
                try {
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    g2.color = TAB_HOVER_BG
                    val insetX = JBUI.scale(3)
                    val insetY = JBUI.scale(4)
                    val arc = JBUI.scale(6)
                    g2.fillRoundRect(insetX, insetY, width - insetX * 2, height - insetY * 2, arc, arc)
                } finally {
                    g2.dispose()
                }
            }
            super.paintComponent(g)
            if (active) {
                val g2 = g.create() as Graphics2D
                try {
                    val barHeight = JBUI.scale(2)
                    g2.color = ACTIVE_ACCENT
                    g2.fillRect(JBUI.scale(6), height - barHeight, (width - JBUI.scale(12)).coerceAtLeast(0), barHeight)
                } finally {
                    g2.dispose()
                }
            }
            if (hasFocus()) paintFocusRing(g, this, 6)
        }
    }

    private class PillLabel(
        text: String,
        private val bg: Color,
        fg: Color,
    ) : JBLabel(text) {
        init {
            isOpaque = false
            foreground = fg
            font = JBUI.Fonts.smallFont()
            border = JBUI.Borders.empty(1, 6)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val arc = JBUI.scale(10)
                g2.color = bg
                g2.fillRoundRect(0, 0, width, height, arc, arc)
            } finally {
                g2.dispose()
            }
            super.paintComponent(g)
        }
    }

    private fun compactIconButton(
        icon: Icon,
        tooltip: String,
        action: () -> Unit,
    ): JButton =
        JButton(icon).apply {
            toolTipText = tooltip
            accessibleContext.accessibleName = tooltip
            putClientProperty("JButton.buttonType", "toolBarButton")
            isContentAreaFilled = false
            isBorderPainted = false
            preferredSize = JBUI.size(22, 22)
            keyboardReachable()
            showFocusRing()
            addActionListener { action() }
        }

    private fun countNormalizedLines(normalized: String): Int {
        if (normalized.isEmpty()) return 1
        val raw = normalized.split('\n')
        val effective = if (normalized.endsWith('\n') && raw.lastOrNull()?.isEmpty() == true) raw.dropLast(1) else raw
        return effective.size.coerceAtLeast(1)
    }

    private companion object {
        /** How long typing in the filter pauses before the cards are rebuilt. */
        const val FILTER_DEBOUNCE_MS = 250

        /** Hidden cards kept for reuse; older ones are disposed and rebuilt from the answer cache when shown again. */
        const val MAX_PARKED_CARDS = 50

        const val SOURCE_SNIPPET_CONTEXT_LINES = 8
        val CARD_BG = JBColor(Color(0xFA, 0xFB, 0xFD), Color(0x2B, 0x2E, 0x33))
        val CARD_HOVER_BG = JBColor(Color(0xF3, 0xF6, 0xFB), Color(0x31, 0x35, 0x3B))
        val CARD_SELECTED_BG = JBColor(Color(0xEB, 0xF2, 0xFC), Color(0x2D, 0x37, 0x48))
        val CARD_BORDER = JBColor(Color(0xDC, 0xE2, 0xEC), Color(0x3F, 0x44, 0x4D))
        val CARD_DIVIDER = JBColor(Color(0xE8, 0xEC, 0xF2), Color(0x38, 0x3D, 0x45))
        val TAB_HOVER_BG = JBColor(Color(0xE9, 0xEE, 0xF6), Color(0x39, 0x3E, 0x46))
        val ACTIVE_ACCENT = JBColor(Color(0x2B, 0x6C, 0xD4), Color(0x6B, 0xA4, 0xF8))
        val KIND_PILL_BG = JBColor(Color(0xE8, 0xEF, 0xFA), Color(0x32, 0x3B, 0x4A))
        val KIND_PILL_FG = JBColor(Color(0x24, 0x4E, 0x91), Color(0xA6, 0xC4, 0xF2))
        val DIFF_PILL_BG = JBColor(Color(0xE5, 0xF4, 0xE7), Color(0x2A, 0x41, 0x2E))
        val DIFF_PILL_FG = JBColor(Color(0x25, 0x6D, 0x2B), Color(0x82, 0xCE, 0x86))
        val SOURCE_HIGHLIGHT_BG = JBColor(Color(0xFF, 0xD5, 0x4F, 190), Color(0x6B, 0x54, 0x1E, 210))
    }
}
