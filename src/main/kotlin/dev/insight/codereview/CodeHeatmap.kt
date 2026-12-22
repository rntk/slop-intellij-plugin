package dev.insight.codereview

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.intellij.openapi.diagnostic.ControlFlowException
import dev.insight.core.describeFailure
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.IOException

/**
 * One block of a file the heatmap scores against a query: a declaration, a window of a long one, or a run of top-level
 * code between declarations. [id] is the cache identity; it follows the block's file, name, and code, not its position.
 */
internal class HeatBlock(
    val filePath: String,
    val absolutePath: String,
    val name: String,
    val kind: RadarSymbolKind?,
    val lines: IntRange,
    val id: String,
    private val codeProvider: () -> String,
) {
    constructor(
        filePath: String,
        absolutePath: String,
        name: String,
        kind: RadarSymbolKind?,
        lines: IntRange,
        code: String,
    ) : this(
        filePath = filePath,
        absolutePath = absolutePath,
        name = name,
        kind = kind,
        lines = lines,
        id = reviewFingerprint("heat", filePath, name, kind?.name.orEmpty(), code),
        codeProvider = { code },
    )

    val code: String get() = codeProvider()

    /** Unique among the shown blocks, since two blocks never share a file and a first line. */
    val key: String = "$absolutePath:${lines.first}"
}

/** A shown file: its blocks top to bottom, reading its text lazily when backed by a [CodeFile] or [dev.insight.review.ReviewSource]. */
internal class HeatFile(
    val filePath: String,
    val absolutePath: String,
    val blocks: List<HeatBlock>,
    val fingerprint: String,
    private var extractedText: String? = null,
    private val textProvider: () -> String,
) {
    constructor(
        filePath: String,
        absolutePath: String,
        text: String,
        blocks: List<HeatBlock>,
    ) : this(
        filePath = filePath,
        absolutePath = absolutePath,
        blocks = blocks,
        fingerprint = reviewFingerprint("heat-file", filePath, text),
        textProvider = { text },
    )

    val text: String get() = textProvider()

    /**
     * The text the blocks were extracted from, handed over once so that showing the file needs no read on the EDT and
     * this file does not keep it on the heap afterwards; null once taken.
     */
    fun takeExtractedText(): String? = extractedText.also { extractedText = null }

    fun blockAt(line: Int): HeatBlock? = blocks.firstOrNull { line in it.lines }
}

internal const val HEAT_MAX_BLOCK_LINES = 48
internal const val HEAT_WINDOW_LINES = 32
internal const val HEAT_MIN_GAP_LINES = 3
internal const val HEAT_MAX_CODE_CHARS = 6_000

/**
 * Splits each file of [units] into [HeatBlock]s: declarations as Deep topics extracts them, declarations longer than
 * [maxLines] cut into windows of about [window] lines, and runs of top-level code between them (with at least
 * [minGapLines] non-blank lines) as blocks of their own, so module-level statements are scored too.
 */
internal fun heatFiles(
    units: List<DeepTopicSource>,
    maxLines: Int = HEAT_MAX_BLOCK_LINES,
    window: Int = HEAT_WINDOW_LINES,
    minGapLines: Int = HEAT_MIN_GAP_LINES,
): List<HeatFile> =
    units.groupBy { it.absolutePath }.values.map { atoms ->
        val first = atoms.first()
        val sourceFile = first.sourceFile
        val text = first.fileText ?: atoms.joinToString("\n") { it.text.orEmpty() }
        val lines = text.split('\n').let { if (it.size > 1 && it.last().isEmpty()) it.dropLast(1) else it }

        fun slice(range: IntRange) =
            lines.subList((range.first - 1).coerceIn(0, lines.size), range.last.coerceIn(0, lines.size)).joinToString("\n")
        val blocks = mutableListOf<HeatBlock>()

        fun emit(
            name: String,
            kind: RadarSymbolKind?,
            range: IntRange,
        ) {
            for (part in heatWindows(range, maxLines, window)) {
                val label = if (part == range) name else "$name (lines ${part.first}-${part.last})"
                val id = reviewFingerprint("heat", first.filePath, label, kind?.name.orEmpty(), slice(part))
                val codeProvider: () -> String =
                    when (sourceFile) {
                        is CodeFile -> ({ sourceFile.lines(part) })
                        null -> ({ sliceTextLines(text, part) })
                        else -> ({ sliceTextLines(sourceFile.text.orEmpty(), part) })
                    }
                blocks += HeatBlock(first.filePath, first.absolutePath, label, kind, part, id, codeProvider)
            }
        }
        val sorted = atoms.distinctBy { it.lines.first }.sortedBy { it.lines.first }
        var next = 1

        fun gap(until: Int) {
            if (until < next) return
            val range = next..until
            if (range.count { lines.getOrNull(it - 1)?.isNotBlank() == true } >=
                minGapLines
            ) {
                emit("other code", null, trimBlank(range, lines))
            }
        }
        for (atom in sorted) {
            if (atom.lines.first < next) continue // nested inside a block already emitted
            gap(atom.lines.first - 1)
            emit(atom.qualifiedName, atom.symbolKind, atom.lines)
            next = atom.lines.last + 1
        }
        gap(lines.size)
        val fingerprint = sourceFile?.fingerprint ?: reviewFingerprint("heat-file", first.filePath, text)
        val textProvider: () -> String = if (sourceFile != null) ({ sourceFile.text.orEmpty() }) else ({ text })
        HeatFile(first.filePath, first.absolutePath, blocks, fingerprint, extractedText = text, textProvider = textProvider)
    }

