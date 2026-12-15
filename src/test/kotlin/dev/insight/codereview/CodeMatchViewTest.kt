package dev.insight.codereview

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.review.ui.CodeHeatmapDocumentPanel
import dev.insight.review.ui.ThresholdSliderPanel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import java.awt.Component
import java.awt.Container
import javax.swing.JLabel

@Suppress("ktlint:standard:function-naming")
class CodeMatchViewTest : BasePlatformTestCase() {
    private fun codeFile(
        path: String,
        text: String,
    ) = CodeFile(path, "/root/$path", text)

    private fun descendants(container: Container): List<Component> =
        container.components.flatMap { listOf(it) + ((it as? Container)?.let(::descendants) ?: emptyList()) }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition() && System.currentTimeMillis() < deadline) PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertTrue(condition())
    }

    fun `test matching scores blocks, sorts files, shows scoped notice, caches and exports`() {
        var asked = 0
        val view =
            CodeMatchView(null, decisions = {
                { request ->
                    asked += request.questions.size
                    val answers =
                        request.questions.mapValues { (_, question) ->
                            val code =
                                question.instructions.asJsonObject
                                    .getAsJsonObject("block")["code"]
                                    .asString
                            DecisionAnswer.Noul(if ("retry" in code) 0.92 else 0.12)
                        }
                    DecisionResponse("jev", answers, DecisionUsage(1, 1))
                }
            })
        Disposer.register(testRootDisposable, view)
        view.updateFiles(
            listOf(
                codeFile("A.txt", "alpha\nbeta\ngamma\ndelta"),
                codeFile("B.txt", "retry once\nretry twice\nretry again"),
            ),
            scopeLabel = "Diff review",
            scopeNotice = "Scoped search: changed files in this diff only, not the whole project.",
        )
        waitFor { view.files.size == 2 }

        val scopeLabel = descendants(view.component).filterIsInstance<JLabel>().single { it.name == "code-match-scope" }.text
        assertTrue(scopeLabel, "Scoped search:" in scopeLabel && "2 files" in scopeLabel)

        val ref = CodeMatchReference("retryWithBackoff()", label = "retryWithBackoff", filePath = "Retry.kt", lines = 1..1)
        view.setReference(ref)
        view.match("Same retry pattern?")
        waitFor { !view.isRunning() && asked == 2 }

        val panel = descendants(view.component).filterIsInstance<CodeHeatmapDocumentPanel>().single()
        assertEquals(listOf("B.txt", "A.txt"), panel.files.map { it.filePath })
        val status = descendants(view.component).filterIsInstance<JLabel>().single { it.name == "code-match-status" }.text
        assertTrue(status, "1 of 2 blocks ≥ 50%" in status)

        // Same reference and normalized query reuse cached scores.
        view.match("Same   retry pattern?")
        waitFor { !view.isRunning() }
        assertEquals(2, asked)

        // Changing the query re-scores.
        view.match("Different query")
        waitFor { !view.isRunning() && asked == 4 }

        view.jump(1)
        val jumped = descendants(view.component).filterIsInstance<JLabel>().single { it.name == "code-match-status" }.text
        assertTrue(jumped, "hit 1" in jumped)

        val (entries, context) = view.currentExport()!!
        assertEquals(1, entries.size)
        assertEquals("Code match", context.title)
        assertEquals("retryWithBackoff · Retry.kt:1", context.referenceLabel)
        assertEquals("Different query", context.query)
        assertEquals("Diff review", context.scopeLabel)

        val histogram = descendants(view.component).filterIsInstance<ThresholdSliderPanel>().single()
        view.referenceCodeArea.append(" // edited")
        assertNull(view.currentExport())
        assertFalse(view.exportButton.isEnabled)
        assertTrue(histogram.currentScores.isEmpty())
        assertEquals(listOf("A.txt", "B.txt"), panel.files.map { it.filePath })

        view.setReference(ref)
        assertNull(view.currentExport())
        view.match("Different query")
        assertEquals(4, asked)
        assertTrue(view.exportButton.isEnabled)

        view.clearReferenceButton.doClick()
        assertNull(view.currentReference())
        assertNull(view.currentExport())
        assertFalse(view.exportButton.isEnabled)
        assertTrue(histogram.currentScores.isEmpty())
    }

    fun `test restoring cached query refreshes threshold histogram`() {
        val view =
            CodeMatchView(null, decisions = {
                { request ->
                    val query = request.state.asJsonObject["query"].asString
                    val score = if (query == "first") 0.9 else 0.2
                    val answers = request.questions.keys.associateWith { DecisionAnswer.Noul(score) }
                    DecisionResponse("jev", answers, DecisionUsage(1, 1))
                }
            })
        Disposer.register(testRootDisposable, view)
        view.updateFiles(listOf(codeFile("A.txt", "alpha\nbeta\ngamma\ndelta")))
        waitFor { view.files.isNotEmpty() }
        view.setReference(CodeMatchReference("alpha"))

        val histogram = descendants(view.component).filterIsInstance<ThresholdSliderPanel>().single()

        view.match("first")
        waitFor { !view.isRunning() && histogram.currentScores == listOf(0.9) }

        view.match("second")
        waitFor { !view.isRunning() && histogram.currentScores == listOf(0.2) }

        // Switching back to the cached first query must also restore the histogram scores.
        view.match("first")
        waitFor { !view.isRunning() }
        assertEquals(listOf(0.9), histogram.currentScores)
    }

    fun `test editing reference cancels an in-flight match`() {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val view =
            CodeMatchView(null, decisions = {
                {
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        stopped.complete(Unit)
                    }
                }
            })
        Disposer.register(testRootDisposable, view)
        view.updateFiles(listOf(codeFile("A.txt", "alpha\nbeta\ngamma\ndelta")))
        waitFor { view.files.isNotEmpty() }
        view.setReference(CodeMatchReference("alpha"))
        view.match("first")
        waitFor { started.isCompleted }

        view.referenceCodeArea.append(" edited")
        assertFalse(view.isRunning())
        assertNull(view.currentExport())
        waitFor { stopped.isCompleted }
        assertEquals("Match", view.matchButton.text)
        assertNull(view.currentExport())
    }

    fun `test From editor tracks most recently active text editor via FileEditorManagerListener`() {
        val first = myFixture.configureByText("First.txt", "first line\n")
        val second = myFixture.configureByText("Second.txt", "second line\n")
        val manager = FileEditorManager.getInstance(project)
        var preferredSeen: Editor? = null
        val view =
            CodeMatchView(project, captureEditor = { _, preferred ->
                preferredSeen = preferred
                preferred?.let { CodeMatchReference("captured", filePath = "Second.txt") }
            })
        Disposer.register(testRootDisposable, view)

        manager.openFile(first.virtualFile, true)
        manager.openFile(second.virtualFile, true)
        val secondEditor = (manager.getSelectedEditor(second.virtualFile) as TextEditor).editor

        view.fromEditorButton.doClick()
        assertSame(secondEditor, preferredSeen)
        assertEquals("Second.txt", view.currentReference()?.filePath)
    }
}
