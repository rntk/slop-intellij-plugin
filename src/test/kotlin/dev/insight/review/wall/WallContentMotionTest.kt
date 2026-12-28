package dev.insight.review.wall

import dev.insight.review.WallBlock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WallContentMotionTest {
    private var now = 1_000L
    private var visible = true
    private var reduced = false
    private val motion = WallContentMotion({ visible }, { reduced }) {}.apply { time = { now } }

    @After
    fun stopTimer() = motion.stop()

    private fun blocks(vararg paths: String) = paths.map { WallBlock(it, it, "", emptyList(), 0) }

    private fun filter(
        from: List<String>,
        to: List<String>,
        filterChanged: Boolean,
    ): List<String> {
        val all = listOf("a", "b", "c")
        val update = WallContentUpdate(to, from, all.toSet(), scopeChanged = false, wasEmpty = false)
        return motion
            .filterCards(all, update, blocks(*from.toTypedArray()), blocks(*to.toTypedArray()), filterChanged)
            .map { it.path }
    }

    @Test
    fun aFilteredOutCardStaysInItsPlaceUntilItHasFolded() {
        assertEquals(listOf("a", "b", "c"), filter(listOf("a", "b", "c"), listOf("a", "c"), filterChanged = true))
        assertTrue("The filter itself folds cards at once", motion.cards.moving("b"))
        now += 1_000
        val step = motion.step()
        assertTrue(step.cardsMoved)
        assertFalse(motion.cards.active || step.summariesMoved)
        assertEquals(listOf("a", "c"), filter(listOf("a", "b", "c"), listOf("a", "c"), filterChanged = true))
    }

    @Test
    fun aCardMarkedWhileFilteringWaitsAndOneComingBackUnfolds() {
        filter(listOf("a", "b"), listOf("a"), filterChanged = false)
        assertTrue(motion.cards.pending("b"))
        motion.reset()
        assertEquals(listOf("a", "b"), filter(listOf("a"), listOf("a", "b"), filterChanged = true))
        assertTrue(motion.cards.moving("b"))
        assertFalse(motion.cards.moving("a"))
    }

    @Test
    fun aClosedSummaryIsForgottenOnceItHasFolded() {
        motion.moveSummaries(listOf("a"), open = false)
        assertTrue(motion.summaries.moving("a"))
        now += 1_000
        assertTrue("The last step still moved it", motion.step().summariesMoved)
        assertFalse(motion.summaries.gone("a"))
        assertFalse(motion.step().summariesMoved)
    }

    @Test
    fun summariesOpenAtOnceWhenMotionCannotBeSeenOrIsUnwanted() {
        visible = false
        motion.moveSummaries(listOf("a"), open = true)
        assertFalse(motion.summaries.active)
        motion.animate = true
        assertTrue(motion.enabled)
        reduced = true
        assertFalse(motion.enabled)
    }

    @Test
    fun motionStartedAfterTheStepThatEndedTheEarlierOneKeepsTheTimerRunning() {
        filter(listOf("a", "b"), listOf("a"), filterChanged = true)
        now += 1_000
        motion.step()
        motion.moveSummaries(listOf("a"), open = true)
        motion.stopIfIdle()
        assertTrue("Finishing is true only while the timer runs", motion.finish())
    }

    @Test
    fun aHeldCardKeepsTheTimerRunning() {
        filter(listOf("a", "b"), listOf("a"), filterChanged = false)
        motion.step()
        motion.stopIfIdle()
        assertTrue(motion.finish())
    }

    @Test
    fun theTimerStopsOnceEverythingHasMoved() {
        filter(listOf("a", "b"), listOf("a"), filterChanged = true)
        motion.moveSummaries(listOf("a"), open = false)
        now += 1_000
        motion.step()
        motion.stopIfIdle()
        assertFalse(motion.finish())
    }

    @Test
    fun finishingEndsARunningMotionOnce() {
        assertFalse(motion.finish())
        filter(listOf("a", "b"), listOf("a"), filterChanged = true)
        motion.moveSummaries(listOf("a"), open = true)
        assertTrue(motion.finish())
        assertTrue(motion.cards.gone("b"))
        assertFalse(motion.summaries.active)
        assertFalse(motion.finish())
    }
}
