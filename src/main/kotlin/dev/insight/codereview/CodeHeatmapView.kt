package dev.insight.codereview

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.RawProgressReporter
import com.intellij.platform.util.progress.reportRawProgress
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.findSourceFile
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.configuredDecisions
import dev.insight.review.errors.ErrorRankingCache
import dev.insight.review.errors.normalizeRankQuestion
import dev.insight.review.ui.CodeHeatmapDocumentPanel
import dev.insight.review.ui.DeepTopicsDocumentNavigation
import dev.insight.review.ui.HeatScores
import dev.insight.review.ui.PillButton
import dev.insight.review.ui.PillCheckBox
import dev.insight.review.ui.SourceSyntaxHighlights
import dev.insight.review.ui.pillToolbarRow
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Point
import javax.swing.JPanel
import javax.swing.JSlider
import javax.swing.JViewport
import javax.swing.SwingConstants
import javax.swing.SwingUtilities

private val LOG = logger<CodeHeatmapView>()

private const val DEFAULT_THRESHOLD = 50

/**
 * Code heatmap: scores every block of the shown files against a free-form query with the Decisions API and shows the
 * answers over the source as a heatmap with a histogram rail ([CodeHeatmapDocumentPanel]). Zoom, keys and the jump in/out
 * memory are the Deep topics Document view's. Answers are cached per query for the life of the view.
 */
