package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.RawProgressReporter
import com.intellij.platform.util.progress.reportRawProgress
import dev.insight.core.LatestRun
import dev.insight.core.launchEntered
import dev.insight.decisions.DecisionFn
import dev.insight.model.ReviewSource
import dev.insight.prompts.Prompts
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.ConstructRanker
import dev.insight.review.constructs.ConstructRankingCache
import dev.insight.review.constructs.ConstructRankingPrompts
import dev.insight.review.constructs.ConstructReport
import dev.insight.review.constructs.ConstructSide
import dev.insight.review.constructs.FileConstructs
import dev.insight.review.constructs.RankCase
import dev.insight.review.constructs.buildRankCase
import dev.insight.review.constructs.constructSourceText
import dev.insight.review.constructs.normalizeRankQuestion
import dev.insight.review.constructs.rankCaseId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import javax.swing.Timer

/** The occurrences a question is ranked against, with the files that hold their source. */
internal class ConstructRankingInput(
    val report: ConstructReport,
    val files: List<ReviewSource>,
)

/**
 * The rank filter of the Constructs view: scores occurrences against a yes/no question with the Decisions API, all in the
 * current filters or one at a time, and caches the answers per question. Its state is confined to one thread, the EDT, to
 * which [scope] dispatches; both callbacks run there.
 */
