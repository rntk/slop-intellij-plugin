package dev.insight.diff

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.context.ContextPick
import dev.insight.context.installContextKeys
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionLimits
import dev.insight.decisions.configuredDecisionLimits
import dev.insight.decisions.configuredDecisions
import dev.insight.review.CanvasTabKey
import dev.insight.review.WordScope
import dev.insight.review.ui.PillButton
import dev.insight.review.ui.PillComboBox
import dev.insight.review.ui.pillToolbarRow
import dev.insight.ui.FirstSizeSplitter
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
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.JTextComponent

private val LOG = logger<MetricsCanvasCards>()

/** Navigation, removal and in-place refresh supplied by the canvas hosting the metric cards. */
internal data class MetricsCanvasActions(
    val open: (String) -> Unit,
    val openDirectoryDiff: ((List<ReviewFile>) -> Unit)? = null,
    val openOnWall: (List<ReviewFile>) -> Unit = {},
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
    private var trendMetric = Metric.CYCLOMATIC
    private var trendRangeDraft: String? = null
    private var trendChart: MetricTrendChart? = null
    private var metricTrend: MetricTrendResult = MetricTrendResult.Idle
    private var defaultTrendRange: String = "HEAD~10..HEAD"
    private var constructChart: WordChangeChart? = null

    /** The source file the moved-code chart shows alone, or null for all of them; kept while it still has moves. */
    private var moveFocus: String? = null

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

    fun update(
        files: List<ReviewFile>,
        semantic: SemanticResult?,
        moves: CodeMoves?,
        metricTrend: MetricTrendResult = MetricTrendResult.Idle,
        defaultTrendRange: String = "HEAD~10..HEAD",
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
                        words == null -> note("Counting…").apply { name = "words-counting" }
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
            border = cardBorder()
            add(header, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
        }
    }

    private fun note(text: String) = JLabel(text).apply { foreground = UIUtil.getContextHelpForeground() }

    private fun constructBody(
        result: SemanticResult?,
        constructWords: WordChanges?,
        width: Int,
    ): JComponent =
        when (result) {
            null, SemanticResult.Counting -> note("Counting…").apply { name = "semantic-counting" }
            is SemanticResult.Failed ->
                note("Could not count constructs: ${result.message}").apply {
                    name = "semantic-error"
                    foreground = JBColor.RED
                }
            is SemanticResult.Ready ->
                if (constructWords == null || constructWords.words.isEmpty()) {
                    note("No construct was added or removed.")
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
        val width = scaled(WORDS_WIDTH)
        val changes = (result as? SemanticResult.Ready)?.changes
        val skipped = changes?.files?.filter { it.skipped != null }.orEmpty()
        val trendSkippedCount = (metricTrend as? MetricTrendResult.Ready)?.trend?.skippedFilesCount ?: 0
        val header =
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(8, 12, 8, 8))
                add(
                    if (page == CanvasTabKey.MetricPage.TREND) {
                        JLabel(if (trendSkippedCount == 0) "" else "${files(trendSkippedCount)} skipped").apply {
                            font = scaledFont(JBFont.small())
                            foreground = UIUtil.getContextHelpForeground()
                            horizontalAlignment = SwingConstants.CENTER
                            name = "trend-skipped"
                            toolTipText =
                                if (trendSkippedCount == 0) {
                                    null
                                } else {
                                    "Binary, large, or unsupported-language files were skipped during trend calculation."
                                }
                        }
                    } else {
                        JLabel(if (skipped.isEmpty()) "" else "${files(skipped.size)} skipped").apply {
                            font = scaledFont(JBFont.small())
                            foreground = UIUtil.getContextHelpForeground()
                            horizontalAlignment = SwingConstants.CENTER
                            name = "semantic-skipped"
                            toolTipText =
                                if (skipped.isEmpty()) {
                                    null
                                } else {
                                    "<html>Not counted:<br>" +
                                        skipped.take(20).joinToString("<br>") {
                                            "${escapeHtml(it.path)} · ${escapeHtml(it.skipped.orEmpty())}"
                                        } + (if (skipped.size > 20) "<br>… ${skipped.size - 20} more" else "") + "</html>"
                                }
                        }
                    },
                    BorderLayout.CENTER,
                )
                add(
                    JPanel(FlowLayout(FlowLayout.LEFT, scaled(4), 0)).apply {
                        isOpaque = false
                        if (changes != null && page == CanvasTabKey.MetricPage.COMPLEXITY) {
                            add(
                                PillComboBox(COMPLEXITY_METRICS, name = "semantic-metric", prefix = "Metric").apply {
                                    font = scaledFont(JBFont.small())
                                    renderer = labelListCellRenderer { it.label }
                                    toolTipText = "The metric plotted for each function"
                                    selectedItem = semanticMetric
                                    addActionListener {
                                        (selectedItem as? Metric)?.takeIf { it != semanticMetric }?.let {
                                            semanticMetric = it
                                            actions.refresh(page)
                                        }
                                    }
                                },
                            )
                        } else if (page == CanvasTabKey.MetricPage.TREND) {
                            add(
                                PillComboBox(Metric.entries, name = "trend-metric", prefix = "Metric").apply {
                                    font = scaledFont(JBFont.small())
                                    renderer = labelListCellRenderer { it.label }
                                    toolTipText = "The metric plotted across commits"
                                    selectedItem = trendMetric
                                    addActionListener {
                                        (selectedItem as? Metric)?.takeIf { it != trendMetric }?.let {
                                            trendMetric = it
                                            actions.refresh(page)
                                        }
                                    }
                                },
                            )
                        }
                        add(
                            InplaceButton(
                                IconButton("Close ${page.label} page", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered),
                            ) { actions.removePage(page) }
                                .apply { cursor = Cursor.getDefaultCursor() },
                        )
                    },
                    BorderLayout.WEST,
                )
            }
        val chartWidth = width - scaled(2 * PADDING + 4)
        val body =
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.empty(10, PADDING, 12, PADDING)
                if (page == CanvasTabKey.MetricPage.TREND) {
                    val activeRange = trendRangeDraft ?: defaultTrendRange
                    val presets = listOf(activeRange, defaultTrendRange, "HEAD~10..HEAD", "HEAD~20..HEAD", "HEAD~50..HEAD").distinct()
                    val rangeBox =
                        ComboBox(presets.toTypedArray()).apply {
                            isEditable = true
                            name = "trend-range"
                            font = scaledFont(JBFont.small())
                            toolTipText = "Git revision range, e.g. HEAD~10..HEAD or HEAD~10..main"
                            selectedItem = activeRange
                            preferredSize = Dimension(scaled(240), preferredSize.height)
                        }

                    fun submitTrend() {
                        val range =
                            rangeBox.editor.item
                                ?.toString()
                                .orEmpty()
                                .trim()
                        trendRangeDraft = range
                        actions.loadMetricTrend(range)
                    }
                    (rangeBox.editor.editorComponent as? JTextComponent)?.document?.addDocumentListener(
                        object : DocumentListener {
                            override fun insertUpdate(e: DocumentEvent) = sync()

                            override fun removeUpdate(e: DocumentEvent) = sync()

                            override fun changedUpdate(e: DocumentEvent) = sync()

                            private fun sync() {
                                trendRangeDraft = rangeBox.editor.item?.toString()
                            }
                        },
                    )
                    rangeBox.editor.addActionListener { submitTrend() }
                    val analyzeButton =
                        PillButton(
                            "Analyze",
                            name = "trend-analyze",
                            tooltip = "Calculate semantic metrics across commits in the range",
                            primary = true,
                        ) { submitTrend() }.apply {
                            font = scaledFont(JBFont.small())
                        }
                    add(
                        JPanel(FlowLayout(FlowLayout.LEFT, scaled(6), 0)).apply {
                            isOpaque = false
                            border = JBUI.Borders.emptyBottom(8)
                            add(
                                JLabel("Range").apply {
                                    font = scaledFont(JBFont.small())
                                    foreground = UIUtil.getContextHelpForeground()
                                },
                            )
                            add(rangeBox)
                            add(analyzeButton)
                        },
                        BorderLayout.NORTH,
                    )
                    add(trendBody(chartWidth), BorderLayout.CENTER)
                } else {
                    add(
                        when (result) {
                            SemanticResult.Counting -> note("Counting…").apply { name = "semantic-counting" }
                            is SemanticResult.Failed ->
                                note("Could not count semantic changes: ${result.message}").apply {
                                    name = "semantic-error"
                                    foreground = JBColor.RED
                                }
                            is SemanticResult.Ready ->
                                when (page) {
                                    CanvasTabKey.MetricPage.METRICS ->
                                        SemanticMetricsTable(
                                            result.changes,
                                            chartWidth,
                                            onContext = contextRequest(::metricContext),
                                            open = ::openMetricDiff,
                                        ).let { table ->
                                            if (table.rows().isEmpty()) {
                                                note("No metric differs.")
                                            } else {
                                                scrollBody(table, chartWidth, scaled(WORDS_HEIGHT))
                                            }
                                        }
                                    CanvasTabKey.MetricPage.COMPLEXITY ->
                                        (
                                            semanticChart?.takeIf { it.changes === result.changes && it.metric == semanticMetric }
                                                ?: SemanticComplexityChart(
                                                    result.changes,
                                                    semanticMetric,
                                                    chartWidth,
                                                    scaled(WORDS_HEIGHT),
                                                    onContext = contextRequest(::declarationContext),
                                                    open = ::openDeclarationDiff,
                                                ).also { semanticChart = it }
                                        ).let { if (it.hasFunctions()) it else note("No functions in the changed files.") }
                                    CanvasTabKey.MetricPage.TREND -> error("Handled above")
                                }
                        },
                        BorderLayout.CENTER,
                    )
                }
            }
        return JPanel(BorderLayout()).apply {
            background = UIUtil.getListBackground()
            border = cardBorder()
            add(header, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
        }
    }

    private fun trendBody(width: Int): JComponent =
        when (val current = metricTrend) {
            MetricTrendResult.Idle ->
                note("Enter a Git commit range such as HEAD~10..HEAD or HEAD~10..main and click Analyze.").apply {
                    name = "trend-idle"
                }
            is MetricTrendResult.Loading -> {
                val progress = if (current.total > 0) " (${current.done}/${current.total})" else ""
                note("Calculating metrics for ${current.range}$progress…").apply {
                    name = "trend-loading"
                }
            }
            is MetricTrendResult.Failed ->
                note("Could not calculate metric trend: ${current.message}").apply {
                    name = "trend-error"
                    foreground = JBColor.RED
                }
            is MetricTrendResult.Ready ->
                if (current.trend.points.isEmpty()) {
                    note("No commits found in range ${current.trend.range}.").apply {
                        name = "trend-empty"
                    }
                } else {
                    trendChart?.takeIf { it.trend === current.trend && it.metric == trendMetric }
                        ?: MetricTrendChart(
                            current.trend,
                            trendMetric,
                            width,
                            scaled(WORDS_HEIGHT) - scaled(36),
                            actions.openTrendCommit,
                        ).also { trendChart = it }
                }
        }

    /**
     * Code removed from one file and added to another; all source files at once, or one of them fanning out by share.
     * Beside the chart, the diffs of the chosen move show the code where it left and where it arrived.
     */
    fun movesCard(moves: CodeMoves?): JPanel {
        val width = scaled(MOVES_WIDTH)
        if (moves != null && moves.sources.none { it.path == moveFocus }) moveFocus = null
        val header =
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(8, 12, 8, 8))
                add(
                    JLabel(
                        if (moves == null || moves.sources.isEmpty()) {
                            "Moved code"
                        } else {
                            "Moved code · ${files(moves.sources.size)} moved " +
                                "${moves.blocks.sumOf { it.lines }} lines to ${files(moves.destinations.size)}"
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
                        if (moves != null && moves.sources.isNotEmpty()) {
                            add(
                                PillComboBox(
                                    listOf<String?>(null) + moves.sources.map { it.path },
                                    name = "move-focus",
                                    prefix = "Source",
                                ).apply {
                                    font = scaledFont(JBFont.small())
                                    renderer = labelListCellRenderer<String?>("All files") { it }
                                    toolTipText = "Show where the code of one file went"
                                    selectedItem = moveFocus
                                    addActionListener { chooseMoveFocus(selectedItem as String?) }
                                },
                            )
                        }
                        add(
                            InplaceButton(
                                IconButton("Remove moved code", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered),
                            ) { actions.removePage(CanvasTabKey.Moves) }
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
                    add(note("Finding moved code…").apply { name = "moves-loading" }, BorderLayout.CENTER)
                    return@apply
                }
                if (moves.sources.isEmpty()) {
                    add(
                        JLabel("No code was moved between the changed files.").apply { foreground = UIUtil.getContextHelpForeground() },
                        BorderLayout.CENTER,
                    )
                    return@apply
                }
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
                chart =
                    CodeMoveChart(
                        moves,
                        moveFocus,
                        chartWidth,
                        ::show,
                        ::chooseMoveFocus,
                        contextRequest { context, at, picker -> moveContext(moves, context, at, picker) },
                    )
                add(
                    FirstSizeSplitter(
                        scrollBody(chart, chartWidth, height).apply { minimumSize = Dimension(scaled(MOVES_MIN_CHART_WIDTH), 0) },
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
                show(validSelection(moves))
            }
        return JPanel(BorderLayout()).apply {
            background = UIUtil.getListBackground()
            border = cardBorder()
            add(header, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
        }
    }

    /** The kept selection while it is still a move of the shown files; otherwise the largest move of the focused or first file. */
    private fun validSelection(moves: CodeMoves): MoveSelection {
        val kept =
            moveSelection?.takeIf { selection ->
                (moveFocus == null || selection.source == moveFocus) &&
                    moves.sources.any { file ->
                        file.path == selection.source && (selection.target == null || file.targets.any { it.path == selection.target })
                    }
            }
        if (kept != null) return kept
        val file = moves.sources.firstOrNull { it.path == moveFocus } ?: moves.sources.first()
        return MoveSelection(file.path, file.targets.firstOrNull()?.path)
    }

    /** The diffs of [selection], reusing the open viewers when it is already shown. */
    private fun moveDetail(
        moves: CodeMoves,
        selection: MoveSelection,
    ): JComponent {
        moveDetail?.takeIf { it.first === moves && it.second.selection == selection }?.let { return it.second }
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
            { paths -> openPaths(paths.toSet()) },
            actions.openOnWall,
            diffSession,
            moveChecks,
            target?.takeIf { blocks.isNotEmpty() }?.let { { verifyMove(selection, source, it, blocks) } },
        ).also { moveDetail = moves to it }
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
                                CodeMoveVerifier(decide, actions.decisionLimits()).verify(source, target, blocks)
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
        releaseMoveDetail()
        moveJobs.clear()
        if (moveScope.isInitialized()) moveScope.value.cancel()
    }

    fun chooseMoveFocus(path: String?) {
        if (path == moveFocus) return
        moveFocus = path
        actions.refresh(CanvasTabKey.Moves)
    }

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
                val block = target?.let { largestBlock(moves.blocks.filter { it.from == source.path && it.to == target.path }) }
                requestContext(at, picker) { project, session -> movePick(project, source, target, block, session) }
            }
        }
    }

    private fun escapeHtml(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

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

    private fun scrollBody(
        body: JComponent,
        width: Int,
        maxHeight: Int,
    ) = JBScrollPane(body).apply {
        border = null
        isOpaque = false
        viewport.isOpaque = false
        preferredSize = Dimension(width, minOf(body.preferredSize.height, maxHeight))
        verticalScrollBar.unitIncrement = scaled(16)
        horizontalScrollBar.unitIncrement = scaled(16)
    }

    private fun cardBorder() = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1))

    private fun files(count: Int) = if (count == 1) "1 file" else "$count files"

    private fun scaled(value: Int) = zoomScaled(value, 1.0)

    private fun scaledFont(font: java.awt.Font) = font.zoomed(1.0)

    private companion object {
        const val PADDING = 12
        const val WORDS_WIDTH = 1100
        const val WORDS_HEIGHT = 640
        const val MOVES_WIDTH = 1500
        const val MOVES_CHART_WIDTH = 560
        const val MOVES_MIN_CHART_WIDTH = 200
        const val MOVES_MIN_DETAIL_WIDTH = 360
        const val MOVES_HEIGHT = 760
    }
}
