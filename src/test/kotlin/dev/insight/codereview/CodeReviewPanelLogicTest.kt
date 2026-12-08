package dev.insight.codereview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.swing.tree.DefaultMutableTreeNode

class CodeReviewPanelLogicTest {
    private fun file(path: String) = CodeFile(path, "/p/$path", "")

    private fun outline(node: DefaultMutableTreeNode): List<String> =
        node.children().toList().flatMap { child ->
            child as DefaultMutableTreeNode
            val line = child.userObject.let { if (it is FolderEntry) "${it.name}[${it.path}]" else (it as CodeFile).path }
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
}
