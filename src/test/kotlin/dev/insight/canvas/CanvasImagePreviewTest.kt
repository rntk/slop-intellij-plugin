package dev.insight.canvas

import com.intellij.util.ui.JBUI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Dimension
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.swing.SwingUtilities

class CanvasImagePreviewTest {
    private fun pngBytes(
        width: Int,
        height: Int,
    ): ByteArray =
        ByteArrayOutputStream()
            .also {
                ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", it)
            }.toByteArray()

    private fun png(
        width: Int,
        height: Int,
    ): String = Base64.getEncoder().encodeToString(pngBytes(width, height))

    /** Holds decode tasks until [runAll], so tests can see that requesting an image never decodes in place. */
    private class QueuedExecutor : Executor {
        val tasks = ArrayList<Runnable>()
        var executed = 0

        override fun execute(command: Runnable) {
            tasks += command
        }

        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeAt(0).run().also { executed++ }
        }
    }

    private val direct = Executor { it.run() }

    @Test fun `decodes in the background once and again after the bitmap is released`() {
        val decoder = QueuedExecutor()
        val preview = CanvasImagePreview(png(1040, 210), decoder, direct) { 1.0 }
        assertEquals(Dimension(520, 105), preview.preferredSize)
        preview.requestImage()
        preview.requestImage()
        assertNull(preview.image())
        assertEquals(1, decoder.tasks.size)
        decoder.runAll()
        val first = preview.image()!!
        assertEquals(1040, first.width)
        preview.requestImage()
        assertSame(first, preview.image())
        assertEquals(0, decoder.tasks.size)

        preview.releaseImage()
        assertNull(preview.image())
        preview.requestImage()
        decoder.runAll()
        val second = preview.image()!!
        assertNotSame(first, second)
        assertEquals(210, second.height)
        assertEquals(2, decoder.executed)
    }

    @Test fun `an image whose header reads but pixels do not is decoded only once`() {
        val decoder = QueuedExecutor()
        val truncated = pngBytes(64, 32).copyOf(40)
        val preview = CanvasImagePreview(Base64.getEncoder().encodeToString(truncated), decoder, direct) { 1.0 }
        assertEquals(Dimension(64, 32), preview.preferredSize)
        preview.requestImage()
        decoder.runAll()
        assertNull(preview.image())
        preview.requestImage()
        preview.requestImage()
        assertEquals(0, decoder.tasks.size)
        assertEquals(1, decoder.executed)
    }

    @Test fun `an unreadable image keeps the placeholder size, paints nothing and never decodes`() {
        val decoder = QueuedExecutor()
        val preview = CanvasImagePreview(Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3)), decoder, direct) { 1.0 }
        preview.requestImage()
        assertEquals(0, decoder.tasks.size)
        assertNull(preview.image())
        assertEquals(Dimension(JBUI.scale(200), JBUI.scale(30)), preview.preferredSize)
    }

    @Test fun `disposing cancels a queued decode and drops a result already in flight`() {
        val decoder = QueuedExecutor()
        val queued = CanvasImagePreview(png(16, 16), decoder, direct) { 1.0 }
        queued.requestImage()
        queued.dispose()
        decoder.runAll()
        assertNull(queued.image())
        queued.requestImage()
        assertEquals(0, decoder.tasks.size)

        val ui = QueuedExecutor()
        val inFlight = CanvasImagePreview(png(16, 16), decoder, ui) { 1.0 }
        inFlight.requestImage()
        decoder.runAll()
        assertEquals(1, ui.tasks.size)
        inFlight.dispose()
        ui.runAll()
        assertNull(inFlight.image())
    }

    @Test fun `the default decode executor decodes off the calling thread`() {
        val published = CountDownLatch(1)
        var decodeThread: Thread? = null
        var caller: Thread? = null
        // A finished decode hands its result to the UI executor from the thread that decoded.
        val ui =
            Executor { command ->
                decodeThread = Thread.currentThread()
                SwingUtilities.invokeLater {
                    command.run()
                    published.countDown()
                }
            }
        val preview = CanvasImagePreview(png(8, 8), uiExecutor = ui) { 1.0 }
        SwingUtilities.invokeAndWait {
            caller = Thread.currentThread()
            preview.requestImage()
        }
        assertTrue("The decode should finish", published.await(10, TimeUnit.SECONDS))
        assertNotSame(caller, decodeThread)
        SwingUtilities.invokeAndWait { assertNotNull(preview.image()) }
    }
}
