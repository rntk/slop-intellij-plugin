package dev.insight.diff

import dev.insight.model.ReviewFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.swing.tree.DefaultMutableTreeNode

class DiffReviewPanelLogicTest {
    private fun file(
        path: String,
        fingerprint: String = "fp-$path",
    ) = ReviewFile(path, "/p/$path", null, "modified", "", fingerprint)

    @Test
    fun `tree nests folders once and returns the selected file nodes`() {
        val files = listOf(file("src/a/A.kt"), file("src/a/B.kt"), file("src/C.kt"), file("README.md"))
        val (root, selected) = buildDiffFileTree(files, setOf("src/a/B.kt", "README.md", "missing"))
        assertEquals("Changes", root.userObject)
        assertEquals(2, root.childCount)
        val src = root.getChildAt(0) as DefaultMutableTreeNode
        assertEquals("src", src.userObject)
        assertEquals(2, src.childCount)
        val a = src.getChildAt(0) as DefaultMutableTreeNode
        assertEquals("a", a.userObject)
        assertEquals(2, a.childCount)
        assertEquals(listOf("src/a/B.kt", "README.md"), selected.map { (it.userObject as ReviewFile).path })
        assertEquals(
            listOf("Changes", "src", "a"),
            selected[0].path.dropLast(1).map { (it as DefaultMutableTreeNode).userObject.toString() },
        )
    }

    @Test
    fun `empty change list gives an empty tree`() {
        val (root, selected) = buildDiffFileTree(emptyList(), setOf("x"))
        assertEquals(0, root.childCount)
        assertTrue(selected.isEmpty())
    }

    @Test
    fun `same change needs the same path and content`() {
        assertTrue(isSameChange(file("a.kt"), file("a.kt")))
        assertFalse(isSameChange(file("a.kt"), file("a.kt", "other")))
        assertFalse(isSameChange(file("a.kt"), file("b.kt", "fp-a.kt")))
    }

    @Test
    fun `a whole change is covered only by the same files in any order`() {
        val target = changeIdentity(listOf(file("a.kt"), file("b.kt")))
        assertTrue(coversChange(listOf(file("b.kt"), file("a.kt")), target))
        assertFalse(coversChange(listOf(file("a.kt")), target))
        assertFalse(coversChange(listOf(file("a.kt"), file("b.kt", "changed")), target))
        assertFalse(coversChange(emptyList(), emptySet()))
    }

    @Test
    fun `the canvas status counts pending and unanalyzed files`() {
        assertEquals("Opened 3 related changed files on canvas", diffCanvasOpenedText(3, pending = 0, unavailable = 0))
        assertEquals(
            "Opened 3 of 8 related changed files on canvas (load more on the canvas) · 2 files could not be analyzed " +
                "(missing, unsupported, or different from the reviewed source)",
            diffCanvasOpenedText(3, pending = 5, unavailable = 2),
        )
    }

    @Test
    fun `loaded status counts what the review leaves out`() {
        val files = listOf(file("a.kt"), file("b.kt").copy(textOmitted = true))
        val untracked = listOf(UntrackedFile("in.kt", "/p/in.kt"), UntrackedFile("out.kt", "/p/out.kt"))
        val snapshot = ReviewSnapshot(files, untracked)
        assertEquals(
            "2 files · 1 untracked outside review · 1 patch only (large change) · 3 outdated notes removed",
            diffLoadedText(snapshot, workingTree = true, included = setOf("/p/in.kt"), removedNotes = 3),
        )
        assertEquals(
            "0 files · ${ReviewComparison().summary}",
            diffLoadedText(ReviewSnapshot(emptyList(), untracked), workingTree = false, included = emptySet(), removedNotes = 0),
        )
    }
}
