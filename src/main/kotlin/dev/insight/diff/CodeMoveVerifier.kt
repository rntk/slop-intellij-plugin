package dev.insight.diff

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionApiException
import dev.insight.decisions.DecisionBackend
import dev.insight.decisions.DecisionContextLimitException
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionJson
import dev.insight.decisions.DecisionLimits
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.isTooLarge
import dev.insight.model.ReviewFile
import dev.insight.review.numberedCode
import java.io.IOException

/** The Decisions API's judgment of one moved block: the probability that it is the same code relocated. */
internal data class MoveVerdict(
    val moved: Double,
    val confidence: Double?,
) {
    val likely: Boolean get() = moved >= LIKELY
}

/** Where a check of one move stands; verdicts are by block, and blocks without an answer are missing from them. */
internal sealed interface MoveCheck {
    data object Checking : MoveCheck

    data class Done(
        val verdicts: Map<MovedBlock, MoveVerdict>,
        val blocks: Int,
        val oversized: List<MovedBlock> = emptyList(),
    ) : MoveCheck

    data class Failed(
        val message: String,
    ) : MoveCheck
}

/**
 * Asks the Decisions API whether the blocks [codeMoves] matched textually are really code relocated from one file to another,
 * rather than different code that shares boilerplate. Each block is shown with a few lines of context on both sides, so a
 * deleted piece of code and an unrelated, similar piece written elsewhere can be told apart.
 */
internal class CodeMoveVerifier(
    private val decide: DecisionFn,
    private val limits: DecisionLimits,
    private val batchSize: Int = 10,
) {
    suspend fun verify(
        source: ReviewFile,
        target: ReviewFile,
        blocks: List<MovedBlock>,
    ): MoveCheck.Done {
        require(batchSize in 1..1000)
        val verdicts = LinkedHashMap<MovedBlock, MoveVerdict>()
        val oversized = mutableListOf<MovedBlock>()
        val state = state(source, target)

        fun request(batch: List<Pair<MovedBlock, DecisionQuestion>>) =
            DecisionRequest(state, batch.withIndex().associate { (index, asked) -> "block_${index + 1}" to asked.second })

        /** Asks about [batch], in halves when it turns out to be too large after all: token counts are only estimated here. */
        suspend fun ask(batch: List<Pair<MovedBlock, DecisionQuestion>>) {
            val response =
                try {
                    decide(request(batch))
                } catch (e: IOException) {
                    if (e !is DecisionContextLimitException && (e as? DecisionApiException)?.isTooLarge != true) throw e
                    null
                }
            if (response != null) {
                batch.forEachIndexed { index, (block, _) ->
                    (response.answers["block_${index + 1}"] as? DecisionAnswer.Noul)?.let {
                        verdicts[block] = MoveVerdict(it.noul.coerceIn(0.0, 1.0), it.confidence)
                    }
                }
            } else if (batch.size == 1) {
                oversized += batch.single().first
            } else {
                val middle = batch.size / 2
                ask(batch.subList(0, middle))
                ask(batch.subList(middle, batch.size))
            }
        }

        var batch = emptyList<Pair<MovedBlock, DecisionQuestion>>()
        for (block in blocks) {
            val asked = block to question(source, target, block)
            if (estimatedTokens(request(listOf(asked))) > minOf(limits.questionTokens, limits.requestTokens)) {
                oversized += block
                continue
            }
            if (batch.size == batchSize || (batch.isNotEmpty() && estimatedTokens(request(batch + asked)) > limits.requestTokens)) {
                ask(batch)
                batch = emptyList()
            }
            batch = batch + asked
        }
        if (batch.isNotEmpty()) ask(batch)
        return MoveCheck.Done(verdicts, blocks.size, oversized)
    }

    internal companion object {
        // Numbered code full of punctuation takes more tokens than prose, so this is below the usual four bytes a token.
        private const val BYTES_PER_TOKEN = 2
        private const val CONTEXT = 3

        private val CRITERIA =
            mapOf(
                true to
                    JsonPrimitive(
                        "The added code is the removed code relocated: the same logic and purpose, possibly reindented, with " +
                            "renamed identifiers or small edits.",
                    ),
                false to
                    JsonPrimitive(
                        "The two are different code that only share boilerplate, common calls or builder syntax: the removed " +
                            "code was deleted or rewritten in place, and the added code was written for another purpose.",
                    ),
            )

        /** A cautious estimate from the larger Google encoding, whichever backend is asked. */
        private fun estimatedTokens(request: DecisionRequest): Int =
            DecisionJson.encode(request, DecisionBackend.GEMINI_DECISION_2.googleModel).toByteArray().size / BYTES_PER_TOKEN

        fun state(
            source: ReviewFile,
            target: ReviewFile,
        ): JsonObject =
            JsonObject().apply {
                addProperty(
                    "about",
                    "A textual matcher paired lines removed from `from` with lines added to `to` in one code change, and " +
                        "reports them as code moved between the files. It tolerates small edits, so it also pairs unrelated code " +
                        "that looks alike. Each question shows one matched block from both sides, with a few lines of " +
                        "context around it and the matched lines marked with `>`.",
                )
                addProperty("from", source.path)
                addProperty("to", target.path)
            }

        fun question(
            source: ReviewFile,
            target: ReviewFile,
            block: MovedBlock,
        ): DecisionQuestion.Noul =
            DecisionQuestion.Noul(
                JsonObject().apply {
                    addProperty("question", "Is the added code the removed code, moved from `from` to `to`?")
                    add("removed", side(source.path, source.before, block.fromLines, block.fromMatches))
                    add("added", side(target.path, target.after, block.toLines, block.toMatches))
                },
                CRITERIA,
            )

        private fun side(
            path: String,
            text: String?,
            lines: IntRange,
            matches: Set<Int>,
        ) = JsonObject().apply {
            addProperty("file", path)
            addProperty("lines", "${lines.first}–${lines.last}")
            addProperty("code", text?.let { moveSnippet(it, matches, CONTEXT) } ?: "(not available)")
        }

        /** The [matches] lines of [text] with [context] lines around them, numbered and marked with `>`. */
        private fun moveSnippet(
            text: String,
            matches: Set<Int>,
            context: Int,
        ): String {
            val all = text.lines()
            val windows = mutableListOf<IntRange>()
            for (line in matches.sorted()) {
                val first = maxOf(1, line - context)
                val last = minOf(all.size, line + context)
                if (first > last) continue
                val previous = windows.lastOrNull()
                if (previous != null && first <= previous.last + 1) {
                    windows[windows.lastIndex] = previous.first..last
                } else {
                    windows += first..last
                }
            }
            return windows.joinToString("\n…\n") { window ->
                val marked = window.joinToString("\n") { (if (it in matches) "> " else "  ") + all[it - 1] }
                // Let the request budget reject oversized evidence instead of silently truncating the match.
                numberedCode(marked, window.first, maxChars = Int.MAX_VALUE)
            }
        }
    }
}

