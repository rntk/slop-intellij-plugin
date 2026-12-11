package dev.insight.codereview

import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vcs.VcsException
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.ToolInputException
import dev.insight.agent.TraceFile
import dev.insight.agent.findSourceFile
import dev.insight.agent.projectContextTools
import dev.insight.agent.tracedFileCompletion
import dev.insight.canvas.SymbolSummaryCache
import dev.insight.chat.ChatPanel
import dev.insight.chat.ChatSession
import dev.insight.chat.LlmChatBackend
import dev.insight.chat.SourcePoints
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.core.ProjectPaths
import dev.insight.core.withCountProgress
import dev.insight.diff.DEFAULT_MAX_TREND_COMMITS
import dev.insight.diff.DiffReviewLoader
import dev.insight.diff.MetricTrendPoint
import dev.insight.diff.MetricTrendResult
import dev.insight.diff.ReviewDiffMode
import dev.insight.diff.ReviewDiffProvider
import dev.insight.diff.ReviewDiffRequest
import dev.insight.diff.SemanticResult
import dev.insight.diff.loadMetricTrend
import dev.insight.diff.preferredReviewRepository
import dev.insight.diff.showDirectoryDiff
import dev.insight.graph.SymbolKind
import dev.insight.llm.CompletionFn
import dev.insight.review.CanvasTabKey
import dev.insight.review.CapturedReviewContext
import dev.insight.review.ChartPathSearch
import dev.insight.review.ChatFocus
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCommand
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewNote
import dev.insight.review.ReviewSummarizer
import dev.insight.review.ReviewSummarySnapshot
import dev.insight.review.ReviewSummaryTarget
import dev.insight.review.ReviewSymbols
import dev.insight.review.ReviewTopicGenerator
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedMarkStore
import dev.insight.review.SummaryKind
import dev.insight.review.SymbolFile
import dev.insight.review.TOPIC_SUMMARIES_MISSING
import dev.insight.review.TreeBriefer
import dev.insight.review.WordScope
import dev.insight.review.atoms.ReviewAtom
import dev.insight.review.atoms.ReviewDialect
import dev.insight.review.atoms.codeAtoms
import dev.insight.review.chatFocus
import dev.insight.review.current
import dev.insight.review.estimateSummaryRequests
import dev.insight.review.reviewProgressTitle
import dev.insight.review.seedTopicSummaries
import dev.insight.review.summariesFocus
import dev.insight.review.summariesReply
import dev.insight.review.topicsReply
import dev.insight.review.ui.AtomsFileGeneration
import dev.insight.review.ui.AtomsMode
import dev.insight.review.ui.CanvasState
import dev.insight.review.ui.ChartSearchActions
import dev.insight.review.ui.FileStructure
import dev.insight.review.ui.FileViewCard
import dev.insight.review.ui.NOTES_CHANGED
import dev.insight.review.ui.NoteCanvas
import dev.insight.review.ui.ReviewContextSummaryLauncher
import dev.insight.review.ui.ReviewTab
import dev.insight.review.ui.ReviewTileStat
import dev.insight.review.ui.ReviewViewOption
import dev.insight.review.ui.SYMBOLS_CHANGED
import dev.insight.review.ui.SourceCanvasActions
import dev.insight.review.ui.SummaryCanvasActions
import dev.insight.review.ui.SymbolSummaryActions
import dev.insight.review.ui.TopicCanvasActions
import dev.insight.review.ui.countStat
import dev.insight.review.ui.findReportSourceFileSuspending
import dev.insight.review.ui.openHighlightedLines
import dev.insight.review.ui.readPsiThen
import dev.insight.review.ui.readVirtualFileTextSuspending
import dev.insight.review.ui.resolveCompletion
import dev.insight.review.ui.summaryStats
import dev.insight.review.ui.topicStats
import dev.insight.review.wall.MAX_ADDED_FILE_BYTES
import dev.insight.review.wall.WALL_CANVAS_CHAT
import dev.insight.review.wall.WallChats
import dev.insight.review.wall.WallScope
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredChatBudget
import dev.insight.settings.configuredContextChars
import dev.insight.settings.configuredContextCharsForOutput
import dev.insight.ui.notifyWorkbench
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.JLabel

private val LOG = logger<CodeReviewTab>()

/**
 * Owns one conversation and canvas about the code in scope. File selection never changes this tab's scope. While a
 * /summaries, /topic-summaries or /topics run is in progress, snapshot updates are held and applied when the chat is idle
 * again, so an edit elsewhere does not stop a long run; ordinary chat turns stop on a new revision like Diff Review.
 * [complete] replaces the configured model (tests).
 */
