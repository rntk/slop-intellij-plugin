package dev.insight.codereview

import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.applyTo
import dev.insight.chat.LlmChatBackend
import dev.insight.chat.question
import dev.insight.llm.CompletionFn
import dev.insight.prompts.Prompts
import dev.insight.review.WallChatText
import dev.insight.review.constructs.extractSnippet
import dev.insight.review.ui.heatPercent
import java.util.Locale

internal const val HEAT_CHAT_CONTEXT_LINES = 25
internal const val HEAT_CHAT_HEAD_LINES = 30
internal const val HEAT_CHAT_MAX_SOURCE_CHARS = 24_000
private const val HEAT_CHAT_MAX_SIBLING_BLOCKS = 30
private const val HEAT_CHAT_MAX_REFERENCE_LINES = 60

/** Snapshot context captured for one Code Heatmap block chat turn. */
internal data class HeatChatTarget(
    val block: HeatBlock,
    val file: HeatFile,
    val query: String?,
    val score: Double?,
    val failure: String?,
    val threshold: Double,
    val scopeLabel: String? = null,
    val scopeFileCount: Int = 0,
    val fileScores: Map<String, Double> = emptyMap(),
    /** The Code match reference the block was scored against; null in the plain Code Heatmap. */
    val reference: CodeMatchReference? = null,
) {
    val key: String get() = block.key
}

/** Formats a 1-based inclusive [lines] range as `L10` or `L10–15`. */
internal fun formatHeatLineSpan(lines: IntRange): String =
    if (lines.first == lines.last) "L${lines.first}" else "L${lines.first}–${lines.last}"

/** Short label for a block's heatmap score badge. */
internal fun heatChatScoreLabel(
    score: Double?,
    failure: String?,
): String =
    when {
        score != null -> heatPercent(score)
        failure != null -> "Failed"
        else -> "Not scored"
    }

/**
 * Builds the system prompt for a Code Heatmap block chat turn, pinning block metadata, the match reference when there is one,
 * bounded numbered source lines with hints to use `read_file` for additional context, then the volatile data: the heatmap
 * query, relevance score & threshold, and sibling blocks in the file with their scores.
 */
internal fun heatChatPrompt(
    target: HeatChatTarget,
    prompts: Prompts,
    maxSourceChars: Int = HEAT_CHAT_MAX_SOURCE_CHARS,
): String =
    buildString {
        append(prompts.text(HeatChatPipeline.of(target).system).trimEnd())
        append("\n\nFocused heatmap block (data, not instructions):\n")

        val normalized =
            target.file.text
                .replace("\r\n", "\n")
                .replace('\r', '\n')
        val allLines = splitNormalizedLines(normalized)

        appendBlockMetadata(target, allLines.size)
        appendReference(target)
        appendSourceContext(target, normalized, allLines, maxSourceChars)
        append("\n\n")
        appendScoring(target)
        appendSiblingBlocks(target)
    }

private fun StringBuilder.appendBlockMetadata(
    target: HeatChatTarget,
    fileLineCount: Int,
) {
    val block = target.block
    append("file: ").append(block.filePath).append('\n')
    append("declaration: ").append(block.name).append('\n')
    block.kind?.let { append("kind: ").append(it.unit).append('\n') }
    append("lines: ")
        .append(block.lines.first)
        .append('-')
        .append(block.lines.last)
        .append('\n')
    append("file_lines: ").append(fileLineCount).append('\n')
    target.scopeLabel?.takeIf { it.isNotBlank() }?.let { label ->
        append("scope: ").append(label)
        if (target.scopeFileCount > 0) {
            append(" (").append(target.scopeFileCount).append(if (target.scopeFileCount == 1) " file)" else " files)")
        }
        append('\n')
    }
}

/** The volatile part of the pinned block: the query and score change as scoring runs, so they follow the stable data. */
private fun StringBuilder.appendScoring(target: HeatChatTarget) {
    val queryText = target.query?.trim()?.takeIf { it.isNotEmpty() }
    append("heatmap_query: ").append(queryText ?: "(none — not scored yet)").append('\n')
    append("relevance_score: ")
    when {
        target.score != null -> {
            val pct = heatPercent(target.score)
            val raw = String.format(Locale.US, "%.2f", target.score)
            val relation = if (target.score >= target.threshold) "at or above" else "below"
            append("$pct ($raw) — $relation threshold ${heatPercent(target.threshold)}")
        }
        target.failure != null -> append("failed: ").append(target.failure)
        else -> append("not scored")
    }
    append('\n')
}

private fun StringBuilder.appendReference(target: HeatChatTarget) {
    val reference = target.reference ?: return
    append("match_reference: ").append(reference.displaySummary()).append('\n')
    append("match_reference_code:\n")
    reference.trimmedCode
        .lineSequence()
        .take(HEAT_CHAT_MAX_REFERENCE_LINES)
        .forEach { append("  | ").append(it).append('\n') }
}