/** A move's verdict in a few words, e.g. "Likely moved · 87%", or for several blocks how many of them look moved. */
internal fun moveCheckSummary(check: MoveCheck.Done): String {
    val verdicts = check.verdicts.values
    if (check.oversized.isNotEmpty() && check.oversized.size == check.blocks) return "Too large to verify"
    val missing = check.blocks - verdicts.size - check.oversized.size
    val text =
        when {
            verdicts.isEmpty() -> "No answer"
            check.blocks == 1 -> verdictText(verdicts.single())
            else -> "${verdicts.count { it.likely }} of ${check.blocks} blocks likely moved"
        }
    return buildString {
        append(text)
        if (missing > 0 && verdicts.isNotEmpty()) append(" · $missing unanswered")
        if (check.oversized.isNotEmpty()) append(" · ${check.oversized.size} too large")
    }
}

/** One block's verdict in a few words, e.g. "Likely moved · 87%", "Too large to verify", or "No answer". */
internal fun moveBlockSummary(
    check: MoveCheck.Done,
    block: MovedBlock,
): String =
    when {
        block in check.verdicts -> verdictText(check.verdicts.getValue(block))
        block in check.oversized -> "Too large to verify"
        else -> "No answer"
    }

internal fun describeMoveBlock(block: MovedBlock) =
    "${block.lines} lines · ${block.fromLines.first}–${block.fromLines.last} → ${block.toLines.first}–${block.toLines.last}"

internal fun moveCheckTooltip(check: MoveCheck.Done): String =
    buildString {
        append("<html>Decisions API verification")
        for ((block, verdict) in check.verdicts) {
            append("<br>${describeMoveBlock(block)}: ${verdictText(verdict)}")
            verdict.confidence?.let { append(", confidence ${(it * 100).toInt()}%") }
        }
        for (block in check.oversized) {
            append("<br>${describeMoveBlock(block)}: Too large to verify")
        }
        append("</html>")
    }

internal fun verdictText(verdict: MoveVerdict): String =
    "${if (verdict.likely) "Likely moved" else "Likely not a move"} · ${percentText(verdict)}"

/** How likely the block really moved, e.g. "87%". */
internal fun percentText(verdict: MoveVerdict): String = "${(verdict.moved * 100).toInt()}%"

private const val LIKELY = 0.5

/** The checks of the moves of one [CodeMoves], kept while the move details beside the chart are rebuilt; EDT only. */
internal class MoveChecks {
    private val states = mutableMapOf<MoveSelection, MoveCheck>()
    private val listeners = mutableListOf<() -> Unit>()

    operator fun get(selection: MoveSelection): MoveCheck? = states[selection]

    operator fun set(
        selection: MoveSelection,
        check: MoveCheck?,
    ) {
        if (check == null) states.remove(selection) else states[selection] = check
        listeners.toList().forEach { it() }
    }

    fun clear() {
        states.clear()
        listeners.toList().forEach { it() }
    }

    /** Calls [listener] on every change until the returned function is called. */
    fun listen(listener: () -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }
}
