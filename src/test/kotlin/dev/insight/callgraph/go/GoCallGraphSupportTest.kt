package dev.insight.callgraph.go

import com.intellij.openapi.application.ReadAction
import com.intellij.psi.PsiNamedElement
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.callgraph.ProjectGraphAnalyzer
import dev.insight.graph.SymbolTrait

class GoCallGraphSupportTest : BasePlatformTestCase() {
    fun testDeclarationsCarryTheirTraitsAndVisibility() {
        val support = GoCallGraphSupport()
        val file =
            myFixture.addFileToProject(
                "shapes_test.go",
                """
                package shapes

                type Shape interface { Area() int }
                type square struct { side int }
                type Alias = square

                func NewSquare() square { return square{} }
                func Newer() {}
                func TestArea() {}
                """.trimIndent() + "\n",
            )
        ReadAction.run<Throwable> {
            val declarations = ProjectGraphAnalyzer.declarations(file).filterIsInstance<PsiNamedElement>().drop(1)

            fun element(name: String) = declarations.first { it.name == name }
            val traits = listOf("Shape", "square", "Alias", "NewSquare", "Newer", "TestArea").map { support.symbolTraits(element(it)) }
            assertEquals(
                listOf(
                    setOf(SymbolTrait.INTERFACE),
                    setOf(SymbolTrait.STRUCT),
                    setOf(SymbolTrait.TYPE_ALIAS),
                    setOf(SymbolTrait.CONSTRUCTOR),
                    emptySet(),
                    setOf(SymbolTrait.TEST),
                ),
                traits,
            )
            assertEquals(true, support.isVisible(element("Shape")))
            assertEquals(false, support.isVisible(element("square")))
            assertEquals("shapes", support.packageName(file))
            assertTrue(support.keepGapWhole(element("square")))
            assertTrue(support.keepGapWhole(element("square").parent))
        }
    }
}
