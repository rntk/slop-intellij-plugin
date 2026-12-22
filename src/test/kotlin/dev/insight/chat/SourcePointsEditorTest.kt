package dev.insight.chat

import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import dev.insight.agent.SourcePoint
import dev.insight.agent.ToolInputException
import dev.insight.testing.descendants
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import javax.swing.JTextArea

@Suppress("ktlint:standard:function-naming")
class SourcePointsEditorTest : FileEditorManagerTestCase() {
    fun `test calls append independent editors and comments even for the same file and line`() {
        val points = SourcePoints(project, "Test")
        val manager = FileEditorManager.getInstance(project)
        try {
            val text = "first\nsecond\nthird\n"
            show(points, SourcePoint("src/a.kt", 2, comment = "First comment"), text)
            show(points, SourcePoint("src/a.kt", 2, 3, "Second comment"), text)
            val fileEditor = manager.getEditors(points.file).single()
            val editors = viewers().filter { it.document.text == text }
            assertEquals(2, editors.size)
            assertEquals(listOf(1, 1), editors.map { it.caretModel.logicalPosition.line })
            assertTrue(editors.all { it.isViewer && it.settings.isLineNumbersShown })
            assertEquals(
                listOf(1, 2),
                editors.map {
                    it.markupModel.allHighlighters.single().let { mark ->
                        assertEquals(HighlighterTargetArea.LINES_IN_RANGE, mark.targetArea)
                        assertNotNull(mark.getTextAttributes(EditorColorsManager.getInstance().globalScheme)?.backgroundColor)
                        it.document.getLineNumber(mark.endOffset)
                    }
                },
            )
            assertEquals(
                listOf("First comment", "Second comment"),
                descendants(fileEditor.component).filterIsInstance<JTextArea>().map { it.text },
            )

            // Closing releases native editors; opening again reconstructs every column from its snapshot.
            manager.closeFile(points.file)
            assertTrue(editors.all { it.isDisposed })
            assertEquals(2, points.points.size)
            manager.openFile(points.file, false)
            assertEquals(2, viewers().count { it.document.text == text })
            points.clear()
            assertFalse(manager.isFileOpen(points.file))
            assertTrue(points.points.isEmpty())
            assertTrue(viewers().none { it.document.text == text })
        } finally {
            points.dispose()
        }
        assertFalse(SourcePointsEditorProvider().accept(project, points.file))
    }

    fun `test invalid ranges do not open or append and snapshot documents normalize newlines`() {
        val points = SourcePoints(project, "Test")
        try {
            for (point in listOf(SourcePoint("a.kt", 0), SourcePoint("a.kt", 3), SourcePoint("a.kt", 2, 1))) {
                try {
                    show(points, point, "one\r\ntwo")
                    fail(point.toString())
                } catch (_: ToolInputException) {
                }
            }
            assertTrue(points.points.isEmpty())
            assertFalse(FileEditorManager.getInstance(project).isFileOpen(points.file))
            show(points, SourcePoint("a.kt", 2), "one\r\ntwo")
            assertEquals(
                "one\ntwo",
                points.points
                    .single()
                    .content.text,
            )
            assertEquals("one\ntwo", viewers().single { it.document.text == "one\ntwo" }.document.text)
            assertTrue(
                descendants(
                    FileEditorManager
                        .getInstance(project)
                        .getEditors(points.file)
                        .single()
                        .component,
                ).none { it is JTextArea },
            )
        } finally {
            points.dispose()
        }
    }

    fun `test end beyond EOF highlights available lines and reports the actual range`() {
        val points = SourcePoints(project, "Test")
        try {
            val result = show(points, SourcePoint("flows/code-review.md", 1, 200), "one\ntwo")
            assertTrue(result, result.startsWith("Showing flows/code-review.md:1-2 "))
            assertEquals(
                2,
                points.points
                    .single()
                    .point.endLine,
            )
            val editor = viewers().single { it.document.text == "one\ntwo" }
            assertEquals(
                1,
                editor.document.getLineNumber(
                    editor.markupModel.allHighlighters
                        .single()
                        .endOffset,
                ),
            )
        } finally {
            points.dispose()
        }
    }

    fun `test a spilled snapshot loads when the columns are reopened`() {
        val points = SourcePoints(project, "Test")
        val manager = FileEditorManager.getInstance(project)
        val text = "a line of captured source\n".repeat(200)
        try {
            show(points, SourcePoint("a.kt", 42), text)
            assertTrue(
                points.points
                    .single()
                    .content.spilled,
            )
            PlatformTestUtil.waitWithEventsDispatching("Spilled column should load", { viewers().any { it.document.text == text } }, 10)
            val initial = viewers().single { it.document.text == text }
            manager.closeFile(points.file)
            assertTrue(initial.isDisposed)

            manager.openFile(points.file, false)
            PlatformTestUtil.waitWithEventsDispatching("Reopened column should load", { viewers().any { it.document.text == text } }, 10)
            assertEquals(
                41,
                viewers()
                    .single { it.document.text == text }
                    .caretModel.logicalPosition.line,
            )
        } finally {
            points.dispose()
        }
    }

    private fun show(
        points: SourcePoints,
        point: SourcePoint,
        text: String,
    ): String {
        val request = CoroutineScope(Dispatchers.Default).async { points.show(point, { text }) }
        try {
            PlatformTestUtil.waitWithEventsDispatching("Source point should open", { request.isCompleted }, 10)
            return runBlockingWithTimeout { request.await() }
        } finally {
            request.cancel()
        }
    }

    private fun viewers() =
        EditorFactory.getInstance().allEditors.filterIsInstance<EditorEx>().filter {
            it.project == project &&
                !it.isDisposed
        }
}