internal class CodeHeatmapView(
    private val project: Project?,
    private val decisions: suspend () -> DecisionFn? = { configuredDecisions() },
    private val openAt: (path: String, absolutePath: String, line: Int) -> Unit = { path, absolutePath, line ->
        if (project != null) {
            findSourceFile(
                project,
                path,
                absolutePath,
            )?.let { OpenFileDescriptor(project, it, (line - 1).coerceAtLeast(0), 0).navigate(true) }
        }
    },
) : Disposable {
    val component = JPanel(BorderLayout())

    private val scope = lazy { uiCoroutineScope(project) }
    private val syntaxHighlights = SourceSyntaxHighlights(project).also { Disposer.register(this, it) }
    private val cache = ErrorRankingCache()
    private var extractJob: Job? = null
    private var extractRun = 0
    private var rankJob: Job? = null
    private var rankRun = 0

    private var lastRequest: Triple<List<Triple<String, String, String>>, IntRange?, String?>? = null
    private var scopeLabel: String? = null
    internal var files: List<HeatFile> = emptyList()
        private set
    private var placeholder: String? = "Loading code…"
    private var askedQuery: String? = null
    private val failures = LinkedHashMap<String, String>()
    private var progress: Pair<Int, Int>? = null
    private var notice: String? = null
    private var currentHit: String? = null
    private var panel: CodeHeatmapDocumentPanel? = null
    private var scrollPosition = Point()
    private var orderedBy: List<String> = emptyList()

    internal val queryField =
        JBTextField().apply {
            name = "code-heatmap-query"
            emptyText.text = "What are you looking for? e.g. Where are retries handled?"
            toolTipText = "A question or description; every block is scored by how likely it is what you look for"
            addActionListener { askOrStop() }
        }

    internal val askButton = PillButton("Ask", "code-heatmap-ask", "Score every block against the query", primary = true) { askOrStop() }

    internal val thresholdSlider =
        JSlider(0, 100, DEFAULT_THRESHOLD).apply {
            name = "code-heatmap-threshold"
            toolTipText = "Tint blocks whose probability of matching is at least this value"
            preferredSize = Dimension(JBUI.scale(120), preferredSize.height)
            addChangeListener {
                thresholdLabel.text = "≥ $value%"
                applyScores()
            }
        }

    private val thresholdLabel =
        JBLabel("≥ $DEFAULT_THRESHOLD%").apply {
            font = JBFont.small()
            preferredSize = Dimension(JBUI.scale(40), preferredSize.height)
        }

    internal val sortCheckBox =
        PillCheckBox(
            "Sort files by score",
            "code-heatmap-sort",
            "Show the files with the strongest matches first",
            selected = true,
        ).apply {
            font = JBFont.small()
            addActionListener {
                orderedBy = emptyList()
                render()
            }
        }

    private val statusLabel =
        JBLabel().apply {
            name = "code-heatmap-status"
            font = JBFont.small()
            foreground = UIUtil.getContextHelpForeground()
            setCopyable(true)
        }

    private val body = JPanel(BorderLayout())

    /** Zoom, keyboard scrolling and the jump in/out memory, shared with the Deep topics Document view. */
    internal val navigation = DeepTopicsDocumentNavigation(component, rebuild = ::render, rememberScroll = { scrollPosition = Point(it) })

    init {
        val queryRow =
            JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(JBLabel(AllIcons.Actions.Find), BorderLayout.WEST)
                add(queryField, BorderLayout.CENTER)
                add(askButton, BorderLayout.EAST)
            }
        val controls =
            JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false
                add(
                    pillToolbarRow(
                        listOf(JBLabel("Threshold").apply { font = JBFont.small() }, thresholdSlider, thresholdLabel),
                        listOf(sortCheckBox),
                        listOf(
                            PillButton(
                                "Previous",
                                "code-heatmap-previous",
                                "Jump to the previous hit, best first (Shift+N)",
                                icon = AllIcons.Actions.PreviousOccurence,
                            ) { jump(-1) },
                            PillButton(
                                "Next",
                                "code-heatmap-next",
                                "Jump to the next hit, best first (N)",
                                icon = AllIcons.Actions.NextOccurence,
                            ) { jump(1) },
                        ),
                    ),
                    BorderLayout.WEST,
                )
                add(statusLabel, BorderLayout.CENTER)
            }
        val header =
            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(6, 10, 6, 8))
                add(queryRow, BorderLayout.NORTH)
                add(controls, BorderLayout.CENTER)
            }
        component.add(header, BorderLayout.NORTH)
        component.add(body, BorderLayout.CENTER)
        navigation.addKey("code-heatmap-next", listOf("N")) { jump(1) }
        navigation.addKey("code-heatmap-previous", listOf("shift N")) { jump(-1) }
        render()
    }

    fun setLoading(message: String) {
        placeholder = message
        render()
    }

    fun setError(message: String) {
        extractRun++
        extractJob?.cancel()
        stopRanking()
        lastRequest = null
        files = emptyList()
        placeholder = message
        render()
    }

    /** Shows [files]; scores already known for the query carry over to every unchanged block. */
    fun updateFiles(
        files: List<CodeFile>,
        scopeLabel: String? = null,
        targetLines: IntRange? = null,
        targetName: String? = null,
    ) {
        this.scopeLabel = scopeLabel
        val request = Triple(files.map { Triple(it.path, it.absolutePath, it.text) }, targetLines, targetName)
        if (request == lastRequest) return
        lastRequest = request
        val run = ++extractRun
        extractJob?.cancel()
        if (rankJob?.isActive == true) {
            stopRanking()
            notice = "Stopped because the files changed. Ask again to score the rest."
        }

        fun show(extraction: DeepTopicExtraction) {
            this.files = heatFiles(extraction.units, minGapLines = if (targetLines != null) Int.MAX_VALUE else HEAT_MIN_GAP_LINES)
            placeholder = if (this.files.isEmpty()) "No code to score." else null
            currentHit = null
            orderedBy = emptyList()
            navigation.reset()
            render()
        }
        if (project == null) {
            show(
                DeepTopicExtraction(files.flatMap { deepTopicExtraction(it, null, targetLines, targetName).units }, emptyMap(), emptySet()),
            )
            return
        }
        placeholder = "Extracting PSI symbols…".takeIf { this.files.isEmpty() }
        render()
        extractJob =
            scope.value.launch {
                try {
                    val extraction = extractDeepTopicUnits(project, files, targetLines, targetName)
                    withContext(Dispatchers.EDT) { if (run == extractRun) show(extraction) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Code heatmap PSI extraction failed", e)
                    withContext(Dispatchers.EDT) {
                        if (run == extractRun) {
                            lastRequest = null
                            placeholder = "Could not extract symbols: ${e.message ?: e.javaClass.simpleName}"
                            render()
                        }
                    }
                }
            }
    }

    /** Cancels extraction and scoring, for when the view is hidden but kept. */
    fun stop() {
        if (extractJob?.isActive == true) {
            extractRun++
            extractJob?.cancel()
            lastRequest = null
        }
        if (rankJob?.isActive == true) {
            stopRanking()
            notice = "Stopped. Ask again to score the rest."
            updateStatus()
        }
    }

    internal fun isRunning() = rankJob?.isActive == true

    private fun askOrStop() {
        if (isRunning()) {
            stopRanking()
            notice = "Stopped. Ask again to score the rest."
            updateStatus()
            return
        }
        ask(queryField.text)
    }

    /** Scores every block not yet scored for [query]; the heat fills in as each request returns. */
    internal fun ask(query: String) {
        val normalized = normalizeRankQuestion(query)
        if (normalized.isEmpty()) {
            notice = "Type what you are looking for first."
            updateStatus()
            return
        }
        stopRanking()
        if (normalized != askedQuery) {
            currentHit = null
            orderedBy = emptyList()
        }
        askedQuery = normalized
        failures.clear()
        notice = null
        if (queryField.text != normalized) queryField.text = normalized
        val known = cache.scores(normalized)
        val pending = files.flatMap { it.blocks }.distinctBy { it.id }.filter { it.id !in known }
        if (pending.isEmpty()) {
            render()
            return
        }
        val run = ++rankRun

        fun current() = run == rankRun
        progress = 0 to pending.size
        render()
        rankJob =
            scope.value.launch {
                suspend fun score(reporter: RawProgressReporter?) {
                    val decide = decisions()
                    if (decide == null) {
                        if (current()) notice = "The Decisions API is not configured. Set it up in Insight Chat settings."
                        return
                    }
                    var done = 0
                    CodeHeatmapRanker(decide).rank(normalized, pending) { result ->
                        currentCoroutineContext().ensureActive()
                        withContext(Dispatchers.EDT) {
                            cache.record(normalized, result.scores)
                            if (!current()) return@withContext
                            failures.putAll(result.failures)
                            done += result.scores.size + result.failures.size
                            reporter?.fraction(done.toDouble() / pending.size)
                            reporter?.text("$done of ${pending.size} blocks scored")
                            progress = done to pending.size
                            applyScores()
                        }
                    }
                }
                try {
                    if (project == null) {
                        score(null)
                    } else {
                        withBackgroundProgress(
                            project,
                            "Scoring code for the heatmap",
                            cancellable = true,
                        ) { reportRawProgress { score(it) } }
                    }
                } catch (e: CancellationException) {
                    withContext(NonCancellableEdt) { if (current()) notice = "Stopped. Ask again to score the rest." }
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Code heatmap scoring failed", e)
                    withContext(Dispatchers.EDT) { if (current()) notice = "Scoring failed: ${e.message ?: e.javaClass.simpleName}" }
                } finally {
                    withContext(NonCancellableEdt) {
                        if (current()) {
                            rankJob = null
                            progress = null
                            render()
                        }
                    }
                }
            }
        updateStatus()
    }

    private fun stopRanking() {
        rankRun++
        rankJob?.cancel()
        rankJob = null
        progress = null
    }

    private fun scores(): Map<String, Double> = askedQuery?.let(cache::scores).orEmpty()

    private fun threshold() = thresholdSlider.value / 100.0

    private fun heat() = HeatScores(scores(), failures.toMap(), threshold(), currentHit)

    /** Updates the shown panel in place; files are reordered only by [render], so they stay put while answers arrive. */
    private fun applyScores() {
        panel?.applyScores(heat())
        updateStatus()
    }

    /** Moves to the [step]th next hit, best first, and zooms onto it. */
    internal fun jump(step: Int) {
        val hits = heatHits(files, scores(), threshold())
        if (hits.isEmpty()) {
            notice = if (askedQuery == null) "Ask something first." else "No block reaches ${thresholdSlider.value}%."
            updateStatus()
            return
        }
        notice = null
        val index = hits.indexOfFirst { it.key == currentHit }
        val next = hits[if (index < 0) (if (step > 0) 0 else hits.lastIndex) else Math.floorMod(index + step, hits.size)]
        currentHit = next.key
        applyScores()
        panel?.focus(next)
    }

    private fun updateStatus() {
        askButton.text = if (isRunning()) "Stop" else "Ask"
        val parts = mutableListOf<String>()
        scopeLabel?.takeIf { it.isNotBlank() }?.let { parts += it }
        val total = files.sumOf { it.blocks.size }
        progress?.let { (done, all) -> parts += "Scoring $done / $all…" }
        val scores = scores()
        if (askedQuery != null && total > 0) {
            val all = files.flatMap { it.blocks }
            val hits = all.count { (scores[it.id] ?: -1.0) >= threshold() }
            parts += "$hits of $total blocks ≥ ${thresholdSlider.value}%"
            currentHit
                ?.let { key -> heatHits(files, scores, threshold()).indexOfFirst { it.key == key }.takeIf { it >= 0 } }
                ?.let { parts += "hit ${it + 1}" }
        } else if (total > 0) {
            parts += "$total blocks"
        }
        if (failures.isNotEmpty()) parts += "${failures.size} failed (${failures.values.last().take(120)}); ask again to retry"
        notice?.let { parts += it }
        statusLabel.text = parts.joinToString(" · ")
    }

    private fun render() {
        body.removeAll()
        panel = null
        val message = placeholder
        if (message != null || files.isEmpty()) {
            body.add(
                JBLabel(message ?: "No code to score.", SwingConstants.CENTER).apply {
                    foreground = UIUtil.getContextHelpForeground()
                },
                BorderLayout.CENTER,
            )
        } else {
            val scores = scores()
            // The order is kept while answers arrive and recomputed on the next full render, so files do not jump under the reader.
            val ordered =
                if (!sortCheckBox.isSelected) {
                    files
                } else if (orderedBy.isNotEmpty() && rankJob?.isActive == true) {
                    files.sortedBy { orderedBy.indexOf(it.absolutePath) }
                } else {
                    heatFileOrder(files, scores).also { list -> orderedBy = list.map { it.absolutePath } }
                }
            val document =
                CodeHeatmapDocumentPanel(ordered, navigation.zoom, project, syntaxHighlights) { block ->
                    openAt(block.filePath, block.absolutePath, block.lines.first)
                }
            document.applyScores(heat())
            panel = document
            val padded =
                JPanel(BorderLayout()).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(10, 12, 12, 12)
                    add(document, BorderLayout.CENTER)
                }
            val scroll =
                object : JBScrollPane(padded) {
                    private var pendingPosition: Point? = scrollPosition

                    override fun doLayout() {
                        super.doLayout()
                        val position = pendingPosition ?: return
                        val extent = viewport.extentSize
                        if (extent.width <= 0 || extent.height <= 0) return
                        viewport.doLayout()
                        val size = viewport.viewSize
                        viewport.viewPosition =
                            Point(
                                position.x.coerceIn(0, (size.width - extent.width).coerceAtLeast(0)),
                                position.y.coerceIn(0, (size.height - extent.height).coerceAtLeast(0)),
                            )
                        pendingPosition = null
                        scrollPosition = viewport.viewPosition
                    }

                    init {
                        viewport.addChangeListener { if (pendingPosition == null) scrollPosition = viewport.viewPosition }
                    }
                }.apply {
                    border = null
                    verticalScrollBar.unitIncrement = JBUI.scale(16)
                    horizontalScrollBar.unitIncrement = JBUI.scale(16)
                    viewport.scrollMode = JViewport.SIMPLE_SCROLL_MODE
                    viewport.addChangeListener { document.updateStickyHeaders(SwingUtilities.convertPoint(viewport, 0, 0, document).y) }
                }
            navigation.attach(scroll)
            body.add(scroll, BorderLayout.CENTER)
            body.add(
                JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(2, 8)
                    add(navigation.controls())
                },
                BorderLayout.NORTH,
            )
        }
        updateStatus()
        body.revalidate()
        body.repaint()
    }

    override fun dispose() {
        extractRun++
        extractJob?.cancel()
        stopRanking()
        if (scope.isInitialized()) scope.value.cancel()
        navigation.dispose()
    }
}

/** EDT that still runs after cancellation, for the state a stopped run must reset. */
private val NonCancellableEdt = kotlinx.coroutines.NonCancellable + Dispatchers.EDT
