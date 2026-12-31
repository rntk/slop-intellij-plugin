package dev.insight.review.safety.llm

import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import dev.insight.agent.ChatTool
import dev.insight.agent.FileTrace
import dev.insight.agent.FileTraceContext
import dev.insight.agent.ProjectToolDefinitions
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.ToolChatRunner
import dev.insight.agent.ToolRegistry
import dev.insight.agent.TraceDocument
import dev.insight.agent.TraceFile
import dev.insight.agent.TraceKey
import dev.insight.agent.applyTo
import dev.insight.agent.describeChatFailure
import dev.insight.agent.isContextOverflow
import dev.insight.agent.traceLineRanges
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.llm.CompletionRequest
import dev.insight.llm.LlmApiException
import dev.insight.llm.LlmContextLimitException
import dev.insight.llm.LlmMessage
import dev.insight.llm.LlmProtocolException
import dev.insight.llm.LlmRole
import dev.insight.llm.forEachConcurrently
import dev.insight.llm.packBatches
import dev.insight.model.ChunkOptions
import dev.insight.model.PatchSource
import dev.insight.model.ReviewSource
import dev.insight.model.sourceLines
import dev.insight.prompts.Prompts
import dev.insight.review.safety.SafetyCoverage
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyFinding
import dev.insight.review.safety.SafetyProblem
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.mergeFindings
import dev.insight.review.safety.ranges
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.util.BitSet

private val LOG = logger<SafetyScan>()

/** Limits of a scan. Requests stay small on purpose: a model overlooks more in a long message than in a short one. */
data class SafetyScanLimits(
    /** How a file is split into units. */
    val chunks: ChunkOptions = ChunkOptions(),
    /** Small units share a request up to this many units and characters; a larger unit gets its own. */
    val batchUnits: Int = 6,
    val batchChars: Int = 12_000,
    /** Longer rows, as in minified files, are cut and reported as partly sent. */
    val rowChars: Int = 8_000,
    val concurrency: Int = 4,
    /** Rounds of tool calls per request before the model must answer. */
    val toolRounds: Int = 8,
    val toolResultChars: Int = 12_000,
    /** Above this size older tool results are dropped from a request, never the reviewed rows. */
    val contextChars: Int = 96_000,
    /** How often an unusable answer is sent back. */
    val answerRetries: Int = 2,
) {
    init {
        require(batchUnits >= 1 && batchChars >= 1 && rowChars >= MIN_ROW_CHARS && concurrency >= 1)
        require(toolRounds >= 0 && toolResultChars > 0 && contextChars > 0 && answerRetries >= 0)
    }
}

/** Which text of a file a tool showed. */
enum class SafetyReadKind {
    /** The project file as it was during the scan. */
    PROJECT,

    /** The reviewed source, or the after side of a reviewed change. */
    REVIEWED,
    BEFORE,
    PATCH,
}

/**
 * What the model read of a file through tools while scanning, beyond the rows it was sent. It never counts as coverage.
 * [lines] and [partial] are 1-based lines of the text [kind] names.
 */
data class SafetyContextRead(
    val path: String,
    val kind: SafetyReadKind,
    val lines: List<IntRange>,
    val partial: List<IntRange> = emptyList(),
)

data class SafetyScanResult(
    val run: SafetyRun,
    /** Reads of finished requests only, sorted by path. */
    val contextReads: List<SafetyContextRead> = emptyList(),
)

/** [result] holds everything finished so far; its coverage lists rows still waiting as missing. */
data class SafetyScanProgress(
    val result: SafetyScanResult,
    val doneRequests: Int,
    val totalRequests: Int,
)

/** The requests of a scan, and the files it cannot check. */
internal class SafetyScanPlan(
    val scope: Map<String, SafetyEvidence>,
    val batches: List<List<SafetyPiece>>,
    val problems: List<SafetyProblem>,
)

