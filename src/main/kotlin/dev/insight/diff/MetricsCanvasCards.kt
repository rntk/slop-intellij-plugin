package dev.insight.diff

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.agent.SourceSide
import dev.insight.context.ContextPick
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionLimits
import dev.insight.model.ReviewFile
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewedFiles
import dev.insight.review.WordScope
import dev.insight.review.ui.PillButton
import dev.insight.review.ui.PillCheckBox
import dev.insight.review.ui.PillComboBox
import dev.insight.review.ui.pillToolbarRow
import dev.insight.settings.configuredDecisionLimits
import dev.insight.settings.configuredDecisions
import dev.insight.settings.configuredPrompts
import dev.insight.ui.FirstSizeSplitter
import dev.insight.ui.installContextKeys
import dev.insight.ui.labelListCellRenderer
import dev.insight.ui.uiCoroutineScope
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants

private val LOG = logger<MetricsCanvasCards>()

/** Navigation, removal and in-place refresh supplied by the canvas hosting the metric cards. */
internal data class MetricsCanvasActions(
    val open: (String) -> Unit,
    val openDirectoryDiff: ((List<ReviewFile>) -> Unit)? = null,
    val openOnWall: (List<ReviewFile>) -> Unit = {},
    /** Shows the moves Document page at a block of the source file, or at the file's moves when null. */
    val openMovesDocument: (source: String, block: MovedBlock?) -> Unit = { _, _ -> },
    val removePage: (CanvasTabKey) -> Unit = {},
    val chooseWordScope: (WordScope) -> Unit = {},
    val loadMetricTrend: (String) -> Unit = {},
    val openTrendCommit: ((MetricTrendPoint) -> Unit)? = null,
    val refresh: (CanvasTabKey) -> Unit,
    /** The Decisions API that verifies moved code, or null when it is not configured. */
    val decisions: suspend () -> DecisionFn? = { configuredDecisions() },
    val decisionLimits: () -> DecisionLimits = { configuredDecisionLimits() },
)

