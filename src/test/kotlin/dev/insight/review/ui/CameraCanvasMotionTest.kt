package dev.insight.review.ui

import dev.insight.ui.UiMotion
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Dimension
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.geom.Rectangle2D
import javax.swing.SwingUtilities

class CameraCanvasMotionTest {
    private class Canvas : CameraCanvas() {
        override val contentSize = Dimension(4000, 4000)

        @Volatile
        var lastRepaint = 0L

        override fun repaint() {
            lastRepaint = System.nanoTime()
            super.repaint()
        }

        override fun paintDocument(
            g: Graphics2D,
            visible: Rectangle2D,
            zoom: Double,
        ) = Unit

        fun focus(target: Rectangle2D) = focusOn(target, null)
    }

    private val previous = UiMotion.reducedMotionOverride

    @After
    fun restoreMotion() {
        UiMotion.reducedMotionOverride = previous
    }

    @Test
    fun testCameraFliesUnlessMotionIsReduced() =
        withCanvas { canvas ->
            onEdt {
                UiMotion.reducedMotionOverride = false
                canvas.zoomTo(canvas.camera.zoom * 1.5)
                assertNotEquals(canvas.targetZoom, canvas.camera.zoom, 1e-9)

                UiMotion.reducedMotionOverride = true
                val target = canvas.targetZoom * 0.8
                canvas.zoomTo(target)
                assertEquals(target, canvas.camera.zoom, 1e-9)
            }
        }

    @Test
    fun testFocusOutlineIsStillRemovedWithReducedMotion() =
        withCanvas { canvas ->
            UiMotion.reducedMotionOverride = true
            var focused = 0L
            onEdt {
                canvas.focus(Rectangle(100, 100, 200, 100))
                focused = System.nanoTime()
            }
            // Without a repaint once its time is up, the outline would stay on screen until something else painted.
            val expired = focused + 850_000_000L
            val deadline = focused + 10_000_000_000L
            while (canvas.lastRepaint < expired && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue("the expired outline should be repainted away", canvas.lastRepaint >= expired)
        }

    private fun withCanvas(body: (Canvas) -> Unit) {
        lateinit var canvas: Canvas
        onEdt {
            canvas = Canvas()
            canvas.setSize(800, 600)
            canvas.animated = true
        }
        try {
            body(canvas)
        } finally {
            onEdt { canvas.dispose() }
        }
    }

    private fun onEdt(body: () -> Unit) {
        var failure: Throwable? = null
        SwingUtilities.invokeAndWait { failure = runCatching(body).exceptionOrNull() }
        failure?.let { throw it }
    }
}
