package dev.insight.review.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.HeatFile
import java.awt.geom.Rectangle2D

class HeatmapScrollGeometryTest : BasePlatformTestCase() {
    private val track = Rectangle2D.Double(100.0, 0.0, 200.0, 8.0)

    fun testTheThumbsPositionOnItsTrackSetsTheScroll() {
        assertEquals(0, thumbScroll(100.0, track, 50.0, 600))
        assertEquals(300, thumbScroll(175.0, track, 50.0, 600))
        assertEquals(600, thumbScroll(250.0, track, 50.0, 600))
    }

    fun testDraggingPastEitherEndStopsThere() {
        assertEquals(0, thumbScroll(20.0, track, 50.0, 600))
        assertEquals(600, thumbScroll(900.0, track, 50.0, 600))
    }

    fun testAThumbFillingTheTrackDoesNotMove() {
        assertNull(thumbScroll(100.0, track, 200.0, 600))
    }

    private val path = "/root/A.txt"
    private val file = HeatFile("A.txt", path, (1..40).joinToString("\n") { "line $it" }, emptyList())

    private fun panel() = CodeHeatmapDocumentPanel(null, null) {}.apply { animated = false }

    fun testAFilesBoundsCoverTheAskedLinesClampedToTheFile() {
        val panel = panel()
        try {
            panel.setFiles(listOf(file))
            val whole = panel.fileBounds(path, 1..40)!!
            val row = whole.height / 40

            val lines = panel.fileBounds(path, 3..4)!!
            assertEquals(whole.y + 2 * row, lines.y)
            assertEquals(2 * row, lines.height)
            assertEquals(panel.fileBounds(path, 40..40), panel.fileBounds(path, 90..95))
            assertTrue("The file's header sits above its lines", panel.fileBounds(path)!!.y < whole.y)
            assertNull(panel.fileBounds("/root/Missing.txt"))
        } finally {
            panel.dispose()
        }
    }

    fun testRevealingBeforeThePanelHasASizeHappensOnceItGetsOne() {
        val panel = panel()
        try {
            panel.setFiles(listOf(file))
            assertFalse(panel.reveal("/root/Missing.txt"))
            assertTrue(panel.reveal(path, 30..31))
            val before = panel.camera

            panel.setSize(600, 300)
            panel.dispatchEvent(java.awt.event.ComponentEvent(panel, java.awt.event.ComponentEvent.COMPONENT_RESIZED))

            assertTrue("${panel.camera} after $before", panel.camera.y > before.y)
            val shown = panel.camera.toScreen(panel.fileBounds(path, 30..31)!!)
            assertTrue("$shown", shown.y >= 0 && shown.maxY <= 300)
        } finally {
            panel.dispose()
        }
    }
}
