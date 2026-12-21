package dev.insight.review.ui

import javax.swing.Timer

/**
 * Coalesces the keystrokes of a search field into one [apply] [delayMs] after the last one, so a filter that rebuilds a
 * whole card runs once per pause instead of once per character. Changes made while the field isn't being typed into
 * (clearing, restoring) apply at once. Call on the EDT.
 */
internal class TypingDebounce(
    delayMs: Int = DEFAULT_DELAY_MS,
    private val apply: () -> Unit,
) {
    private val timer = Timer(delayMs) { apply() }.apply { isRepeats = false }

    fun changed(typing: Boolean) {
        if (typing) timer.restart() else flush()
    }

    fun flush() {
        timer.stop()
        apply()
    }

    fun stop() = timer.stop()

    companion object {
        const val DEFAULT_DELAY_MS = 200
    }
}
