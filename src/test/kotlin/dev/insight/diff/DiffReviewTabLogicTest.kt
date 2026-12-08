package dev.insight.diff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffReviewTabLogicTest {
    private fun file(
        path: String,
        status: String = "modified",
    ) = ReviewFile(path, "/p/$path", null, status, "", "fp-$path")

    private val files = listOf(file("a.kt"), file("b.kt", "untracked"))

    @Test
    fun `unknown paths affect every tab and empty ones none`() {
        assertTrue(diffAffectedBy(null, setOf("x.kt"), files))
        assertFalse(diffAffectedBy(emptySet(), null, files))
    }

    @Test
    fun `known paths affect an unscoped tab or one that holds them`() {
        assertTrue(diffAffectedBy(setOf("/elsewhere"), null, files))
        assertTrue(diffAffectedBy(setOf("a.kt"), setOf("a.kt"), emptyList()))
        assertTrue(diffAffectedBy(setOf("/p/b.kt"), setOf("a.kt"), files))
        assertFalse(diffAffectedBy(setOf("/other/c.kt"), setOf("a.kt"), files))
    }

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
    fun `scope label names the scope comparison and focus`() {
        assertEquals("Scope: All changes · 4 files · HEAD", diffScopeLabel(null, 4, "HEAD", null))
        assertEquals("Scope: 2 files · 4 currently changed · HEAD · Focus: Auth", diffScopeLabel(setOf("a", "b"), 4, "HEAD", "Auth"))
    }

    @Test
    fun `scope tooltip lists sorted scoped files`() {
        assertEquals("HEAD\n/repo\nFollows all files in the selected diff.", diffScopeTooltip("HEAD", "/repo", null))
        assertEquals("HEAD\n\na\nb", diffScopeTooltip("HEAD", null, setOf("b", "a")))
    }
}
