package dev.insight.review

/**
 * A value worked out for one snapshot's file list, such as a PSI count: it reads as absent once [files] returns another list.
 * Snapshots replace their file list on every change, so identity tells whether the value still describes them.
 */
internal class SnapshotBound<V : Any>(
    private val files: () -> List<*>,
) {
    private var of: List<*>? = null
    private var value: V? = null

    /** The value for the current files, else null; a value of an older snapshot is dropped so it can't pin that snapshot. */
    val current: V? get() {
        dropStale()
        return value
    }

    /** Forgets the value once the snapshot moved on, releasing the old file list it was computed for. */
    fun dropStale() {
        if (of !== files()) clear()
    }

    /** Keeps [value] for [files], unless the snapshot moved on since they were read. */
    fun set(
        files: List<*>,
        value: V,
    ): Boolean {
        if (files !== this.files()) return false
        of = files
        this.value = value
        return true
    }

    /** The value for the current files, computing and keeping it first when there is none. */
    fun getOrPut(compute: (List<*>) -> V): V = current ?: files().let { files -> compute(files).also { set(files, it) } }

    fun clear() {
        of = null
        value = null
    }
}