/** Reads the text of every file, so call it off the EDT. [checkCancelled] is called before each file. */
internal fun planSafetyScan(
    files: List<ReviewSource>,
    limits: SafetyScanLimits = SafetyScanLimits(),
    checkCancelled: () -> Unit = {},
): SafetyScanPlan {
    val scope = linkedMapOf<String, SafetyEvidence>()
    val problems = mutableListOf<SafetyProblem>()
    for (file in files) {
        checkCancelled()

        fun skip(reason: String) {
            problems += SafetyProblem("Not scanned: $reason", file.path)
        }
        val evidence =
            try {
                SafetyEvidence.of(file)
            } catch (e: CancellationException) {
                throw e // Also an IllegalStateException.
            } catch (e: IllegalStateException) {
                skip(e.message ?: "the text could not be read")
                continue
            }
        when {
            evidence == null -> skip("the file has no text to check")
            file.path in scope -> skip("another file with this path is already in the scan")
            else -> evidence.unusable?.let(::skip) ?: scope.put(file.path, evidence)
        }
    }
    val pieces =
        scope.values
            .flatMap { it.units(limits.chunks) }
            .map { SafetyPiece(it.evidence, it.rows, limits.rowChars) }
            .filterNot { it.blank }
    return SafetyScanPlan(scope, packBatches(pieces, limits.batchUnits, limits.batchChars) { it.chars }, problems)
}

/**
 * The requests that send every row of [files] once. Tool calls, unusable answers and requests that turn out too large add
 * more. Reads the text of every file, so call it off the EDT.
 */
fun estimateSafetyScanRequests(
    files: List<ReviewSource>,
    limits: SafetyScanLimits = SafetyScanLimits(),
): Int = planSafetyScan(files, limits).batches.size

/**
 * Asks a model for security and data safety problems in reviewed files. The scan itself sends every row of every file, so
 * coverage does not depend on what the model chooses to read; [tools] only let it follow callers and configuration.
 *
 * Coverage is measured in the messages of the request whose answer was used, after the runner fitted them to its window.
 * It says that the model accepted a row, not that it paid attention to it.
 */
