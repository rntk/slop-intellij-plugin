package dev.insight.chat

import com.intellij.openapi.project.Project
import dev.insight.agent.TraceDocument
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.capturedSourcePick

/**
 * Whether the Context picker can work from [document]: it holds a whole file as it was read. Diff pieces, before/after
 * excerpts and files that could not be read hold no complete text to scope.
 */
internal fun traceDocumentHasContext(document: TraceDocument): Boolean =
    document.text.isNotEmpty() && (document.key.kind == "Source" || document.key.kind.startsWith("Project"))

/** The picker's scopes for the file [document] holds, around [lines] (1-based, null for the whole file) when given; null when it has none. */
internal fun traceContextPick(
    project: Project,
    document: TraceDocument,
    lines: IntRange?,
): ContextPick? {
    if (!traceDocumentHasContext(document)) return null
    val range = lines?.takeIf { !it.isEmpty() && it.first >= 1 && it.last <= document.starts.size }
    return capturedSourcePick(
        project,
        ContextOrigin.OTHER,
        document.key.path,
        document.key.path,
        document.text,
        range?.first,
        selection = range?.takeIf { it.last > it.first },
    )
}
