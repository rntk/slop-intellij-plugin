package dev.insight.review.safety.checks

import com.intellij.openapi.diagnostic.ControlFlowException
import dev.insight.core.describeFailure
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionApiException
import dev.insight.decisions.DecisionContextLimitException
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.isTooLarge
import dev.insight.model.ChunkOptions
import dev.insight.model.ReviewSource
import dev.insight.prompts.Prompts
import dev.insight.review.constructs.normalizeRankQuestion
import dev.insight.review.safety.SafetyCoverage
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyFinding
import dev.insight.review.safety.SafetyLocation
import dev.insight.review.safety.SafetyProblem
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetyScore
import dev.insight.review.safety.SafetySeverity
import dev.insight.review.safety.SafetySource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.BitSet
import java.util.Collections
import kotlin.math.roundToInt

/**
 * Units of 40 to 80 rows: small enough that a "yes" points at a block a reader takes in at once, large enough to show a
 * guard next to the call it protects and to keep the number of requests reasonable. The character limits keep dense code
 * near the same size. No file is read whole just because it is short in characters ([ChunkOptions.singleChars] is 0).
 */
val SAFETY_CHECK_UNITS = ChunkOptions(singleChars = 0, maxChars = 6_000, minChars = 3_000, maxLines = 80, minLines = 40)

/** A longer row, such as minified code, is cut: it would crowd out the rest of a request. */
private const val MAX_ROW_CHARS = 8_000

/** Cutting a row below this after size errors would leave nothing worth asking about. */
private const val MIN_ROW_CHARS = 500

/** Google Decisions accepts at most this many questions in one request. */
private const val MAX_QUESTIONS = 1_000

/** Code full of punctuation takes more tokens than prose, so this is below the usual four bytes a token. */
private const val BYTES_PER_TOKEN = 3

/** Sent after each block: [scores] are new since the last call, including reused ones. */
data class SafetyCheckProgress(
    val filesDone: Int,
    val files: Int,
    val scores: List<SafetyScore>,
)

/** What a run would send now; answers already known cost nothing. Retries and splits after server errors are not counted. */
data class SafetyCheckEstimate(
    val requests: Int,
    val inputTokens: Long,
    /** Files that have no text to check or cannot be read. */
    val unreadable: Int,
)

/**
 * Answers by question, file evidence and rows, so that adding one question asks only that one. Edited prompts have their
 * own entries. Keep one per Decisions configuration and [clear] it when the model changes. Thread safe.
 */
class SafetyScoreCache(
    private val maxEntries: Int = 20_000,
) {
    internal data class Key(
        val path: String,
        val fingerprint: String,
        val prompts: String,
        val question: String,
    )

    internal data class Answer(
        val score: Double,
        /** The length rows were cut to in the request. */
        val rowChars: Int,
    )

    private val entries =
        object : LinkedHashMap<Key, MutableMap<IntRange, Answer>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, MutableMap<IntRange, Answer>>) = size > maxEntries
        }

    @Synchronized
    internal fun answers(key: Key): Map<IntRange, Answer> = entries[key]?.toMap().orEmpty()

    @Synchronized
    internal fun record(
        key: Key,
        rows: IntRange,
        answer: Answer,
    ) {
        entries.getOrPut(key) { HashMap() }[rows] = answer
    }

    @Synchronized
    fun clear() = entries.clear()
}

/**
 * Asks yes/no safety questions about every row of the reviewed files: all questions about one block go in one request
 * where the limits allow. What could not be asked is always reported in the coverage and problems, never read as "no".
 * [requestTokens] and [questionTokens] are the backend's limits for the state with all questions and with any one.
 */
