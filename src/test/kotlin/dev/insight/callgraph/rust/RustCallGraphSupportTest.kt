package dev.insight.callgraph.rust

import com.intellij.openapi.application.ReadAction
import com.intellij.psi.PsiNamedElement
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.callgraph.ProjectGraphAnalyzer
import dev.insight.graph.SymbolTrait

class RustCallGraphSupportTest : BasePlatformTestCase() {
    fun testDeclarationsCarryTheirTraitsAndVisibility() {
        val support = RustCallGraphSupport()
        val file =
            myFixture.addFileToProject(
                "lib.rs",
                """
                pub trait Shape { fn area(&self) -> u32; }
                pub trait Named { fn name(&self) {} }
                struct Square;
                enum Kind { One }
                type Alias = Square;

                impl Square {
                    async fn new() -> Square { Square }
                }

                #[test]
                fn checks() {}
                """.trimIndent() + "\n",
            )
        ReadAction.run<Throwable> {
            val declarations = ProjectGraphAnalyzer.declarations(file).filterIsInstance<PsiNamedElement>().drop(1)

            fun element(name: String) = declarations.first { it.name == name }
            val traits = listOf("Shape", "Square", "Kind", "Alias", "new", "checks").map { support.symbolTraits(element(it)) }
            assertEquals(
                listOf(
                    setOf(SymbolTrait.INTERFACE),
                    setOf(SymbolTrait.STRUCT),
                    setOf(SymbolTrait.ENUM),
                    setOf(SymbolTrait.TYPE_ALIAS),
                    setOf(SymbolTrait.CONSTRUCTOR, SymbolTrait.ASYNC),
                    setOf(SymbolTrait.TEST),
                ),
                traits,
            )
            assertEquals(true, support.isVisible(element("Shape")))
            assertEquals(false, support.isVisible(element("Square")))
            // A trait is kept whole in a gap only while none of its functions has a body.
            assertTrue(support.keepGapWhole(element("Shape")))
            assertFalse(support.keepGapWhole(element("Named")))
            assertTrue(support.keepGapWhole(element("Kind")))
        }
    }
}
