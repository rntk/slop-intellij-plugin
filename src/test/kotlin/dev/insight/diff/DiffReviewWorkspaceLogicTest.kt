package dev.insight.diff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val focused = diffScopeLabel(4, "HEAD", "Auth")
        for (part in listOf("4 files", "HEAD", "Focus: Auth")) assertTrue("$part in $focused", part in focused)
        assertFalse("Focus" in diffScopeLabel(4, "HEAD", null))
        assertTrue("· 1 file ·" in diffScopeLabel(1, "HEAD", null))
        assertTrue("· 3 files ·" in diffScopeLabel(3, "HEAD", null))
    }
}
