package dev.insight.review.ui

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.review.ReviewVocabulary
import javax.swing.JPanel

class ReviewLauncherTest : BasePlatformTestCase() {
    fun `test the Start page shows the diff on the left, the code scope on the right, and the tools`() {
        val launcher = ReviewLauncher.getInstance(project)
        val manager = FileEditorManager.getInstance(project)
        var started = ""
        val diff = screen(ReviewVocabulary.DIFF) { started = "diff" }
        val code = screen(ReviewVocabulary.CODE) { started = "code" }
        try {
            assertSame(launcher.file, diff.file)
            assertSame(launcher.file, code.file)
            assertEquals("Review: Start", launcher.file.name)
            val splitter = descendants(launcher.page).filterIsInstance<com.intellij.ui.JBSplitter>().single()
            assertSame(diff.page, splitter.firstComponent)
            assertSame(code.page, splitter.secondComponent)
            assertEquals(listOf("Report viewer", "Canvas sessions", "API logs"), launcher.toolsGrid.tiles.map { it.title })

            code.open()
            assertTrue(manager.isFileOpen(launcher.file))
            code.continueButton.doClick()
            assertEquals("code", started)
            assertFalse("Starting a flow closes the Start page", manager.isFileOpen(launcher.file))

            diff.open()
            Disposer.dispose(diff)
            assertTrue("A detached column leaves a placeholder", splitter.firstComponent !== diff.page)
            assertTrue(manager.isFileOpen(launcher.file))
            Disposer.dispose(code)
            assertFalse("The Start page closes with its last column", manager.isFileOpen(launcher.file))
        } finally {
            Disposer.dispose(diff)
            Disposer.dispose(code)
        }
    }

    private fun screen(
        vocabulary: ReviewVocabulary,
        proceed: () -> Unit,
    ) = ReviewStartScreen(
        project,
        vocabulary,
        ReviewStartText("Review", "", "Source", "", "Files", ""),
        JPanel(),
        JPanel(),
    ) { proceed() }

    private fun descendants(component: java.awt.Component): Sequence<java.awt.Component> =
        sequenceOf(component) +
            ((component as? java.awt.Container)?.components?.asSequence()?.flatMap(::descendants) ?: emptySequence())
}
