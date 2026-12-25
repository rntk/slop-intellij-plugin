package dev.insight.linkedtext

import javax.swing.JEditorPane
import javax.swing.text.AttributeSet
import javax.swing.text.Document
import javax.swing.text.html.HTML
import javax.swing.text.html.HTMLDocument

internal data class ReportTextSelection(
    val start: Int,
    val end: Int,
    val text: String,
) {
    companion object {
        fun capture(pane: JEditorPane): ReportTextSelection? =
            pane.selectedText?.let { ReportTextSelection(pane.selectionStart, pane.selectionEnd, it) }
    }
}

/** The rendered [links] whose anchors overlap `[start, end)` of [document], in reading order and each once. */
internal fun reportLinksIn(
    document: Document,
    start: Int,
    end: Int,
    links: List<ReportLink>,
): List<ReportLink> {
    val html = document as? HTMLDocument ?: return emptyList()
    val found = LinkedHashMap<Int, ReportLink>()
    var pos = start.coerceAtLeast(0)
    val last = end.coerceAtMost(html.length)
    while (pos < last) {
        val element = html.getCharacterElement(pos)
        val anchor = element.attributes.getAttribute(HTML.Tag.A) as? AttributeSet
        parseReportLinkHref(anchor?.getAttribute(HTML.Attribute.HREF) as? String)
            ?.let { id -> links.getOrNull(id)?.let { found.putIfAbsent(id, it) } }
        pos = maxOf(element.endOffset, pos + 1)
    }
    return found.values.toList()
}
