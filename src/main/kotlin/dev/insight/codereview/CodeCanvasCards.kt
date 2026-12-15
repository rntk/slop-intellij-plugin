package dev.insight.codereview

import com.intellij.icons.AllIcons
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
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.diff.MetricTrendPoint
import dev.insight.diff.MetricTrendResult
import dev.insight.diff.SemanticResult
import dev.insight.llm.CompletionFn
import dev.insight.review.CanvasTabKey
import dev.insight.review.FileSummaries
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryNode
import dev.insight.review.WordScope
import dev.insight.review.ui.CanvasExtension
import dev.insight.review.ui.ChangeSummariesViewState
import dev.insight.review.ui.ChangeSummaryActions
import dev.insight.review.ui.PillButton
import dev.insight.review.ui.ReviewTileStat
import dev.insight.review.ui.SnapshotCanvasCards
import dev.insight.review.ui.SummariesCard
import dev.insight.review.ui.SummaryDiffView
import dev.insight.review.ui.pillToolbarRow
import dev.insight.review.ui.viewSelector
import dev.insight.review.wall.WallChats
import dev.insight.ui.labelListCellRenderer
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import kotlinx.coroutines.CoroutineScope
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants

/** Optional context-aware wall link dependencies passed to [CodeCanvasCards]. */
internal data class CodeWallLinks(
    val scope: CoroutineScope? = null,
    val allWallFiles: (() -> List<CodeFile>)? = null,
    val summaryTree: (() -> ReviewSummaryTree?)? = null,
    val openOnWall: ((List<CodeFile>, String) -> Unit)? = null,
)

/** Optional metrics card actions supplied by [CodeReviewWorkspace]. */
internal data class CodeMetricCardActions(
    val removeMetricPage: (CanvasTabKey.MetricPage) -> Unit = {},
    val loadMetricTrend: (String) -> Unit = {},
    val openTrendCommit: ((MetricTrendPoint) -> Unit)? = null,
    /** Opens the Context picker for the files and functions the metrics cover; null leaves the card without it. */
    val context: CodeContextHost? = null,
)

/**
 * The code review's own canvas pages: the Code wall, Deep topics, Words, and Metrics. Set [wall], [words],
 * [deepTopicsFiles], [semantic], and [metricTrend] before the canvas rebuilds.
 */
