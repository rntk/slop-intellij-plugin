package dev.insight.review.ui

import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource

/** Keeps a bounded set of line indexes across rebuilds of the same Atoms document. */
internal class AtomSourceIndexCache(
    private val budgetBytes: Long = 16L * 1024 * 1024,
) {
    private data class Snapshot(
        val path: String,
        val fingerprint: String,
        val patch: Boolean,
    )

    private data class Entry(
        val index: Any,
        val bytes: Long,
    )

    private val entries = LinkedHashMap<Snapshot, Entry>(16, 0.75f, true)
    private var retained: Set<Snapshot>? = null
    private var bytes = 0L

    @Synchronized
    fun cachedTextIndex(file: ReviewSource): TextLineIndex? = entries[file.snapshot()]?.index as? TextLineIndex

    @Synchronized
    fun cachedPatchIndex(file: PatchSource): PatchLineIndex? = entries[file.snapshot()]?.index as? PatchLineIndex

    fun textIndex(
        file: ReviewSource,
        cancelled: () -> Boolean = { false },
    ): TextLineIndex? {
        cachedTextIndex(file)?.let { return it }
        if (cancelled()) return null
        val text = file.text ?: return null
        if (cancelled()) return null
        val index = TextLineIndex(text)
        val key = file.snapshot()
        synchronized(this) {
            cachedTextIndex(file)?.let { return it }
            if (!cancelled()) put(key, Entry(index, 128L + 2L * text.length + 4L * index.lineCount))
        }
        return index
    }

    fun patchIndex(file: PatchSource): PatchLineIndex {
        cachedPatchIndex(file)?.let { return it }
        val index = PatchLineIndex(file.patch)
        val key = file.snapshot()
        synchronized(this) {
            cachedPatchIndex(file)?.let { return it }
            put(key, Entry(index, 128L + 2L * index.patch.length + 17L * index.lineCount))
        }
        return index
    }

    fun prewarmPatches(
        files: List<PatchSource>,
        cancelled: () -> Boolean,
    ) {
        for (file in files) {
            if (cancelled()) return
            patchIndex(file)
        }
    }

    /** Keeps snapshots from the current document and prevents old tasks from restoring retired indexes. */
    @Synchronized
    fun retain(files: List<ReviewSource>) {
        val keys = files.mapTo(HashSet()) { it.snapshot() }
        retained = keys
        entries.entries.removeIf { (key, entry) ->
            if (key in keys) return@removeIf false
            bytes -= entry.bytes
            true
        }
    }

    @Synchronized
    fun clear() {
        retained = emptySet()
        entries.clear()
        bytes = 0
    }

    private fun put(
        key: Snapshot,
        entry: Entry,
    ) {
        if (entry.bytes > budgetBytes || retained?.contains(key) == false) return
        entries[key] = entry
        bytes += entry.bytes
        val oldest = entries.values.iterator()
        while (bytes > budgetBytes) {
            bytes -= oldest.next().bytes
            oldest.remove()
        }
    }

    private fun ReviewSource.snapshot() = Snapshot(path, fingerprint, this is PatchSource)
}
