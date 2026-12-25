package dev.insight.codereview

import dev.insight.diff.FileMetrics
import dev.insight.diff.Metric
import dev.insight.diff.SemanticChanges
import dev.insight.model.CodeFile
import org.junit.Assert.assertEquals
import org.junit.Test

class CodeContextPicksTest {
    private val changes =
        SemanticChanges(
            listOf(
                FileMetrics("a.kt", "added", null, mapOf(Metric.BRANCHES to 2), emptyList()),
                FileMetrics("b.kt", "added", null, mapOf(Metric.BRANCHES to 5, Metric.TODOS to 1), emptyList()),
                FileMetrics("c.kt", "added", null, mapOf(Metric.BRANCHES to 5), emptyList()),
                FileMetrics("d.kt", "added", null, mapOf(Metric.BRANCHES to 0), emptyList()),
                FileMetrics("logo.png", "added", null, null, emptyList(), skipped = "binary file"),
            ),
        )

    @Test fun `metric files are ranked by value then path and omit zero and skipped files`() {
        assertEquals(listOf("b.kt" to 5, "c.kt" to 5, "a.kt" to 2), metricFiles(changes, Metric.BRANCHES))
        assertEquals(listOf("b.kt" to 1), metricFiles(changes, Metric.TODOS))
        assertEquals(emptyList<Pair<String, Int>>(), metricFiles(changes, Metric.CLASSES))
    }

    @Test fun `files by path keep the requested order and ignore unknown paths`() {
        val sources = listOf(CodeFile("a.kt", "/p/a.kt", "x"), CodeFile("b.kt", "/p/b.kt", "y"))

        assertEquals(listOf("b.kt", "a.kt"), filesByPath(sources, listOf("b.kt", "missing.kt", "a.kt", "b.kt")).map { it.path })
    }
}