internal class CodeCanvasCards(
    private val open: (String) -> Unit,
    private val removeWords: () -> Unit = {},
    /** Counts the words of one file or directory of the scope. */
    private val chooseWordScope: (WordScope) -> Unit = {},
    /** Switches the Words page between the words and the constructs of the scope. */
    private val chooseWordView: (CodeWordView) -> Unit = {},
    /** Opens a wall block's file in the editor, at the double-clicked line when there is one. */
    private val openWallFile: (path: String, line: Int?) -> Unit = { _, _ -> },
    /** Shows every file of the scope on the wall. */
    showAllFiles: () -> Unit = {},
    /** The chats wall blocks unfold; null leaves blocks without a Chat tab. */
    wallChats: WallChats? = null,
    /** The project the wall's syntax highlighting is looked up for. */
    private val project: Project? = null,
    reviewDestinations: () -> Map<ReviewDestination, () -> Unit> = { emptyMap() },
    contextSummaryActions: ContextSummaryActions? = null,
    private val metricActions: CodeMetricCardActions = CodeMetricCardActions(),
) : CanvasExtension {
    private var wallLinks: CodeWallLinks? = null
    private var removeDeepTopics: (CanvasTabKey.DeepTopicsPage) -> Unit = {}
    private var onDeepTopicsChanged: () -> Unit = {}
    private var deepTopicsCompletion: (suspend () -> CompletionFn?)? = null
    private var openDeepTopicsNode: ((SummaryNode) -> Unit)? = null

    internal constructor(
        open: (String) -> Unit,
        removeWords: () -> Unit,
        chooseWordScope: (WordScope) -> Unit,
        chooseWordView: (CodeWordView) -> Unit,
        openWallFile: (path: String, line: Int?) -> Unit,
        showAllFiles: () -> Unit,
        wallChats: WallChats?,
        project: Project?,
        reviewDestinations: () -> Map<ReviewDestination, () -> Unit>,
        contextSummaryActions: ContextSummaryActions?,
        wallLinks: CodeWallLinks,
        removeDeepTopics: (CanvasTabKey.DeepTopicsPage) -> Unit = {},
        onDeepTopicsChanged: () -> Unit = {},
        deepTopicsCompletion: (suspend () -> CompletionFn?)? = null,
        openDeepTopicsNode: ((SummaryNode) -> Unit)? = null,
        metricActions: CodeMetricCardActions = CodeMetricCardActions(),
    ) : this(
        open,
        removeWords,
        chooseWordScope,
        chooseWordView,
        openWallFile,
        showAllFiles,
        wallChats,
        project,
        reviewDestinations,
        contextSummaryActions,
        metricActions,
    ) {
        this.wallLinks = wallLinks
        this.removeDeepTopics = removeDeepTopics
        this.onDeepTopicsChanged = onDeepTopicsChanged
        this.deepTopicsCompletion = deepTopicsCompletion
        this.openDeepTopicsNode = openDeepTopicsNode
    }

    var words: CodeWordsPage? = null

    var deepTopicsFiles: List<CodeFile> = emptyList()
    var deepTopicsPages: Set<CanvasTabKey.DeepTopicsPage> = emptySet()
    private var refresh: (CanvasTabKey) -> Unit = {}
    private var reviewed: ReviewedFiles? = null
    private var toggleReviewed: ((List<String>, Boolean) -> Unit)? = null
    var wall: CodeWallContent? = null
    var semantic: SemanticResult? = null
    var metricPages: Set<CanvasTabKey.MetricPage> = emptySet()
    var metricTrend: MetricTrendResult = MetricTrendResult.Idle

    private val metricsCard =
        CodeMetricsCard(
            openFile = { path, line -> if (line == null) open(path) else openWallFile(path, line) },
            actions =
                project?.let { metricActions.copy(context = codeContextHost(it, reviewDestinations, contextSummaryActions)) }
                    ?: metricActions,
            refresh = { refresh(it) },
        ).also { Disposer.register(this, it) }

    // One view for the review session, so block positions survive canvas rebuilds.
    private val wallView =
        lazy {
            CodeWallView(
                openWallFile,
                showAllFiles,
                wallChats,
                project,
                reviewDestinations,
                contextSummaryActions,
                wallLinks?.scope,
                { wallLinks?.allWallFiles?.invoke() ?: wall?.files.orEmpty() },
                wallLinks?.summaryTree,
                wallLinks?.openOnWall,
            ).also { Disposer.register(this, it) }
        }
    private val wallPage by wallView
    private val deepTopicsView =
        lazy {
            DeepTopicsView(
                project = project,
                // Relative paths resolve within the review's snapshot.
                openAt = { path, _, line -> openWallFile(path, line) },
                completion = { deepTopicsCompletion?.invoke() ?: configuredCompletion() },
                onClose = { removeDeepTopics(it) },
                onChanged = { onDeepTopicsChanged() },
                openOnCanvas = openDeepTopicsNode,
                openOnWall = wallLinks?.openOnWall?.let { opener -> { files, title -> opener(files.filterIsInstance<CodeFile>(), title) } },
                reviewDestinations = reviewDestinations,
                summaryActions = contextSummaryActions,
            ).also { Disposer.register(this, it) }
        }

    private fun codeContextHost(
        project: Project,
        reviewDestinations: () -> Map<ReviewDestination, () -> Unit>,
        summaryActions: ContextSummaryActions?,
    ) = CodeContextHost(
        project,
        sources = { wallLinks?.allWallFiles?.invoke() ?: wall?.files.orEmpty() },
        reviewDestinations = reviewDestinations,
        summaryActions = summaryActions,
        openOnWall = { files, title -> wallLinks?.openOnWall?.invoke(files, title) },
    )

    /** Placing the words is slow, so the cloud is kept across rebuilds while its counts are the same. */
    private var cloud: CodeWordCloud? = null

    override fun attach(refresh: (CanvasTabKey) -> Unit) {
        this.refresh = refresh
    }

    override fun attachReviewed(
        reviewed: ReviewedFiles,
        toggleReviewed: (List<String>, Boolean) -> Unit,
    ) {
        this.reviewed = reviewed
        this.toggleReviewed = toggleReviewed
    }

    override fun syncReviewed() = Unit

    override fun update() {
        if (cloud?.words !== words?.count?.words) cloud = null
        if (deepTopicsView.isInitialized()) deepTopicsView.value.retainPages(deepTopicsPages)
    }

    override fun leadingCards(): Map<CanvasTabKey, JPanel> =
        listOfNotNull(
            wall?.let { CanvasTabKey.Wall to wallCard(it) },
            words?.let { CanvasTabKey.Words to wordsCard(it) },
        ).toMap() + semantic?.let { result -> metricPages.associateWith { metricsCard.card(it, result, metricTrend) } }.orEmpty() +
            deepTopicsPages.associateWith(::deepTopicsCard)

    override fun trailingCards(snapshots: SnapshotCanvasCards): Map<CanvasTabKey, JPanel> = emptyMap()

    override fun card(
        key: CanvasTabKey,
        snapshots: SnapshotCanvasCards,
    ): JPanel? =
        when (key) {
            is CanvasTabKey.DeepTopicsPage -> key.takeIf { it in deepTopicsPages }?.let(::deepTopicsCard)
            CanvasTabKey.Words -> words?.let(::wordsCard)
            is CanvasTabKey.MetricPage -> semantic?.takeIf { key in metricPages }?.let { metricsCard.card(key, it, metricTrend) }
            CanvasTabKey.Wall -> wall?.let(::wallCard)
            else -> null
        }

    override fun title(key: CanvasTabKey): String? =
        when (key) {
            CanvasTabKey.Words -> "Words"
            CanvasTabKey.Wall -> ReviewVocabulary.CODE.wallName
            else -> null
        }

    internal fun deepTopicsStats(): List<ReviewTileStat> = if (deepTopicsView.isInitialized()) deepTopicsView.value.stats() else emptyList()

    private fun deepTopicsCard(page: CanvasTabKey.DeepTopicsPage): JPanel =
        deepTopicsView.value.also { it.updateFiles(deepTopicsFiles) }.component(page)

    override fun summaryDiffView(
        card: SummariesCard,
        state: ChangeSummariesViewState,
        zoom: Double,
        actions: ChangeSummaryActions,
    ): SummaryDiffView? = null

    private fun wallCard(content: CodeWallContent): JPanel = wallPage.card.also { wallPage.show(content) }

    /** Gives the wall the latest file summaries without rebuilding the canvas; blocks keep their place and size. */
    fun updateWallSummaries(summaries: FileSummaries) {
        val current = wall ?: return
        if (current.summaries == summaries) {
            // Chat and review activity can change which blocks offer generation even when no prose changed.
            if (wallView.isInitialized()) wallPage.card.repaint()
            return
        }
        wall = current.copy(summaries = summaries).also(wallPage::show)
    }

    /** The most frequent words of the source in scope; a word opens its file, or a list of its files. */
    private fun wordsCard(page: CodeWordsPage): JPanel {
        val width = scaled(WORDS_WIDTH)
        val count = page.count
        val words = count.words
        val constructs = page.view == CodeWordView.CONSTRUCTS
        val item = if (constructs) "constructs" else "words"
        val title = page.view.label
        val headerText =
            when {
                count is CodeWordCountState.Failed -> "$title · Count failed"
                words == null -> "$title · Counting the $item in scope…"
                constructs -> "$title · ${words.words.size} source constructs, ${words.totalWords} occurrences"
                else -> "$title · ${words.words.size} most frequent of ${words.distinctWords} words"
            }
        val header =
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(8, 12, 8, 8))
                add(
                    JLabel(headerText + if (count is CodeWordCountState.Refreshing) " · updating…" else "").apply {
                        font = scaledFont(JBFont.small())
                        foreground = UIUtil.getContextHelpForeground()
                        val counted = if (page.scope.path.isEmpty()) "the source files in scope" else page.scope.path
                        toolTipText =
                            if (constructs) {
                                "Source constructs (if, loop, return, literals, TODOs…) counted in $counted. " +
                                    "A construct's size and color show how often it occurs; the most frequent sit in the middle. Click one to open its files."
                            } else {
                                "Counted from $counted${words?.let { " · ${it.totalWords} words in all" }.orEmpty()}. " +
                                    "A word's size and color show how often it occurs; the most frequent sit in the middle. " +
                                    "Click a word to open its files."
                            }
                    },
                    BorderLayout.CENTER,
                )
                add(
                    pillToolbarRow(
                        listOf(wordScopeButton(page)),
                        listOf(
                            viewSelector(
                                "words-view",
                                CodeWordView.entries,
                                page.view,
                                0,
                                scaledFont(JBFont.small()),
                                CodeWordView::label,
                                CodeWordView::hint,
                                chooseWordView,
                            ),
                        ),
                        listOf(
                            InplaceButton(
                                IconButton("Remove words", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered),
                            ) { removeWords() }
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

                fun status(message: String) = JLabel(message).apply { foreground = UIUtil.getContextHelpForeground() }
                add(
                    when {
                        count is CodeWordCountState.Failed -> status("Could not count $item: ${count.message}")
                        words == null -> status("Counting…")
                        words.words.isEmpty() -> status("No $item in the files in scope.")
                        else ->
                            cloud?.takeIf { it.words === words }
                                ?: CodeWordCloud(
                                    words,
                                    width - scaled(2 * PADDING + 4),
                                    scaled(WORDS_HEIGHT),
                                    ::openWord,
                                ).also { cloud = it }
                    },
                    BorderLayout.CENTER,
                )
            }
        return JPanel(BorderLayout()).apply {
            background = UIUtil.getListBackground()
            border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1))
            add(header, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
        }
    }

    /** Limits the cloud to one file or directory of the scope, chosen from a list that typing filters. */
    private fun wordScopeButton(page: CodeWordsPage): JButton =
        PillButton(
            page.scope.toString(),
            "word-scope",
            "Count the words of one file or directory · type in the list to filter it",
            AllIcons.General.ArrowDown,
        ).apply {
            font = scaledFont(JBFont.small())
            horizontalTextPosition = SwingConstants.LEADING
            addActionListener {
                JBPopupFactory
                    .getInstance()
                    .createPopupChooserBuilder(page.scopes)
                    .setTitle("Words Scope")
                    .setNamerForFiltering { it.filterName }
                    .setSelectedValue(page.scope, true)
                    .setMovable(true)
                    .setResizable(true)
                    .setItemChosenCallback(chooseWordScope)
                    .createPopup()
                    .showUnderneathOf(this)
            }
        }

    /** Opens the word's only file, or lists its files, most occurrences first, to choose one. */
    private fun openWord(
        word: CodeWord,
        click: MouseEvent,
    ) {
        val files = word.files.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        if (files.size == 1) {
            open(files.single().key)
            return
        }
        if (files.isEmpty()) return
        JBPopupFactory
            .getInstance()
            .createPopupChooserBuilder(files)
            .setTitle("Files with “${word.word}”")
            .setRenderer(labelListCellRenderer { "${it.key} · ${it.value}" })
            .setNamerForFiltering { it.key }
            .setItemChosenCallback { open(it.key) }
            .createPopup()
            .show(RelativePoint(click))
    }

    override fun dispose() {
        words = null
        deepTopicsFiles = emptyList()
        deepTopicsPages = emptySet()
        wall = null
        semantic = null
        metricPages = emptySet()
        metricTrend = MetricTrendResult.Idle
        cloud = null
    }

    private fun scaled(value: Int) = zoomScaled(value, 1.0)

    private fun scaledFont(font: java.awt.Font) = font.zoomed(1.0)

    private companion object {
        const val PADDING = 12
        const val WORDS_WIDTH = 1100
        const val WORDS_HEIGHT = 640
    }
}
