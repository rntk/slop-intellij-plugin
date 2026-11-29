package dev.insight.review.errors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorHandlingModelTest {
    @Test
    fun `LineMapper maps offsets across empty lines and CRLF`() {
        val text = "first\r\n\r\nthird line\nfourth"
        val mapper = LineMapper(text)
        assertEquals(1, mapper.line(0))
        assertEquals(1, mapper.line(5))
        assertEquals(2, mapper.line(7))
        assertEquals(3, mapper.line(text.indexOf("third")))
        assertEquals(4, mapper.line(text.indexOf("fourth")))
        assertEquals(4, mapper.line(text.length + 10))
    }

    @Test
    fun `deduplicateAndSort orders by line and kind while keeping distinct kinds on same span`() {
        val r1 = ErrorHandlingRange(10, 12, ErrorHandlingKind.TRY_CATCH, "try / catch", "try {")
        val r2 = ErrorHandlingRange(10, 12, ErrorHandlingKind.TRY_CATCH, "dup", "try {")
        val r3 = ErrorHandlingRange(10, 12, ErrorHandlingKind.THROW_RAISE, "throw", "throw e;")
        val r4 = ErrorHandlingRange(3, 3, ErrorHandlingKind.ASSERTION, "assert", "assert(ok)")

        val result = deduplicateAndSort(listOf(r1, r2, r3, r4))
        assertEquals(listOf(r4, r1, r3), result)
    }

    @Test
    fun `ErrorHandlingReport filtered prunes empty files and respects kind and changedOnly`() {
        val f1 = FileErrorHandling(
            path = "src/a/One.kt",
            absolutePath = "/p/src/a/One.kt",
            ranges = listOf(
                ErrorHandlingRange(5, 8, ErrorHandlingKind.TRY_CATCH, "try / catch", "try {", inDiff = false),
                ErrorHandlingRange(12, 12, ErrorHandlingKind.THROW_RAISE, "throw", "throw x", inDiff = true),
            ),
        )
        val f2 = FileErrorHandling(
            path = "src/b/Two.go",
            absolutePath = "/p/src/b/Two.go",
            ranges = listOf(
                ErrorHandlingRange(20, 22, ErrorHandlingKind.ERROR_CHECK, "if err != nil", "if err != nil {", inDiff = false),
            ),
        )
        val report = ErrorHandlingReport(listOf(f1, f2), totalFilesScanned = 3, unsupportedFiles = 1)
        assertEquals(3, report.totalRanges)
        assertEquals(2, report.filesWithErrors.size)

        val throwsOnly = report.filtered(kind = ErrorHandlingKind.THROW_RAISE)
        assertEquals(1, throwsOnly.totalRanges)
        assertEquals(listOf("src/a/One.kt"), throwsOnly.filesWithErrors.map { it.path })

        val changedOnly = report.filtered(changedOnly = true)
        assertEquals(1, changedOnly.totalRanges)
        assertEquals(12, changedOnly.filesWithErrors.single().ranges.single().startLine)

        val none = report.filtered(kind = ErrorHandlingKind.PANIC_RECOVER, changedOnly = true)
        assertEquals(0, none.totalRanges)
        assertTrue(none.filesWithErrors.isEmpty())
    }

    @Test
    fun `buildErrorHandlingTree compacts single-child directories`() {
        val f1 = FileErrorHandling(
            path = "src/main/kotlin/a/One.kt",
            absolutePath = "",
            ranges = listOf(ErrorHandlingRange(1, 1, ErrorHandlingKind.THROW_RAISE, "throw", "throw")),
        )
        val f2 = FileErrorHandling(
            path = "src/main/kotlin/b/Two.kt",
            absolutePath = "",
            ranges = listOf(ErrorHandlingRange(2, 2, ErrorHandlingKind.TRY_CATCH, "try", "try")),
        )
        val tree = buildErrorHandlingTree(listOf(f1, f2))
        assertEquals(1, tree.size)
        val rootDir = tree.single() as ErrorDirectoryNode
        assertEquals("src/main/kotlin", rootDir.label)
        assertEquals(2, rootDir.rangeCount)
        assertEquals(listOf("a", "b"), rootDir.children.map { it.label })
    }

    @Test
    fun `extractSnippet clamps context at start and end of file`() {
        val source = (1..12).joinToString("\n") { "line $it" } + "\n"
        val top = extractSnippet(source, startLine = 2, endLine = 3, contextLines = 5)
        assertEquals(1, top.firstLine)
        assertEquals(8, top.lastLine)
        assertEquals(2, top.highlightStartLine)
        assertEquals(3, top.highlightEndLine)
        assertTrue(top.text.startsWith("line 1\nline 2"))

        val bottom = extractSnippet(source, startLine = 10, endLine = 11, contextLines = 5)
        assertEquals(5, bottom.firstLine)
        assertEquals(12, bottom.lastLine)
        assertTrue(bottom.text.endsWith("line 12"))
    }
}
