package dev.insight.codereview

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.util.Disposer
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolInputException
import dev.insight.agent.TraceFile
import dev.insight.agent.findSourceFile
import dev.insight.agent.projectContextTools
import dev.insight.agent.tracedFileCompletion
import dev.insight.canvas.SymbolSummaryCache
import dev.insight.chat.ChatPanel
import dev.insight.chat.ChatSession
import dev.insight.chat.SourcePoints
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.core.KeyedJob
import dev.insight.diff.SemanticResult
import dev.insight.diff.findTrendRepository
import dev.insight.diff.projectMetricTrendController
import dev.insight.diff.selectedEditorPath
import dev.insight.diff.showDirectoryDiff
import dev.insight.graph.SymbolKind
import dev.insight.linkedtext.findReportSourceFileSuspending
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeFile
import dev.insight.model.CodeSnapshot
import dev.insight.model.SummaryKind
import dev.insight.review.CONFIRM_REQUESTS
import dev.insight.review.CanvasTabKey
import dev.insight.review.CapturedReviewContext
import dev.insight.review.ChartPathSearch
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewNote
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewSummarySnapshot
import dev.insight.review.ReviewSummaryTarget
import dev.insight.review.ReviewSymbols
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedMarkStore
import dev.insight.review.SymbolFile
import dev.insight.review.TreeBriefer
import dev.insight.review.WallScope
import dev.insight.review.WordScope
import dev.insight.review.atoms.ReviewAtom
import dev.insight.review.atoms.codeAtoms
import dev.insight.review.chatFocus
import dev.insight.review.safety.SafetyFinding
import dev.insight.review.ui.AtomsFileGeneration
import dev.insight.review.ui.AtomsMode
import dev.insight.review.ui.CanvasState
import dev.insight.review.ui.ChartSearchActions
import dev.insight.review.ui.FileStructure
import dev.insight.review.ui.FileViewCard
import dev.insight.review.ui.NOTES_CHANGED
import dev.insight.review.ui.NoteCanvas
import dev.insight.review.ui.ReviewChatScope
import dev.insight.review.ui.ReviewContextSummaryLauncher
import dev.insight.review.ui.ReviewTileStat
import dev.insight.review.ui.ReviewViewOption
import dev.insight.review.ui.ReviewWorkspace
import dev.insight.review.ui.SYMBOLS_CHANGED
import dev.insight.review.ui.SafetyMode
import dev.insight.review.ui.SourceCanvasActions
import dev.insight.review.ui.SummaryCanvasActions
import dev.insight.review.ui.SymbolSummaryActions
import dev.insight.review.ui.TopicCanvasActions
import dev.insight.review.ui.countStat
import dev.insight.review.ui.installScopeLabelContext
import dev.insight.review.ui.openHighlightedLines
import dev.insight.review.ui.readPsiThen
import dev.insight.review.ui.readVirtualFileTextSuspending
import dev.insight.review.ui.resolveCompletion
import dev.insight.review.ui.reviewChatNavigator
import dev.insight.review.ui.summaryStats
import dev.insight.review.ui.topicStats
import dev.insight.review.wall.MAX_ADDED_FILE_BYTES
import dev.insight.review.wall.WALL_CANVAS_CHAT
import dev.insight.review.wall.WallChats
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredPrompts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.JLabel

private val LOG = logger<CodeReviewWorkspace>()

/**
 * Owns one conversation and canvas about the code in scope. File selection never changes its scope. While a
 * Summaries, Topics or topic summaries run is in progress, snapshot updates are held and applied when it ends, so an edit
 * elsewhere does not stop a long run; chat turns stop on a new revision like Diff Review.
 * [complete] replaces the configured model (tests).
 */
