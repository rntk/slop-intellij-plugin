package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.TraceFile
import dev.insight.agent.tracedFileCompletion
import dev.insight.chat.LlmChatBackend
import dev.insight.decisions.configuredDecisions
import dev.insight.llm.CompletionFn
import dev.insight.review.AtomGrouping
import dev.insight.review.AtomScope
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewState
import dev.insight.review.atoms.AtomChatFocus
import dev.insight.review.atoms.ReviewAtom
import dev.insight.review.atoms.ReviewDialect
import dev.insight.review.atoms.atomChatPrompt
import dev.insight.settings.configuredChatBudget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Mode-specific behavior supplied by a review to its [AtomsController]. */
internal interface AtomsMode<S : ReviewSource> {
    val dialect: ReviewDialect
    val groupingChoice: Boolean get() = false
    val stopOnRevisionChange: Boolean get() = false

    suspend fun extract(files: List<S>): List<ReviewAtom>

    /** Called on the EDT so the workspace can capture its current context snapshot. */
    fun chatTools(): List<ChatTool>

    /** Called on the EDT. */
    fun scopeName(): String

    /** Called on the EDT when starting a run. */
    fun confirmScopeLabel(scope: AtomScope?): String = scope?.label ?: scopeName()

    suspend fun confirmLargeRun(
        requests: Int,
        scopeLabel: String,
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

    init {
        Disposer.register(this, chats)
    }

    val actions =
        AtomsCanvasActions(
            generate = { fresh -> start(fresh) },
            stop = { runner.stop() },
            chooseGrouping = if (mode.groupingChoice) ::chooseGrouping else ({}),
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
        val useGrouping = mode.groupingChoice && state.atomsView.grouping == AtomGrouping.GROUPING
        return AtomsContent(
            files,
            state.atoms.shownFor(files),
            if (useGrouping) state.grouping else state.topics,
            state.atomsView.grouping,
            groupingChoice = mode.groupingChoice,
            running = runner.running,
            progress = runner.progress,
            message = runner.message,
            canRun = !state.refreshing && files.isNotEmpty(),
            allFilesCovered = state.atoms.covers(files),
            scope = state.atomsView.scope,
            reviewSummaries = state.summaries,
            topicSummaries = if (useGrouping) state.groupingSummaries else state.topicSummaries,
            fileGeneration = if (state.atomsView.scope == null) mode.fileGeneration() else null,
        )
    }

    /** Updates the Atoms page and tile after a run's progress or saved batch, without rebuilding the canvas. */
    fun changed() {
        if (isDisposed()) return
        content()?.let(updateCard)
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
                if (cache.restoreInto(state.atoms, files) { !isDisposed() && state.revision == revision }) changed()
            }
    }

    fun onRevisionChanged() {
        chats.stop()
        if (mode.stopOnRevisionChange) runner.reset()
        restore()
    }

    val running: Boolean get() = runner.running

    /** Starts a run on the page's scope, or on the [wholeReview] whatever scope the page shows. */
    fun start(
        fresh: Boolean = false,
        wholeReview: Boolean = false,
    ): Job? {
        val files = if (wholeReview) state.snapshotFiles else state.atomsView.filesIn(state.snapshotFiles)
        if (isDisposed() || state.refreshing || files.isEmpty()) return null
        val scopeLabel = mode.confirmScopeLabel(if (wholeReview) null else state.atomsView.scope)
        val revision = state.revision
        val fingerprints = files.associate { it.path to it.fingerprint }
        return runner.start(
            files = files,
            stored = state.atoms,
            cache = state.atomCache,
            current = { !isDisposed() && (!mode.stopOnRevisionChange || state.revision == revision) },
            extract = mode::extract,
            completion = { tracedFileCompletion(mode.traceFiles(files), resolveCompletion(completionOverride)) },
            decisions = { if (completionOverride == null) configuredDecisions() else null },
            fresh = fresh,
            confirm = { requests -> mode.confirmLargeRun(requests, scopeLabel) },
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

    private fun chooseGrouping(grouping: AtomGrouping) {
        if (state.atomsView.grouping == grouping) return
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
                val prompt =
                    withContext(Dispatchers.Default) {
                        atomChatPrompt(
                            focus,
                            mode.dialect,
                            files.filter { it.path in wanted }.associateBy { it.path },
                            scopeName,
                            budget.pinnedChars,
                        )
                    }
                val complete = resolveCompletion(completionOverride)
                return LlmChatBackend(complete, tools, prompt, budget).reply(messages, onToolCall)
            }
        }

    override fun dispose() {
        restoreJob?.cancel()
        runner.reset()
    }
}