class SafetyScan(
    private val complete: CompletionFn,
    tools: List<ChatTool>,
    private val prompts: Prompts,
    /** Shown as the origin of the findings: the model's name. */
    private val origin: String,
    private val limits: SafetyScanLimits = SafetyScanLimits(),
) {
    // Every turn already has the rows it is responsible for. Reads beyond them are optional.
    private val registry: ToolRegistry? =
        prompts
            .tools(SafetyScanPrompts.PIPELINE)
            .applyTo(tools)
            .takeIf { it.isNotEmpty() }
            ?.let { configured ->
                val projectNames = ProjectToolDefinitions.CONTEXT.mapTo(hashSetOf()) { it.name }
                val (project, snapshot) = configured.partition { it.definition.name in projectNames }
                ToolRegistry()
                    .register("reading and searching the review snapshot", snapshot)
                    .register("finding, reading and searching project files", project)
            }

    /**
     * Scans [files]; call it off the EDT. A failed request leaves its rows missing, adds a problem, and the run goes on; a
     * failure that every request would share, such as a rejected key, ends the run. When the calling coroutine is cancelled,
     * this returns what is finished with `cancelled = true` instead of throwing, so that the caller can still show it; the
     * caller must not suspend before it has. [onProgress] calls never overlap.
     */
    suspend fun run(
        files: List<ReviewSource>,
        focus: String? = null,
        onProgress: suspend (SafetyScanProgress) -> Unit = {},
    ): SafetyScanResult {
        var state: ScanState? = null
        return try {
            val context = currentCoroutineContext()
            val plan = withContext(Dispatchers.IO) { planSafetyScan(files, limits) { context.ensureActive() } }
            val started = ScanState(plan, onProgress).also { state = it }
            started.report()
            forEachConcurrently(plan.batches, limits.concurrency) { batch ->
                scan(batch, focus, started)
                started.batchDone()
                started.report()
            }
            started.result(cancelled = false)
        } catch (_: ScanStopped) {
            checkNotNull(state).result(cancelled = false)
        } catch (_: CancellationException) {
            state?.result(cancelled = true) ?: SafetyScanResult(SafetyRun(SafetySource.LLM, cancelled = true))
        }
    }

    /** Sends [pieces], in smaller requests when they do not fit. */
    private suspend fun scan(
        pieces: List<SafetyPiece>,
        focus: String?,
        state: ScanState,
    ) {
        val turn =
            try {
                read(pieces, focus, state)
            } catch (e: RequestTooLarge) {
                val smaller =
                    split(pieces)
                        ?: state.stop("Not even one shortened row fits in the model's context window: ${describeChatFailure(e.failure)}")
                for (part in smaller) {
                    scan(part, focus, state)
                    state.report()
                }
                return
            } catch (e: Exception) {
                if (e is CancellationException) {
                    // A cancelled run ends here; a request that was cancelled on its own is a failure like any other.
                    currentCoroutineContext().ensureActive()
                } else if (e is ControlFlowException) {
                    throw e
                }
                LOG.info("A safety scan request failed", e)
                if (state.failsEveryRequest(e)) state.stop("The scan stopped: ${describeChatFailure(e)}")
                state.failed(pieces, describeChatFailure(e))
                return
            }
        state.finished(pieces, turn)
    }

    /** One conversation about [pieces]. When its tool calls prevent an answer, a second one without tools must give it. */
    private suspend fun read(
        pieces: List<SafetyPiece>,
        focus: String?,
        state: ScanState,
    ): Turn {
        val messages = safetyScanMessages(prompts, pieces, focus)
        if (registry != null) {
            try {
                return turn(pieces, messages, registry, state)
            } catch (e: LlmProtocolException) {
                LOG.info("A safety scan request gave no usable answer; asking again without tools", e)
            } catch (e: ToolResultsTooLarge) {
                LOG.info("Tool results did not fit; asking again without tools", e.failure)
            }
        }
        return try {
            turn(pieces, messages, null, state)
        } catch (e: ToolResultsTooLarge) {
            throw e.failure
        }
    }

    private suspend fun turn(
        pieces: List<SafetyPiece>,
        messages: List<LlmMessage>,
        registry: ToolRegistry?,
        state: ScanState,
    ): Turn {
        val trace = TurnTrace(pieces.map { it.evidence }, state.plan.scope)
        var reply = ""
        val runner =
            ToolChatRunner(
                { request -> trace.complete(request, complete).also { reply = it.content } },
                tools = emptyList(),
                maxToolRounds = if (registry == null) limits.answerRetries else limits.toolRounds + limits.answerRetries,
                maxToolResultChars = limits.toolResultChars,
                maxContextChars = limits.contextChars,
                maxHistoryChars = 0,
                followUp = { answerProblem(reply)?.let { safetyRetryNote(prompts, it) } },
                maxFollowUps = limits.answerRetries,
                registry = registry,
            )
        try {
            // Project tools register the text they read with the trace they find in the context.
            withContext(FileTraceContext(trace.context)) { runner.run(messages, trace::toolCalled) }
        } catch (e: LlmApiException) {
            if (!e.isContextOverflow()) throw e
            throw if (trace.accepted) ToolResultsTooLarge(e) else RequestTooLarge(e)
        } catch (e: LlmContextLimitException) {
            throw if (trace.accepted) ToolResultsTooLarge(e) else RequestTooLarge(e)
        }
        val answer = parseSafetyAnswer(reply) ?: throw LlmProtocolException("The model's answer is not in the required format")
        val given = trace.given()
        val citations = SafetyCitations(state.plan.scope, given, origin)
        return Turn(given, answer.claims.map(citations::check))
    }

    private fun answerProblem(reply: String): String? {
        val answer = parseSafetyAnswer(reply) ?: return "it is not a JSON object with a findings list"
        return answer.errors
            .takeIf { it.isNotEmpty() }
            ?.take(5)
            ?.joinToString("; ")
    }
}

/** The first request of a turn was rejected for its size, so the reviewed rows themselves do not fit. */
private class RequestTooLarge(
    val failure: Exception,
) : Exception(failure)