class SafetyChecks(
    private val decide: DecisionFn,
    private val prompts: Prompts,
    private val cache: SafetyScoreCache = SafetyScoreCache(),
    private val requestTokens: Int = 64_000,
    private val questionTokens: Int = 32_000,
    private val parallelism: Int = 4,
    private val units: ChunkOptions = SAFETY_CHECK_UNITS,
) {
    init {
        require(requestTokens > 0 && questionTokens > 0 && parallelism > 0)
    }

    private val request = SafetyCheckRequest(prompts)

    /** Rows of one block and the questions still to ask about them. */
    private data class Ask(
        val rows: IntRange,
        val questions: List<String>,
        val rowChars: Int = MAX_ROW_CHARS,
    )

    /** [tokens] is null when even the smallest form of [ask] exceeds the limits. */
    private class Planned(
        val ask: Ask,
        val tokens: Long?,
    )

    /**
     * Runs off the EDT, since it reads the files. Cancelling it, or [decide] being cancelled, returns what was finished with
     * `cancelled = true`; a caller that must use that result must not wrap this call in a `withContext` that would drop it.
     * The result has scores only: [safetyCheckFindings] turns them into findings for the reader's threshold.
     */
    suspend fun run(
        files: List<ReviewSource>,
        questions: List<String>,
        onProgress: suspend (SafetyCheckProgress) -> Unit = {},
    ): SafetyRun {
        val asked = normalized(questions)
        val run = Run(files, asked, onProgress)
        var cancelled = false
        try {
            run.checkAll()
        } catch (e: StopRun) {
            run.problem(SafetyProblem(e.message.orEmpty()))
        } catch (_: PortCancelled) {
            cancelled = true
        } catch (_: CancellationException) {
            cancelled = true
        }
        return run.result(cancelled)
    }

    fun estimate(
        files: List<ReviewSource>,
        questions: List<String>,
    ): SafetyCheckEstimate {
        val asked = normalized(questions)
        var requests = 0
        var tokens = 0L
        var unreadable = 0
        for (file in files) {
            val evidence = load(file).first
            if (evidence == null) {
                unreadable++
                continue
            }
            for (unit in evidence.units(units)) {
                for (ask in pending(evidence, unit.rows, asked).second) {
                    for (planned in plan(evidence, ask)) {
                        val size = planned.tokens ?: continue
                        requests++
                        tokens += size
                    }
                }
            }
        }
        return SafetyCheckEstimate(requests, tokens, unreadable)
    }

    private fun normalized(questions: List<String>): List<String> {
        val asked = questions.map(::normalizeRankQuestion).filter { it.isNotEmpty() }.distinct()
        require(asked.isNotEmpty()) { "Enter at least one question" }
        return asked
    }

    /** The evidence of [file], or why it has none. */
    private fun load(file: ReviewSource): Pair<SafetyEvidence?, String?> =
        try {
            val evidence = SafetyEvidence.of(file)
            val why = if (evidence == null) "No text to check" else evidence.unusable?.let { "Not checked: $it" }
            evidence.takeIf { why == null } to why
        } catch (e: IllegalStateException) {
            if (e is CancellationException || e is ControlFlowException) throw e
            null to describeFailure(e)
        } catch (e: IOException) {
            null to describeFailure(e)
        }

    private fun key(
        evidence: SafetyEvidence,
        question: String,
    ) = SafetyScoreCache.Key(
        evidence.file.path,
        evidence.file.fingerprint,
        prompts.fingerprint(SafetyCheckPrompts.PIPELINE),
        question,
    )

    /**
     * The known answers within [rows], and what is left to ask: per question the rows no answer covers, with questions that
     * miss the same rows asked together. Blank stretches need no request.
     */
    private fun pending(
        evidence: SafetyEvidence,
        rows: IntRange,
        questions: List<String>,
    ): Pair<List<Pair<SafetyScore, Int>>, List<Ask>> {
        val known = mutableListOf<Pair<SafetyScore, Int>>()
        val gaps = LinkedHashMap<IntRange, MutableList<String>>()
        for (question in questions) {
            var next = rows.first

            fun gap(until: Int) {
                val gap = next..until
                if (hasText(evidence, gap)) gaps.getOrPut(gap) { mutableListOf() } += question
            }
            cache
                .answers(key(evidence, question))
                .entries
                .filter { it.key.first >= rows.first && it.key.last <= rows.last }
                .sortedBy { it.key.first }
                .forEach { (range, answer) ->
                    if (range.first < next) return@forEach
                    gap(range.first - 1)
                    known += SafetyScore(question, evidence.file.path, range, answer.score) to answer.rowChars
                    next = range.last + 1
                }
            gap(rows.last)
        }
        return known to gaps.map { (range, asked) -> Ask(range, asked) }
    }

    private fun hasText(
        evidence: SafetyEvidence,
        rows: IntRange,
    ) = rows.any { evidence.rows[it - 1].isNotBlank() }

    /** The requests for [ask]: questions are packed into as few as the limits allow, and too large blocks are split first. */
    private fun plan(
        evidence: SafetyEvidence,
        ask: Ask,
    ): List<Planned> {
        val state = tokens(request.state(evidence, ask.rows, ask.rowChars).toString())
        val sizes =
            ask.questions.map { question ->
                val built = request.question(question)
                tokens(built.instructions.toString() + built.criteria?.values?.joinToString(""))
            }
        if (sizes.any { state + it > minOf(questionTokens, requestTokens) }) {
            val smaller = shrink(evidence, ask) ?: return listOf(Planned(ask, null))
            return smaller.flatMap { plan(evidence, it) }
        }
        val planned = mutableListOf<Planned>()
        var group = mutableListOf<String>()
        var total = state
        ask.questions.forEachIndexed { index, question ->
            if (group.isNotEmpty() && (total + sizes[index] > requestTokens || group.size == MAX_QUESTIONS)) {
                planned += Planned(ask.copy(questions = group), total)
                group = mutableListOf()
                total = state
            }
            group += question
            total += sizes[index]
        }
        planned += Planned(ask.copy(questions = group), total)
        return planned
    }

    private fun tokens(text: String): Long = (text.toByteArray().size / BYTES_PER_TOKEN + 1).toLong()

    /** Smaller forms of [ask]: half the rows, then half the questions, then a shorter row; null when nothing is left to cut. */
    private fun shrink(
        evidence: SafetyEvidence,
        ask: Ask,
    ): List<Ask>? {
        val rows = ask.rows
        if (rows.first < rows.last) {
            val middle = rows.first + (rows.last - rows.first) / 2
            return listOf(rows.first..middle, middle + 1..rows.last).filter { hasText(evidence, it) }.map { ask.copy(rows = it) }
        }
        if (ask.questions.size > 1) {
            return ask.questions.chunked((ask.questions.size + 1) / 2).map { ask.copy(questions = it) }
        }
        val length = minOf(evidence.rows[rows.first - 1].length, ask.rowChars)
        if (length <= MIN_ROW_CHARS) return null
        return listOf(ask.copy(rowChars = maxOf(length / 2, MIN_ROW_CHARS)))
    }

    /** Which rows of one file were answered, and for how many of the questions. */
    private class Tally(
        val evidence: SafetyEvidence,
    ) {
        private val answered = IntArray(evidence.rows.size)
        private val cut = BitSet()

        @Synchronized
        fun answered(
            rows: IntRange,
            rowChars: Int,
        ) {
            for (row in rows) {
                answered[row - 1]++
                if (evidence.rows[row - 1].length > rowChars) cut.set(row - 1)
            }
        }

        @Synchronized
        fun coverage(questions: Int): SafetyCoverage {
            val rows = 1..evidence.rows.size
            val text = rows.filter { evidence.rows[it - 1].isNotBlank() }
            return SafetyCoverage(
                evidence.file.path,
                rows.last,
                sent = ranges(rows.filter { answered[it - 1] >= questions && !cut[it - 1] }),
                partial = ranges(text.filter { answered[it - 1] in 1 until questions || answered[it - 1] > 0 && cut[it - 1] }),
                missing = ranges(text.filter { answered[it - 1] == 0 }),
            )
        }

        private fun ranges(rows: List<Int>): List<IntRange> {
            val result = mutableListOf<IntRange>()
            for (row in rows) {
                val last = result.lastOrNull()
                if (last != null && last.last == row - 1) result[result.lastIndex] = last.first..row else result += row..row
            }
            return result
        }
    }

    /** A failure every further request would hit too. */
    private class StopRun(
        message: String,
    ) : RuntimeException(message)

    /**
     * [decide] or the progress callback was cancelled while this run was not. A plain CancellationException of a child
     * coroutine would be dropped silently and leave its rows unreported.
     */
    private class PortCancelled : RuntimeException()

    private inner class Run(
        private val files: List<ReviewSource>,
        private val questions: List<String>,
        private val onProgress: suspend (SafetyCheckProgress) -> Unit,
    ) {
        private val tallies = arrayOfNulls<Tally>(files.size)
        private val loaded = BooleanArray(files.size)
        private val scores = Collections.synchronizedList(mutableListOf<SafetyScore>())
        private val problems = Collections.synchronizedList(mutableListOf<SafetyProblem>())
        private val requests = Semaphore(parallelism)
        private val report = Mutex()
        private var filesDone = 0

        fun problem(problem: SafetyProblem) {
            problems += problem
        }

        suspend fun checkAll() {
            // Bounds the file texts held at once, not only the requests.
            val open = Semaphore(parallelism)
            coroutineScope {
                files.indices.forEach { index ->
                    open.acquire()
                    launch {
                        try {
                            checkFile(index)
                        } finally {
                            open.release()
                        }
                    }
                }
            }
        }

        private fun open(index: Int): Tally? {
            val (evidence, why) = load(files[index])
            loaded[index] = true
            if (evidence == null) {
                problem(SafetyProblem(why.orEmpty(), files[index].path))
                return null
            }
            return Tally(evidence).also { tallies[index] = it }
        }

        private suspend fun checkFile(index: Int) {
            val tally = open(index)
            if (tally != null) {
                coroutineScope {
                    tally.evidence.units(units).forEach { unit ->
                        launch { requests.withPermit { checkUnit(tally, unit.rows) } }
                    }
                }
            }
            report.withLock {
                filesDone++
                progress(emptyList())
            }
        }

        private suspend fun checkUnit(
            tally: Tally,
            rows: IntRange,
        ) {
            val (known, asks) = pending(tally.evidence, rows, questions)
            val found = mutableListOf<SafetyScore>()
            for ((score, rowChars) in known) {
                tally.answered(score.rows, rowChars)
                found += score
            }
            scores += found
            if (found.isNotEmpty()) report.withLock { progress(found) }
            asks.forEach { ask(tally, it) }
        }

        private suspend fun progress(new: List<SafetyScore>) = port { onProgress(SafetyCheckProgress(filesDone, files.size, new)) }

        private suspend fun <T> port(call: suspend () -> T): T =
            try {
                call()
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                throw PortCancelled()
            }

        private suspend fun ask(
            tally: Tally,
            ask: Ask,
        ) {
            for (planned in plan(tally.evidence, ask)) send(tally, planned)
        }

        private suspend fun send(
            tally: Tally,
            planned: Planned,
        ) {
            val ask = planned.ask
            val path = tally.evidence.file.path
            if (planned.tokens == null) {
                problem(SafetyProblem("Too large for the Decisions context window", path, ask.rows))
                return
            }
            val body =
                DecisionRequest(
                    request.state(tally.evidence, ask.rows, ask.rowChars),
                    ask.questions.withIndex().associate { (i, question) -> safetyQuestionId(i) to request.question(question) },
                )
            val response: DecisionResponse =
                try {
                    port { decide(body) }
                } catch (e: PortCancelled) {
                    throw e
                } catch (e: Exception) {
                    if (e is CancellationException || e is ControlFlowException) throw e
                    if (e is DecisionContextLimitException || (e as? DecisionApiException)?.isTooLarge == true) {
                        val smaller = shrink(tally.evidence, ask)
                        if (smaller != null) {
                            smaller.forEach { ask(tally, it) }
                            return
                        }
                    }
                    fatal(e)?.let { throw StopRun(it) }
                    problem(SafetyProblem(describeFailure(e), path, ask.rows))
                    return
                }
            record(tally, ask, response)
        }

        private suspend fun record(
            tally: Tally,
            ask: Ask,
            response: DecisionResponse,
        ) {
            val evidence = tally.evidence
            val found = mutableListOf<SafetyScore>()
            val unanswered = mutableListOf<String>()
            ask.questions.forEachIndexed { i, question ->
                val score = (response.answers[safetyQuestionId(i)] as? DecisionAnswer.Noul)?.noul?.takeUnless { it.isNaN() }
                if (score == null) {
                    unanswered += question
                } else {
                    val bounded = score.coerceIn(0.0, 1.0)
                    cache.record(key(evidence, question), ask.rows, SafetyScoreCache.Answer(bounded, ask.rowChars))
                    tally.answered(ask.rows, ask.rowChars)
                    found += SafetyScore(question, evidence.file.path, ask.rows, bounded)
                }
            }
            if (unanswered.isNotEmpty()) {
                problem(SafetyProblem("No answer for: ${unanswered.joinToString("; ")}", evidence.file.path, ask.rows))
            }
            scores += found
            if (found.isNotEmpty()) report.withLock { progress(found) }
        }

        private fun fatal(error: Exception): String? {
            val status = (error as? DecisionApiException)?.statusCode
            return when {
                status == 401 || status == 403 -> "The Decisions API refused the API key (HTTP $status). Check the settings."
                status == 404 -> "The Decisions API was not found (HTTP 404). Check the server address and model."
                generateSequence<Throwable>(error) { it.cause }.take(8).any { it is ConnectException || it is UnknownHostException } ->
                    "Could not reach the Decisions server: ${describeFailure(error)}"
                else -> null
            }
        }

        /** Files a stopped run never opened are read now, so that their rows are listed as missing. */
        fun result(cancelled: Boolean): SafetyRun {
            files.indices.filterNot { loaded[it] }.forEach { open(it) }
            val fileOrder = files.withIndex().associate { (index, file) -> file.path to index }
            val questionOrder = questions.withIndex().associate { (index, question) -> question to index }
            return SafetyRun(
                SafetySource.CHECK,
                scores =
                    synchronized(scores) { scores.toList() }.sortedWith(
                        compareBy({ fileOrder[it.path] }, { it.rows.first }, { questionOrder[it.question] }),
                    ),
                coverage = tallies.filterNotNull().map { it.coverage(questions.size) },
                problems = synchronized(problems) { problems.toList() }.sortedWith(compareBy({ fileOrder[it.path] }, { it.rows?.first })),
                cancelled = cancelled,
            )
        }
    }
}

/**
 * The findings of [scores] at or above [threshold], most probable first. [evidence] is of the checked files; a score whose
 * file is not among them has no place to point at and is left out.
 */
fun safetyCheckFindings(
    scores: List<SafetyScore>,
    evidence: Collection<SafetyEvidence>,
    threshold: Double,
    origin: String = "Checks",
): List<SafetyFinding> {
    val byPath = evidence.associateBy { it.file.path }
    return scores
        .filter { it.score >= threshold }
        .sortedByDescending { it.score }
        .mapNotNull { score ->
            val file = byPath[score.path] ?: return@mapNotNull null
            SafetyFinding(
                source = SafetySource.CHECK,
                origin = origin,
                rule = score.question,
                title = score.question,
                detail = "Answered yes with ${(score.score * 100).roundToInt()}% probability.",
                severity = SafetySeverity.UNRATED,
                location = file.location(score.rows) ?: SafetyLocation(score.path, null),
                excerpt = file.excerpt(score.rows),
                score = score.score,
                onChangedLine = file.touchesChange(score.rows),
            )
        }
}
