package dev.insight.codereview

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.RawProgressReporter
import com.intellij.platform.util.progress.reportRawProgress
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.ChatTool
import dev.insight.agent.findSourceFile
import dev.insight.agent.projectContextTools
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.llm.CompletionFn
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryNode
import dev.insight.review.ui.CameraKeys
import dev.insight.review.ui.CameraMemory
import dev.insight.review.ui.DeepDocumentHost
import dev.insight.review.ui.DeepTopicsDocumentPanel
import dev.insight.review.ui.ReviewTileStat
import dev.insight.review.ui.SourceCanvasActions
import dev.insight.review.ui.SummaryCanvasActions
import dev.insight.review.ui.TopicCanvasActions
import dev.insight.review.ui.TopicsCanvasActions
import dev.insight.review.ui.TopicsCanvasCard
import dev.insight.review.ui.TopicsCard
import dev.insight.review.ui.TopicsCardLabels
import dev.insight.review.ui.addDeepTopicContextItem
import dev.insight.review.ui.countStat
import dev.insight.review.ui.tileCount
import dev.insight.settings.ChatSettings
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.SwingConstants

private val LOG = logger<DeepTopicsView>()

private const val RENDER_BATCH_MS = 150L

/**
 * The selected model's completion with its client created now, on IO: a missing or invalid model fails here, once, rather
 * than in every symbol's retried request.
 */
internal suspend fun configuredCompletion(): CompletionFn {
    val client = withContext(Dispatchers.IO) { ChatSettings.getInstance().createClient() }
    return client::complete
}

/**
 * Reusable Swing view for Deep topics: decomposes [CodeFile]s into PSI symbol atoms ([DeepTopicSource]),
 * classifies them with [deepTopicGenerator], and renders them via [TopicsCanvasCard].
 * Used both as a page in Code Review and inside the standalone [DeepTopicsEditor].
 */
