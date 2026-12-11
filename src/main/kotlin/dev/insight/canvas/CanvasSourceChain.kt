package dev.insight.canvas

import dev.insight.InsightBundle
import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextScopeKind
import dev.insight.ui.SourceChainLocation

/** Source files visited on this branch, in the order they were first reached. */
internal fun canvasWalkPaths(
    session: CanvasSession,
    cardId: String,
): List<String> =
    session
        .chain(cardId)
        .asSequence()
        .filterNot { it.isDirectoryRoot || it.kind == CardKind.ATTACHMENT }
        .map { it.filePath }
        .filter { it.isNotBlank() }
        .distinct()
        .toList()

/** All distinct source files across the entire canvas session graph, in card order. */
internal fun canvasGraphPaths(session: CanvasSession): List<String> =
    session.cards
        .asSequence()
        .filterNot { it.isDirectoryRoot || it.kind == CardKind.ATTACHMENT }
        .map { it.filePath }
        .filter { it.isNotBlank() }
        .distinct()
        .toList()

/** Context Picker scopes for the selected card's walk and the whole canvas graph, omitting single-file duplicates of [existingFilePath]. */
internal fun canvasSessionScopes(
    session: CanvasSession,
    cardId: String,
    existingFilePath: String? = null,
): List<CodeContext> {
    val walkPaths = canvasWalkPaths(session, cardId)
    val graphPaths = canvasGraphPaths(session)
    return buildList {
        if (walkPaths.isNotEmpty() && (walkPaths.size > 1 || walkPaths.singleOrNull() != existingFilePath)) {
            val title = session.card(cardId)?.title ?: session.title
            add(
                CodeContext(
                    kind = ContextScopeKind.CHANGE,
                    label = InsightBundle.message("canvas.context.walk", title),
                    path = null,
                    absolutePath = null,
                    lines = null,
                    side = SourceSide.CURRENT,
                    text = walkPaths.joinToString("\n"),
                    isPatch = false,
                    files = walkPaths,
                ),
            )
        }
        if (graphPaths.isNotEmpty() &&
            graphPaths.toSet() != walkPaths.toSet() &&
            (graphPaths.size > 1 || graphPaths.singleOrNull() != existingFilePath)
        ) {
            add(
                CodeContext(
                    kind = ContextScopeKind.CHANGE,
                    label = InsightBundle.message("canvas.context.graph", session.title),
                    path = null,
                    absolutePath = null,
                    lines = null,
                    side = SourceSide.CURRENT,
                    text = graphPaths.joinToString("\n"),
                    isPatch = false,
                    files = graphPaths,
                ),
            )
        }
    }
}

/** Root to the selected card; each card points to the source that opened the next step. */
internal fun canvasSourceChain(
    session: CanvasSession,
    cardId: String,
): List<SourceChainLocation> {
    val chain = session.chain(cardId)
    return chain.mapIndexed { index, card ->
        val next = chain.getOrNull(index + 1)
        val first = next?.anchor?.line ?: if (card.wholeFile) card.symbol?.line?.takeIf { it >= 0 } ?: card.firstLine else card.firstLine
        SourceChainLocation(
            card.filePath,
            card.title,
            first,
            if (next == null && !card.wholeFile) card.lastLine else first,
            summary = card.summary,
        )
    }
}
