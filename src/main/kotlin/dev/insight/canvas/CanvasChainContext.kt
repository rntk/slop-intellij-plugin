package dev.insight.canvas

/**
 * Characters of source a card's chat context holds: the [current] card gets most, each ancestor a little, and all of
 * them together at most [total]. Cut text ends with a marker naming where read_file continues.
 */
data class CanvasContextBudget(
    val current: Int = 12_000,
    val ancestor: Int = 1_500,
    val total: Int = 24_000,
)

/** The handle tools use for the card the chat belongs to. */
const val CANVAS_CURRENT = "current"

/**
 * The chat context of [cardId] in [session]: its chain from the root file down to the card, or for the root card the
 * root file's own chat context. [root] is the root file's shown source, quoted where the first card was opened from it.
 */
fun canvasChainContext(
    session: CanvasSession,
    cardId: String,
    root: CanvasSource? = null,
    budget: CanvasContextBudget = CanvasContextBudget(),
): String {
    if (cardId == session.root.id) {
        val opened = session.children(cardId)
        return canvasRootContext(
            session.rootPath,
            root,
            budget,
            opened,
            elsewhere = session.cards.size - 1 - opened.size,
            rootKind = session.rootKind,
        ) + canvasAttachmentContext(session, cardId)
    }
    val chain = session.chain(cardId)
    val onChain = chain.map { it.id }.toSet()
    val opened = session.children(cardId)
    // The root heads every chain and is named on its own, without repeating its source.
    return canvasChainContext(
        session.rootPath,
        chain.filter { it.kind != CardKind.ROOT },
        budget,
        root,
        opened = opened,
        elsewhere = session.cards.count { it.id !in onChain && it.parentId != cardId },
        rootKind = session.rootKind,
    ) + canvasAttachmentContext(session, cardId)
}

/**
 * What a card's chat knows of the canvas, and nothing more: the root file, then each card of [chain] (below the root,
 * ending with the card the chat belongs to) with its id, kind, name, place, the line it was opened from, its summary
 * and numbered source. The current card's source is kept first; ancestors nearest the current card are kept before
 * those nearer the root. [opened] are the cards opened from the current card; [elsewhere] counts the cards on other
 * chains, which are left out so unrelated exploration does not crowd the context.
 */
fun canvasChainContext(
    rootPath: String,
    chain: List<CanvasCard>,
    budget: CanvasContextBudget = CanvasContextBudget(),
    root: CanvasSource? = null,
    opened: List<CanvasCard> = emptyList(),
    elsewhere: Int = 0,
    rootKind: String = "file",
): String {
    var left = budget.total
    val sources = arrayOfNulls<String>(chain.size)
    for (index in chain.indices.reversed()) {
        val card = chain[index]
        val limit = minOf(if (index == chain.lastIndex) budget.current else budget.ancestor, left)
        sources[index] = numberedSource(card, limit).also { left -= it.length }
    }
    return buildString {
        append("Root $rootKind: $rootPath (card \"$CANVAS_ROOT\"; its source is not repeated here)\n")
        if (rootKind == "directory") {
            append("Chain of cards leading to the current card.\n")
        } else {
            append("Chain from the root file down to the current card; each card was opened from the source of the one above it.\n")
        }
        chain.forEachIndexed { index, card ->
            append("\n")
            append(if (index == chain.lastIndex) "Current card" else "Step ${index + 1}")
            append(" [card ${card.id}]: ${describe(card)}\n")
            val parent = chain.getOrNull(index - 1)
            val from = if (parent == null) "the root $rootKind" else "card ${parent.id}"
            val quoted =
                if (parent == null) {
                    root?.let { shownLine(it.text, it.firstLine, card.anchor.line) }
                } else {
                    shownLine(parent.text, parent.firstLine, card.anchor.line)
                }
            if (card.isDirectorySeed) {
                append("Starting file in the directory.\n")
            } else {
                append("Opened from: $from, line ${card.anchor.line + 1}${quoted?.let { ": `$it`" }.orEmpty()}\n")
            }
            card.usages?.let { usages ->
                append("Usages of ${usages.targetName} in this file: ")
                append(usages.sites.joinToString(", ") { "line ${it.line + 1} (${if (it.call) "call" else "use"} in ${it.owner})" })
                append("\n")
            }
            card.summary?.let { append("Summary (model-written): ${it.trim()}\n") }
            append(sources[index])
        }
        if (opened.isNotEmpty()) {
            append("\nCards opened from the current card: ")
            append(opened.joinToString("; ") { "${it.title} [card ${it.id}] from line ${it.anchor.line + 1}" })
            append("\n")
        }
        if (elsewhere > 0) {
            append("\n${if (elsewhere == 1) "1 other card is" else "$elsewhere other cards are"} open on other chains of ")
            append("the canvas and left out here; canvas_overview lists them.\n")
        }
    }.trimEnd()
}

/**
 * What the root file's chat knows of the canvas: the file's numbered [root] source within the current card's budget,
 * the cards [opened] from it, and how many cards lie further down ([elsewhere]), which canvas_overview lists.
 */