internal class CodeReviewWorkspace(
    project: Project,
    private val selectedPaths: () -> List<String>,
    private val openFile: (path: String, line: Int?) -> Unit,
    complete: CompletionFn? = null,
    cache: ReviewDiskCache? = null,
) : ReviewWorkspace<CodeFile, CodeReviewState>(
        project,
        CodeReviewState(cache, project.service<ReviewedMarkStore>()),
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

    private val chats =
        CodeReviewChats(
            state,
            completion = { resolveCompletion(complete) },
            captureContext = ::captureContext,
            reviewTools = ::chatTools,
            wallTools = ::wallChatTools,
            focus = { focus },
            selectedPaths = selectedPaths,
            readAddedFile = ::readAddedFile,
        )

    /**
     * The Code wall's chats about single files, and under [WALL_CANVAS_CHAT] its own chat about all its files, kept for the workspace's
     * life so they outlast the wall's layouts and scopes.
     */
    private val wallChats =
        WallChats(project, scope, { path -> chats.wall(path) }, welcome = { path ->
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
            removePage = ::removePage,
            chooseWordScope = ::chooseWordScope,
            openWallFile = { path, line -> openFile(path, line) },
            showAllFiles = { openCodeWall(state.snapshot.files, ALL_FILES) },
            wallChats = wallChats,
            project = project,
            reviewDestinations = { reviewDestinations() },
            contextSummaryActions = contextSummaryActions,
            wallLinks = CodeWallLinks(scope, { state.snapshot.files }, { state.summaries.tree }, ::openCodeWall),
            onDeepTopicsChanged = ::scheduleTileRefresh,
            deepTopicsCompletion = complete?.let { c -> { c } },
            openDeepTopicsNode = { node -> showSourceBlock(node.path, node.lines) },
            metricActions =
                CodeMetricCardActions(
                    loadMetricTrend = { trends.load(it) },
                    openTrendCommit = { trends.openCommit(it) },
                ),
        )
    private val wordsModel = CodeWordsModel(ALL_FILES)
    private val wordsJobs = mutableMapOf<CodeWordView, Job>()

    /** Counts the metrics of a snapshot's files; a cancelled count waits for other files. */
    private val semanticCount =
        KeyedJob<List<CodeFile>, SemanticResult>(
            scope,
            sameKey = { a, b -> a === b },
            compute = { files ->
                try {
                    SemanticResult.Ready(countCodeMetrics(project, files))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (e is ControlFlowException || e is VirtualMachineError) throw e
                    LOG.warn("Code metrics analysis failed", e)
                    SemanticResult.Failed(e.message ?: e.javaClass.simpleName)
                }
            },
            deliver = { files, result -> if (!disposed && state.semantic.set(files, result)) renderCanvas() },
            retryUndelivered = false,
        )

    /** Parses files for their symbol counts, which the files keep. */
    private val symbolCount =
        KeyedJob<List<CodeFile>, Unit>(
            scope,
            sameKey = { a, b -> a === b },
            compute = { files ->
                try {
                    countCodeSymbols(project, files)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (e is ControlFlowException || e is VirtualMachineError) throw e
                    LOG.warn("Chart symbol counting failed", e)
                    files.forEach { if (!it.symbolsCounted) it.setSymbolCounts(null) }
                }
            },
            deliver = { files, _ -> if (!disposed && files === state.chartFiles) renderCanvas() },
        )
    private val trends =
        projectMetricTrendController(
            project,
            scope,
            trend = { state.metricTrend },
            setTrend = { state.setMetricTrend(it) },
            render = ::renderCanvas,
            resolveRepository = {
                findTrendRepository(project) {
                    state.snapshot.scope.absolutePath
                        .takeIf { it.isNotBlank() }
                        ?: state.snapshot.files
                            .firstOrNull()
                            ?.absolutePath
                        ?: selectedEditorPath(project)
                }
            },
            openDiff = { files -> showDirectoryDiff(project, files) { null } },
            capturePathSpecs = {
                val captured = state.snapshot
                val pathSpecs = { repository: String -> trendPathSpecs(repository, captured) }
                pathSpecs
            },
        )

    /** Uses the same source evidence and prompts as the review's /summaries command. */
    protected override val summaryLauncher =
        ReviewContextSummaryLauncher(project, scope) {
            val snapshot = state.snapshot
            val rawComplete = resolveCompletion(complete)
            val complete =
                tracedFileCompletion(
                    { snapshot.files.map { TraceFile(it.path, source = it.text) } },
                    rawComplete,
                )
            codeSummarizer(complete, CodeSummaryEvidence(snapshot), configuredPrompts())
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
                    treeBriefer = { prompts ->
                        TreeBriefer.forProject(project, complete ?: ChatSettings.getInstance().deferredCompletion(), prompts)
                    },
                    chartSearch =
                        ChartSearchActions(scope) {
                            val tools = codeReviewTools(captureContext()).filter { it.definition.name in CODE_CHART_SEARCH_TOOLS }
                            val search = {
                                ChartPathSearch(
                                    complete ?: ChatSettings.getInstance().deferredCompletion(),
                                    tools,
                                    CodePagePrompts.CHART_SEARCH,
                                    configuredPrompts(),
                                )
                            }
                            search
                        },
                    summarize = { summarize() },
                    contextSummaryActions = contextSummaryActions,
                    removeSummaries = ::removePage,
                    markReviewed = state::setReviewedPaths,
                    contextSummaries = summaryLauncher,
                    deleteOriginalSummaries = ::clearOriginalSummaries,
                    openNode = { node -> openFile(node.path, node.lines?.first) },
                    openLines = { node, lines ->
                        findSourceFile(project, node.path, node.file?.absolutePath)?.let { openHighlightedLines(project, it, lines.after) }
                    },
                    chatNode = { node, summaries -> toChat(chatFocus(node, summaries)) },
                    openOnWall = { files, title -> openCodeWall(files.filterIsInstance<CodeFile>(), title) },
                ),
            topicActions =
                TopicCanvasActions(
                    generateTopics = { startPipeline(ReviewPipeline.TOPICS) },
                    fillTopicSummaries = { startPipeline(ReviewPipeline.TOPIC_SUMMARIES) },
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
                summarySubViews(),
            ) { summaryStats(state.summaries) },
            ReviewViewOption(
                CanvasTabKey.FileTree,
                "File tree",
                ReviewVocabulary.CODE.fileTreeHint,
                fileTreeSubViews(),
            ),
            ReviewViewOption(
                CanvasTabKey.Topics,
                "Topics",
                ReviewVocabulary.CODE.topicsTooltip,
                topicSubViews(),
            ) { topicStats(state.topics, "topic") },
            ReviewViewOption(
                CanvasTabKey.DeepTopics,
                "Deep topics",
                "Group functions, methods, and types by topic using PSI structure",
                deepTopicSubViews(),
            ) { codeCards.deepTopicsStats() },
            ReviewViewOption(
                CanvasTabKey.Atoms,
                "Atoms",
                "Experimental: brief per-declaration summaries with their source on hover",
            ) { atomStats() },
            ReviewViewOption(
                CanvasTabKey.Charts,
                "Charts",
                ReviewVocabulary.CODE.chartsHint,
                chartSubViews(),
            ),
            ReviewViewOption(
                CanvasTabKey.Constructs,
                "Constructs",
                "Find error handling, conditions, loops, returns, resources, async and other constructs across files with line ranges",
            ) { constructsStats() },
            ReviewViewOption(
                CanvasTabKey.Heatmap,
                "Heatmap",
                ReviewVocabulary.CODE.heatmapHint,
                heatmapSubViews(),
            ) { listOf(countStat(state.snapshot.files.size, "file")) },
            ReviewViewOption(
                CanvasTabKey.Wall,
                ReviewVocabulary.CODE.wallName,
                "Lay out the source of every file in scope as a movable block on one canvas",
            ) { listOf(countStat(state.snapshot.files.size, "file")) },
            ReviewViewOption(
                CanvasTabKey.Words,
                "Words",
                "Chart the most frequent words or source constructs in scope: larger ones occur more often",
                CodeWordView.entries.map { view -> ReviewViewOption(view.page, view.label, view.hint) },
            ) {
                // Only a count that matches the current files and scope; counting is left to the Words page.
                wordsModel
                    .countedWords(state.snapshot.files, wordsModel.scope)
                    ?.let { listOf(countStat(it.distinctWords, "distinct word"), countStat(it.totalWords, "word")) }
                    .orEmpty()
            },
            ReviewViewOption(
                CanvasTabKey.Metrics,
                "Metrics",
                "Count code metrics and function complexity for the current scope, and plot commit-range trends",
                metricSubViews(),
            ) {
                state.semantic.ready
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
                CanvasTabKey.Safety,
                "Safety",
                "Find security problems and code that can lose, damage or leak data, with scanners, an LLM scan and yes/no checks",
                safetySubViews(),
            ) { safetyStats() },
        )

    override fun sourceStats(): List<ReviewTileStat> {
        val snapshot = state.snapshot
        val skipped = skippedCount(snapshot)
        return listOfNotNull(countStat(snapshot.files.size, "file"), skipped.takeIf { it > 0 }?.let { countStat(it, "skipped", "skipped") })
    }

    override fun openView(key: CanvasTabKey) {
        when (key) {
            is CanvasTabKey.CodeWordPage -> openWords(key)
            is CanvasTabKey.MetricPage -> openMetrics(key)
            CanvasTabKey.Wall -> openCodeWall(state.snapshot.files, ALL_FILES)
            CanvasTabKey.HeatmapPage.HEATMAP -> openCodeHeatmapFiles(project, "code-review", "Code review", state.snapshot.files)
            CanvasTabKey.HeatmapPage.MATCH -> openCodeMatch(null)
            else -> super.openView(key)
        }
    }

    override fun openCodeMatch(context: CodeContext?) =
        openCodeMatchFiles(
            project,
            "code-review",
            "Code review",
            state.snapshot.files,
            "Scoped search: files in the current Code Review scope only, not the whole project.",
            focus = context?.let(::codeMatchFocus),
        )

    override val session =
        ChatSession(
            project,
            scope,
            backendFactory = { chats.review },
            onClear = sourcePoints::clear,
            welcome = chatWelcome(),
        )

    override fun chatWelcome(): String =
        focus?.let {
            "Ask about ${it.label}. Its summaries and source are in this chat's context; other project files are read when a " +
                "question needs them."
        } ?: "Ask about the code in scope. Summaries and Topics run from the review's views."

    override fun chatFocusChanged() = updateControls()

    override val subject = "code"

    private val pipelineRunner =
        CodePipelineRunner(
            state,
            completion = { resolveCompletion(complete) },
            host =
                object : CodePipelineHost {
                    override fun captureContext() = this@CodeReviewWorkspace.captureContext()

                    override suspend fun confirm(
                        requests: Int,
                        what: String,
                    ) = this@CodeReviewWorkspace.confirm(requests, what)

                    override fun pipelineStarted() = this@CodeReviewWorkspace.pipelineStarted()

                    override fun pipelineEnded() = this@CodeReviewWorkspace.pipelineEnded()
                },
        )

    override suspend fun runPipeline(pipeline: ReviewPipeline): String? = pipelineRunner.run(pipeline)

    /** A project file added to the wall from outside the scope. */
    private suspend fun readAddedFile(path: String): CodeFile? {
        val file =
            findReportSourceFileSuspending(project, path, null)
                ?.takeIf { it.isValid && !it.isDirectory && !it.fileType.isBinary && it.length <= MAX_ADDED_FILE_BYTES }
                ?: return null
        val text = readVirtualFileTextSuspending(file) ?: return null
        return CodeFile(path, file.path, text)
    }

    /** What links in the chat resolve against: the scope's files, summaries and views, read as the review refreshes. */
    private fun reviewChatScope() =
        ReviewChatScope(
            files = { state.snapshotFiles },
            summaryTree = { state.summaries.tree },
            destinations = { reviewDestinations() },
            summaryActions = contextSummaryActions,
            openOnWall = { files, title -> openCodeWall(files.filterIsInstance<CodeFile>(), title) },
            isDiffReview = false,
        )

    override val chat = ChatPanel(project, session, title = "Code Chat", showFileTrace = true)
    override val chatInput get() = chat.input

    init {
        minimumSize = JBUI.size(300, 200)
        chat.input.emptyText.text = "Ask about the code in scope…"
        chat.linkNavigator = reviewChatNavigator(project, reviewChatScope())
        installScopeLabelContext(scopeLabel, project, reviewChatScope())
        add(
            tileArea(scopeLabel),
            BorderLayout.CENTER,
        )
        Disposer.register(this, chat)
        Disposer.register(this, canvas)
        Disposer.register(this, wallChats)
        Disposer.register(this, sourcePoints)
        Disposer.register(this, followSession(updateControls = ::updateControls))
        updateControls()
    }

    /** Blocks the tools until the next update; [stop] (a new scope or an explicit refresh) also ends a held run. */
    fun invalidate(stop: Boolean) {
        if (stop) {
            cancelInitialSnapshot()
            stopWorkForRefresh()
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

    /** Moves to [snapshot], retaining only notes whose evidence is unchanged. Returns the number of notes removed. */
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
        // The review shows a loaded source now, whichever one it is.
        sourceLoader = null
        if (state.revision != previousRevision) {
            atoms.onRevisionChanged()
            scopedSummaryFill.cancel()
            canvas.stopTopicSummaryRun()
            stopWorkForRefresh()
            session.stop()
            wallChats.stop()
            sourcePoints.clear()
        }
        countWords()
        countSemantic()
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
            override val chat = CodePagePrompts.ATOMS_CHAT

            override suspend fun extract(files: List<CodeFile>): List<ReviewAtom> = codeAtoms(project, files)

            override fun chatTools(): List<ChatTool> = wallChatTools(captureContext())

            override fun scopeName(): String = codePromptScope(state.snapshot.scope)

            override suspend fun confirmLargeRun(
                requests: Int,
                scopeLabel: String,
                what: String,
            ): Boolean = confirm(requests, what)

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
                                if (!state.topics.complete) startPipeline(ReviewPipeline.TOPICS)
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

    override fun createSafetyMode(): SafetyMode =
        object : SafetyMode {
            override fun reviewName(): String = state.snapshot.scope.displayName

            override fun tools(): List<ChatTool> =
                codeReviewTools(captureContext()).filter { it.definition.name in CODE_CHART_SEARCH_TOOLS } + projectContextTools(project)

            override suspend fun confirmLargeRun(
                requests: Int,
                what: String,
            ): Boolean = confirm(requests, what)

            override fun open(finding: SafetyFinding) {
                val location = finding.location
                val lines = location.highlightLines() ?: return openFile(location.path, null)
                val file = state.snapshot.byPath[location.path]
                findSourceFile(project, location.path, file?.absolutePath)?.let { openHighlightedLines(project, it, lines) }
            }
        }

    /** Counted from the snapshot by code, so the cloud needs no chat turn. */
    fun openWords(key: CanvasTabKey.CodeWordPage = CanvasTabKey.CodeWordPage.WORDS) {
        state.show(key)
        countWords()
        renderCanvas()
        showCanvas { canvas.focusCard(key) }
    }

    /** Counted from the current snapshot by code, so the metrics card needs no chat turn. */
    private fun openMetrics(page: CanvasTabKey.MetricPage) {
        state.show(page)
        countSemantic()
        renderCanvas()
        showCanvas { canvas.focusCard(page) }
    }

    /**
     * Parses the files for symbol counts only while a page that compares symbols is shown: a Charts page, or the Radar of
     * Topics or Grouping, whose topics hold the same file objects. The loader no longer parses, so a large scope can be
     * summarized and classified without building a PSI tree per file. The canvas redraws when counting ends.
     */
    private fun countSymbols() {
        val files = state.chartFiles
        if (showsSymbolCounts() && files.any { !it.symbolsCounted }) symbolCount.request(files) else symbolCount.cancel()
    }

    private fun showsSymbolCounts(): Boolean =
        state.pages.visibleChartPages.isNotEmpty() ||
            CanvasTabKey.TopicPage.RADAR in state.pages.visibleTopicPages ||
            CanvasTabKey.GroupingPage.RADAR in state.pages.visibleGroupingPages

    private fun countSemantic() {
        val files = state.snapshot.files
        if (state.pages.visibleMetricPages.isNotEmpty() && state.semantic.pending) semanticCount.request(files)
    }

    /** Counts the words of one file or directory of the scope, or of every file again. */
    internal fun chooseWordScope(scope: WordScope) {
        wordsModel.updateFiles(state.snapshot.files)
        if (!wordsModel.selectScope(scope)) return
        countWords()
        renderCanvas()
    }

    /**
     * Counts the selected scope for each Words subview on the canvas, unless it is already counted or being counted. A scope
     * whose files are gone falls back to every file.
     */
    private fun countWords() {
        val files = state.snapshot.files
        wordsModel.updateFiles(files)
        state.pages.visibleCodeWordPages.forEach { countWords(files, it.toWordView()) }
    }

    private fun countWords(
        files: List<CodeFile>,
        view: CodeWordView,
    ) {
        val previous = wordsModel.pending(view)
        val request = wordsModel.begin(files, wordsModel.scope, view)
        if (previous !== wordsModel.pending(view)) wordsJobs.remove(view)?.cancel()
        if (request == null) return
        wordsJobs[view] =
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
                if (view.page in state.pages.visibleCodeWordPages) renderCanvas()
            }
    }

    /** A pipeline run starts holding snapshot updates (EDT). */
    internal fun pipelineStarted() {
        pipelineRuns++
        holding = true
    }

    /** A pipeline run ended (EDT); held updates apply once its background run has ended too, see [workFinished]. */
    internal fun pipelineEnded() {
        pipelineRuns = (pipelineRuns - 1).coerceAtLeast(0)
        stopCanvasRefresh()
        if (!disposed) summariesChanged()
        if (!workBusy) applyHeld()
    }

    override fun workFinished() = applyHeld()

    private fun applyHeld() {
        if (pipelineRuns > 0 || !holding) return
        holding = false
        pendingSnapshot?.let { update(it) }
    }

    private suspend fun confirm(
        requests: Int,
        what: String,
    ): Boolean = requests <= CONFIRM_REQUESTS || withContext(Dispatchers.EDT) { !disposed && confirmLargeRun(requests, what) }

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
        state.pages.showWall(WallScope(paths.takeUnless { it == state.snapshot.files.map { file -> file.path } }, title))
        renderCanvas()
        showCanvas { canvas.focusWall() }
    }

    /** Opens a file only if it belongs to the current snapshot. */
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
     * the file is not in the snapshot.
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
                        // Propagate workspace/job cancellation; progress-only cancellation must clear the file card's pending state.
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

    override fun sourceLoadChanged() = updateControls()

    private fun updateControls() {
        updateViewTiles()
        sourceLoader?.takeIf { awaitsSourceLoad }?.let { loader ->
            val status =
                if (loader.isLoading()) {
                    "loading the files; the view opens when they are loaded"
                } else {
                    "files not loaded yet; opening a view loads them"
                }
            scopeLabel.text = "${loader.label()} · $status"
            scopeLabel.toolTipText = scopeLabel.text
            return
        }
        val snapshot = state.snapshot
        val files = "${snapshot.files.size} ${if (snapshot.files.size == 1) "file" else "files"}"
        scopeLabel.text = "Scope: ${snapshot.scope.displayName} · $files"
        focus?.let { scopeLabel.text += " · Focus: ${it.label}" }
        if (pendingSnapshot != null) scopeLabel.text += " · update waits for the run"
        scopeLabel.toolTipText =
            buildString {
                append(snapshot.scope.absolutePath.ifEmpty { snapshot.scope.displayName })
                append("\n$files · ${snapshot.totalLines} lines")
                if (snapshot.chunkedFiles > 0) append(" · ${snapshot.chunkedFiles} large files in ${snapshot.partCount} parts")
                if (pendingSnapshot != null) append("\nFiles changed during the run; the review updates when it ends.")
            }
    }

    override fun renderCanvas() {
        countSymbols()
        val snapshot = summarySnapshot()
        codeCards.words =
            state.pages.visibleCodeWordPages.associateWith { page ->
                val view = page.toWordView()
                CodeWordsPage(wordsModel.count(view), wordsModel.scope, wordsModel.scopes, view)
            }
        codeCards.wall = state.pages.wallScope?.let { CodeWallContent(it, state.wallFiles, snapshot.files) }
        codeCards.deepTopicsPages = state.pages.visibleDeepTopicsPages
        codeCards.deepTopicsFiles = state.snapshot.files
        codeCards.semantic = state.semantic.result.takeIf { state.pages.visibleMetricPages.isNotEmpty() }
        codeCards.metricPages = state.pages.visibleMetricPages
        codeCards.metricTrend = state.metricTrend
        canvas.showNotes(
            CanvasState(
                state.notes,
                state.sources,
                summaries = summariesCard(snapshot),
                topics = topicsCard(),
                fileView = fileViewCard(),
                atoms = atomsCard(),
                charts = chartsCard(snapshot),
                reportViewer = reportViewerCard(),
                constructs = constructsCard(),
                safety = safetyCard(),
            ),
        )
        canvas.highlight(selectedPaths().toSet())
        scheduleTileRefresh()
    }

    /** Snapshot tools stay scoped; current project files remain readable for supporting context. */
    internal fun chatTools(context: CodeReviewContext): List<ChatTool> = codeReviewTools(context) + projectContextTools(project)

    /** The tools of the chats beside the code, without those that add to the canvas. */
    private fun wallChatTools(context: CodeReviewContext): List<ChatTool> = codeWallChatTools(context) + projectContextTools(project)

    /** Captured once per turn; subsequent calls cannot silently mix evidence from two snapshots. */
    internal fun captureContext(): CodeReviewContext {
        val capturedRevision = state.revision
        val captured = state.snapshot
        val selected = selectedPaths().filter { it in captured.byPath }
        val live = this@CodeReviewWorkspace.state

        fun file(path: String) =
            captured.byPath[path] ?: throw ToolInputException(
                "$path has no source in this snapshot. Use read_file or point_to_code for current project context.",
            )

        fun symbols() =
            ReviewSymbols(
                project,
                captured.files.map { file -> SymbolFile(file.path, file.absolutePath) { file.text } },
                stale = { path ->
                    "$path changed since the code snapshot. Wait for the refresh, then retry or use a file note without symbol."
                },
                missing = { path -> "$path is not a file in this review's scope." },
                findTool = "find_code_symbols",
            )
        return object : CapturedReviewContext<CodeFile>(live, capturedRevision, { disposed }, ::handleContextChange), CodeReviewContext {
            override suspend fun pointToCode(point: dev.insight.agent.SourcePoint): String {
                withContext(Dispatchers.EDT) {
                    current()
                    if (point.side != null) throw ToolInputException("Code review has no diff sides")
                }
                val sourceFile =
                    captured.byPath[point.path]
                        ?: return dev.insight.chat.showProjectSource(project, sourcePoints, point, ::current)
                return sourcePoints.show(point, { sourceFile.text }, ::current) { text ->
                    embeddedReviewContext(
                        ReviewCodeLocation(sourceFile.path, text, point.line, 0, sourceFile.absolutePath),
                    )
                }
            }

            override val snapshot: CodeSnapshot get() = captured

            override suspend fun overview(): String =
                withContext(Dispatchers.EDT) {
                    current()
                    codeOverview(captured, selected, live.notes, live.sources, live.summaries)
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
        if (!location.isIn(file)) return data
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

    override fun clearCanvas() {
        state.clearNotes()
        closeFileView()
    }

    override fun clearSnapshot() = state.update(CodeSnapshot.empty())

    override fun dispose() {
        wordsJobs.values.forEach { it.cancel() }
        semanticCount.cancel()
        symbolCount.cancel()
        trends.dispose()
        holding = false
        pendingSnapshot = null
        super.dispose()
    }

    internal companion object {
        const val ALL_FILES = "All files in scope"
    }
}