/** Slices 1-based inclusive [range] from [text] without allocating a full list of lines. */
private fun sliceTextLines(
    text: String,
    range: IntRange,
): String {
    if (text.isEmpty() || range.isEmpty()) return ""
    val firstLine = range.first.coerceAtLeast(1)
    val lastLine = range.last
    if (lastLine < firstLine) return ""
    var line = 1
    var pos = 0
    var start = -1
    var end = -1
    val len = text.length
    while (pos <= len) {
        if (line == firstLine && start < 0) start = pos
        val nl = text.indexOf('\n', pos)
        if (nl < 0) {
            if (start >= 0) end = len
            break
        }
        if (line == lastLine) {
            end = nl
            break
        }
        line++
        pos = nl + 1
        if (pos == len) {
            if (start >= 0) end = len - 1
            break
        }
    }
    if (start < 0 || start > end) return ""
    return text.substring(start, end)
}

/** [range] in windows of about [window] lines once it is longer than [maxLines]; a short tail joins the window before it. */
internal fun heatWindows(
    range: IntRange,
    maxLines: Int,
    window: Int,
): List<IntRange> {
    if (range.count() <= maxLines) return listOf(range)
    val parts = mutableListOf<IntRange>()
    var start = range.first
    while (start <= range.last) {
        val end = minOf(start + window - 1, range.last)
        parts += start..end
        start = end + 1
    }
    if (parts.size > 1 && parts.last().count() < window / 2) {
        val tail = parts.removeAt(parts.lastIndex)
        parts[parts.lastIndex] = parts.last().first..tail.last
    }
    return parts
}

private fun trimBlank(
    range: IntRange,
    lines: List<String>,
): IntRange {
    var first = range.first
    var last = range.last
    while (first < last && lines.getOrNull(first - 1)?.isBlank() != false) first++
    while (last > first && lines.getOrNull(last - 1)?.isBlank() != false) last--
    return first..last
}

/** Files ordered by their best score, then in scope order; unscored files keep their place after scored ones. */
internal fun heatFileOrder(
    files: List<HeatFile>,
    scores: Map<String, Double>,
): List<HeatFile> =
    files
        .withIndex()
        .sortedWith(
            compareByDescending<IndexedValue<HeatFile>> { (_, file) -> file.blocks.maxOfOrNull { scores[it.id] ?: -1.0 } ?: -1.0 }
                .thenBy { it.index },
        ).map { it.value }

/** The blocks at or above [threshold], best first and, at equal scores, in document order. */
internal fun heatHits(
    files: List<HeatFile>,
    scores: Map<String, Double>,
    threshold: Double,
): List<HeatBlock> =
    files
        .flatMap { it.blocks }
        .withIndex()
        .filter { (_, block) -> (scores[block.id] ?: -1.0) >= threshold }
        .sortedWith(compareByDescending<IndexedValue<HeatBlock>> { scores.getValue(it.value.id) }.thenBy { it.index })
        .map { it.value }

/**
 * Scores [HeatBlock]s against a free-form query with one Noul per block, [batchSize] blocks per request and at most
 * [parallelism] requests at a time. A failed request is reported per block, never as a "no".
 */
