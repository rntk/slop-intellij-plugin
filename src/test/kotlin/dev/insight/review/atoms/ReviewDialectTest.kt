package dev.insight.review.atoms

import dev.insight.codereview.CodeFile
import dev.insight.diff.ReviewFile
import dev.insight.review.evidenceText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewDialectTest {
    private val diffFile = ReviewFile("src/A.kt", "/repo/src/A.kt", null, "modified", "@@ -1 +1 @@\n-a\n+b", "f1")
    private val codeFile = CodeFile("src/A.kt", "/repo/src/A.kt", "fun a() = 1\n")

    @Test
    fun `evidenceText returns patch for PatchSource and text otherwise`() {
        assertEquals("@@ -1 +1 @@\n-a\n+b", diffFile.evidenceText)
        assertEquals("fun a() = 1\n", codeFile.evidenceText)
    }

    @Test
    fun `dialect extensions map hunk and patch sources to DIFF and code to CODE`() {
        assertEquals(ReviewDialect.DIFF, AtomKind.HUNK.dialect)
        assertEquals(ReviewDialect.CODE, AtomKind.DECLARATION.dialect)
        assertEquals(ReviewDialect.CODE, AtomKind.FILE.dialect)
        assertEquals(ReviewDialect.CODE, AtomKind.REST.dialect)
        assertEquals(ReviewDialect.DIFF, diffFile.dialect)
        assertEquals(ReviewDialect.CODE, codeFile.dialect)

        val diffAtom = ReviewAtom("src/A.kt#1", "src/A.kt", AtomKind.HUNK, "Hunk 1", 1..1, "+b")
        val codeAtom = ReviewAtom("src/A.kt#a:1", "src/A.kt", AtomKind.DECLARATION, "a", 1..1, "fun a() = 1")
        assertEquals(ReviewDialect.DIFF, diffAtom.dialect)
        assertEquals(ReviewDialect.CODE, codeAtom.dialect)
        assertEquals(ReviewDialect.DIFF, AtomUnit.of(listOf(diffAtom)).dialect)
        assertEquals(ReviewDialect.CODE, AtomUnit.of(listOf(codeAtom)).dialect)
    }

    @Test
    fun `readOn formats tool arguments for each dialect`() {
        assertEquals(
            "read it with read_diff_files (path src/A.kt).",
            ReviewDialect.DIFF.readOn("src/A.kt", line = 1, offset = 0),
        )
        assertEquals(
            "read it with read_diff_files (path src/A.kt, offset 42).",
            ReviewDialect.DIFF.readOn("src/A.kt", line = 3, offset = 42),
        )
        assertEquals(
            "read it with read_code (path src/A.kt, start_line 12).",
            ReviewDialect.CODE.readOn("src/A.kt", line = 12, offset = 42),
        )
    }

    @Test
    fun `mergeQuestion formats the pair ref for each dialect`() {
        val diffQuestion = ReviewDialect.DIFF.mergeQuestion("merge_1")
        assertTrue(diffQuestion.contains("diff hunks"))
        assertTrue(diffQuestion.contains("`merge_1`"))

        val codeQuestion = ReviewDialect.CODE.mergeQuestion("merge_2")
        assertTrue(codeQuestion.contains("pieces of code"))
        assertTrue(codeQuestion.contains("`merge_2`"))
    }

    @Test
    fun `prompts load non-empty system and policy text for both dialects`() {
        assertTrue(ReviewDialect.DIFF.summarySystemPrompt.isNotBlank())
        assertTrue(ReviewDialect.CODE.summarySystemPrompt.isNotBlank())
        assertFalse(ReviewDialect.DIFF.summarySystemPrompt == ReviewDialect.CODE.summarySystemPrompt)

        assertTrue(ReviewDialect.DIFF.chatPolicyPrompt().contains("search_diff"))
        assertTrue(ReviewDialect.CODE.chatPolicyPrompt().contains("search_code"))
    }
}
