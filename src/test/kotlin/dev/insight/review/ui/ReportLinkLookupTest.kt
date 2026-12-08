package dev.insight.review.ui

import dev.insight.review.ReportLink
import dev.insight.review.ReportTargetKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import javax.swing.JEditorPane
import javax.swing.text.html.HTMLEditorKit

class ReportLinkLookupTest {
    private val links =
        listOf(
            ReportLink(0, "a", ReportTargetKind.FILE, listOf("a.kt")),
            ReportLink(1, "b", ReportTargetKind.FILE, listOf("b.kt")),
        )

    private fun documentOf(html: String): javax.swing.text.Document {
        val pane = JEditorPane()
        pane.editorKit = HTMLEditorKit()
        pane.text = html
        return pane.document
    }

    @Test fun `finds the link under an offset`() {
        val doc = documentOf("<html><body><p>plain <a href=\"report-link:1\">link</a> tail</p></body></html>")
        val text = doc.getText(0, doc.length)
        assertEquals(links[1], reportLinkAtOffset(doc, text.indexOf("link") + 1, links))
        assertNull(reportLinkAtOffset(doc, text.indexOf("plain"), links))
    }

    @Test fun `offsets are clamped and unknown ids or foreign hrefs miss`() {
        val doc = documentOf("<html><body><p><a href=\"report-link:7\">x</a> <a href=\"https://e.com\">y</a></p></body></html>")
        val text = doc.getText(0, doc.length)
        assertNull(reportLinkAtOffset(doc, text.indexOf('x'), links))
        assertNull(reportLinkAtOffset(doc, text.indexOf('y'), links))
        assertNull(reportLinkAtOffset(doc, 10_000, links))
        assertNull(reportLinkAtOffset(doc, -5, links))
    }

    @Test fun `non html documents have no links`() {
        assertNull(reportLinkAtOffset(javax.swing.text.PlainDocument(), 0, links))
        assertNull(reportLinkAtOffset(null, 0, links))
    }

    @Test fun `activation depends on kind and shift`() {
        assertEquals(LinkActivation.OPEN_URL, linkActivation(ReportTargetKind.EXTERNAL_URL, shift = true))
        assertEquals(LinkActivation.SHOW_CONTEXT, linkActivation(ReportTargetKind.FILE, shift = true))
        assertEquals(LinkActivation.SHOW_CONTEXT, linkActivation(ReportTargetKind.DIRECTORY, shift = false))
        assertEquals(LinkActivation.FOLLOW_SYMBOL, linkActivation(ReportTargetKind.SYMBOL, shift = false))
        assertEquals(LinkActivation.SHOW_CONTEXT, linkActivation(ReportTargetKind.SYMBOL, shift = true))
        assertEquals(LinkActivation.OPEN_FILE, linkActivation(ReportTargetKind.FILE, shift = false))
    }
}
