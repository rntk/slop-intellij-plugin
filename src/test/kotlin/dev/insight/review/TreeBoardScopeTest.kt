package dev.insight.review

import dev.insight.codereview.CodeFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeBoardScopeTest {
    private fun file(path: String) = CodeFile(path, "/repo/$path", "1\n2\n")

    private val chart =
        ReviewLineChart(
            buildSummaryTree(
                listOf(
                    file("src/a.kt"),
                    file("src/nested/b.kt"),
                    file("src/nested/c.kt"),
                    file("docs/readme.md"),
                ),
            ),
        )

    private fun TreeBoardScope.rows() = board.nodes.map { it.entry.path }

    private fun TreeBoardScope.entry(path: String) = board.nodes[board.indexOf(path)].entry

    @Test fun `shows every row until unviewed filtering hides viewed files and emptied folders`() {
        val scope = TreeBoardScope(chart, viewed = setOf("docs/readme.md", "src/nested/b.kt"))
        assertEquals(
            listOf("", "src", "src/nested", "src/nested/b.kt", "src/nested/c.kt", "src/a.kt", "docs", "docs/readme.md"),
            scope.rows(),
        )
        scope.showOnlyUnviewed(true)
        assertTrue(scope.rebuild())
        assertEquals(listOf("", "src", "src/nested", "src/nested/c.kt", "src/a.kt"), scope.rows())
        assertFalse(scope.noUnviewedFiles)
        // Marking the last unviewed files leaves an empty scope.
        assertTrue(scope.viewed(setOf("src/a.kt", "src/nested/b.kt", "src/nested/c.kt", "docs/readme.md")))
        scope.rebuild()
        assertTrue(scope.noUnviewedFiles)
    }

    @Test fun `the cursor falls back to the nearest shown ancestor when its file is marked viewed`() {
        val scope = TreeBoardScope(chart, showOnlyUnviewed = true)
        assertTrue(scope.viewed(setOf("src/nested/c.kt")))
        scope.rebuild()
        assertEquals(scope.board.indexOf("src/nested"), scope.cursorIndexFor("src/nested/c.kt"))
        scope.viewed(setOf("src/nested/b.kt", "src/nested/c.kt"))
        scope.rebuild()
        assertEquals(scope.board.indexOf("src"), scope.cursorIndexFor("src/nested/c.kt"))
        // Without filtering a vanished row falls back to the first row.
        val plain = TreeBoardScope(chart)
        assertEquals(0, plain.cursorIndexFor("src/gone.kt"))
        assertEquals(-1, plain.cursorIndexFor(null))
    }

    @Test fun `viewed marks rebuild the rows only while filtering by them`() {
        val scope = TreeBoardScope(chart)
        assertFalse(scope.viewed(setOf("src/a.kt")))
        assertFalse(scope.viewed(setOf("src/a.kt")))
        scope.showOnlyUnviewed(true)
        assertTrue(scope.viewed(setOf("src/a.kt", "docs/readme.md")))
    }

    @Test fun `a folder Viewed action reaches files beneath folded directories`() {
        val scope = TreeBoardScope(chart, collapsed = setOf("src/nested"))
        assertFalse("src/nested/b.kt" in scope.rows())
        assertEquals(setOf("src/a.kt", "src/nested/b.kt", "src/nested/c.kt"), scope.viewedTargets(scope.entry("src")).toSet())
        assertEquals(listOf("src/a.kt"), scope.viewedTargets(scope.entry("src/a.kt")))
        scope.viewed(setOf("src/a.kt", "src/nested/b.kt"))
        assertFalse(scope.isViewed(scope.entry("src")))
        scope.viewed(setOf("src/a.kt", "src/nested/b.kt", "src/nested/c.kt"))
        assertTrue(scope.isViewed(scope.entry("src")))
        assertTrue(scope.isViewed(scope.entry("src/nested")))
    }

    @Test fun `a folder Viewed action under unviewed filtering also reaches its hidden viewed files`() {
        val scope = TreeBoardScope(chart, showOnlyUnviewed = true, viewed = setOf("src/nested/b.kt"))
        assertEquals(setOf("src/a.kt", "src/nested/b.kt", "src/nested/c.kt"), scope.viewedTargets(scope.entry("src")).toSet())
        // Every shown folder still holds an unviewed file.
        assertFalse(scope.isViewed(scope.entry("src/nested")))
    }

    @Test fun `focus limits rows and folder actions to linked files, with its own folds`() {
        val scope = TreeBoardScope(chart, collapsed = setOf("docs"))
        scope.focus(setOf("src/a.kt", "src/nested/c.kt"))
        scope.rebuild()
        assertTrue(scope.focused)
        assertEquals(listOf("", "src", "src/nested", "src/nested/c.kt", "src/a.kt"), scope.rows())
        assertEquals(setOf("src/a.kt", "src/nested/c.kt"), scope.viewedTargets(scope.entry("src")).toSet())
        assertEquals(TreeBoardScope.FoldChange("src/nested"), scope.toggleCollapsed("src/nested", "src/nested/c.kt"))
        scope.rebuild()
        assertEquals(setOf("src/nested"), scope.activeCollapsed)
        assertEquals(setOf("docs"), scope.collapsed)
        // Leaving focus restores the reader's folds; entering again starts unfolded.
        scope.focus(null)
        scope.rebuild()
        assertEquals(setOf("docs"), scope.activeCollapsed)
        assertFalse("docs/readme.md" in scope.rows())
        scope.focus(setOf("src/a.kt"))
        assertEquals(emptySet<String>(), scope.activeCollapsed)
    }

    @Test fun `focus combined with unviewed filtering hides viewed linked files`() {
        val scope = TreeBoardScope(chart, showOnlyUnviewed = true, viewed = setOf("src/a.kt"))
        scope.focus(setOf("src/a.kt", "src/nested/c.kt"))
        scope.rebuild()
        assertEquals(listOf("", "src", "src/nested", "src/nested/c.kt"), scope.rows())
        assertEquals(1, scope.hiddenOutsideFolds(setOf("src/a.kt", "src/nested/c.kt")))
    }

    @Test fun `fold all moves the cursor to its top-level directory and unfold all keeps it`() {
        val scope = TreeBoardScope(chart)
        val fold = scope.foldAll("src/nested/b.kt")
        assertEquals(TreeBoardScope.FoldChange("src"), fold)
        scope.rebuild()
        assertEquals(listOf("", "src", "docs"), scope.rows())
        assertNull(scope.foldAll("src"))
        assertEquals(TreeBoardScope.FoldChange("src"), scope.unfoldAll("src"))
        scope.rebuild()
        assertNull(scope.unfoldAll("src"))
    }

    @Test fun `fold all under unviewed filtering keeps folds of hidden directories`() {
        val scope = TreeBoardScope(chart, collapsed = setOf("docs"), showOnlyUnviewed = true, viewed = setOf("docs/readme.md"))
        assertNotNull(scope.foldAll(null))
        assertTrue("docs" in scope.collapsed)
        assertTrue("src" in scope.collapsed)
    }

    @Test fun `toggling a file or unknown row is not a fold`() {
        val scope = TreeBoardScope(chart)
        assertNull(scope.toggleCollapsed("src/a.kt", null))
        assertNull(scope.toggleCollapsed("missing", null))
        assertEquals(TreeBoardScope.FoldChange("src/a.kt"), scope.toggleCollapsed("docs", "src/a.kt"))
    }
}