/** A later request of a turn was too large, after the reviewed rows had been accepted. */
private class ToolResultsTooLarge(
    val failure: Exception,
) : Exception(failure)

/** Ends the run early; the reason is in its problems. */
private class ScanStopped : Exception()

/** A finished conversation: what the model was given, and its checked findings. */
private class Turn(
    val given: GivenText,
    val claims: List<CheckedClaim>,
)

/** Rows of a file cannot be cut below this many characters. */
private const val MIN_ROW_CHARS = 200

/** Two smaller requests: half of the pieces, half of the rows, or a shorter cut of a single row. Null when none is left. */
internal fun split(pieces: List<SafetyPiece>): List<List<SafetyPiece>>? {
    if (pieces.size > 1) return pieces.chunked((pieces.size + 1) / 2)
    val piece = pieces.single()
    val rows = piece.rows
    if (rows.first < rows.last) {
        val middle = rows.first + (rows.last - rows.first) / 2
        return listOf(piece.copy(rows = rows.first..middle), piece.copy(rows = middle + 1..rows.last))
            .filterNot { it.blank }
            .map(::listOf)
    }
    val chars = minOf(piece.lines.single().length, piece.rowChars)
    if (chars <= MIN_ROW_CHARS) return null
    return listOf(listOf(piece.copy(rowChars = maxOf(MIN_ROW_CHARS, chars / 2))))
}

/** What a run found so far. Finished work is added at once, even while a progress callback is running. */
private class ScanState(
    val plan: SafetyScanPlan,
    private val onProgress: suspend (SafetyScanProgress) -> Unit,
) {
    private val coverage = plan.scope.mapValuesTo(linkedMapOf()) { (_, evidence) -> RowCoverage(evidence.rows) }

    /** Built once per change of a file: every progress step lists all files. */
    private val shownCoverage = hashMapOf<String, SafetyCoverage>()
    private val reads = sortedMapOf<Pair<String, SafetyReadKind>, RowCoverage>(compareBy({ it.first }, { it.second }))
    private var findings = emptyList<SafetyFinding>()
    private val problems = plan.problems.toMutableList()
    private var stopped = false
    private var succeeded = false
    private var done = 0
    private val reporting = Mutex()

    @Synchronized fun batchDone() {
        done++
    }

    @Synchronized fun finished(
        pieces: List<SafetyPiece>,
        turn: Turn,
    ) {
        succeeded = true
        val paths = pieces.map { it.path }.distinct()
        for (path in paths) {
            turn.given.swept[path]?.let { coverage.getValue(path).add(it) }
            shownCoverage -= path
        }
        for ((key, _, read) in turn.given.reads) {
            val kind = key.readKind()
            reads.getOrPut(key.path to kind) { RowCoverage(emptyList()) }.add(read)
        }
        for (piece in pieces) {
            for (row in piece.cutRows) {
                val length = piece.evidence.rows[row - 1].length
                problems += SafetyProblem("Only the first ${piece.rowChars} of $length characters were sent", piece.path, row..row)
            }
        }
        findings = mergeFindings(findings + turn.claims.mapNotNull { it.finding })
        problems += turn.claims.mapNotNull { it.problem }.map { if (it.path == null) it.copy(requestFiles = paths) else it }
    }

    @Synchronized fun failed(
        pieces: List<SafetyPiece>,
        reason: String,
    ) {
        for (piece in pieces) problems += SafetyProblem("Not scanned: $reason", piece.path, piece.rows)
    }

    /** Whether the other requests would fail like [error]: the server, the key or the model is wrong, not the request. */
    @Synchronized fun failsEveryRequest(error: Exception): Boolean =
        when (error) {
            is ConnectException -> true
            is LlmApiException ->
                // Some providers also answer 403 or 404 for one message, which proves nothing once another one got through.
                error.statusCode in setOf(401, 402, 407) || (!succeeded && error.statusCode in setOf(403, 404))
            else -> false
        }

    /** Requests running at the same time fail alike, so only the first reason is kept. */
    fun stop(reason: String): Nothing {
        synchronized(this) {
            if (!stopped) problems += SafetyProblem(reason)
            stopped = true
        }
        throw ScanStopped()
    }

    @Synchronized fun result(cancelled: Boolean): SafetyScanResult =
        SafetyScanResult(
            SafetyRun(
                SafetySource.LLM,
                findings = findings,
                coverage = coverage.map { (path, rows) -> shownCoverage.getOrPut(path) { rows.coverage(path) } },
                problems = problems.toList(),
                cancelled = cancelled,
            ),
            reads.map { (key, rows) -> SafetyContextRead(key.first, key.second, rows.sent(), rows.partial()) },
        )

    @Synchronized private fun progress() = SafetyScanProgress(result(cancelled = false), done, plan.batches.size)

    suspend fun report() = reporting.withLock { onProgress(progress()) }
}

