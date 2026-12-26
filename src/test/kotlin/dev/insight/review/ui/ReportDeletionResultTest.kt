package dev.insight.review.ui

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class ReportDeletionResultTest : BasePlatformTestCase() {
    private val text = "one two three four"

    private fun report(): VirtualFile = myFixture.addFileToProject("reports/a.md", text).virtualFile

    private fun VirtualFile.diskText() = contentsToByteArray().toString(Charsets.UTF_8)

    private fun delete(
        file: VirtualFile?,
        shownText: String? = text,
        stillShown: () -> Boolean = { true },
    ) = deleteFromReportFile(project, file, shownText, listOf(4..7, 14..17), stillShown)

    fun testDeletesEveryRangeAndSavesTheFile() {
        val file = report()

        val result = delete(file) as ReportDeletionResult.Deleted

        assertEquals("one three ", result.document.text)
        assertEquals("one three ", file.diskText())
    }

    fun testTheShownTextMayBeOnlyTheStartOfTheFile() {
        val file = myFixture.addFileToProject("reports/long.md", "$text and more").virtualFile

        assertTrue(delete(file) is ReportDeletionResult.Deleted)

        assertEquals("one three  and more", file.diskText())
    }

    fun testAFileThatNoLongerHoldsTheShownTextIsLeftAlone() {
        val file = report()
        val document = FileDocumentManager.getInstance().getDocument(file)!!
        WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "New ") }

        assertEquals(ReportDeletionResult.SourceChanged, delete(file))

        assertEquals("New $text", document.text)
        assertEquals(ReportDeletionResult.SourceChanged, delete(file, shownText = null))
    }

    fun testAMissingFileCountsAsChanged() {
        assertEquals(ReportDeletionResult.SourceChanged, delete(null))
        val file = report()
        WriteCommandAction.runWriteCommandAction(project) { file.delete(this) }
        assertEquals(ReportDeletionResult.SourceChanged, delete(file))
    }

    fun testNothingIsDeletedOnceAnotherReportIsShown() {
        val file = report()

        assertEquals(ReportDeletionResult.Abandoned, delete(file, stillShown = { false }))

        assertEquals(text, file.diskText())
    }
}
