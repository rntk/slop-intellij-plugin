package dev.insight.review.wall

import dev.insight.review.WallBlock
import dev.insight.review.ui.AtomRowTransitions
import dev.insight.ui.UiMotion
import javax.swing.Timer

/**
 * The motion of a wall's contents: cards folding away and unfolding as a filter hides and shows their files, and summaries as they
 * open and close, with the timer that drives both. The wall lays itself out for each [onTick], which calls [step].
 */
internal class WallContentMotion(
    /** Whether the wall is on screen, so that motion can be seen. */
    private val visible: () -> Boolean,
    private val reducedMotion: () -> Boolean = UiMotion::isReducedMotionEnabled,
    onTick: () -> Unit,
) {
    val cards = AtomRowTransitions()
    val summaries = AtomRowTransitions()
    private val timer = Timer(15) { onTick() }

    /** Overrides [visible] when set. */
    var animate: Boolean? = null
    var time: () -> Long = { System.nanoTime() / 1_000_000 }

    val enabled: Boolean get() = !reducedMotion() && (animate ?: visible())

    /** What a [step] moved. */
    class Step(
        val cardsMoved: Boolean,
        val summariesMoved: Boolean,
    )

    /**
     * Starts the cards of [shown] that [update] no longer lists leaving and those of [target] that it newly lists entering; the
     * leaving ones wait first unless the filter itself changed. The result is what to show meanwhile, in the content's [order].
     */
    fun filterCards(
        order: List<String>,
        update: WallContentUpdate,
        shown: List<WallBlock>,
        target: List<WallBlock>,
        filterChanged: Boolean,
    ): List<WallBlock> {
        val now = time()
        val listed = update.listedSet
        val before = shown.associateBy { it.path }
        val after = target.associateBy { it.path }
        val previousPaths = update.previouslyListed.toSet()
        cards.retain(update.all)
        for (path in before.keys) {
            if (path in update.all && path !in listed && (path in previousPaths || filterChanged)) {
                cards.hide(path, now, hold = !filterChanged)
            }
        }
        for (path in after.keys) {
            if (path !in before && (path !in previousPaths || cards.gone(path))) cards.startGone(path)
            cards.show(path, now)
        }
        if (cards.active) timer.start()
        return order.mapNotNull { path ->
            after[path] ?: before[path]?.takeIf { path !in listed && !cards.gone(path) }
        }
    }

    /** Starts the summaries at [paths] opening or closing, or shows them as they are now when nothing animates. */
    fun moveSummaries(
        paths: List<String>,
        open: Boolean,
    ) {
        if (!enabled) {
            paths.forEach(summaries::forget)
            return
        }
        val now = time()
        paths.forEach { path ->
            if (open) {
                if (!summaries.moving(path)) summaries.startGone(path)
                summaries.show(path, now)
            } else {
                summaries.hide(path, now, hold = false)
            }
        }
        timer.start()
    }

    /** Moves everything to the current [time]. The timer runs on until [stopIfIdle] or [stop]. */
    fun step(): Step {
        val now = time()
        val summariesMoved = summaries.moving
        val cardsMoved = cards.moving
        cards.step(now)
        summaries.step(now)
        summaries.goneKeys.forEach(summaries::forget)
        return Step(cardsMoved || cards.moving, summariesMoved)
    }

    /** Stops the timer once no card or summary waits or moves, counting motion started since the last [step]. */
    fun stopIfIdle() {
        if (!cards.active && !summaries.active) timer.stop()
    }

    /** Ends every move at once; false when none was running. */
    fun finish(): Boolean {
        if (!timer.isRunning) return false
        timer.stop()
        cards.finish()
        summaries.clear()
        return true
    }

    fun stop() = timer.stop()

    /** Stops and forgets every move, as for a new layout. */
    fun reset() {
        timer.stop()
        cards.clear()
        summaries.clear()
    }
}
