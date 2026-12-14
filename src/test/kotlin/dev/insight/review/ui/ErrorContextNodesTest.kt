package dev.insight.review.ui

import dev.insight.review.SummaryKind
import dev.insight.review.errors.ErrorDirectoryNode
import dev.insight.review.errors.ErrorFileNode
import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.FileErrorHandling
import org.junit.Assert.assertEquals
import org.junit.Test

class ErrorContextNodesTest {
    private fun file(path: String) =
        FileErrorHandling(path, "/p/$path", listOf(ErrorHandlingRange(1, 1, ErrorHandlingKind.THROW_RAISE, "Throw", "")))

    @Test fun `directory files are collected through nested folders in tree order`() {
        val a = file("src/a/One.kt")
        val b = file("src/a/b/Two.kt")
        val c = file("src/Three.kt")
        val inner = ErrorDirectoryNode("b", "src/a/b", listOf(ErrorFileNode(b)), 1)
        val outer =
            ErrorDirectoryNode(
                "src",
                "src",
                listOf(ErrorDirectoryNode("a", "src/a", listOf(inner, ErrorFileNode(a)), 2), ErrorFileNode(c)),
                3,
            )

        assertEquals(listOf(b, a, c), errorDirectoryFiles(outer))
    }

    @Test fun `directory context node covers the folder's files`() {
        val node = directoryContextNode("src/a", "a", listOf("src/a/One.kt", "src/a/b/Two.kt"))

        assertEquals(SummaryKind.DIRECTORY, node.kind)
        assertEquals("src/a", node.path)
        assertEquals(listOf("src/a/One.kt", "src/a/b/Two.kt"), node.files)
        assertEquals("src/a/", node.location)
    }
}
