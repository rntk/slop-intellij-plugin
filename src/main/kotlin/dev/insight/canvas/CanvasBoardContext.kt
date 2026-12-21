package dev.insight.canvas

import dev.insight.core.WHITESPACE_RUN
import java.awt.Rectangle

/**
 * What the developer sees of the board, supplied by the view for each assistant turn: [focusedCardId] is the card they
 * selected last, null when none, and [visibleCardIds] the cards at least partly in view. Read off the EDT, so the view
 * passes an immutable snapshot.
 */
data class CanvasViewState(
    val focusedCardId: String? = null,
    val visibleCardIds: Set<String> = emptySet(),
)

/** Characters of summary each card line of [canvasBoardContext] keeps. */
private const val BOARD_SUMMARY_CHARS = 160

/**
 * A compact snapshot of [session]'s board for the assistant: the root, which card is focused, and one entry per card
 * (handle, what and where it is, the parent and line it was opened from, a short summary), marked focused or in view
 * per [view]. Within [maxChars], cards are kept in priority order: the root, the focused card and its chain, the cards
 * in view, the focused card's children, then the most recently opened; the rest are counted. Listed in opening order.
 */
fun canvasBoardContext(
    session: CanvasSession,
    view: CanvasViewState,
    maxChars: Int = 6_000,
): String {
    val focused = view.focusedCardId?.let(session::card)
    val visible = view.visibleCardIds.filterTo(hashSetOf()) { session.card(it) != null }
    val header =
        buildString {
            append("Board \"${session.title}\": root ${session.rootKind} ${session.rootPath}, ")
            append("${session.cards.size} card${if (session.cards.size == 1) "" else "s"}.\n")
            append(
                if (focused == null) {
                    "No card is focused; \"$CANVAS_CURRENT\" means the root card.\n"
                } else {
                    "Focused card: ${focused.id} (${focused.title}).\n"
                },
            )
            append("Cards (handle: what and where; parent and line it was opened from):\n")
        }
    val priority = LinkedHashSet<String>()
    priority += CANVAS_ROOT
    focused?.let { card -> priority += session.chain(card.id).map { it.id }.asReversed() }
    session.cards.filter { it.id in visible }.mapTo(priority) { it.id }
    focused?.let { card -> session.children(card.id).mapTo(priority) { it.id } }
    session.cards.asReversed().mapTo(priority) { it.id }

    val entries = HashMap<String, String>()
    var left = maxChars - header.length
    for (id in priority) {
        val card = session.card(id) ?: continue
        val entry = boardEntry(card, card.id == focused?.id, card.id in visible)
        // The root and the focused card are always listed, so handles in the header resolve.
        if (entry.length > left && id != CANVAS_ROOT && id != focused?.id) break
        entries[id] = entry
        left -= entry.length
    }
    val omitted = session.cards.size - entries.size
    return buildString {
        append(header)
        session.cards.forEach { card -> entries[card.id]?.let(::append) }
        if (omitted > 0) {
            append("[$omitted more card${if (omitted == 1) " is" else "s are"} not listed; canvas_overview lists every card.]\n")
        }
    }.trimEnd()
}

private fun boardEntry(
    card: CanvasCard,
    focused: Boolean,
    visible: Boolean,
): String =
    buildString {
        append("- ${card.id}: ${describe(card)}")
        val parent = card.parentId
        if (parent != null) {
            append("; from $parent")
            if (!card.isDirectorySeed) append(" line ${card.anchor.line + 1}")
        }
        val marks = listOfNotNull("focused".takeIf { focused }, "in view".takeIf { visible })
        if (marks.isNotEmpty()) append(" (${marks.joinToString()})")
        append("\n")
        card.summary
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { append("  Summary: ${clip(it.replace(WHITESPACE_RUN, " "), BOARD_SUMMARY_CHARS)}\n") }
    }

/** The ids of the cards whose [bounds] (in canvas coordinates) at least partly fall in [viewport]. */
fun canvasVisibleCards(
    bounds: Map<String, Rectangle>,
    viewport: Rectangle,
): Set<String> = if (viewport.isEmpty) emptySet() else bounds.filter { (_, it) -> !it.isEmpty && it.intersects(viewport) }.keys.toSet()

/**
 * What the developer sees, for the board assistant: the [focused] card, else the end of the [trail] unless that is the
 * root, and the cards of [bounds] in [viewport].
 */
fun canvasViewState(
    focused: String?,
    trail: List<String>,
    bounds: Map<String, Rectangle>,
    viewport: Rectangle,
): CanvasViewState =
    CanvasViewState(
        focused ?: trail.lastOrNull()?.takeIf { it != CANVAS_ROOT },
        canvasVisibleCards(bounds, viewport),
    )
