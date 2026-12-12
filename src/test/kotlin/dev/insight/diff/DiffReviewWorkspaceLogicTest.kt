package dev.insight.diff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffReviewWorkspaceLogicTest {
    private fun file(
        path: String,
        status: String = "modified",
    ) = ReviewFile(path, "/p/$path", null, status, "", "fp-$path")

    private val files = listOf(file("a.kt"), file("b.kt", "untracked"))

    @Test
    fun `line stats wait for counted words`() {
        assertTrue(diffLineStats(null).isEmpty())
        val counted = WordChanges(emptyList(), 0, 0, ChangedLineCounts(deleted = 1200, added = 3))
        assertEquals(listOf("+3" to "added", "−1,200" to "deleted"), diffLineStats(counted).map { it.value to it.label })
    }

    @Test
    fun `source stats count files and included untracked ones`() {
        assertEquals(listOf("2" to "files", "1" to "untracked included"), diffSourceStats(files).map { it.value to it.label })
        assertEquals(listOf("1" to "file"), diffSourceStats(listOf(file("a.kt"))).map { it.value to it.label })
    }

    @Test
    fun `scope label names the changed files, comparison and focus`() {
        assertEquals("Scope: All changes · 4 files · HEAD", diffScopeLabel(4, "HEAD", null))
        assertEquals("Scope: All changes · 4 files · HEAD · Focus: Auth", diffScopeLabel(4, "HEAD", "Auth"))
    }

    @Test
    fun `scope tooltip names the comparison and repository`() {
        assertEquals("HEAD\n/repo", diffScopeTooltip("HEAD", "/repo"))
        assertEquals("HEAD\n", diffScopeTooltip("HEAD", null))
    }
}
