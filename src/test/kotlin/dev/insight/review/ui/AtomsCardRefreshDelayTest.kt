package dev.insight.review.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class AtomsCardRefreshDelayTest {
    @Test
    fun `fast rebuilds keep the base interval`() {
        assertEquals(AtomsController.CARD_REFRESH_MS, atomsCardRefreshDelay(0))
        assertEquals(AtomsController.CARD_REFRESH_MS, atomsCardRefreshDelay(40))
    }

    @Test
    fun `slow rebuilds space updates so they take a tenth of the UI thread`() {
        assertEquals(1_500, atomsCardRefreshDelay(150))
    }

    @Test
    fun `very slow rebuilds are capped`() {
        assertEquals(5_000, atomsCardRefreshDelay(2_000))
    }
}