internal class ConstructRankingController(
    private val project: Project?,
    private val scope: () -> CoroutineScope,
    private val decisions: suspend () -> DecisionFn?,
    /** The current prompts; read once per ranking or single score. */
    private val prompts: () -> Prompts,
    /** The occurrences in the current filters, without the rank filter; null before the scan is ready. */
    private val input: () -> ConstructRankingInput?,
    /** The question, its scores or the occurrences being scored changed, so the list must be filtered again. */
    private val changed: () -> Unit,
    /** Only the progress or the notice changed. */
    private val statusChanged: () -> Unit,
) : Disposable {
    private val cache = ConstructRankingCache()
    private val ranking = LatestRun()

    /** The question whose cached scores filter the occurrences; null until one is asked. */
    var question: String? = null
        private set

    /** Identifies the scores of [question] in [cache], as asked with the prompts of the time. */
    private var scoresKey: String? = null
    private val failures = LinkedHashMap<String, String>()
    private var notice: String? = null

    /** Set when a ranking batch arrived while [refreshTimer] held the list rebuild back. */
    private var refreshPending = false

    /** Throttles the list rebuilds of a ranking run, as each saved batch rebuilds the list, to one per [REFRESH_MS]. */
    private val refreshTimer =
        Timer(REFRESH_MS) { event ->
            if (refreshPending) {
                refreshPending = false
                changed()
            } else {
                (event.source as Timer).stop()
            }
        }

    /**
     * Occurrences scored one at a time for the asked question: the requests in flight, and failures with their reason. Both
     * belong to [question] only; [stopScoring] drops them when the question changes or is cleared.
     */
    private val scoringJobs = HashMap<Pair<String, ConstructRange>, Job>()
    private val scoringFailures = HashMap<Pair<String, ConstructRange>, String>()

    /** True while a batch is being ranked. */
    val isRunning: Boolean get() = ranking.isRunning

    /** How many of how many cases are done in the running batch; null when none runs. */
    val progress: Pair<Int, Int>? get() = ranking.progress

    /** True while the occurrence at [key], a file path and range, is being scored on its own. */
    fun isScoring(key: Pair<String, ConstructRange>): Boolean = key in scoringJobs

    /** Why scoring the occurrence at [key] on its own failed; null when it did not. */
    fun scoringFailure(key: Pair<String, ConstructRange>): String? = scoringFailures[key]

    /** The status line for [stats] of the listed occurrences. */
    fun status(
        stats: ConstructAskStats?,
        thresholdPercent: Int,
    ): String = constructRankingStatus(progress, question, stats, thresholdPercent, failures.values, notice)

    /** Scores of [input]'s cases for the asked question, by file path and range; unranked cases are absent. */
    fun scores(input: ConstructRankingInput): Map<Pair<String, ConstructRange>, Double> {
        val cached = scoresKey?.let(cache::scores).orEmpty()
        if (cached.isEmpty()) return emptyMap()
        val sources = input.files.associateBy { it.path }
        val texts = HashMap<Pair<String, ConstructSide>, String?>()
        val scores = HashMap<Pair<String, ConstructRange>, Double>()
        for (file in input.report.files) {
            for (range in file.ranges) {
                val text = texts.getOrPut(file.path to range.side) { constructSourceText(sources[file.path], range.side) }
                cached[rankCaseId(file, range, text)]?.let { scores[file.path to range] = it }
            }
        }
        return scores
    }

    /** Stops the running batch, which then says so and refreshes the list itself; false when none was running. */
    fun stop(): Boolean = ranking.stop()

    /** Stops filtering by the question; cached scores are kept for when it is ranked again. */
    fun clear() {
        replaceQuestion(null, null)
        changed()
    }

    /** Cancels the work for the previous question, so that it no longer updates the state, and forgets its failures. */
    private fun replaceQuestion(
        next: String?,
        nextKey: String?,
    ) {
        ranking.abandon()
        stopRefresh()
        question = next
        scoresKey = nextKey
        failures.clear()
        stopScoring()
        notice = null
    }

    /**
     * Ranks every occurrence in the current filters against [question], which then filters every tab. Cached scores are
     * reused, so only new cases are sent; the list updates as each request returns.
     */
    fun rank(question: String) {
        val normalized = normalizeRankQuestion(question)
        if (normalized.isEmpty()) {
            notice = "Type a question first."
            statusChanged()
            return
        }
        val prompts = prompts()
        val key = prompts.cacheKey(ConstructRankingPrompts.PIPELINE, normalized)
        replaceQuestion(normalized, key)
        val ranked = input()
        if (ranked == null) {
            notice = "Wait for the scan to finish, then rank."
            changed()
            return
        }
        val cached = cache.scores(key)
        val run = ranking.begin(0 to 0)
        changed()
        run.launch(scope()) {
            suspend fun rankPending(progress: RawProgressReporter?) {
                progress?.text("Preparing cases…")
                val pending = withContext(Dispatchers.Default) { uncachedCases(ranked, cached) }
                if (pending.isEmpty()) return
                val decide = decisions()
                if (decide == null) {
                    if (run.isCurrent) notice = NOT_CONFIGURED
                    return
                }
                progress?.text("Ranking occurrences…")
                progress?.fraction(0.0)
                if (run.isCurrent) {
                    run.progress = 0 to pending.size
                    statusChanged()
                }
                var done = 0
                ConstructRanker(decide, prompts).rank(normalized, pending) { result ->
                    currentCoroutineContext().ensureActive()
                    if (!run.isCurrent) return@rank
                    cache.record(key, result.scores)
                    failures.putAll(result.failures)
                    done += result.scores.size + result.failures.size
                    progress?.fraction(done.toDouble() / pending.size)
                    run.progress = done to pending.size
                    refresh()
                }
            }

            try {
                ensureActive()
                if (project == null) {
                    rankPending(null)
                } else {
                    withBackgroundProgress(project, "Ranking construct occurrences", cancellable = true) {
                        reportRawProgress { rankPending(it) }
                    }
                }
            } catch (e: CancellationException) {
                if (run.isCurrent) notice = "Stopped. Rank again to score the remaining cases."
                throw e
            } finally {
                if (run.finish()) {
                    stopRefresh()
                    changed()
                }
            }
        }
        statusChanged()
    }

    private suspend fun uncachedCases(
        input: ConstructRankingInput,
        cached: Map<String, Double>,
    ): List<RankCase> {
        val context = currentCoroutineContext()
        val sources = input.files.associateBy { it.path }
        return input.report.files.flatMap { file ->
            file.ranges.mapNotNull { range ->
                context.ensureActive()
                val text = constructSourceText(sources[file.path], range.side)
                if (rankCaseId(file, range, text) in cached) null else buildRankCase(file, range, text)
            }
        }
    }

    /**
     * Scores only [range] in [file] against [question]; [sourceText] is the file's text on the range's side. A new question
     * this way becomes the rank filter, so the list shows the occurrences scored so far; scores cached for other
     * occurrences are kept.
     */
    fun rankOccurrence(
        question: String,
        file: FileConstructs,
        range: ConstructRange,
        sourceText: String?,
    ) {
        val normalized = normalizeRankQuestion(question)
        if (normalized.isEmpty()) return
        val prompts = prompts()
        val cacheKey = prompts.cacheKey(ConstructRankingPrompts.PIPELINE, normalized)
        val key = file.path to range
        // A running batch goes on with the prompts it started with.
        if (normalized != this.question || (cacheKey != scoresKey && !ranking.isRunning)) replaceQuestion(normalized, cacheKey)
        scoringFailures.remove(key)
        val case = buildRankCase(file, range, sourceText)
        val batchWillRank = ranking.isRunning
        if (case.id in cache.scores(cacheKey) || batchWillRank || key in scoringJobs) {
            changed()
            return
        }
        // The occurrence shows as being scored before its request starts.
        val known = { job: Job ->
            scoringJobs[key] = job
            changed()
        }
        scope().launchEntered(known) {
            try {
                ensureActive()
                val decide = decisions()
                if (decide == null) {
                    scoringFailures[key] = NOT_CONFIGURED
                    return@launchEntered
                }
                ConstructRanker(decide, prompts).rank(normalized, listOf(case)) { result ->
                    // A request whose question was replaced or cleared is cancelled; drop a result that arrives late.
                    currentCoroutineContext().ensureActive()
                    cache.record(cacheKey, result.scores)
                    result.failures[case.id]?.let { scoringFailures[key] = it }
                }
            } finally {
                if (scoringJobs[key] === coroutineContext[Job]) scoringJobs -= key
                // Skip the refresh when cancelled: a new question or clear refreshes itself, and disposal needs none.
                if (isActive) changed()
            }
        }
    }

    /** Cancels the single-occurrence scoring requests and forgets their failures, which belong to the previous question. */
    private fun stopScoring() {
        // Forgotten first, as cancelling may resume a request at once and make it remove itself.
        val stopped = scoringJobs.values.toList()
        scoringJobs.clear()
        stopped.forEach { it.cancel() }
        scoringFailures.clear()
    }

    /** Refreshes the list after a ranking batch: at once, then at most once per [REFRESH_MS] while batches keep coming. */
    private fun refresh() {
        if (refreshTimer.isRunning) {
            refreshPending = true
        } else {
            changed()
            refreshTimer.start()
        }
    }

    private fun stopRefresh() {
        refreshTimer.stop()
        refreshPending = false
    }

    /** Abandons the batch; [scope] belongs to the caller, who cancels it. */
    override fun dispose() {
        stopRefresh()
        ranking.abandon()
    }

    private companion object {
        /** At most one list rebuild per this interval while a ranking run saves batches. */
        const val REFRESH_MS = 400

        const val NOT_CONFIGURED = "The Decisions API is not configured. Set it up in Insight Chat settings."
    }
}
