package dev.insight.codereview

import com.intellij.openapi.diagnostic.logger
import dev.insight.core.LatestRun
import dev.insight.decisions.DecisionFn
import dev.insight.model.CodeFile
import dev.insight.prompts.Prompts
import dev.insight.review.constructs.ConstructRankingCache
import dev.insight.review.constructs.RankBatchResult
import dev.insight.review.constructs.normalizeRankQuestion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

private val LOG = logger<HeatRun>()

/** The words and component names in which the Code heatmap and Code match differ. */
internal data class HeatLabels(
    /** Prefix of the component names. */
    val id: String,
    val title: String,
    /** The verb that starts scoring, as on the button. */
    val action: String,
    /** Said when a hit is asked for before anything was scored. */
    val nothingAsked: String,
    val progressTitle: String,
    val exportTooltip: String,
)

/** What the blocks in scope are scored for. Answers are cached under [key]; [query] and [reference] are what chat and export show. */
internal class HeatAsk(
    val key: String,
    val query: String,
    val reference: CodeMatchReference? = null,
    val rank: suspend (decide: DecisionFn, blocks: List<HeatBlock>, onBatch: suspend (RankBatchResult) -> Unit) -> Unit,
) {
    fun covers(block: HeatBlock): Boolean = reference == null || !isReferenceBlock(reference, block)
}

/** Scores blocks for a free-form [query], or null when it is blank. Editing a prompt gives another key, so blocks are scored anew. */
internal fun heatmapAsk(
    query: String,
    prompts: Prompts,
): HeatAsk? {
    val asked = normalizeRankQuestion(query).ifEmpty { return null }
    return HeatAsk(prompts.cacheKey(CodeHeatmapPrompts.PIPELINE, asked), asked) { decide, blocks, onBatch ->
        CodeHeatmapRanker(decide, prompts).rank(asked, blocks, onBatch)
    }
}

/** Scores blocks for how well they match [reference] according to [query], which may be blank. */
internal fun codeMatchAsk(
    reference: CodeMatchReference,
    query: String,
    prompts: Prompts,
): HeatAsk =
    HeatAsk(codeMatchCacheKey(reference, query, prompts), effectiveMatchQuery(query, prompts), reference) { decide, blocks, onBatch ->
        CodeMatchRanker(decide, prompts).rank(reference, query, blocks, onBatch)
    }

/** Runs work that reports the fraction done and a text, showing its progress to the reader. */
internal typealias HeatProgress = suspend (work: suspend (report: (Double, String) -> Unit) -> Unit) -> Unit

/**
 * The state behind [HeatBoard]: extracts the blocks in scope, scores them for one [HeatAsk] at a time, and keeps the
 * answers, failures, and current hit. Answers are cached per ask for the life of the run.
 *
 * Confined to one thread: [scope] must dispatch to the context [ui], and every method is called there.
 */
