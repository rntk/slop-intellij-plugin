package dev.insight.review.ui

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.review.ReviewVocabulary
import dev.insight.testing.selfAndDescendants

class ReviewLauncherTest : BasePlatformTestCase() {
    fun testStartPageShowsDiffOnLeftCodeScopeOnRightAndTools() {
        val launcher = ReviewLauncher.getInstance(project)
        val manager = FileEditorManager.getInstance(project)
        var started = ""
        val diff = startScreen(project, ReviewVocabulary.DIFF) { started = "diff" }
        val code = startScreen(project, ReviewVocabulary.CODE) { started = "code" }
        try {
            assertSame(launcher.file, diff.file)
            assertSame(launcher.file, code.file)
            assertEquals("Review: Start", launcher.file.name)
            val splitter = selfAndDescendants(launcher.page).filterIsInstance<com.intellij.ui.JBSplitter>().single()
            assertSame(diff.page, splitter.firstComponent)
            assertSame(code.page, splitter.secondComponent)
            assertEquals(listOf("Report viewer", "Canvas sessions", "API logs"), launcher.toolTiles.map { it.title })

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
}
