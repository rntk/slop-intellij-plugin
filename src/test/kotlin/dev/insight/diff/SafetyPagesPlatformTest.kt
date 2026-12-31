package dev.insight.diff

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.InplaceButton
import dev.insight.agent.SourceSide
import dev.insight.codereview.CodeReviewWorkspace
import dev.insight.codereview.codeFile
import dev.insight.codereview.codeSnapshot
import dev.insight.context.CodeContext
import dev.insight.context.ContextKeys
import dev.insight.context.ContextScopeKind
import dev.insight.context.ReviewDestination
import dev.insight.context.ScopedReviewDestination
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.model.ReviewFile
import dev.insight.review.CanvasTabKey
import dev.insight.review.CanvasTabKey.SafetyPage
import dev.insight.review.safety.SafetySource
import dev.insight.review.ui.ReviewCanvasFile
import dev.insight.review.ui.ReviewWorkspace
import dev.insight.review.ui.SafetyPlace
import dev.insight.review.ui.captureSafetyPick
import dev.insight.review.ui.chooseCategorySubView
import dev.insight.review.ui.chooseView
import dev.insight.review.ui.tileStats
import dev.insight.testing.pageDescendants
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent

/** The Safety category in both reviews, from the hub tile to the pages and back. */
@Suppress("ktlint:standard:function-naming")
class SafetyPagesPlatformTest : FileEditorManagerTestCase() {
    private val names =
        mapOf(
            SafetyPage.FINDINGS to "safety-findings",
            SafetyPage.SCANNERS to "safety-scanners",
            SafetyPage.LLM_SCAN to "safety-llm",
            SafetyPage.CHECKS to "safety-checks",
        )

    private val complete: CompletionFn = {
        val finding =
            """{"path":"src/a.kt","first_row":2,"last_row":2,"category":"secrets","severity":"high","title":"Key","detail":"A key."}"""
        Completion("""{"findings":[$finding]}""")
    }

    private fun changed(after: String = "val key = 1\n") =
        ReviewFile(
            "src/a.kt",
            "/p/src/a.kt",
            null,
            "modified",
            "@@ -1 +1 @@\n-val key = 0\n+$after",
            fingerprint = after,
            before = "val key = 0\n",
            after = after,
        )