internal class HeatRun(
    private val labels: HeatLabels,
    private val scope: () -> CoroutineScope,
    private val ui: CoroutineContext,
    private val decisions: suspend () -> DecisionFn?,
    private val extractUnits: suspend (HeatScopeRequest) -> List<DeepTopicSource>,
    private val withProgress: HeatProgress = { work -> work { _, _ -> } },
) {
    private val scopeModel = HeatScopeModel()
    private val cache = ConstructRankingCache()
    private var extractJob: Job? = null
    private val scoring = LatestRun()
    private var orderedBy: List<String> = emptyList()
    private val failed = LinkedHashMap<String, String>()

    /** What is scored now; null before asking. */
    var asked: HeatAsk? = null
        private set

    /** The last thing to tell the reader, shown at the end of [status]. */
    var notice: String? = null

    /** The block the reader is at, by [HeatBlock.key]. */
    var currentHit: String? = null

    val failures: Map<String, String> get() = failed
    val files: List<HeatFile> get() = scopeModel.files
    val blocks: List<HeatBlock> get() = files.flatMap { it.blocks }
    val placeholder: String? get() = scopeModel.placeholder
    val scopeLabel: String? get() = scopeModel.scopeLabel
    val scopeNotice: String? get() = scopeModel.scopeNotice
    val isLoading: Boolean get() = scopeModel.isLoading
    val isRunning: Boolean get() = scoring.isRunning
    val hasBlocks: Boolean get() = scopeModel.hasBlocks

    fun block(key: String): HeatBlock? = scopeModel.block(key)

    fun scores(): Map<String, Double> = asked?.let { cache.scores(it.key) }.orEmpty()

    fun setLoading(message: String) = scopeModel.setLoading(message)

    fun setError(message: String) {
        cancelExtraction()
        scoring.abandon()
        scopeModel.setError(message)
    }

    /** Drops the shown blocks for a new scope, to be filled by [extract]; null when the scope is unchanged. */
    fun begin(
        files: List<CodeFile>,
        scopeLabel: String?,
        targetLines: IntRange?,
        targetName: String?,
        scopeNotice: String?,
    ): HeatScopeRequest? {
        val request = scopeModel.begin(files, scopeLabel, targetLines, targetName, scopeNotice) ?: return null
        cancelExtraction()
        if (isRunning) {
            scoring.abandon()
            notice = "Stopped because the files changed. ${labels.action} again to score the rest."
        }
        forgetHits()
        failed.clear()
        return request
    }

    /** Extracts the blocks of [request]; neither callback runs once another scope replaced it. */
    fun extract(
        request: HeatScopeRequest,
        onExtracted: () -> Unit,
        onFailed: () -> Unit,
    ) {
        extractJob =
            scope().launch {
                try {
                    // Splitting, slicing and fingerprinting every block is O(scope text); keep it off the UI thread.
                    val extracted =
                        withContext(Dispatchers.Default) {
                            val minGapLines = if (request.targetLines != null) Int.MAX_VALUE else HEAT_MIN_GAP_LINES
                            heatFiles(extractUnits(request), minGapLines = minGapLines)
                        }
                    if (scopeModel.complete(request, extracted)) {
                        extractJob = null
                        onExtracted()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("${labels.title} PSI extraction failed", e)
                    if (scopeModel.fail(request, "Could not extract symbols: ${e.message ?: e.javaClass.simpleName}")) {
                        extractJob = null
                        onFailed()
                    }
                }
            }
    }

    /**
     * Scores every block in scope not yet scored for [ask]. [onScores] runs as each request returns, [onChanged] when
     * scoring starts and when it ends.
     */
    fun start(
        ask: HeatAsk,
        onScores: () -> Unit,
        onChanged: () -> Unit,
    ) {
        scoring.abandon()
        if (ask.key != asked?.key) forgetHits()
        asked = ask
        failed.clear()
        notice = null
        val known = scores()
        val pending = blocks.filter(ask::covers).distinctBy { it.id }.filter { it.id !in known }
        if (pending.isEmpty()) {
            onChanged()
            return
        }
        val run = scoring.begin(0 to pending.size)
        onChanged()
        run.launch(scope()) {
            try {
                ensureActive()
                withProgress { report ->
                    val decide = decisions()
                    if (decide == null) {
                        if (run.isCurrent) notice = "The Decisions API is not configured. Set it up in Insight Chat settings."
                        return@withProgress
                    }
                    var done = 0
                    withContext(Dispatchers.IO) {
                        ask.rank(decide, pending) { result ->
                            currentCoroutineContext().ensureActive()
                            withContext(ui) publish@{
                                cache.record(ask.key, result.scores)
                                if (!run.isCurrent) return@publish
                                failed.putAll(result.failures)
                                done += result.scores.size + result.failures.size
                                report(done.toDouble() / pending.size, "$done of ${pending.size} blocks scored")
                                run.progress = done to pending.size
                                onScores()
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable + ui) { if (run.isCurrent) notice = stoppedNotice() }
                throw e
            } catch (e: Exception) {
                LOG.warn("${labels.title} scoring failed", e)
                if (run.isCurrent) notice = "Scoring failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                withContext(NonCancellable + ui) {
                    if (run.finish()) onChanged()
                }
            }
        }
    }

    /** Stops scoring and says so; false when nothing was being scored. */
    fun stopScoring(): Boolean {
        if (!isRunning) return false
        scoring.abandon()
        notice = stoppedNotice()
        return true
    }

    /** Cancels extraction, which starts over with the next [begin]. */
    fun abandonExtraction() {
        if (scopeModel.abandon()) cancelExtraction()
    }

    /** Forgets what was asked, for when it no longer describes the reader's input; false when nothing was asked. */
    fun reset(): Boolean {
        if (asked == null) return false
        scoring.abandon()
        asked = null
        failed.clear()
        forgetHits()
        return true
    }

    fun dispose() {
        scopeModel.abandon()
        cancelExtraction()
        scoring.abandon()
    }

    /**
     * The files as shown, by best score when [byScore]. While answers arrive that order is kept until [forgetOrder], so
     * files do not jump under the reader.
     */
    fun orderedFiles(byScore: Boolean): List<HeatFile> =
        when {
            !byScore -> files
            orderedBy.isNotEmpty() && isRunning -> files.sortedBy { orderedBy.indexOf(it.absolutePath) }
            else -> heatFileOrder(files, scores()).also { list -> orderedBy = list.map { it.absolutePath } }
        }

    fun forgetOrder() {
        orderedBy = emptyList()
    }

    /** The [step]th hit after the current one, best first and wrapping around; null, with a [notice], when there is none. */
    fun nextHit(
        step: Int,
        thresholdPercent: Int,
    ): HeatBlock? {
        val hits = hits(thresholdPercent)
        if (hits.isEmpty()) {
            notice = if (asked == null) labels.nothingAsked else "No block reaches $thresholdPercent%."
            return null
        }
        notice = null
        val index = hits.indexOfFirst { it.key == currentHit }
        return hits[if (index < 0) (if (step > 0) 0 else hits.lastIndex) else Math.floorMod(index + step, hits.size)]
    }

    fun canExport(thresholdPercent: Int): Boolean = scopeModel.canExport(hits(thresholdPercent).isNotEmpty())

    /** The blocks at or above the threshold, best first, with the question they answer; null before asking. */
    fun export(thresholdPercent: Int): Pair<List<HeatExportEntry>, HeatExportContext>? {
        if (isLoading) return null
        val ask = asked ?: return null
        return heatExportEntries(files, scores(), thresholdPercent / 100.0) to
            HeatExportContext(
                query = ask.query,
                thresholdPercent = thresholdPercent,
                totalBlocks = files.sumOf { it.blocks.size },
                scopeLabel = scopeLabel,
                title = labels.title,
                referenceLabel = ask.reference?.displaySummary(),
            )
    }

    /** What a chat about [block] knows; [reference] stands in for the asked one before anything is asked. */
    fun chatTarget(
        block: HeatBlock,
        thresholdPercent: Int,
        reference: CodeMatchReference? = null,
    ): HeatChatTarget? {
        val file = scopeModel.file(block.absolutePath) ?: return null
        val scores = scores()
        return HeatChatTarget(
            block = block,
            file = file,
            query = asked?.query,
            score = scores[block.id],
            failure = failed[block.id],
            threshold = thresholdPercent / 100.0,
            scopeLabel = scopeLabel,
            scopeFileCount = files.size,
            fileScores = scores,
            reference = asked?.reference ?: reference,
        )
    }

    fun status(thresholdPercent: Int): String {
        val parts = mutableListOf<String>()
        scopeLabel?.takeIf { it.isNotBlank() }?.let { parts += it }
        scoring.progress?.let { (done, all) -> parts += "Scoring $done / $all…" }
        val total = files.sumOf { it.blocks.size }
        if (asked != null && total > 0) {
            val hits = hits(thresholdPercent)
            parts += "${hits.size} of $total blocks ≥ $thresholdPercent%"
            hits.indexOfFirst { it.key == currentHit }.takeIf { it >= 0 }?.let { parts += "hit ${it + 1}" }
        } else if (total > 0) {
            parts += "$total blocks"
        }
        if (failed.isNotEmpty()) {
            parts += "${failed.size} failed (${failed.values.last().take(120)}); ${labels.action.lowercase()} again to retry"
        }
        notice?.let { parts += it }
        return parts.joinToString(" · ")
    }

    private fun hits(thresholdPercent: Int): List<HeatBlock> = heatHits(files, scores(), thresholdPercent / 100.0)

    private fun stoppedNotice() = "Stopped. ${labels.action} again to score the rest."

    private fun forgetHits() {
        currentHit = null
        forgetOrder()
    }

    private fun cancelExtraction() {
        extractJob?.cancel()
        extractJob = null
    }
}
