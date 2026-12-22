package dev.insight.review.ui

import dev.insight.codereview.CodeFile
import dev.insight.codereview.DeepTopicsKey
import dev.insight.diff.ReviewFile
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.buildSummaryTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.geom.Point2D

class DocumentPagingTest {
    private val page = DOCUMENT_PAGE_FILES

    private fun diffs(count: Int) =
        List(count) {
            ReviewFile("src/f$it.kt", "/repo/src/f$it.kt", null, "modified", "@@ -1,1 +1,1 @@\n-a\n+b\n", "1")
        }

    /** Shows the end of [panel], where the link to the next page is, and returns the painted links' labels. */
    private fun linksAtEnd(panel: DocumentColumnsPanel): List<String> {
        panel.animated = false
        panel.setSize(1600, 800)
        panel.navigate(DeepTopicsKey.END)
        return linkLabels(panel).filter { it.startsWith("Show next") }
    }

    @Test
    fun testTopicsDocumentBuildsOnePageAndItsLinkLoadsTheRestAcrossRebuilds() {
        val files = diffs(page + 1)
        val topics = files.fold(ReviewTopics(files)) { result, file -> result.assign(file.path, "Product>Feature") }
        var card = TopicsCard(topics, ReviewSummaries(buildSummaryTree(files)), canRun = false)
        val state = ChangeTopicsViewState(mode = ChangeTopicsMode.DOCUMENT)
        lateinit var panel: ChangeTopicsPanel

        fun build() {
            panel = ChangeTopicsPanel(card, state, ChangeTopicActions({}, {}, refresh = { build() }))
        }
        build()
        assertEquals(page, panel.sectionCount)
        assertEquals(listOf("Show next 1 file"), linksAtEnd(panel))
        // A topic spanning every file reaches only down to the last built section, above the link.
        val rail = panel.railCardBounds(panel.railKeys.first())!!
        val last = panel.sectionBounds(page - 1)!!
        assertEquals(last.y + last.height, rail.y + rail.height)

        val built = panel
        assertTrue(clickLink(built, "Show next 1 file"))
        assertEquals(page + 1, panel.sectionCount)
        assertTrue(linksAtEnd(panel).isEmpty())
        // A rebuild for new summaries keeps the files loaded so far.
        card = TopicsCard(topics, ReviewSummaries(buildSummaryTree(files)), canRun = false)
        build()
        assertEquals(page + 1, panel.sectionCount)
        // A new search starts again at one page.
        state.summaryFilter = "src"
        build()
        assertEquals(page, panel.sectionCount)
        assertEquals(1, linksAtEnd(panel).size)
    }

    @Test
    fun testSmallDocumentsHaveNoMoreLink() {
        val files = diffs(3)
        val topics = files.fold(ReviewTopics(files)) { result, file -> result.assign(file.path, "Product>Feature") }
        val panel =
            ChangeTopicsPanel(
                TopicsCard(topics, ReviewSummaries(buildSummaryTree(files)), canRun = false),
                ChangeTopicsViewState(mode = ChangeTopicsMode.DOCUMENT),
                ChangeTopicActions({}, {}),
            )
        assertEquals(3, panel.sectionCount)
        assertTrue(linksAtEnd(panel).isEmpty())
    }

    @Test
    fun testSummariesDocumentPagesAndRevealsAFileBeyondThePage() {
        val files = List(page + 5) { CodeFile("pkg/f$it.kt", "/repo/pkg/f$it.kt", "fun f$it() {}\n") }
        val card = SummariesCard(ReviewSummaries(buildSummaryTree(files)), running = false, canRun = true)
        val state = ChangeSummariesViewState().apply { mode = dev.insight.review.ReviewSummariesMode.DOCUMENT }
        lateinit var panel: ChangeSummaryDocumentPanel

        fun build() {
            panel = ChangeSummaryDocumentPanel(card, state, ChangeSummaryActions({}, {}, {}, {}, refresh = { build() }))
        }
        build()
        assertEquals(page, panel.sectionCount)
        assertTrue(clickLink(panel.also { linksAtEnd(it) }, "Show next 5 files"))
        assertEquals(page + 5, panel.sectionCount)
        assertTrue(linksAtEnd(panel).isEmpty())

        val revealing = ChangeSummariesViewState().apply { mode = dev.insight.review.ReviewSummariesMode.DOCUMENT }
        val hidden = panel.files.last().path
        revealing.reveal = "file:$hidden"
        val revealed = ChangeSummaryDocumentPanel(card, revealing, ChangeSummaryActions({}, {}, {}, {}))
        assertNotNull(revealed.sectionBounds(panel.files.lastIndex))
    }

    @Test
    fun testFullSummaryAppearsOnlyWhileFileIsHoveredAndCanExceedSectionHeight() {
        val file = CodeFile("Entry.kt", "/repo/Entry.kt", "fun run() {}")
        val panel =
            StubDocumentPanel(listOf(file), mapOf(file.path to "A complete summary.\n".repeat(300))).apply {
                animated = false
                setSize(1600, 600)
            }
        val section = panel.sectionBounds(0)!!
        val idle = panel.preferredDocumentSize()
        assertNull(panel.shownNote())
        movePointer(panel, panel.screenOf(Point2D.Double(section.centerX, section.y + section.height - 2.0)))
        val note = panel.shownNote()!!
        assertEquals("summary:${file.path}", note.name)
        assertTrue(note.isVisible)
        assertTrue(note.height > section.height)
        // The note lies over the margin; the document keeps its layout.
        assertEquals(idle, panel.preferredDocumentSize())
        leavePointer(panel)
        assertNull(panel.shownNote())
    }

    @Test
    fun testHugePatchParsesOnlyThePaintedLines() {
        val lines = 100_000
        val view = PatchView("@@ -1,0 +1,$lines @@\n" + "+x\n".repeat(lines), 400, 1.0)
        assertEquals(PatchView.MAX_LINES, view.lineCount)
        assertEquals(lines + 1 - PatchView.MAX_LINES, view.hiddenLines)
        val unterminated = PatchView("@@ -1,0 +1,$lines @@\n" + "+x\n".repeat(lines - 1) + "+x", 400, 1.0)
        assertEquals(lines + 1 - PatchView.MAX_LINES, unterminated.hiddenLines)
        assertEquals(0, PatchView("@@ -1,0 +1,1 @@\n" + "+x\n".repeat(PatchView.MAX_LINES - 1), 400, 1.0).hiddenLines)
    }

    @Test
    fun testLongSourceIsAsWideAsItsLongestLine() {
        val long = "\tval longest = " + "x".repeat(300)
        val huge = SourceTextView("short\n".repeat(5_000) + long + "\n" + "short\n".repeat(10), 0, 1.0, digits = 6)
        val alone = SourceTextView(long + "\n", 0, 1.0, digits = 6)
        assertEquals(alone.preferredSize.width, huge.preferredSize.width)
        assertEquals(5_011, huge.lineCount)
    }
}