/**
 * How much of each row of a text a model was given. Rows are measured by their characters, and a blank row has none that
 * matter: it counts as sent between sent rows, only so that ranges read well, and never as missing.
 */
internal class RowCoverage(
    rows: List<String>,
) {
    var size = 0
        private set
    private val blank = BitSet()
    private val full = BitSet()
    private val cut = BitSet()

    init {
        grow(rows.size) { rows[it - 1].isBlank() }
    }

    private fun grow(
        count: Int,
        isBlank: (Int) -> Boolean,
    ) {
        for (row in size + 1..count) blank[row] = isBlank(row)
        size = maxOf(size, count)
    }

    fun add(
        document: TraceDocument,
        ranges: List<IntRange>,
    ) = apply {
        for (range in traceLineRanges(document, ranges)) {
            (if (range.partial) cut else full).set(range.lines.first, range.lines.last + 1)
        }
        cut.andNot(full)
    }

    fun add(other: RowCoverage) {
        grow(other.size) { other.blank[it] }
        full.or(other.full)
        cut.or(other.cut)
        cut.andNot(full)
    }

    /** Whether all of [rows] were sent complete; null when none of them was sent at all, or they are all blank. */
    fun citation(rows: IntRange): Boolean? {
        val solid = rows.filterNot { blank[it] }
        if (solid.none { full[it] || cut[it] }) return null
        return solid.all { full[it] }
    }

    fun sent(): List<IntRange> {
        val shown = full.clone() as BitSet
        var row = 1
        while (row <= size) {
            if (!blank[row]) {
                row++
                continue
            }
            var end = row
            while (end < size && blank[end + 1]) end++
            val before = if (row > 1) full[row - 1] else null
            val after = if (end < size) full[end + 1] else null
            if ((before ?: after) == true && (after ?: before) == true) shown.set(row, end + 1)
            row = end + 1
        }
        return shown.ranges()
    }

    fun partial(): List<IntRange> = cut.ranges()

    fun coverage(path: String): SafetyCoverage {
        val missing = BitSet().apply { set(1, size + 1) }
        listOf(blank, full, cut).forEach(missing::andNot)
        return SafetyCoverage(path, size, sent(), partial(), missing.ranges())
    }
}

/** One text a tool showed parts of. */
internal data class ReadText(
    val key: TraceKey,
    val document: TraceDocument,
    val rows: RowCoverage,
)

/** What one conversation gave the model: rows the scan sent, by path, and [reads] through tools, never mixed. */
internal class GivenText(
    val swept: Map<String, RowCoverage>,
    val reads: List<ReadText>,
) {
    /** The rows of [evidence] the model had from either. A project file counts where it still equals the reviewed source. */
    fun evidence(evidence: SafetyEvidence): RowCoverage {
        val path = evidence.file.path
        val result = RowCoverage(evidence.rows)
        swept[path]?.let(result::add)
        for ((key, document, rows) in reads) {
            when {
                key.path != path -> continue
                key.kind == evidence.traceKind -> result.add(rows)
                !evidence.isPatch && key.kind.startsWith(PROJECT) && sourceLines(document.text) == evidence.rows -> result.add(rows)
            }
        }
        return result
    }

    /** Whole-file texts of [path] whose lines a finding in a diff may cite. */
    fun wholeFiles(path: String): List<Pair<TraceDocument, RowCoverage>> =
        reads.filter { it.key.path == path && (it.key.kind == "After" || it.key.kind.startsWith(PROJECT)) }.map { it.document to it.rows }
}

