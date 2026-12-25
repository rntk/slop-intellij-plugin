package dev.insight.canvas

import dev.insight.core.WHITESPACE_RUN
import dev.insight.linkedtext.CARD_LINK_PREFIX
import dev.insight.linkedtext.ContextualLinkedTextNavigator
import dev.insight.linkedtext.LinkedTextNavigator
import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolMention

/**
 * What [canvasLinkCardMentions] looks for, alternatives tried in turn at each position: spans that are left alone
 * (fenced code, existing Markdown links), then "[card <id>]", "card <id>" (also "card #<id>" and "card `<id>`"), inline
 * code (linked only when it holds a bare card id) and a bare 16-digit hexadecimal id, the form [newCanvasId] makes.
 */
private val CARD_TEXT =
    Regex(
        """(?<fence>```[\s\S]*?(?:```|$))""" +
            """|(?<link>\[[^\]\n]*]\([^)\n]*\))""" +
            """|(?<bracket>\[\s*card\s+#?`?(?<bid>[A-Za-z0-9_-]+)`?\s*])""" +
            """|(?<named>\bcard\s+#?`?(?<nid>[A-Za-z0-9_-]+)`?)""" +
            """|(?<code>`\s*(?<cid>[0-9a-f]{16})\s*`)""" +
            """|(?<skip>`[^`\n]*`)""" +
            """|(?<bare>(?<![\w-])[0-9a-f]{16}(?![\w-]))""",
        RegexOption.IGNORE_CASE,
    )

/**
 * [markdown] with each mention of a card of [session] turned into a link whose target is [CARD_LINK_PREFIX] and the
 * card's id: "card <id>", "[card <id>]", "card #<id>", "card `<id>`", and a bare id such as `4f3a9c0b1d2e7a68`. The
 * link shows the words as written, without the brackets. Ids [session] has no card for, and anything in code or
 * already a link, stay as they are, so ordinary words after "card" ("card chat") are never linked.
 */
fun canvasLinkCardMentions(
    markdown: String,
    session: CanvasSession,
): String {
    return CARD_TEXT.replace(markdown) { match ->
        val groups = match.groups
        val id =
            (groups["bid"] ?: groups["nid"] ?: groups["cid"] ?: groups["bare"])?.value
        val card = id?.let(session::card) ?: return@replace match.value
        val label =
            when {
                groups["bare"] != null || groups["cid"] != null -> card.id
                else ->
                    match.value
                        .trim('[', ']')
                        .replace("`", "")
                        .replace(WHITESPACE_RUN, " ")
                        .trim()
            }
        "[$label]($CARD_LINK_PREFIX${card.id})"
    }
}

/** The card id a link made by [canvasLinkCardMentions] leads to, or null when [url] is another kind of link. */
fun canvasCardLinkId(url: String): String? =
    url.takeIf { it.startsWith(CARD_LINK_PREFIX) }?.removePrefix(CARD_LINK_PREFIX)?.takeIf { it.isNotEmpty() }

/**
 * Where a board assistant reply's links lead: card links go to [focusCard], with a tooltip naming the card in [session];
 * code links follow [delegate].
 */
internal class CanvasCardLinkNavigator(
    private val delegate: LinkedTextNavigator,
    private val session: () -> CanvasSession,
    private val focusCard: (String) -> Unit,
) : ContextualLinkedTextNavigator {
    override fun contextFiles(): List<String> = delegate.contextFiles()

    override fun shown(candidates: List<SymbolCandidate>): SymbolCandidate? = delegate.shown(candidates)

    override fun openFile(
        path: String,
        absolutePath: String?,
        lines: IntRange?,
        column: Int?,
    ) = delegate.openFile(path, absolutePath, lines, column)

    override fun openDeclaration(
        declaration: SymbolCandidate,
        mention: SymbolMention,
    ) = delegate.openDeclaration(declaration, mention)

    override fun openUrl(url: String): Boolean {
        val id = canvasCardLinkId(url) ?: return false
        focusCard(id)
        return true
    }

    override fun linkTooltip(link: ReportLink): String? {
        if (link.kind != ReportTargetKind.EXTERNAL_URL) return null
        val card = link.externalUrl?.let(::canvasCardLinkId)?.let(session()::card) ?: return null
        return "Show card ${card.id}: ${describe(card)}"
    }
}
