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
import dev.insight.model.CodeFile
import dev.insight.model.ReviewSource
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewCacheSession
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryNode
import dev.insight.review.ui.CameraKeys
import dev.insight.review.ui.CameraMemory
import dev.insight.review.ui.DocumentCameraHost
import dev.insight.review.ui.ReviewTileStat
import dev.insight.review.ui.SourceCanvasActions
import dev.insight.review.ui.SummaryCanvasActions
import dev.insight.review.ui.TopicCanvasActions
import dev.insight.review.ui.TopicsCanvasActions
import dev.insight.review.ui.TopicsCanvasCard
import dev.insight.review.ui.TopicsCard
import dev.insight.review.ui.TopicsCardLabels
import dev.insight.review.ui.addDeepTopicContextItem
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredContextChars
import dev.insight.ui.firstFocus
import dev.insight.ui.keepFocusWithin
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

private const val SUMMARIES_STOPPED = "Stopped. Fill summaries to continue."

/** Empty values for the kinds of saved review results Deep topics does not keep, so saving merges only topic summaries. */
private val NO_SUMMARIES = ReviewSummaries(ReviewSummaryTree(emptyList()))
private val NO_TOPICS = ReviewTopics(emptyList())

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
    private val onClose: (CanvasTabKey.DeepTopicsPage) -> Unit = {},
    private val onChanged: () -> Unit = {},
    private val openOnCanvas: ((SummaryNode) -> Unit)? = null,
    private val openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
    private val reviewDestinations: () -> Map<ReviewDestination, () -> Unit> = { emptyMap() },
    private val summaryActions: ContextSummaryActions? = null,
    private val index: DeepTopicsIndexCore? = project?.let { DeepTopicsIndex.getInstance(it).core },
    /** Input characters a topic summary request may use. */
    private val summaryContextChars: () -> Int = { configuredContextChars() },
    /** Saved topic summaries by the content of each topic, reused across scopes and sessions; null keeps them in memory. */
    private val summaryCache: ReviewCacheSession? =
        project?.let { ReviewCacheSession(ReviewDiskCache.forProject(it), DEEP_TOPIC_SUMMARY_CACHE_MODE) },
) : Disposable {
    /** Marker panel so [dev.insight.review.ui.NoteCanvas] fills the viewport and skips outer card borders. */
    class Card : JPanel(BorderLayout()) {
        init {
            firstFocus { this }
        }
    }

    val component: Card get() = presentation(null).component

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
    private var lastRequest: Pair<Triple<List<Triple<String, String, String>>, IntRange?, String?>, Boolean>? = null

    /** Whether the shown files are the current checkout, whose topics the project's [index] keeps. */
    private var liveIndex = true

    /** Topics of files that are not the current checkout, such as a revision under review: kept for this view, never saved. */
    private val isolatedIndex by lazy { DeepTopicsIndexCore({ null }, { _, _ -> }) }

    private val activeIndex: DeepTopicsIndexCore? get() = if (liveIndex) index else isolatedIndex
    private var scopeLabel: String? = null
    private var allUnits: List<DeepTopicSource> = emptyList()

    /** Every declaration of the shown files by absolute path, which the index matches saved entries against. */
    private var fileUnits: Map<String, List<DeepTopicSource>> = emptyMap()
    private var outlinedFiles: Set<String> = emptySet()

    /** Import blocks of the shown files: shown beside [allUnits], with topics derived from their labels, never classified. */
    private var importUnits: List<DeepTopicSource> = emptyList()
    private var importGroups: List<List<DeepTopicSource>> = emptyList()

    /** Saved `(qualified name, topic)` entries of imported project files outside the view, by absolute path. */
    private var importedTopics: Map<String, List<Pair<String, String>>> = emptyMap()

    /** The summary tree of [allUnits] and [importUnits], built once per extraction; answers only change its texts. */
    private var reasonTree: ReviewSummaryTree? = null
    private var unitsByPath: Map<String, DeepTopicSource> = emptyMap()
    private var sourcesByPath: Map<String, ReviewSource> = emptyMap()
    private var topics: ReviewTopics? = null
    private val reasons = HashMap<String, String>()
    private var card: TopicsCard? = null

    /** Summaries of the shown topics and subtopics, kept where a topic and everything beneath it is unchanged. */
    private var topicSummaries: ReviewSummaries? = null

    /** Set once saved summaries are loaded, so the next card restores them into [topicSummaries]. */
    private var restoreSummaries = false
    private var summaryJob: Job? = null
    private var summaryRun = 0

    init {
        summaryCache?.load(DEEP_TOPIC_SUMMARY_CACHE_CONTEXT)
    }

    private val unsubscribeIndexClear: (() -> Unit)? =
        if (project != null && index === DeepTopicsIndex.getInstance(project).core) {
            DeepTopicsIndex.getInstance(project).addClearListener(::onIndexCleared)
        } else {
            null
        }

    private val presentations = mutableMapOf<CanvasTabKey.DeepTopicsPage?, Presentation>()

    private fun presentation(page: CanvasTabKey.DeepTopicsPage?): Presentation =
        presentations.getOrPut(page) { Presentation(page).also { render(it, content()) } }

    fun component(page: CanvasTabKey.DeepTopicsPage): Card = presentation(page).component

    fun retainPages(pages: Set<CanvasTabKey.DeepTopicsPage>) {
        val iterator = presentations.iterator()
        while (iterator.hasNext()) {
            val (key, presentation) = iterator.next()
            if (key == null || key in pages) continue
            iterator.remove()
            presentation.dispose()
        }
        if (pages.isEmpty()) {
            stop()
            // No page shows the units any more: release them instead of keeping ~2x the scope's text for the review's lifetime.
            if (presentations.isEmpty()) clearUnits()
        }
    }

    private inner class Presentation(
        page: CanvasTabKey.DeepTopicsPage?,
    ) {
        val component = Card()
        val cameraMemory = CameraMemory()
        val cameraKeys = CameraKeys(component)
        val topicsCard: TopicsCanvasCard =
            TopicsCanvasCard(
                ReviewVocabulary.CODE,
                reviewed,
                sourceActions = SourceCanvasActions(showDiffCard = { path -> open(path) }),
                summaryActions = SummaryCanvasActions(),
                topicActions =
                    TopicCanvasActions(
                        generateTopics = ::classifyOrStop,
                        fillTopicSummaries = ::summarizeOrStop,
                        topicSummariesRunning = ::isSummarizing,
                        removeTopics = { if (page == null) clearTopics() else onClose(page) },
                    ),
                canvasActions =
                    TopicsCanvasActions(
                        openFile = ::open,
                        openNode = { open(it.path) },
                        showNode = { open(it.path) },
                        openLines = { node, _ -> open(node.path) },
                        toggleReviewed = { node, value ->
                            reviewed.set(node.files, value)
                            presentations.values.forEach { it.topicsCard.syncReview() }
                        },
                        refresh = { render(this, content()) },
                    ),
                project = project,
                labels =
                    TopicsCardLabels(
                        title = "Deep topics",
                        tooltip = "Functions, methods, and types grouped by responsibility using PSI",
                        closeText = if (page == null) "Clear deep topics" else "Close ${page.mode.label}",
                        entry = "symbol",
                        entries = "symbols",
                        fillSummaries = true,
                    ),
                stickHeadersToBodyViewport = true,
                fixedMode = page?.mode,
            )

        fun dispose() {
            cameraKeys.dispose()
            topicsCard.dispose()
            component.removeAll()
        }
    }

    fun setLoading(message: String) {
        placeholderMessage = message
        render()
    }

    fun setError(message: String) {
        clearUnits()
        placeholderMessage = message
        render()
    }

    /**
     * Cancels every job and drops the extracted units, topics and sources, so a view no page shows keeps no copy of the
     * scope's text. The next [updateFiles] extracts again; saved topics and summaries come back from the index and disk cache.
     */
    private fun clearUnits() {
        extractRun++
        extractJob?.cancel()
        extractJob = null
        stopClassification()
        stopSummaries()
        topicSummaries = null
        lastRequest = null
        allUnits = emptyList()
        fileUnits = emptyMap()
        outlinedFiles = emptySet()
        importUnits = emptyList()
        importGroups = emptyList()
        importedTopics = emptyMap()
        wholeFiles = emptySet()
        reasonTree = null
        unitsByPath = emptyMap()
        sourcesByPath = emptyMap()
        topics = null
        reasons.clear()
        card = null
    }

    /**
     * Cancels extraction and classification, for when the page is removed but the view is kept: no model requests or
     * saves continue without a visible Stop control. Showing the files again extracts them again if needed.
     */
    fun stop() {
        var stopped = false
        if (extractJob?.isActive == true) {
            extractRun++
            extractJob?.cancel()
            extractJob = null
            lastRequest = null
        }
        if (classifyJob?.isActive == true) {
            stopClassification()
            status = "Stopped. Classify again to continue."
            stopped = true
            card = null
        }
        if (summaryJob?.isActive == true) {
            stopSummaries()
            status = SUMMARIES_STOPPED
            stopped = true
            card = null
        }
        // The stopped jobs no longer render, and showing the same files again keeps this component: draw the
        // stopped state now, or the kept card would still offer Stop with classification disabled.
        if (stopped) render()
    }

    private fun isExtracting(): Boolean = extractJob?.isActive == true

    fun updateFiles(
        files: List<CodeFile>,
        scopeLabel: String? = null,
        targetLines: IntRange? = null,
        targetName: String? = null,
        /** False for sources that are not the current checkout, so classifying them never rewrites the project's index. */
        liveIndex: Boolean = true,
    ) {
        this.scopeLabel = scopeLabel
        val request = Triple(files.map { Triple(it.path, it.absolutePath, it.fingerprint) }, targetLines, targetName) to liveIndex
        if (request == lastRequest && (extractJob?.isActive == true || topics != null)) return
        lastRequest = request
        if (liveIndex != this.liveIndex) {
            // Topics read from one index must not be shown, or saved, as the other's.
            stopClassification()
            stopSummaries()
            this.liveIndex = liveIndex
            topics = null
            reasons.clear()
            topicSummaries = null
        }
        sourcesByPath = files.associateBy { it.path }

        if (files.isEmpty()) {
            extractRun++
            extractJob?.cancel()
            extractJob = null
            stopClassification()
            stopSummaries()
            allUnits = emptyList()
            fileUnits = emptyMap()
            outlinedFiles = emptySet()
            importUnits = emptyList()
            importGroups = emptyList()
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
        val wasSummarizing = summaryJob?.isActive == true
        stopClassification()
        stopSummaries()
        if (wasClassifying) status = "Stopped because the files changed. Classify again to continue."
        if (wasSummarizing) status = "Stopped because the files changed. Fill summaries to continue."

        if (project == null) {
            val extractions = files.map { deepTopicExtraction(it, outline = null, targetLines, targetName) }
            val units = extractions.flatMap { it.units }
            val declarations = extractions.flatMap { it.fileUnits.entries }.associate { it.key to it.value }
            val extraction = DeepTopicExtraction(units, declarations, emptySet())
            applyExtractedUnits(extraction, targetLines == null, activeIndex?.restore(units).orEmpty())
            return
        }

        val core = activeIndex
        val live = this.liveIndex
        extractJob =
            scope.value.launch {
                try {
                    val extraction = extractDeepTopicUnits(project, files, targetLines, targetName)
                    summaryCache?.preload(DEEP_TOPIC_SUMMARY_CACHE_CONTEXT)
                    clearJob?.join()
                    val (saved, imported) =
                        withContext(Dispatchers.IO) {
                            core?.restore(extraction.units).orEmpty() to
                                core?.takeIf { live }?.let { importedEntries(it, extraction) }.orEmpty()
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
                            placeholderMessage = extractionFailureMessage(e)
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
        stopSummaries()
        restoreSummaries = summaryCache != null
        val units = extraction.units
        allUnits = units
        fileUnits = extraction.fileUnits
        outlinedFiles = extraction.outlinedFiles
        importUnits = extraction.imports
        importGroups = deepTopicImportGroups(importUnits)
        importedTopics = imported
        wholeFiles = if (wholeFileScope) fileUnits.keys else emptySet()
        reasonTree = null
        unitsByPath = (units + importUnits).associateBy { it.path }
        val restored = restoreSavedTopics(deepTopicsFor(units, topics), saved, reasons)
        topics = restored
        reasons.keys.retainAll(restored.labels.keys)
        reviewed.restore(units + importUnits)
        presentations.values.forEach { it.cameraMemory.clear() }
        placeholderMessage = null
        card = null
        render()
        onChanged()
    }

    internal fun stats(): List<ReviewTileStat> = deepTopicStats(topics)

    private fun content(): TopicsCard? {
        val current = topics ?: return null
        val canRun = classifyJob?.isActive != true && !isExtracting() && clearJob?.isActive != true && !isSummarizing()
        card?.takeIf { it.canRun == canRun }?.let { return it }
        val tree = reasonTree ?: deepTopicReasonTree(allUnits + importUnits).also { reasonTree = it }
        // Derived after every change of labels, so import blocks follow the code they import as it is classified.
        val derived = deriveGroupedImportTopics(importGroups, allUnits, current.labels, importedTopics)
        val (shown, shownReasons) = withDerivedTopics(current, allUnits + importUnits, reasons, derived)
        val summaries = shownTopicSummaries(shown)
        return TopicsCard(shown, deepTopicReasons(tree, shownReasons), canRun = canRun, topicSummaries = summaries).also { card = it }
    }

    /** The summaries of [shown]'s topics: unchanged topics keep theirs, and saved ones fill the rest once loaded. */
    private fun shownTopicSummaries(shown: ReviewTopics): ReviewSummaries {
        val previous = topicSummaries
        var next = deepTopicSummariesFor(shown, previous)
        val cache = summaryCache
        if (cache != null && (next !== previous || restoreSummaries) && cache.isLoaded(DEEP_TOPIC_SUMMARY_CACHE_CONTEXT)) {
            restoreSummaries = false
            next = cache.restoreSummaries(ReviewDiskCache.FILLED, next)
        }
        topicSummaries = next
        return next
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
        presentations.values.forEach { render(it, content) }
    }

    private fun render(
        presentation: Presentation,
        content: TopicsCard?,
    ) = keepFocusWithin(presentation.component) { renderTopics(presentation, content) }

    private fun renderTopics(
        presentation: Presentation,
        content: TopicsCard?,
    ) {
        val component = presentation.component
        val cameraKeys = presentation.cameraKeys
        presentation.topicsCard.update(content)
        component.removeAll()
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
            val shownStatus = deepTopicsStatusLine(scopeLabel, isExtracting(), status)
            component.add(
                presentation.topicsCard.card(
                    content,
                    generationRunning = running,
                    status = shownStatus,
                    entryMenu = entryMenu(content),
                    camera =
                        DocumentCameraHost(presentation.cameraMemory, ownsKeys = true) { panel ->
                            cameraKeys.target = panel
                        },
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
        // Topics of a revision are not in the project's index, so clearing it leaves them.
        if (!liveIndex) return
        clearEpoch++
        stopClassification()
        stopSummaries()
        summaryCache?.forget(ReviewDiskCache.FILLED)
        topicSummaries = null
        restoreSummaries = false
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
        stopSummaries()
        clearEpoch++
        val declarations = fileUnits
        val units = allUnits
        val files = wholeFiles
        val store = project?.takeIf { liveIndex }?.let(DeepTopicsIndex::getInstance)
        val core = activeIndex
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

    private fun stopSummaries() {
        summaryRun++
        summaryJob?.cancel()
        summaryJob = null
    }

    internal fun isSummarizing(): Boolean = summaryJob?.isActive == true

    /**
     * Fills the missing summaries of every topic and subtopic, or stops the run. Symbols take their classification reasons
     * as summaries where they have one; topics are written bottom up from the summaries of their symbols and subtopics.
     */
    internal fun summarizeOrStop() {
        if (isSummarizing()) {
            stopSummaries()
            status = SUMMARIES_STOPPED
            card = null
            render()
            return
        }
        val content = content() ?: return
        if (!content.canRun || content.topics.labels.isEmpty()) return
        val start = deepTopicSummaryStart(content.topicSummaries, content.summaries)
        topicSummaries = start
        if (start.complete) {
            summaryCache?.save(NO_SUMMARIES, NO_TOPICS, start)
            card = null
            render()
            return
        }
        val tree = start.tree
        val evidence = DeepTopicSummaryEvidence(scopeLabel)
        val current = ++summaryRun

        fun isCurrent() = current == summaryRun
        status = "Summarizing topics…"
        card = null
        summaryJob =
            scope.value.launch {
                suspend fun summarize(progress: RawProgressReporter?) {
                    val complete =
                        try {
                            completion()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            LOG.info("Deep topics model is not usable: ${e.message}")
                            status = modelUnusableStatus(e)
                            return
                        }
                    if (complete == null) {
                        status = "No model is configured. Set one up in Insight Chat settings."
                        return
                    }
                    val contextChars = withContext(Dispatchers.EDT) { summaryContextChars() }
                    val result =
                        withContext(Dispatchers.Default) {
                            summarizeDeepTopics(
                                complete,
                                start,
                                evidence,
                                save = { entries ->
                                    withContext(Dispatchers.EDT) {
                                        val known = topicSummaries
                                        // Topics that changed since the run started end it rather than take its answers.
                                        if (!isCurrent() || known == null || known.tree !== tree) {
                                            throw CancellationException("The topics changed")
                                        }
                                        known.summarize(entries).also {
                                            topicSummaries = it
                                            summaryCache?.save(NO_SUMMARIES, NO_TOPICS, it)
                                            scheduleRender()
                                        }
                                    }
                                },
                                onProgress = { done, total ->
                                    withContext(Dispatchers.EDT) {
                                        progress?.fraction(progressFraction(done, total))
                                        progress?.text("$done of $total topic summaries")
                                        if (isCurrent()) status = summarizingProgressStatus(done, total)
                                    }
                                },
                                maxContextChars = contextChars,
                            )
                        }
                    if (isCurrent()) {
                        status = lastFailureStatus(result.error)
                            ?: "Some topics could not be summarized. Fill summaries to continue.".takeUnless { result.summaries.complete }
                    }
                }
                try {
                    if (project == null) {
                        summarize(null)
                    } else {
                        withBackgroundProgress(project, "Summarizing deep topics", cancellable = true) {
                            reportRawProgress { summarize(it) }
                        }
                    }
                } catch (e: CancellationException) {
                    if (isCurrent()) status = SUMMARIES_STOPPED
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Deep topic summaries failed", e)
                    if (isCurrent()) status = topicSummariesFailedStatus(e)
                } finally {
                    if (isCurrent()) {
                        summaryJob = null
                        card = null
                        render()
                        onChanged()
                    }
                }
            }
        render()
    }

    internal fun classifyOrStop() {
        if (classifyJob?.isActive == true) {
            stopClassification()
            status = "Stopped. Classify again to continue."
            card = null
            render()
            return
        }
        // Symbols being replaced must not be classified: their answers could land on the new symbols.
        if (isExtracting() || clearJob?.isActive == true || isSummarizing()) return
        val currentTopics = topics ?: return
        val units = allUnits
        if (units.isEmpty()) return
        val core = activeIndex
        val generation = core?.generation
        val savedPaths = mutableSetOf<String>()
        val store = project?.takeIf { liveIndex }?.let(DeepTopicsIndex::getInstance)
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
        status = classifyingStartStatus(units.size - start.labels.size)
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
                            status = modelUnusableStatus(e)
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
                                                    val sourceExists = store == null || !Files.notExists(Path.of(unit.absolutePath))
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
                                        progress?.fraction(progressFraction(done, total))
                                        progress?.text("$done of $total symbols classified")
                                        if (isCurrent()) status = classifyingProgressStatus(done, total)
                                    }
                                },
                                onAnswer = { _, answer -> answerReason = deepTopicReason(answer) },
                            )
                        }
                    if (isCurrent()) {
                        status = lastFailureStatus(result.error)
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
                    if (isCurrent()) status = classificationFailedStatus(e)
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
        stopSummaries()
        summaryCache?.close()
        if (scope.isInitialized()) scope.value.cancel()
        presentations.values.forEach { it.dispose() }
        presentations.clear()
    }
}
