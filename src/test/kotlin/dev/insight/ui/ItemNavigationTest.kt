package dev.insight.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ItemNavigationTest {
    @Test
    fun arrowsStopAtTheEndsInsteadOfWrapping() {
        assertEquals(1, stepIndex(0, 3, ItemStep.NEXT))
        assertEquals(2, stepIndex(2, 3, ItemStep.NEXT))
        assertEquals(1, stepIndex(2, 3, ItemStep.PREVIOUS))
        assertEquals(0, stepIndex(0, 3, ItemStep.PREVIOUS))
    }

    @Test
    fun homeAndEndGoToTheFirstAndLastItem() {
        assertEquals(0, stepIndex(2, 5, ItemStep.FIRST))
        assertEquals(4, stepIndex(-1, 5, ItemStep.LAST))
    }

    @Test
    fun withoutACurrentItemNextStartsAtTheFirstAndPreviousAtTheLast() {
        assertEquals(0, stepIndex(-1, 4, ItemStep.NEXT))
        assertEquals(3, stepIndex(-1, 4, ItemStep.PREVIOUS))
        assertEquals(0, stepIndex(9, 4, ItemStep.NEXT))
    }

    @Test
    fun noItemsMeansNoIndex() {
        ItemStep.entries.forEach { assertEquals(-1, stepIndex(-1, 0, it)) }
        ItemStep.entries.forEach { assertEquals(-1, stepIndex(0, 0, it)) }
    }

    @Test
    fun theAnnouncementNamesTheItemAndItsPlaceOrFallsBackToTheOverview() {
        assertEquals("foo, 2 of 7. Overview", itemAnnouncement("Overview", "foo", 1, 7))
        assertEquals("Overview", itemAnnouncement("Overview", null, -1, 7))
        assertEquals("Overview", itemAnnouncement("Overview", "foo", 7, 7))
    }

    @Test
    fun pageStepsMoveByThePageSizeAndStopAtTheEnds() {
        assertEquals(5, stepIndex(0, 12, ItemStep.PAGE_NEXT, pageSize = 5))
        assertEquals(11, stepIndex(9, 12, ItemStep.PAGE_NEXT, pageSize = 5))
        assertEquals(4, stepIndex(9, 12, ItemStep.PAGE_PREVIOUS, pageSize = 5))
        assertEquals(0, stepIndex(2, 12, ItemStep.PAGE_PREVIOUS, pageSize = 5))
        assertEquals(0, stepIndex(-1, 12, ItemStep.PAGE_NEXT, pageSize = 5))
        assertEquals(11, stepIndex(-1, 12, ItemStep.PAGE_PREVIOUS, pageSize = 5))
    }
}
