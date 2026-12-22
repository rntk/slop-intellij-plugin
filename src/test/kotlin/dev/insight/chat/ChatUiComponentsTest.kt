package dev.insight.chat

import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import dev.insight.agent.ChatRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Container
import java.awt.Dimension
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.JScrollPane

class ChatUiComponentsTest {
    private fun htmlPane(htmlBody: String): JEditorPane =
        JEditorPane().apply {
            editorKit = HTMLEditorKitBuilder().withWordWrapViewFactory().build()
            isEditable = false
            isOpaque = false
            border = JBUI.Borders.empty()
            putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
            text =
                "<html><head><style>pre { font-family: monospace; } table { border-collapse: collapse; }</style></head><body>$htmlBody</body></html>"
        }

    private fun layoutAll(container: Container) {
        container.doLayout()
        container.components.filterIsInstance<Container>().forEach(::layoutAll)
    }

    @Test
    fun `wrapping prose keeps viewport width tracking enabled`() {
        val transcript = ChatTranscriptPanel(8)
        val prose =
            htmlPane(
                "<p>This is a reasonably long paragraph of wrapping text that should wrap cleanly inside a narrow chat viewport without horizontal scrolling.</p>",
            )
        val card = ChatMessageCard(ChatRole.ASSISTANT, prose, rawMarkdown = "prose", showCopy = false)
        transcript.add(card)
        val scroll =
            JScrollPane(transcript).apply {
                horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED
                setSize(300, 300)
            }
        layoutAll(scroll)
        assertTrue(transcript.scrollableTracksViewportWidth)
        assertTrue("Prose card width ${card.width} should fit viewport ${scroll.viewport.width}", card.width <= scroll.viewport.width)
    }

    @Test
    fun `wide preformatted code block enables horizontal scroll and keeps sibling prose wrapped`() {
        val transcript = ChatTranscriptPanel(8)
        val prosePane = htmlPane("<p>Short intro paragraph that wraps normally within the chat panel width.</p>")
        val proseCard = ChatMessageCard(ChatRole.ASSISTANT, prosePane, rawMarkdown = "intro", showCopy = false)
        val wideLine = "val veryLongUnbrokenIdentifierNameForTestingHorizontalOverflow = computeSomething(firstArg, secondArg, thirdArg)"
        val codePane = htmlPane("<pre>$wideLine</pre>")
        val codeCard = ChatMessageCard(ChatRole.ASSISTANT, codePane, rawMarkdown = wideLine, showCopy = false)
        transcript.add(proseCard)
        transcript.add(codeCard)

        val scroll =
            JScrollPane(transcript).apply {
                horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED
                setSize(300, 300)
            }
        layoutAll(scroll)

        assertFalse("Wide code block should disable viewport width tracking", transcript.scrollableTracksViewportWidth)
        assertTrue(
            "Transcript preferred width (${transcript.preferredSize.width}) should exceed viewport (${scroll.viewport.width})",
            transcript.preferredSize.width > scroll.viewport.width,
        )
        assertTrue("Code card (${codeCard.width}) should expand to fit wide code", codeCard.width > scroll.viewport.width)
        assertEquals("Prose card should stay wrapped at viewport width", scroll.viewport.width, proseCard.width)
    }

    @Test
    fun `wide table disables viewport width tracking`() {
        val transcript = ChatTranscriptPanel(8)
        val headers = (1..10).joinToString("") { "<th>ColumnHeader$it</th>" }
        val tablePane = htmlPane("<table><tr>$headers</tr><tr>${(1..10).joinToString("") { "<td>value_$it</td>" }}</tr></table>")
        transcript.add(ChatMessageCard(ChatRole.ASSISTANT, tablePane, rawMarkdown = "table", showCopy = false))
        val scroll =
            JScrollPane(transcript).apply {
                horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED
                setSize(280, 300)
            }
        layoutAll(scroll)
        assertFalse(transcript.scrollableTracksViewportWidth)
        assertTrue(transcript.preferredSize.width > scroll.viewport.width)
    }

    @Test
    fun `tool row is collapsed by default and toggles detail visibility`() {
        val row = ChatToolRow("read_file(a.kt)", "read_file(path=a.kt)", "line1\nline2", compact = false)
        assertFalse(row.expanded)
        assertEquals("the detail pane is built on first expand", 1, row.componentCount)
        row.toggle()
        assertTrue(row.expanded)
        assertEquals(2, row.componentCount)
        row.toggle()
        assertFalse(row.expanded)
        assertEquals(2, row.componentCount)
    }

    @Test
    fun `compact tool row has no detail pane`() {
        val row = ChatToolRow("read_file(a.kt)", null, "line1", compact = true)
        row.toggle()
        assertFalse(row.expanded)
        assertEquals(1, row.componentCount)
    }

    @Test
    fun `isScrollAtBottom distinguishes bottom from scrolled up`() {
        val content = JPanel().apply { preferredSize = Dimension(200, 600) }
        val scroll = JScrollPane(content).apply { setSize(200, 200) }
        layoutAll(scroll)
        val bar = scroll.verticalScrollBar
        bar.value = bar.maximum - bar.visibleAmount - 1
        assertFalse(isScrollAtBottom(scroll))
        bar.value = bar.maximum - bar.visibleAmount
        assertTrue(isScrollAtBottom(scroll))
    }
}