internal class CodeReviewTab(
    project: Project,
    paths: Set<String>?,
    private val selectedPaths: () -> List<String>,
    private val openFile: (path: String, line: Int?) -> Unit,
    complete: CompletionFn? = null,
    focus: ChatFocus? = null,
    /** Opens a new tab whose chat is focused on a summary entry. */
    private val toChat: (ChatFocus) -> Unit = {},
    cache: ReviewDiskCache? = null,
) : ReviewTab<CodeFile, CodeReviewState>(
        project,
        CodeReviewState(paths, cache, project.service<ReviewedMarkStore>()),
        focus,
        ReviewVocabulary.CODE,
        complete,
    ) {
    private val sourcePoints = SourcePoints(project, "Code chat")

    /** Pipeline runs in progress (EDT). Updates are held from the start of a run until the chat is idle again. */
    private var pipelineRuns = 0
    private var holding = false

    /** The latest snapshot that arrived while [holding]; applied once the run is over. */
    internal var pendingSnapshot: CodeSnapshot? = null
        private set

    /**
     * Asks before a run of more than [CONFIRM_REQUESTS] requests; false cancels it. Called on the EDT with the estimated
     * request count and what the run writes. Tests replace the dialog.
     */
    internal var confirmLargeRun: (Int, String) -> Boolean = { requests, what ->
        MessageDialogBuilder
            .yesNo(
                InsightBundle.message("dialog.codereview.large.title"),
                InsightBundle.message("dialog.codereview.large.message", what, state.snapshot.scope.displayName, requests.toString()),
            ).yesText(InsightBundle.message("dialog.codereview.large.yes"))
            .noText(InsightBundle.message("dialog.codereview.large.no"))
            .ask(project)
    }

    /**
     * The Code wall's chats about single files, and under [WALL_CANVAS_CHAT] its own chat about all its files, kept for the tab's
     * life so they outlast the wall's layouts and scopes.
     */
    private val wallChats =
        WallChats(project, scope, ::wallChatBackend, welcome = { path ->
            if (path == WALL_CANVAS_CHAT) {
                "Ask about the files on the wall. Their source is in this chat's context; the rest of the " +
                    "scope and other project files are read when a question needs them."
            } else {
                "Ask about ${path.substringAfterLast('/')}. Its source is in this chat's context; the rest of the scope and other " +
                    "project files are read when a question needs them."
            }
        }, subject = { path -> if (path == WALL_CANVAS_CHAT) "the wall's files" else path.substringAfterLast('/') })
    private val codeCards =
        CodeCanvasCards(
            open = { path -> openFile(path, null) },
            removeWords = {
                state.hideWords()
                renderCanvas()
            },
            chooseWordScope = ::chooseWordScope,
            chooseWordView = ::chooseWordView,
            openWallFile = { path, line -> openFile(path, line) },
            showAllFiles = { openCodeWall(state.snapshot.files, ALL_FILES) },
            wallChats = wallChats,
            project = project,
            reviewDestinations = { reviewDestinations() },
            contextSummaryActions = contextSummaryActions,
            wallLinks = CodeWallLinks(scope, { state.snapshot.files }, { state.summaries.tree }, ::openCodeWall),
            removeDeepTopics = {
                state.hideDeepTopics()
                renderCanvas()
            },
            onDeepTopicsChanged = ::scheduleTileRefresh,
            deepTopicsCompletion = complete?.let { c -> { c } },
            openDeepTopicsNode = { node -> showSourceBlock(node.path, node.lines) },
            metricActions =
                CodeMetricCardActions(
                    removeSemantic = {
                        state.hideSemantic()
                        renderCanvas()
                    },
                    loadMetricTrend = ::loadMetricTrend,
                    openTrendCommit = ::openTrendCommit,
                ),
        )
    private val wordsModel = CodeWordsModel(ALL_FILES)
    private var wordsJob: Job? = null
    private var wordView = CodeWordView.WORDS
    private var semanticJob: Job? = null
    private var semanticCounting: List<CodeFile>? = null
    private var trendJob: Job? = null
    private var trendRunId = 0L

    private fun createSummarizer(
        complete: CompletionFn,
        evidence: CodeSummaryEvidence,
    ) = ReviewSummarizer(complete, null, CODE_SUMMARY_OPTIONS, evidence, maxContextChars = configuredContextChars())

    /** Uses the same source evidence and prompts as the review's /summaries command. */
    protected override val summaryLauncher =
        ReviewContextSummaryLauncher(project, scope) {
            val snapshot = state.snapshot
            val rawComplete = resolveCompletion(complete)
            val complete =
                tracedFileCompletion(
                    snapshot.files.map { TraceFile(it.path, source = it.text) },
                    rawComplete,
                )
            createSummarizer(complete, CodeSummaryEvidence(snapshot))
        }

    override val canvas: NoteCanvas =
        NoteCanvas(
            open = { path -> openFile(path, null) },
            remove = { note ->
                state.removeNote(note.paths, note.symbol)
                renderCanvas()
            },
            project = project,
            reviewed = state.reviewed,
            vocabulary = ReviewVocabulary.CODE,
            sourceActions =
                SourceCanvasActions(
                    openSymbol = { symbol ->
                        findSourceFile(
                            project,
                            symbol.path,
                            symbol.absolutePath,
                        )?.let { OpenFileDescriptor(project, it, symbol.offset).navigate(true) }
                    },
                    showDiffCard = null,
                    openFileAt = { path, line -> openFile(path, line) },
                    showFileLines = { path, lines -> showSourceBlock(path, lines) },
                    removeFileView = { closeFileView() },
                    outlines = CodeOutlines(project, this),
                ),
            summaryActions =
                SummaryCanvasActions(
                    symbolSummaries =
                        SymbolSummaryActions(scope, project.service<SymbolSummaryCache>()) {
                            complete ?: ChatSettings.getInstance().deferredCompletion()
                        },
                    treeBriefer = { TreeBriefer.forProject(project, complete ?: ChatSettings.getInstance().deferredCompletion()) },
                    chartSearch =
                        ChartSearchActions(scope) {
                            val tools = codeReviewTools(captureContext()).filter { it.definition.name in CODE_CHART_SEARCH_TOOLS }
                            val search = {
                                ChartPathSearch(
                                    complete ?: ChatSettings.getInstance().deferredCompletion(),
                                    tools,
                                    "files in the review's scope",
                                )
                            }
                            search
                        },
                    summarize = { summarize() },
                    contextSummaryActions = contextSummaryActions,
                    removeSummaries = ::closeSummaryPage,
                    markReviewed = state::setReviewedPaths,
                    contextSummaries = summaryLauncher,
                    deleteOriginalSummaries = ::clearOriginalSummaries,
                    openNode = { node -> openFile(node.path, node.lines?.first) },
                    openLines = { node, lines ->
                        findSourceFile(project, node.path, node.file?.absolutePath)?.let { openHighlightedLines(project, it, lines.after) }
                    },
                    explainNode = { node -> explain(node) },
                    chatNode = { node, summaries -> toChat(chatFocus(node, summaries)) },
                    openOnWall = { files, title -> openCodeWall(files.filterIsInstance<CodeFile>(), title) },
                ),
            topicActions =
                TopicCanvasActions(
                    generateTopics = { if (canSummarize) session.send("/topics") },
                    fillTopicSummaries = { if (canSummarize) session.send("/topic-summaries") },
                    removeTopics = {
                        state.hideTopics()
                        renderCanvas()
                    },
                    beginTopicSummarySave = { beginTopicSummarySave(ReviewSummaryTarget.TOPICS) },
                ),
            extension = codeCards,
        )

    /** The file shown in File view, its structure once analyzed or why it could not be, and the analysis in progress. */
    private var fileViewPath: String? = null
    private var fileStructure: FileStructure? = null
    private var fileViewError: String? = null
    private var fileViewJob: Job? = null
    private var fileViewTarget: CodeFile? = null
    private var fileViewRevision = -1

    private val scopeLabel = JLabel()

    override fun viewOptions() =
        listOf(
            ReviewViewOption(
                CanvasTabKey.Summaries,
                "Summaries",
                "Read the code as summaries, from the whole scope down to each file (/summaries)",
            ) { summaryStats(state.summaries) },
            ReviewViewOption(
                CanvasTabKey.Hierarchy,
                "Hierarchy",
                "Browse folders from broad to specific, with each file's summary",
            ),
            ReviewViewOption(
                CanvasTabKey.Document,
                "Document",
                "Read each file in folder order alongside its summary and folder cards",
            ),
            ReviewViewOption(
                CanvasTabKey.Topics,
                "Topics",
                "Read the code grouped by topic, broad to specific, with each file's summary (/topics)",
            ) { topicStats(state.topics, "topic") },
            ReviewViewOption(
                CanvasTabKey.DeepTopics,
                "Deep topics",
                "Group functions, methods, and types by topic using PSI structure",
            ) { codeCards.deepTopicsStats() },
            ReviewViewOption(
                CanvasTabKey.Atoms,
                "Atoms",
                "Experimental: brief per-declaration summaries with their source on hover",
            ) { atomStats() },
            ReviewViewOption(
                CanvasTabKey.Charts,
                "Charts",
                "Explore source lines, byte sizes and file counts by directory, or compare code structure on a radar",
            ),
            ReviewViewOption(
                CanvasTabKey.ErrorHandling,
                "Constructs",
                "Find error handling, conditions, loops, returns, resources, async and other constructs across files with line ranges",
            ) { errorHandlingStats() },
            ReviewViewOption(
                CanvasTabKey.Wall,
                ReviewVocabulary.CODE.wallName,
                "Lay out the source of every file in scope as a movable block on one canvas",
            ) { listOf(countStat(state.snapshot.files.size, "file")) },
            ReviewViewOption(
                CanvasTabKey.Words,
                "Words",
                "Chart the most frequent words of the source in scope: larger words occur more often",
            ) {
                // Only a count that matches the current files and scope; counting is left to the Words page.
                wordsModel
                    .countedWords(state.snapshot.files, wordsModel.scope)
                    ?.let { listOf(countStat(it.distinctWords, "distinct word"), countStat(it.totalWords, "word")) }
                    .orEmpty()
            },
            ReviewViewOption(
                CanvasTabKey.Semantic,
                "Metrics",
                "Count code metrics and function complexity for the current scope, and plot commit-range trends",
            ) {
                state.readySemantic
                    ?.let { changes ->
                        listOf(
                            countStat(
                                changes.declarations.count { it.kind == SymbolKind.FUNCTION },
                                "function counted",
                                "functions counted",
                            ),
                        )
                    }.orEmpty()
            },
            ReviewViewOption(
                CanvasTabKey.ReportViewer,
                "Report viewer",
                "Read Markdown or text files and agent reports with smart clickable project paths, line links, and context picker support",
            ) {
                canvas.reportViewerStats()
            },
        )

    override fun sourceStats(): List<ReviewTileStat> {
        val snapshot = state.snapshot
        val skipped = skippedCount(snapshot)
        return listOfNotNull(countStat(snapshot.files.size, "file"), skipped.takeIf { it > 0 }?.let { countStat(it, "skipped", "skipped") })
    }

    override fun openView(key: CanvasTabKey) {
        when (key) {
            CanvasTabKey.DeepTopics -> openDeepTopics()
            CanvasTabKey.Words -> openWords()
            CanvasTabKey.Semantic -> openSemantic()
            CanvasTabKey.Wall -> openCodeWall(state.snapshot.files, ALL_FILES)
            else -> super.openView(key)
        }
    }

    override val session =
        object : ChatSession(
            project,
            scope,
            backendFactory = { createBackend() },
            onClear = sourcePoints::clear,
            welcome =
                if (focus != null) {
                    "Ask about ${focus.label}. Its summaries and source are in this chat's context; other project files are read when a " +
                        "question needs them."
                } else {
                    "Ask about ${if (paths == null) "the code in scope" else "the selected files and folders"}. " +
                        "Type /summaries to read it " +
                        "from the whole scope down to each file, or /topics to group the files by responsibility. " +
                        "Use Explain on a summary, or /explain with a path, to learn how the code works and why."
                },
        ) {
            override fun replyProgressTitle(text: String): String = reviewProgressTitle(text, "code", ReviewCommand.code)
        }

    private fun createBackend(): ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String {
                val (context, scopeName, turnFocus) =
                    withContext(Dispatchers.EDT) {
                        Triple(
                            captureContext(),
                            codePromptScope(state.snapshot.scope, state.scopePaths),
                            focus?.current(state.snapshot.byPath.keys, state.summaries, state.topicSummaries),
                        )
                    }
                val question = messages.lastOrNull()?.text.orEmpty()
                val rawComplete = resolveCompletion(complete)
                val complete =
                    tracedFileCompletion(
                        context.snapshot.files.map { TraceFile(it.path, source = it.text) },
                        rawComplete,
                    )
                val command = ReviewCommand.parse(question, ReviewCommand.code)
                if (command == ReviewCommand.TOPICS) {
                    val requests = withContext(Dispatchers.EDT) { estimateTopicRequests(state.topics) }
                    if (!confirm(requests, "topics")) return cancelledReply(requests)
                    val run =
                        pipeline {
                            withCountProgress("Classifying files in scope…", "files classified") { onProgress ->
                                ReviewTopicGenerator(
                                    complete,
                                    codeReviewTools(context).single { it.definition.name == READ_CODE_TOOL },
                                    system = CODE_TOPIC_SYSTEM,
                                    evidence = codeTopicEvidence(context.snapshot) { state.summaries },
                                    concurrency = CODE_TOPIC_CONCURRENCY,
                                    contextCharsForOutput = configuredContextCharsForOutput(48_000),
                                ).run(context.startTopics(), summariesFocus(question), context::assignTopic, onToolCall, onProgress)
                            }
                        }
                    return topicsReply(run, empty = "There are no files in scope to classify.")
                }
                if (command == ReviewCommand.SUMMARIES || command == ReviewCommand.TOPIC_SUMMARIES) {
                    val topicSummaries = command == ReviewCommand.TOPIC_SUMMARIES
                    val evidence = CodeSummaryEvidence(context.snapshot)
                    val (summaries, topics) = withContext(Dispatchers.EDT) { state.summaries to state.topicSummaries }
                    val requests =
                        withContext(Dispatchers.Default) {
                            val job = currentCoroutineContext()
                            val start = if (topicSummaries) seedTopicSummaries(topics, summaries) else summaries
                            estimateSummaryRequests(
                                start,
                                CODE_SUMMARY_OPTIONS,
                                evidence,
                                restartComplete = !topicSummaries,
                                checkCanceled = { job.ensureActive() },
                            )
                        }
                    if (!confirm(requests, if (topicSummaries) "topic summaries" else "summaries")) return cancelledReply(requests)
                    // Code walks the tree and batches the requests; the model only writes text, without a chat history or tool loop.
                    val run =
                        pipeline {
                            withCountProgress("Summarizing the code…", "summaries") { onProgress ->
                                createSummarizer(complete, evidence)
                                    .run(
                                        if (topicSummaries) context.startTopicSummaries() else context.startSummaries(),
                                        summariesFocus(question),
                                        if (topicSummaries) context::summarizeTopics else context::summarize,
                                        onToolCall,
                                        onProgress,
                                    )
                            }
                        }
                    val empty = "There are no files in scope to summarize."
                    return if (topicSummaries) summariesReply(run, empty, TOPIC_SUMMARIES_MISSING) else summariesReply(run, empty)
                }
                val request = chatTurn(messages, context.snapshot.files, diff = false) ?: return "There are no files in scope to explain."
                // Reviews accumulate evidence for many rounds; evict in chunks so the request prefix stays cacheable.
                return LlmChatBackend(
                    rawComplete,
                    chatTools(context),
                    codeReviewPrompt(scopeName) + codeFocusPrompt(context.snapshot, turnFocus),
                    configuredChatBudget(ChatProfile.REVIEW),
                    context =
                        if (turnFocus == null) {
                            { context.overview() }
                        } else {
                            { withContext(Dispatchers.EDT) { focusOverview(context.snapshot, turnFocus) } }
                        },
                    contextLabel = if (turnFocus == null) "Current code scope" else "Current focus",
                ).reply(request, onToolCall)
            }
        }

    /**
     * One turn of a Code wall chat about [path]: that file's source and summary are pinned, and the rest of the scope, its
     * summaries and current project files are read through tools. Canvas notes and source cards are not offered.
     */
    private fun wallChatBackend(path: String): ChatBackend =
        if (path ==
            WALL_CANVAS_CHAT
        ) {
            wallCanvasChatBackend()
        } else {
            object : ChatBackend {
                override suspend fun reply(
                    messages: List<ChatMessage>,
                    onToolCall: suspend (ToolCallEvent) -> Unit,
                ): String {
                    val captured =
                        withContext(Dispatchers.EDT) {
                            val scopeName = codePromptScope(state.snapshot.scope, state.scopePaths)
                            val existing = state.snapshot.byPath[path]
                            Triple(captureContext(), existing to state.summaries.fileTexts[path], scopeName)
                        }
                    val (context, fileAndSummary, scopeName) = captured
                    val (existingFile, summary) = fileAndSummary
                    val file =
                        existingFile ?: run {
                            val vf =
                                findReportSourceFileSuspending(project, path, null)
                                    ?.takeIf { it.isValid && !it.isDirectory && !it.fileType.isBinary && it.length <= MAX_ADDED_FILE_BYTES }
                                    ?: return "$path is no longer in this review's scope, so there is no source to discuss."
                            val text =
                                readVirtualFileTextSuspending(vf)
                                    ?: return "$path is no longer in this review's scope, so there is no source to discuss."
                            CodeFile(path, vf.path, text)
                        }
                    val complete = resolveCompletion(complete)
                    val budget = configuredChatBudget(ChatProfile.FOCUSED)
                    return LlmChatBackend(
                        complete,
                        codeWallChatTools(context) + projectContextTools(project),
                        codeWallChatPrompt(file, summary, scopeName, budget.pinnedChars),
                        budget,
                    ).reply(messages, onToolCall)
                }
            }
        }

    /**
     * One turn of the Code wall's own chat: the source of every file the wall shows when the question is asked is pinned as far
     * as it fits, and the same tools as a file's chat read the rest.
     */
    private fun wallCanvasChatBackend(): ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String {
                val (context, files, scopeName) =
                    withContext(Dispatchers.EDT) {
                        Triple(captureContext(), state.wallFiles, codePromptScope(state.snapshot.scope, state.scopePaths))
                    }
                if (files.isEmpty()) return "The wall shows no files, so there is no source to discuss."
                val complete = resolveCompletion(complete)
                val budget = configuredChatBudget(ChatProfile.FOCUSED)
                return LlmChatBackend(
                    complete,
                    codeWallChatTools(context) + projectContextTools(project),
                    codeWallCanvasChatPrompt(files, scopeName, budget.pinnedChars),
                    budget,
                ).reply(messages, onToolCall)
            }
        }

    override val chat = ChatPanel(project, session, title = "Code Chat", showFileTrace = true)
    override val chatInput get() = chat.input

    init {
        minimumSize = JBUI.size(300, 200)
        chat.input.emptyText.text = "/summaries, /topics, /explain or ask about the code in scope…"
        add(
            tileArea(scopeLabel) {
                state.clearNotes()
                closeFileView()
            },
            BorderLayout.CENTER,
        )
        Disposer.register(this, chat)
        Disposer.register(this, canvas)
        Disposer.register(this, wallChats)
        Disposer.register(this, sourcePoints)
        Disposer.register(this, followSession(before = { if (!session.busy) applyHeld() }, updateControls = ::updateControls))
        updateControls()
    }

    /** Blocks the tools until the next update; [stop] (a new scope or an explicit refresh) also ends a held run. */
    fun invalidate(stop: Boolean) {
        if (stop) {
            cancelInitialSnapshot()
            requeueRunningPipeline()
            session.stop()
            holding = false
            pendingSnapshot = null
        } else if (holding) {
            return
        }
        state.refreshing = true
        scopedSummaryFill.cancel()
        if (stop) canvas.stopTopicSummaryRun()
        updateControls()
        summariesChanged()
    }

    /** Updates even hidden tabs, retaining only notes whose evidence is unchanged. Returns the number of notes removed. */
    fun update(snapshot: CodeSnapshot): Int {
        cancelInitialSnapshot()
        if (holding) {
            pendingSnapshot = snapshot
            updateControls()
            return 0
        }
        pendingSnapshot = null
        val previousRevision = state.revision
        val previousNotes = state.notes.size
        state.update(snapshot)
        if (state.revision != previousRevision) {
            atoms.onRevisionChanged()
            scopedSummaryFill.cancel()
            canvas.stopTopicSummaryRun()
            requeueRunningPipeline()
            session.stop()
            wallChats.stop()
            sourcePoints.clear()
        }
        if (state.wordsVisible) countWords()
        if (state.semanticVisible) countSemantic()
        // The viewed file closes when it leaves the scope; an edit to it, or to code it reaches, is followed again.
        if (fileViewPath != null && fileViewPath !in state.snapshot.byPath) {
            closeFileView()
        } else if (fileViewPath != null && state.revision != previousRevision) {
            fileStructure = null
            analyzeFileView()
        }
        renderCanvas()
        updateControls()
        runScheduled()
        scheduleTileRefresh()
        return previousNotes - state.notes.size
    }

    override fun createAtomsMode(): AtomsMode<CodeFile> =
        object : AtomsMode<CodeFile> {
            override val dialect = ReviewDialect.CODE

            override suspend fun extract(files: List<CodeFile>): List<ReviewAtom> = codeAtoms(project, files)

            override fun chatTools(): List<ChatTool> = codeWallChatTools(captureContext()) + projectContextTools(project)

            override fun scopeName(): String = codePromptScope(state.snapshot.scope, state.scopePaths)

            override suspend fun confirmLargeRun(
                requests: Int,
                scopeLabel: String,
            ): Boolean = confirm(requests, "atom summaries")

            override fun traceFiles(files: List<CodeFile>): List<TraceFile> = files.map { TraceFile(it.path, source = it.text) }

            override fun openFile(path: String) = openFile(path, null)

            override fun fileGeneration(): AtomsFileGeneration? {
                if (state.snapshot.scope.filePaths == null) return null
                val missing =
                    state.snapshot.files.filter { file ->
                        state.summaries.tree
                            .scopeNode(file.path, SummaryKind.FILE)
                            ?.let { state.summaries.text(it.id) == null } == true
                    }
                return AtomsFileGeneration(
                    topics =
                        if (state.topics.complete) {
                            null
                        } else {
                            AtomsFileGeneration.Action(canSummarize) {
                                if (canSummarize && !state.topics.complete) session.send("/topics")
                            }
                        },
                    summaries =
                        missing.takeIf { it.isNotEmpty() }?.let { files ->
                            AtomsFileGeneration.Action(files.any { canFillSummary(it.path, SummaryKind.FILE) }) {
                                files.forEach { fillSummary(it.path, SummaryKind.FILE) }
                            }
                        },
                )
            }
        }

    /** Shows the Deep topics page on the canvas and focuses it. */
    fun openDeepTopics() {
        state.showDeepTopics()
        renderCanvas()
        showCanvas { canvas.focusDeepTopics() }
    }

    /** Counted from the snapshot by code, so the cloud needs no chat turn. */
    fun openWords() {
        state.showWords()
        countWords()
        renderCanvas()
        showCanvas { canvas.focusWords() }
    }

    /** Counted from the current snapshot by code, so the metrics card needs no chat turn. */
    fun openSemantic() {
        state.showSemantic()
        countSemantic()
        renderCanvas()
        showCanvas { canvas.focusSemantic() }
    }

    private fun countSemantic() {
        val files = state.snapshot.files
        if (!state.semanticVisible || !state.semanticPending || semanticCounting === files) return
        semanticJob?.cancel()
        semanticCounting = files
        semanticJob =
            scope.launch {
                val result =
                    try {
                        SemanticResult.Ready(withContext(Dispatchers.Default) { countCodeMetrics(project, files) })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        if (e is ControlFlowException || e is VirtualMachineError) throw e
                        LOG.warn("Code metrics analysis failed", e)
                        SemanticResult.Failed(e.message ?: e.javaClass.simpleName)
                    }
                if (semanticCounting === files) semanticCounting = null
                if (!disposed && state.setSemantic(files, result)) renderCanvas()
            }
    }

    private fun loadMetricTrend(range: String) {
        val trimmed = range.trim()
        trendJob?.cancel()
        val runId = ++trendRunId
        val capturedSnapshot = state.snapshot
        val capturedScopePaths = state.scopePaths
        state.setMetricTrend(MetricTrendResult.Loading(trimmed))
        renderCanvas()
        trendJob =
            scope.launch {
                val result =
                    try {
                        val repo =
                            resolveTrendRepository()
                                ?: throw VcsException("No Git repository found in this project.")
                        val pathSpecs = trendPathSpecs(repo, capturedSnapshot, capturedScopePaths)
                        val trend =
                            loadMetricTrend(project, repo, trimmed, DEFAULT_MAX_TREND_COMMITS, pathSpecs) { done, total ->
                                withContext(Dispatchers.EDT) {
                                    if (!disposed && trendRunId == runId && state.metricTrend is MetricTrendResult.Loading) {
                                        state.setMetricTrend(MetricTrendResult.Loading(trimmed, done, total))
                                        renderCanvas()
                                    }
                                }
                            }
                        MetricTrendResult.Ready(trend)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        if (e is ControlFlowException || e is VirtualMachineError) throw e
                        LOG.warn("Metric trend analysis failed", e)
                        MetricTrendResult.Failed(trimmed, e.message ?: e.javaClass.simpleName)
                    }
                if (!disposed && trendRunId == runId) {
                    state.setMetricTrend(result)
                    renderCanvas()
                }
            }
    }

    private suspend fun resolveTrendRepository(): String? {
        val repositories =
            withContext(Dispatchers.IO) {
                ReviewDiffProvider.EP_NAME.extensionList
                    .flatMap { it.repositories(project) }
                    .distinctBy { it.path }
            }
        val activeFile =
            state.snapshot.scope.absolutePath
                .takeIf { it.isNotBlank() }
                ?: state.snapshot.files
                    .firstOrNull()
                    ?.absolutePath
                ?: FileEditorManager
                    .getInstance(project)
                    .selectedFiles
                    .firstOrNull()
                    ?.path
        val roots = ProjectPaths.rootPathsSuspending(project)
        return preferredReviewRepository(repositories, activeFile, roots)
    }

    private fun openTrendCommit(point: MetricTrendPoint) {
        if (point.isBaseline) return
        val repo = (state.metricTrend as? MetricTrendResult.Ready)?.trend?.repository ?: return
        scope.launch {
            try {
                val request = ReviewDiffRequest(ReviewDiffMode.REVISIONS, repo, "${point.hash}^", point.hash)
                val snapshot = withContext(Dispatchers.IO) { DiffReviewLoader(project).load(emptySet(), request) }
                if (!disposed && snapshot.files.isNotEmpty()) {
                    showDirectoryDiff(project, snapshot.files) { null }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e is ControlFlowException || e is VirtualMachineError) throw e
                LOG.debug("Could not open diff for trend commit ${point.shortHash}", e)
                notifyWorkbench(
                    project,
                    "Commit diff unavailable",
                    "Could not open diff for ${point.shortHash}: ${e.message ?: e.javaClass.simpleName}",
                    NotificationType.WARNING,
                )
            }
        }
    }

    /** Counts the words of one file or directory of the scope, or of every file again. */
    internal fun chooseWordScope(scope: WordScope) {
        wordsModel.updateFiles(state.snapshot.files)
        if (!wordsModel.selectScope(scope)) return
        countWords()
        renderCanvas()
    }

    /**
     * Counts the words of the selected scope in the current files in the background, unless they are already counted or being
     * counted. A scope whose files are gone falls back to every file.
     */
    private fun countWords() {
        val files = state.snapshot.files
        wordsModel.updateFiles(files)
        val previous = wordsModel.pending
        val request = wordsModel.begin(files, wordsModel.scope, wordView)
        if (previous !== wordsModel.pending) wordsJob?.cancel()
        if (request == null) return
        wordsJob =
            scope.launch {
                try {
                    val words =
                        withContext(Dispatchers.Default) {
                            val job = currentCoroutineContext().job
                            val scopedFiles = files.filter { request.scope.contains(it.path) }
                            when (request.view) {
                                CodeWordView.WORDS -> codeWords(scopedFiles) { job.ensureActive() }
                                CodeWordView.CONSTRUCTS -> countCodeConstructs(project, scopedFiles) { job.ensureActive() }
                            }
                        }
                    if (disposed || files !== state.snapshot.files) return@launch
                    wordsModel.complete(request, words)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (e is com.intellij.openapi.diagnostic.ControlFlowException || e is VirtualMachineError) throw e
                    LOG.warn("${request.view.label} count failed", e)
                    if (disposed || files !== state.snapshot.files) return@launch
                    wordsModel.fail(request, e.message ?: e.javaClass.simpleName)
                } finally {
                    wordsModel.abandon(request)
                }
                if (state.wordsVisible) renderCanvas()
            }
    }

    /** Switches the Words page between the words and the constructs of the scope. */
    internal fun chooseWordView(view: CodeWordView) {
        if (view == wordView) return
        wordView = view
        countWords()
        renderCanvas()
    }

    /** A pipeline run starts holding snapshot updates (EDT). */
    internal fun pipelineStarted() {
        pipelineRuns++
        holding = true
    }

    /** A pipeline run ended (EDT). Held updates apply once the chat is idle. */
    internal fun pipelineEnded() {
        pipelineRuns = (pipelineRuns - 1).coerceAtLeast(0)
        stopCanvasRefresh()
        if (!disposed) summariesChanged()
        if (!session.busy) applyHeld()
    }

    private fun applyHeld() {
        if (pipelineRuns > 0 || !holding) return
        holding = false
        pendingSnapshot?.let { update(it) }
    }

    private suspend fun <T> pipeline(run: suspend () -> T): T {
        withContext(Dispatchers.EDT) { pipelineStarted() }
        try {
            return run()
        } finally {
            withContext(NonCancellable + Dispatchers.EDT) { pipelineEnded() }
        }
    }

    private suspend fun confirm(
        requests: Int,
        what: String,
    ): Boolean = requests <= CONFIRM_REQUESTS || withContext(Dispatchers.EDT) { !disposed && confirmLargeRun(requests, what) }

    private fun cancelledReply(requests: Int) =
        "Cancelled: this run needs about $requests model requests. Choose a smaller folder in the Code Review panel, or start it again to confirm."

    /** Shows up to [CODE_SOURCE_LINES] lines of a file from the start of [lines] (a part) or from its head. */
    private fun showSourceBlock(
        path: String,
        lines: IntRange?,
    ) {
        val file = state.snapshot.byPath[path] ?: return
        val range = sourceBlockRange(file, lines) ?: return
        val block =
            try {
                state.showSource(state.revision, range)
            } catch (
                e: ToolInputException,
            ) {
                LOG.debug("Source range not available", e)
                return
            }
        renderCanvas()
        showCanvas { canvas.focusSource(block.range) }
    }

    /**
     * Shows [files] as the Code wall, titled [title], and switches to it. The whole scope keeps following the snapshot as it
     * refreshes; a subset keeps its paths, so files that leave the scope drop off the wall.
     */
    fun openCodeWall(
        files: List<CodeFile>,
        title: String,
    ) {
        val paths = files.map { it.path }.distinct()
        state.showWall(WallScope(paths.takeUnless { it == state.snapshot.files.map { file -> file.path } }, title))
        renderCanvas()
        showCanvas { canvas.focusWall() }
    }

    /** Opens a file only if it belongs to this tab's current snapshot. */
    fun openCodeWallFile(path: String): Boolean {
        if (disposed || state.refreshing) return false
        val file = state.snapshot.byPath[path] ?: return false
        openCodeWall(listOf(file), file.path.substringAfterLast('/'))
        return true
    }

    override fun summariesChanged(
        snapshot: ReviewSummarySnapshot,
        refreshTileStats: Boolean,
    ) {
        super.summariesChanged(snapshot, refreshTileStats)
        canvas.updateFileView(fileViewCard())
        codeCards.updateWallSummaries(snapshot.files)
    }

    /** File view reads the topics and summaries of the files [fileStructure] reaches, so it follows them like the topics card. */
    private fun fileViewCard(): FileViewCard? {
        val file = fileViewPath?.let { state.snapshot.byPath[it] } ?: return null
        val structure = fileStructure?.takeIf { it.path == file.path && it.fingerprint == file.fingerprint }
        return FileViewCard(file, structure, fileViewError, state.topics, state.summaries, canSummarize)
    }

    /**
     * Shows [path] in File view: each block beside its neighboring topics, with summaries on hover. False when
     * the file is not in this tab's scope.
     */
    fun openFileView(path: String): Boolean {
        if (disposed || path !in state.snapshot.byPath) return false
        if (path != fileViewPath) {
            fileViewPath = path
            fileStructure = null
            fileViewError = null
        }
        analyzeFileView()
        renderCanvas()
        showCanvas { canvas.focusFileView() }
        return true
    }

    private fun closeFileView() {
        fileViewJob?.cancel()
        fileViewJob = null
        fileViewPath = null
        fileStructure = null
        fileViewError = null
        renderCanvas()
    }

    /** Resolves the viewed file's calls in the background, unless its current text is already analyzed or being analyzed. */
    private fun analyzeFileView() {
        val file = fileViewPath?.let { state.snapshot.byPath[it] } ?: return
        if (fileStructure?.let { it.path == file.path && it.fingerprint == file.fingerprint } == true) return
        if (fileViewJob?.isActive == true && fileViewTarget == file && fileViewRevision == state.revision) return
        fileViewJob?.cancel()
        fileViewError = null
        fileViewTarget = file
        val revision = state.revision
        fileViewRevision = revision
        val snapshot = state.snapshot
        fileViewJob =
            scope.launch {
                val result =
                    try {
                        Result.success(
                            withBackgroundProgress(project, "Following the calls of ${file.path.substringAfterLast('/')}") {
                                withContext(Dispatchers.Default) {
                                    smartReadAction(project) { CodeFileStructureBuilder(project, snapshot).build(file) }
                                }
                            },
                        )
                    } catch (e: CancellationException) {
                        // Propagate tab/job cancellation; progress-only cancellation must clear the file card's pending state.
                        currentCoroutineContext().ensureActive()
                        Result.failure(e)
                    } catch (e: Exception) {
                        LOG.warn("Could not follow calls in ${file.path}", e)
                        Result.failure(e)
                    }
                if (disposed || fileViewPath != file.path || state.revision != revision) return@launch
                fileStructure = result.getOrNull()
                fileViewError =
                    result.exceptionOrNull()?.let {
                        if (it is CancellationException) {
                            "Following calls cancelled. Reopen File view to retry."
                        } else {
                            "Could not follow the calls: ${it.message ?: it.javaClass.simpleName}"
                        }
                    }
                canvas.updateFileView(fileViewCard())
            }
    }

    /**
     * The per-turn overview of a focused chat: only the focused files, with their notes and source blocks. Their source and
     * summaries are already pinned by [codeFocusPrompt]; the rest of the scope is left to the tools.
     */
    private fun focusOverview(
        snapshot: CodeSnapshot,
        focus: ChatFocus,
    ): String {
        val paths = focus.files.toSet()
        return codeOverview(
            snapshot.copy(files = snapshot.files.filter { it.path in paths }),
            state.scopePaths,
            selectedPaths().filter { it in paths },
            state.notes.filter { note -> note.paths.any { it in paths } },
            state.sources.filter { it.range.path in paths },
            summaries = null,
        )
    }

    private fun updateControls() {
        updateViewTiles()
        val snapshot = state.snapshot
        val paths = state.scopePaths
        val files = "${snapshot.files.size} ${if (snapshot.files.size == 1) "file" else "files"}"
        scopeLabel.text = if (paths == null) "Scope: ${snapshot.scope.displayName} · $files" else "Scope: ${paths.size} selected · $files"
        focus?.let { scopeLabel.text += " · Focus: ${it.label}" }
        if (pendingSnapshot != null) scopeLabel.text += " · update waits for the run"
        scopeLabel.toolTipText =
            buildString {
                append(snapshot.scope.absolutePath.ifEmpty { snapshot.scope.displayName })
                append("\n$files · ${snapshot.totalLines} lines")
                if (snapshot.chunkedFiles > 0) append(" · ${snapshot.chunkedFiles} large files in ${snapshot.partCount} parts")
                append("\n")
                append(
                    paths?.sorted()?.let { list ->
                        list.take(50).joinToString("\n") { it.ifEmpty { "." } } + if (list.size > 50) "\n… ${list.size - 50} more" else ""
                    } ?: "Follows every file in the scope.",
                )
                if (pendingSnapshot != null) append("\nFiles changed during the run; the tab updates when it ends.")
            }
    }

    override fun renderCanvas() {
        val snapshot = summarySnapshot()
        codeCards.words = if (state.wordsVisible) CodeWordsPage(wordsModel.count, wordsModel.scope, wordsModel.scopes, wordView) else null
        codeCards.wall = state.wallScope?.let { CodeWallContent(it, state.wallFiles, snapshot.files) }
        codeCards.deepTopicsFiles = if (state.deepTopicsVisible) state.snapshot.files else null
        codeCards.semantic = if (state.semanticVisible) state.semantic else null
        codeCards.metricTrend = state.metricTrend
        canvas.showNotes(
            CanvasState(
                state.notes,
                state.sources,
                summaries = summariesCard(snapshot),
                topics = topicsCard(),
                fileView = fileViewCard(),
                explanation = explanations.result,
                atoms = atomsCard(),
                charts = chartsCard(snapshot),
                reportViewer = reportViewerCard(),
                errorHandling = errorHandlingCard(),
            ),
        )
        canvas.highlight(selectedPaths().toSet())
        scheduleTileRefresh()
    }

    /** Snapshot tools stay scoped; current project files remain readable for supporting context. */
    internal fun chatTools(context: CodeReviewContext): List<ChatTool> = codeReviewTools(context) + projectContextTools(project)

    /** Captured once per turn; subsequent calls cannot silently mix evidence from two snapshots. */
    internal fun captureContext(): CodeReviewContext {
        val capturedRevision = state.revision
        val captured = state.snapshot
        val selected = selectedPaths().filter { it in captured.byPath }
        val live = this@CodeReviewTab.state

        fun file(path: String) =
            captured.byPath[path] ?: throw ToolInputException(
                "$path has no source in this snapshot. Use read_file or point_to_code for current project context.",
            )

        fun symbols() =
            ReviewSymbols(
                project,
                captured.files.map { SymbolFile(it.path, it.absolutePath, it.text) },
                stale = { path ->
                    "$path changed since the code snapshot. Wait for the refresh, then retry or use a file note without symbol."
                },
                missing = { path -> "$path is not a file in this review's scope." },
                findTool = "find_code_symbols",
            )
        return object : CapturedReviewContext<CodeFile>(live, capturedRevision, { disposed }, ::handleContextChange), CodeReviewContext {
            override suspend fun pointToCode(point: dev.insight.agent.SourcePoint): String =
                withContext(Dispatchers.EDT) {
                    current()
                    if (point.side != null) throw ToolInputException("Code review has no diff sides")
                    val sourceFile = captured.byPath[point.path]
                    if (sourceFile == null) {
                        dev.insight.chat.showProjectSource(project, sourcePoints, point)
                    } else {
                        sourcePoints.show(point, sourceFile.text) {
                            embeddedReviewContext(
                                ReviewCodeLocation(sourceFile.path, sourceFile.text, point.line, 0, sourceFile.absolutePath),
                            )
                        }
                    }
                }

            override val snapshot: CodeSnapshot get() = captured

            override suspend fun overview(): String =
                withContext(Dispatchers.EDT) {
                    current()
                    codeOverview(captured, live.scopePaths, selected, live.notes, live.sources, live.summaries)
                }

            override suspend fun listFiles(
                directory: String,
                glob: String?,
                offset: Int,
            ): String {
                withContext(Dispatchers.EDT) { current() }
                return withContext(Dispatchers.Default) { codeFilesResult(captured, directory, glob, offset) }
            }

            override suspend fun read(ranges: List<CodeRange>): String {
                withContext(Dispatchers.EDT) { current() }
                return withContext(Dispatchers.Default) { codeReadResult(captured, ranges) }
            }

            override suspend fun search(
                query: String,
                regex: Boolean,
                directory: String,
                glob: String?,
                offset: Int,
            ): String {
                withContext(Dispatchers.EDT) { current() }
                return withContext(Dispatchers.Default) {
                    val job = currentCoroutineContext().job
                    codeSearchResult(captured, query, regex, directory, glob, offset) { job.ensureActive() }
                }
            }

            override suspend fun symbols(
                paths: List<String>,
                query: String,
                offset: Int,
            ): String {
                withContext(Dispatchers.EDT) {
                    current()
                    paths.forEach(::file)
                }
                // Refresh outside the read action; build the symbols inside it, since a restarted read must not reuse parsed PSI.
                symbols().refresh(paths)
                return readPsiThen(project, ::current, SYMBOLS_CHANGED, { symbols().find(paths, query, offset) }) { it }
            }

            override suspend fun addNotes(notes: List<ReviewNote>): String {
                withContext(Dispatchers.EDT) {
                    current()
                    notes.flatMap { it.paths }.forEach(::file)
                }
                symbols().refresh(notes.filter { it.symbol != null }.flatMap { it.paths })
                return readPsiThen(
                    project,
                    ::current,
                    NOTES_CHANGED.takeIf { notes.any { it.symbol != null } },
                    { symbols().resolve(notes) },
                ) { resolved ->
                    val added = live.addNotes(capturedRevision, resolved)
                    renderCanvas()
                    "Added ${added.size} note${if (added.size == 1) "" else "s"} to the canvas."
                }
            }

            override suspend fun summaries(
                offset: Int,
                path: String?,
            ): String =
                withContext(Dispatchers.EDT) {
                    current()
                    codeSummariesJson(live.summaries, offset, path)
                }
        }
    }

    override fun embeddedReviewContext(location: ReviewCodeLocation): ContextData {
        val data = super.embeddedReviewContext(location)
        if (disposed || state.refreshing) return data
        val file = state.snapshot.byPath[location.path] ?: return data
        if (StringUtil.convertLineSeparators(file.text) != StringUtil.convertLineSeparators(location.text)) return data
        val destinations = reviewDestinations()
        if (destinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, destinations)
        data.put(ContextKeys.OPEN_ON_CODE_WALL) { context ->
            if (disposed || state.refreshing) return@put
            val paths = context.files.toSet()
            val selected =
                state.snapshot.files
                    .filter { it.path in paths }
                    .ifEmpty { listOf(file) }
            openCodeWall(selected, context.label)
        }
        return data
    }

    override fun clearSnapshot() = state.update(CodeSnapshot.empty())

    override fun dispose() {
        wordsJob?.cancel()
        semanticJob?.cancel()
        trendJob?.cancel()
        holding = false
        pendingSnapshot = null
        super.dispose()
    }

    internal companion object {
        const val ALL_FILES = "All files in scope"
    }
}

/** Runs estimated above this many model requests ask before they start. */
internal const val CONFIRM_REQUESTS = 500
