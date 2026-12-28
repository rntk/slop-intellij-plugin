package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.InsightBundle
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.TraceFile
import dev.insight.agent.tracedFileCompletion
import dev.insight.core.withFractionProgress
import dev.insight.llm.CompletionFn
import dev.insight.model.ReviewSource
import dev.insight.review.AtomGrouping
import dev.insight.review.AtomScope
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewState
import dev.insight.review.atoms.AtomChatFocus
import dev.insight.review.atoms.AtomChatPipeline
import dev.insight.review.atoms.AtomTopicWorkflow
import dev.insight.review.atoms.ReviewAtom
import dev.insight.review.atoms.ReviewDialect
import dev.insight.review.atoms.atomChatBackend
import dev.insight.settings.configuredChatBudget
import dev.insight.settings.configuredDecisions
import dev.insight.settings.configuredPrompts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.Timer

/** Mode-specific behavior supplied by a review to its [AtomsController]. */
internal interface AtomsMode<S : ReviewSource> {
    /** The chat about parts of the page, declared for the dialect and the tools of this review. */
    val chat: AtomChatPipeline
    val dialect: ReviewDialect get() = chat.dialect
    val groupingChoice: Boolean get() = false
    val stopOnRevisionChange: Boolean get() = false

    suspend fun extract(files: List<S>): List<ReviewAtom>

    /** The tools [chat] declares. Called on the EDT so the workspace can capture its current context snapshot. */
    fun chatTools(): List<ChatTool>

    /** Called on the EDT. */
    fun scopeName(): String

    /** Called on the EDT when starting a run. */
    fun confirmScopeLabel(scope: AtomScope?): String = scope?.label ?: scopeName()

    suspend fun confirmLargeRun(
        requests: Int,
        scopeLabel: String,
        what: String,
    ): Boolean

    fun traceFiles(files: List<S>): List<TraceFile>

    fun openFile(path: String)

    fun fileGeneration(): AtomsFileGeneration? = null

    val showDiffCard: ((String) -> Unit)? get() = null
}

