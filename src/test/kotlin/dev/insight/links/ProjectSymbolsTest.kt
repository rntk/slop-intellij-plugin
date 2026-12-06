package dev.insight.links

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import dev.insight.graph.SymbolKind

@Suppress("ktlint:standard:function-naming")
class ProjectSymbolsTest : LightJavaCodeInsightFixtureTestCase() {
    fun `test names and declarations come from project sources`() {
        myFixture.addFileToProject(
            "a/Worker.java",
            """
            package a;
            public class Worker {
                int retryCount;
                public void runJob() {}
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            "b/Runner.java",
            """
            package b;
            public class Runner {
                public void runJob() {}
            }
            """.trimIndent(),
        )

        val names = ProjectSymbols.namesNow(project, filter = null)
        assertTrue("Worker" in names)
        assertTrue("runJob" in names)
        assertTrue("retryCount" in names)

        val found = ProjectSymbols.findNow(project, "runJob")
        assertEquals(2, found.size)
        assertTrue(found.all { it.kind == SymbolKind.FUNCTION })
        assertEquals(setOf(3, 4), found.map { it.line }.toSet())

        val ranked = rankSymbolCandidates(found, SymbolMention(0, 13, "runJob", listOf("Runner"), call = true))
        assertEquals(1, ranked.size)
        assertTrue(ranked.single().absolutePath.endsWith("b/Runner.java"))
    }

    fun `test name identity survives edits until declarations change`() {
        myFixture.configureByText("MemoizedNames.java", "class MemoizedNames { int count = 1; }")
        val original = ProjectSymbols.namesNow(project, filter = null)
        assertTrue("MemoizedNames" in original)

        val tracker = PsiModificationTracker.getInstance(project)
        val beforeEdit = tracker.modificationCount
        val document = myFixture.editor.document
        WriteCommandAction.runWriteCommandAction(project) {
            document.setText("class MemoizedNames { int count = 2; }")
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
        assertTrue(tracker.modificationCount > beforeEdit)
        assertSame(original, ProjectSymbols.namesNow(project, filter = null))

        myFixture.addFileToProject("AddedDeclaration.java", "class AddedDeclaration {}")
        val updated = ProjectSymbols.namesNow(project, filter = null)
        assertNotSame(original, updated)
        assertTrue("AddedDeclaration" in updated)
    }
}
