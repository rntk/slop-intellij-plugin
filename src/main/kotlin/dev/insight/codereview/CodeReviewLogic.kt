package dev.insight.codereview

import dev.insight.agent.SourceSide
import dev.insight.model.CodeFile
import dev.insight.model.CodeScope
import dev.insight.model.CodeSnapshot
import dev.insight.prompts.Prompts
import dev.insight.review.ChatFocus
import dev.insight.review.ReviewSourceRange
import dev.insight.review.ReviewTopics
import dev.insight.review.chatFocusPrompt

/** The pinned focus for a turn on [snapshot], numbered like read_code; empty without a focus. */
internal fun codeFocusPrompt(
    snapshot: CodeSnapshot,
    focus: ChatFocus?,
    prompts: Prompts,
): String {
    focus ?: return ""
    return "\n\n" +
        chatFocusPrompt(focus, "code", READ_CODE_TOOL, prompts) { path, lines ->
            snapshot.byPath[path]?.let { file -> numberedLines(file, lines ?: 1..file.lineCount) }
        }
}

/** Describes the captured review scope in a model prompt. */
internal fun codePromptScope(scope: CodeScope): String {
    if (scope.filePaths != null) return scope.label?.let { "the files in $it" } ?: "the selected files"
    return if (scope.entry) {
        "the entry file ${scope.path} and the project files it depends on (imports, calls and references, " +
            "transitively)"
    } else {
        scope.path.ifEmpty { "the project root" }
    }
}

/** One request per file that a /topics run classifies: the missing files, or every file when the topics are complete. */
internal fun estimateTopicRequests(topics: ReviewTopics): Int =
    if (topics.complete) topics.files.size else topics.files.count { it.path !in topics.labels }

/**
 * The lines a source block shows for [lines] (a part) or a whole file: from its first line, at most [CODE_SOURCE_LINES]
 * lines and [CODE_SOURCE_CHARS] characters. Null when the file is empty or its first line alone is too long.
 */
internal fun sourceBlockRange(
    file: CodeFile,
    lines: IntRange?,
): ReviewSourceRange? {
    if (file.lineCount == 0) return null
    val start = (lines?.first ?: 1).coerceIn(1, file.lineCount)
    var end = minOf(lines?.last ?: file.lineCount, start + CODE_SOURCE_LINES - 1, file.lineCount).coerceAtLeast(start)
    if (file.lines(start..start).length > CODE_SOURCE_CHARS) return null
    if (file.lines(start..end).length > CODE_SOURCE_CHARS) {
        // The longest prefix that fits: the first line fits, the full range does not.
        var low = start
        var high = end
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (file.lines(start..middle).length <= CODE_SOURCE_CHARS) low = middle else high = middle - 1
        }
        end = low
    }
    return ReviewSourceRange(file.path, start, end, SourceSide.CURRENT)
}

/** The 1-based [range] of [file], each line prefixed with its number so the model can cite path:line. */
internal fun numberedLines(
    file: CodeFile,
    range: IntRange,
): String {
    if (file.lineCount == 0) return ""
    val first = range.first.coerceIn(1, file.lineCount)
    return file
        .lines(first..range.last.coerceIn(first, file.lineCount))
        .lineSequence()
        .withIndex()
        .joinToString("\n") { (i, line) -> "${first + i}: $line" }
}
