package dev.insight.codereview

import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.openapi.application.ReadAction
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.model.CodeFile

class DeepTopicsCodeVisionTest : BasePlatformTestCase() {
    private val source =
        """
        class Auth {
            void login() {
                check();
            }
            void logout() {
                clear();
            }
        }
        """.trimIndent()

    fun testLensesShowSavedTopicsAboveTheirDeclarations() {
        val file = myFixture.configureByText("Auth.java", source)
        val virtual = file.virtualFile
        val units =
            ReadAction.compute<List<DeepTopicSource>, Throwable> {
                val outline = codeStructure(project, virtual.name, virtual.fileType, source)?.outline
                extractDeepTopicUnitsFromOutline("src/Auth.java", virtual.path, source, outline)
            }
        val index = DeepTopicsIndex.getInstance(project).core
        index.put(units.single { it.qualifiedName == "Auth.login" }, "Security > Sessions > Sign in", "Starts a session")

        val provider = DeepTopicsCodeVisionProvider()
        val lenses =
            ReadAction.compute<List<Pair<com.intellij.openapi.util.TextRange, ClickableTextCodeVisionEntry>>, Throwable> {
                provider.computeForEditor(myFixture.editor, file).map { (range, entry) -> range to entry as ClickableTextCodeVisionEntry }
            }
        assertEquals(1, lenses.size)
        val (range, entry) = lenses.single()
        assertEquals(1, myFixture.editor.document.getLineNumber(range.startOffset))
        assertEquals("Sessions › Sign in", entry.text)
        assertTrue(entry.tooltip!!.contains("Starts a session"))

        index.remove(units)
        assertTrue(ReadAction.compute<Boolean, Throwable> { provider.computeForEditor(myFixture.editor, file).isEmpty() })
    }

    fun testGroupedGoImportsDoNotChangeTheSavedGapLens() {
        val source =
            """
            package example
            import (
                "fmt"
                "strings"
            )
            var greeting = strings.TrimSpace("hello")
            func Print() { fmt.Println(greeting) }
            """.trimIndent()
        val psi = myFixture.configureByText("example.go", source)
        val virtual = psi.virtualFile
        val file = CodeFile("example.go", virtual.path, source)
        val gap =
            ReadAction.compute<DeepTopicSource, Throwable> {
                val outline = checkNotNull(codeStructure(psi, source)?.outline)
                val imports =
                    listOf(
                        DeepTopicImport(path = "fmt", lines = 3..3, statement = 2..5),
                        DeepTopicImport(path = "strings", lines = 4..4, statement = 2..5),
                    )
                assertEquals(listOf(2..5), outline.importRanges)
                val extraction = deepTopicExtraction(file, outline, targetLines = null, targetName = null, imports = imports)
                assertEquals(listOf(3..3, 4..4), extraction.imports.map { it.lines })
                val targeted = deepTopicExtraction(file, outline, targetLines = 7..7, targetName = "Print")
                assertEquals(
                    extraction.fileUnits.getValue(virtual.path).map { it.path to it.fingerprint },
                    targeted.fileUnits.getValue(virtual.path).map { it.path to it.fingerprint },
                )
                assertTrue(targeted.imports.isEmpty())
                extraction.units.single { it.isGap }
            }
        assertEquals(6..6, gap.lines)

        val index = DeepTopicsIndex.getInstance(project).core
        index.put(gap, "Rendering > Greeting", null)
        try {
            ReadAction.run<Throwable> {
                val (range, entry) = DeepTopicsCodeVisionProvider().computeForEditor(myFixture.editor, psi).single()
                assertEquals(5, myFixture.editor.document.getLineNumber(range.startOffset))
                assertEquals("Rendering › Greeting", (entry as ClickableTextCodeVisionEntry).text)
            }
        } finally {
            index.remove(listOf(gap))
        }
    }
}
