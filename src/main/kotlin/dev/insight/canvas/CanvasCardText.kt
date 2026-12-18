package dev.insight.canvas

import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.chat.chatReplyLabel
import dev.insight.graph.CallGraphNode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Why a symbol card has no live source: its target lies outside the project, or the IDE could not resolve it. */
enum class CanvasTargetNote(
    val label: String,
    val notice: String,
) {
    EXTERNAL("external", "External symbol: its source is outside the project, so only what the graph knows is shown."),
    UNRESOLVED("unresolved", "Unresolved symbol: the IDE could not find its declaration, so only its name is shown."),
}

/** The note of a graph [node] a card cannot show source for, or null when its declaration is in the project. */
fun canvasTargetNote(node: CallGraphNode): CanvasTargetNote? =
    when {
        node.unresolved -> CanvasTargetNote.UNRESOLVED
        !node.inProject || node.filePath == null -> CanvasTargetNote.EXTERNAL
        else -> null
    }

/** Shown when a restored symbol's current source differs from the saved one. */
const val CANVAS_SOURCE_CHANGED = "Source changed since this card was saved; showing the current code."

/** Shown when a restored symbol cannot be found again. */
const val CANVAS_SYMBOL_MISSING = "Symbol not found in the current code; showing the saved source without links."

/** Shown when a restored selection's text no longer matches its parent. */
const val CANVAS_SELECTION_CHANGED = "The code around this selection changed since it was saved; its links are off."

/** `Function`, `Class`, … for a symbol card, `Selection` otherwise. */
fun canvasKindLabel(card: CanvasCard): String =
    when {
        card.kind == CardKind.ROOT -> card.rootKind.replaceFirstChar { it.titlecase(Locale.ROOT) }
        card.kind == CardKind.ATTACHMENT -> "Attachment"
        card.wholeFile -> "File"
        card.kind == CardKind.SELECTION || card.symbol == null -> "Selection"
        else ->
            card.symbol.kind
                .lowercase()
                .replaceFirstChar { it.titlecase(Locale.ROOT) }
                .ifEmpty { "Symbol" }
    }

/** The card's second header line: `function in Store · src/Store.kt:10-20`, or `external` without a place; the root's path. */
fun canvasCardMeta(card: CanvasCard): String {
    if (card.kind == CardKind.ROOT) return card.filePath
    val symbol = card.symbol
    val what =
        if (card.kind ==
            CardKind.ATTACHMENT
        ) {
            "attachment"
        } else if (card.wholeFile) {
            "file"
        } else if (card.kind == CardKind.SELECTION ||
            symbol == null
        ) {
            "selection"
        } else {
            symbol.kind.lowercase().ifEmpty { "symbol" } +
                symbol.container
                    .takeIf { it.isNotBlank() }
                    ?.let { " in $it" }
                    .orEmpty()
        }
    val where = if (card.filePath.isEmpty()) "no source" else card.location
    return "$what · $where"
}

/**
 * Compact secondary text shown inline beside the card's title in its header:
 * directory path for files/attachments (without repeating the filename), or container and location for symbols.
 */
fun canvasHeaderSecondary(card: CanvasCard): String {
    if (card.kind == CardKind.ROOT || card.wholeFile || card.kind == CardKind.ATTACHMENT) {
        return card.filePath.substringBeforeLast('/', "")
    }
    if (card.kind == CardKind.SELECTION || card.symbol == null) {
        return if (card.filePath.isEmpty()) "" else card.location
    }
    val container =
        card.symbol.container
            .takeIf { it.isNotBlank() }
            ?.let { "in $it" }
    val where = if (card.filePath.isEmpty()) "no source" else card.location
    return listOfNotNull(container, where).joinToString(" · ")
}

/** The header of a card's source section: `Source · 12 lines`, `Selected text · 3 lines`, with `(cut)` when truncated. */
fun canvasSourceTitle(card: CanvasCard): String {
    if (card.isDirectoryRoot) return "Files"
    if (card.kind == CardKind.ATTACHMENT && card.attachment?.imageBase64 != null) return "Picture"
    if (card.kind == CardKind.ATTACHMENT && card.text.isEmpty()) return "Attached file"
    val lines = if (card.text.isEmpty()) 0 else card.text.count { it == '\n' } + 1
    val label =
        if (card.kind ==
            CardKind.ATTACHMENT
        ) {
            "Attachment"
        } else if (card.wholeFile) {
            "File source"
        } else if (card.kind ==
            CardKind.SELECTION
        ) {
            "Selected text"
        } else {
            "Source"
        }
    return "$label · $lines ${if (lines == 1) "line" else "lines"}" + if (card.textTruncated) " (cut)" else ""
}

/**
 * One entry of a choice among a link's targets: `save(Int) · function in Store · src/Store.kt:12`, with `external` or
 * `unresolved` when the card will have no source. [path] gives the node's project-relative path.
 */
fun canvasTargetLabel(
    node: CallGraphNode,
    path: (String?) -> String?,
): String {
    val kind =
        node.kind.name.lowercase() +
            node.container
                .takeIf { it.isNotBlank() }
                ?.let { " in $it" }
                .orEmpty()
    val note = canvasTargetNote(node)
    val place =
        when {
            note != null -> note.label
            else -> path(node.filePath)?.let { file -> nodeLine(node)?.let { "$file:${it + 1}" } ?: file } ?: ""
        }
    return listOf(node.name, kind, place).filter { it.isNotBlank() }.joinToString(" · ")
}

