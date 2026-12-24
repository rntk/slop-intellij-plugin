package dev.insight.diff

import javax.swing.Timer

/**
 * Decides when a move under the pointer is pointed at rather than passed over. A move lights up, and goes out, only once
 * the pointer has stayed with it for a moment, so sweeping across the documents leaves them calm. Scrolling carries moves
 * under a resting pointer, which never lights them; a lit move stays lit meanwhile, and goes out if it was scrolled away.
 */
internal class MovesHover(
    /** The move under the pointer now, wherever the pointer is. */
    private val underPointer: () -> Int?,
    private val onChange: () -> Unit,
) {
    /** The move that is lit up. */
    var lit: Int? = null
        private set
    private var waiting: Int? = null
    private var scrolled = false
    private val timer = Timer(DELAY_MS) { settle() }.apply { isRepeats = false }

    /** Whether a change is about to happen; for tests. */
    internal val isPending: Boolean get() = timer.isRunning

    /** The reader moved the pointer onto [move], or off all moves. */
    fun point(move: Int?) {
        if (timer.isRunning && !scrolled && waiting == move) return
        scrolled = false
        waiting = move
        if (move == lit) timer.stop() else timer.restart()
    }

    /** The documents moved under the pointer. */
    fun viewMoved() {
        scrolled = true
        if (lit == null) timer.stop() else timer.restart()
    }

    /** Puts the lit move out at once, as when the reader chose a move. */
    fun clear() {
        timer.stop()
        scrolled = false
        if (lit == null) return
        lit = null
        onChange()
    }

    /** The pointer or the documents came to rest. */
    internal fun settle() {
        timer.stop()
        val next = if (scrolled) lit.takeIf { it == underPointer() } else waiting
        scrolled = false
        if (next == lit) return
        lit = next
        onChange()
    }

    fun dispose() = timer.stop()

    private companion object {
        /** Long enough to pass over moves, short enough to feel like an answer. */
        const val DELAY_MS = 170
    }
}
