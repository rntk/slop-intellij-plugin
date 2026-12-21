package dev.insight.review.constructs

import com.google.gson.JsonObject
import dev.insight.core.WHITESPACE_RUN
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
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
        val permits = Semaphore(parallelism)
        val report = Mutex()
        coroutineScope {
            cases
                .chunked(batchSize)
                .map { batch ->
                    async {
                        val result = permits.withPermit { evaluate(asked, batch) }
                        report.withLock { onBatch(result) }
                    }
                }.awaitAll()
        }
    }

    private suspend fun evaluate(
        question: String,
        batch: List<RankCase>,
    ): RankBatchResult =
        try {
            val questions =
                batch.withIndex().associate { (index, case) ->
                    "site_${index + 1}" to
                        DecisionQuestion.Noul(instructions(question, case))
                }
            val response = decide(DecisionRequest(STATE, questions))
            val scores = LinkedHashMap<String, Double>()
            val failures = LinkedHashMap<String, String>()
            batch.forEachIndexed { index, case ->
                when (val answer = response.answers["site_${index + 1}"]) {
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

    companion object {
        /** Shared context; each question carries its own site. */
        private val STATE =
            JsonObject().apply {
                addProperty(
                    "about",
                    "Code construct sites (error handling, control flow, resources, concurrency, comments) that static analysis " +
                        "found in the source files of a code review. Each question shows one site: its file, the " +
                        "construct kind and label (e.g. `Try / Catch: catch`, `Loop: for`, `Comment: line comment`), and its code " +
                        "with line numbers. Judge the question against that construct and its context. Lines marked with `>` are " +
                        "the site itself; the other lines are surrounding context.",
                )
            }

        internal fun instructions(
            question: String,
            case: RankCase,
        ) = JsonObject().apply {
            addProperty("question", question)
            add(
                "site",
                JsonObject().apply {
                    addProperty("file", case.path)
                    addProperty("construct", "${case.range.kind.label}: ${case.range.label}")
                    addProperty("code", case.code)
                },
            )
        }
    }
}

/**
 * Successful answers per question, so the threshold can change, and earlier questions can be revisited, without new
 * requests. Failures are not cached; asking again retries them. Keeps the [maxQuestions] most recently used questions.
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
