package dev.insight.context

import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.SourceSide
import dev.insight.codereview.DeepTopicsFile
import dev.insight.codereview.DeepTopicsTarget
import dev.insight.context.actions.declarationAt
import dev.insight.context.actions.selectLines
import dev.insight.diff.REVIEW_CONTEXT_FILES
import dev.insight.diff.ReviewFile
import dev.insight.review.SummaryKind

/** Summary lookup of a picker, where Pick Context is offered, and the declarations and views its actions resolve. */
class ContextLookupPlatformTest : BasePlatformTestCase() {
    private val review = ReviewFile("src/A.kt", "/repo/src/A.kt", "src/Old.kt", "renamed", "@@", "1", "a\n", "b\n")

    private fun data(matchesDiff: Boolean = true): ContextData {
        val actions =
            ContextSummaryActions(
                { _, _ -> false },
                { _, _ -> false },
                { matchesDiff },
                summary = { path, kind -> "$kind of $path".takeIf { !path.startsWith("none") } },
                rootSummary = { files -> "Change of ${files.size}" },
            )
        return ContextData().put(ContextKeys.SUMMARY_GENERATION, actions)
    }

    fun testSourcePicksTakeFileAndDirectorySummariesFromTheOwningReview() {
        val lookup = projectSummaryLookup(project, emptyList(), data())

        assertNull(lookup.fileDiffSummary("src/A.kt"))
        assertEquals("${SummaryKind.FILE} of src/A.kt", lookup.fileSummary("src/A.kt", null))
        assertEquals("${SummaryKind.DIRECTORY} of src", lookup.directorySummary("src", null))
        assertNull(lookup.fileSummary("none.kt", null))
        assertNull(lookup.directorySummary("none", null))
        assertNull(lookup.changeSummary(listOf("src/A.kt")))
    }

    fun testDiffPicksTakeDiffAndChangeSummariesForExactlyTheirFiles() {
        val data = data().put(ContextKeys.REVIEW_FILE, review).put(REVIEW_CONTEXT_FILES, listOf(review))
        val lookup = projectSummaryLookup(project, emptyList(), data)

        assertEquals("${SummaryKind.FILE} of src/A.kt", lookup.fileDiffSummary("src/A.kt"))
        assertNull(lookup.fileDiffSummary("none.kt"))
        assertEquals("Change of 1", lookup.changeSummary(listOf("src/A.kt")))
        assertNull(lookup.changeSummary(listOf("src/A.kt", "src/B.kt")))
        assertNull(lookup.fileSummary("src/A.kt", null))
    }

    fun testSummariesOfAReviewShowingAnotherDiffAreIgnored() {
        val lookup = projectSummaryLookup(project, emptyList(), data(matchesDiff = false).put(ContextKeys.REVIEW_FILE, review))

        assertNull(lookup.fileDiffSummary("src/A.kt"))
        assertNull(lookup.changeSummary(listOf("src/A.kt")))
        assertNull(lookup.directorySummary("src", null))
    }

    private fun offered(vararg entries: Pair<com.intellij.openapi.actionSystem.DataKey<*>, Any>): Boolean {
        val builder = SimpleDataContext.builder()
        for ((key, value) in entries) {
            @Suppress("UNCHECKED_CAST")
            builder.add(key as com.intellij.openapi.actionSystem.DataKey<Any>, value)
        }
        val action = PickContextAction()
        val event = TestActionEvent.createTestEvent(action, builder.build())
        action.update(event)
        return event.presentation.isEnabledAndVisible
    }

    fun testPickContextIsOfferedForCodeAndProjectEntries() {
        val a = myFixture.addFileToProject("pick/A.kt", "class A\n").virtualFile
        val b = myFixture.addFileToProject("pick/B.kt", "class B\n").virtualFile
        val image = myFixture.addFileToProject("pick/logo.png", "x").virtualFile
        val inProject = CommonDataKeys.PROJECT to project

        assertFalse(offered(CommonDataKeys.VIRTUAL_FILE to a))
        assertTrue(offered(inProject, CommonDataKeys.VIRTUAL_FILE to a))
        assertTrue(offered(inProject, CommonDataKeys.VIRTUAL_FILE to a.parent))
        assertTrue(offered(inProject, CommonDataKeys.VIRTUAL_FILE_ARRAY to arrayOf(a, b)))
        assertFalse(offered(inProject))
        assertFalse(offered(inProject, CommonDataKeys.VIRTUAL_FILE to image))
        assertFalse(offered(inProject, CommonDataKeys.VIRTUAL_FILE to LightVirtualFile("Canvas")))

        myFixture.openFileInEditor(a)
        assertTrue(offered(inProject, CommonDataKeys.EDITOR to myFixture.editor, CommonDataKeys.VIRTUAL_FILE to a))
    }

    fun testDeclarationAtFindsTheNamedEnclosingDeclaration() {
        val file = myFixture.addFileToProject("decl/A.java", "class A {\n    void run() {\n        int x = 1;\n    }\n}\n").virtualFile

        fun find(name: String) = declarationAt(project, file, 3, ContextSymbol(name, null, "method")) { it as? com.intellij.psi.PsiMethod }

        assertEquals("run", (find("run") as com.intellij.psi.PsiMethod).name)
        assertNull(find("other"))
        assertNull(declarationAt(project, LightVirtualFile("B.java", "class B {}"), 1, ContextSymbol("B", null, "class")) { it })
    }

    fun testDeepTopicsActionOpensTheDirectoryOrSymbolPicked() {
        val source = myFixture.addFileToProject("deep/A.java", "class A {\n    void run() {}\n}\n").virtualFile
        val action = ContextAction.EP_NAME.extensionList.first { it.id == "explore.deepTopics" }

        fun open(
            context: CodeContext,
            data: ContextData,
        ): DeepTopicsTarget {
            action.perform(ContextRequest(project, context, listOf(context), ContextOrigin.OTHER, data, null))
            val manager = FileEditorManager.getInstance(project)
            val file = manager.openFiles.filterIsInstance<DeepTopicsFile>().single()
            manager.closeFile(file)
            return file.target
        }

        val directory =
            CodeContext(ContextScopeKind.DIRECTORY, "Directory deep", "deep", source.parent.path, null, SourceSide.CURRENT, "")
        assertEquals(
            DeepTopicsTarget.Directory("deep", source.parent.path, "deep"),
            open(directory, ContextData().put(ContextKeys.VIRTUAL_FILE, source.parent)),
        )

        val symbol =
            CodeContext(
                ContextScopeKind.SYMBOL,
                "Method run",
                "deep/A.java",
                source.path,
                2..2,
                SourceSide.CURRENT,
                "void run() {}",
                symbol = ContextSymbol("run", "A.run", "method"),
            )
        assertEquals(
            DeepTopicsTarget.Symbol("deep/A.java", source.path, "run", "A.run", 2..2, "A.run (A.java)"),
            open(symbol, ContextData().put(ContextKeys.VIRTUAL_FILE, source)),
        )
    }

    fun testSelectingLinesClampsToTheDocument() {
        myFixture.configureByText("lines.txt", "one\ntwo\nthree")
        val editor = myFixture.editor

        selectLines(editor, 2..9)
        assertEquals("two\nthree", editor.selectionModel.selectedText)
        assertEquals(1, editor.caretModel.logicalPosition.line)

        selectLines(editor, -3..1)
        assertEquals("one", editor.selectionModel.selectedText)
    }
}
