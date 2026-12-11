package dev.insight.enrichment

import dev.insight.core.ProjectPaths
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphNode
import dev.insight.graph.SymbolKind
import java.nio.file.Path

/** A place where a flow starts. [path] is project-relative; [line] is 1-based. */
data class EntryPoint(
    val path: String,
    val line: Int,
    val symbol: String,
    val title: String,
    val description: String,
)

/** The graph symbol of [entry]: a unique match on path, declaration line and symbol across any of [projectRoots]. */
internal fun entryPointTarget(
    graph: CallGraph,
    entry: EntryPoint,
    projectRoots: Collection<String>,
): CallGraphNode? {
    val paths = ProjectPaths.resolveInRoots(entry.path, projectRoots).map(::normalizePath).toSet()
    if (paths.isEmpty() || entry.symbol.isBlank()) return null
    return graph.nodes.singleOrNull {
        it.inProject &&
            it.kind != SymbolKind.FILE &&
            it.kind != SymbolKind.DIRECTORY &&
            it.filePath?.let(::normalizePath) in paths &&
            it.location.substringAfterLast(':').toIntOrNull() == entry.line &&
            symbolName(it.name) == symbolName(entry.symbol)
    }
}

private fun normalizePath(path: String) =
    Path
        .of(path.replace('\\', '/'))
        .normalize()
        .toString()
        .replace('\\', '/')

private fun symbolName(name: String) =
    name
        .substringBefore('(')
        .trim()
        .substringAfterLast("::")
        .substringAfterLast('.')
        .substringAfterLast('#')