/** Word changes, diff overview, constructs, semantic metrics and moved code, including their cached charts and view choices. */
internal class MetricsCanvasCards(
    private val actions: MetricsCanvasActions,
    private val project: Project? = null,
    /** The review's session, so Context pickers offer its wall, canvas, walkthrough and Git actions; null outside a review. */
    private val diffSession: (() -> ReviewDiffSession?)? = null,
    /** Supplies viewed-file marks for filtering moves; null hides the unviewed switcher. */
    private val reviewed: () -> ReviewedFiles? = { null },
    /** Marks files as viewed or not in every view of the review, which ends in [syncReviewed]. */
    private val setViewed: ((List<String>, Boolean) -> Unit)? = null,
) {
    private var wordFiles = emptyList<ReviewFile>()

    /** The scope the words page counts, which the overview's line counts and the word balance stand for in the Context picker. */
    private var wordScope = WordScope("", true, 0)
    private var semantic: SemanticResult? = null

    /** Placing the words is slow, so the chart is kept across rebuilds while its counts are the same. */
    private var wordChart: WordChangeChart? = null
    private var diffOverviewChart: DiffOverviewChart? = null

    /** The plotted complexity metric, kept across rebuilds. */
    private var semanticMetric = Metric.CYCLOMATIC
    private var semanticChart: SemanticComplexityChart? = null
    private val trend =
        MetricTrendPanel(
            loadTrend = { actions.loadMetricTrend(it) },
            openCommit = actions.openTrendCommit,
            refresh = { actions.refresh(CanvasTabKey.MetricPage.TREND) },
        )
    private var metricTrend: MetricTrendResult = MetricTrendResult.Idle
    private var defaultTrendRange: String = DEFAULT_TREND_RANGE
    private var constructChart: WordChangeChart? = null

    /** The file whose incoming and outgoing moves the chart shows, or null for all files. */
    var moveFocus: String? = null

    /** Whether the moved-code chart hides moves involving files marked as viewed. */
    private var moveOnlyUnviewed: Boolean = false

    /** The move whose diffs sit beside the chart, and their viewers, kept across rebuilds while the moves are the same. */
    private var moveSelection: MoveSelection? = null
    private var moveDetail: Pair<CodeMoves, CodeMoveDetail>? = null

    /** The chart's width in pixels as dragged with the divider beside it, kept across rebuilds; null until then. */
    private var moveChartWidth: Int? = null

    /** The Decisions API's checks of the moves of [checkedMoves], kept across rebuilds and selections until the moves change. */
    private val moveChecks = MoveChecks()
    private var checkedMoves: CodeMoves? = null
    private val moveScope = lazy { uiCoroutineScope(project) }
    private val moveJobs = mutableMapOf<MoveSelection, Job>()

    /** Shows changed viewed marks in the chart page as last built. */
    private var updateChartMarks: (() -> Unit)? = null

    /** Limits how many moves are verified at once, as the document asks about all moves of a file. */
    private val moveSlots = Semaphore(4)

    fun update(
        files: List<ReviewFile>,
        semantic: SemanticResult?,
        moves: CodeMoves?,
        metricTrend: MetricTrendResult = MetricTrendResult.Idle,
        defaultTrendRange: String = DEFAULT_TREND_RANGE,
    ) {
        wordFiles = files
        this.semantic = semantic
        this.metricTrend = metricTrend
        this.defaultTrendRange = defaultTrendRange
        if (moveDetail?.first !== moves) releaseMoveDetail()
        if (checkedMoves !== moves) {
            moveJobs.values.forEach { it.cancel() }
            moveJobs.clear()
            moveChecks.clear()
            checkedMoves = moves
        }
    }

    /**
     * Words of the removed and added lines, counted from the snapshot, or the source constructs counted on both sides
     * of the files; a word or construct opens the diffs of its files.
     */
    fun wordsCard(page: DiffWordsPage): JPanel {
        val overview = page.view == DiffWordView.OVERVIEW
        val constructView = page.view == DiffWordView.CONSTRUCTS
        val width = scaled(WORDS_WIDTH)
        val chartWidth = width - scaled(2 * PADDING + 4)
        val words = page.words
        val constructWords = page.constructWords
        wordScope = page.scope
        val header =
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(8, 12, 8, 8))
                add(
                    JLabel(
                        when {
                            constructView -> "Constructs · ${constructWords?.words?.size ?: 0} source constructs added or removed"
                            overview ->
                                "Diff overview · Deleted and added lines, and word balance" +
                                    if (page.updating) " · updating…" else ""
                            words == null -> "Word changes · Counting…"
                            else ->
                                "Word changes · ${words.words.size} most frequent words of the changed lines" +
                                    if (page.updating) " · updating…" else ""
                        },
                    ).apply {
                        font = scaledFont(JBFont.small())
                        foreground = UIUtil.getContextHelpForeground()
                        toolTipText =
                            if (constructView) {
                                "Source constructs (if, loop, return, literals, TODOs…) counted on both sides of the changed files. " +
                                    "A construct's position compares how often declarations lost and gained it, its size how much it changed. Click one to open its files' diffs."
                            } else {
                                "Counted from the removed and added lines of the snapshot; context lines are not counted. " +
                                    (
                                        if (overview) {
                                            "Compact word lists fill opposite corners, longest first. The middle chart compares deleted and added line counts, including blank lines. "
                                        } else {
                                            "A word's position compares its share of removed and added words, its size how often it occurs. "
                                        }
                                    ) +
                                    "Click a word to open its files' diffs."
                            }
                    },
                    BorderLayout.CENTER,
                )
                add(
                    pillToolbarRow(
                        listOf(wordScopeButton(page.scope, page.scopes)),
                        listOf(
                            InplaceButton(
                                IconButton(
                                    "Remove ${page.view.label.lowercase()}",
                                    AllIcons.Actions.Close,
                                    AllIcons.Actions.CloseHovered,
                                ),
                            ) { actions.removePage(page.view.toTabKey()) }
                                .apply { cursor = Cursor.getDefaultCursor() },
                        ),
                    ),
                    BorderLayout.WEST,
                )
            }
        val body =
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.empty(10, PADDING, 12, PADDING)
                add(
                    when {
                        constructView -> constructBody(page.constructs, constructWords, chartWidth)
                        words == null -> metricNote("Counting…").apply { name = "words-counting" }
                        words.words.isEmpty() && !overview ->
                            JLabel("No words in the changed lines.").apply {
                                foreground =
                                    UIUtil.getContextHelpForeground()
                            }
                        overview ->
                            diffOverviewChart?.takeIf { it.changes === words }
                                ?: DiffOverviewChart(
                                    words,
                                    chartWidth,
                                    scaled(WORDS_HEIGHT),
                                    onContext = contextRequest(::overviewContext),
                                    open = ::openWordDiff,
                                ).also { diffOverviewChart = it }
                        else ->
                            wordChart?.takeIf { it.changes === words }
                                ?: WordChangeChart(
                                    words,
                                    chartWidth,
                                    scaled(WORDS_HEIGHT),
                                    onContext = contextRequest(::wordContext),
                                    open = ::openWordDiff,
                                ).also { wordChart = it }
                    },
                    BorderLayout.CENTER,
                )
                if (overview && words != null && words.balance.total > 0) {
                    add(
                        JPanel(BorderLayout()).apply {
                            isOpaque = false
                            border = JBUI.Borders.emptyTop(8)
                            add(WordBalanceChart(words.balance, chartWidth, contextRequest(::scopeRequest)), BorderLayout.CENTER)
                        },
                        BorderLayout.SOUTH,
                    )
                }
            }
        return JPanel(BorderLayout()).apply {
            background = UIUtil.getListBackground()
            border = metricCardBorder()
            add(header, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
        }
    }

    private fun constructBody(
        result: SemanticResult?,
        constructWords: WordChanges?,
        width: Int,
    ): JComponent =
        when (result) {
            null, SemanticResult.Counting -> metricNote("Counting…").apply { name = "semantic-counting" }
            is SemanticResult.Failed ->
                metricNote("Could not count constructs: ${result.message}").apply {
                    name = "semantic-error"
                    foreground = JBColor.RED
                }
            is SemanticResult.Ready ->
                if (constructWords == null || constructWords.words.isEmpty()) {
                    metricNote("No construct was added or removed.")
                } else {
                    constructChart?.takeIf { it.changes === constructWords }
                        ?: WordChangeChart(
                            constructWords,
                            width,
                            scaled(WORDS_HEIGHT),
                            onContext = contextRequest(::wordContext),
                            open = ::openWordDiff,
                        ).also { constructChart = it }
                }
        }

    /**
     * Semantic metrics counted from both sides of the changed files, as a delta table, a scatter of function complexity,
     * or a commit-range trend chart. The plotted metrics survive rebuilds.
     */
    fun semanticCard(
        page: CanvasTabKey.MetricPage,
        result: SemanticResult,
    ): JPanel {
        val changes = (result as? SemanticResult.Ready)?.changes
        val width = scaled(WORDS_WIDTH) - scaled(2 * METRIC_CARD_PADDING + 4)
        val height = scaled(WORDS_HEIGHT)
        val selector: JComponent?
        val body: JComponent
        when (page) {
            CanvasTabKey.MetricPage.METRICS -> {
                selector = null
                body = semanticBody(result, SEMANTIC_FAILURE) { metricsTable(it, width, height) }
            }
            CanvasTabKey.MetricPage.COMPLEXITY -> {
                selector =
                    changes?.let {
                        metricCombo(COMPLEXITY_METRICS, "semantic-metric", "The metric plotted for each function", semanticMetric) {
                            semanticMetric = it
                            actions.refresh(page)
                        }
                    }
                body = semanticBody(result, SEMANTIC_FAILURE) { complexityChart(it, width, height) }
            }
            CanvasTabKey.MetricPage.TREND -> {
                selector = trend.metricSelector()
                body = trend.body(metricTrend, defaultTrendRange, width, height)
            }
        }
        val skipped = if (page == CanvasTabKey.MetricPage.TREND) trend.skippedLabel(metricTrend) else semanticSkippedLabel(changes)
        return metricCard(page, selector, skipped, body) { actions.removePage(page) }
    }

    private fun metricsTable(
        changes: SemanticChanges,
        width: Int,
        height: Int,
    ): JComponent {
        val table = SemanticMetricsTable(changes, width, onContext = contextRequest(::metricContext), open = ::openMetricDiff)
        return if (table.rows().isEmpty()) metricNote("No metric differs.") else metricScrollBody(table, width, height)
    }

    private fun complexityChart(
        changes: SemanticChanges,
        width: Int,
        height: Int,
    ): JComponent {
        val chart =
            semanticChart?.takeIf { it.changes === changes && it.metric == semanticMetric }
                ?: SemanticComplexityChart(
                    changes,
                    semanticMetric,
                    width,
                    height,
                    onContext = contextRequest(::declarationContext),
                    open = ::openDeclarationDiff,
                ).also { semanticChart = it }
        return if (chart.hasFunctions()) chart else metricNote("No functions in the changed files.")
    }

    /** The comparison's moves as last shown in the Document page, unfiltered; its Context requests read them. */
    private var documentMoves: CodeMoves? = null

    /** One view for the review session, so the reader's place survives canvas rebuilds and closing the page. */
    private val movesDocument =
        lazy {
            MovesDocumentView(
                project,
                MovesDocumentState(),
                MovesDocumentActions(
                    open = { actions.open(it) },
                    context =
                        contextRequest { context, at, picker ->
                            documentMoves?.let { moveContext(it, context, at, picker) }
                        },
                    isViewed = { reviewed()?.let { it::isReviewed } },
                    setViewed = setViewed,
                    onlyUnviewed = { moveOnlyUnviewed },
                    setOnlyUnviewed = ::setMoveOnlyUnviewed,
                    checks = moveChecks,
                    verify = ::verifyDocumentMoves,
                    close = { actions.removePage(CanvasTabKey.MovePage.DOCUMENT) },
                ),
            )
        }

    /** Verifies the moves between whole files, like the chart does, so either view shows the other's verdicts. */
    private fun verifyDocumentMoves(selections: List<MoveSelection>) {
        val blocks = documentMoves?.blocks.orEmpty().groupBy { it.selection }
        for (selection in selections) {
            val source = wordFiles.firstOrNull { it.path == selection.source }
            val target = wordFiles.firstOrNull { it.path == selection.target }
            if (source == null || target == null) {
                moveChecks[selection] = MoveCheck.Failed(InsightBundle.message("diff.moves.document.missing"))
            } else {
                verifyMove(selection, source, target, blocks[selection] ?: continue)
            }
        }
    }

    fun movesDocumentCard(moves: CodeMoves?): JPanel {
        documentMoves = moves
        return movesDocument.value.also { it.show(wordFiles, moves) }
    }

    fun focusMovesDocument(path: String?) = movesDocument.value.focusFile(path)

    fun focusMovesDocument(block: MovedBlock) = movesDocument.value.focusMove(block)

    fun releaseMovesDocument() {
        documentMoves = null
        if (movesDocument.isInitialized()) movesDocument.value.release()
    }

    /**
     * Code removed from one file and added to another, optionally limited to moves involving one file.
     * Beside the chart, the diffs of the chosen move show the code where it left and where it arrived.
     */
    fun movesCard(moves: CodeMoves?): JPanel {
        val width = scaled(MOVES_WIDTH)
        val reviewedFiles = reviewed()
        val onlyUnviewed = moveOnlyUnviewed && reviewedFiles != null
        val focus = moveFocus
        val marks = viewedMarks()
        updateChartMarks = null
        val availableMoves = if (moves != null && onlyUnviewed) moves.withoutViewed(reviewedFiles::isReviewed) else moves
        val visibleMoves = if (focus == null) availableMoves else availableMoves?.involving(focus)
        val focusPaths =
            (availableMoves?.sources.orEmpty().map { it.path } + availableMoves?.destinations.orEmpty() + listOfNotNull(focus))
                .toSortedSet()
        val shownPaths = visibleMoves?.let { moves -> moves.sources.map { it.path } + moves.destinations }.orEmpty().toSet()
        val markable = wordFiles.map { it.path }.filter { it in shownPaths }
        val markAll = marks?.takeIf { markable.isNotEmpty() }?.let { markAllMovesButton(it, markable) }
        val header =
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(8, 12, 8, 8))
                add(
                    JLabel(
                        when {
                            moves == null || moves.sources.isEmpty() -> "Moved code"
                            visibleMoves == null || visibleMoves.sources.isEmpty() -> "Moved code · unviewed only"
                            else ->
                                "Moved code · ${filesText(visibleMoves.sources.size)} moved " +
                                    "${visibleMoves.blocks.sumOf { it.lines }} lines to ${filesText(visibleMoves.destinations.size)}" +
                                    if (onlyUnviewed) " · unviewed only" else ""
                        },
                    ).apply {
                        font = scaledFont(JBFont.small())
                        foreground = UIUtil.getContextHelpForeground()
                        toolTipText = "Runs of lines removed from one file and added to another, compared without indentation. Blank, " +
                            "brace-only and import lines are not counted. Percentages are shares of each file's lines before the change. " +
                            "Click a line or a destination to compare the moved code in both files beside the chart."
                    },
                    BorderLayout.CENTER,
                )
                add(
                    JPanel(FlowLayout(FlowLayout.LEFT, scaled(4), 0)).apply {
                        isOpaque = false
                        if (focusPaths.isNotEmpty()) {
                            add(
                                PillComboBox(
                                    listOf<String?>(null) + focusPaths,
                                    name = "move-focus",
                                    prefix = InsightBundle.message("diff.moves.fileFilter"),
                                ).apply {
                                    font = scaledFont(JBFont.small())
                                    renderer = labelListCellRenderer<String?>("All files") { it }
                                    toolTipText = InsightBundle.message("diff.moves.fileFilter.tooltip")
                                    selectedItem = focus
                                    addActionListener { chooseMoveFocus(selectedItem as String?) }
                                },
                            )
                        }
                        if (moves != null && moves.sources.isNotEmpty() && reviewedFiles != null) {
                            add(
                                PillCheckBox(
                                    "Show only unviewed",
                                    "move-only-unviewed",
                                    "Hide moves involving files already marked as viewed",
                                    moveOnlyUnviewed,
                                ).apply {
                                    font = scaledFont(JBFont.small())
                                    addActionListener { setMoveOnlyUnviewed(isSelected) }
                                },
                            )
                        }
                        markAll?.let { add(it) }
                        add(
                            InplaceButton(
                                IconButton("Remove moved code", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered),
                            ) { actions.removePage(CanvasTabKey.MovePage.CHART) }
                                .apply { cursor = Cursor.getDefaultCursor() },
                        )
                    },
                    BorderLayout.WEST,
                )
            }
        val body =
            JPanel(BorderLayout(scaled(PADDING), 0)).apply {
                isOpaque = false
                border = JBUI.Borders.empty(10, PADDING, 12, PADDING)
                if (moves == null) {
                    add(metricNote("Finding moved code…").apply { name = "moves-loading" }, BorderLayout.CENTER)
                    return@apply
                }
                if (visibleMoves == null || visibleMoves.sources.isEmpty()) {
                    releaseMoveDetail()
                    val unfiltered = if (focus == null) moves else moves.involving(focus)
                    val emptyUnviewed = onlyUnviewed && unfiltered.sources.isNotEmpty()
                    add(
                        JLabel(
                            when {
                                focus != null && emptyUnviewed -> InsightBundle.message("diff.moves.empty.fileUnviewed", focus)
                                focus != null -> InsightBundle.message("diff.moves.empty.file", focus)
                                emptyUnviewed -> "No unviewed moved code."
                                else -> "No code was moved between the changed files."
                            },
                        ).apply {
                            if (emptyUnviewed) name = "moves-empty-unviewed"
                            foreground = UIUtil.getContextHelpForeground()
                        },
                        BorderLayout.CENTER,
                    )
                    return@apply
                }
                // The fan shows where code went. Use the two-column chart when the file also received code.
                val fanFocus = focus?.takeUnless { it in visibleMoves.destinations }
                val chartWidth = moveChartWidth ?: scaled(MOVES_CHART_WIDTH)
                val height = scaled(MOVES_HEIGHT)
                val slot =
                    JPanel(BorderLayout()).apply {
                        isOpaque = false
                        name = "move-detail"
                        minimumSize = Dimension(scaled(MOVES_MIN_DETAIL_WIDTH), 0)
                    }
                lateinit var chart: CodeMoveChart

                fun show(selection: MoveSelection) {
                    moveSelection = selection
                    chart.selected = selection
                    slot.removeAll()
                    slot.add(moveDetail(moves, selection), BorderLayout.CENTER)
                    slot.revalidate()
                    slot.repaint()
                }

                // Clicking the move already shown brings its diffs back to it; a rebuild leaves them where they were scrolled.
                fun choose(selection: MoveSelection) {
                    show(selection)
                    moveDetail?.second?.reveal()
                }
                chart =
                    CodeMoveChart(
                        visibleMoves,
                        fanFocus,
                        chartWidth,
                        ::choose,
                        ::chooseMoveFocus,
                        contextRequest { context, at, picker -> moveContext(visibleMoves, context, at, picker) },
                        marks,
                    )
                updateChartMarks = {
                    chart.repaint()
                    markAll?.let { showMarkAll(it, marks, markable) }
                    moveDetail?.second?.viewedChanged()
                }
                add(
                    FirstSizeSplitter(
                        metricScrollBody(chart, chartWidth, height).apply { minimumSize = Dimension(scaled(MOVES_MIN_CHART_WIDTH), 0) },
                        slot,
                        chartWidth,
                        onFirstSizeChanged = {
                            moveChartWidth = it
                            chart.chartWidth = it
                        },
                    ).apply {
                        name = "move-split"
                        dividerWidth = scaled(PADDING)
                        // The card keeps its size wherever the divider is.
                        preferredSize = Dimension(width - scaled(2 * PADDING + 4), height)
                    },
                    BorderLayout.CENTER,
                )
                show(validSelection(visibleMoves, allowSourceOnly = focus == null || fanFocus != null))
            }
        return JPanel(BorderLayout()).apply {
            background = UIUtil.getListBackground()
            border = metricCardBorder()
            add(header, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
        }
    }

    private fun viewedMarks(): ViewedMarks? = reviewed()?.let { files -> setViewed?.let { ViewedMarks(files::isReviewed, it) } }

    /** `Mark all viewed` for the files in the chart, or `Mark all unviewed` once they all are. */
    private fun markAllMovesButton(
        marks: ViewedMarks,
        paths: List<String>,
    ): PillButton =
        PillButton("", "move-mark-all") { marks.toggleAll(paths) }.apply {
            font = scaledFont(JBFont.small())
            showMarkAll(this, marks, paths)
        }

    private fun showMarkAll(
        button: PillButton,
        marks: ViewedMarks,
        paths: List<String>,
    ) {
        val all = marks.allViewed(paths)
        button.text = InsightBundle.message(if (all) "diff.moves.document.unmark.all" else "diff.moves.document.mark.all")
        button.toolTipText = InsightBundle.message(if (all) "diff.moves.chart.unmark.all.tooltip" else "diff.moves.chart.mark.all.tooltip")
    }

    /** The kept selection while it is still shown, otherwise the largest move of the first source. */
    private fun validSelection(
        moves: CodeMoves,
        allowSourceOnly: Boolean,
    ): MoveSelection {
        val kept =
            moveSelection?.takeIf { selection ->
                moves.sources.any { file ->
                    file.path == selection.source &&
                        (if (selection.target == null) allowSourceOnly else file.targets.any { it.path == selection.target })
                }
            }
        if (kept != null) return kept
        val file = moves.sources.first()
        return MoveSelection(file.path, file.targets.firstOrNull()?.path)
    }

    /** The diffs of [selection], reusing the open viewers when it is already shown. */
    private fun moveDetail(
        moves: CodeMoves,
        selection: MoveSelection,
    ): JComponent {
        moveDetail?.takeIf { it.first === moves && it.second.selection == selection }?.let { (_, detail) ->
            detail.viewedChanged()
            return detail
        }
        releaseMoveDetail()
        val source =
            wordFiles.firstOrNull { it.path == selection.source }
                ?: return JLabel("${selection.source} is not in this diff.").apply { foreground = UIUtil.getContextHelpForeground() }
        val target = selection.target?.let { path -> wordFiles.firstOrNull { it.path == path } }
        val blocks = if (target == null) emptyList() else moves.blocks.filter { it.from == source.path && it.to == target.path }
        return CodeMoveDetail(
            project,
            selection,
            source,
            target,
            blocks,
            moves.sources.firstOrNull { it.path == source.path }?.let {
                when (selection.part) {
                    SourcePart.STAYED -> it.firstStayed
                    SourcePart.REMOVED -> it.firstRemoved
                    null -> null
                }
            },
            { paths -> openPaths(paths.toSet()) },
            actions.openOnWall,
            actions.openMovesDocument,
            diffSession,
            moveChecks,
            target?.takeIf { blocks.isNotEmpty() }?.let { { verifyMove(selection, source, it, blocks) } },
            viewedMarks(),
        ).also { moveDetail = moves to it }
    }

    /** Drops what the chart page holds on to once it is closed. */
    fun releaseMovesChart() {
        updateChartMarks = null
        releaseMoveDetail()
    }

    private fun releaseMoveDetail() {
        moveDetail?.second?.let(Disposer::dispose)
        moveDetail = null
    }

    /**
     * Asks the Decisions API whether the blocks of [selection] are really moved code. The answer lands in [moveChecks] even when
     * another move is shown by then, and is dropped when the moves change first.
     */
    private fun verifyMove(
        selection: MoveSelection,
        source: ReviewFile,
        target: ReviewFile,
        blocks: List<MovedBlock>,
    ) {
        if (moveJobs[selection]?.isActive == true) return
        moveChecks[selection] = MoveCheck.Checking
        lateinit var job: Job

        fun current() = moveJobs[selection] === job

        fun finish(check: MoveCheck?) {
            if (!current()) return
            moveJobs.remove(selection)
            moveChecks[selection] = check
        }
        job =
            moveScope.value.launch(start = CoroutineStart.LAZY) {
                try {
                    val decide = actions.decisions()
                    val check =
                        if (decide == null) {
                            MoveCheck.Failed("The Decisions API is not configured. Set it up in Insight Chat settings.")
                        } else {
                            withContext(Dispatchers.Default) {
                                moveSlots.withPermit {
                                    CodeMoveVerifier(decide, actions.decisionLimits(), configuredPrompts()).verify(source, target, blocks)
                                }
                            }
                        }
                    withContext(Dispatchers.EDT) { finish(check) }
                } catch (e: CancellationException) {
                    withContext(NonCancellable + Dispatchers.EDT) { finish(null) }
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Verifying a code move failed", e)
                    withContext(Dispatchers.EDT) { finish(MoveCheck.Failed(e.message ?: e.javaClass.simpleName)) }
                }
            }
        moveJobs[selection] = job
        job.start()
    }

    fun dispose() {
        releaseMovesChart()
        moveJobs.clear()
        if (movesDocument.isInitialized()) Disposer.dispose(movesDocument.value)
        if (moveScope.isInitialized()) moveScope.value.cancel()
    }

    fun chooseMoveFocus(path: String?) {
        if (path == moveFocus) return
        moveFocus = path
        actions.refresh(CanvasTabKey.MovePage.CHART)
    }

    fun setMoveOnlyUnviewed(onlyUnviewed: Boolean) {
        if (moveOnlyUnviewed == onlyUnviewed) return
        moveOnlyUnviewed = onlyUnviewed
        refreshMovePages()
    }

    fun syncReviewed() {
        if (moveOnlyUnviewed) refreshMovePages()
        updateChartMarks?.invoke()
        if (movesDocument.isInitialized()) movesDocument.value.viewedChanged()
    }

    /** Refreshes every move page; the host builds no card for a page that is not shown. */
    private fun refreshMovePages() = CanvasTabKey.MovePage.entries.forEach(actions.refresh)

    private fun openMetricDiff(metric: Metric) {
        val changes = (semantic as? SemanticResult.Ready)?.changes ?: return
        openPaths(changes.filesChanging(metric).map { it.path }.toSet())
    }

    private fun openDeclarationDiff(declaration: DeclarationMetrics) {
        actions.open(declaration.path)
    }

    private fun openWordDiff(word: WordChange) {
        openPaths(word.paths)
    }

    private fun openPaths(paths: Set<String>) {
        val files = wordFiles.filter { it.path in paths }
        val directory = actions.openDirectoryDiff
        when {
            files.size == 1 || (directory == null && files.isNotEmpty()) -> actions.open(files.first().path)
            directory != null && files.isNotEmpty() -> directory(files)
        }
    }

    /** [handler] as a chart's Context request, or null without a project to open the picker in. */
    private fun <T> contextRequest(handler: ContextRequest<T>): ContextRequest<T>? = handler.takeIf { project != null }

    /**
     * Builds a pick off the EDT and shows it as a menu with "Context…" (or the picker itself when [picker]) at [at]. The review's
     * session is read now, on the EDT, as the Walkthrough and wall pages do.
     */
    private fun requestContext(
        at: RelativePoint,
        picker: Boolean,
        build: (Project, ReviewDiffSession?) -> ContextPick?,
    ) {
        val project = project ?: return
        val session = diffSession?.invoke()
        showContextRequest(project, at, picker) {
            build(project, session)?.also { pick -> diffSession?.let { pick.data.put(REVIEW_CONTEXT_SESSION, it) } }
        }
    }

    private fun wordContext(
        word: WordChange,
        at: RelativePoint,
        picker: Boolean,
    ) {
        val files = wordFiles.filter { it.path in word.paths }
        requestContext(at, picker) { project, session -> wordContextPick(project, word, files, session) }
    }

    /** A word list entry of the overview is its word; the line-count chart (no word) is the scope's whole change. */
    private fun overviewContext(
        word: WordChange?,
        at: RelativePoint,
        picker: Boolean,
    ) {
        if (word != null) wordContext(word, at, picker) else scopeContext(wordScope, at, picker)
    }

    private fun scopeRequest(
        unit: Unit,
        at: RelativePoint,
        picker: Boolean,
    ) = scopeContext(wordScope, at, picker)

    private fun scopeContext(
        scope: WordScope,
        at: RelativePoint,
        picker: Boolean,
    ) {
        val files = wordFiles.filter { scope.contains(it.path) }
        requestContext(at, picker) { project, session -> scopeContextPick(project, scope, files, session) }
    }

    private fun metricContext(
        metric: Metric,
        at: RelativePoint,
        picker: Boolean,
    ) {
        val changes = (semantic as? SemanticResult.Ready)?.changes ?: return
        val paths = changes.filesChanging(metric).map { it.path }.toSet()
        val files = wordFiles.filter { it.path in paths }
        requestContext(at, picker) { project, session -> metricFilesPick(project, files, session, "Files changing ${metric.label}") }
    }

    /** The function at its line: after the change, or before it for a removed function. */
    private fun declarationContext(
        declaration: DeclarationMetrics,
        at: RelativePoint,
        picker: Boolean,
    ) {
        val file = wordFiles.firstOrNull { it.path == declaration.path } ?: return
        val side = if (declaration.after == null) SourceSide.BEFORE else SourceSide.AFTER
        requestContext(at, picker) { project, session ->
            metricFilesPick(project, listOf(file), session) { FileLocation(side, declaration.line) }
        }
    }

    private fun moveContext(
        moves: CodeMoves,
        context: MoveContext,
        at: RelativePoint,
        picker: Boolean,
    ) {
        when (context) {
            is MoveContext.File -> {
                val file = wordFiles.firstOrNull { it.path == context.path } ?: return
                requestContext(at, picker) { project, session -> metricFilesPick(project, listOf(file), session) }
            }
            is MoveContext.Move -> {
                val selection = context.selection
                val source = wordFiles.firstOrNull { it.path == selection.source } ?: return
                val target = selection.target?.let { path -> wordFiles.firstOrNull { it.path == path } }
                val block = contextBlock(moves, context)
                requestContext(at, picker) { project, session -> movePick(project, source, target, block, session) }
            }
        }
    }

    /** Limits the chart to one changed file or directory, chosen from a list that typing filters. */
    private fun wordScopeButton(
        scope: WordScope,
        scopes: List<WordScope>,
    ): JButton =
        PillButton(
            scope.toString(),
            "word-scope",
            "Count the words of one changed file or directory · type in the list to filter it",
            AllIcons.General.ArrowDown,
        ).apply {
            font = scaledFont(JBFont.small())
            horizontalTextPosition = SwingConstants.LEADING
            if (project != null) {
                onContextClick({ Unit }, { _, at, picker -> scopeContext(scope, at, picker) })
                installContextKeys(
                    this,
                    showMenu = { at -> scopeContext(scope, at, false) },
                    showPicker = { at -> scopeContext(scope, at, true) },
                )
            }
            addActionListener {
                JBPopupFactory
                    .getInstance()
                    .createPopupChooserBuilder(scopes)
                    .setTitle("Word Changes Scope")
                    .setNamerForFiltering { it.filterName }
                    .setSelectedValue(scope, true)
                    .setMovable(true)
                    .setResizable(true)
                    .setItemChosenCallback(actions.chooseWordScope)
                    .createPopup()
                    .showUnderneathOf(this)
            }
        }

    private fun scaled(value: Int) = zoomScaled(value, 1.0)

    private fun scaledFont(font: java.awt.Font) = font.zoomed(1.0)

    private companion object {
        const val PADDING = METRIC_CARD_PADDING
        const val SEMANTIC_FAILURE = "Could not count semantic changes"
        const val WORDS_WIDTH = 1100
        const val WORDS_HEIGHT = 640
        const val MOVES_WIDTH = 1500
        const val MOVES_CHART_WIDTH = 560
        const val MOVES_MIN_CHART_WIDTH = 200
        const val MOVES_MIN_DETAIL_WIDTH = 360
        const val MOVES_HEIGHT = 760
    }
}

/** The block a Context request on a move is about: the one pointed at, else the largest between its files. */
internal fun contextBlock(
    moves: CodeMoves,
    context: MoveContext.Move,
): MovedBlock? =
    context.block
        ?: context.selection.let { selection ->
            largestBlock(moves.blocks.filter { it.from == selection.source && it.to == selection.target })
        }
