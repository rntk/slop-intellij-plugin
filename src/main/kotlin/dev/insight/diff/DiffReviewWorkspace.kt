package dev.insight.diff

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.ProjectSandbox
import dev.insight.agent.SourcePoint
import dev.insight.agent.SourceSide
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.ToolInputException
import dev.insight.agent.TraceFile
import dev.insight.agent.projectContextTools
import dev.insight.agent.tracedFileCompletion
import dev.insight.chat.ChatPanel
import dev.insight.chat.ChatSession
import dev.insight.chat.LlmChatBackend
import dev.insight.chat.SourcePoints
import dev.insight.chat.showProjectSource
import dev.insight.codereview.CONFIRM_REQUESTS
import dev.insight.codereview.CodeFile
import dev.insight.codereview.codeMatchFocus
import dev.insight.codereview.openCodeHeatmapFiles
import dev.insight.codereview.openCodeMatchFiles
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextScopeKind
import dev.insight.context.ReviewDestination
import dev.insight.core.openedEditors
import dev.insight.core.withCountProgress
import dev.insight.core.withFractionProgress
import dev.insight.decisions.configuredDecisions
import dev.insight.diff.walk.WalkCanvasView
import dev.insight.diff.walk.WalkOptions
import dev.insight.diff.walk.WalkPhase
import dev.insight.diff.walk.WalkScope
import dev.insight.diff.walk.WalkStepKind
import dev.insight.diff.walk.Walkthrough
import dev.insight.diff.walk.WalkthroughWorkflow
import dev.insight.diff.walk.sameChangeAs
import dev.insight.diff.walk.scopedTo
import dev.insight.diff.walk.ui.WalkRunChoice
import dev.insight.diff.walk.ui.WalkthroughActions
import dev.insight.diff.walk.ui.WalkthroughContent
import dev.insight.diff.walk.ui.walkCoverageText
import dev.insight.diff.walk.ui.walkHunkName
import dev.insight.diff.walk.ui.walkProgressText
import dev.insight.diff.walk.ui.walkStoryCount
import dev.insight.diff.walk.ui.walkTileStats
import dev.insight.diff.walk.walkCanvasChatPrompt
import dev.insight.diff.walk.walkCardChatPrompt
import dev.insight.diff.walk.walkChatTools
import dev.insight.diff.walk.walkHunks
import dev.insight.diff.walk.walkScopeHunks
import dev.insight.llm.CompletionFn
import dev.insight.review.CanvasTabKey
import dev.insight.review.CapturedReviewContext
import dev.insight.review.ChartPathSearch
import dev.insight.review.ChatFocus
import dev.insight.review.GROUPING_SUMMARIES_MISSING
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCodeNavigation
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewNote
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewSummarySnapshot
import dev.insight.review.ReviewSummaryTarget
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedMarkStore
import dev.insight.review.TOPIC_SUMMARIES_MISSING
import dev.insight.review.TreeBriefer
import dev.insight.review.WordScope
import dev.insight.review.atoms.ReviewAtom
import dev.insight.review.atoms.ReviewDialect
import dev.insight.review.atoms.diffAtoms
import dev.insight.review.chatFocus
import dev.insight.review.current
import dev.insight.review.incompleteSummariesReport
import dev.insight.review.incompleteTopicsReport
import dev.insight.review.ui.AtomsMode
import dev.insight.review.ui.CanvasState
import dev.insight.review.ui.ChartSearchActions
import dev.insight.review.ui.NOTES_CHANGED
import dev.insight.review.ui.NoteCanvas
import dev.insight.review.ui.ReviewChatScope
import dev.insight.review.ui.ReviewContextSummaryLauncher
import dev.insight.review.ui.ReviewTileStat
import dev.insight.review.ui.ReviewViewOption
import dev.insight.review.ui.ReviewWorkspace
import dev.insight.review.ui.SYMBOLS_CHANGED
import dev.insight.review.ui.SourceCanvasActions
import dev.insight.review.ui.SummaryCanvasActions
import dev.insight.review.ui.TopicCanvasActions
import dev.insight.review.ui.changeFlow
import dev.insight.review.ui.countStat
import dev.insight.review.ui.findReportSourceFileSuspending
import dev.insight.review.ui.installScopeLabelContext
import dev.insight.review.ui.readPsiThen
import dev.insight.review.ui.readVirtualFileTextSuspending
import dev.insight.review.ui.resolveCompletion
import dev.insight.review.ui.reviewChatNavigator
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
import dev.insight.ui.runOnEdtWithWriteIntent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.JLabel

private val LOG = logger<DiffReviewWorkspace>()

