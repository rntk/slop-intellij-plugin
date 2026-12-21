package dev.insight.codereview

import java.io.IOException
import java.io.RandomAccessFile
import java.lang.ref.Cleaner
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Keeps the compressed captured text of loaded [CodeFile]s in temporary files instead of the Java heap, so a scope's
 * memory no longer grows with the size of its sources. The text is exactly what was captured, unsaved edits included;
 * reading it never consults the document or the VFS again.
 *
 * Text is appended to a segment file; a segment is replaced by a new one once it exceeds [segmentBytes], and an old
 * segment's file is deleted as soon as no [Blob] refers to it any more. Blobs with the same fingerprint in one segment
 * are written once. Thread-safe.
 */
internal class CodeTextStore(
    private val directory: Path,
    private val segmentBytes: Long = DEFAULT_SEGMENT_BYTES,
) : AutoCloseable {
    /** Compressed bytes at [offset] in [segment]. Holding a blob keeps its segment file. */
    class Blob internal constructor(
        internal val segment: Segment,
        internal val offset: Long,
        val size: Int,
    )

    /** One append-only temporary file; [Cleaner] closes and deletes it once unreachable. */
    class Segment internal constructor(
        internal val state: SegmentState,
    ) {
        internal val written = ConcurrentHashMap<String, Blob>()
    }

    /**
     * What the cleaner releases: deliberately free of references to its [Segment]. Once run it leaves [cleanables], the
     * store's handles that [close] cleans, so the Cleaner thread keeps no action (and no plugin class loader) after it.
     */
    internal class SegmentState(
        val path: Path,
        /** Not a FileChannel: an interrupted reader would close a channel for every file in the segment. */
        val file: RandomAccessFile,
        private val cleanables: MutableMap<SegmentState, Cleaner.Cleanable>,
    ) : Runnable {
        @Volatile var size: Long = 0

        override fun run() {
            cleanables.remove(this)
            try {
                synchronized(this) { file.close() }
            } catch (_: IOException) {
            }
            try {
                Files.deleteIfExists(path)
            } catch (_: IOException) {
            }
        }
    }

    private val lock = Any()
    private var current: Segment? = null
    private val segments = mutableListOf<WeakReference<Segment>>()

    /** The cleaner registrations of segments not released yet; [close] cleans them, which unregisters them too. */
    private val cleanables = ConcurrentHashMap<SegmentState, Cleaner.Cleanable>()

    @Volatile private var closed = false

    init {
        deleteAbandoned()
    }

    /** Writes [compressed] for [fingerprint], or returns the blob already written for it; null when the disk fails. */
    fun put(
        fingerprint: String,
        compressed: ByteArray,
    ): Blob? =
        synchronized(lock) {
            if (closed) return null
            try {
                current
                    ?.written
                    ?.get(fingerprint)
                    ?.takeIf { it.size == compressed.size }
                    ?.let { return it }
                val segment = segmentFor(compressed.size)
                val state = segment.state
                val offset = state.size
                synchronized(state) {
                    state.file.seek(offset)
                    state.file.write(compressed)
                }
                state.size = offset + compressed.size
                Blob(segment, offset, compressed.size).also { segment.written[fingerprint] = it }
            } catch (_: IOException) {
                null
            }
        }

    /** The compressed bytes of [blob]; throws once the store is closed. */
    fun read(blob: Blob): ByteArray {
        check(!closed) { "The code text store is closed" }
        val bytes = ByteArray(blob.size)
        val state = blob.segment.state
        synchronized(state) {
            state.file.seek(blob.offset)
            state.file.readFully(bytes)
        }
        return bytes
    }

    /** The files of the segments still referenced, for tests and diagnostics. */
    internal val liveSegmentFiles: List<Path>
        get() = synchronized(lock) { segments.mapNotNull { it.get()?.state?.path } }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            current = null
            // Cleaning, unlike running the action, also unregisters it from the Cleaner thread; it runs at most once.
            cleanables.values.toList().forEach { it.clean() }
            segments.clear()
        }
        // The shared text cache is static: without this it keeps the closed project's files and decoded text alive.
        CodeFile.forgetCachedCodeText(this)
    }

    private fun segmentFor(size: Int): Segment {
        current?.takeIf { it.state.size == 0L || it.state.size + size <= segmentBytes }?.let { return it }
        Files.createDirectories(directory)
        val path = Files.createTempFile(directory, PREFIX, ".bin")
        path.toFile().deleteOnExit()
        val state = SegmentState(path, RandomAccessFile(path.toFile(), "rw"), cleanables)
        val segment = Segment(state)
        cleanables[state] = CLEANER.register(segment, state)
        segments.removeAll { it.get() == null }
        segments += WeakReference(segment)
        current = segment
        return segment
    }

    /** Segment files a crashed IDE left behind; a running IDE keeps writing to and reading its own files. */
    private fun deleteAbandoned() {
        try {
            if (!Files.isDirectory(directory)) return
            val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
            Files.newDirectoryStream(directory, "$PREFIX*.bin").use { files ->
                for (file in files) {
                    try {
                        if (Files.getLastModifiedTime(file).toMillis() < cutoff) Files.deleteIfExists(file)
                    } catch (_: IOException) {
                    }
                }
            }
        } catch (_: IOException) {
        }
    }

    companion object {
        const val DEFAULT_SEGMENT_BYTES: Long = 256L * 1024 * 1024
        private const val PREFIX = "code-text-"
        private val CLEANER: Cleaner = Cleaner.create()
    }
}
