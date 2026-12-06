package dev.insight.enrichment

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import dev.insight.callgraph.ProjectGraphAnalyzer
import dev.insight.graph.SymbolKind

@Suppress("ktlint:standard:function-naming")
class SymbolFactsSelfTest : LightJavaCodeInsightFixtureTestCase() {
    override fun getTestDataPath() = "src/test/testData/enrichment/symbolFacts"

    fun `test extracts facts across Kotlin source files`() {
        myFixture.copyFileToProject("Catalog.kt", "sample/Catalog.kt")
        myFixture.copyFileToProject("Entry.kt", "sample/Entry.kt")
        val result = ProjectGraphAnalyzer.build(project)
        val facts = SymbolFactsExtractor.extract(project, result)
        val byKind = facts.values.groupBy { it.kind }

        assertEquals(setOf("Catalog.kt", "Entry.kt"), byKind.getValue(SymbolKind.FILE).map { it.name }.toSet())
        assertTrue(byKind.getValue(SymbolKind.CLASS).any { it.name == "Catalog" && "Suppress" in it.annotations })
        assertTrue(byKind.getValue(SymbolKind.CLASS).any { it.name == "Entry" })
        assertTrue(
            byKind.getValue(SymbolKind.FUNCTION).any {
                it.name.startsWith("find") && it.container.contains("Catalog") && it.doc == "Finds the entry with the given name."
            },
        )
        assertTrue(byKind.getValue(SymbolKind.PROPERTY).any { it.name == "entries" })
        assertEquals(
            facts.size,
            facts.values
                .map { it.key }
                .toSet()
                .size,
        )
        val limits = FactsBudget()
        for (fact in facts.values) {
            assertTrue(fact.key, fact.path != null && !fact.path.startsWith("/") && !fact.path.contains('\\'))
            assertTrue(fact.key, fact.signature.length <= limits.signatureChars && '\n' !in fact.signature)
            assertTrue(fact.key, fact.code.length <= limits.codeChars)
            assertTrue(fact.key, fact.doc == null || fact.doc.length <= limits.docChars)
            assertTrue(fact.key, fact.signature.isNotBlank())
            assertTrue(fact.key, fact.imports.size <= 40)
            if (fact.kind == SymbolKind.FUNCTION || fact.kind == SymbolKind.PROPERTY) assertTrue(fact.key, fact.code.isNotBlank())
        }
    }
}
