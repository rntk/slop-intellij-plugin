package dev.insight.review.ui

import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Thread-safe cache of line indexes for source files and patches. Prewarmed off the EDT in [AtomsPanel] so hovering a
 * sentence or diff does not build whole-file indexes on the UI thread.
 */
internal class AtomSourceIndexCache {
    private val textIndexes = IdentityHashMap<String, TextLineIndex>()
    private val patchIndexes = IdentityHashMap<String, PatchLineIndex>()
    private var retainedTexts: Set<String>? = null
    private var retainedPatches: Set<String>? = null

    @Synchronized
    fun cachedTextIndex(text: String): TextLineIndex? = textIndexes[text]

    @Synchronized
    fun cachedPatchIndex(patch: String): PatchLineIndex? = patchIndexes[patch]

    fun textIndex(text: String): TextLineIndex {
        cachedTextIndex(text)?.let { return it }
        val built = TextLineIndex(text)
        synchronized(this) {
            return if (retainedTexts?.contains(text) == false) built else textIndexes.getOrPut(text) { built }
        }
    }

    fun patchIndex(patch: String): PatchLineIndex {
        cachedPatchIndex(patch)?.let { return it }
        val built = PatchLineIndex(patch)
        synchronized(this) {
            return if (retainedPatches?.contains(patch) == false) built else patchIndexes.getOrPut(patch) { built }
        }
    }

    fun prewarm(
        files: List<ReviewSource>,
        cancelled: () -> Boolean = { false },
    ) {
        for (file in files) {
            if (cancelled()) return
            when (file) {
                is PatchSource -> patchIndex(file.patch)
                else -> file.text?.let(::textIndex)
            }
        }
    }

    /** Keeps indexes from the current document and prevents old prewarm tasks from restoring evicted snapshots. */
    @Synchronized
    fun retain(files: List<ReviewSource>) {
        val texts = Collections.newSetFromMap(IdentityHashMap<String, Boolean>())
        val patches = Collections.newSetFromMap(IdentityHashMap<String, Boolean>())
        for (file in files) {
            when (file) {
                is PatchSource -> patches.add(file.patch)
                else -> file.text?.let(texts::add)
            }
        }
        retainedTexts = texts
        retainedPatches = patches
        textIndexes.keys.retainAll(texts)
        patchIndexes.keys.retainAll(patches)
    }

    @Synchronized
    fun clear() {
        retainedTexts = emptySet()
        retainedPatches = emptySet()
        textIndexes.clear()
        patchIndexes.clear()
    }
}
