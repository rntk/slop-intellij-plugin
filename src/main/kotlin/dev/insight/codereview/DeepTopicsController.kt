package dev.insight.codereview

import com.intellij.openapi.diagnostic.logger
import dev.insight.agent.ChatTool
import dev.insight.core.LatestRun
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeFile
import dev.insight.prompts.Prompts
import dev.insight.review.ReviewCacheSession
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewTopics
import dev.insight.review.ui.TopicsCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext

private val LOG = logger<DeepTopicsController>()

private const val RENDER_BATCH_MS = 150L

private const val CLASSIFICATION_STOPPED = "Stopped. Classify again to continue."
private const val SUMMARIES_STOPPED = "Stopped. Fill summaries to continue."
private const val NO_MODEL = "No model is configured. Set one up in Insight Chat settings."

/** Empty values for the kinds of saved review results Deep topics does not keep, so saving merges only topic summaries. */
private val NO_SUMMARIES = ReviewSummaries(ReviewSummaryTree(emptyList()))
private val NO_TOPICS = ReviewTopics(emptyList())

/** What [DeepTopicsController] needs from the open project. */
internal interface DeepTopicsHost {
    suspend fun extract(
        files: List<CodeFile>,
        targetLines: IntRange?,
        targetName: String?,
    ): DeepTopicExtraction

    /** Runs [work] under a cancellable background progress titled [title]. */
    suspend fun withProgress(
        title: String,
        work: suspend (report: (fraction: Double, text: String) -> Unit) -> Unit,
    )

    /** Redraws the topics shown in the editors of the files at [paths], whose saved topics changed. */
    fun refreshEditors(paths: Set<String>)
}

/** Shows what [DeepTopicsController] holds. */
internal interface DeepTopicsDisplay {
    /** The atoms were replaced by [units], import blocks included; [render] follows. */
    fun unitsReplaced(units: List<DeepTopicSource>)

    fun render()

    /** The topics changed, after [render]. */
    fun topicsChanged()
}

/**
 * The state behind [DeepTopicsView]: extracts the atoms of the files in scope, then classifies them and summarizes their
 * topics on request, one of these at a time.
 *
 * Confined to one thread: [scope] must dispatch to the context [ui], and every method is called there.
 */
