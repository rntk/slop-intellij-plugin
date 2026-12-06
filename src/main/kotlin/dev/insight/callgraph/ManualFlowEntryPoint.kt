package dev.insight.callgraph

import dev.insight.entrypoints.EntryPoint
import dev.insight.entrypoints.EntryPointKind
import dev.insight.graph.CallGraphNode
import dev.insight.graph.SymbolKind
import java.nio.file.Path

/** Keep source coordinates, rather than graph ids, so the choice survives graph rebuilds. */
internal fun CallGraphNode.manualFlowEntryPoint(projectPath: String?): EntryPoint? = manualFlowEntryPoint(listOfNotNull(projectPath))

/** Keep source coordinates, rather than graph ids, matching the first containing root in [projectRoots]. */
internal fun CallGraphNode.manualFlowEntryPoint(projectRoots: Collection<String>): EntryPoint? {
    if (!inProject || kind != SymbolKind.FUNCTION || projectRoots.isEmpty() || filePath == null) return null
    val line = location.substringAfterLast(':').toIntOrNull()?.takeIf { it > 0 } ?: return null
    val file = Path.of(filePath.replace('\\', '/')).normalize()
    val base =
        projectRoots
            .asSequence()
            .filter { it.isNotBlank() }
            .map { Path.of(it.replace('\\', '/')).normalize() }
            .firstOrNull { file.startsWith(it) } ?: return null
    return EntryPoint(
        path = base.relativize(file).toString().replace('\\', '/'),
        line = line,
        symbol = name,
        kind = EntryPointKind.OTHER,
        title = listOf(container, name).filter { it.isNotBlank() }.joinToString("."),
        description = "Manually selected entrypoint",
        confidence = 1.0,
    )
}
