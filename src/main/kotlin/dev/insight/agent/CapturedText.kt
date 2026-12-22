package dev.insight.agent

import dev.insight.core.Hashing
import java.lang.ref.WeakReference

/** Moves a text off the heap and returns how to read it back; null keeps it on the heap. */
internal typealias TextSpill = (text: String, fingerprint: String) -> (() -> String)?

/**
 * A text exactly as it was captured. Its measurements stay on the heap; the text itself does too only when it is short
 * or could not be spilled, and is otherwise read back on demand.
 */
internal class CapturedText private constructor(
    private val fingerprint: String,
    val length: Int,
    /** Offset of the first character of each line; a trailing newline starts no further line. */
    val starts: IntArray,
    val endsWithNewline: Boolean,
    private val held: String?,
    private val read: (() -> String)?,
) {
    /** Reuses a text something else still holds without keeping it alive. */
    @Volatile private var recent: WeakReference<String>? = null

    val text: String
        get() = held ?: recent?.get() ?: checkNotNull(read)().also { recent = WeakReference(it) }

    val spilled: Boolean get() = held == null

    /** How many newlines [range], which lies within the text, covers. */
    fun newlines(range: IntRange): Int {
        if (range.isEmpty()) return 0
        // Every line start but the first follows a newline.
        val first = insertion(range.first + 1).coerceAtLeast(1)
        val inner = (insertion(range.last + 2) - first).coerceAtLeast(0)
        return inner + if (endsWithNewline && length - 1 in range) 1 else 0
    }

    /** Index of the first line start at or after [offset]. */
    private fun insertion(offset: Int): Int = starts.binarySearch(offset).let { if (it < 0) -it - 1 else it }

    override fun equals(other: Any?): Boolean = other is CapturedText && other.length == length && other.fingerprint == fingerprint

    override fun hashCode(): Int = fingerprint.hashCode()

    companion object {
        /** Shorter texts cost less on the heap than the bookkeeping of a spilled one. */
        const val MIN_SPILL_CHARS = 1024

        /** The hash code tells apart unpaired surrogates, which UTF-8 hashing replaces with the same character. */
        fun fingerprint(text: String): String = Hashing.sha256("captured", text.hashCode().toString(), text)

        fun of(
            text: String,
            fingerprint: String = fingerprint(text),
            spill: TextSpill? = null,
        ): CapturedText {
            val read = if (text.length < MIN_SPILL_CHARS) null else spill?.invoke(text, fingerprint)
            return CapturedText(fingerprint, text.length, lineStarts(text), text.endsWith('\n'), text.takeIf { read == null }, read)
        }

        private fun lineStarts(text: String): IntArray {
            var count = 1
            for (index in 0 until text.length - 1) if (text[index] == '\n') count++
            val starts = IntArray(count)
            var line = 1
            for (index in 0 until text.length - 1) if (text[index] == '\n') starts[line++] = index + 1
            return starts
        }
    }
}

/**
 * Shares identical captured texts within one chat, so a file read again in a later turn keeps one copy instead of one per
 * turn, off the heap when [spill] can move it there. The owner replaces the pool when it drops what it captured, so a capture
 * still running can only write into the old one.
 */
internal class CapturedTextPool(
    private val spill: TextSpill? = null,
) {
    private val texts = hashMapOf<String, CapturedText>()

    fun share(text: String): CapturedText {
        val fingerprint = CapturedText.fingerprint(text)
        synchronized(texts) { texts[fingerprint] }?.let { return it }
        // Spilling compresses and writes the text, so it must not hold the lock other captures take.
        val captured = CapturedText.of(text, fingerprint, spill)
        return synchronized(texts) { texts.putIfAbsent(fingerprint, captured) ?: captured }
    }
}
