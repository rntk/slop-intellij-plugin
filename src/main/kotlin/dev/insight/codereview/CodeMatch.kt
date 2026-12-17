package dev.insight.codereview

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionContextLimitException
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
import dev.insight.review.RadarSymbolKind
import dev.insight.review.constructs.RankBatchResult
import dev.insight.review.constructs.normalizeRankQuestion
import dev.insight.review.reviewFingerprint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

internal const val DEFAULT_MATCH_QUERY = "Find code that matches or closely resembles the reference code."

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

internal fun effectiveMatchQuery(query: String): String = normalizeRankQuestion(query).ifEmpty { DEFAULT_MATCH_QUERY }

internal fun codeMatchCacheKey(
    reference: CodeMatchReference,
    query: String,
): String = "${reference.id}\u0000${effectiveMatchQuery(query)}"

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
        val effectiveQuery = effectiveMatchQuery(query)
        val requestState = state(reference, effectiveQuery)
        val permits = Semaphore(parallelism)
        val report = Mutex()

        suspend fun rankBatch(batch: List<HeatBlock>) {
            val result =
                try {
                    permits.withPermit {
                        currentCoroutineContext().ensureActive()
                        evaluate(requestState, batch)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is DecisionContextLimitException && batch.size > 1) {
                        val midpoint = batch.size / 2
                        rankBatch(batch.subList(0, midpoint))
                        rankBatch(batch.subList(midpoint, batch.size))
                        return
                    }
                    val message = e.message ?: e.javaClass.simpleName
                    RankBatchResult(emptyMap(), batch.associate { it.id to message })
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
        requestState: JsonObject,
        batch: List<HeatBlock>,
    ): RankBatchResult {
        val questions =
            batch.withIndex().associate { (index, block) ->
                "block_${index + 1}" to DecisionQuestion.Noul(instructions(block), CRITERIA)
            }
        val response = decide(DecisionRequest(requestState, questions))
        val scores = LinkedHashMap<String, Double>()
        val failures = LinkedHashMap<String, String>()
        batch.forEachIndexed { index, block ->
            when (val answer = response.answers["block_${index + 1}"]) {
                is DecisionAnswer.Noul -> scores[block.id] = answer.noul.coerceIn(0.0, 1.0)
                else -> failures[block.id] = "No answer for this block"
            }
        }
        return RankBatchResult(scores, failures)
    }

    companion object {
        private val CRITERIA =
            mapOf(
                true to
                    JsonPrimitive(
                        "The candidate block matches `reference` according to `query`: a reader looking for code matching the " +
                            "reference and query would want to read this block.",
                    ),
                false to
                    JsonPrimitive(
                        "The candidate block does not match `reference` according to `query`, or only shares incidental syntax, " +
                            "imports, or unrelated symbol names.",
                    ),
            )

        internal fun state(
            reference: CodeMatchReference,
            effectiveQuery: String,
        ): JsonObject =
            JsonObject().apply {
                addProperty(
                    "about",
                    "The reader picked a reference symbol or piece of code (`reference`) and an arbitrary query (`query`) " +
                        "to find matching candidate blocks within the current scope. Each question shows one candidate block " +
                        "with its file, declaration, and numbered code.",
                )
                addProperty("query", effectiveQuery)
                add(
                    "reference",
                    JsonObject().apply {
                        reference.filePath?.takeIf { it.isNotBlank() }?.let { addProperty("file", it) }
                        reference.label?.takeIf { it.isNotBlank() }?.let { addProperty("declaration", it) }
                        reference.kind?.let { addProperty("kind", it.unit) }
                        addProperty("code", numberedCode(reference.trimmedCode, reference.lines?.first ?: 1))
                    },
                )
            }

        internal fun instructions(block: HeatBlock): JsonObject =
            JsonObject().apply {
                addProperty("question", "Does this candidate block match `reference` according to `query`?")
                add(
                    "block",
                    JsonObject().apply {
                        addProperty("file", block.filePath)
                        addProperty("declaration", block.name)
                        block.kind?.let { addProperty("kind", it.unit) }
                        addProperty("code", numberedCode(block.code, block.lines.first))
                    },
                )
            }
    }
}
