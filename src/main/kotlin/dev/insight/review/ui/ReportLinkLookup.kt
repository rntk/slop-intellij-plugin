package dev.insight.review.ui

import dev.insight.review.ReportLink
import dev.insight.review.ReportTargetKind
import dev.insight.review.parseReportLinkHref
import javax.swing.text.AttributeSet
import javax.swing.text.Document
import javax.swing.text.html.HTML
import javax.swing.text.html.HTMLDocument

/** The report link whose anchor covers [offset] in a rendered [document], or null when the text there is not a link. */
internal fun reportLinkAtOffset(
    document: Document?,
    offset: Int,
    links: List<ReportLink>,
): ReportLink? {
    val html = document as? HTMLDocument ?: return null
    val element = html.getCharacterElement(offset.coerceIn(0, maxOf(0, html.length - 1)))
    val anchor = element?.attributes?.getAttribute(HTML.Tag.A) as? AttributeSet ?: return null
    val href = anchor.getAttribute(HTML.Attribute.HREF) as? String ?: return null
    val id = parseReportLinkHref(href) ?: return null
    return links.getOrNull(id)
}

/** What activating a link does, before any navigator gets a say. */
internal enum class LinkActivation { OPEN_URL, SHOW_CONTEXT, FOLLOW_SYMBOL, OPEN_FILE }

/** Shift+click and directories offer the Context picker, URLs open in the browser, symbols and files are followed. */
internal fun linkActivation(
    kind: ReportTargetKind,
    shift: Boolean,
): LinkActivation =
    when {
        kind == ReportTargetKind.EXTERNAL_URL -> LinkActivation.OPEN_URL
        shift || kind == ReportTargetKind.DIRECTORY -> LinkActivation.SHOW_CONTEXT
        kind == ReportTargetKind.SYMBOL -> LinkActivation.FOLLOW_SYMBOL
        else -> LinkActivation.OPEN_FILE
    }
