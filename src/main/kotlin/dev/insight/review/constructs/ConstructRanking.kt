package dev.insight.review.constructs

import com.google.gson.JsonObject
import dev.insight.core.WHITESPACE_RUN
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
import dev.insight.prompts.Prompts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** One construct site as the Decisions API sees it; [id] is stable while the site and its file text are unchanged. */
data class RankCase(
    val id: String,
    val path: String,
    val range: ConstructRange,
    val code: String,
)

/** Cache identity of [range] in [file], whose text on the range's side is [sourceText]. */
fun rankCaseId(
    file: FileConstructs,
    range: ConstructRange,
    sourceText: String?,
): String =
    listOf(range.side, file.path, "${range.startLine}-${range.endLine}", range.kind, range.label, sourceText?.hashCode() ?: 0)
        .joinToString("|")

/** Normalizes a user question so trivial whitespace edits reuse cached answers. */
fun normalizeRankQuestion(question: String): String = question.trim().replace(WHITESPACE_RUN, " ")

/**
 * Builds the case for [range]: the site's lines plus [contextLines] around them, numbered, with the site's own lines
 * marked by `>`. Snippets longer than [maxLines] keep their start, which holds the construct itself.
 */
fun buildRankCase(
    file: FileConstructs,
    range: ConstructRange,
    sourceText: String?,
    contextLines: Int = 4,
    maxLines: Int = 80,
): RankCase {
    val id = rankCaseId(file, range, sourceText)
    val code =
        if (sourceText.isNullOrEmpty()) {
            range.summary
        } else {
            val snippet = extractSnippet(sourceText, range.startLine, range.endLine, contextLines)
            val lines = snippet.text.split('\n')
            val width = snippet.lastLine.toString().length
            val numbered =
                lines.take(maxLines).mapIndexed { index, line ->
                    val number = snippet.firstLine + index
                    val marker = if (number in snippet.highlightStartLine..snippet.highlightEndLine) ">" else " "
                    "$marker ${number.toString().padStart(width)} | $line"
                }
            (numbered + if (lines.size > maxLines) listOf("… (${lines.size - maxLines} more lines)") else emptyList())
                .joinToString("\n")
        }
    return RankCase(id, file.path, range, code)
}

/** Answers for one question: the probability per case ID that the question holds, and per-case failures. */
data class RankBatchResult(
    val scores: Map<String, Double>,
    val failures: Map<String, String>,
)

/**
 * Ranks construct sites against a user question with one Noul per site. Each site goes into its own question's
 * instructions, [batchSize] sites per request, at most [parallelism] requests at a time. A failed request is reported
 * per case through [rank]'s callback, never as a "no".
 */
class ConstructRanker(
    private val decide: DecisionFn,
    private val prompts: Prompts,
    private val batchSize: Int = 10,
    private val parallelism: Int = 4,
) {
    init {
        require(batchSize > 0 && parallelism > 0)
    }

    /** Ranks [cases]; [onBatch] runs after each request, serialized, in the caller's context. */
    suspend fun rank(
        question: String,
        cases: List<RankCase>,
        onBatch: suspend (RankBatchResult) -> Unit,
    ) {
        val asked = normalizeRankQuestion(question)
        require(asked.isNotEmpty()) { "Question must not be blank" }
        if (cases.isEmpty()) return
        val request = ConstructRankingRequest(prompts, asked)
        val permits = Semaphore(parallelism)
        val report = Mutex()
        coroutineScope {
            cases
                .chunked(batchSize)
                .map { batch ->
                    async {
                        val result = permits.withPermit { evaluate(request, batch) }
                        report.withLock { onBatch(result) }
                    }
                }.awaitAll()
        }
    }

    private suspend fun evaluate(
        request: ConstructRankingRequest,
        batch: List<RankCase>,
    ): RankBatchResult =
        try {
            val questions =
                batch.withIndex().associate { (index, case) -> rankQuestionId(index) to request.question(case) }
            val response = decide(DecisionRequest(request.state, questions))
            val scores = LinkedHashMap<String, Double>()
            val failures = LinkedHashMap<String, String>()
            batch.forEachIndexed { index, case ->
                when (val answer = response.answers[rankQuestionId(index)]) {
                    is DecisionAnswer.Noul -> scores[case.id] = answer.noul.coerceIn(0.0, 1.0)
                    else -> failures[case.id] = "No answer for this site"
                }
            }
            RankBatchResult(scores, failures)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.message ?: e.javaClass.simpleName
            RankBatchResult(emptyMap(), batch.associate { it.id to message })
        }
}

/** The id of the question about the case at [index] of a request. */
internal fun rankQuestionId(index: Int): String = "site_${index + 1}"

/** The state and questions that rank cases against the reader's [question] with the texts of [prompts]. */
internal class ConstructRankingRequest(
    prompts: Prompts,
    question: String,
) {
    /** Shared context; each question carries its own site. */
    val state = JsonObject().apply { addProperty("about", prompts.text(ConstructRankingPrompts.STATE)) }

    private val asked = prompts.render(ConstructRankingPrompts.QUESTION, mapOf("question" to question))

    fun question(case: RankCase): DecisionQuestion.Noul =
        DecisionQuestion.Noul(
            JsonObject().apply {
                addProperty("question", asked)
                add(
                    "site",
                    JsonObject().apply {
                        addProperty("file", case.path)
                        addProperty("construct", "${case.range.kind.label}: ${case.range.label}")
                        addProperty("code", case.code)
                    },
                )
            },
        )
}

/**
 * Successful answers per question, so the threshold can change, and earlier questions can be revisited, without new
 * requests. A question is identified by its text, or by [Prompts.cacheKey] of it when prompts can be customized. Failures are
 * not cached; asking again retries them. Keeps the [maxQuestions] most recently used questions.
 */
class ConstructRankingCache(
    private val maxQuestions: Int = 20,
) {
    private val answers =
        object : LinkedHashMap<String, MutableMap<String, Double>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MutableMap<String, Double>>) = size > maxQuestions
        }

    fun scores(question: String): Map<String, Double> = answers[normalizeRankQuestion(question)].orEmpty()

    fun record(
        question: String,
        scores: Map<String, Double>,
    ) {
        if (scores.isEmpty()) return
        answers.getOrPut(normalizeRankQuestion(question)) { HashMap() }.putAll(scores)
    }

    /** Questions asked so far, most recent first. */
    fun questions(): List<String> = answers.keys.reversed()
}
