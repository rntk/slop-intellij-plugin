package dev.insight.review.wall

/** The rows a followed line or symbol link led to, emphasized for a moment; one file's at a time. */
internal class WallLinkHighlight(
    private val timers: WallTimers = SWING_TIMERS,
    /** Called with the path whose rows are no longer emphasized because their time is up. */
    private val onExpired: (path: String) -> Unit,
) {
    /** Path and 0-based row indices currently highlighted after following a line/symbol link. */
    private var target: Pair<String, Set<Int>>? = null
    private var stopTimer: (() -> Unit)? = null

    val path: String? get() = target?.first

    fun rows(path: String): Set<Int> = target?.takeIf { it.first == path }?.second.orEmpty()

    /** Emphasizes [rows] of the file at [path] in place of any others; without rows nothing is emphasized. */
    fun show(
        path: String,
        rows: Set<Int>,
    ) {
        if (rows.isEmpty()) return clear()
        stop()
        target = path to rows
        stopTimer =
            timers.start(HIGHLIGHT_MS, repeats = false) {
                target = null
                stopTimer = null
                onExpired(path)
            }
    }

    fun clear() {
        stop()
        target = null
    }

    /** Stops the timer, leaving the rows as they are. */
    fun stop() {
        stopTimer?.invoke()
        stopTimer = null
    }

    private companion object {
        const val HIGHLIGHT_MS = 2_500
    }
}
