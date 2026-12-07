package dev.insight.review.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.geom.Point2D
import java.awt.geom.Rectangle2D

class DocumentCameraTest {
    private val frame = CameraFrame(800.0, 600.0, 1000.0, 5000.0)

    @Test
    fun zoomingAroundAPointKeepsTheContentUnderIt() {
        val camera = DocumentCamera(0.5, 100.0, 300.0)
        val anchor = Point2D.Double(240.0, 130.0)
        val before = camera.toDocument(anchor)
        val after = camera.zoomAround(anchor, 1.7).toDocument(anchor)
        assertEquals(before.x, after.x, 1e-9)
        assertEquals(before.y, after.y, 1e-9)
    }

    @Test
    fun clampFillsTheViewportWithLongContentAndKeepsShortContentInsideWithoutMovingIt() {
        assertEquals(0.0, DocumentCameras.clamp(DocumentCamera(1.0, -50.0, -10.0), frame).y, 0.0)
        assertEquals(4400.0, DocumentCameras.clamp(DocumentCamera(1.0, 0.0, 9000.0), frame).y, 0.0)
        // At 25% the 1000 px wide document is 250 px on screen: anywhere inside the viewport is fine.
        val shortX = DocumentCameras.clamp(DocumentCamera(0.25, -400.0, 0.0), frame).x
        assertEquals(-400.0, shortX, 0.0)
        assertEquals(1000.0 - 3200.0, DocumentCameras.clamp(DocumentCamera(0.25, -9000.0, 0.0), frame).x, 0.0)
    }

    @Test
    fun revealMovesOnlyAsFarAsNeededAndKeepsTheStickyHeaderClear() {
        val camera = DocumentCamera(1.0, 0.0, 1000.0)
        // Already visible: no move.
        assertEquals(camera, DocumentCameras.reveal(camera, Rectangle2D.Double(10.0, 1200.0, 100.0, 50.0), frame, 30.0, 8.0))
        // Below the viewport: its bottom comes just into view.
        val below = DocumentCameras.reveal(camera, Rectangle2D.Double(10.0, 1700.0, 100.0, 50.0), frame, 30.0, 8.0)
        assertEquals(1700.0 + 50 + 8 - 600, below.y, 1e-9)
        // Above, under the header: its top lands below the header.
        val above = DocumentCameras.reveal(camera, Rectangle2D.Double(10.0, 1010.0, 100.0, 50.0), frame, 30.0, 8.0)
        assertEquals(1010.0 - 30 - 8, above.y, 1e-9)
        // Taller than the viewport: its start goes to the top.
        val tall = DocumentCameras.reveal(camera, Rectangle2D.Double(10.0, 1700.0, 100.0, 900.0), frame, 30.0, 8.0)
        assertEquals(1700.0 - 30 - 8, tall.y, 1e-9)
    }

    @Test
    fun aZoomWithAStillPointOnScreenKeepsItStillThroughTheFlight() {
        val from = DocumentCamera(0.4, 0.0, 1000.0)
        val still = Point2D.Double(300.0, 200.0)
        val to = from.zoomAround(still, 1.0)
        val flight = DocumentCameras.flight(from, to, 800.0, 600.0)
        val target = from.toDocument(still)
        for (step in 0..10) {
            val camera = flight.at(step / 10.0)
            val screen = camera.toScreen(target)
            assertEquals(still.x, screen.x, 1e-6)
            assertEquals(still.y, screen.y, 1e-6)
        }
        assertEquals(to, flight.at(1.0))
    }

    @Test
    fun aLongJumpZoomsOutOnTheWayAndLandsExactly() {
        val from = DocumentCamera(1.0, 0.0, 0.0)
        val to = DocumentCamera(1.0, 0.0, 4000.0)
        val flight = DocumentCameras.flight(from, to, 800.0, 600.0)
        val middle = flight.at(0.5)
        assertTrue("${middle.zoom}", middle.zoom < 0.5)
        val end = flight.at(1.0)
        assertEquals(to, end)
        val almost = flight.at(0.999)
        assertEquals(to.zoom, almost.zoom, 0.01)
        assertEquals(to.y, almost.y, 5.0)
    }
}
