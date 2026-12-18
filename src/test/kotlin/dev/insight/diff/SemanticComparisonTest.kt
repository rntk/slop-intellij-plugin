package dev.insight.diff

import dev.insight.graph.SymbolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SemanticComparisonTest {
    private fun decl(
        name: String,
        kind: SymbolKind = SymbolKind.FUNCTION,
        header: String = "fun $name()",
        text: String = "$header {}",
        line: Int = 1,
        metrics: Map<Metric, Int> = emptyMap(),
    ) = DeclarationMeasurement(SideDeclaration(name, kind, header, text, line..line), metrics)

    @Test fun `compareFileMetrics drops unchanged declarations and pairs overloads and changed signatures`() {
        val before =
            SourceMetrics(
                path = "Calc.kt",
                metrics = mapOf(Metric.FUNCTIONS to 4, Metric.CYCLOMATIC to 5),
                declarations =
                    listOf(
                        decl("Calc", SymbolKind.CLASS, "class Calc", "class Calc {}", line = 1, metrics = mapOf(Metric.CLASSES to 1)),
                        decl("Calc.same", line = 2, metrics = mapOf(Metric.CYCLOMATIC to 1)),
                        decl(
                            "Calc.save",
                            header = "fun save(a: Int)",
                            text = "fun save(a: Int) { 1 }",
                            line = 5,
                            metrics =
                                mapOf(
                                    Metric.CYCLOMATIC to 1,
                                ),
                        ),
                        decl(
                            "Calc.save",
                            header = "fun save(b: String)",
                            text = "fun save(b: String) {}",
                            line = 8,
                            metrics =
                                mapOf(
                                    Metric.CYCLOMATIC to 1,
                                ),
                        ),
                        decl("Calc.gone", line = 12, metrics = mapOf(Metric.CYCLOMATIC to 2)),
                    ),
            )
        val after =
            SourceMetrics(
                path = "Calc.kt",
                metrics = mapOf(Metric.FUNCTIONS to 4, Metric.CYCLOMATIC to 6),
                declarations =
                    listOf(
                        decl("Calc", SymbolKind.CLASS, "class Calc", "class Calc {}", line = 1, metrics = mapOf(Metric.CLASSES to 1)),
                        decl("Calc.same", line = 2, metrics = mapOf(Metric.CYCLOMATIC to 1)),
                        decl(
                            "Calc.save",
                            header = "fun save(b: String)",
                            text = "fun save(b: String) {}",
                            line = 4,
                            metrics =
                                mapOf(
                                    Metric.CYCLOMATIC to 1,
                                ),
                        ),
                        decl(
                            "Calc.save",
                            header = "fun save(a: Long)",
                            text = "fun save(a: Long) { 2 }",
                            line = 7,
                            metrics =
                                mapOf(
                                    Metric.CYCLOMATIC to 2,
                                ),
                        ),
                        decl("Calc.fresh", line = 15, metrics = mapOf(Metric.CYCLOMATIC to 2)),
                    ),
            )

        val compared = compareFileMetrics("Calc.kt", "modified", before, after)

        assertNull(compared.skipped)
        assertEquals(mapOf(Metric.FUNCTIONS to 4, Metric.CYCLOMATIC to 5), compared.before)
        assertEquals(mapOf(Metric.FUNCTIONS to 4, Metric.CYCLOMATIC to 6), compared.after)
        assertEquals(
            listOf("Calc.save" to 7, "Calc.gone" to 12, "Calc.fresh" to 15),
            compared.declarations.map { it.qualifiedName to it.line },
        )
        val changedSave = compared.declarations.first { it.qualifiedName == "Calc.save" }
        assertEquals(mapOf(Metric.CYCLOMATIC to 1), changedSave.before)
        assertEquals(mapOf(Metric.CYCLOMATIC to 2), changedSave.after)
        assertNull(compared.declarations.first { it.qualifiedName == "Calc.fresh" }.before)
        assertNull(compared.declarations.first { it.qualifiedName == "Calc.gone" }.after)
    }

    @Test fun `compareFileMetrics handles skipped and one-sided measurements`() {
        val skipped =
            compareFileMetrics(
                "logo.png",
                "modified",
                SourceMetrics("logo.png", null, skipped = "Not source code"),
                SourceMetrics("logo.png", null, skipped = "Not source code"),
            )
        assertEquals("Not source code", skipped.skipped)
        assertNull(skipped.before)
        assertNull(skipped.after)

        val added =
            compareFileMetrics(
                "New.kt",
                "added",
                null,
                SourceMetrics(
                    "New.kt",
                    mapOf(Metric.FUNCTIONS to 1),
                    listOf(decl("run", line = 3, metrics = mapOf(Metric.CYCLOMATIC to 1))),
                ),
            )
        assertEquals(emptyMap<Metric, Int>(), added.before)
        assertEquals(mapOf(Metric.FUNCTIONS to 1), added.after)
        assertEquals(listOf("run"), added.declarations.map { it.qualifiedName })
        assertNull(added.declarations.single().before)
    }

    @Test fun `SemanticChanges totals sum additive metrics, maximize max metrics, and ignore skipped files`() {
        val changes =
            SemanticChanges(
                listOf(
                    FileMetrics(
                        "a.kt",
                        "modified",
                        before = mapOf(Metric.CYCLOMATIC to 2, Metric.MAX_PARAMETERS to 1, Metric.MAX_NESTING to 1),
                        after = mapOf(Metric.CYCLOMATIC to 5, Metric.MAX_PARAMETERS to 4, Metric.MAX_NESTING to 2),
                        declarations = emptyList(),
                    ),
                    FileMetrics(
                        "b.kt",
                        "modified",
                        before = mapOf(Metric.CYCLOMATIC to 3, Metric.MAX_PARAMETERS to 2),
                        after = mapOf(Metric.CYCLOMATIC to 4, Metric.MAX_PARAMETERS to 2, Metric.MAX_NESTING to 5),
                        declarations = emptyList(),
                    ),
                    FileMetrics(
                        "c.kt",
                        "modified",
                        before = mapOf(Metric.CYCLOMATIC to 1),
                        after = mapOf(Metric.CYCLOMATIC to 1),
                        declarations = emptyList(),
                    ),
                    FileMetrics("logo.png", "modified", null, null, emptyList(), skipped = "Not source code"),
                ),
            )

        assertEquals(6, changes.before[Metric.CYCLOMATIC])
        assertEquals(10, changes.after[Metric.CYCLOMATIC])
        assertEquals(4, changes.delta(Metric.CYCLOMATIC))
        assertEquals(2, changes.before[Metric.MAX_PARAMETERS])
        assertEquals(4, changes.after[Metric.MAX_PARAMETERS])
        assertEquals(5, changes.after[Metric.MAX_NESTING])
        assertEquals(listOf("a.kt", "b.kt"), changes.filesChanging(Metric.CYCLOMATIC).map { it.path })
    }
}
