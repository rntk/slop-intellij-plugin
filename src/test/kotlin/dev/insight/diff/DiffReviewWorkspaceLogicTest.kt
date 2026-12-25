package dev.insight.diff

import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextScopeKind
import dev.insight.diff.walk.WalkScope
import dev.insight.diff.walk.WalkedFixture
import dev.insight.model.ReviewFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun `only a pick of lines keeps them as the scope's hint`() {
        fun picked(
            kind: ContextScopeKind,
            label: String,
            side: SourceSide = SourceSide.BEFORE,
        ) = pickedWalkScope(CodeContext(kind, label, "src/a.kt", null, 3..5, side, ""), "src/a.kt", listOf("src/a.kt#1"))

        assertEquals(
            WalkScope("Line 3 · a.kt", listOf("src/a.kt#1"), path = "src/a.kt", lines = 3..5, before = true),
            picked(ContextScopeKind.LINE, "Line 3"),
        )
        assertEquals(
            WalkScope("Hunk · a.kt", listOf("src/a.kt#1"), path = "src/a.kt"),
            picked(ContextScopeKind.HUNK, "Hunk"),
        )
        assertEquals("Diff of a.kt", picked(ContextScopeKind.FILE_DIFF, "Diff of a.kt", SourceSide.AFTER).label)
    }

    @Test
    fun `an unfinished walkthrough gives no first answer for a part`() {
        val scope = WalkScope("part", listOf(WalkedFixture.DECL))
        assertNull(walkthroughFromWhole(null, scope))
        assertNull(walkthroughFromWhole(WalkedFixture.running, scope))
        val part = walkthroughFromWhole(WalkedFixture.finished, scope)!!
        assertEquals(scope, part.scope)
        assertEquals(1, part.warnings.size)
        assertTrue(part.warnings.single().startsWith("Taken from the walkthrough of the whole change, up to ${scope.hops} links"))
    }
}