/** A saved session as listed in the Sessions menu: `Main.kt · 3 cards · Oct 31 14:02`. */
fun canvasSessionLabel(
    entry: CanvasSessionEntry,
    locale: Locale = Locale.getDefault(),
    zone: TimeZone = TimeZone.getDefault(),
): String {
    val cards = if (entry.cards == 1) "1 card" else "${entry.cards} cards"
    val time = SimpleDateFormat("MMM d HH:mm", locale).apply { timeZone = zone }.format(Date(entry.updated))
    return "${entry.title} · $cards · $time"
}

/** How a line of a card's chat is shown. */
enum class CanvasChatLineKind { USER, ASSISTANT, TOOL, NOTICE }

/** One line of a card's compact chat transcript. */
data class CanvasChatLine(
    val kind: CanvasChatLineKind,
    val label: String,
    val text: String,
)

/** The longest tool line in a card's transcript; tool results are never shown there. */
const val CANVAS_TOOL_LINE = 100

/**
 * A card's compact transcript of [messages]: questions and answers in full, notices as hints, each tool call as one
 * short line. Blank messages are left out.
 */
fun canvasTranscript(messages: List<ChatMessage>): List<CanvasChatLine> =
    messages.filter { it.text.isNotBlank() }.map { message ->
        when (message.role) {
            ChatRole.USER -> CanvasChatLine(CanvasChatLineKind.USER, "You", message.text.trim())
            ChatRole.ASSISTANT -> CanvasChatLine(CanvasChatLineKind.ASSISTANT, chatReplyLabel(message.model), message.text.trim())
            ChatRole.NOTICE -> CanvasChatLine(CanvasChatLineKind.NOTICE, "", message.text.trim())
            ChatRole.TOOL -> {
                val line =
                    message.text
                        .lineSequence()
                        .first()
                        .trim()
                CanvasChatLine(
                    CanvasChatLineKind.TOOL,
                    "Tool",
                    if (line.length >
                        CANVAS_TOOL_LINE
                    ) {
                        line.take(CANVAS_TOOL_LINE - 1) + "…"
                    } else {
                        line
                    },
                )
            }
        }
    }

/** The text of the canvas's help tooltip, as HTML. */
val canvasHelpHtml =
    """
    <html><div style='width:420px'>
    The file is shown on the left; underlined names lead into the code graph. Click one to open its card beside it, or
    select any text and choose <b>Open card</b> (also in the right-click menu). Cards open further cards from their own
    source, so a chain can follow the code as far as you like; an arrow links each card to where it was opened.
    Each card and the file keep their commands in the <b>⋯</b> menu (also on right-click): <b>Find usages</b> on a
    symbol card (or in the right-click menu on any symbol) searches the project for callers and
    other references and opens them as connected cards; <b>Open all</b> opens every file found at once.<br><br>
    Ask in the input at the bottom of each card. Each card has independent chat tabs: <b>+</b> beside Chat (or
    <b>New chat</b> in the menu) starts another conversation; switch tabs to return to
    its history and draft. All tabs use the chain from the file down to the card as context, and can open cards on the
    canvas to show you the code they talk about. The file has its own chat tabs below its source, to ask about the
    whole file right away; they use the file and the cards opened from it as context. Summaries are never written
    on their own: click <b>Summarize</b> in the Summary section of the file or a card to request one. Every part of the file and cards folds
    with its ▾ toggle; <b>Expand to file</b> shows the whole file in the card, keeping its chat and branches.
    <b>×</b> closes a card and the cards opened from it; <b>Go to source</b> opens the real file.
    <b>Summarize gaps</b> in the menu writes a short summary above each stretch of code between the symbols of the
    file or a card; <b>Clear gap summaries</b> removes them. The trail at the top leads from the file to the card you
    are on; click a step to move there.<br><br>
    <b>Attach file</b> links documents, screenshots or other local files to the file or card. Text and pictures
    have previews and become context for chats on that chain. <b>Open file</b> opens the original in the IDE.<br><br>
    Drag empty space, middle-drag, or Alt + drag anywhere (over cards and code too) to move; the canvas goes on in
    every direction. Ctrl/⌘ + wheel zooms. Click a card or press Tab / Shift+Tab to focus it;
    the wheel and scroll keys (arrows, Page Up/Down, Space / Shift+Space, Home/End; Shift sideways) scroll the focused card
    on axes that scroll and the canvas on other axes. Esc or clicking empty space restores canvas navigation; Esc in a chat
    input returns focus to the canvas. + / − (or Ctrl/⌘ + = / −) zoom, and 0 (or Ctrl/⌘ + 0) resets the zoom. <b>Find card</b> (Ctrl/⌘ + F outside source text, which keeps the IDE's Find) fuzzy-searches the
    cards by name, file or text and moves the canvas to the one you pick. Large directories, graphs, and saved sessions
    load in chunks — click <b>Load more</b> or an inline continuation card to expand further, or jump straight to any
    card with <b>Find card</b>. The session is saved as you work: <b>Sessions</b>
    opens the saved sessions side panel, with fuzzy search by file name. <b>Session ▾</b> starts a new one, switches
    to another session of this file, or deletes this one. After the code changes, <b>Refresh</b> reads it again in
    place, keeping cards, chats and layout; reopening does the same. Either resolves symbols
    again; a card whose symbol is gone keeps its saved text and chat.
    </div></html>
    """.trimIndent().replace("\n", " ")
