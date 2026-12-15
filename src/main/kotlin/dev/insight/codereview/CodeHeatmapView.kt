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
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.findSourceFile
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.configuredDecisions
import dev.insight.review.errors.ErrorRankingCache
import dev.insight.review.errors.normalizeRankQuestion
import dev.insight.review.ui.CameraKeys
import dev.insight.review.ui.CodeHeatmapDocumentPanel
import dev.insight.review.ui.HeatScores
import dev.insight.review.ui.PillButton
import dev.insight.review.ui.PillCheckBox
import dev.insight.review.ui.SourceSyntaxHighlights
import dev.insight.review.ui.ThresholdSliderPanel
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
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JSlider
import javax.swing.SwingConstants

private val LOG = logger<CodeHeatmapView>()

private const val DEFAULT_THRESHOLD = 50

/**
 * Code heatmap: scores every block of the shown files against a free-form query with the Decisions API and shows the
 * answers over the source as a heatmap with a histogram rail ([CodeHeatmapDocumentPanel]), which zooms and scrolls through a
 * camera. Answers are cached per query for the life of the view.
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
    private var rankJob: Job? = null
    private var rankRun = 0

    private val scopeModel = HeatScopeModel()
    internal val files: List<HeatFile>
        get() = scopeModel.files
    private var askedQuery: String? = null
    private val failures = LinkedHashMap<String, String>()
    private var progress: Pair<Int, Int>? = null
    private var notice: String? = null
    private var currentHit: String? = null
    private var shown = false
    private var disposed = false
    private var orderedBy: List<String> = emptyList()

    internal val queryField =
        JBTextField().apply {
            name = "code-heatmap-query"
            emptyText.text = "What are you looking for? e.g. Where are retries handled?"
            toolTipText = "A question or description; every block is scored by how likely it is what you look for"
            addActionListener { askOrStop() }
        }

    internal val askButton = PillButton("Ask", "code-heatmap-ask", "Score every block against the query", primary = true) { askOrStop() }

    internal val exportButton: PillButton =
        PillButton(
            "Export",
            "code-heatmap-export",
            "Copy or save the blocks at or above the threshold, with their code, to give to a code agent as context",
            icon = AllIcons.ToolbarDecorator.Export,
        ) { exportMenu().show(exportButton, 0, exportButton.height) }.apply { isEnabled = false }

    internal val thresholdSlider =
        JSlider(0, 100, DEFAULT_THRESHOLD).apply {
            name = "code-heatmap-threshold"
            toolTipText = "Tint blocks whose probability of matching is at least this value"
            preferredSize = Dimension(JBUI.scale(170), preferredSize.height)
            addChangeListener {
                thresholdLabel.text = "≥ $value%"
                applyScores()
            }
        }

    private val thresholdPanel = ThresholdSliderPanel(thresholdSlider)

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

    /** The source with its heat, laid out once; zoom, scrolling, keys and the way back are its camera.s. */
    internal val document =
        CodeHeatmapDocumentPanel(
            project,
            syntaxHighlights,
        ) { block -> openAt(block.filePath, block.absolutePath, block.lines.first) }.apply {
            selected = { block ->
                currentHit = block.key
                applyScores()
            }
        }
    private val documentPane = document.withScrollbars()
    private val keys: CameraKeys
    private val documentControls =
        JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(2, 8)
            add(document.controls())
        }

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
                        listOf(JBLabel("Threshold").apply { font = JBFont.small() }, thresholdPanel, thresholdLabel),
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
                        listOf(exportButton),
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
        keys =
            CameraKeys(
                component,
                listOf(
                    Triple("code-heatmap-next", listOf("N")) { jump(1) },
                    Triple("code-heatmap-previous", listOf("shift N")) { jump(-1) },
                ),
            ).also { it.target = document }
        render()
    }

    fun setLoading(message: String) {
        scopeModel.setLoading(message)
        render()
    }

    fun setError(message: String) {
        extractJob?.cancel()
        extractJob = null
        stopRanking()
        scopeModel.setError(message)
        render()
    }

    /** Shows [files]; scores already known for the query carry over to every unchanged block. */
    fun updateFiles(
        files: List<CodeFile>,
        scopeLabel: String? = null,
        targetLines: IntRange? = null,
        targetName: String? = null,
    ) {
        val request = scopeModel.begin(files, scopeLabel, targetLines, targetName)
        if (request == null) {
            updateStatus()
            return
        }
        extractJob?.cancel()
        extractJob = null
        if (rankJob?.isActive == true) {
            stopRanking()
            notice = "Stopped because the files changed. Ask again to score the rest."
        }
        currentHit = null
        orderedBy = emptyList()
        failures.clear()
        document.reset()

        fun show(extraction: DeepTopicExtraction) {
            val extracted = heatFiles(extraction.units, minGapLines = if (targetLines != null) Int.MAX_VALUE else HEAT_MIN_GAP_LINES)
            if (!scopeModel.complete(request, extracted)) return
            if (rankJob?.isActive == true) stopRanking()
            extractJob = null
            currentHit = null
            orderedBy = emptyList()
            document.reset()
            render()
        }
        if (project == null) {
            show(
                DeepTopicExtraction(files.flatMap { deepTopicExtraction(it, null, targetLines, targetName).units }, emptyMap(), emptySet()),
            )
            return
        }
        render()
        extractJob =
            scope.value.launch {
                try {
                    val extraction = extractDeepTopicUnits(project, files, targetLines, targetName)
                    withContext(Dispatchers.EDT) { show(extraction) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Code heatmap PSI extraction failed", e)
                    withContext(Dispatchers.EDT) {
                        if (scopeModel.fail(request, "Could not extract symbols: ${e.message ?: e.javaClass.simpleName}")) {
                            extractJob = null
                            stopRanking()
                            render()
                        }
                    }
                }
            }
    }

    /** Cancels extraction and scoring, for when the view is hidden but kept. */
    fun stop() {
        if (scopeModel.abandon()) {
            extractJob?.cancel()
            extractJob = null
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
        if (scopeModel.isLoading) {
            notice = "Still loading files in scope…"
            updateStatus()
            return
        }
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

    private fun updateThresholdHistogram(scores: Map<String, Double>) {
        thresholdPanel.setScores(
            if (shown) {
                files.flatMap { it.blocks }.distinctBy { it.id }.mapNotNull { scores[it.id] }
            } else {
                emptyList()
            },
        )
    }

    /** Updates the shown panel in place; files are reordered only by [render], so they stay put while answers arrive. */
    private fun applyScores() {
        val scores = scores()
        updateThresholdHistogram(scores)
        if (shown) document.applyScores(heat())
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
        document.focus(next)
    }

    /** The blocks at or above the threshold for the asked query, best first, with the question they answer; null before asking. */
    internal fun currentExport(): Pair<List<HeatExportEntry>, HeatExportContext>? {
        if (scopeModel.isLoading) return null
        val query = askedQuery ?: return null
        val entries = heatExportEntries(files, scores(), threshold())
        return entries to HeatExportContext(query, thresholdSlider.value, files.sumOf { it.blocks.size }, scopeModel.scopeLabel)
    }

    internal fun exportMenu(): JPopupMenu =
        JPopupMenu().apply {
            populateHeatmapExportMenu(
                menu = this,
                project = project,
                scope = { scope.value },
                isDisposed = { disposed },
                exportProvider = { currentExport() ?: (emptyList<HeatExportEntry>() to HeatExportContext("", thresholdSlider.value, 0)) },
            )
        }

    private fun updateStatus() {
        askButton.text = if (isRunning()) "Stop" else "Ask"
        askButton.isEnabled = isRunning() || scopeModel.canScore
        val parts = mutableListOf<String>()
        scopeModel.scopeLabel?.takeIf { it.isNotBlank() }?.let { parts += it }
        val total = files.sumOf { it.blocks.size }
        progress?.let { (done, all) -> parts += "Scoring $done / $all…" }
        val scores = scores()
        val threshold = threshold()
        val hits =
            if (askedQuery != null && total > 0) {
                files.sumOf { file -> file.blocks.count { (scores[it.id] ?: -1.0) >= threshold } }
            } else {
                0
            }
        exportButton.isEnabled = scopeModel.canExport(hits > 0)
        if (askedQuery != null && total > 0) {
            parts += "$hits of $total blocks ≥ ${thresholdSlider.value}%"
            currentHit
                ?.let { key -> heatHits(files, scores, threshold).indexOfFirst { it.key == key }.takeIf { it >= 0 } }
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
        val message = scopeModel.placeholder
        shown = message == null && files.isNotEmpty()
        val scores = scores()
        if (!shown) {
            body.add(
                JBLabel(message ?: "No code to score.", SwingConstants.CENTER).apply {
                    foreground = UIUtil.getContextHelpForeground()
                },
                BorderLayout.CENTER,
            )
        } else {
            // The order is kept while answers arrive and recomputed on the next full render, so files do not jump under the reader.
            val ordered =
                if (!sortCheckBox.isSelected) {
                    files
                } else if (orderedBy.isNotEmpty() && rankJob?.isActive == true) {
                    files.sortedBy { orderedBy.indexOf(it.absolutePath) }
                } else {
                    heatFileOrder(files, scores).also { list -> orderedBy = list.map { it.absolutePath } }
                }
            if (ordered != document.files) document.setFiles(ordered)
            document.applyScores(heat())
            body.add(documentPane, BorderLayout.CENTER)
            body.add(documentControls, BorderLayout.NORTH)
        }
        updateThresholdHistogram(scores)
        updateStatus()
        body.revalidate()
        body.repaint()
    }

    override fun dispose() {
        disposed = true
        scopeModel.abandon()
        extractJob?.cancel()
        extractJob = null
        stopRanking()
        if (scope.isInitialized()) scope.value.cancel()
        document.dispose()
        keys.dispose()
    }
}

/** EDT that still runs after cancellation, for the state a stopped run must reset. */
private val NonCancellableEdt = kotlinx.coroutines.NonCancellable + Dispatchers.EDT
