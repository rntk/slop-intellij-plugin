package dev.insight.review.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class AtomsCardRefreshDelayTest {
    @Test
    fun `slow rebuilds space updates to a tenth of the UI thread, between the base interval and the cap`() {
        val base = AtomsController.CARD_REFRESH_MS
        for ((buildMs, delay) in listOf(0L to base, 40L to base, 150L to 1_500, 2_000L to 5_000)) {
            assertEquals("after a $buildMs ms build", delay, atomsCardRefreshDelay(buildMs))
        }
    }
}
