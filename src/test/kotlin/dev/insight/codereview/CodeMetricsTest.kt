package dev.insight.codereview

import dev.insight.diff.DeclarationMeasurement
import dev.insight.diff.Metric
import dev.insight.diff.SideDeclaration
import dev.insight.diff.SourceMetrics
import dev.insight.graph.SymbolKind
import dev.insight.model.CodeFile
import dev.insight.model.CodeScope
import dev.insight.model.CodeSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodeMetricsTest {
    @Test fun `codeMetrics builds totals, sorts declarations by line, and preserves skipped files`() {
        val changes =
            codeMetrics(
                listOf(
                    SourceMetrics(
                        path = "a.kt",
                        metrics = mapOf(Metric.FUNCTIONS to 2, Metric.CYCLOMATIC to 5, Metric.MAX_PARAMETERS to 3),
                        declarations =
                            listOf(
                                DeclarationMeasurement(
                                    SideDeclaration("A.second", SymbolKind.FUNCTION, "fun second()", "fun second() {}", 20..25),
                                    mapOf(Metric.CYCLOMATIC to 3),
                                ),
                                DeclarationMeasurement(
                                    SideDeclaration("A.first", SymbolKind.FUNCTION, "fun first()", "fun first() {}", 5..10),
                                    mapOf(Metric.CYCLOMATIC to 2),
                                ),
                            ),
                    ),
                    SourceMetrics(
                        path = "b.kt",
                        metrics = mapOf(Metric.FUNCTIONS to 1, Metric.CYCLOMATIC to 2, Metric.MAX_PARAMETERS to 5),
                        declarations = emptyList(),
                    ),
                    SourceMetrics("logo.png", null, emptyList(), skipped = "Not source code"),
                ),
            )

        assertEquals(3, changes.after[Metric.FUNCTIONS])
        assertEquals(7, changes.after[Metric.CYCLOMATIC])
        assertEquals(5, changes.after[Metric.MAX_PARAMETERS])
        assertEquals(listOf("A.first" to 5, "A.second" to 20), changes.declarations.map { it.qualifiedName to it.line })
        assertEquals(null, changes.declarations.first().before)
        assertEquals(mapOf(Metric.CYCLOMATIC to 2), changes.declarations.first().after)
        val skipped = changes.files.last()
        assertEquals("Not source code", skipped.skipped)
        assertNull(skipped.after)
    }

    @Test
    fun testTrendPathSpecsRespectsScope() {
        val fileA = CodeFile("src/a.kt", "/repo/src/a.kt", "fun a() = 1\n")
        val fileB = CodeFile("lib/b.kt", "/repo/lib/b.kt", "fun b() = 2\n")

        assertEquals(
            emptyList<String>(),
            trendPathSpecs("/repo", CodeSnapshot(CodeScope("", "/repo"), listOf(fileA, fileB))),
        )
        assertEquals(
            listOf("src"),
            trendPathSpecs("/repo", CodeSnapshot(CodeScope("src", "/repo/src"), listOf(fileA))),
        )
        assertEquals(
            listOf("src/a.kt"),
            trendPathSpecs("/repo", CodeSnapshot(CodeScope("src/a.kt", "/repo/src/a.kt", entry = true), listOf(fileA))),
        )
        assertEquals(
            listOf("src/a.kt", "lib/b.kt"),
            trendPathSpecs(
                "/repo",
                CodeSnapshot(CodeScope("walk", "", filePaths = listOf("src/a.kt", "lib/b.kt")), listOf(fileA, fileB)),
            ),
        )
        assertEquals(
            listOf("subproj/src"),
            trendPathSpecs(
                "/gitroot",
                CodeSnapshot(CodeScope("src", "/gitroot/subproj/src"), listOf(CodeFile("src/a.kt", "/gitroot/subproj/src/a.kt", ""))),
            ),
        )
    }
}
