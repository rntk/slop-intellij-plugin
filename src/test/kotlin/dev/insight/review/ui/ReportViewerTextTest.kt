package dev.insight.review.ui

import dev.insight.linkedtext.ReferencedFile
import dev.insight.linkedtext.RenderedReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportViewerTextTest {
    private fun rendered(
        links: Int = 0,
        files: Int = 0,
        ambiguous: Int = 0,
        truncated: Boolean = false,
    ) = RenderedReport(
        html = "",
        links =
            List(links) {
                dev.insight.linkedtext.ReportLink(it, "x", dev.insight.linkedtext.ReportTargetKind.FILE, listOf("a"))
            },
        referencedFiles = List(files) { ReferencedFile("f$it", 1, false) },
        ambiguousCount = ambiguous,
        truncated = truncated,
        isPlainText = false,
    )

    @Test fun `empty list text follows indexing progress`() {
        assertEquals("Scanning project files…", reportFileListEmptyText(indexLoaded = false, anyReportFiles = true))
        assertEquals("No .md, .txt, or .log files found in the project", reportFileListEmptyText(true, false))
        assertEquals("No matching report files", reportFileListEmptyText(true, true))
    }

    @Test fun `filter trims and ignores case`() {
        val files = listOf("docs/Notes.md", "src/a.txt")
        assertEquals(files, filterReportFiles(files, "   "))
        assertEquals(listOf("docs/Notes.md"), filterReportFiles(files, " notes "))
        assertTrue(filterReportFiles(files, "zzz").isEmpty())
    }

    @Test fun `selection index keeps previous entry or falls back to first`() {
        val matches = listOf("a", "b", "c")
        assertEquals(2, reportFileSelectionIndex(matches, "c"))
        assertEquals(0, reportFileSelectionIndex(matches, "missing"))
        assertEquals(0, reportFileSelectionIndex(matches, null))
    }

    @Test fun `review scope uses index scope or review files`() {
        assertFalse(isLinkInReviewScope(null, setOf("a"), listOf("a")))
        assertTrue(isLinkInReviewScope("a", setOf("a"), emptyList()))
        assertTrue(isLinkInReviewScope("a", null, listOf("a")))
        assertFalse(isLinkInReviewScope("a", setOf("b"), listOf("c")))
    }

    @Test fun `status text covers empty loading and ready states`() {
        assertEquals("custom", reportStatusText("custom", rendered(), true, false, 0))
        assertTrue(reportStatusText(null, null, false, false, 3).startsWith("3 project report files"))
        assertEquals("Loading report…", reportStatusText(null, null, true, true, 0))
        assertEquals("Ready", reportStatusText(null, null, true, false, 0))
    }

    @Test fun `status text pluralizes and flags ambiguity and truncation`() {
        val one = reportStatusText(null, rendered(links = 1, files = 1), true, false, 0)
        assertTrue(one.startsWith("1 link across 1 file · "))
        val many = reportStatusText(null, rendered(links = 2, files = 3, ambiguous = 1, truncated = true), true, false, 0)
        assertTrue(many.startsWith("2 links across 3 files (1 ambiguous) · Truncated · "))
    }

    @Test fun `raw mode honors override then source hints`() {
        assertTrue(isRawReportMode(true, null, null))
        assertFalse(isRawReportMode(false, ReportSource.ProjectFile("a.log"), null))
        assertFalse(isRawReportMode(null, null, null))
        assertFalse(isRawReportMode(null, ReportSource.ProjectFile("notes.md"), null))
        assertTrue(isRawReportMode(null, ReportSource.ProjectFile("out.log"), null))
        assertFalse(isRawReportMode(null, ReportSource.ProjectFile("out.log"), "# Heading"))
        assertTrue(isRawReportMode(null, ReportSource.PastedText("p", "# Heading"), "plain text"))
        assertFalse(isRawReportMode(null, ReportSource.PastedText("p", "# Heading"), null))
    }
}
