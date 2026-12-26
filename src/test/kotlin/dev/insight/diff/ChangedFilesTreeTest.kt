package dev.insight.diff

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.model.ReviewFile
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

@Suppress("ktlint:standard:function-naming")
class ChangedFilesTreeTest : BasePlatformTestCase() {
    private val opened = mutableListOf<String>()
    private var selections = 0
    private val tree by lazy { ChangedFilesTree(onSelection = { selections++ }, onOpen = { opened += it.path }) }

    private fun file(path: String) = ReviewFile(path, "/project/$path", null, "modified", "", "fp-$path")

    private fun node(matches: (Any?) -> Boolean) =
        TreePath(
            (tree.model.root as DefaultMutableTreeNode)
                .depthFirstEnumeration()
                .toList()
                .filterIsInstance<DefaultMutableTreeNode>()
                .single { matches(it.userObject) }
                .path,
        )

    private fun folder(name: String) = node { it == name }

    private fun fileNode(path: String) = node { (it as? ReviewFile)?.path == path }

    fun `test selection lists entries as selected and paths of the files they cover`() {
        tree.showFiles(listOf(file("src/a.kt"), file("src/nested/b.kt"), file("README.md")))
        assertNull(tree.selectedFile())
        assertTrue(tree.selectedEntries().isEmpty())

        tree.selectionPaths = arrayOf(folder("nested"), fileNode("README.md"))
        assertEquals(setOf("src/nested", "README.md"), tree.selectedEntries().toSet())
        assertEquals(setOf("src/nested/b.kt", "README.md"), tree.selectedPaths().toSet())

        tree.selectionPath = fileNode("src/a.kt")
        assertEquals("src/a.kt", tree.selectedFile()?.path)
    }

    fun `test new files keep the selected files and the expanded folders that remain`() {
        tree.showFiles(listOf(file("src/a.kt"), file("src/nested/b.kt"), file("old/c.kt")))
        tree.expandPath(folder("src"))
        tree.expandPath(folder("old"))
        tree.selectionPaths = arrayOf(fileNode("src/a.kt"), fileNode("old/c.kt"))
        val before = selections

        tree.showFiles(listOf(file("new/d.kt"), file("src/a.kt"), file("src/nested/b.kt")))

        assertTrue(tree.isExpanded(folder("src")))
        assertFalse(tree.isExpanded(folder("nested")))
        assertFalse(tree.isExpanded(folder("new")))
        assertEquals(listOf("src/a.kt"), tree.selectedPaths())
        assertTrue("The restored selection is announced", selections > before)
    }

    fun `test Enter opens a file and folds or unfolds a folder`() {
        tree.showFiles(listOf(file("src/a.kt")))
        val enter = tree.actionMap["showDiff"]

        tree.selectionPath = folder("src")
        enter.actionPerformed(null)
        assertTrue(tree.isExpanded(folder("src")))
        assertTrue(opened.isEmpty())

        tree.selectionPath = fileNode("src/a.kt")
        enter.actionPerformed(null)
        assertEquals(listOf("src/a.kt"), opened)
    }
}
