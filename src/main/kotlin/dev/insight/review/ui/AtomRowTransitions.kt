package dev.insight.review.ui

import kotlin.math.pow

/**
 * How rows or cards, by key, leave and enter the page. A row marked to leave first
 * waits: it stays in place, dimmed by its host, so the reader sees the mark land and can take it back. The wait restarts with
 * every mark, so ticking down a list moves nothing until the reader pauses. Then the rows fold away together, and the rows
 * below slide up. Entering rows unfold from nothing.
 *
 * Pure timing over [step]'s clock, so hosts drive it from a Swing timer and tests from fixed times. Rows not tracked are shown.
 */
internal class AtomRowTransitions(
    private val holdMs: Long = HOLD_MS,
    private val collapseMs: Long = COLLAPSE_MS,
    private val expandMs: Long = EXPAND_MS,
) {
    private enum class Phase { PENDING, COLLAPSING, EXPANDING, GONE }

    private class Row(
        var phase: Phase,
        var from: Double,
        var started: Long,
        var shown: Double,
        var alpha: Double,
    ) {
        var fromAlpha = alpha
    }

    private val rows = HashMap<String, Row>()
    private var holdStarted = 0L

    /** How much of [key]'s height is laid out, from 0 (gone) to 1 (shown). */
    fun shown(key: String): Double = rows[key]?.shown ?: 1.0

    /** How opaque [key] is painted, from 0 to 1. */
    fun alpha(key: String): Double = rows[key]?.alpha ?: 1.0

    /** Whether [key] waits to leave: it keeps its place and stays clickable. */
    fun pending(key: String): Boolean = rows[key]?.phase == Phase.PENDING

    /** Whether [key] has left the page. */
    fun gone(key: String): Boolean = rows[key]?.phase == Phase.GONE

    /** Whether [key] is folding or unfolding now, so it should not take clicks or focus. */
    fun moving(key: String): Boolean = rows[key]?.phase.let { it == Phase.COLLAPSING || it == Phase.EXPANDING }

    /** Whether any row still waits or moves; the host keeps stepping until this is false. */
    val active: Boolean get() = rows.values.any { it.phase != Phase.GONE }

    /** Whether any row folds or unfolds now, so the page must be laid out again. */
    val moving: Boolean get() = rows.values.any { it.phase == Phase.COLLAPSING || it.phase == Phase.EXPANDING }

    /** Every row that has left the page. */
    val goneKeys: Set<String> get() = rows.filterValues { it.phase == Phase.GONE }.keys

    /**
     * Starts [key] leaving at [now]. With [hold] it waits first and restarts the shared wait; without, it folds at once, as when
     * the reader turns on a filter.
     */
    fun hide(
        key: String,
        now: Long,
        hold: Boolean = true,
    ) {
        val row = rows[key]
        if (hold) holdStarted = now
        when (row?.phase) {
            null -> rows[key] = if (hold) Row(Phase.PENDING, 1.0, now, 1.0, 1.0) else Row(Phase.COLLAPSING, 1.0, now, 1.0, 1.0)
            Phase.EXPANDING -> row.restart(Phase.COLLAPSING, now)
            Phase.PENDING, Phase.COLLAPSING, Phase.GONE -> Unit
        }
    }

    /** Takes back [key]'s leaving: a waiting row simply stays, a folding or gone one unfolds. */
    fun show(
        key: String,
        now: Long,
    ) {
        val row = rows[key] ?: return
        when (row.phase) {
            Phase.PENDING -> rows.remove(key)
            Phase.COLLAPSING, Phase.GONE -> row.restart(Phase.EXPANDING, now)
            Phase.EXPANDING -> Unit
        }
    }

    /** Starts [key] as gone, so a later [show] unfolds it. */
    fun startGone(key: String) {
        rows[key] = Row(Phase.GONE, 0.0, 0L, 0.0, 0.0)
    }

    /** Forgets every row, showing all of them at once. */
    fun clear() = rows.clear()

    fun forget(key: String) {
        rows.remove(key)
    }

    fun retain(keys: Set<String>) {
        rows.keys.retainAll(keys)
    }

    /** Ends every wait and move at once, as when nothing animates: leaving rows are gone, entering rows shown. */
    fun finish() {
        rows.values.removeAll { it.phase == Phase.EXPANDING }
        for (row in rows.values) {
            row.phase = Phase.GONE
            row.shown = 0.0
            row.alpha = 0.0
        }
    }

    /** Moves every row to [now]; true while any row still waits or moves. */
    fun step(now: Long): Boolean {
        val release = now - holdStarted >= holdMs
        val done = mutableListOf<String>()
        for ((key, row) in rows) {
            if (row.phase == Phase.PENDING && release) row.restart(Phase.COLLAPSING, now)
            when (row.phase) {
                Phase.COLLAPSING -> {
                    val t = progress(row, now, collapseMs)
                    row.shown = row.from * (1 - easeInOut(t))
                    row.alpha = (row.fromAlpha * (1 - t / FADE_SHARE)).coerceIn(0.0, 1.0)
                    if (t >= 1.0) {
                        row.phase = Phase.GONE
                        row.shown = 0.0
                        row.alpha = 0.0
                    }
                }
                Phase.EXPANDING -> {
                    val t = progress(row, now, expandMs)
                    row.shown = row.from + (1 - row.from) * easeOut(t)
                    // Text appears once there is room for it.
                    val fade = ((t - FADE_DELAY) / (1 - FADE_DELAY)).coerceIn(0.0, 1.0)
                    row.alpha = row.fromAlpha + (1 - row.fromAlpha) * fade
                    if (t >= 1.0) done += key
                }
                Phase.PENDING, Phase.GONE -> Unit
            }
        }
        done.forEach(rows::remove)
        return active
    }

    private fun Row.restart(
        next: Phase,
        now: Long,
    ) {
        phase = next
        from = shown
        fromAlpha = alpha
        started = now
    }

    private fun progress(
        row: Row,
        now: Long,
        duration: Long,
    ): Double = if (duration <= 0) 1.0 else ((now - row.started).toDouble() / duration).coerceIn(0.0, 1.0)

    internal companion object {
        /** How long marked rows wait, after the last mark, before they fold away. */
        const val HOLD_MS = 700L

        /** Folding away: quick, so the page settles before the reader looks for the next row. */
        const val COLLAPSE_MS = 180L

        /** Unfolding: a little slower, so the eye can follow where rows come in. */
        const val EXPAND_MS = 220L

        /** A folding row's text is gone by this share of the fold, before the rows below reach it. */
        private const val FADE_SHARE = 0.6

        /** An unfolding row's text starts to show after this share of the unfold. */
        private const val FADE_DELAY = 0.3

        fun easeInOut(t: Double): Double = if (t < 0.5) 4 * t * t * t else 1 - (-2 * t + 2).pow(3) / 2

        fun easeOut(t: Double): Double = 1 - (1 - t).pow(3)
    }
}
