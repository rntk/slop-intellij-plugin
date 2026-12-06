package dev.insight.codereview

import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.openapi.application.ReadAction
import com.intellij.testFramework.fixtures.BasePlatformTestCase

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
}
