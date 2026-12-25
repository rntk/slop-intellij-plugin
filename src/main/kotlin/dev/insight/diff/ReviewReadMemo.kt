package dev.insight.diff

import dev.insight.model.ReviewFile
import java.util.concurrent.ConcurrentHashMap

/**
 * Which version of each file a review last read, by absolute path, and the fingerprint and text size it got. Holds no file text. Loads
 * run on IO and a cancelled one can overlap the next, hence the concurrent map.
 */
internal class ReviewReadMemo {
    /** [textChars] counts both sides, whether or not the review kept them. */
    class Read(
        val version: String,
        val fingerprint: String,
        val textChars: Long,
    )

    private val entries = ConcurrentHashMap<String, Read>()

    fun read(
        path: String,
        version: String?,
    ): Read? = entries[path]?.takeIf { it.version == version }

    /** Unreadable content is not remembered: the read may have failed only this time. */
    fun remember(
        path: String,
        version: String?,
        file: ReviewFile,
        textChars: Long,
    ) {
        if (version == null || (!file.textOmitted && (file.before == null || file.after == null))) {
            entries.remove(path)
        } else {
            entries[path] = Read(version, file.fingerprint, textChars)
        }
    }

    fun retain(paths: Set<String>) {
        entries.keys.retainAll(paths)
    }
}
