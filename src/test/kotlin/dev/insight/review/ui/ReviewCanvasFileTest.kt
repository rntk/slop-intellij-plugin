package dev.insight.review.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import javax.swing.JComponent
import javax.swing.JPanel

class ReviewCanvasFileTest : BasePlatformTestCase() {
    fun testInvalidatedFileDropsItsOwner() {
        val canvas = JPanel()
        val file =
            ReviewCanvasFile(
                object : ReviewCanvasOwner {
                    override val canvas: JComponent = canvas
                    override val isDisposed = false
                    override val canvasTitle = "Review"

                    override fun canvasSelected() = Unit
                },
            )
        file.renameReview("Views")
        assertSame(canvas, file.review.canvas)
        assertTrue(ReviewCanvasEditorProvider().accept(project, file))

        file.setValid(false)

        assertTrue("A closed file kept in history must not hold the review", file.review.isDisposed)
        assertNotSame(canvas, file.review.canvas)
        assertEquals("Review", file.review.canvasTitle)
        assertFalse(ReviewCanvasEditorProvider().accept(project, file))
    }
}
