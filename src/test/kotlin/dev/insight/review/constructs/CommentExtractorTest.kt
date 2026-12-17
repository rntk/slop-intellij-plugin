package dev.insight.review.constructs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CommentExtractorTest {
    @Test
    fun `commentSummary strips line and doc delimiters`() {
        assertEquals("TODO: handle timeout", commentSummary("// TODO: handle timeout"))
        assertEquals("First line of block", commentSummary("/* First line of block\n * second line */"))
        assertEquals("Computes the result.", commentSummary("/**\n * Computes the result.\n * @return value\n */"))
        assertEquals("Rust doc line", commentSummary("/// Rust doc line\n/// more details"))
        assertEquals("Python comment", commentSummary("# Python comment"))
        assertEquals("Module docstring.", commentSummary("\"\"\"\nModule docstring.\n\"\"\""))
        assertEquals("XML section", commentSummary("<!-- XML section -->"))
    }

    @Test
    fun `commentSummary falls back to raw line for empty or divider comments`() {
        assertEquals("//", commentSummary("//"))
        assertEquals("----", commentSummary("// ----"))
        assertEquals("/* */", commentSummary("/* */"))
    }

    @Test
    fun `commentSummary collapses whitespace and truncates long lines`() {
        val longText = "//   " + "word ".repeat(25)
        val summary = commentSummary(longText)
        assertEquals(90, summary.length)
        assertTrue(summary.endsWith("…"))
        assertTrue(!summary.contains("  "))
    }
}