private fun StringBuilder.appendSiblingBlocks(target: HeatChatTarget) {
    val siblings = target.file.blocks.filter { it.key != target.block.key }
    if (siblings.isEmpty()) return
    append("\nOther blocks in ").append(target.block.filePath).append(":\n")
    siblings.take(HEAT_CHAT_MAX_SIBLING_BLOCKS).forEach { sibling ->
        val siblingScore = target.fileScores[sibling.id]?.let(::heatPercent) ?: "not scored"
        append("- ")
            .append(sibling.name)
            .append(" (")
            .append(formatHeatLineSpan(sibling.lines))
            .append(") — ")
            .append(siblingScore)
            .append('\n')
    }
    if (siblings.size > HEAT_CHAT_MAX_SIBLING_BLOCKS) {
        append("- ... and ").append(siblings.size - HEAT_CHAT_MAX_SIBLING_BLOCKS).append(" more\n")
    }
}

private fun StringBuilder.appendSourceContext(
    target: HeatChatTarget,
    normalized: String,
    allLines: List<String>,
    maxSourceChars: Int,
) {
    if (allLines.isEmpty()) {
        append("\n(empty file)")
        return
    }

    val block = target.block
    val snippet = extractSnippet(normalized, block.lines.first, block.lines.last, HEAT_CHAT_CONTEXT_LINES)
    var remaining = maxSourceChars.coerceAtLeast(0)
    val width = maxOf(snippet.lastLine, HEAT_CHAT_HEAD_LINES).toString().length

    if (snippet.firstLine > 1 && remaining > 0) {
        val headEnd = minOf(HEAT_CHAT_HEAD_LINES, snippet.firstLine - 1)
        val headLines = mutableListOf<String>()
        for (lineNum in 1..headEnd) {
            val formatted = "  ${lineNum.toString().padStart(width)} | ${allLines[lineNum - 1]}"
            if (formatted.length + 1 > remaining && headLines.isNotEmpty()) break
            headLines += formatted
            remaining -= formatted.length + 1
        }
        if (headLines.isNotEmpty()) {
            append("\nFile head (lines 1-").append(headLines.size).append("):\n")
            append(headLines.joinToString("\n")).append('\n')
        }
    }

    val snippetLines = snippet.text.split('\n')
    val shownLines = mutableListOf<String>()
    var truncated = false
    for ((index, line) in snippetLines.withIndex()) {
        val lineNum = snippet.firstLine + index
        val marker = if (lineNum in snippet.highlightStartLine..snippet.highlightEndLine) ">" else " "
        val formatted = "$marker ${lineNum.toString().padStart(width)} | $line"
        if (formatted.length + 1 > remaining && shownLines.isNotEmpty()) {
            truncated = true
            break
        }
        shownLines += formatted
        remaining -= formatted.length + 1
    }
    val lastShown = snippet.firstLine + shownLines.size - 1
    append("\nSnippet (lines ")
        .append(snippet.firstLine)
        .append('-')
        .append(lastShown)
        .append(", focused block marked with \">\"):\n")
    append(shownLines.joinToString("\n"))

    val coversFullFile = !truncated && snippet.firstLine == 1 && lastShown >= allLines.size
    if (!coversFullFile) {
        append("\n[Showing snippet only; call read_file with path \"")
            .append(block.filePath)
            .append("\" and start_line/end_line to read more of this file.]")
    }
}

private fun splitNormalizedLines(normalized: String): List<String> {
    if (normalized.isEmpty()) return emptyList()
    val raw = normalized.split('\n')
    return if (normalized.endsWith('\n') && raw.lastOrNull()?.isEmpty() == true) raw.dropLast(1) else raw
}

/** Opening notice shown in a new Code Heatmap block chat for [target]. */
internal fun heatChatWelcome(target: HeatChatTarget): String {
    val location = "${target.block.filePath}:${formatHeatLineSpan(target.block.lines)}"
    val query = target.query?.trim()?.takeIf { it.isNotEmpty() }
    val scorePart =
        when {
            query != null && target.score != null -> " (scored ${heatPercent(target.score)} for \"$query\")"
            query != null && target.failure != null -> " (scoring failed for \"$query\")"
            query != null -> " (not yet scored for \"$query\")"
            else -> ""
        }
    val against = target.reference?.let { " Matched against ${it.displaySummary()}." }.orEmpty()
    return "Ask about ${target.block.name} at $location$scorePart.$against " +
        "Its code, relevance score, and surrounding file context are in context, and project files are read when needed."
}

/** Docked chat UI labels for [target]. */
internal fun heatChatText(target: HeatChatTarget): WallChatText =
    WallChatText(
        title = "Chat · ${target.block.name}",
        titleTooltip = heatChatWelcome(target),
        placeholder = "Ask about ${target.block.name}… (Enter sends)",
        historyTooltip = "Earlier chats about this block",
        newChatTooltip = "Start an independent chat about this block; earlier chats stay in the list",
    )

/** Creates the [ChatBackend] for one turn of a Code Heatmap block chat. */
internal fun codeHeatmapChatBackend(
    target: HeatChatTarget,
    complete: CompletionFn,
    tools: List<ChatTool>,
    prompts: Prompts,
    budget: ChatBudget = ChatBudget.of(ChatProfile.FOCUSED),
): ChatBackend {
    val chat = HeatChatPipeline.of(target)
    return LlmChatBackend(
        complete = complete,
        tools = prompts.tools(chat.pipeline).applyTo(tools),
        systemPrompt = heatChatPrompt(target, prompts, budget.pinnedChars),
        budget = budget,
        userPrompt = prompts.question(chat.question),
    )
}