    fun `test the diff review opens each safety page from its tile`() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {}, complete)
        try {
            tab.update(ReviewSnapshot(listOf(changed()), emptyList()))
            checkPages(tab)
            checkScan(tab) { tab.update(ReviewSnapshot(listOf(changed("val key = 2\n")), emptyList())) }
        } finally {
            Disposer.dispose(tab)
        }
        assertTrue(FileEditorManager.getInstance(project).openFiles.none { it is ReviewCanvasFile })
    }

    fun `test the code review opens each safety page from its tile`() {
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> }, complete)
        try {
            tab.update(codeSnapshot(codeFile("src/a.kt", "// Keys\nval key = 1\n")))
            checkPages(tab)
            checkScan(tab) { tab.update(codeSnapshot(codeFile("src/a.kt", "// Keys\nval key = 2\n"))) }
        } finally {
            Disposer.dispose(tab)
        }
        assertTrue(FileEditorManager.getInstance(project).openFiles.none { it is ReviewCanvasFile })
    }

    fun `test the diff review opens and scans the files picked in another view`() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {}, complete)
        try {
            tab.update(ReviewSnapshot(listOf(changed(), changed().copy(path = "src/b.kt", absolutePath = "/p/src/b.kt")), emptyList()))
            checkPickedFiles(tab)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test the code review opens and scans the files picked in another view`() {
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> }, complete)
        try {
            tab.update(codeSnapshot(codeFile("src/a.kt", "// Keys\nval key = 1\n"), codeFile("src/b.kt", "val b = 1\n")))
            checkPickedFiles(tab)
        } finally {
            Disposer.dispose(tab)
        }
    }

    private fun checkPickedFiles(tab: ReviewWorkspace<*, *>) {
        fun destination(key: ReviewDestination) = tab.reviewDestinations().getValue(key) as ScopedReviewDestination

        fun picked(path: String) = CodeContext(ContextScopeKind.LINE, "Line 1", path, null, 1..1, SourceSide.CURRENT, "")
        assertFalse(destination(ReviewDestination.SAFETY).covers(picked("src/other.kt")))
        assertTrue(destination(ReviewDestination.SAFETY).covers(picked("src/a.kt")))

        destination(ReviewDestination.SAFETY_SCAN)()
        assertEquals(SafetyPage.LLM_SCAN, tab.canvas.selectedKey)
        assertFalse("Opening the page scans nothing", tab.safety.progress(SafetySource.LLM).running)
        destination(ReviewDestination.SAFETY_SCAN).open(picked("src/a.kt"))
        PlatformTestUtil.waitWithEventsDispatching("The scan should finish", {
            !tab.safety.progress(SafetySource.LLM).running && SafetySource.LLM in tab.safety.runs
        }, 20)
        val sent =
            tab.safety.runs
                .getValue(SafetySource.LLM)
                .coverage
                .filter { it.anySent }
        assertEquals(listOf("src/a.kt"), sent.map { it.path })

        destination(ReviewDestination.SAFETY).open(picked("src/a.kt"))
        assertEquals(SafetyPage.FINDINGS, tab.canvas.selectedKey)
        assertEquals(setOf("src/a.kt"), tab.safety.fileScope?.paths)
        destination(ReviewDestination.SAFETY)()
        assertNull("The whole review shows every file", tab.safety.fileScope)

        // A Safety item leads back to the other views of the same review.
        val file =
            tab.safety
                .files(setOf("src/a.kt"))
                .values
                .single()
        val pick = captureSafetyPick(project, tab.canvas.editorPage(SafetyPage.FINDINGS), listOf(SafetyPlace(file)))!!()!!
        val views = pick.data[ContextKeys.REVIEW_DESTINATIONS].orEmpty().keys
        assertTrue(views.toString(), ReviewDestination.ATOMS in views && ReviewDestination.SAFETY in views)
    }

    fun `test scan tools only read`() {
        val diff = DiffReviewWorkspace(project, { emptyList() }, {}, complete)
        val code = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> }, complete)
        try {
            diff.update(ReviewSnapshot(listOf(changed()), emptyList()))
            code.update(codeSnapshot(codeFile("src/a.kt", "val key = 1\n")))
            val shared = listOf("list_files", "read_file", "search_text")
            assertEquals(
                listOf("get_current_diff", "read_diff_files", "search_diff", "read_diff_source") + shared,
                diff.createSafetyMode().tools().map { it.definition.name },
            )
            assertEquals(
                listOf("list_code_files", "read_code", "search_code") + shared,
                code.createSafetyMode().tools().map { it.definition.name },
            )
        } finally {
            Disposer.dispose(diff)
            Disposer.dispose(code)
        }
    }

    private fun checkPages(tab: ReviewWorkspace<*, *>) {
        val manager = FileEditorManager.getInstance(project)
        chooseView(tab, "Safety")
        val category = tab.categoryScreen(CanvasTabKey.Safety)
        assertTrue(manager.isFileOpen(category.file))
        assertEquals(listOf("Findings", "Scanners", "LLM scan", "Checks"), category.tileGrid.tiles.map { it.title })
        assertTrue(category.tileGrid.tiles.all { it.hint.isNotBlank() })

        for (page in SafetyPage.entries) {
            chooseCategorySubView(tab, "Safety", CanvasTabKey.Safety, page.label)
            assertEquals(page, tab.canvas.selectedKey)
            val file = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name.endsWith(page.title) }
            val editor = manager.getEditors(file).single()
            val content = pageDescendants(editor.component).single { it.name == names[page] }
            val focus = editor.preferredFocusedComponent!!
            assertTrue("$page starts on ${focus.javaClass.simpleName}", SwingUtilities.isDescendingFrom(focus, content))
        }
        assertEquals(SafetyPage.entries.toSet(), tab.state.pages.visibleSafetyPages)

        // A rebuild of the canvas keeps the page and what was typed on it; closing it takes its tab away.
        val editorPage = tab.canvas.editorPage(SafetyPage.CHECKS)
        val fields = pageDescendants(editorPage).filterIsInstance<JTextComponent>()
        val questions = fields.single { it.name == "safety-checks-questions" }
        questions.text = "Is there a key?"
        tab.openCharts()
        assertTrue(pageDescendants(tab.canvas.editorPage(SafetyPage.CHECKS)).any { it === questions })
        assertEquals("Is there a key?", questions.text)
        val buttons = pageDescendants(tab.canvas.editorPage(SafetyPage.CHECKS)).filterIsInstance<InplaceButton>()
        buttons.single { it.toolTipText == "Close Checks page" }.doClick()
        assertFalse(SafetyPage.CHECKS in tab.state.pages.visibleSafetyPages)
        assertTrue(manager.openFiles.none { it is ReviewCanvasFile && it.name.endsWith(SafetyPage.CHECKS.title) })
    }

    private fun checkScan(
        tab: ReviewWorkspace<*, *>,
        change: () -> Unit,
    ) {
        fun stats() = tileStats(tab, "view-safety")

        fun until(
            what: String,
            condition: () -> Boolean,
        ) = PlatformTestUtil.waitWithEventsDispatching(what, condition, 20)
        assertTrue(stats().isEmpty())
        tab.safety.runScan("")
        until("The scan should finish") { !tab.safety.progress(SafetySource.LLM).running }
        assertNull(tab.safety.progress(SafetySource.LLM).failure)
        val (_, finding) = tab.safety.findings.single()
        assertEquals("src/a.kt", finding.location.path)
        assertEquals(listOf("1 open finding"), stats())

        change()
        until("The finding of the changed file should go") { tab.safety.findings.isEmpty() }
        assertTrue(tab.safety.progress(SafetySource.LLM).stale)
        assertEquals(listOf("0 open findings", "1 file not fully checked"), stats())
    }
}
