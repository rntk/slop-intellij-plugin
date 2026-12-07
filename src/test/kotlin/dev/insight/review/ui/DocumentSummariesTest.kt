package dev.insight.review.ui

import dev.insight.codereview.CodeFile
import dev.insight.review.ReviewSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.event.MouseEvent
import java.awt.geom.Point2D

class DocumentSummariesTest {
    @Test
    fun testFullSummaryAppearsOnlyWhileFileIsHoveredAndCanExceedSectionHeight() {
        val file = CodeFile("Entry.kt", "/repo/Entry.kt", "fun run() {}")
        val panel =
            object : DocumentColumnsPanel() {
                init {
                    layoutDocument(listOf(file), mapOf(file.path to "A complete summary.\n".repeat(300)), emptyList(), 0)
                }

                override fun openFile(file: ReviewSource) {}

                override fun isSelected(item: RailItem) = false

                override fun select(item: RailItem) {}
            }.apply {
                animated = false
                setSize(1600, 600)
            }
        val section = panel.sectionBounds(0)!!
        val idle = panel.preferredDocumentSize()
        assertNull(panel.shownNote())
        val at = panel.screenOf(Point2D.Double(section.centerX, section.y + section.height - 2.0))
        panel.dispatchEvent(MouseEvent(panel, MouseEvent.MOUSE_MOVED, 0, 0, at.x.toInt(), at.y.toInt(), 0, false))
        val note = panel.shownNote()!!
        assertEquals("summary:${file.path}", note.name)
        assertTrue(note.isVisible)
        assertTrue(note.height > section.height)
        // The note lies over the margin; the document keeps its layout.
        assertEquals(idle, panel.preferredDocumentSize())
        panel.dispatchEvent(MouseEvent(panel, MouseEvent.MOUSE_EXITED, 0, 0, -5, -5, 0, false))
        assertNull(panel.shownNote())
    }
}
