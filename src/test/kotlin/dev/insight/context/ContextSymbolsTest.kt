package dev.insight.context

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class ContextSymbolsTest : BasePlatformTestCase() {
    private val source =
        """
        class Outer {
            int value;

            void render(int x) {
                int y = x + 1;
                value = y;
            }
        }

        // trailing comment
        """.trimIndent()

    fun testEnclosingSymbolsListInnermostFirst() {
        val file = myFixture.configureByText("Outer.java", source)
        val symbols = enclosingSymbols(file, source.indexOf("x + 1"))
        assertEquals(listOf("render", "Outer"), symbols.map { it.symbol.name })
        assertEquals(4..7, symbols[0].lines)
        assertEquals("function", symbols[0].symbol.kind)
        assertEquals("Outer.render", symbols[0].symbol.qualifiedName)
        assertEquals(1..8, symbols[1].lines)
        assertEquals("class", symbols[1].symbol.kind)
    }

    fun testOffsetOutsideAnySymbolIsEmpty() {
        val file = myFixture.configureByText("Outer.java", source)
        assertEquals(emptyList<SymbolSpan>(), enclosingSymbols(file, source.indexOf("trailing")))
    }

    fun testSymbolsInTextParseABeforeSide() {
        val before = source.replace("value = y;", "value = y;\n        value++;")
        // Line 5 is the local's line; its indentation is skipped so the method, not the class body, encloses it.
        val symbols = symbolsInText(project, "src/Outer.java", before, 5)
        assertEquals(listOf("render", "Outer"), symbols.map { it.symbol.name })
        assertEquals(4..8, symbols[0].lines)
        assertEquals(emptyList<SymbolSpan>(), symbolsInText(project, "notes.unknownext", before, 5))
    }
}
