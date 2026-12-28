package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.RawProgressReporter
import com.intellij.platform.util.progress.reportRawProgress
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatTool
import dev.insight.core.LatestRun
import dev.insight.llm.CompletionFn
import dev.insight.prompts.Prompts
import dev.insight.review.constructs.BatchChatAnswer
import dev.insight.review.constructs.BatchChatCase
import dev.insight.review.constructs.BatchChatCaseOutcome
import dev.insight.review.constructs.BatchChatKey
import dev.insight.review.constructs.ConstructBatchChatCache
import dev.insight.review.constructs.ConstructBatchChatRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/** What a run of [ConstructAnswersRunner] reports as it goes; called on the EDT, and only by the latest run. */
internal interface ConstructAnswersListener {
    /** The request about [caseId] left the queue. */
    fun caseStarted(caseId: String)

    /** The request about [caseId] called a tool, which [note] names. */
    fun toolCalled(
        caseId: String,
        note: String,
    )

    /** [caseId] was answered or failed. */
    fun caseFinished(caseId: String)

    /** The run ended by itself, failed or was cancelled from its progress; not when it was stopped or replaced. */
    fun runEnded()
}

/**
 * Answers a question about construct occurrences with one LLM request each, under a cancellable background progress, and
 * caches the answers per question. Its state is confined to one thread, the EDT, to which [scope] dispatches.
 */
