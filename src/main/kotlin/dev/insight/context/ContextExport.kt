package dev.insight.context

import dev.insight.agent.SourceSide

/** The most characters a copied or saved context holds; parts past it are left out with a note. */
internal const val MAX_EXPORT_CHARS = 1_000_000

/** The most files a multi-file context expands into when exported. */
internal const val MAX_EXPORT_FILES = 500

/**
 * A picked [context] ready to copy or save as text: its full content as [parts], one per file for a multi-file scope, the
 * [summaries] to put before them, and [notes] on what was left out.
 */
internal data class ContextExport(
    val context: CodeContext,
    val parts: List<CodeContext>,
    val summaries: List<CodeContext> = emptyList(),
    val notes: List<String> = emptyList(),
)

/** Whether [text] was cut by [capContext] or a review files preview, so the export must read the full content again. */
internal fun isCappedText(text: String): Boolean =
    Regex("""… \(truncated: \d+ more lines\)\n$""").containsMatchIn(text) || text.endsWith("… (preview truncated)\n")

/**
 * The summary scopes among [candidates] that describe [context]: those of the same file or directory, or for a multi-file
 * scope, of exactly its files. A summary is not given summaries of its own.
 */
internal fun relatedSummaries(
    context: CodeContext,
    candidates: List<CodeContext>,
): List<CodeContext> {
    if (context.kind == ContextScopeKind.SUMMARY) return emptyList()
    return candidates.filter { candidate ->
        candidate.kind == ContextScopeKind.SUMMARY &&
            when {
                context.path != null -> candidate.path == context.path
                else -> candidate.path == null && candidate.files.isNotEmpty() && candidate.files.toSet() == context.files.toSet()
            }
    }
}

/**
 * The export as Markdown: a single part without summaries is just its [toMarkdown] block; otherwise a title names the
 * context, then come the summaries, the parts, and the notes. Text past [limit] is left out and noted.
 */
internal fun ContextExport.toMarkdown(limit: Int = MAX_EXPORT_CHARS): String {
    val blocks = summaries + parts
    if (blocks.size == 1 && notes.isEmpty()) {
        val only = blocks.single()
        return if (only.text.length <= limit) only.toMarkdown() else only.copy(text = capContext(only.text, limit)).toMarkdown()
    }
    val omitted = mutableListOf<String>()
    val body =
        buildString {
            append("# ").append(context.label)
            val location = context.location()
            if (location.isNotEmpty()) append(" `").append(location).append('`')
            append('\n')
            for ((index, block) in blocks.withIndex()) {
                val markdown = block.toMarkdown()
                if (length + markdown.length + 1 > limit) {
                    val rest = blocks.size - index
                    omitted += "$rest more ${if (rest == 1) "part" else "parts"} left out: the export is limited to $limit characters."
                    break
                }
                append('\n').append(markdown)
            }
        }
    val allNotes = notes + omitted
    if (allNotes.isEmpty()) return body
    return body + allNotes.joinToString("\n", prefix = "\n", postfix = "\n") { "> Note: $it" }
}

/**
 * The places the export covers, one per line, for a reader or agent that opens the files itself: `path:10-20` for line
 * scopes, each file of a multi-file scope (with the lines a link names), else the paths of the exported parts. Lines on
 * the removed side of a diff are marked `(removed)`.
 */
internal fun ContextExport.toReferences(linked: List<LinkedFile> = emptyList()): String {
    val linkedLines = linked.associate { it.path to it.lines }

    fun ref(
        path: String,
        lines: IntRange?,
    ) = when {
        lines == null -> path
        lines.first == lines.last -> "$path:${lines.first}"
        else -> "$path:${lines.first}-${lines.last}"
    }
    val removed = if (context.side == SourceSide.BEFORE && !context.isPatch) " (removed)" else ""
    val refs =
        when {
            context.path != null && context.kind != ContextScopeKind.DIRECTORY -> listOf(context.location() + removed)
            context.files.isNotEmpty() -> context.files.map { ref(it, linkedLines[it]) + removed }
            parts.any { it !== context && it.path != null } -> parts.mapNotNull { it.path }
            context.kind == ContextScopeKind.DIRECTORY -> listOf(context.location())
            else -> emptyList()
        }
    return refs.distinct().joinToString("\n")
}

/** Whether [context] names any place [toReferences] can list. */
internal fun hasReferences(context: CodeContext): Boolean = context.path != null || context.files.isNotEmpty()

/** A file name for saving [context]: its label in lower case, with runs of other characters as dashes. */
internal fun suggestedContextFileName(context: CodeContext): String {
    val slug =
        context.label
            .lowercase()
            .replace(Regex("[^a-z0-9._]+"), "-")
            .trim('-', '.')
            .take(80)
            .ifEmpty { "context" }
    return "$slug.md"
}

/** Lines [range] (1-based, inclusive) of [text], clamped to it. */
internal fun sliceLines(
    text: String,
    range: IntRange,
): String {
    val lines = text.replace("\r\n", "\n").removeSuffix("\n").split('\n')
    val from = (range.first - 1).coerceIn(0, lines.size)
    val to = range.last.coerceIn(from, lines.size)
    return lines.subList(from, to).joinToString("\n")
}