fun canvasRootContext(
    rootPath: String,
    root: CanvasSource?,
    budget: CanvasContextBudget = CanvasContextBudget(),
    opened: List<CanvasCard> = emptyList(),
    elsewhere: Int = 0,
    rootKind: String = "file",
): String =
    buildString {
        append("Root $rootKind: $rootPath (card \"$CANVAS_ROOT\")\n")
        append(
            "This chat belongs to the root $rootKind itself, so \"$CANVAS_CURRENT\" names the root $rootKind; there is no chain above it.\n\n",
        )
        append("Current card [$CANVAS_ROOT]: $rootKind ${rootPath.substringAfterLast('/')} at $rootPath\n")
        val caption = if (rootKind == "directory") "Files in the directory" else "File source"
        append(
            when {
                root != null && root.text.isNotEmpty() ->
                    numberedText(
                        caption,
                        root.text,
                        root.firstLine,
                        rootPath,
                        minOf(budget.current, budget.total),
                    )
                rootKind == "directory" -> "[No files listed]\n"
                else -> "[File source: not shown yet; use read_file path $rootPath]\n"
            },
        )
        if (opened.isNotEmpty()) {
            append("\nCards opened from the root $rootKind: ")
            append(
                opened.joinToString("; ") {
                    "${it.title} [card ${it.id}]" + if (it.isDirectorySeed) "" else " from line ${it.anchor.line + 1}"
                },
            )
            append("\n")
        }
        if (elsewhere > 0) {
            append("\n${if (elsewhere == 1) "1 other card is" else "$elsewhere other cards are"} open further down the canvas ")
            append("and left out here; canvas_overview lists them.\n")
        }
    }.trimEnd()

/** `symbol function save in Store at path:10-20`, or `selection at path:3-5`. */
internal fun describe(card: CanvasCard): String {
    val symbol = card.symbol
    val what =
        if (card.kind ==
            CardKind.ROOT
        ) {
            "${card.rootKind} ${card.title}"
        } else if (card.kind ==
            CardKind.ATTACHMENT
        ) {
            "attachment ${card.title}"
        } else if (card.wholeFile) {
            "file ${card.title}"
        } else if (card.kind ==
            CardKind.SELECTION ||
            symbol == null
        ) {
            "selection"
        } else {
            "${symbol.kind.lowercase().ifEmpty { "symbol" }} ${symbol.name}" +
                symbol.container
                    .takeIf { it.isNotBlank() }
                    ?.let { " in $it" }
                    .orEmpty()
        }
    return "$what at ${if (card.filePath.isEmpty()) "no source (outside the project)" else card.location}"
}

/** The trimmed 0-based document [line] of [text] starting at [firstLine], at most 160 characters; null when blank or absent. */
internal fun shownLine(
    text: String,
    firstLine: Int,
    line: Int,
): String? =
    text
        .split('\n')
        .getOrNull(line - firstLine)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { if (it.length > 160) it.take(159) + "…" else it }

/** The card's text with 1-based line numbers within [limit] characters, cut at a line with a marker. */
private fun numberedSource(
    card: CanvasCard,
    limit: Int,
): String {
    val label =
        if (card.wholeFile) {
            "File source"
        } else if (card.kind == CardKind.SELECTION) {
            "Selected text"
        } else {
            "Source"
        }
    if (card.text.isEmpty()) return "[$label: none shown]\n"
    return numberedText(label, card.text, card.firstLine, card.filePath, limit, card.textTruncated)
}

/**
 * [text], whose first line is 0-based document line [firstLine] of [path], with 1-based line numbers under a [label]
 * header, within [limit] characters and cut at a line with a marker naming where read_file continues; [truncated]
 * tells the text itself was already cut.
 */
internal fun numberedText(
    label: String,
    text: String,
    firstLine: Int,
    path: String,
    limit: Int,
    truncated: Boolean = false,
): String {
    val lines = text.split('\n')
    val header = "$label (lines ${firstLine + 1}-${firstLine + lines.size}):\n"
    val out = StringBuilder()
    var shown = 0
    if (header.length < limit) {
        out.append(header)
        for ((index, line) in lines.withIndex()) {
            val numbered = "${firstLine + index + 1}: $line\n"
            if (out.length + numbered.length > limit) break
            out.append(numbered)
            shown++
        }
    }
    val cut = shown < lines.size || truncated
    if (!cut) return out.toString()
    val next = firstLine + shown + 1
    return if (shown == 0) {
        "[$label omitted; use read_file path $path from line $next]\n"
    } else {
        out.append("[truncated; use read_file path $path from line $next]\n").toString()
    }
}

/** The first notice of a card's chat, naming what it is about. */
fun canvasWelcome(card: CanvasCard): String =
    if (card.kind == CardKind.ROOT) {
        canvasRootWelcome(card.filePath, card.rootKind)
    } else {
        when {
            card.kind == CardKind.ATTACHMENT -> "Ask about the attached file ${card.filePath}."
            card.wholeFile -> "Ask about the file ${card.filePath}."
            card.kind == CardKind.SELECTION || card.symbol == null -> "Ask about the selected code at ${card.location}."
            else -> "Ask about ${card.symbol.name} (${card.symbol.kind.lowercase().ifEmpty { "symbol" }} at ${card.location})."
        } + CANVAS_WELCOME_TOOLS
    }

/** The first notice of the root file's chat. */
fun canvasRootWelcome(
    rootPath: String,
    rootKind: String = "file",
): String = "Ask about the $rootKind $rootPath.$CANVAS_WELCOME_TOOLS"

internal const val CANVAS_WELCOME_TOOLS = " I read the project to answer and can open cards on the canvas to show you code."

/** The empty input's short prompt for [card]'s chat; the welcome notice says the rest. */
fun canvasAskPlaceholder(card: CanvasCard): String =
    when {
        card.kind == CardKind.ROOT -> canvasRootAskPlaceholder(card.filePath)
        card.kind == CardKind.ATTACHMENT -> "Ask about this attachment…"
        card.wholeFile -> "Ask about ${card.filePath.substringAfterLast('/')}…"
        card.kind == CardKind.SELECTION || card.symbol == null -> "Ask about this selection…"
        else -> "Ask about ${card.symbol.name}…"
    }

/** The empty input's short prompt for the root file's chat. */
fun canvasRootAskPlaceholder(rootPath: String): String = "Ask about ${rootPath.substringAfterLast('/')}…"