internal class DeepTopicsView(
    private val project: Project?,
    /** Opens a symbol; [absolutePath] tells apart files with the same relative path under different content roots. */
    private val openAt: (path: String, absolutePath: String, line: Int) -> Unit = { path, absolutePath, line ->
        if (project != null) {
            findSourceFile(
                project,
                path,
                absolutePath,
            )?.let { OpenFileDescriptor(project, it, (line - 1).coerceAtLeast(0), 0).navigate(true) }
        }
    },
    /** Resolved once before a run; throws, or returns null, when no model is usable, so no symbol is attempted. */
    private val completion: suspend () -> CompletionFn? = { configuredCompletion() },
    private val tools: () -> List<ChatTool> = { project?.let(::projectContextTools).orEmpty() },
    private val onClose: (() -> Unit)? = null,
    private val onChanged: () -> Unit = {},
    private val openOnCanvas: ((SummaryNode) -> Unit)? = null,
    private val openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    private val reviewDestinations: () -> Map<ReviewDestination, () -> Unit> = { emptyMap() },
    private val summaryActions: ContextSummaryActions? = null,
    private val index: DeepTopicsIndexCore? = project?.let { DeepTopicsIndex.getInstance(it).core },
) : Disposable {
    /** Marker panel so [dev.insight.review.ui.NoteCanvas] fills the viewport and skips outer card borders. */
    class Card : JPanel(BorderLayout())

    val component = Card()

    private val scope = lazy { uiCoroutineScope(project) }
    private val reviewed = ReviewedFiles()
    private var extractJob: Job? = null
    private var extractRun = 0
    private var classifyJob: Job? = null
    private var classifyRun = 0
    private var clearEpoch = 0
    private var clearJob: Job? = null
    private var wholeFiles: Set<String> = emptySet()
    private var status: String? = null
    private var placeholderMessage: String? = "Loading code symbols…"
    private var renderQueued = false

    /** The request by content: reloaded [CodeFile]s are new objects even when their text is unchanged. */
    private var lastRequest: Triple<List<Triple<String, String, String>>, IntRange?, String?>? = null
    private var scopeLabel: String? = null
    private var allUnits: List<DeepTopicSource> = emptyList()

    /** Every declaration of the shown files by absolute path, which the index matches saved entries against. */
    private var fileUnits: Map<String, List<DeepTopicSource>> = emptyMap()
    private var outlinedFiles: Set<String> = emptySet()

    /** Import blocks of the shown files: shown beside [allUnits], with topics derived from their labels, never classified. */
    private var importUnits: List<DeepTopicSource> = emptyList()

    /** Saved `(qualified name, topic)` entries of imported project files outside the view, by absolute path. */
    private var importedTopics: Map<String, List<Pair<String, String>>> = emptyMap()

    /** The summary tree of [allUnits] and [importUnits], built once per extraction; answers only change its texts. */
    private var reasonTree: ReviewSummaryTree? = null
    private var unitsByPath: Map<String, DeepTopicSource> = emptyMap()
    private var sourcesByPath: Map<String, ReviewSource> = emptyMap()
    private var topics: ReviewTopics? = null
    private val reasons = HashMap<String, String>()
    private var card: TopicsCard? = null
    private val unsubscribeIndexClear: (() -> Unit)? =
        if (project != null && index === DeepTopicsIndex.getInstance(project).core) {
            DeepTopicsIndex.getInstance(project).addClearListener(::onIndexCleared)
        } else {
            null
        }

    private val topicsCard: TopicsCanvasCard =
        TopicsCanvasCard(
            ReviewVocabulary.CODE,
            reviewed,
            sourceActions = SourceCanvasActions(showDiffCard = { path -> open(path) }),
            summaryActions = SummaryCanvasActions(),
            topicActions =
                TopicCanvasActions(
                    generateTopics = ::classifyOrStop,
                    removeTopics = { onClose?.invoke() ?: clearTopics() },
                ),
            canvasActions =
                TopicsCanvasActions(
                    openFile = ::open,
                    openNode = { open(it.path) },
                    showNode = { open(it.path) },
                    openLines = { node, _ -> open(node.path) },
                    toggleReviewed = { node, value ->
                        reviewed.set(node.files, value)
                        topicsCard.syncReview()
                    },
                    refresh = ::render,
                ),
            project = project,
            labels =
                TopicsCardLabels(
                    title = "Deep topics",
                    tooltip = "Functions, methods, and types grouped by responsibility using PSI",
                    command = "Classify",
                    closeText = if (onClose != null) "Remove deep topics" else "Clear deep topics",
                    entry = "symbol",
                    entries = "symbols",
                ),
            stickHeadersToBodyViewport = true,
        )

    /** Where the Document view's camera is and the way back, kept across rebuilds of the card. */
    private val cameraMemory = CameraMemory()

    /** Zoom and navigation keys for whichever Document view is shown. */
    private val cameraKeys = CameraKeys(component)

    /** The Document view shown now, if any. */
    internal var documentPanel: DeepTopicsDocumentPanel? = null
        private set

    fun setLoading(message: String) {
        placeholderMessage = message
        render()
    }

    fun setError(message: String) {
        extractRun++
        extractJob?.cancel()
        extractJob = null
        stopClassification()
        lastRequest = null
        allUnits = emptyList()
        fileUnits = emptyMap()
        outlinedFiles = emptySet()
        importUnits = emptyList()
        importedTopics = emptyMap()
        wholeFiles = emptySet()
        reasonTree = null
        unitsByPath = emptyMap()
        sourcesByPath = emptyMap()
        topics = null
        reasons.clear()
        card = null
        placeholderMessage = message
        render()
    }

    /**
     * Cancels extraction and classification, for when the page is removed but the view is kept: no model requests or
     * saves continue without a visible Stop control. Showing the files again extracts them again if needed.
     */
    fun stop() {
        if (extractJob?.isActive == true) {
            extractRun++
            extractJob?.cancel()
            extractJob = null
            lastRequest = null
        }
        if (classifyJob?.isActive == true) {
            stopClassification()
            status = "Stopped. Classify again to continue."
            card = null
        }
    }

    private fun isExtracting(): Boolean = extractJob?.isActive == true

    fun updateFiles(
        files: List<CodeFile>,
        scopeLabel: String? = null,
        targetLines: IntRange? = null,
        targetName: String? = null,
    ) {
        this.scopeLabel = scopeLabel
        val request = Triple(files.map { Triple(it.path, it.absolutePath, it.text) }, targetLines, targetName)
        if (request == lastRequest && (extractJob?.isActive == true || topics != null)) return
        lastRequest = request
        sourcesByPath = files.associateBy { it.path }

        if (files.isEmpty()) {
            extractRun++
            extractJob?.cancel()
            extractJob = null
            stopClassification()
            allUnits = emptyList()
            fileUnits = emptyMap()
            outlinedFiles = emptySet()
            importUnits = emptyList()
            importedTopics = emptyMap()
            wholeFiles = emptySet()
            reasonTree = null
            unitsByPath = emptyMap()
            topics = ReviewTopics(emptyList())
            reasons.clear()
            card = null
            placeholderMessage = null
            render()
            onChanged()
            return
        }

        val currentExtract = ++extractRun
        val startClearEpoch = clearEpoch
        extractJob?.cancel()
        val wasClassifying = classifyJob?.isActive == true
        stopClassification()
        if (wasClassifying) status = "Stopped because the files changed. Classify again to continue."

        if (project == null) {
            val extractions = files.map { deepTopicExtraction(it, outline = null, targetLines, targetName) }
            val units = extractions.flatMap { it.units }
            val declarations = extractions.flatMap { it.fileUnits.entries }.associate { it.key to it.value }
            val extraction = DeepTopicExtraction(units, declarations, emptySet())
            applyExtractedUnits(extraction, targetLines == null, index?.restore(units).orEmpty())
            return
        }

        extractJob =
            scope.value.launch {
                try {
                    val extraction = extractDeepTopicUnits(project, files, targetLines, targetName)
                    clearJob?.join()
                    val (saved, imported) =
                        withContext(Dispatchers.IO) {
                            index?.restore(extraction.units).orEmpty() to index?.let { importedEntries(it, extraction) }.orEmpty()
                        }
                    withContext(Dispatchers.EDT) {
                        if (currentExtract == extractRun) {
                            extractJob = null
                            val unchanged = clearEpoch == startClearEpoch
                            applyExtractedUnits(
                                extraction,
                                targetLines == null,
                                if (unchanged) saved else emptyMap(),
                                if (unchanged) imported else emptyMap(),
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Deep topics PSI extraction failed", e)
                    withContext(Dispatchers.EDT) {
                        if (currentExtract == extractRun) {
                            extractJob = null
                            lastRequest = null
                            placeholderMessage = "Could not extract symbols: ${e.message ?: e.javaClass.simpleName}"
                            render()
                        }
                    }
                }
            }
        // The old symbols stay visible, but cannot be classified until the new ones replace them.
        placeholderMessage = "Extracting PSI symbols…"
        card = null
        render()
    }

    /** Shows [units], keeping the labels already shown and restoring the [saved] topics of unchanged atoms. */
    private fun applyExtractedUnits(
        extraction: DeepTopicExtraction,
        wholeFileScope: Boolean,
        saved: Map<String, DeepTopicEntry> = emptyMap(),
        imported: Map<String, List<Pair<String, String>>> = emptyMap(),
    ) {
        // A run started on the previous symbols must not save its answers onto these.
        stopClassification()
        val units = extraction.units
        allUnits = units
        fileUnits = extraction.fileUnits
        outlinedFiles = extraction.outlinedFiles
        importUnits = extraction.imports
        importedTopics = imported
        wholeFiles = if (wholeFileScope) fileUnits.keys else emptySet()
        reasonTree = null
        unitsByPath = (units + importUnits).associateBy { it.path }
        var restored = deepTopicsFor(units, topics)
        for ((path, entry) in saved) {
            if (path in restored.labels) continue
            restored = runCatching { restored.assign(path, entry.topic) }.getOrDefault(restored)
            if (path in restored.labels) entry.reason?.let { reasons[path] = it }
        }
        topics = restored
        reasons.keys.retainAll(restored.labels.keys)
        reviewed.restore(units + importUnits)
        cameraMemory.clear()
        placeholderMessage = null
        card = null
        render()
        onChanged()
    }

    internal fun stats(): List<ReviewTileStat> {
        val current = topics ?: return emptyList()
        if (current.labels.isEmpty()) return emptyList()
        val classified = current.labels.size
        return listOf(
            countStat(
                current.labels.values
                    .distinct()
                    .size,
                "topic",
            ),
            ReviewTileStat("${tileCount(classified)} / ${tileCount(current.files.size)}", "symbols classified"),
        )
    }

    private fun content(): TopicsCard? {
        val current = topics ?: return null
        val canRun = classifyJob?.isActive != true && !isExtracting() && clearJob?.isActive != true
        card?.takeIf { it.canRun == canRun }?.let { return it }
        val tree = reasonTree ?: deepTopicReasonTree(allUnits + importUnits).also { reasonTree = it }
        // Derived after every change of labels, so import blocks follow the code they import as it is classified.
        val derived = deriveImportTopics(importUnits, allUnits, current.labels, importedTopics)
        val shown =
            if (derived.isEmpty()) {
                current
            } else {
                ReviewTopics(allUnits + importUnits, current.labels + derived.mapValues { it.value.label })
            }
        val shownReasons = if (derived.isEmpty()) reasons else reasons + derived.mapValues { it.value.reason }
        return TopicsCard(shown, deepTopicReasons(tree, shownReasons), canRun = canRun).also { card = it }
    }

    /** Saved entries of the project files [extraction]'s imports resolve to, other than the files it shows. */
    private fun importedEntries(
        core: DeepTopicsIndexCore,
        extraction: DeepTopicExtraction,
    ): Map<String, List<Pair<String, String>>> {
        val targets =
            extraction.imports
                .flatMap { unit -> unit.imports.mapNotNull { it.target?.absolutePath } }
                .filterTo(LinkedHashSet()) { it !in extraction.fileUnits }
        return targets
            .mapNotNull { path ->
                core
                    .entries(path)
                    ?.entries
                    ?.map { it.qualifiedName to it.topic }
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { path to it }
            }.toMap()
    }

    /** Coalesces the refreshes of a run's answers into one render per [RENDER_BATCH_MS]. */
    private fun scheduleRender() {
        card = null
        if (renderQueued) return
        renderQueued = true
        scope.value.launch(Dispatchers.EDT) {
            try {
                delay(RENDER_BATCH_MS)
            } finally {
                renderQueued = false
            }
            card = null
            render()
            onChanged()
        }
    }

    private fun render() {
        val content = content()
        topicsCard.update(content)
        component.removeAll()
        documentPanel = null
        cameraKeys.target = null
        if (content == null) {
            val text = placeholderMessage ?: "Deep topics appear once symbols are loaded."
            component.add(
                JBLabel(text, SwingConstants.CENTER).apply {
                    foreground = UIUtil.getContextHelpForeground()
                },
                BorderLayout.CENTER,
            )
        } else {
            val running = classifyJob?.isActive == true
            val extracting = "Extracting PSI symbols…".takeIf { isExtracting() }
            val shownStatus =
                listOfNotNull(
                    scopeLabel?.takeIf { it.isNotBlank() },
                    extracting ?: status,
                ).joinToString(" · ").ifEmpty { null }
            component.add(
                topicsCard.card(
                    content,
                    documentZoom = 1.0,
                    controls = JPanel(),
                    generationRunning = running,
                    status = shownStatus,
                    entryMenu = entryMenu(content),
                    deepDocument =
                        DeepDocumentHost(cameraMemory) { panel ->
                            documentPanel = panel
                            cameraKeys.target = panel
                        },
                    installWheelZoom = {},
                ),
                BorderLayout.CENTER,
            )
            if (!running && status != null) {
                component.add(
                    JBLabel(status!!).apply {
                        name = "deep-topics-status"
                        foreground = UIUtil.getContextHelpForeground()
                        border = JBUI.Borders.empty(4, 10)
                        setAllowAutoWrapping(true)
                        setCopyable(true)
                    },
                    BorderLayout.SOUTH,
                )
            }
        }
        component.revalidate()
        component.repaint()
    }

    private fun entryMenu(content: TopicsCard): ((String) -> JPopupMenu)? {
        val ownerProject = project ?: return null
        val nodes by lazy {
            content.reading.tree.nodes
                .associateBy { it.identity }
        }
        return { identity ->
            JPopupMenu().apply {
                val node = nodes[identity] ?: return@apply
                val units = node.files.mapNotNull(unitsByPath::get)
                addDeepTopicContextItem(
                    this,
                    ownerProject,
                    node.label,
                    units,
                    sourcesByPath,
                    openOnCanvas,
                    openOnWall,
                    reviewDestinations(),
                    summaryActions,
                )
            }
        }
    }

    private fun open(path: String) {
        val unit = unitsByPath[path] ?: return
        openAt(unit.filePath, unit.absolutePath, unit.lines.first)
    }

    private fun onIndexCleared() {
        clearEpoch++
        stopClassification()
        topics = topics?.let { ReviewTopics(allUnits) }
        importedTopics = emptyMap()
        reasons.clear()
        status = null
        card = null
        render()
        onChanged()
    }

    private fun clearTopics() {
        if (clearJob?.isActive == true) return
        stopClassification()
        clearEpoch++
        val declarations = fileUnits
        val units = allUnits
        val files = wholeFiles
        val store = project?.let(DeepTopicsIndex::getInstance)
        val core = index
        if (core != null) {
            val generation = core.generation
            clearJob =
                scope.value.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        withContext(Dispatchers.IO + NonCancellable) {
                            val paths = core.mutate(generation) { core.remove(units, files) { declarations[it].orEmpty() } }
                            store?.requestEditorRefresh(paths)
                        }
                    } finally {
                        if (isActive) {
                            clearJob = null
                            render()
                        }
                    }
                }
        }
        topics = ReviewTopics(allUnits)
        reasons.clear()
        status = null
        card = null
        render()
        onChanged()
    }

    private fun stopClassification() {
        classifyRun++
        classifyJob?.cancel()
        classifyJob = null
    }

    internal fun isRunning(): Boolean = classifyJob?.isActive == true

    internal fun classifyOrStop() {
        if (classifyJob?.isActive == true) {
            stopClassification()
            status = "Stopped. Classify again to continue."
            card = null
            render()
            return
        }
        // Symbols being replaced must not be classified: their answers could land on the new symbols.
        if (isExtracting() || clearJob?.isActive == true) return
        val currentTopics = topics ?: return
        val units = allUnits
        if (units.isEmpty()) return
        val core = index
        val generation = core?.generation
        val savedPaths = mutableSetOf<String>()
        val store = project?.let(DeepTopicsIndex::getInstance)
        val classified = unitsByPath
        val declarations = fileUnits
        val parsedFiles = outlinedFiles

        fun declarationsOf(unit: DeepTopicSource) = declarations[unit.absolutePath].orEmpty()

        /** Whether [path] still names the very symbol this run classified, not a newer extraction's. */
        fun isShown(path: String) = classified[path] != null && unitsByPath[path] === classified[path]
        val again = units.all { it.path in currentTopics.labels }
        val start = if (again) ReviewTopics(units) else currentTopics
        if (again) {
            topics = ReviewTopics(units)
            reasons.clear()
        }
        val current = ++classifyRun

        fun isCurrent() = current == classifyRun
        status = "Classifying ${units.size - start.labels.size} symbols…"
        card = null
        classifyJob =
            scope.value.launch {
                var running = start

                suspend fun classify(progress: RawProgressReporter?) {
                    // Checked once, so a missing or broken model setup is reported before any symbol is attempted.
                    val complete =
                        try {
                            completion()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            LOG.info("Deep topics model is not usable: ${e.message}")
                            status = "The model could not be used: ${e.message ?: e.javaClass.simpleName} Check Insight Chat settings."
                            return
                        }
                    if (complete == null) {
                        status = "No model is configured. Set one up in Insight Chat settings."
                        return
                    }
                    val generator = deepTopicGenerator(complete, tools())
                    val result =
                        withContext(Dispatchers.Default) {
                            var answerReason: String? = null
                            generator.run(
                                running,
                                focus = "",
                                save = { path, topic ->
                                    running = running.assign(path, topic)
                                    val unit = classified.getValue(path)
                                    val reason = answerReason
                                    val displayTopic = running.labels.getValue(path)
                                    if (core != null && generation != null) {
                                        withContext(Dispatchers.IO) {
                                            val context = currentCoroutineContext()
                                            savedPaths +=
                                                core.mutate(generation) {
                                                    context.ensureActive()
                                                    val sourceExists = project == null || !Files.notExists(Path.of(unit.absolutePath))
                                                    if (sourceExists &&
                                                        core.put(
                                                            unit,
                                                            displayTopic,
                                                            reason,
                                                            declarationsOf(unit),
                                                            pruneMissing =
                                                                unit.absolutePath in parsedFiles,
                                                        )
                                                    ) {
                                                        setOf(unit.absolutePath)
                                                    } else {
                                                        emptySet()
                                                    }
                                                }
                                        }
                                    }
                                    withContext(Dispatchers.EDT) {
                                        if (isCurrent() && isShown(path)) {
                                            reason?.let { reasons[path] = it }
                                            topics = topics?.let { known -> runCatching { known.assign(path, topic) }.getOrDefault(known) }
                                            scheduleRender()
                                        }
                                    }
                                    running
                                },
                                onProgress = { done, total ->
                                    withContext(Dispatchers.EDT) {
                                        progress?.fraction(if (total == 0) 1.0 else done.toDouble() / total)
                                        progress?.text("$done of $total symbols classified")
                                        if (isCurrent()) status = "Classifying… $done of $total symbols"
                                    }
                                },
                                onAnswer = { _, answer -> answerReason = deepTopicReason(answer) },
                            )
                        }
                    if (isCurrent()) {
                        status = result.error?.let { "Last failure: ${it.take(300)}" }
                    }
                }
                try {
                    if (project == null) {
                        classify(null)
                    } else {
                        withBackgroundProgress(project, "Classifying code symbols", cancellable = true) {
                            reportRawProgress { classify(it) }
                        }
                    }
                } catch (e: CancellationException) {
                    if (isCurrent()) status = "Stopped. Classify again to continue."
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Deep topic classification failed", e)
                    if (isCurrent()) status = "Classification failed: ${e.message ?: e.javaClass.simpleName}"
                } finally {
                    store?.requestEditorRefresh(savedPaths.toSet())
                    if (isCurrent()) {
                        classifyJob = null
                        card = null
                        render()
                        onChanged()
                    }
                }
            }
        render()
    }

    override fun dispose() {
        unsubscribeIndexClear?.invoke()
        extractRun++
        extractJob?.cancel()
        extractJob = null
        stopClassification()
        if (scope.isInitialized()) scope.value.cancel()
        cameraKeys.dispose()
        topicsCard.dispose()
    }
}