private const val PROJECT = "Project"

private val SafetyEvidence.traceKind: String get() = if (isPatch) "Diff" else "Source"

private fun TraceKey.readKind(): SafetyReadKind =
    when (kind) {
        "Diff" -> SafetyReadKind.PATCH
        "Before" -> SafetyReadKind.BEFORE
        "Source", "After" -> SafetyReadKind.REVIEWED
        else -> SafetyReadKind.PROJECT
    }

/**
 * Records what one conversation gives the model. Two traces see the same requests: [sweep] only the messages the scan wrote,
 * and [context] only tool results, so that a file read through a tool can never fill a gap in the coverage.
 */
internal class TurnTrace(
    pieces: List<SafetyEvidence>,
    private val scope: Map<String, SafetyEvidence>,
) {
    private val evidence = pieces.distinct()
    private val sweep = FileTrace("")
    val context = FileTrace("")
    private val registered = hashSetOf<String>()

    init {
        sweep.register(evidence.map(::reviewedText))
    }

    /** Whether the model accepted a request of this conversation. */
    val accepted: Boolean get() = sweep.snapshot().requests.any { it.state == ACCEPTED }

    suspend fun complete(
        request: CompletionRequest,
        complete: CompletionFn,
    ): Completion {
        val (results, written) = request.messages.partition { it.role == LlmRole.TOOL }
        return sweep.complete(request.copy(messages = written)) {
            context.complete(request.copy(messages = results)) { complete(request) }
        }
    }

    /** Lets [context] recognise snapshot text of reviewed files. Only those a result names, since hashing every file is slow. */
    fun toolCalled(event: ToolCallEvent) {
        if (event.failed) return
        val named = scope.filterKeys { it !in registered && it in event.result }
        registered += named.keys
        context.register(named.values.map { reviewedText(it, sides = true) })
    }

    fun given(): GivenText {
        // The last accepted request is the one that was answered; a row must be in that one to count.
        val sent = sweep.snapshot()
        val last = sent.requests.lastOrNull { it.state == ACCEPTED }
        val answered = last?.evidence.orEmpty()
        val swept =
            evidence.associate { item ->
                val key = TraceKey(item.file.path, item.traceKind)
                item.file.path to RowCoverage(item.rows).add(sent.documents.getValue(key), answered[key].orEmpty())
            }
        // Tool results may be dropped again before the answer, but the model had them when it chose what to do next.
        val read = context.snapshot()
        val reads = linkedMapOf<TraceKey, MutableList<IntRange>>()
        for (request in read.requests) {
            if (request.state != ACCEPTED) continue
            for ((key, ranges) in request.evidence) reads.getOrPut(key) { mutableListOf() } += ranges
        }
        return GivenText(
            swept,
            reads.map { (key, ranges) ->
                val document = read.documents.getValue(key)
                ReadText(key, document, RowCoverage(sourceLines(document.text)).add(document, ranges))
            },
        )
    }

    private fun reviewedText(evidence: SafetyEvidence): TraceFile = reviewedText(evidence, sides = false)

    private fun reviewedText(
        evidence: SafetyEvidence,
        sides: Boolean,
    ): TraceFile {
        val path = evidence.file.path
        val file = evidence.file as? PatchSource ?: return TraceFile(path, source = evidence.text)
        if (!sides) return TraceFile(path, patch = evidence.text)
        return try {
            TraceFile(path, patch = evidence.text, before = file.before, after = file.after)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
            // The sides are read on demand and may have changed since; the patch is held.
            TraceFile(path, patch = evidence.text)
        }
    }

    private companion object {
        const val ACCEPTED = "Accepted"
    }
}