/** Owns the Atoms page's run lifecycle, cache restoration, chat backend, and canvas actions for one review. */
internal class AtomsController<S : ReviewSource>(
    private val project: Project,
    private val scope: CoroutineScope,
    private val state: ReviewState<S>,
    private val mode: AtomsMode<S>,
    private val completionOverride: CompletionFn?,
    private val isDisposed: () -> Boolean,
    private val updateCard: (AtomsContent) -> Unit,
    private val renderCanvas: () -> Unit,
    private val openWholeReview: () -> Unit,
    private val onChanged: () -> Unit,
) : Disposable {
    private val runner = AtomsRunner(project, scope) { changed() }
    private val chats = AtomChats(project, scope, ::chatBackend)
    private var restoreJob: Job? = null
    private var topicJob: Job? = null
    private var topicLabels: Map<String, String> = emptyMap()
    private var topicStatus: String? = null
    private var topicsLoaded = false

    init {
        Disposer.register(this, chats)
    }

    val actions =
        AtomsCanvasActions(
            generate = { fresh -> start(fresh) },
            stop = { runner.stop() },
            toggleAtomTopics = ::toggleAtomTopics,
            chooseGrouping = ::chooseGrouping,
            openFile = mode::openFile,
            showDiffCard = mode.showDiffCard,
            showWholeReview = openWholeReview,
            remove = {
                state.hide(CanvasTabKey.Atoms)
                renderCanvas()
            },
            chats = chats,
        )

    fun content(): AtomsContent? {
        if (!state.isShown(CanvasTabKey.Atoms)) return null
        val files = state.atomsView.filesIn(state.snapshotFiles)
        val grouping = state.atomsView.grouping.takeIf { mode.groupingChoice || it != AtomGrouping.GROUPING } ?: AtomGrouping.TOPICS
        val useGrouping = grouping == AtomGrouping.GROUPING
        return AtomsContent(
            files,
            state.atoms.shownFor(files),
            if (useGrouping) state.grouping else state.topics,
            grouping,
            groupingChoice = mode.groupingChoice,
            running = runner.running,
            progress = runner.progress,
            message = runner.message,
            canRun = topicJob == null && !state.refreshing && files.isNotEmpty(),
            allFilesCovered = state.atoms.covers(files),
            scope = state.atomsView.scope,
            reviewSummaries = state.summaries,
            topicSummaries = if (useGrouping) state.groupingSummaries else state.topicSummaries,
            fileGeneration = if (state.atomsView.scope == null) mode.fileGeneration() else null,
            atomTopics = topicLabels,
            atomTopicsRunning = topicJob != null,
            atomTopicsStatus = topicStatus,
        )
    }

    /** Set when a run changed while [cardTimer] held the page update back. */
    private var cardPending = false

    /**
     * Throttles a run's page updates, as each saved batch rebuilds the Atoms page: to one per [CARD_REFRESH_MS], or fewer once
     * rebuilding the page gets slow ([atomsCardRefreshDelay]).
     */
    private val cardTimer =
        Timer(CARD_REFRESH_MS) { event ->
            if (cardPending && !isDisposed()) {
                cardPending = false
                pushCard()
            } else {
                (event.source as Timer).stop()
            }
        }

    /** Updates the page and spaces the next throttled update by how long this one took. */
    private fun pushCard() {
        val content = content() ?: return
        val started = System.nanoTime()
        updateCard(content)
        val delay = atomsCardRefreshDelay((System.nanoTime() - started) / 1_000_000)
        cardTimer.initialDelay = delay
        cardTimer.delay = delay
    }

    /**
     * Updates the Atoms page and tile after a run's progress or saved batch, without rebuilding the canvas. While a run is
     * going, the page updates at most once per [CARD_REFRESH_MS], or less often while rebuilding it is slow; the run's end
     * updates it at once.
     */
    fun changed() {
        if (isDisposed()) return
        when {
            !runner.running -> {
                cardTimer.stop()
                cardPending = false
                content()?.let(updateCard)
            }
            cardTimer.isRunning -> cardPending = true
            else -> {
                pushCard()
                cardTimer.start()
            }
        }
        onChanged()
    }

    fun restore() {
        restoreJob?.cancel()
        if (!state.isShown(CanvasTabKey.Atoms) || isDisposed()) return
        val cache = state.atomCache ?: return
        val revision = state.revision
        val files = state.atomsView.filesIn(state.snapshotFiles)
        restoreJob =
            scope.launch {
                val restored = cache.restoreInto(state.atoms, files) { !isDisposed() && state.revision == revision }
                loadTopics()
                if (restored || topicLabels.isNotEmpty()) changed()
            }
    }

    fun onRevisionChanged() {
        chats.stop()
        topicJob?.cancel()
        topicStatus = null
        if (mode.stopOnRevisionChange) runner.reset()
        restore()
    }

    val running: Boolean get() = runner.running || topicJob != null

    /** Starts a run on the page's scope, or on the [wholeReview] whatever scope the page shows. */
    fun start(
        fresh: Boolean = false,
        wholeReview: Boolean = false,
    ): Job? {
        val files = if (wholeReview) state.snapshotFiles else state.atomsView.filesIn(state.snapshotFiles)
        if (isDisposed() || state.refreshing || files.isEmpty() || topicJob != null) return null
        val scopeLabel = mode.confirmScopeLabel(if (wholeReview) null else state.atomsView.scope)
        val revision = state.revision
        val fingerprints = files.associate { it.path to it.fingerprint }
        return runner.start(
            files = files,
            stored = state.atoms,
            cache = state.atomCache,
            current = { !isDisposed() && (!mode.stopOnRevisionChange || state.revision == revision) },
            extract = mode::extract,
            prompts = ::configuredPrompts,
            completion = { tracedFileCompletion({ mode.traceFiles(files) }, resolveCompletion(completionOverride)) },
            decisions = { if (completionOverride == null) configuredDecisions() else null },
            fresh = fresh,
            confirm = { requests -> mode.confirmLargeRun(requests, scopeLabel, InsightBundle.message("atoms.runner.summary.kind")) },
            save = { summaries ->
                // An earlier run must not replace an already restored summary for newer file evidence.
                val currentByPath = state.snapshotFiles.associate { it.path to it.fingerprint }
                val applicable =
                    fingerprints.filter { (path, fingerprint) ->
                        val current = currentByPath[path]
                        current == fingerprint || current != state.atoms.fingerprints[path]
                    }
                state.atoms.merge(summaries, applicable)
            },
        )
    }

    private suspend fun loadTopics() {
        if (topicsLoaded) return
        val labels = state.atomTopicCache?.load().orEmpty()
        if (topicsLoaded) return
        topicLabels = labels + topicLabels
        topicsLoaded = true
    }

    private fun toggleAtomTopics() {
        topicJob?.let {
            it.cancel()
            return
        }
        val content = content() ?: return
        if (!content.canGenerateAtomTopics) return
        val atoms = content.summaries ?: return
        val files = state.atomsView.filesIn(state.snapshotFiles)
        val scopeLabel = mode.confirmScopeLabel(state.atomsView.scope)
        val revision = state.revision
        val fileTopics = state.topics.labels
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                fun live() = !isDisposed() && !state.refreshing && state.revision == revision

                try {
                    withBackgroundProgress(project, InsightBundle.message("atoms.topics.title"), cancellable = true) {
                        withFractionProgress(InsightBundle.message("atoms.topics.title")) { report ->
                            loadTopics()
                            if (!live()) return@withFractionProgress
                            val keys = atoms.units.mapTo(HashSet()) { it.key }
                            val missing = keys.count { it !in topicLabels }
                            if (missing == 0) return@withFractionProgress
                            if (!mode.confirmLargeRun(missing, scopeLabel, InsightBundle.message("atoms.topics.kind"))) {
                                return@withFractionProgress
                            }
                            val prompts = configuredPrompts()
                            val complete = tracedFileCompletion({ mode.traceFiles(files) }, resolveCompletion(completionOverride))
                            val saved = topicLabels
                            val error =
                                withContext(Dispatchers.Default) {
                                    AtomTopicWorkflow(complete, prompts).run(
                                        files,
                                        atoms,
                                        saved,
                                        fileTopics,
                                        save = { key, label ->
                                            state.atomTopicCache?.save(key, label, keys.size)
                                            withContext(Dispatchers.EDT) {
                                                if (!live()) throw CancellationException()
                                                topicLabels = topicLabels + (key to label)
                                            }
                                        },
                                        onProgress = { done, total ->
                                            val status = InsightBundle.message("atoms.topics.progress", done.toString(), total.toString())
                                            report(status, if (total > 0) done.toDouble() / total else null)
                                            withContext(Dispatchers.EDT) {
                                                if (live()) {
                                                    topicStatus = status
                                                    changed()
                                                }
                                            }
                                        },
                                    )
                                }
                            if (live()) topicStatus = error?.let { InsightBundle.message("atoms.topics.failed", it.take(300)) }
                        }
                    }
                } catch (e: CancellationException) {
                    if (live()) topicStatus = InsightBundle.message("atoms.topics.stopped")
                    throw e
                } catch (e: Exception) {
                    logger<AtomsController<*>>().warn("Atom topics failed", e)
                    if (live()) topicStatus = InsightBundle.message("atoms.topics.failed", e.message.orEmpty().take(300))
                } finally {
                    topicJob = null
                    changed()
                }
            }
        topicStatus = null
        topicJob = job
        job.start()
        changed()
    }

    private fun chooseGrouping(grouping: AtomGrouping) {
        if (state.atomsView.grouping == grouping || (grouping == AtomGrouping.GROUPING && !mode.groupingChoice)) return
        state.atomsView.grouping = grouping
        changed()
    }

    private fun chatBackend(focus: AtomChatFocus): ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String {
                val budget = configuredChatBudget(ChatProfile.FOCUSED)
                val (tools, files, scopeName) =
                    withContext(Dispatchers.EDT) {
                        Triple(mode.chatTools(), state.snapshotFiles, mode.scopeName())
                    }
                val wanted = focus.paths.toSet()
                val sources = files.filter { it.path in wanted }.associateBy { it.path }
                val complete = resolveCompletion(completionOverride)
                val backend =
                    withContext(Dispatchers.Default) {
                        atomChatBackend(focus, mode.chat, sources, scopeName, complete, tools, configuredPrompts(), budget)
                    }
                return backend.reply(messages, onToolCall)
            }
        }

    override fun dispose() {
        cardTimer.stop()
        topicJob?.cancel()
        restoreJob?.cancel()
        runner.reset()
    }

    internal companion object {
        const val CARD_REFRESH_MS = 400
    }
}

/** Page rebuilds may take at most this share of the UI thread while a run is going. */
private const val CARD_REFRESH_BUSY_SHARE = 0.1

/** The longest a run's page waits between updates, however slow rebuilding it gets. */
private const val CARD_REFRESH_MAX_MS = 5_000

/**
 * How long a run's Atoms page waits before its next update after one took [buildMs]: [AtomsController.CARD_REFRESH_MS], or
 * long enough that rebuilding the growing page takes at most [CARD_REFRESH_BUSY_SHARE] of the UI thread.
 */
internal fun atomsCardRefreshDelay(buildMs: Long): Int =
    (buildMs / CARD_REFRESH_BUSY_SHARE)
        .toLong()
        .coerceIn(AtomsController.CARD_REFRESH_MS.toLong(), CARD_REFRESH_MAX_MS.toLong())
        .toInt()