/** Owns the diff review's conversation and canvas. File selection never changes its scope. [complete] replaces the configured model (tests). */
internal class DiffReviewWorkspace(
    project: Project,
    private val selectedPaths: () -> List<String>,
    showDiff: (String) -> Unit,
    complete: CompletionFn? = null,
    /** Opens a file of the change on a canvas session, with its related changed files. */
    private val openOnCanvas: ((path: String, line: Int?) -> Unit)? = null,
    cache: ReviewDiskCache? = null,
    /** Gates the files whose declarations the symbol tools read. */
    private val sandbox: ProjectSandbox = ProjectSandbox(project),
) : ReviewWorkspace<ReviewFile, DiffReviewState>(
        project,
        DiffReviewState(cache, project.service<ReviewedMarkStore>()),
        ReviewVocabulary.DIFF,
        complete,
    ) {
    private val sourcePoints = SourcePoints(project, "Diff chat")
    private val showDiffPath = showDiff
    private val openDirectoryDiff: (List<ReviewFile>) -> Unit = { files -> showDirectoryDiff(project, files, ::diffSession) }

    /**
     * Asks before a run of more than [CONFIRM_REQUESTS] requests; false cancels it. Called on the EDT with the estimated
     * request count, what the run writes, and the scope captured when it started. Tests replace the dialog.
     */
    internal var confirmLargeRun: (Int, String, String) -> Boolean = { requests, what, scopeLabel ->
        MessageDialogBuilder
            .yesNo(
                InsightBundle.message("dialog.diffreview.large.title"),
                InsightBundle.message(
                    "dialog.codereview.large.message",
                    what,
                    scopeLabel,
                    requests.toString(),
                ),
            ).yesText(InsightBundle.message("dialog.codereview.large.yes"))
            .noText(InsightBundle.message("dialog.codereview.large.no"))
            .ask(project)
    }

    /**
     * The Diffs wall's chats about single files, and under [WALL_CANVAS_CHAT] its own chat about all its diffs, kept for the
     * workspace's life so they outlast the wall's layouts and scopes.
     */
    private val wallChats =
        WallChats(project, scope, ::wallChatBackend, welcome = { path ->
            if (path == WALL_CANVAS_CHAT) {
                "Ask about the changes on the wall. Every diff it shows is in this chat's context; the rest of " +
                    "the change and other project files are read when a question needs them."
            } else {
                "Ask about the changes in ${path.substringAfterLast('/')}. Its diff is in this chat's context; the rest of the change " +
                    "and other project files are read when a question needs them."
            }
        }, subject = { path -> if (path == WALL_CANVAS_CHAT) "the wall's changes" else path.substringAfterLast('/') })

    /**
     * The Walkthrough's chats about one hunk card and the hunks linked to it, by hunk id, and under [WALL_CANVAS_CHAT] its own
     * chat about every card on its canvas, kept for the workspace's life so they outlast the page's runs and rebuilds.
     */
    private val walkChats =
        WallChats(project, scope, ::walkChatBackend, welcome = { key ->
            if (key == WALL_CANVAS_CHAT) {
                "Ask about the changes on the canvas. The walkthrough's steps and every card on the canvas, with " +
                    "their links, are in this chat's context; the rest of the change and other project files are read when a question needs them."
            } else {
                "Ask about this change. It, its steps and the changes linked to it are in this chat's context; the rest of the change " +
                    "and other project files are read when a question needs them."
            }
        }, subject = { key ->
            if (key ==
                WALL_CANVAS_CHAT
            ) {
                "the walkthrough's canvas"
            } else {
                state.walkthroughOrPending.hunk(key)?.let(::walkHunkName) ?: key
            }
        })

    private val diffCards: DiffCanvasCards =
        DiffCanvasCards(
            showDiff,
            project,
            openDirectoryDiff = openDirectoryDiff,
            openMovesOnWall = { files -> openDiffsWall(files, "Moved code") },
            metricActions =
                MetricCardActions(
                    removePage = ::removePage,
                    chooseWordScope = ::chooseWordScope,
                    loadMetricTrend = ::loadMetricTrend,
                    openTrendCommit = ::openTrendCommit,
                ),
            openWallDiff = { file, line -> openWallDiff(project, file, line, ::diffSession) },
            showAllChanges = { openDiffsWall(state.snapshot.files, ALL_CHANGES) },
            wallChats = wallChats,
            openWallOnCanvas = openOnCanvas,
            openOnWall = ::openDiffsWall,
            reviewDestinations = ::reviewDestinations,
            diffSession = ::diffSession,
            contextSummaryActions = contextSummaryActions,
            wallLinks = DiffWallLinks(scope, { state.snapshot.files }, { state.summaries.tree }),
            deepTopicsActions =
                DiffDeepTopicsActions(
                    onChanged = ::scheduleTileRefresh,
                    completion = complete?.let { c -> { c } },
                ),
        )

    private fun createSummarizer(
        complete: CompletionFn,
        context: DiffReviewContext,
    ) = diffSummarizer(
        complete,
        diffReviewTools(context).single {
            it.definition.name == "read_diff_files"
        },
        maxContextChars = configuredContextChars(),
    )

    /** Writes summaries with the same evidence and prompts as /summaries, for the entries a run asks for. */
    protected override val summaryLauncher =
        ReviewContextSummaryLauncher(project, scope) {
            val context = captureContext()
            val files = state.snapshot.files
            val rawComplete = resolveCompletion(complete)
            val complete =
                tracedFileCompletion(files.map { TraceFile(it.path, patch = it.patch, before = it.before, after = it.after) }, rawComplete)
            createSummarizer(complete, context)
        }
    private val fullFileSnapshots = java.util.IdentityHashMap<ReviewFile, VirtualFile>()
    override val canvas: NoteCanvas =
        NoteCanvas(
            showDiff,
            { note ->
                state.removeNote(note.paths, note.symbol)
                renderCanvas()
            },
            project = project,
            reviewed = state.reviewed,
            sourceActions =
                SourceCanvasActions(
                    openSymbol = { symbol ->
                        LocalFileSystem.getInstance().findFileByPath(symbol.absolutePath)?.let { file ->
                            OpenFileDescriptor(project, file, symbol.offset).navigate(true)
                        }
                    },
                    showDiffCard = { path ->
                        if (state.showDiff(path) != null) {
                            renderCanvas()
                            canvas.focusDiff(path)
                        }
                    },
                ),
            summaryActions =
                SummaryCanvasActions(
                    treeBriefer = { TreeBriefer.forProject(project, complete ?: ChatSettings.getInstance().deferredCompletion()) },
                    chartSearch =
                        ChartSearchActions(scope) {
                            val tools = diffReviewTools(captureContext()).filter { it.definition.name in DIFF_CHART_SEARCH_TOOLS }
                            val search = {
                                ChartPathSearch(
                                    this@DiffReviewWorkspace.complete ?: ChatSettings.getInstance().deferredCompletion(),
                                    tools,
                                    "changed files of the diff under review",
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
                    // The cited lines are those of the snapshot file, so its diff opens rather than the current one.
                    openLines = { node, lines -> (node.file as? ReviewFile)?.let { showDiffLines(project, it, lines, ::diffSession) } },
                    openWholeFile = open@{ source ->
                        val file = source as? ReviewFile ?: return@open
                        runOnEdtWithWriteIntent {
                            val snapshot = fullFileSnapshots.getOrPut(file) { createFullFileSnapshot(file) }
                            OpenFileDescriptor(project, snapshot)
                                .openedEditors(focus = true)
                                .filterIsInstance<TextEditor>()
                                .forEach { opened ->
                                    val editor = opened.editor as? EditorEx ?: return@forEach
                                    ReviewCodeNavigation.useContext(editor.contentComponent, ::embeddedReviewContext)
                                    ReviewCodeNavigation.install(editor, project) { line, column ->
                                        val before = file.status == "deleted"
                                        ReviewCodeLocation(
                                            if (before) file.previousPath ?: file.path else file.path,
                                            file.fullFileText.orEmpty(),
                                            line + 1,
                                            column,
                                            file.absolutePath.takeUnless { before && file.previousPath != null },
                                            if (before) SourceSide.BEFORE else SourceSide.AFTER,
                                            reviewFile = file,
                                        )
                                    }
                                }
                        }
                    },
                    openDirectoryDiff = { files -> openDirectoryDiff(files.filterIsInstance<ReviewFile>()) },
                    openOnWall = { files, title -> openDiffsWall(files.filterIsInstance<ReviewFile>(), title) },
                    openOnCanvas = openOnCanvas?.let { open -> { node -> open(node.path, node.lines?.first) } },
                    chatNode = { node, summaries -> toChat(chatFocus(node, summaries)) },
                ),
            topicActions =
                TopicCanvasActions(
                    fillTopicSummaries = { startPipeline(ReviewPipeline.TOPIC_SUMMARIES) },
                    generateTopics = { startPipeline(ReviewPipeline.TOPICS) },
                    beginTopicSummarySave = { beginTopicSummarySave(ReviewSummaryTarget.TOPICS) },
                ),
            groupingActions =
                TopicCanvasActions(
                    fillTopicSummaries = { startPipeline(ReviewPipeline.GROUPING_SUMMARIES) },
                    generateTopics = { startPipeline(ReviewPipeline.GROUPING) },
                    beginTopicSummarySave = { beginTopicSummarySave(ReviewSummaryTarget.GROUPING) },
                ),
            extension = diffCards,
        )

    private val scopeLabel = JLabel()

    override fun viewOptions() =
        listOf(
            ReviewViewOption(
                CanvasTabKey.Summaries,
                "Summaries",
                "Read the change as summaries, from the whole change down to each file (/summaries)",
                summarySubViews(),
            ) { summaryStats(state.summaries) },
            ReviewViewOption(
                CanvasTabKey.FileTree,
                "File tree",
                ReviewVocabulary.DIFF.fileTreeHint,
                fileTreeSubViews(),
            ),
            ReviewViewOption(
                CanvasTabKey.Topics,
                "Topics",
                ReviewVocabulary.DIFF.topicsTooltip,
                topicSubViews(),
            ) { topicStats(state.topics, "topic") },
            ReviewViewOption(
                CanvasTabKey.DeepTopics,
                "Deep topics",
                "Group functions, methods, and types of the changed files by topic using PSI structure",
                deepTopicSubViews(),
            ) { diffCards.deepTopicsStats() },
            ReviewViewOption(
                CanvasTabKey.Grouping,
                "Grouping",
                ReviewVocabulary.DIFF.groupingTooltip,
                groupingSubViews(),
            ) { topicStats(state.grouping, "group") },
            ReviewViewOption(
                CanvasTabKey.Atoms,
                "Atoms",
                "Experimental: brief per-change summaries with their diff on hover",
            ) { atomStats() },
            ReviewViewOption(
                CanvasTabKey.Charts,
                "Charts",
                ReviewVocabulary.DIFF.chartsHint,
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
                ReviewVocabulary.DIFF.heatmapHint,
                heatmapSubViews(),
            ) { listOf(countStat(state.deepTopicsEvidence.files.size, "file")) },
            ReviewViewOption(
                CanvasTabKey.Wall,
                ReviewVocabulary.DIFF.wallName,
                "Lay out every changed file's raw diff as a movable block on one canvas",
            ) { listOf(countStat(state.snapshot.files.size, "file")) },
            ReviewViewOption(
                CanvasTabKey.Words,
                "Words",
                "Explore added and removed words and source constructs, line counts, and vocabulary balance",
                DiffWordView.entries.map { view -> ReviewViewOption(view.toTabKey(), view.label, view.hint) },
            ) { lineStats() },
            ReviewViewOption(
                CanvasTabKey.Metrics,
                "Metrics",
                "Count code metrics from both sides of every changed file, function complexity, and commit-range trends",
                metricSubViews(),
            ) {
                state.semantic.ready
                    ?.let { listOf(countStat(it.declarations.size, "function counted", "functions counted")) }
                    .orEmpty()
            },
            ReviewViewOption(
                CanvasTabKey.Moves,
                "Moves",
                "Find code removed from one file and added to another, and chart where each file's code went",
            ) {
                state.foundMoves?.let { listOf(countStat(it.blocks.size, "moved block")) }.orEmpty()
            },
            ReviewViewOption(
                CanvasTabKey.Walkthrough,
                "Walkthrough",
                "Walk the change step by step as linked chains of diffs: what caused each change and what it leads to (/walkthrough)",
            ) {
                walkTileStats(state.walkthrough)
            },
        )

    /** The changed lines, once the words have been counted for the current snapshot; counting is left to the charts. */
    private fun lineStats(): List<ReviewTileStat> = diffLineStats(state.countedWords)

    override fun sourceStats(): List<ReviewTileStat> = diffSourceStats(state.snapshot.files)

    /** The Summaries subviews with the Diff page, which renders whole files and exists only in the Diff review. */
    override fun summarySubViews(): List<ReviewViewOption> =
        super.summarySubViews() +
            ReviewViewOption(
                CanvasTabKey.SummaryDiff,
                "Diff",
                "The selected file, or every file in the selected folder, rendered in full height beside a navigable file tree",
            )

    override fun summaryDestinations(): Map<ReviewDestination, CanvasTabKey.SummaryPage> =
        super.summaryDestinations() + (ReviewDestination.DIFF to CanvasTabKey.SummaryDiff)

    /** Subviews of the Grouping category. */
    private fun groupingSubViews(): List<ReviewViewOption> =
        CanvasTabKey.GroupingPage.entries.map { page ->
            val hint =
                when (page) {
                    CanvasTabKey.GroupingPage.HIERARCHY -> "Read groups from broad to specific with each file's summary"
                    CanvasTabKey.GroupingPage.TREE -> "Expand groups and subgroups to see their summaries and files"
                    CanvasTabKey.GroupingPage.RADAR -> "Compare how many changed lines each group contains"
                    CanvasTabKey.GroupingPage.DOCUMENT -> "Read files in group order alongside their summaries"
                }
            ReviewViewOption(page, page.mode.label, hint)
        }

    override fun openView(key: CanvasTabKey) {
        when (key) {
            is CanvasTabKey.DiffWordPage -> openWords(key)
            is CanvasTabKey.MetricPage -> openMetrics(key)
            CanvasTabKey.Moves -> openMoves()
            CanvasTabKey.Walkthrough -> openWalkthrough()
            CanvasTabKey.Wall -> openDiffsWall(state.snapshot.files, ALL_CHANGES)
            CanvasTabKey.HeatmapPage.HEATMAP -> openCodeHeatmapFiles(project, "diff-review", "Diff review", state.deepTopicsEvidence.files)
            CanvasTabKey.HeatmapPage.MATCH -> openCodeMatch(null)
            else -> super.openView(key)
        }
    }

    override fun openCodeMatch(context: CodeContext?) =
        openCodeMatchFiles(
            project,
            "diff-review",
            "Diff review",
            state.deepTopicsEvidence.files,
            "Scoped search: changed files in this diff only, not the whole project.",
            focus = context?.let(::codeMatchFocus),
        )

    override val session =
        ChatSession(
            project,
            scope,
            backendFactory = { createBackend() },
            onClear = sourcePoints::clear,
            welcome = chatWelcome(),
        )

    override fun chatWelcome(): String =
        focus?.let {
            "Ask about ${it.label}. Its summaries and diff are in this chat's context; other project files are read when a " +
                "question needs them."
        } ?: "Ask about the current changes. Summaries, Topics, Grouping and Walkthrough run from the review's views."

    override fun chatFocusChanged() = updateControls()

    override val subject = "change"

    override suspend fun runPipeline(pipeline: ReviewPipeline): String? {
        if (pipeline == ReviewPipeline.WALKTHROUGH) {
            // The Walkthrough page shows its own progress; a scheduled run builds it without opening the page.
            val job = withContext(Dispatchers.EDT) { startWalkthrough() } ?: return null
            try {
                job.join()
            } catch (e: CancellationException) {
                job.cancel()
                throw e
            }
            return withContext(Dispatchers.EDT) { walkthroughReply().takeUnless { state.walkthrough?.complete == true } }
        }
        val (context, files) = withContext(Dispatchers.EDT) { captureContext() to state.snapshot.files }
        val complete =
            tracedFileCompletion(
                files.map { TraceFile(it.path, patch = it.patch, before = it.before, after = it.after) },
                resolveCompletion(complete),
            )
        val readDiffs = { diffReviewTools(context).single { it.definition.name == "read_diff_files" } }
        return when (pipeline) {
            ReviewPipeline.TOPICS -> {
                val run =
                    withCountProgress("Classifying changed files…", "files classified") { onProgress ->
                        diffTopicGenerator(complete, readDiffs(), contextCharsForOutput = configuredContextCharsForOutput(48_000))
                            .run(context.startTopics(), "", context::assignTopic, {}, onProgress)
                    }
                incompleteTopicsReport(run)
            }
            ReviewPipeline.GROUPING -> {
                val run =
                    withCountProgress("Grouping changed files…", "files grouped") { onProgress ->
                        diffGroupingGenerator(complete, readDiffs(), contextCharsForOutput = configuredContextCharsForOutput(48_000))
                            .run(context.startGrouping(), "", context::assignGrouping, {}, onProgress)
                    }
                incompleteTopicsReport(run, grouping = true)
            }
            ReviewPipeline.SUMMARIES, ReviewPipeline.TOPIC_SUMMARIES, ReviewPipeline.GROUPING_SUMMARIES -> {
                // Code walks the tree and batches the requests; the model only writes text, without a chat history or tool loop.
                val run =
                    withCountProgress("Summarizing the change…", "summaries") { onProgress ->
                        createSummarizer(complete, context)
                            .run(
                                when (pipeline) {
                                    ReviewPipeline.TOPIC_SUMMARIES -> context.startTopicSummaries()
                                    ReviewPipeline.GROUPING_SUMMARIES -> context.startGroupingSummaries()
                                    else -> context.startSummaries()
                                },
                                "",
                                when (pipeline) {
                                    ReviewPipeline.TOPIC_SUMMARIES -> context::summarizeTopics
                                    ReviewPipeline.GROUPING_SUMMARIES -> context::summarizeGrouping
                                    else -> context::summarize
                                },
                                {},
                                onProgress,
                            )
                    }
                when (pipeline) {
                    ReviewPipeline.TOPIC_SUMMARIES -> incompleteSummariesReport(run, TOPIC_SUMMARIES_MISSING)
                    ReviewPipeline.GROUPING_SUMMARIES -> incompleteSummariesReport(run, GROUPING_SUMMARIES_MISSING)
                    else -> incompleteSummariesReport(run)
                }
            }
            else -> error("Diff reviews do not run ${pipeline.label} here")
        }
    }

    private fun createBackend(): ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String {
                val (context, snapshot, turnFocus) =
                    withContext(Dispatchers.EDT) {
                        Triple(
                            captureContext(),
                            state.snapshot,
                            focus?.current(
                                state.snapshot.files.mapTo(hashSetOf()) { it.path },
                                state.summaries,
                                state.topicSummaries,
                                state.groupingSummaries,
                            ),
                        )
                    }
                val files = snapshot.files
                if (files.isEmpty()) return "There are no changed files."
                // Reviews accumulate evidence for many rounds; evict in chunks so the request prefix stays cacheable.
                val budget = configuredChatBudget(ChatProfile.REVIEW)
                return LlmChatBackend(
                    resolveCompletion(complete),
                    chatTools(context),
                    diffReviewPrompt() + diffFocusPrompt(files, turnFocus),
                    budget,
                    context =
                        if (turnFocus == null) {
                            { context.state(0, budget.snapshotChars) }
                        } else {
                            { withContext(Dispatchers.EDT) { focusState(snapshot, turnFocus) } }
                        },
                    contextLabel = if (turnFocus == null) "Current diff snapshot" else "Current focus snapshot",
                ).reply(messages, onToolCall)
            }
        }

    /**
     * One turn of a Diffs wall chat about [path]: that file's diff and summary are pinned, and the rest of the change, both sides
     * of its files and current project files are read through tools. Canvas notes and source cards are not offered.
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
                    val budget = configuredChatBudget(ChatProfile.FOCUSED)
                    val captured =
                        withContext(Dispatchers.EDT) {
                            val comparison = state.snapshot.comparison.summary
                            val file = state.snapshot.files.firstOrNull { it.path == path }
                            if (file != null) {
                                Triple(
                                    captureContext(),
                                    wallChatPrompt(file, state.summaries.fileTexts[path], comparison, budget.pinnedChars),
                                    false,
                                )
                            } else {
                                Triple(captureContext(), comparison, true)
                            }
                        }
                    val (context, promptOrComparison, isAddedFile) = captured
                    val prompt =
                        if (!isAddedFile) {
                            promptOrComparison
                        } else {
                            val addedFile =
                                findReportSourceFileSuspending(project, path, null)
                                    ?.takeIf { it.isValid && !it.isDirectory && !it.fileType.isBinary && it.length <= MAX_ADDED_FILE_BYTES }
                                    ?: return "$path is no longer part of this change, so there is no diff to discuss."
                            val text =
                                readVirtualFileTextSuspending(addedFile)
                                    ?: return "$path is no longer part of this change, so there is no diff to discuss."
                            wallAddedSourceChatPrompt(path, text, promptOrComparison, budget.pinnedChars)
                        }
                    val complete = resolveCompletion(complete)
                    return LlmChatBackend(complete, wallChatTools(context) + projectContextTools(project), prompt, budget)
                        .reply(messages, onToolCall)
                }
            }
        }

    /**
     * One turn of the Diffs wall's own chat: the diffs of every file the wall shows when the question is asked are pinned, and the
     * same tools as a file's chat read the rest of the change, both sides of its files and current project files.
     */
    private fun wallCanvasChatBackend(): ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String {
                val (context, files, comparison) =
                    withContext(Dispatchers.EDT) {
                        Triple(captureContext(), state.wallFiles, state.snapshot.comparison.summary)
                    }
                if (files.isEmpty()) return "The wall shows no changed files, so there is no diff to discuss."
                val complete = resolveCompletion(complete)
                val budget = configuredChatBudget(ChatProfile.FOCUSED)
                return LlmChatBackend(
                    complete,
                    wallChatTools(context) + projectContextTools(project),
                    wallCanvasChatPrompt(files, comparison, budget.pinnedChars),
                    budget,
                ).reply(messages, onToolCall)
            }
        }

    /**
     * One turn of a Walkthrough chat under [key]: a hunk card's chat pins that hunk, its steps and the hunks linked to it; the
     * canvas's own chat pins the steps and every card the canvas shows when the question is asked. Both read the rest of the
     * walkthrough, both sides of the changed files and current project files through read-only tools.
     */
    private fun walkChatBackend(key: String): ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String {
                val budget = configuredChatBudget(ChatProfile.FOCUSED)
                // Only immutable state is captured on the EDT; the prompt is formatted off it, as a hunk may be huge.
                val captured =
                    withContext(Dispatchers.EDT) {
                        val view =
                            if (key ==
                                WALL_CANVAS_CHAT
                            ) {
                                diffCards.walkthroughCanvasView() ?: WalkCanvasView(emptyList(), emptyList())
                            } else {
                                null
                            }
                        WalkChatCapture(state.snapshot.files, state.shownWalkthrough, state.snapshot.comparison.summary, view)
                    }
                val (files, walk, comparison, view) = captured
                val prompt =
                    withContext(Dispatchers.Default) {
                        if (view != null) {
                            walkCanvasChatPrompt(walk, view, comparison, budget.pinnedChars)
                        } else {
                            walkCardChatPrompt(walk, key, comparison, budget.pinnedChars)
                        }
                    } ?: return "This change is no longer part of the diff, so there is nothing to discuss about it."
                val complete = resolveCompletion(complete)
                val tools = walkChatTools(files, walk, projectContextTools(project))
                return LlmChatBackend(complete, tools.tools, prompt, budget, registry = tools.registry)
                    .reply(messages, onToolCall)
            }
        }

    /** What links in the chat resolve against: the change's files, summaries and views, read as the review refreshes. */
    private fun reviewChatScope() =
        ReviewChatScope(
            files = { state.snapshotFiles },
            summaryTree = { state.summaries.tree },
            destinations = { reviewDestinations() },
            summaryActions = contextSummaryActions,
            openOnWall = { files, title -> openDiffsWall(files.filterIsInstance<ReviewFile>(), title) },
            isDiffReview = true,
        )

    override val chat = ChatPanel(project, session, title = "Diff Chat", showFileTrace = true)
    override val chatInput get() = chat.input

    init {
        minimumSize = JBUI.size(300, 200)
        chat.input.emptyText.text = "Ask about the changes…"
        chat.linkNavigator = reviewChatNavigator(project, reviewChatScope())
        installScopeLabelContext(scopeLabel, project, reviewChatScope())
        add(
            tileArea(scopeLabel) {
                state.clearNotes()
                renderCanvas()
            },
            BorderLayout.CENTER,
        )
        diffCards.walkthroughActions =
            WalkthroughActions(
                run = { startWalkthrough(it, shownScope()) },
                stop = { walkJob?.cancel() },
                selectRun = ::selectWalkthrough,
                removeRun = { key ->
                    state.removeScopedWalkthrough(key)
                    selectWalkthrough(null)
                },
                openDiff = { file, line -> openWallDiff(project, file, line, ::diffSession) },
                chats = walkChats,
            )
        Disposer.register(this, chat)
        Disposer.register(this, canvas)
        Disposer.register(this, wallChats)
        Disposer.register(this, walkChats)
        Disposer.register(this, sourcePoints)
        Disposer.register(this, followSession(updateControls = ::updateControls))
        // A snapshot tab holds the whole file text; drop it once its last editor closes so reopening builds a fresh one.
        project.messageBus.connect(this).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun fileClosed(
                    source: FileEditorManager,
                    file: VirtualFile,
                ) {
                    if (!source.isFileOpen(file)) fullFileSnapshots.values.removeIf { it == file }
                }
            },
        )
        updateControls()
    }

    /** Whether a change to [paths] touches the review: any change when they are unknown (null), else any path at all. */
    private fun affectedBy(paths: Set<String>?): Boolean = paths == null || paths.isNotEmpty()

    /**
     * Only flags the review stale when [affectedPaths] touch it, so actions using its data are disabled at once; cheap enough
     * for an event callback. The panel calls [invalidate] soon after, outside the callback, to stop work and redraw.
     */
    fun markStale(affectedPaths: Set<String>): Boolean {
        if (!affectedBy(affectedPaths)) return false
        state.refreshing = true
        return true
    }

    /**
     * Whether a stopping [invalidate] already ran since the last [update], so later ones while the reload is pending, such
     * as one per keystroke, skip stopping work and redrawing again.
     */
    private var stoppedForRefresh = false

    fun invalidate(
        stop: Boolean,
        affectedPaths: Set<String>? = null,
    ) {
        if (!affectedBy(affectedPaths)) return
        if (stop) cancelInitialSnapshot()
        state.refreshing = true
        if (stop && stoppedForRefresh) return
        if (stop) stoppedForRefresh = true
        if (stop) stopRunningWork(session::stop) else scopedSummaryFill.cancel()
        updateControls()
        summariesChanged()
    }

    /** Moves to [snapshot], retaining only notes whose scoped evidence is unchanged. */
    fun update(snapshot: ReviewSnapshot): Int {
        cancelInitialSnapshot()
        val previousRevision = state.revision
        val previousNotes = state.notes.size
        // Hunk ids are positions in their files, so a hunk card's chats are kept only while their id names the same change.
        val chattedHunks =
            walkChats.keys
                .filter { it != WALL_CANVAS_CHAT }
                .takeIf { it.isNotEmpty() }
                ?.let { keys -> state.walkthroughOrPending.let { walk -> keys.associateWith(walk::hunk) } }
        state.update(snapshot)
        stoppedForRefresh = false
        if (state.revision != previousRevision) {
            stopRunningWork(session::stop)
            wallChats.stop()
            walkChats.stop()
            sourcePoints.clear()
            fullFileSnapshots.clear()
            if (chattedHunks != null) {
                val walk = state.walkthroughOrPending
                walkChats.retain { key ->
                    key !in chattedHunks || chattedHunks[key]?.let { before -> walk.hunk(key)?.let(before::sameChangeAs) } == true
                }
            }
            walkJob?.cancel()
            atoms.onRevisionChanged()
            walkJob = null
            walkProgress = null
            walkMessage = null
        }
        renderCanvas()
        updateControls()
        runScheduled()
        scheduleTileRefresh()
        return previousNotes - state.notes.size
    }

    /** Counted from the snapshot by code, so the chart needs no chat turn. */
    fun openWords(key: CanvasTabKey.DiffWordPage = CanvasTabKey.WordChanges) {
        state.show(key)
        renderCanvas()
        showCanvas { canvas.focusCard(key) }
    }

    internal fun chooseWordScope(scope: WordScope) {
        if (!state.selectWordScope(scope)) return
        renderCanvas()
    }

    override fun reviewDestinations(): Map<ReviewDestination, () -> Unit> {
        val destinations = super.reviewDestinations()
        if (ReviewDestination.WORDS !in destinations) return destinations
        return destinations + (
            ReviewDestination.DIFF_OVERVIEW to {
                if (!disposed && !state.refreshing) openWords(CanvasTabKey.DiffOverview)
            }
        )
    }

    /** Counting parses both sides of every file, so it runs in a background read action and fills the card when done. */
    private fun openMetrics(page: CanvasTabKey.MetricPage) {
        state.show(page)
        renderCanvas()
        showCanvas { canvas.focusCard(page) }
    }

    /** Matched from the snapshot patches by code, so the chart needs no chat turn. */
    fun openMoves() {
        state.show(CanvasTabKey.Moves)
        renderCanvas()
        showCanvas { canvas.focusMoves() }
    }

    override fun createAtomsMode(): AtomsMode<ReviewFile> =
        object : AtomsMode<ReviewFile> {
            override val dialect = ReviewDialect.DIFF
            override val groupingChoice = true
            override val stopOnRevisionChange = true

            override suspend fun extract(files: List<ReviewFile>): List<ReviewAtom> = diffAtoms(files)

            override fun chatTools(): List<ChatTool> = wallChatTools(captureContext()) + projectContextTools(project)

            override fun scopeName(): String = state.snapshot.comparison.summary

            override suspend fun confirmLargeRun(
                requests: Int,
                scopeLabel: String,
                what: String,
            ): Boolean = confirm(requests, what, scopeLabel)

            override fun traceFiles(files: List<ReviewFile>): List<TraceFile> =
                files.map { TraceFile(it.path, patch = it.patch, before = it.before, after = it.after) }

            override fun openFile(path: String) = showDiffPath(path)

            override val showDiffCard: (String) -> Unit = { path ->
                if (state.showDiff(path) != null) {
                    renderCanvas()
                    canvas.focusDiff(path)
                }
            }
        }

    private suspend fun confirm(
        requests: Int,
        what: String,
        scopeLabel: String,
    ): Boolean = requests <= CONFIRM_REQUESTS || withContext(Dispatchers.EDT) { !disposed && confirmLargeRun(requests, what, scopeLabel) }

    private var walkJob: Job? = null

    /** The scope key of the run in progress or that set [walkMessage]; null for the whole change. */
    private var walkRunKey: String? = null
    private var walkProgress: String? = null
    private var walkMessage: String? = null

    /** The scope of the walkthrough the page shows, or null for the whole change. */
    private fun shownScope(): WalkScope? = state.walkSelection?.let(state.scopedWalkthroughs::get)?.scope

    /** Shows the walkthrough of the whole change for a null [key], else the scoped one stored under it. */
    private fun selectWalkthrough(key: String?) {
        if (disposed) return
        state.walkSelection = key
        walkthroughChanged()
    }

    /**
     * Shows the walkthrough scoped to [context], a picked part of [file]: what caused the changes it touches and what they lead
     * to. A pick walked before shows again; else a complete walkthrough of the whole change gives a first answer without the
     * model, and otherwise a scoped run starts.
     */
    internal fun walkthroughOf(
        file: ReviewFile,
        context: CodeContext,
    ) {
        if (disposed) return
        val title = "Walkthrough of this part"
        if (state.refreshing) return notifyWorkbench(project, title, "The diff is refreshing. Retry after refresh completes.")
        val current =
            state.snapshot.files.firstOrNull { isSameChange(it, file) }
                ?: return notifyWorkbench(project, title, "${file.path} is no longer part of this review's diff.")
        val before = context.side == SourceSide.BEFORE
        val hunks = walkScopeHunks(walkHunks(current), current.path, context.lines, before)
        if (hunks.isEmpty()) {
            return notifyWorkbench(
                project,
                title,
                "${context.label} has no changed lines. Pick a changed line, a hunk or the file's diff.",
            )
        }
        val name = current.path.substringAfterLast('/')
        val label = if (context.kind == ContextScopeKind.FILE_DIFF) context.label else "${context.label} · $name"
        val hint =
            context.lines.takeIf {
                context.kind in
                    setOf(
                        ContextScopeKind.SELECTION,
                        ContextScopeKind.LINE,
                        ContextScopeKind.SYMBOL,
                    )
            }
        val scope = WalkScope(label, hunks.map { it.id }, path = current.path, lines = hint, before = before && hint != null)
        val known = state.scopedWalkthroughs[scope.key] != null
        var derived = false
        if (!known) {
            val fromWhole =
                state.walkthrough
                    ?.takeIf { it.complete }
                    ?.scopedTo(scope)
                    ?.takeIf { walk -> walk.steps.any { it.kind != WalkStepKind.UNLINKED } }
                    ?.copy(
                        warnings =
                            listOf(
                                "Taken from the walkthrough of the whole change, up to ${scope.hops} links from the pick. " +
                                    "Rebuild for this part to trace it on its own.",
                            ),
                    )
            derived = fromWhole != null
            state.setScopedWalkthrough(state.revision, fromWhole ?: Walkthrough.pending(state.walkthroughOrPending.hunks).scopedTo(scope))
        }
        state.walkSelection = scope.key
        if (walkRunKey == scope.key && walkJob?.isActive != true) walkMessage = null
        openWalkthrough()
        if (known || derived) return
        if (walkJob?.isActive == true) {
            notifyWorkbench(project, title, "Another walkthrough is running. Walk this part from the Walkthrough page once it ends.")
            return
        }
        startWalkthrough(null, scope)
    }

    /** Shows the Walkthrough page: the latest walkthrough, or every hunk pending so the diffs can be browsed before a run. */
    fun openWalkthrough() {
        if (disposed) return
        state.show(CanvasTabKey.Walkthrough)
        renderCanvas()
        showCanvas { canvas.focusWalkthrough() }
    }

    private fun walkthroughContent(): WalkthroughContent? {
        if (!state.isShown(CanvasTabKey.Walkthrough)) return null
        val key = state.walkSelection
        val active = walkJob?.isActive == true
        val here = walkRunKey == key
        val shown = state.shownWalkthrough
        val message = walkMessage?.takeIf { here }
        val built = if (key == null) state.walkthrough != null else shown.complete || shown.steps.isNotEmpty()
        val runs =
            listOf(WalkRunChoice.WHOLE_CHANGE) +
                state.scopedWalkthroughs.values.mapNotNull { walk ->
                    walk.scope?.let { WalkRunChoice(it.key, it.label) }
                }
        return WalkthroughContent(
            shown,
            state.snapshot.files,
            running = active && here,
            progress = walkProgress?.takeIf { here },
            message = message,
            canRun = !state.refreshing && state.snapshot.files.isNotEmpty() && !(active && !here),
            built = built && message == null,
            runs = runs,
            summaries = summarySnapshot().files,
        )
    }

    /** Updates the page and tile after a run's update, without rebuilding the canvas. */
    private fun walkthroughChanged() {
        if (disposed) return
        walkthroughContent()?.let(diffCards::updateWalkthrough)
        scheduleTileRefresh()
    }

    /**
     * Builds the walkthrough of the current snapshot with an optional reviewer [focus], or returns the run in progress. The
     * workflow runs off the EDT; its snapshots land on the page as they come, unless the diff changed meanwhile. Without a
     * configured model every hunk is listed as not linked. With a [walkScope] the run is scoped to that pick and its result
     * kept under the scope's key.
     */
    internal fun startWalkthrough(
        focus: String? = null,
        walkScope: WalkScope? = null,
    ): Job? {
        walkJob?.takeIf { it.isActive }?.let { return it }
        if (disposed || state.refreshing || state.snapshot.files.isEmpty()) return null
        val snapshot = state.snapshot
        val files = snapshot.files
        val revision = state.revision
        val hunks = state.walkthroughOrPending.hunks

        fun keep(walk: Walkthrough) =
            if (walkScope ==
                null
            ) {
                state.setWalkthrough(revision, walk)
            } else {
                state.setScopedWalkthrough(revision, walk)
            }
        walkRunKey = walkScope?.key
        state.walkSelection = walkScope?.key
        walkMessage = null
        walkProgress = "Starting…"
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val run = coroutineContext[Job]

                fun current() = walkJob === run && !disposed && state.revision == revision
                try {
                    val client =
                        try {
                            Result.success(resolveCompletion(complete))
                        } catch (e: IllegalArgumentException) {
                            Result.failure(e)
                        }
                    val raw =
                        client.getOrElse { e ->
                            if (current()) {
                                walkMessage = "No assistant is configured (${e.message}). Every change is listed as not linked; " +
                                    "set up a model in Settings, then build the walkthrough."
                                keep(Walkthrough(hunks).ensureEveryHunkShown().let { walk -> walkScope?.let(walk::scopedTo) ?: walk })
                            }
                            return@launch
                        }
                    val decide = if (complete == null) configuredDecisions() else null
                    val traced =
                        tracedFileCompletion(files.map { TraceFile(it.path, patch = it.patch, before = it.before, after = it.after) }, raw)
                    val options =
                        (
                            if (complete ==
                                null
                            ) {
                                WalkOptions(contextChars = configuredContextChars(WalkOptions().contextChars))
                            } else {
                                WalkOptions()
                            }
                        ).let { if (walkScope == null) it else it.scoped() }
                    val workflow = WalkthroughWorkflow(traced, decide, projectContextTools(project), options)
                    val task = walkScope?.let { "Walking through ${it.label}" } ?: "Building diff walkthrough"
                    withBackgroundProgress(project, task, cancellable = true) {
                        withFractionProgress { report ->
                            withContext(Dispatchers.Default) {
                                workflow.run(
                                    snapshot,
                                    focus,
                                    walkScope,
                                    splitHunks = hunks,
                                    onUpdate = { walkthrough ->
                                        withContext(Dispatchers.EDT) {
                                            if (current() && keep(walkthrough)) walkthroughChanged()
                                        }
                                    },
                                    onProgress = { progress ->
                                        val text = walkProgressText(progress)
                                        report(
                                            text,
                                            when (progress.phase) {
                                                WalkPhase.WALKING ->
                                                    if (progress.total >
                                                        0
                                                    ) {
                                                        progress.handled.toDouble() / progress.total
                                                    } else {
                                                        null
                                                    }
                                                WalkPhase.DONE -> 1.0
                                                WalkPhase.TRIAGE, WalkPhase.VERIFYING -> null
                                            },
                                        )
                                        withContext(Dispatchers.EDT) {
                                            if (current()) {
                                                walkProgress = text
                                                walkthroughChanged()
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Walkthrough failed", e)
                    if (current()) walkMessage = "The walkthrough failed: ${e.message ?: e.javaClass.simpleName}"
                } finally {
                    if (current()) {
                        walkProgress = null
                        walkJob = null
                        walkthroughChanged()
                    }
                }
            }
        walkJob = job
        job.start()
        walkthroughChanged()
        return job
    }

    /** The report of a scheduled walkthrough run once it ended. */
    private fun walkthroughReply(): String {
        val walkthrough = state.walkthrough ?: return walkMessage ?: "The walkthrough did not run."
        val coverage = walkthrough.coverage()
        return buildString {
            walkMessage?.let { append(it).append("\n\n") }
            append(if (walkthrough.complete) "Built the walkthrough: " else "The walkthrough stopped early: ")
            append("${walkStoryCount(walkthrough)} steps; ${walkCoverageText(coverage)}.")
            walkthrough.warnings.forEach { append("\n- ").append(it) }
            append("\n\nOpen the Walkthrough view to follow each step from its root through what it leads to.")
        }
    }

    /**
     * Shows [files] as the Diffs wall, titled [title], and switches to it. The whole snapshot keeps following the change as it
     * refreshes; a subset keeps its paths, so files that leave the diff drop off the wall.
     */
    fun openDiffsWall(
        files: List<ReviewFile>,
        title: String,
    ) {
        if (disposed) return
        if (state.refreshing) {
            notifyWorkbench(project, "Open on Diffs wall", "The diff is refreshing. Retry after refresh completes.")
            return
        }
        val paths = files.map { it.path }.distinct()
        state.showWall(WallScope(paths.takeUnless { it == state.snapshot.files.map { file -> file.path } }, title))
        renderCanvas()
        showCanvas { canvas.focusWall() }
    }

    internal fun diffSession(): ReviewDiffSession =
        ReviewDiffSession(
            state.snapshot.files,
            ::openDiffsWall,
            reviewDestinations(),
            contextSummaryActions,
            openCanvas =
                openOnCanvas?.let { open ->
                    { file, line ->
                        if (!disposed &&
                            !state.refreshing &&
                            state.snapshot.files.any { isSameChange(it, file) }
                        ) {
                            open(file.path, line)
                        }
                    }
                },
            revealOnWall = { file, context ->
                if (!disposed && !state.refreshing) diffCards.revealWallContext(file, context)
            },
            walkScope = ::walkthroughOf,
        )

    override fun embeddedReviewContext(location: ReviewCodeLocation): ContextData {
        val data = super.embeddedReviewContext(location)
        val file = data[ContextKeys.REVIEW_FILE] ?: return data
        if (disposed || state.refreshing) return data
        val session = diffSession()
        if (session.contains(file)) {
            session.addPickerActions(data, file, location.line)
            data.put(REVIEW_CONTEXT_FILES, session.files)
            data.put(REVIEW_CONTEXT_SESSION, ::diffSession)
        }
        return data
    }

    private var wordsJob: Job? = null
    private var wordsTarget: WordCountRequest? = null

    private fun countWords() {
        val target = if (state.wordsWanted) state.wordsModel.pendingWordCount() else null
        if (target == null) {
            wordsJob?.cancel()
            wordsJob = null
            wordsTarget = null
            return
        }
        if (wordsJob?.isActive == true && wordsTarget?.let { it.files === target.files && it.scope == target.scope } == true) return
        wordsJob?.cancel()
        wordsTarget = target
        wordsJob =
            scope.launch {
                val counted =
                    withContext(Dispatchers.Default) {
                        val job = currentCoroutineContext().job
                        val scoped =
                            if (target.scope.path.isEmpty()) {
                                target.files
                            } else {
                                target.files.filter {
                                    target.scope.contains(
                                        it.path,
                                    )
                                }
                            }
                        wordChanges(scoped) { job.ensureActive() }
                    }
                if (wordsTarget?.let { it.files === target.files && it.scope == target.scope } == true) wordsTarget = null
                val matched = state.wordsModel.setWordCount(target.files, target.scope, counted)
                if (!disposed && state.wordsWanted && (matched || target.scope.path.isEmpty())) renderCanvas()
            }
    }

    private var semanticJob: Job? = null
    private var semanticCounting: List<ReviewFile>? = null
    private var movesJob: Job? = null
    private var movesFinding: List<ReviewFile>? = null
    private var trendJob: Job? = null
    private var trendRunId = 0L

    private fun loadMetricTrend(range: String) {
        val trimmed = range.trim()
        trendJob?.cancel()
        val runId = ++trendRunId
        state.setMetricTrend(MetricTrendResult.Loading(trimmed))
        renderCanvas()
        trendJob =
            scope.launch {
                val result =
                    try {
                        val repo =
                            resolveTrendRepository()
                                ?: throw com.intellij.openapi.vcs
                                    .VcsException("No Git repository found in this project.")
                        val trend =
                            loadMetricTrend(project, repo, trimmed) { done, total ->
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
                        if (e is com.intellij.openapi.diagnostic.ControlFlowException || e is VirtualMachineError) throw e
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
        state.snapshot.comparison.request.repository
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        val repositories =
            withContext(Dispatchers.IO) {
                ReviewDiffProvider.EP_NAME.extensionList
                    .flatMap { it.repositories(project) }
                    .distinctBy { it.path }
            }
        val activeFile =
            com.intellij.openapi.fileEditor.FileEditorManager
                .getInstance(project)
                .selectedFiles
                .firstOrNull()
                ?.path
        val roots =
            dev.insight.core.ProjectPaths
                .rootPathsSuspending(project)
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
                    openDirectoryDiff(snapshot.files)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e is com.intellij.openapi.diagnostic.ControlFlowException || e is VirtualMachineError) throw e
                LOG.debug("Could not open diff for trend commit ${point.shortHash}", e)
                notifyWorkbench(
                    project,
                    "Commit diff unavailable",
                    "Could not open diff for ${point.shortHash}: ${e.message ?: e.javaClass.simpleName}",
                    com.intellij.notification.NotificationType.WARNING,
                )
            }
        }
    }

    private fun countSemantic() {
        val files = state.snapshot.files
        if (!state.semanticWanted || !state.semantic.pending || semanticCounting === files) return
        semanticJob?.cancel()
        semanticCounting = files
        semanticJob =
            scope.launch {
                val result =
                    try {
                        SemanticResult.Ready(withContext(Dispatchers.Default) { countSemanticChanges(project, files) })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        if (e is com.intellij.openapi.diagnostic.ControlFlowException || e is VirtualMachineError) throw e
                        LOG.warn("Semantic change analysis failed", e)
                        SemanticResult.Failed(e.message ?: e.javaClass.simpleName)
                    }
                if (semanticCounting === files) semanticCounting = null
                if (!disposed && state.semantic.set(files, result)) renderCanvas()
            }
    }

    private fun findMoves() {
        val files = state.snapshot.files
        if (!state.movesWanted || state.foundMoves != null) {
            movesJob?.cancel()
            movesJob = null
            movesFinding = null
            return
        }
        if (movesJob?.isActive == true && movesFinding === files) return
        movesJob?.cancel()
        movesFinding = files
        movesJob =
            scope.launch {
                val found =
                    withContext(Dispatchers.Default) {
                        val job = currentCoroutineContext().job
                        codeMoves(files) { job.ensureActive() }
                    }
                if (movesFinding === files) movesFinding = null
                if (!disposed && state.setMoves(files, found) && state.movesWanted) renderCanvas()
            }
    }

    /**
     * The per-turn state of a focused chat: only the focused files, with their notes and source blocks. Their patches are
     * already pinned by [diffFocusPrompt], so none are repeated; the rest of the diff is left to the tools.
     */
    private fun focusState(
        snapshot: ReviewSnapshot,
        focus: ChatFocus,
    ): String {
        val paths = focus.files.toSet()
        return diffStateResult(
            snapshot.copy(files = snapshot.files.filter { it.path in paths }),
            selectedPaths().filter { it in paths },
            state.notes,
            0,
            0,
            state.sources.filter { it.range.path in paths },
        )
    }

    private fun updateControls() {
        updateViewTiles()
        val comparison = state.snapshot.comparison
        scopeLabel.text = diffScopeLabel(state.snapshot.files.size, comparison.summary, focus?.label)
        scopeLabel.toolTipText = diffScopeTooltip(comparison.summary, comparison.request.repository)
    }

    override fun summariesChanged(
        snapshot: ReviewSummarySnapshot,
        refreshTileStats: Boolean,
    ) {
        super.summariesChanged(snapshot, refreshTileStats)
        diffCards.updateWallSummaries(snapshot.files)
        diffCards.updateWalkthroughSummaries(snapshot.files)
    }

    override fun renderCanvas() {
        val snapshot = summarySnapshot()
        diffCards.content =
            DiffCanvasContent(
                state.diffs,
                wordPages = state.visibleWordPages.associateWith { key -> state.wordsModel.page(key.toWordView(), state.semantic.result) },
                wordFiles = state.snapshot.files,
                semantic = state.semantic.result.takeIf { state.visibleMetricPages.isNotEmpty() },
                metricPages = state.visibleMetricPages,
                metricTrend = state.metricTrend,
                defaultTrendRange = defaultTrendRange(state.snapshot.comparison),
                moves = if (state.movesWanted) state.foundMoves else null,
                movesVisible = state.movesWanted,
                wall = state.wallScope?.let { DiffsWallContent(it, state.wallFiles, snapshot.files) },
                walkthrough = walkthroughContent(),
                deepTopics = if (state.visibleDeepTopicsPages.isNotEmpty()) state.deepTopicsEvidence else null,
                deepTopicsPages = state.visibleDeepTopicsPages,
            )
        canvas.showNotes(
            CanvasState(
                state.notes,
                state.sources,
                summariesCard(snapshot),
                topicsCard(),
                grouping = groupingCard(),
                atoms = atomsCard(),
                charts = chartsCard(snapshot),
                reportViewer = reportViewerCard(),
                constructs = constructsCard(),
            ),
        )
        countWords()
        countSemantic()
        findMoves()
        canvas.highlight(selectedPaths().toSet())
        scheduleTileRefresh()
    }

    /** Snapshot tools stay scoped; current project files remain readable for supporting context. */
    internal fun chatTools(context: DiffReviewContext): List<ChatTool> = diffChatTools(context) + projectContextTools(project)

    /** Captured once per turn; subsequent calls cannot silently mix evidence from two diffs. */
    internal fun captureContext(): DiffReviewContext {
        val capturedRevision = state.revision
        val snapshot = state.snapshot
        val selected = selectedPaths().filter { path -> snapshot.files.any { it.path == path } }
        val live = this@DiffReviewWorkspace.state

        fun file(path: String) =
            snapshot.files.firstOrNull { it.path == path } ?: throw ToolInputException(
                "$path has no diff in this snapshot. Use read_file or point_to_code for current project context.",
            )
        return object : CapturedReviewContext<ReviewFile>(live, capturedRevision, { disposed }, ::handleContextChange), DiffReviewContext {
            override suspend fun pointToCode(point: SourcePoint): String {
                withContext(Dispatchers.EDT) { current() }
                val sourceFile =
                    snapshot.files.firstOrNull { it.path == point.path }
                        ?: return showProjectSource(project, sourcePoints, point, ::current)
                val source =
                    when (point.side) {
                        SourceSide.BEFORE -> sourceFile.before
                        SourceSide.AFTER -> sourceFile.after
                        else -> throw ToolInputException("side must be before or after")
                    } ?: throw ToolInputException("The ${point.side?.label} source is unavailable for ${point.path}.")
                val side = requireNotNull(point.side)
                return sourcePoints.show(point, { source }, ::current) { text ->
                    val location =
                        ReviewCodeLocation(
                            if (side == SourceSide.BEFORE) sourceFile.previousPath ?: sourceFile.path else sourceFile.path,
                            text,
                            point.line,
                            0,
                            side = side,
                            reviewFile = sourceFile,
                        )
                    embeddedReviewContext(location)
                }
            }

            override suspend fun state(
                offset: Int,
                patchBudget: Int,
            ): String =
                withContext(Dispatchers.EDT) {
                    current()
                    diffStateResult(snapshot, selected, live.notes, offset, patchBudget, live.sources)
                }

            override suspend fun read(
                paths: List<String>,
                offset: Int,
            ): String =
                withContext(Dispatchers.EDT) {
                    current()
                    val files = paths.distinct().map(::file)
                    if (offset > 0 && files.size != 1) throw ToolInputException("offset requires exactly one path")
                    if (offset > 0 && files.single().patch.length < offset) throw ToolInputException("Offset is outside this patch")
                    diffReadResult(files, offset)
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
                diffSymbols(project, snapshot, sandbox).refresh(paths)
                return readPsiThen(
                    project,
                    ::current,
                    SYMBOLS_CHANGED,
                    { diffSymbols(project, snapshot, sandbox).find(paths, query, offset) },
                ) { it }
            }

            override suspend fun addNotes(notes: List<ReviewNote>): String {
                withContext(Dispatchers.EDT) {
                    current()
                    notes.flatMap { it.paths }.forEach(::file)
                }
                diffSymbols(project, snapshot, sandbox).refresh(notes.filter { it.symbol != null }.flatMap { it.paths })
                return readPsiThen(
                    project,
                    ::current,
                    NOTES_CHANGED.takeIf { notes.any { it.symbol != null } },
                    { diffSymbols(project, snapshot, sandbox).resolve(notes) },
                ) { resolved ->
                    val added = live.addNotes(capturedRevision, resolved)
                    renderCanvas()
                    "Added ${added.size} note${if (added.size == 1) "" else "s"}." +
                        changeFlow(live.notes).summary().let { if (it.isEmpty()) "" else " $it" }
                }
            }

            override suspend fun summaries(offset: Int): String =
                withContext(Dispatchers.EDT) {
                    current()
                    changeSummariesJson(live.summaries, offset)
                }

            override suspend fun searchDiffs(search: DiffSearch): String =
                withContext(Dispatchers.EDT) {
                    current()
                    diffSearchResult(snapshot.files, search)
                }

            override suspend fun readSource(
                path: String,
                side: SourceSide,
                start: Int,
                end: Int?,
            ): String =
                withContext(Dispatchers.EDT) {
                    current()
                    diffSourceResult(file(path), side, start, end)
                }
        }
    }

    override fun clearSnapshot() = state.update(ReviewSnapshot(emptyList(), emptyList()))

    override fun dispose() {
        trendJob?.cancel()
        fullFileSnapshots.clear()
        super.dispose()
    }

    internal companion object {
        // Small diffs arrive with the question, so an answer often needs no read calls at all.
        const val ALL_CHANGES = "All changes"
    }
}

/** Converts diff [ReviewFile]s to [CodeFile]s using each file's full source text for Deep topics. */
internal fun diffDeepTopicsFiles(files: List<ReviewFile>): List<CodeFile> =
    files.mapNotNull { file ->
        file.fullFileText?.let { text -> CodeFile(file.path, file.absolutePath, text) }
    }

/** What a Walkthrough chat turn reads on the EDT before its prompt is formatted off it; [view] only for the canvas's chat. */
private data class WalkChatCapture(
    val files: List<ReviewFile>,
    val walk: Walkthrough,
    val comparison: String,
    val view: WalkCanvasView?,
)

/** [diffDeepTopicsFiles] with the reviewed file of each, and whether all of them are the current checkout. */
internal fun diffDeepTopicsEvidence(files: List<ReviewFile>): DiffDeepTopicsEvidence {
    val sources = files.filter { it.fullFileText != null }
    return DiffDeepTopicsEvidence(
        diffDeepTopicsFiles(sources),
        sources.associateBy { it.path },
        workingTree = files.all { it.workingTree },
    )
}
