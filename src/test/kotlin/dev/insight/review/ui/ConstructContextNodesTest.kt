package dev.insight.review.ui

import dev.insight.review.SummaryKind
import dev.insight.review.constructs.ConstructDirectoryNode
import dev.insight.review.constructs.ConstructFileNode
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.FileConstructs
import org.junit.Assert.assertEquals
import org.junit.Test

class ConstructContextNodesTest {
    private fun file(path: String) =
        FileConstructs(path, "/p/$path", listOf(ConstructRange(1, 1, ConstructKind.THROW_RAISE, "Throw", "")))

    @Test fun `directory files are collected through nested folders in tree order`() {
        val a = file("src/a/One.kt")
        val b = file("src/a/b/Two.kt")
        val c = file("src/Three.kt")
        val inner = ConstructDirectoryNode("b", "src/a/b", listOf(ConstructFileNode(b)), 1)
        val outer =
            ConstructDirectoryNode(
                "src",
                "src",
                listOf(ConstructDirectoryNode("a", "src/a", listOf(inner, ConstructFileNode(a)), 2), ConstructFileNode(c)),
                3,
            )

        assertEquals(listOf(b, a, c), constructDirectoryFiles(outer))
    }

    @Test fun `directory context node covers the folder's files`() {
        val node = directoryContextNode("src/a", "a", listOf("src/a/One.kt", "src/a/b/Two.kt"))

        assertEquals(SummaryKind.DIRECTORY, node.kind)
        assertEquals("src/a", node.path)
        assertEquals(listOf("src/a/One.kt", "src/a/b/Two.kt"), node.files)
        assertEquals("src/a/", node.location)
    }
}
