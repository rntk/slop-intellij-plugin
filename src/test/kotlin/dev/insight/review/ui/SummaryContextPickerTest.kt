package dev.insight.review.ui

import com.intellij.openapi.application.ReadAction
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.CodeFile
import dev.insight.codereview.codeStructure
import dev.insight.context.ContextData
import dev.insight.context.ContextScopeKind
import dev.insight.context.defaultScopeIndex
import dev.insight.review.SourceStructure
import dev.insight.review.SummaryKind
import dev.insight.review.buildSummaryTree

class SummaryContextPickerTest : BasePlatformTestCase() {
    fun testDirectoryPickerKeepsTheDirectoryScopeWhenOnlyOneFileIsInReview() {
        val path = "src/deep/file.kt"
        val files = listOf(CodeFile(path, "/repo/$path", "val captured = 1"), CodeFile("other.kt", "/repo/other.kt", "outside"))
        val node = buildSummaryTree(files).nodes.single { it.path == "src/deep" }
        val scopes = summaryPickerScopes(project, node, files.filter { it.path in node.files }, ContextData())

        assertEquals(listOf(ContextScopeKind.DIRECTORY, ContextScopeKind.FILE), scopes.map { it.kind })
        val directory = scopes[defaultScopeIndex(scopes)]
        assertEquals("src/deep", directory.path)
        assertEquals(listOf(path), directory.files)
        assertTrue(directory.text.contains("val captured = 1"))
        assertFalse(directory.text.contains("outside"))
    }

    fun testDeclarationPickerSelectsTheExactCapturedSymbolAndOffersTheFile() {
        val text = "fun first() = 1; fun second() {\n    println(2)\n}"
        val psi = myFixture.configureByText("PickerSymbols.kt", "fun liveVersion() = 0")
        val file = CodeFile(psi.name, psi.virtualFile.path, text)
        val structure =
            ReadAction.compute<SourceStructure, Throwable> {
                checkNotNull(codeStructure(project, file.path, psi.fileType, text))
            }
        val node = buildSummaryTree(listOf(file)).nodes.single { it.kind == SummaryKind.FILE }
        val declaration = structure.outline.declarations.single { it.name == "second" }
        val scopes = summaryPickerScopes(project, node, listOf(file), ContextData(), declaration)

        assertEquals(listOf(ContextScopeKind.SYMBOL, ContextScopeKind.FILE), scopes.map { it.kind })
        val symbol = scopes[defaultScopeIndex(scopes)]
        assertEquals(file.path, symbol.path)
        assertEquals(1..3, symbol.lines)
        assertEquals("second", symbol.symbol?.name)
        assertEquals("function", symbol.symbol?.kind)
        assertEquals("fun second() {\n    println(2)\n}", symbol.text)
        assertEquals(text, scopes.last().text)
    }
}
