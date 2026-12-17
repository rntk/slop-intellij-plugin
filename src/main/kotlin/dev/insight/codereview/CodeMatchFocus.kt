package dev.insight.codereview

import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextScopeKind
import dev.insight.review.RadarSymbolKind

/**
 * Where a Code match tab scrolls when opened from a picked context: the file at [absolutePath] or [path] (the first file
 * under [path] when [directory]), at [lines] when known. A non-null [reference] replaces the reference code.
 */
internal data class CodeMatchFocus(
    val path: String?,
    val absolutePath: String?,
    val lines: IntRange? = null,
    val directory: Boolean = false,
    val reference: CodeMatchReference? = null,
)

/** The scroll target and, for a symbol, line, selection, or hunk, the reference code of a picked [context]. */
internal fun codeMatchFocus(context: CodeContext): CodeMatchFocus? {
    val path = context.path ?: context.files.firstOrNull() ?: return null
    val directory = context.kind == ContextScopeKind.DIRECTORY
    // Lines on the before side don't exist in the current file, so they only pick the file.
    val lines = context.lines.takeIf { context.side != SourceSide.BEFORE }
    return CodeMatchFocus(
        path = path,
        absolutePath = context.absolutePath?.takeIf { context.path != null && !directory },
        lines = lines,
        directory = directory,
        reference = codeMatchReference(context, lines),
    )
}

private val REFERENCE_SCOPES =
    setOf(ContextScopeKind.SYMBOL, ContextScopeKind.LINE, ContextScopeKind.SELECTION, ContextScopeKind.HUNK)

private fun codeMatchReference(
    context: CodeContext,
    lines: IntRange?,
): CodeMatchReference? {
    if (context.kind !in REFERENCE_SCOPES) return null
    val code = if (context.isPatch) patchSideCode(context.text, context.side) else context.text
    if (code.isBlank()) return null
    val symbol = context.symbol
    return CodeMatchReference(
        code = code,
        label = symbol?.let { it.qualifiedName ?: it.name } ?: context.label,
        filePath = context.path,
        kind = symbol?.let { s -> RadarSymbolKind.entries.firstOrNull { it.name.equals(s.kind, ignoreCase = true) || it.unit == s.kind } },
        lines = lines,
    )
}

/** The code of one side of unified patch [text]: context lines plus the added lines, or the removed ones for [SourceSide.BEFORE]. */
internal fun patchSideCode(
    text: String,
    side: SourceSide,
): String {
    val changed = if (side == SourceSide.BEFORE) '-' else '+'
    return text
        .lineSequence()
        .filterNot { it.startsWith("@@") || it.startsWith("+++ ") || it.startsWith("--- ") || it.startsWith("diff ") }
        .filter { it.isEmpty() || it[0] == ' ' || it[0] == changed }
        .joinToString("\n") { it.drop(1) }
        .trimEnd('\n')
}

/** The shown file [focus] scrolls to, or null when its file is outside the scope. */
internal fun codeMatchFocusFile(
    files: List<HeatFile>,
    focus: CodeMatchFocus,
): HeatFile? {
    focus.absolutePath?.let { absolute -> files.firstOrNull { it.absolutePath == absolute }?.let { return it } }
    val path = focus.path ?: return null
    if (focus.directory) {
        val prefix = if (path.isEmpty()) "" else "$path/"
        return files.firstOrNull { it.filePath.startsWith(prefix) }
    }
    return files.firstOrNull { it.filePath == path }
}
