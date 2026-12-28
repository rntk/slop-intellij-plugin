package dev.insight.codereview

import dev.insight.decisions.DecisionContextLimitException
import dev.insight.decisions.DecisionFn
import dev.insight.model.RadarSymbolKind
import dev.insight.model.reviewFingerprint
import dev.insight.prompts.Prompts
import dev.insight.review.constructs.RankBatchResult
import dev.insight.review.constructs.normalizeRankQuestion
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * A picked symbol or code snippet that [CodeMatchRanker] matches against candidate [HeatBlock]s in the current scope.
 * [id] follows the reference's trimmed code and optional metadata so cache entries survive across identical selections.
 */
internal data class CodeMatchReference(
    val code: String,
    val label: String? = null,
    val filePath: String? = null,
    val kind: RadarSymbolKind? = null,
    val lines: IntRange? = null,
) {
    val trimmedCode: String get() = code.trim()

    val id: String =
        reviewFingerprint(
            "match-ref",
            filePath.orEmpty(),
            label.orEmpty(),
            kind?.name.orEmpty(),
            trimmedCode,
        )

    fun displaySummary(): String {
        val namePart =
            when {
                !label.isNullOrBlank() && kind != null -> "${kind.unit.replaceFirstChar { it.titlecase() }} $label"
                !label.isNullOrBlank() -> label
                else -> null
            }
        val locationPart =
            when {
                !filePath.isNullOrBlank() && lines != null ->
                    if (lines.first == lines.last) "$filePath:${lines.first}" else "$filePath:${lines.first}-${lines.last}"
                !filePath.isNullOrBlank() -> filePath
                lines != null -> if (lines.first == lines.last) "line ${lines.first}" else "lines ${lines.first}-${lines.last}"
                else -> null
            }
        if (namePart != null || locationPart != null) {
            return listOfNotNull(namePart, locationPart).joinToString(" · ")
        }
        val lineCount = trimmedCode.split('\n').size
        val lineWord = if (lineCount == 1) "line" else "lines"
        return "Custom code snippet ($lineCount $lineWord)"
    }

    companion object {
        fun fromBlock(block: HeatBlock): CodeMatchReference =
            CodeMatchReference(
                code = block.code,
                label = block.name,
                filePath = block.filePath,
                kind = block.kind,
                lines = block.lines,
            )
    }
}

/**
 * Whether [block] is the picked [reference] itself: the same file and overlapping lines. Scoring it would compare the
 * code to itself, so callers skip it before requesting scores. A reference without a file or lines (pasted code) never matches.
 */
internal fun isReferenceBlock(
    reference: CodeMatchReference,
    block: HeatBlock,
): Boolean {
    val lines = reference.lines ?: return false
    if (reference.filePath.isNullOrBlank() || reference.filePath != block.filePath) return false
    return lines.first <= block.lines.last && block.lines.first <= lines.last
}

internal fun effectiveMatchQuery(
    query: String,
    prompts: Prompts,
): String = normalizeRankQuestion(query).ifEmpty { prompts.text(CodeMatchPrompts.DEFAULT_QUERY) }

/** Editing a prompt gives another key, so blocks are scored anew. */
internal fun codeMatchCacheKey(
    reference: CodeMatchReference,
    query: String,
    prompts: Prompts,
): String = prompts.cacheKey(CodeMatchPrompts.PIPELINE, "${reference.id}\u0000${effectiveMatchQuery(query, prompts)}")

/** Short scope chip text for the controls row, e.g. "Diff review · 3 files". */
internal fun codeMatchScopeNotice(
    scopeLabel: String?,
    fileCount: Int,
): String {
    val name = scopeLabel?.takeIf { it.isNotBlank() } ?: "Current scope"
    if (fileCount <= 0) return name
    return "$name · $fileCount ${if (fileCount == 1) "file" else "files"}"
}

/** Full explanation of the scoped search, shown as the scope chip's tooltip. */
internal fun codeMatchScopeTooltip(explicitNotice: String? = null): String =
    explicitNotice?.takeIf { it.isNotBlank() }
        ?: "Scoped search: searches only the files in the current scope, not the whole project."

/**
 * Scores candidate [HeatBlock]s against a [CodeMatchReference] and an optional user [query] using one Noul per block,
 * up to [batchSize] blocks per request, and at most [parallelism] concurrent requests.
 */
internal class CodeMatchRanker(
    private val decide: DecisionFn,
    private val prompts: Prompts,
    private val batchSize: Int = 10,
    private val parallelism: Int = 4,
) {
    init {
        require(batchSize > 0 && parallelism > 0)
    }

    /** Scores [blocks] against [reference] and [query]. [onBatch] runs serially for each completed batch or sub-batch. */
    suspend fun rank(
        reference: CodeMatchReference,
        query: String,
        blocks: List<HeatBlock>,
        onBatch: suspend (RankBatchResult) -> Unit,
    ) {
        require(reference.trimmedCode.isNotEmpty()) { "Reference code must not be blank" }
        if (blocks.isEmpty()) return
        val request = CodeMatchRequest(prompts, reference, effectiveMatchQuery(query, prompts))
        val permits = Semaphore(parallelism)
        val report = Mutex()

        suspend fun rankBatch(batch: List<HeatBlock>) {
            val result =
                try {
                    permits.withPermit {
                        currentCoroutineContext().ensureActive()
                        evaluate(request, batch)
                    }
                } catch (_: DecisionContextLimitException) {
                    val midpoint = batch.size / 2
                    rankBatch(batch.subList(0, midpoint))
                    rankBatch(batch.subList(midpoint, batch.size))
                    return
                }
            report.withLock {
                currentCoroutineContext().ensureActive()
                onBatch(result)
            }
        }

        coroutineScope {
            blocks
                .chunked(batchSize)
                .map { batch -> async { rankBatch(batch) } }
                .awaitAll()
        }
    }

    private suspend fun evaluate(
        request: CodeMatchRequest,
        batch: List<HeatBlock>,
    ): RankBatchResult = evaluateHeatBatch(batch, request.state, decide, retryContextLimit = true, questionFor = request::question)
}
