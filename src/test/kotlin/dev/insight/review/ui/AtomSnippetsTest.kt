package dev.insight.review.ui

import com.intellij.testFramework.ApplicationRule
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource
import dev.insight.review.atoms.AtomDocument
import dev.insight.review.atoms.AtomKind
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.ReviewAtom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Test

class AtomSnippetsTest {
    companion object {
        @ClassRule
        @JvmField
        val application = ApplicationRule()
    }

    @Test
    fun `windows pad cited rows, clamp them to the file and bounds, and merge overlaps`() {
        assertEquals(listOf(1..7), snippetWindows(listOf(3..5), 2, 100))
        assertEquals(listOf(8..12, 26..30), snippetWindows(listOf(28..29, 10..10), 2, 30))
        // Windows that would overlap or touch read as one.
        assertEquals(listOf(3..14), snippetWindows(listOf(5..6, 11..12), 2, 50))
        assertEquals(listOf(10..12), snippetWindows(listOf(10..11), 2, 50, bounds = 10..12))
        assertTrue(snippetWindows(listOf(3..5), 2, 0).isEmpty())
        assertTrue(snippetWindows(emptyList(), 2, 10).isEmpty())
        assertTrue(snippetWindows(listOf(40..41), 2, 30).isEmpty())
    }

    @Test
    fun `rows merge and digits follow the whole file`() {
        assertEquals(listOf(1..4, 9..9), mergeRows(listOf(9..9, 3..4, 1..2, 5..4)))
        assertEquals(3, lineDigits(120))
        assertEquals(1, lineDigits(0))
        assertEquals("Diff rows 3–5, 9", rowsLabel(listOf(3..5, 9..9), AtomKind.HUNK))
        assertEquals("Lines 12–13", rowsLabel(listOf(12..13), AtomKind.DECLARATION))
    }

    private fun atom(
        id: String,
        rows: IntRange,
        kind: AtomKind = AtomKind.DECLARATION,
    ) = ReviewAtom(id, "src/A.kt", kind, id, rows, rows.joinToString("\n") { "line $it" })

    @Test
    fun `a sentence stands for its cited rows inside its unit, else the whole unit`() {
        val unit = AtomUnit.of(listOf(atom("a", 3..5), atom("b", 9..10)))
        val summary =
            Summary(
                listOf(
                    SummarySegment("Cites. ", listOf(SummarySource.Rows(4, 9))),
                    SummarySegment("Connects.", emptyList()),
                    SummarySegment(" Outside.", listOf(SummarySource.Rows(20, 22))),
                ),
            )
        val document = AtomDocument(AtomSummaries(listOf(unit), mapOf(unit.id to summary)))
        val cited = atomSentenceRows(document, unit, 0)
        assertEquals(listOf(4..5, 9..9), cited.rows)
        assertFalse(cited.wholeUnit)
        for (segment in listOf(1, 2, null)) {
            val whole = atomSentenceRows(document, unit, segment)
            assertEquals(listOf(3..5, 9..10), whole.rows)
            assertTrue(whole.wholeUnit)
        }
        val hunk = AtomUnit.of(listOf(atom("h", 7..12, AtomKind.HUNK)))
        assertEquals(7..12, atomSentenceRows(document, hunk, null).bounds)
    }

    @Test
    fun `a windowed patch shows its rows after the nearest hunk header and highlights cited rows`() {
        val patch = "diff header\n@@ -10,4 +10,4 @@ fun a\n a\n-b\n+c\n d\n e\n@@ -40,1 +40,1 @@\n-x\n+y\n"
        val view = PatchView(patch, 400, 1.0, window = 5..6, highlighted = setOf(5))
        assertEquals(listOf(2, 5, 6), view.shownRows())
        assertEquals(listOf(5), view.highlightedRows())
        // Line numbers count from the header, through rows that are parsed but not shown.
        assertEquals(listOf("hunk - - @@ -10,4 +10,4 @@ fun a", "added - 11 +c", "context 12 12  d"), view.describe())
        assertEquals(0, view.hiddenLines)
        val capped = PatchView(patch, 400, 1.0, window = 3..7, maxLines = 2)
        assertEquals(listOf(2, 3, 4), capped.shownRows())
        assertEquals(3, capped.hiddenLines)
        // A window starting at a header shows no second header.
        assertEquals(listOf(8, 9, 10), PatchView(patch, 400, 1.0, window = 8..10).shownRows())
        // The default stays the whole patch from its first row.
        assertEquals((1..10).toList(), PatchView(patch, 400, 1.0).shownRows())
    }

    @Test
    fun `line and patch indexes match unindexed slicing and PatchView windows`() {
        val index = TextLineIndex("a\r\nb\n")
        assertEquals(listOf("a", "b"), (0 until index.lineCount).map(index::line))
        val textIndex = TextLineIndex("first\r\nsecond\nthird\n")
        assertEquals(3, textIndex.lineCount)
        assertEquals("second\nthird", textIndex.slice(2..3))
        assertEquals(0, TextLineIndex("").lineCount)

        val patch = "diff header\n@@ -10,4 +10,4 @@ fun a\n a\n-b\n+c\n d\n e\n@@ -40,1 +40,1 @@\n-x\n+y\n"
        val patchIndex = PatchLineIndex(patch)
        assertEquals(10, patchIndex.lineCount)
        assertEquals(2, patchIndex.addedLines)
        assertEquals(2, patchIndex.removedLines)
        for (window in listOf(null, 1..3, 5..6, 8..10, 9..10)) {
            val plain = PatchView(patch, 400, 1.0, window = window, highlighted = setOf(5, 9))
            val indexed = PatchView(patch, 400, 1.0, window = window, highlighted = setOf(5, 9), index = patchIndex)
            assertEquals(plain.shownRows(), indexed.shownRows())
            assertEquals(plain.highlightedRows(), indexed.highlightedRows())
            assertEquals(plain.describe(), indexed.describe())
            assertEquals(plain.hiddenLines, indexed.hiddenLines)
        }
        val plainCapped = PatchView(patch, 400, 1.0, window = 3..7, maxLines = 2)
        val indexedCapped = PatchView(patch, 400, 1.0, window = 3..7, maxLines = 2, index = patchIndex)
        assertEquals(plainCapped.shownRows(), indexedCapped.shownRows())
        assertEquals(plainCapped.hiddenLines, indexedCapped.hiddenLines)
    }
}
