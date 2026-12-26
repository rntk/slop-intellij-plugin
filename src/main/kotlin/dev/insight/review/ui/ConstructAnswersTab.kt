package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatRole
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.projectContextTools
import dev.insight.chat.ChatTranscriptPanel
import dev.insight.chat.ViewportBodies
import dev.insight.chat.containWheel
import dev.insight.linkedtext.ContextualLinkedTextNavigator
import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.openReportFile
import dev.insight.linkedtext.summaryPreferredFile
import dev.insight.linkedtext.summaryRankFiles
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolMention
import dev.insight.llm.CompletionFn
import dev.insight.model.ReviewSource
import dev.insight.review.constructs.BatchChatAnswer
import dev.insight.review.constructs.BatchChatCase
import dev.insight.review.constructs.ConstructChatScope
import dev.insight.review.constructs.ConstructChatTarget
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.ConstructReport
import dev.insight.review.constructs.batchChatMatchesFilter
import dev.insight.review.constructs.batchChatThreadKey
import dev.insight.review.constructs.buildBatchChatCase
import dev.insight.review.constructs.constructChatBackend
import dev.insight.review.constructs.constructChatText
import dev.insight.review.constructs.constructChatWelcome
import dev.insight.review.constructs.formatConstructLineSpan
import dev.insight.review.constructs.normalizeRankQuestion
import dev.insight.review.wall.WallChatDock
import dev.insight.review.wall.WallChatPanel
import dev.insight.review.wall.WallChats
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredChatBudget
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.keyboardReachable
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseWheelEvent
import javax.swing.JButton
import javax.swing.JComponent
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
    private val batchBudget: () -> ChatBudget = {
        runCatching { configuredChatBudget(ChatProfile.FOCUSED) }.getOrElse { ChatBudget.of(ChatProfile.FOCUSED) }
    },
    private val batchDefaultModelLabel: () -> String? = {
        runCatching {
            ChatSettings
                .getInstance()
                .state.defaultModel
                ?.label
        }.getOrNull()
    },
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

    private val scope = lazy { uiCoroutineScope(project) }
    private var disposed = false

    private var filteredReport: ConstructReport? = null
    private var sources: List<ReviewSource> = emptyList()
    private var isDiff: Boolean = false
    private var currentCases: List<BatchChatCase> = emptyList()
    private var casesById: Map<String, BatchChatCase> = emptyMap()

    private val runner =
        ConstructAnswersRunner(
            project,
            scope = { scope.value },
            completion = completion,
            tools = chatTools,
            budget = batchBudget,
            defaultModelLabel = batchDefaultModelLabel,
            listener =
                object : ConstructAnswersListener {
                    override fun caseStarted(caseId: String) {
                        cardViews[caseId]?.refreshState()
                    }

                    override fun toolCalled(
                        caseId: String,
                        note: String,
                    ) {
                        cardViews[caseId]?.updateBusyLabel(note)
                    }

                    override fun caseFinished(caseId: String) {
                        refreshFilteredCase(caseId)
                        updateStatus()
                    }

                    override fun runEnded() {
                        updateStatus()
                        refreshAllCards()
                    }
                },
        )
    private val collapsedIds = HashSet<String>()
    private val activeCardTabs = HashMap<String, ConstructAnswerCardTab>()
    private val fullFileSourceIds = HashSet<String>()
    private var allCollapsed = false

    // Interactive follow-up chat threads keyed by `batchChatThreadKey(question, caseId)`.
    private val threadCases = LinkedHashMap<String, BatchChatCase>()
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

    private val cardHost: ConstructAnswerCardHost =
        object : ConstructAnswerCardHost {
            override fun state(caseId: String) = cardState(caseId)

            override fun isChatShown(caseId: String) = shownChatCaseId == caseId

            override fun source(case: BatchChatCase): ReviewSource? = sources.firstOrNull { it.path == case.file.path } ?: case.source

            override fun linkNavigator(case: BatchChatCase) = linkNavigatorFor(case)

            override fun contextMenu(
                case: BatchChatCase,
                at: RelativePoint,
            ) = contextMenu(case.file.path, case.range, at)

            override fun setCollapsed(
                caseId: String,
                collapsed: Boolean,
            ) {
                if (collapsed) collapsedIds.add(caseId) else collapsedIds.remove(caseId)
            }

            override fun setTab(
                caseId: String,
                tab: ConstructAnswerCardTab,
            ) {
                activeCardTabs[caseId] = tab
            }

            override fun setFullFileSource(
                caseId: String,
                fullFile: Boolean,
            ) {
                if (fullFile) fullFileSourceIds.add(caseId) else fullFileSourceIds.remove(caseId)
            }

            override fun ask(caseId: String) {
                runner.question?.let { askCase(it, caseId) }
            }

            override fun retry(caseId: String) = retryCase(caseId)

            override fun openThread(caseId: String) = this@ConstructAnswersTab.openThread(caseId)

            override fun revealInBrowse(case: BatchChatCase) = revealSite(case.file.path, case.range)

            override fun openInEditor(case: BatchChatCase) = onOpenInEditor(case.file.path, case.range.startLine)

            override fun cardResized() = relayoutList()

            override fun scrollList(event: MouseWheelEvent) =
                listScroll.dispatchEvent(SwingUtilities.convertMouseEvent(event.component, event, listScroll))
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
        ViewportBodies(listScroll, listPanel, followEnd = false, active = { !disposed }) { (it as? ConstructAnswerCard)?.answerBody }

    private val listHost =
        JPanel(BorderLayout()).apply {
            add(listScroll, BorderLayout.CENTER)
        }

    private val cardViews = LinkedHashMap<String, ConstructAnswerCard>()

    /**
     * Cards the filter or grouping hides now, kept so showing them again re-adds them instead of rendering their answers anew.
     * Oldest parked first; at most [MAX_PARKED_CARDS] are kept, since a parked card is cheap to rebuild from the answer cache.
     */
    private val parkedCards = LinkedHashMap<String, ConstructAnswerCard>()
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

    internal val splitter =
        JBSplitter(false, 0.56f).apply {
            name = "construct-answers-splitter"
            firstComponent = listHost
        }

    private val chatDock: WallChatDock =
        WallChatDock(
            JPanel().apply {
                name = "construct-answers-chat-dock"
                minimumSize = Dimension(JBUI.scale(280), 0)
                border = JBUI.Borders.customLineLeft(JBColor.border())
            },
            header =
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
                },
            split = splitter,
            onClose = ::hideChat,
        )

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
        runner.retainCases(validIds)
        activeCardTabs.keys.retainAll(validIds)
        fullFileSourceIds.retainAll(validIds)
        if (shownChatCaseId != null && shownChatCaseId !in validIds) hideChat()
        rebuildCards()
        updateStatus()
    }

    internal fun isRunning(): Boolean = runner.isRunning

    internal fun shownChatCaseId(): String? = shownChatCaseId

    internal fun activeChatPanel(): WallChatPanel? = chatDock.shownWindow

    internal fun cardCount(): Int = cardViews.size

    /** The card shown for [caseId]; for tests. */
    internal fun cardView(caseId: String): JComponent? = cardViews[caseId]

    internal fun visibleCases(): List<BatchChatCase> = cardViews.keys.map { casesById.getValue(it) }

    internal fun cardAnswerText(caseId: String): String? = cardViews[caseId]?.answer?.markdown

    internal fun cardLinks(caseId: String): List<ReportLink> = cardViews[caseId]?.renderedLinks().orEmpty()

    internal fun cardFollowUpCount(caseId: String): Int = followUpCount(caseId)

    internal fun cardTab(caseId: String): ConstructAnswerCardTab? = cardViews[caseId]?.activeTab()

    internal fun selectCardTab(
        caseId: String,
        tab: ConstructAnswerCardTab,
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

    internal fun stop() {
        runner.stop()
        updateStatus()
        refreshAllCards()
    }

    /**
     * Queries the LLM separately for each filtered occurrence not yet cached for [question].
     * Cached answers appear immediately; remaining cases stream in as their requests finish.
     */
    internal fun ask(question: String) {
        val normalized = normalizedOrNotice(question) ?: return
        if (normalized != runner.question && chatDock.shownKey != null) hideChat()
        runner.ask(normalized, currentCases.takeIf { filteredReport != null })
        rebuildCards()
        updateStatus()
    }

    /** [question] normalized and put in the field, or null after noting that it is blank. */
    private fun normalizedOrNotice(question: String): String? {
        val normalized = normalizeRankQuestion(question)
        if (normalized.isEmpty()) {
            showNotice("Type a question first.")
            return null
        }
        if (questionField.text != normalized) questionField.text = normalized
        return normalized
    }

    private fun showNotice(text: String) {
        runner.notice = text
        updateStatus()
    }

    /** Re-runs the LLM request for a single failed or uncached occurrence. */
    internal fun retryCase(caseId: String) {
        val case = casesById[caseId] ?: return
        if (!runner.retry(case)) return
        rebuildCards()
        updateStatus()
    }

    /** The question shown in the field, or the last one asked when the field is empty. */
    internal fun currentQuestion(): String = normalizeRankQuestion(questionField.text).ifEmpty { runner.question.orEmpty() }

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
            showNotice("That occurrence is not in the current filter.")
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
        val normalized = normalizedOrNotice(question) ?: return
        val case = casesById[caseId] ?: return
        val sameQuestion = normalized == runner.question
        if (sameQuestion && runner.isRunning && (runner.isPending(caseId) || runner.isAsking(caseId))) {
            revealCase(caseId)
            return
        }
        if (!sameQuestion && chatDock.shownKey != null) hideChat()
        runner.askOne(normalized, case)
        rebuildCards()
        updateStatus()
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

    /** Opens or focuses the docked follow-up chat thread for [caseId]. */
    internal fun openThread(caseId: String) {
        val chats = wallChats.value ?: return
        val case = casesById[caseId] ?: return
        val question = runner.question ?: return
        val threadKey = batchChatThreadKey(question, case.id)
        threadCases[threadKey] = case

        val answer = runner.answers[case.id]
        if (answer != null) {
            chats.ensureSeeded(
                threadKey,
                listOf(
                    ChatMessage(ChatRole.USER, question),
                    ChatMessage(ChatRole.ASSISTANT, answer.markdown, model = answer.model),
                ),
            )
        }

        val previousCaseId = shownChatCaseId
        shownChatCaseId = caseId
        val text = constructChatText(ConstructChatScope.Occurrence(case.file, case.range))
        chatTitle.text = text.title
        chatTitle.toolTipText = text.titleTooltip
        chatDock.show(threadKey) { close ->
            WallChatPanel(
                path = threadKey,
                chats = chats,
                words = text,
                id = "construct-answers",
                onClose = close,
                navigator = linkNavigatorFor(case),
            )
        }
        previousCaseId?.let { cardViews[it]?.repaint() }
        cardViews[caseId]?.let { card ->
            card.repaint()
            scrollCardIntoView(card)
        }
    }

    internal fun hideChat() {
        val previousCaseId = shownChatCaseId
        shownChatCaseId = null
        chatDock.hide()
        previousCaseId?.let { cardViews[it]?.repaint() }
    }

    private fun onThreadChanged(threadKey: String) {
        val case = threadCases[threadKey] ?: return
        val question = runner.question ?: return
        if (threadKey != batchChatThreadKey(question, case.id) || case.id !in casesById) return
        if (stateFilterCombo.selectedItem == StateFilter.WITH_CHAT) {
            refreshFilteredCase(case.id, ConstructAnswerCard::refreshBadge)
        } else {
            cardViews[case.id]?.refreshBadge()
        }
        updateStatus()
    }

    private fun followUpCount(caseId: String): Int {
        if (!wallChats.isInitialized()) return 0
        val chats = wallChats.value ?: return 0
        val question = runner.question ?: return 0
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
                dev.insight.linkedtext.linkTooltip(link, inReviewScope = link.primaryPath in scopeSet, isDiffReview = isDiff)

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
        val questions = runner.questions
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

    private fun cardState(caseId: String) =
        ConstructAnswerCardState(
            question = runner.question,
            answer = runner.answers[caseId],
            failure = runner.failure(caseId),
            running = runner.isAsking(caseId),
            pending = runner.isPending(caseId),
            toolNote = runner.toolNote(caseId),
            collapsed = caseId in collapsedIds,
            tab = activeCardTabs[caseId] ?: ConstructAnswerCardTab.RESPONSE,
            fullFileSource = caseId in fullFileSourceIds,
            batchRunning = isRunning(),
            followUps = followUpCount(caseId),
        )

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
        previous: Map<String, ConstructAnswerCard>,
    ): ConstructAnswerCard {
        val reused =
            listOfNotNull(previous[case.id], parkedCards[case.id])
                .firstOrNull { it.case == case && it.showFileName == showFileName }
                ?: return ConstructAnswerCard(project, { scope.value }, cardHost, case, showFileName, isDiff && case.range.inDiff)
        if (parkedCards[case.id] === reused) parkedCards.remove(case.id)
        reused.refreshIfStale()
        return reused
    }

    /** Parks the cards of [previous] that are no longer shown while their case is current, and releases the rest. */
    private fun retireCards(previous: Map<String, ConstructAnswerCard>) {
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

    private fun buildCardList(previous: Map<String, ConstructAnswerCard>) {
        val question = runner.question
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

        val cached = runner.answers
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
        val error = runner.failure(case.id)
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
        refresh: (ConstructAnswerCard) -> Unit = ConstructAnswerCard::refreshState,
    ) {
        val case = casesById[caseId] ?: return
        if (runner.question == null) return
        val cached = runner.answers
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

    private fun scrollCardIntoView(card: ConstructAnswerCard) {
        SwingUtilities.invokeLater {
            if (!card.isDisplayable) return@invokeLater
            listPanel.scrollRectToVisible(card.bounds)
        }
    }

    private fun updateStatus() {
        val running = isRunning()
        askButton.text = if (running) "Stop" else "Get answers"
        val progress = runner.progress.takeIf { running }
        progressBar.isVisible = progress != null
        if (progress != null) {
            progressBar.maximum = progress.second
            progressBar.value = progress.first
        }
        val question = runner.question
        val total = currentCases.size
        val parts = mutableListOf<String>()
        if (progress != null) parts += "Answering ${progress.first} / ${progress.second}…"
        if (question != null) {
            val cached = runner.answers
            val answeredCount = currentCases.count { it.id in cached }
            val failedCount = currentCases.count { runner.failure(it.id) != null }
            val followUpTotal = currentCases.count { followUpCount(it.id) > 0 }
            parts += "$answeredCount of $total answered"
            if (failedCount > 0) parts += "$failedCount failed"
            if (followUpTotal > 0) parts += "$followUpTotal with follow-ups"
        } else if (total > 0) {
            parts += "$total ${if (total == 1) "occurrence" else "occurrences"} ready (1 LLM request each)"
        }
        runner.notice?.let { parts += it }
        statusLabel.text = parts.joinToString(" · ")
        val hasCards = currentCases.isNotEmpty() && question != null
        expandToggleButton.isEnabled = hasCards
        filterField.isEnabled = hasCards
        stateFilterCombo.isEnabled = hasCards
        historyButton.isEnabled = runner.questions.isNotEmpty()
    }

    private fun emptyState(message: String) =
        JBLabel(message, SwingConstants.CENTER).apply {
            foreground = UIUtil.getContextHelpForeground()
            border = JBUI.Borders.empty(24)
        }

    override fun dispose() {
        disposed = true
        filterDebounce.stop()
        Disposer.dispose(runner)
        disposeCards()
        chatSub?.dispose()
        chatSub = null
        Disposer.dispose(chatDock)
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

    private companion object {
        /** How long typing in the filter pauses before the cards are rebuilt. */
        const val FILTER_DEBOUNCE_MS = 250

        /** Hidden cards kept for reuse; older ones are disposed and rebuilt from the answer cache when shown again. */
        const val MAX_PARKED_CARDS = 50
    }
}