internal class DeepTopicsController(
    /** Null without a project: files are then split without PSI, at once, and runs show no background progress. */
    private val host: DeepTopicsHost?,
    private val scope: () -> CoroutineScope,
    private val ui: CoroutineContext,
    /** Resolved once before a run; throws, or returns null, when no model is usable, so no symbol is attempted. */
    private val completion: suspend () -> CompletionFn?,
    private val tools: () -> List<ChatTool>,
    /** The project's saved topics, used while the shown files are the current checkout. */
    private val index: DeepTopicsIndexCore?,
    /** Input characters a topic summary request may use. */
    private val summaryContextChars: () -> Int,
    /** The current prompts; read once per run. */
    private val prompts: () -> Prompts,
    /** Saved topic summaries by the content of each topic, reused across scopes and sessions; null keeps them in memory. */
    private val summaryCache: ReviewCacheSession?,
    private val display: DeepTopicsDisplay,
) {
    private val extraction = LatestRun()
    private val classification = LatestRun()
    private val summarizing = LatestRun()
    private var clearEpoch = 0
    private var clearJob: Job? = null
    private var renderQueued = false

    /** The request by content: reloaded [CodeFile]s are new objects even when their text is unchanged. */
    private var lastRequest: Pair<Triple<List<Triple<String, String, String>>, IntRange?, String?>, Boolean>? = null

    /** Whether the shown files are the current checkout, whose topics the project's [index] keeps. */
    private var liveIndex = true

    /** Topics of files that are not the current checkout, such as a revision under review: kept for this view, never saved. */
    private val isolatedIndex by lazy { DeepTopicsIndexCore({ null }, { _, _ -> }) }

    private val activeIndex: DeepTopicsIndexCore? get() = if (liveIndex) index else isolatedIndex
    private var scopeLabel: String? = null
    private var card: TopicsCard? = null

    /** Set once saved summaries are loaded, so the next card restores them into [DeepTopicsState.topicSummaries]. */
    private var restoreSummaries = false

    var state = DeepTopicsState()
        private set

    /** The last thing to tell the reader about a run. */
    var status: String? = null
        private set

    /** Shown instead of the topics while there are none. */
    var placeholder: String? = "Loading code symbols…"
        private set

    val statusLine: String? get() = deepTopicsStatusLine(scopeLabel, extraction.isRunning, status)
    val isClassifying: Boolean get() = classification.isRunning
    val isSummarizing: Boolean get() = summarizing.isRunning

    init {
        summaryCache?.load(DEEP_TOPIC_SUMMARY_CACHE_CONTEXT)
    }

    fun setLoading(message: String) {
        placeholder = message
        display.render()
    }

    fun setError(message: String) {
        clearUnits()
        placeholder = message
        display.render()
    }

    /**
     * Cancels every run and drops the extracted units, topics and sources, so a view no page shows keeps no copy of the
     * scope's text. The next [updateFiles] extracts again; saved topics and summaries come back from the index and disk cache.
     */
    fun clearUnits() {
        abandonRuns()
        lastRequest = null
        state = DeepTopicsState()
        card = null
    }

    private fun abandonRuns() {
        extraction.abandon()
        abandonModelRuns()
    }

    private fun abandonModelRuns() {
        classification.abandon()
        summarizing.abandon()
    }

    /**
     * Cancels extraction and classification, for when the page is removed but the view is kept: no model requests or
     * saves continue without a visible Stop control. Showing the files again extracts them again if needed.
     */
    fun stop() {
        var stopped = false
        if (extraction.isRunning) {
            extraction.abandon()
            lastRequest = null
        }
        if (classification.isRunning) {
            classification.abandon()
            status = CLASSIFICATION_STOPPED
            stopped = true
            card = null
        }
        if (summarizing.isRunning) {
            summarizing.abandon()
            status = SUMMARIES_STOPPED
            stopped = true
            card = null
        }
        // The stopped jobs no longer render, and showing the same files again keeps this component: draw the
        // stopped state now, or the kept card would still offer Stop with classification disabled.
        if (stopped) display.render()
    }

    /** Extracts the atoms of [files], unless they are already shown; see [DeepTopicsView.updateFiles]. */
    fun updateFiles(
        files: List<CodeFile>,
        scopeLabel: String?,
        targetLines: IntRange?,
        targetName: String?,
        liveIndex: Boolean,
    ) {
        this.scopeLabel = scopeLabel
        val request = Triple(files.map { Triple(it.path, it.absolutePath, it.fingerprint) }, targetLines, targetName) to liveIndex
        if (request == lastRequest && (extraction.isRunning || state.topics != null)) return
        lastRequest = request
        if (liveIndex != this.liveIndex) {
            // Topics read from one index must not be shown, or saved, as the other's.
            abandonModelRuns()
            this.liveIndex = liveIndex
            state = state.copy(topics = null, reasons = emptyMap(), topicSummaries = null)
        }
        state = state.copy(sourcesByPath = files.associateBy { it.path })

        if (files.isEmpty()) {
            abandonRuns()
            // Unlike in clearUnits, no files is a loaded result: it has topics, without any symbols, and keeps the summaries.
            state = DeepTopicsState(topics = ReviewTopics(emptyList()), topicSummaries = state.topicSummaries)
            card = null
            placeholder = null
            display.render()
            display.topicsChanged()
            return
        }

        val wasClassifying = classification.isRunning
        val wasSummarizing = summarizing.isRunning
        abandonRuns()
        if (wasClassifying) status = "Stopped because the files changed. Classify again to continue."
        if (wasSummarizing) status = "Stopped because the files changed. Fill summaries to continue."

        if (host == null) {
            val extractions = files.map { deepTopicExtraction(it, outline = null, targetLines, targetName) }
            val units = extractions.flatMap { it.units }
            val declarations = extractions.flatMap { it.fileUnits.entries }.associate { it.key to it.value }
            val extracted = DeepTopicExtraction(units, declarations, emptySet())
            showExtracted(extracted, targetLines == null, activeIndex?.restore(units).orEmpty())
            return
        }
        extract(host, files, targetLines, targetName)
        // The old symbols stay visible, but cannot be classified until the new ones replace them.
        placeholder = "Extracting PSI symbols…"
        card = null
        display.render()
    }

    private fun extract(
        host: DeepTopicsHost,
        files: List<CodeFile>,
        targetLines: IntRange?,
        targetName: String?,
    ) {
        val startClearEpoch = clearEpoch
        val core = activeIndex
        val live = liveIndex
        val run = extraction.begin()
        run.launch(scope()) {
            var extractedShown = false
            try {
                ensureActive()
                val extracted = host.extract(files, targetLines, targetName)
                summaryCache?.preload(DEEP_TOPIC_SUMMARY_CACHE_CONTEXT)
                clearJob?.join()
                val (saved, imported) =
                    withContext(Dispatchers.IO) {
                        core?.restore(extracted.units).orEmpty() to
                            core?.takeIf { live }?.let { importedEntries(it, extracted) }.orEmpty()
                    }
                withContext(ui) {
                    if (run.finish()) {
                        extractedShown = true
                        val unchanged = clearEpoch == startClearEpoch
                        showExtracted(
                            extracted,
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
                withContext(ui) {
                    // Showing the atoms can fail too, after the run finished: report it unless newer files are being extracted.
                    if (run.finish() || (extractedShown && !extraction.isRunning)) {
                        lastRequest = null
                        placeholder = extractionFailureMessage(e)
                        display.render()
                    }
                }
            }
        }
    }

    /** Shows [extracted], keeping the labels already shown and restoring the [saved] topics of unchanged atoms. */
    private fun showExtracted(
        extracted: DeepTopicExtraction,
        wholeFileScope: Boolean,
        saved: Map<String, DeepTopicEntry> = emptyMap(),
        imported: Map<String, List<Pair<String, String>>> = emptyMap(),
    ) {
        // A run started on the previous symbols must not save its answers onto these.
        abandonModelRuns()
        restoreSummaries = summaryCache != null
        state = state.extracted(extracted, wholeFileScope, saved, imported)
        display.unitsReplaced(state.units.shown)
        placeholder = null
        card = null
        display.render()
        display.topicsChanged()
    }

    /** What the view shows now; null before the first extraction. */
    fun content(): TopicsCard? {
        val state = state
        val current = state.topics ?: return null
        val canRun = !classification.isRunning && !extraction.isRunning && clearJob?.isActive != true && !summarizing.isRunning
        card?.takeIf { it.canRun == canRun }?.let { return it }
        val units = state.units
        // Derived after every change of labels, so import blocks follow the code they import as it is classified.
        val derived = deriveGroupedImportTopics(units.importGroups, units.all, current.labels, state.importedTopics)
        val (shown, shownReasons) = withDerivedTopics(current, units.shown, state.reasons, derived)
        val summaries = shownTopicSummaries(shown)
        return TopicsCard(shown, deepTopicReasons(units.reasonTree, shownReasons), canRun = canRun, topicSummaries = summaries)
            .also { card = it }
    }

    /** The summaries of [shown]'s topics: unchanged topics keep theirs, and saved ones fill the rest once loaded. */
    private fun shownTopicSummaries(shown: ReviewTopics): ReviewSummaries {
        val previous = state.topicSummaries
        var next = deepTopicSummariesFor(shown, previous)
        val cache = summaryCache
        if (cache != null && (next !== previous || restoreSummaries) && cache.isLoaded(DEEP_TOPIC_SUMMARY_CACHE_CONTEXT)) {
            restoreSummaries = false
            next = cache.restoreSummaries(ReviewDiskCache.FILLED, next)
        }
        state = state.copy(topicSummaries = next)
        return next
    }

    /** Coalesces the refreshes of a run's answers into one render per [RENDER_BATCH_MS]. */
    private fun scheduleRender() {
        card = null
        if (renderQueued) return
        renderQueued = true
        scope().launch(ui) {
            try {
                delay(RENDER_BATCH_MS)
            } finally {
                renderQueued = false
            }
            card = null
            display.render()
            display.topicsChanged()
        }
    }

    /** The project's saved topics were cleared. */
    fun onIndexCleared() {
        // Topics of a revision are not in the project's index, so clearing it leaves them.
        if (!liveIndex) return
        clearEpoch++
        abandonModelRuns()
        summaryCache?.forget(ReviewDiskCache.FILLED)
        restoreSummaries = false
        state =
            state.copy(
                topics = state.topics?.let { ReviewTopics(state.units.all) },
                reasons = emptyMap(),
                importedTopics = emptyMap(),
                topicSummaries = null,
            )
        status = null
        card = null
        display.render()
        display.topicsChanged()
    }

    /** Forgets the topics of the shown atoms, here and in the index. */
    fun clearTopics() {
        if (clearJob?.isActive == true) return
        abandonModelRuns()
        clearEpoch++
        val cleared = state.units
        val editors = host?.takeIf { liveIndex }
        val core = activeIndex
        if (core != null) {
            val generation = core.generation
            clearJob =
                scope().launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        withContext(Dispatchers.IO + NonCancellable) {
                            val paths =
                                core.mutate(generation) {
                                    core.remove(cleared.all, cleared.wholeFiles) { cleared.declarations[it].orEmpty() }
                                }
                            editors?.refreshEditors(paths)
                        }
                    } finally {
                        if (isActive) {
                            clearJob = null
                            display.render()
                        }
                    }
                }
        }
        state = state.copy(topics = ReviewTopics(state.units.all), reasons = emptyMap())
        status = null
        card = null
        display.render()
        display.topicsChanged()
    }

    /** The model of a run, or null after saying in [status] why there is none; a run stopped or replaced meanwhile says nothing. */
    private suspend fun usableCompletion(): CompletionFn? {
        val complete =
            try {
                completion()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.info("Deep topics model is not usable: ${e.message}")
                currentCoroutineContext().ensureActive()
                status = modelUnusableStatus(e)
                return null
            }
        if (complete == null) {
            currentCoroutineContext().ensureActive()
            status = NO_MODEL
        }
        return complete
    }

    private suspend fun withProgress(
        title: String,
        work: suspend (report: (Double, String) -> Unit) -> Unit,
    ) {
        if (host == null) work { _, _ -> } else host.withProgress(title, work)
    }

    /**
     * Launches [work] as [run], reporting how it ended in [status] and drawing the end, unless the run was
     * replaced or abandoned meanwhile. [ended] runs in any case.
     */
    private fun launchModelRun(
        run: LatestRun.Run,
        title: String,
        failure: String,
        stoppedStatus: String,
        failedStatus: (Throwable) -> String,
        ended: () -> Unit = {},
        work: suspend (complete: CompletionFn, report: (Double, String) -> Unit) -> Unit,
    ) {
        run.launch(scope()) {
            try {
                ensureActive()
                withProgress(title) { report ->
                    // Checked once, so a missing or broken model setup is reported before any symbol is attempted.
                    usableCompletion()?.let { work(it, report) }
                }
            } catch (e: CancellationException) {
                if (run.isCurrent) status = stoppedStatus
                throw e
            } catch (e: Exception) {
                LOG.warn(failure, e)
                if (run.isCurrent) status = failedStatus(e)
            } finally {
                ended()
                if (run.finish()) {
                    card = null
                    display.render()
                    display.topicsChanged()
                }
            }
        }
    }

    /**
     * Fills the missing summaries of every topic and subtopic, or stops the run. Symbols take their classification reasons
     * as summaries where they have one; topics are written bottom up from the summaries of their symbols and subtopics.
     */
    fun summarizeOrStop() {
        if (summarizing.isRunning) {
            summarizing.abandon()
            status = SUMMARIES_STOPPED
            card = null
            display.render()
            return
        }
        val content = content() ?: return
        if (!content.canRun || content.topics.labels.isEmpty()) return
        val start = deepTopicSummaryStart(content.topicSummaries, content.summaries)
        state = state.copy(topicSummaries = start)
        if (start.complete) {
            summaryCache?.save(NO_SUMMARIES, NO_TOPICS, start)
            card = null
            display.render()
            return
        }
        val evidence = DeepTopicSummaryEvidence(scopeLabel)
        val prompts = prompts()
        val run = summarizing.begin()
        status = "Summarizing topics…"
        card = null
        launchModelRun(
            run,
            title = "Summarizing deep topics",
            failure = "Deep topic summaries failed",
            stoppedStatus = SUMMARIES_STOPPED,
            failedStatus = ::topicSummariesFailedStatus,
        ) { complete, report ->
            val contextChars = withContext(ui) { summaryContextChars() }
            val result =
                withContext(Dispatchers.Default) {
                    summarizeDeepTopics(
                        complete,
                        start,
                        evidence,
                        prompts,
                        save = { entries ->
                            withContext(ui) {
                                val known = state.topicSummaries
                                // Topics that changed since the run started end it rather than take its answers.
                                if (!run.isCurrent || known == null || known.tree !== start.tree) {
                                    throw CancellationException("The topics changed")
                                }
                                known.summarize(entries).also {
                                    state = state.copy(topicSummaries = it)
                                    summaryCache?.save(NO_SUMMARIES, NO_TOPICS, it)
                                    scheduleRender()
                                }
                            }
                        },
                        onProgress = { done, total ->
                            withContext(ui) {
                                report(progressFraction(done, total), "$done of $total topic summaries")
                                if (run.isCurrent) status = summarizingProgressStatus(done, total)
                            }
                        },
                        maxContextChars = contextChars,
                    )
                }
            if (run.isCurrent) {
                status = lastFailureStatus(result.error)
                    ?: "Some topics could not be summarized. Fill summaries to continue.".takeUnless { result.summaries.complete }
            }
        }
        display.render()
    }

    /** Classifies the unlabelled atoms, or all of them again when none is left, or stops the run. */
    fun classifyOrStop() {
        if (classification.isRunning) {
            classification.abandon()
            status = CLASSIFICATION_STOPPED
            card = null
            display.render()
            return
        }
        // Symbols being replaced must not be classified: their answers could land on the new symbols.
        if (extraction.isRunning || clearJob?.isActive == true || summarizing.isRunning) return
        val currentTopics = state.topics ?: return
        val classified = state.units
        val units = classified.all
        if (units.isEmpty()) return
        val again = units.all { it.path in currentTopics.labels }
        val start = if (again) ReviewTopics(units) else currentTopics
        if (again) state = state.copy(topics = start, reasons = emptyMap())
        val run = classification.begin()
        status = classifyingStartStatus(units.size - start.labels.size)
        card = null
        launchClassification(run, classified, start, prompts())
        display.render()
    }

    private fun launchClassification(
        run: LatestRun.Run,
        classified: DeepTopicUnits,
        start: ReviewTopics,
        prompts: Prompts,
    ) {
        val core = activeIndex
        val generation = core?.generation
        val savedPaths = mutableSetOf<String>()
        val editors = host?.takeIf { liveIndex }

        /** Whether [path] still names the very symbol this run classified, not a newer extraction's. */
        fun isShown(path: String) = classified.byPath[path] != null && state.units.byPath[path] === classified.byPath[path]
        launchModelRun(
            run,
            title = "Classifying code symbols",
            failure = "Deep topic classification failed",
            stoppedStatus = CLASSIFICATION_STOPPED,
            failedStatus = ::classificationFailedStatus,
            ended = { editors?.refreshEditors(savedPaths.toSet()) },
        ) { complete, report ->
            var running = start
            val generator = deepTopicGenerator(complete, tools(), prompts)
            val result =
                withContext(Dispatchers.Default) {
                    var answerReason: String? = null
                    generator.run(
                        running,
                        focus = "",
                        save = { path, topic ->
                            running = running.assign(path, topic)
                            val unit = classified.byPath.getValue(path)
                            val reason = answerReason
                            val displayTopic = running.labels.getValue(path)
                            if (core != null && generation != null) {
                                withContext(Dispatchers.IO) {
                                    val context = currentCoroutineContext()
                                    savedPaths +=
                                        core.mutate(generation) {
                                            context.ensureActive()
                                            val sourceExists = editors == null || !Files.notExists(Path.of(unit.absolutePath))
                                            if (sourceExists &&
                                                core.put(
                                                    unit,
                                                    displayTopic,
                                                    reason,
                                                    classified.declarations[unit.absolutePath].orEmpty(),
                                                    pruneMissing = unit.absolutePath in classified.outlinedFiles,
                                                )
                                            ) {
                                                setOf(unit.absolutePath)
                                            } else {
                                                emptySet()
                                            }
                                        }
                                }
                            }
                            withContext(ui) {
                                if (run.isCurrent && isShown(path)) {
                                    state = state.classified(path, topic, reason)
                                    scheduleRender()
                                }
                            }
                            running
                        },
                        onProgress = { done, total ->
                            withContext(ui) {
                                report(progressFraction(done, total), "$done of $total symbols classified")
                                if (run.isCurrent) status = classifyingProgressStatus(done, total)
                            }
                        },
                        onAnswer = { _, answer -> answerReason = deepTopicReason(answer) },
                    )
                }
            if (run.isCurrent) status = lastFailureStatus(result.error)
        }
    }

    fun dispose() {
        abandonRuns()
        summaryCache?.close()
    }
}
