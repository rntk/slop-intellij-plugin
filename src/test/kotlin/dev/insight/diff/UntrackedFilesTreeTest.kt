package dev.insight.diff

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import javax.swing.tree.TreePath

@Suppress("ktlint:standard:function-naming")
class UntrackedFilesTreeTest : BasePlatformTestCase() {
    fun `test untracked tree groups paths toggles folders and retains collapsed folders on refresh`() {
        val included = linkedSetOf("/project/src/a.kt")
        var changes = 0
        val tree =
            UntrackedFilesTree { file, selected ->
                changes++
                if (selected) included += file.absolutePath else included -= file.absolutePath
            }
        val files =
            listOf(
                UntrackedFile("src/a.kt", "/project/src/a.kt"),
                UntrackedFile("src/nested/b.kt", "/project/src/nested/b.kt"),
                UntrackedFile("README.md", "/project/README.md"),
            )

        fun folder(name: String) =
            (tree.model.root as com.intellij.ui.CheckedTreeNode)
                .depthFirstEnumeration()
                .toList()
                .filterIsInstance<com.intellij.ui.CheckedTreeNode>()
                .single { it.userObject == name }
        tree.showFiles(files, included)
        assertEquals(0, changes)
        val src = folder("src")
        assertEquals(2, src.childCount)
        assertFalse(tree.isExpanded(TreePath(src.path)))
        assertFalse(tree.isExpanded(TreePath(folder("nested").path)))
        assertSame(src, folder("nested").parent)
        tree.setNodeState(src, true)
        assertEquals(files.take(2).map { it.absolutePath }.toSet(), included)
        tree.setNodeState(src, false)
        assertTrue(included.isEmpty())
        tree.expandPath(TreePath(src.path))
        val previousChanges = changes
        tree.showFiles(
            files + UntrackedFile("src/new.kt", "/project/src/new.kt") + UntrackedFile("other/c.kt", "/project/other/c.kt"),
            included,
        )
        assertEquals(previousChanges, changes)
        assertTrue(tree.isExpanded(TreePath(folder("src").path)))
        assertFalse(tree.isExpanded(TreePath(folder("nested").path)))
        assertFalse(tree.isExpanded(TreePath(folder("other").path)))
        tree.collapsePath(TreePath(folder("src").path))
        tree.showFiles(files, included)
        assertFalse(tree.isExpanded(TreePath(folder("src").path)))
        tree.showFiles(emptyList(), emptySet())
        assertEquals(0, (tree.model.root as com.intellij.ui.CheckedTreeNode).childCount)
    }

    fun `test selecting folders and their files covers each file once`() {
        val tree = UntrackedFilesTree { _, _ -> }
        tree.showFiles(listOf("b.kt", "src/z.kt", "src/deep/a.kt").map { UntrackedFile(it, "/p/$it") }, emptySet())
        assertEmpty(tree.selectedFiles())
        val src =
            (tree.model.root as com.intellij.ui.CheckedTreeNode)
                .depthFirstEnumeration()
                .toList()
                .filterIsInstance<com.intellij.ui.CheckedTreeNode>()
                .single { it.userObject == "src" }
        tree.selectionPaths = arrayOf(TreePath(src.path), TreePath((src.lastLeaf as com.intellij.ui.CheckedTreeNode).path))
        assertSameElements(tree.selectedFiles().map { it.path }, "src/deep/a.kt", "src/z.kt")
    }
}
