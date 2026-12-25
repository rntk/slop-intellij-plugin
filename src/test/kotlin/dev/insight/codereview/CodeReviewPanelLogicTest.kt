package dev.insight.codereview

import dev.insight.model.CodeFile
import dev.insight.model.SkipReason
import dev.insight.model.SkippedFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.swing.tree.DefaultMutableTreeNode

class CodeReviewPanelLogicTest {
    private fun file(path: String) = CodeFile(path, "/p/$path", "")

    private fun outline(node: DefaultMutableTreeNode): List<String> =
        node.children().toList().flatMap { child ->
            child as DefaultMutableTreeNode
            val line =
                when (val entry = child.userObject) {
                    is FolderEntry -> "${entry.name}[${entry.path}]"
                    is ScopeFileEntry -> "${entry.path}[listed]"
                    else -> (entry as CodeFile).path
                }
            listOf(line) + outline(child).map { "  $it" }
        }

    @Test
    fun `tree lists folders before files in name order`() {
        val root = buildCodeFileTree(listOf(file("b.kt"), file("z/c.kt"), file("a/d.kt"), file("a/b/e.kt"), file("a.kt")), "")
        assertEquals(
            listOf("a[a]", "  b[a/b]", "    a/b/e.kt", "  a/d.kt", "z[z]", "  z/c.kt", "a.kt", "b.kt"),
            outline(root),
        )
    }

    @Test
    fun `scope folder is the invisible root and outside files keep their folders`() {
        val root = buildCodeFileTree(listOf(file("src/app/A.kt"), file("src/B.kt"), file("lib/C.kt")), "src")
        assertEquals(listOf("app[src/app]", "  src/app/A.kt", "lib[lib]", "  lib/C.kt", "src/B.kt"), outline(root))
    }

    @Test
    fun `an empty scope has an empty tree`() {
        assertEquals(0, buildCodeFileTree(emptyList(), "").childCount)
    }

    @Test
    fun `scope listing tree lists all paths with folder counts and sorting`() {
        val root =
            buildScopeListingTree(
                paths = listOf("src/b.kt", "src/a/one.kt", "src/a.kt", "tools/run.sh", "README.md"),
                base = "src",
            )
        assertEquals(
            listOf(
                "a[src/a]",
                "  src/a/one.kt[listed]",
                "tools[tools]",
                "  tools/run.sh[listed]",
                "README.md[listed]",
                "src/a.kt[listed]",
                "src/b.kt[listed]",
            ),
            outline(root),
        )
        val a = (root.getChildAt(0) as DefaultMutableTreeNode).userObject as FolderEntry
        assertEquals(FolderEntry("a", "src/a", loadedFiles = 0, listedFiles = 1), a)
        val tools = (root.getChildAt(1) as DefaultMutableTreeNode).userObject as FolderEntry
        assertEquals(FolderEntry("tools", "tools", loadedFiles = 0, listedFiles = 1), tools)
    }

    @Test
    fun `only paths under the root outside idea are reviewable`() {
        assertTrue(isReviewablePath("/p", "/p"))
        assertTrue(isReviewablePath("/p", "/p/src/A.kt"))
        assertFalse(isReviewablePath("/p", "/p-other/A.kt"))
        assertFalse(isReviewablePath("/p", "/p/.idea/workspace.xml"))
        assertFalse(isReviewablePath("/p", "/p/.idea"))
        assertTrue(isReviewablePath("/p", "/p/src/.ideas/A.kt"))
    }

    @Test
    fun `scope relative paths lead with the scope folder`() {
        assertEquals("src/a/B.kt", scopeRelativePath("src", "/p", "/p/a/B.kt"))
        assertEquals("a/B.kt", scopeRelativePath("", "/p", "/p/a/B.kt"))
        assertEquals("src", scopeRelativePath("src", "/p", "/p"))
    }

    @Test
    fun `skipped listing is capped with a count of the rest`() {
        val skipped = listOf(SkippedFile("a.bin", SkipReason.BINARY), SkippedFile("b.min.js", SkipReason.MINIFIED))
        assertEquals(listOf("a.bin — binary", "b.min.js — minified"), skippedListing(skipped, 2, 5))
        assertEquals(listOf("a.bin — binary", "… 4 more"), skippedListing(skipped, 5, 1))
        assertTrue(skippedListing(emptyList(), 0, 5).isEmpty())
        assertEquals("Skipped · 1,234", skippedToggleText(1234))
    }

    private val skippedRows =
        listOf(
            SkippedFile("big.txt", SkipReason.TOO_LARGE),
            SkippedFile("logo.png", SkipReason.BINARY),
            SkippedFile("app.min.js", SkipReason.MINIFIED),
        )

    @Test
    fun `a text file row maps to its skipped file`() {
        val rows = skippedListing(skippedRows, 5, 3)
        assertEquals(skippedRows[0], skippedFileAtRow(skippedRows, rows, 0))
        assertEquals(skippedRows[2], skippedFileAtRow(skippedRows, rows, 2))
    }

    @Test
    fun `binary files the more row and rows outside the list have no context`() {
        val rows = skippedListing(skippedRows, 5, 3)
        for (row in listOf(1, 3, -1, 9)) assertNull("row $row", skippedFileAtRow(skippedRows, rows, row))
    }

    @Test
    fun `status line counts files skipped files and parts`() {
        val big = codeFile("src/lib/Big.kt", largeSource(300))
        val small = (1..31).map { codeFile("src/app/F$it.kt", "fun f$it() = $it\n") }
        val loaded =
            codeSnapshot(*(small + big).toTypedArray()).copy(
                skipped = listOf(SkippedFile("src/a.png", SkipReason.BINARY), SkippedFile("src/z.kt", SkipReason.MINIFIED)),
            )
        assertEquals("32 files · 2 skipped · 1 large file split into ${big.chunks.size} parts", codeStatusText(loaded))
    }
}
