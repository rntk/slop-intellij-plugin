package dev.insight.diff.walk.ui

import com.intellij.util.ui.JBUI
import dev.insight.diff.walk.RenameFixture
import dev.insight.diff.walk.WalkedFixture
import org.junit.Assert.assertEquals
import org.junit.Test
import java.awt.Font
import java.awt.FontMetrics

class WalkCardLayoutTest {
    /** A font whose every character is [advance] wide and whose lines are [ascent] + 3 high. */
    private class FixedMetrics(
        private val advance: Int,
        private val ascent: Int,
    ) : FontMetrics(Font(Font.MONOSPACED, Font.PLAIN, 12)) {
        override fun getAscent() = ascent

        override fun getDescent() = 3

        override fun getLeading() = 0

        override fun charWidth(ch: Char) = advance

        override fun stringWidth(str: String) = str.length * advance
    }

    private val metrics =
        WalkCardMetrics(code = FixedMetrics(8, 13), ui = FixedMetrics(7, 12), bold = FixedMetrics(7, 12), small = FixedMetrics(6, 10))
    private val rows = walkHunkRows(WalkedFixture.finished.hunk(WalkedFixture.A)!!, RenameFixture.a)
    private val caption = WalkCaption("S1", "Calls it")

    private fun gap() = JBUI.scale(4)

    @Test fun `parts without text take no room`() {
        val layout = WalkHunkLayout(metrics, rows)
        assertEquals(metrics.pad + metrics.title + metrics.place, layout.rowsTop)
        assertEquals(layout.rowsTop + rows.lines.size * metrics.line + JBUI.scale(6), layout.chipsTop)
        assertEquals(WalkSize(metrics.width, layout.chipsTop + metrics.chips + metrics.pad), layout.size)
        assertEquals(layout.size, WalkHunkLayout(metrics, rows, summary = WalkSummaryText.Plain("")).size)
        assertEquals(layout.size, WalkHunkLayout(metrics, rows, summary = WalkSummaryText.Linked(WalkNoteContent(" ", emptyList()))).size)
    }

    @Test fun `the caption and then the summary push the rows down`() {
        val bare = WalkHunkLayout(metrics, rows)
        val both = WalkHunkLayout(metrics, rows, caption, WalkSummaryText.Plain("One\nTwo"))
        assertEquals(listOf("S1 Calls it"), both.captionLines)
        assertEquals(bare.rowsTop, both.captionTop)
        assertEquals(both.captionTop + both.captionBoxHeight + gap(), both.summaryTop)
        assertEquals(both.summaryTop + both.summaryBoxHeight + gap(), both.rowsTop)
        assertEquals(both.rowsTop - bare.rowsTop, both.size.height - bare.size.height)
        assertEquals(2 * JBUI.scale(6) + 2 * metrics.ui.height, both.summaryBoxHeight)
    }

    @Test fun `a long caption is cut to three lines`() {
        val layout = WalkHunkLayout(metrics, rows, caption.copy(text = "word ".repeat(500)))
        assertEquals(3, layout.captionLines.size)
        assertEquals('…', layout.captionLines.last().last())
        assertEquals(2 * JBUI.scale(5) + 3 * metrics.ui.height, layout.captionBoxHeight)
    }

    @Test fun `a summary being written takes one line and a resolved one its wrapped text`() {
        assertEquals(1, WalkHunkLayout(metrics, rows, summary = WalkSummaryText.Pending).summaryLineCount(10))
        val linked = WalkHunkLayout(metrics, rows, summary = WalkSummaryText.Linked(WalkNoteContent("aaaa bbbb cccc", emptyList())))
        assertEquals(1, linked.summaryLineCount(14 * 7))
        assertEquals(3, linked.summaryLineCount(4 * 7))
    }

    @Test fun `hidden rows leave a line for their count`() {
        val all = WalkHunkLayout(metrics, rows)
        val cut = WalkHunkLayout(metrics, rows.copy(hidden = 5))
        assertEquals(metrics.line, cut.size.height - all.size.height)
        assertEquals(all.rowsTop, cut.rowsTop)
    }

    @Test fun `a note is painted with the lines it was measured for`() {
        for (count in listOf(1, 2, 11, 12)) {
            val text = (1..count).joinToString("\n") { "Line $it" }
            val measured = WalkNoteLayout.of(metrics, text)
            assertEquals(count, measured.maxLines)
            assertEquals((1..count).map { "Line $it" }, measured.lines(text))
            assertEquals(measured.textTop + count * metrics.ui.height + 2 * gap(), measured.chipTop)
        }
        assertEquals(WalkNoteLayout.of(metrics, "One").size, WalkNoteLayout.of(metrics, "").size)
        assertEquals(WalkNoteLayout.of(metrics, "x\n".repeat(12)).size, WalkNoteLayout.of(metrics, "x\n".repeat(40)).size)
    }

    @Test fun `a note placed for less text cuts it to its room`() {
        val placed = WalkNoteLayout(metrics, WalkNoteLayout.of(metrics, "One\nTwo").size)
        assertEquals(listOf("One", "Two…"), placed.lines("One\nTwo\nThree"))
        assertEquals("Always one line", 1, WalkNoteLayout(metrics, WalkSize(metrics.width, 0)).maxLines)
    }
}