internal class CodeHeatmapRanker(
    private val decide: DecisionFn,
    private val batchSize: Int = 10,
    private val parallelism: Int = 4,
) {
    init {
        require(batchSize > 0 && parallelism > 0)
    }

    /** Scores [blocks]; [onBatch] runs after each request, serialized, in the caller's context. */
    suspend fun rank(
        query: String,
        blocks: List<HeatBlock>,
        onBatch: suspend (RankBatchResult) -> Unit,
    ) {
        val asked = normalizeRankQuestion(query)
        require(asked.isNotEmpty()) { "Query must not be blank" }
        if (blocks.isEmpty()) return
        val permits = Semaphore(parallelism)
        val report = Mutex()
        coroutineScope {
            blocks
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
        query: String,
        batch: List<HeatBlock>,
    ): RankBatchResult =
        evaluateHeatBatch(batch, STATE, decide) { block ->
            DecisionQuestion.Noul(instructions(query, block), CRITERIA)
        }

    companion object {
        private val STATE =
            JsonObject().apply {
                addProperty(
                    "about",
                    "Blocks of source code from a project a reader is exploring. Each question shows one block: its file, the " +
                        "declaration it belongs to, and its code with line numbers. The reader typed `query` to find the parts " +
                        "of the code it is about; it may be a yes/no question or a description of what they look for.",
                )
            }

        private val CRITERIA =
            mapOf(
                true to
                    JsonPrimitive(
                        "The block's own code does what the query describes, or answers yes to it: a reader following the query " +
                            "would want to read this block.",
                    ),
                false to
                    JsonPrimitive(
                        "The block does something else; it may only name the subject in passing, such as an import, a type in a " +
                            "signature, or a word in a log message or comment.",
                    ),
            )

        internal fun instructions(
            query: String,
            block: HeatBlock,
        ) = JsonObject().apply {
            addProperty("query", query)
            addProperty("question", "Is this block one of the places in the code that `query` is about?")
            add(
                "block",
                JsonObject().apply {
                    addProperty("file", block.filePath)
                    addProperty("declaration", block.name)
                    block.kind?.let { addProperty("kind", it.unit) }
                    addProperty("code", numbered(block))
                },
            )
        }

        private fun numbered(block: HeatBlock): String = numberedCode(block.code, block.lines.first)
    }
}

/** Reads each block independently of the other blocks in the request. */
internal suspend fun evaluateHeatBatch(
    batch: List<HeatBlock>,
    state: JsonObject,
    decide: DecisionFn,
    retryContextLimit: Boolean = false,
    questionFor: (HeatBlock) -> DecisionQuestion.Noul,
): RankBatchResult {
    val failures = LinkedHashMap<String, String>()
    val questions = LinkedHashMap<String, DecisionQuestion>()
    val blockIds = LinkedHashMap<String, String>()
    batch.forEachIndexed { index, block ->
        val key = "block_${index + 1}"
        try {
            questions[key] = questionFor(block)
            blockIds[key] = block.id
        } catch (e: Exception) {
            if (e is CancellationException || e is ControlFlowException) throw e
            if (e !is IllegalStateException && e !is IOException) throw e
            failures[block.id] = describeFailure(e)
        }
    }
    if (questions.isEmpty()) return RankBatchResult(emptyMap(), failures)

    val response =
        try {
            decide(DecisionRequest(state, questions))
        } catch (e: Exception) {
            if (e is CancellationException || e is ControlFlowException) throw e
            if (retryContextLimit && questions.size > 1 && e is DecisionContextLimitException) throw e
            val problem = describeFailure(e)
            for (id in blockIds.values) failures[id] = problem
            return RankBatchResult(emptyMap(), failures)
        }
    val scores = LinkedHashMap<String, Double>()
    for ((key, id) in blockIds) {
        when (val answer = response.answers[key]) {
            is DecisionAnswer.Noul -> scores[id] = answer.noul.coerceIn(0.0, 1.0)
            else -> failures[id] = "No answer for this block"
        }
    }
    return RankBatchResult(scores, failures)
}

internal fun numberedCode(
    code: String,
    startLine: Int = 1,
    maxChars: Int = HEAT_MAX_CODE_CHARS,
): String {
    val lines = code.split('\n')
    val lastLine = startLine + (lines.size - 1).coerceAtLeast(0)
    val width = lastLine.toString().length
    val out = StringBuilder()
    for ((index, line) in lines.withIndex()) {
        val formatted = "${(startLine + index).toString().padStart(width)} | $line"
        if (out.isNotEmpty() && out.length + formatted.length + 1 > maxChars) {
            out.append("\n… (cut at line ${startLine + index})")
            break
        }
        if (out.isNotEmpty()) out.append('\n')
        out.append(formatted.take(maxChars))
    }
    return out.toString()
}