internal class ConstructAnswersRunner(
    private val project: Project?,
    private val scope: () -> CoroutineScope,
    private val completion: suspend () -> CompletionFn?,
    /** The current prompts; read once per run. */
    private val prompts: () -> Prompts,
    private val tools: () -> List<ChatTool>,
    private val budget: () -> ChatBudget,
    private val defaultModelLabel: () -> String?,
    private val listener: ConstructAnswersListener,
    /** The dispatcher of [scope], to which reports from requests on other threads return; for tests. */
    private val ui: CoroutineContext = Dispatchers.EDT,
) : Disposable {
    private val cache = ConstructBatchChatCache()
    private val runs = LatestRun()
    private val pendingIds = HashSet<String>()
    private val runningIds = HashSet<String>()
    private val toolNotes = HashMap<String, String>()
    private val failures = LinkedHashMap<String, String>()

    /** What was last asked, to which the answers and failures belong; null until something is. */
    private var key: BatchChatKey? = null

    /** The question last asked; null until one is. */
    val question: String? get() = key?.question

    /** What the status line adds to the counts; also set by the tab when it cannot ask. */
    var notice: String? = null

    val isRunning: Boolean get() = runs.isRunning

    /** How many of how many cases of the latest run are done; null when none runs. */
    val progress: Pair<Int, Int>? get() = runs.progress

    /** The answers to [question] by case ID, given with the prompts it was last asked with. */
    val answers: Map<String, BatchChatAnswer> get() = key?.let(cache::answers).orEmpty()

    /** The follow-up thread for the occurrence under the same key as the displayed answers. */
    fun threadKey(caseId: String): String? = key?.threadKey(caseId)

    /** Questions with answers, most recent first. */
    val questions: List<String> get() = cache.questions()

    fun failure(caseId: String): String? = failures[caseId]

    /** True while the request about [caseId] waits for its turn. */
    fun isPending(caseId: String): Boolean = caseId in pendingIds

    /** True while the LLM is working on [caseId]. */
    fun isAsking(caseId: String): Boolean = caseId in runningIds

    /** What the request about [caseId] is doing now; null before its first tool call. */
    fun toolNote(caseId: String): String? = toolNotes[caseId]

    /** Forgets the states of cases that are not in [caseIds], as when the filters change; their answers stay cached. */
    fun retainCases(caseIds: Set<String>) {
        pendingIds.retainAll(caseIds)
        runningIds.retainAll(caseIds)
        toolNotes.keys.retainAll(caseIds)
        failures.keys.retainAll(caseIds)
    }

    /**
     * Asks [asked], normalized and not blank, about each of [cases] not yet answered; null [cases] stand for a scan that is
     * not ready. Replaces the run in progress.
     */
    fun ask(
        asked: String,
        cases: List<BatchChatCase>?,
    ) {
        abandonRun()
        val prompts = prompts()
        val key = BatchChatKey(asked, prompts).also { this.key = it }
        failures.clear()
        notice = null
        if (cases == null) {
            notice = "Wait for the scan to finish, then get answers."
            return
        }
        if (cases.isEmpty()) {
            notice = "No construct occurrences in the current filter."
            return
        }
        val cached = cache.answers(key)
        val pending = cases.filter { it.id !in cached }
        if (pending.isNotEmpty()) run(key, prompts, pending)
    }

    /**
     * Asks [asked], normalized and not blank, about [case] only, unless its answer is cached. Returns false if this case
     * is already queued or running under the same key. Otherwise stops the running batch, whose answers stay cached.
     */
    fun askOne(
        asked: String,
        case: BatchChatCase,
    ): Boolean {
        val prompts = prompts()
        val next = BatchChatKey(asked, prompts)
        if (next.value == key?.value && (isPending(case.id) || isAsking(case.id))) return false
        val stoppedBatch = isRunning
        abandonRun()
        val key = switchTo(next)
        failures.remove(case.id)
        notice = if (stoppedBatch) "Stopped the batch to ask about one occurrence; Get answers resumes the rest." else null
        if (case.id !in cache.answers(key)) run(key, prompts, listOf(case))
        return true
    }

    /** Makes [next] what was last asked; the failures of another question, or of the same one with other prompts, are forgotten. */
    private fun switchTo(next: BatchChatKey): BatchChatKey {
        if (next.value != key?.value) failures.clear()
        key = next
        return next
    }

    /** Asks the current question about [case] again; false, changing nothing, while a run is in progress or without a question. */
    fun retry(case: BatchChatCase): Boolean {
        if (isRunning) return false
        val asked = question ?: return false
        abandonRun()
        val prompts = prompts()
        val key = switchTo(BatchChatKey(asked, prompts))
        failures.remove(case.id)
        cache.remove(key, case.id)
        notice = null
        run(key, prompts, listOf(case))
        return true
    }

    /** Stops the run in progress; the answers received so far stay. */
    fun stop() {
        abandonRun()
        notice = STOPPED
    }

    private fun abandonRun() {
        runs.abandon()
        clearRunStates()
    }

    private fun clearRunStates() {
        pendingIds.clear()
        runningIds.clear()
        toolNotes.clear()
    }

    private fun run(
        key: BatchChatKey,
        prompts: Prompts,
        cases: List<BatchChatCase>,
    ) {
        val chatTools = tools()
        val budget = budget()
        val defaultLabel = defaultModelLabel()
        val run = runs.begin(0 to cases.size)
        cases.forEach { pendingIds += it.id }
        run.launch(scope()) {
            suspend fun execute(progress: RawProgressReporter?) {
                val complete = completion()
                if (complete == null) {
                    if (run.isCurrent) notice = "No LLM model is configured. Set one up in Insight Chat settings."
                    return
                }
                progress?.text(
                    if (cases.size == 1) "Asking LLM about 1 occurrence…" else "Asking LLM about ${cases.size} occurrences…",
                )
                progress?.fraction(0.0)
                var done = 0
                ConstructBatchChatRunner(
                    complete = complete,
                    prompts = prompts,
                    tools = chatTools,
                    budget = budget,
                    defaultModelLabel = defaultLabel,
                ).run(
                    question = key.question,
                    cases = cases,
                    onCaseStarted = { caseId ->
                        withContext(ui) {
                            if (run.isCurrent) {
                                pendingIds.remove(caseId)
                                runningIds.add(caseId)
                                listener.caseStarted(caseId)
                            }
                        }
                    },
                    onToolCall = { caseId, event ->
                        currentCoroutineContext().ensureActive()
                        withContext(ui) {
                            if (!run.isCurrent) return@withContext
                            val note = "Using ${event.name}…"
                            toolNotes[caseId] = note
                            listener.toolCalled(caseId, note)
                        }
                    },
                ) { outcome ->
                    currentCoroutineContext().ensureActive()
                    withContext(ui) {
                        if (!run.isCurrent) return@withContext
                        runningIds.remove(outcome.caseId)
                        toolNotes.remove(outcome.caseId)
                        when (outcome) {
                            is BatchChatCaseOutcome.Answered -> {
                                failures.remove(outcome.caseId)
                                cache.record(key, outcome.answer)
                            }
                            is BatchChatCaseOutcome.Failed -> failures[outcome.caseId] = outcome.error
                        }
                        done++
                        run.progress = done to cases.size
                        progress?.fraction(done.toDouble() / cases.size)
                        listener.caseFinished(outcome.caseId)
                    }
                }
            }

            try {
                ensureActive()
                if (project == null) {
                    execute(null)
                } else {
                    withBackgroundProgress(project, "Asking LLM about construct occurrences", cancellable = true) {
                        reportRawProgress { execute(it) }
                    }
                }
            } catch (e: CancellationException) {
                if (run.isCurrent) notice = STOPPED
                throw e
            } finally {
                if (run.finish()) {
                    clearRunStates()
                    listener.runEnded()
                }
            }
        }
    }

    /** Abandons the run without a notice; [scope] belongs to the caller, who cancels it. */
    override fun dispose() = runs.abandon()

    private companion object {
        const val STOPPED = "Stopped. Get answers again to answer the remaining occurrences."
    }
}
