package dev.insight.canvas

import com.intellij.openapi.Disposable
import com.intellij.util.concurrency.AppExecutorUtil
import dev.insight.ui.zoomScaled
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.lang.ref.SoftReference
import java.util.Base64
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import javax.imageio.ImageIO
import javax.swing.JComponent
import javax.swing.SwingUtilities

/** One shared background worker, so scrolling past many released previews decodes them one at a time, off the EDT. */
private val imageDecodeWorker: Executor by lazy {
    AppExecutorUtil.createBoundedApplicationPoolExecutor("Insight Canvas Image Decode", 1)
}

/**
 * A bounded snapshot painted at canvas zoom; the original opens through the card's Open file link. Image cards never
 * hibernate, so only the size is kept: the bitmap is decoded on [decodeExecutor] when a paint finds it missing and held
 * softly, letting off-screen cards release it. An image that fails to decode is not retried.
 *
 * The decode state is confined to the EDT; [uiExecutor] delivers results there.
 */
internal class CanvasImagePreview(
    private val base64: String,
    private val decodeExecutor: Executor = imageDecodeWorker,
    private val uiExecutor: Executor = Executor(SwingUtilities::invokeLater),
    private val zoom: () -> Double,
) : JComponent(),
    Disposable {
    private val size: Dimension? = runCatching { imageSize(Base64.getDecoder().decode(base64)) }.getOrNull()
    private var bitmap = SoftReference<BufferedImage>(null)
    private var pending: FutureTask<Unit>? = null
    private var disposed = false
    private var failed = size == null

    init {
        name = "canvas-image-preview"
        toolTipText = "Image snapshot; Open file shows the original in the IDE"
    }

    /** The decoded snapshot, or null while it is missing; never decodes. */
    internal fun image(): BufferedImage? = bitmap.get()

    /**
     * Schedules one background decode when the snapshot is missing and decodable, then repaints with the result. The
     * queued task is cancelled on [dispose], which also releases what it captured, so a closed canvas neither holds the
     * shared worker nor stays reachable from its queue.
     */
    internal fun requestImage() {
        if (disposed || failed || pending != null || bitmap.get() != null) return
        val data = base64
        val ui = uiExecutor
        lateinit var task: FutureTask<Unit>
        task =
            FutureTask {
                val result =
                    try {
                        DecodeResult.Done(ImageIO.read(ByteArrayInputStream(Base64.getDecoder().decode(data))))
                    } catch (_: OutOfMemoryError) {
                        DecodeResult.Retry
                    } catch (_: Exception) {
                        DecodeResult.Done(null)
                    }
                ui.execute { publish(task, result) }
            }
        pending = task
        decodeExecutor.execute(task)
    }

    private fun publish(
        task: FutureTask<Unit>,
        result: DecodeResult,
    ) {
        // A result of a cancelled or superseded request is dropped.
        if (disposed || pending !== task) return
        pending = null
        if (result is DecodeResult.Done) {
            if (result.image == null) {
                failed = true
            } else {
                bitmap = SoftReference(result.image)
                repaint()
            }
        }
    }

    /** Cancels a queued decode and drops the snapshot; the preview never decodes again. Call on the EDT. */
    override fun dispose() {
        disposed = true
        pending?.cancel(false)
        pending = null
        bitmap.clear()
    }

    /** Drops the decoded snapshot as the garbage collector would under memory pressure; for tests. */
    internal fun releaseImage() = bitmap.clear()

    override fun getPreferredSize(): Dimension {
        val size = size ?: return Dimension(zoomScaled(200, zoom()), zoomScaled(30, zoom()))
        val scale = minOf(1.0, 520.0 / size.width, 420.0 / size.height) * zoom()
        return Dimension((size.width * scale).toInt().coerceAtLeast(1), (size.height * scale).toInt().coerceAtLeast(1))
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val image = image() ?: return requestImage()
        val graphics = g.create() as Graphics2D
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            val scale = minOf(width.toDouble() / image.width, height.toDouble() / image.height)
            graphics.drawImage(image, 0, 0, (image.width * scale).toInt(), (image.height * scale).toInt(), null)
        } finally {
            graphics.dispose()
        }
    }

    /** [Done] with null for an unreadable image; [Retry] when memory ran out, so a later paint may try again. */
    private sealed interface DecodeResult {
        class Done(
            val image: BufferedImage?,
        ) : DecodeResult

        data object Retry : DecodeResult
    }
}

/** The pixel size stored in an image's header, without decoding its pixels; null when no reader accepts it. */
private fun imageSize(bytes: ByteArray): Dimension? =
    ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { stream ->
        val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull() ?: return null
        try {
            reader.input = stream
            Dimension(reader.getWidth(0), reader.getHeight(0)).takeIf { it.width > 0 && it.height > 0 }
        } finally {
            reader.dispose()
        }
    }
