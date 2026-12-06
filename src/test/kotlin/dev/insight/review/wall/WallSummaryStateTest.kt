package dev.insight.review.wall

import dev.insight.review.FileSummaries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WallSummaryStateTest {
    @Test
    fun acceptedRequestShowsPendingSummaryAndKeepsItOpenOnArrival() {
        val state = WallSummaryState()
        val path = "a.kt"
        assertTrue(
            state.toggle(path) {
                state.update(FileSummaries(pending = setOf(path)))
                true
            },
        )
        assertTrue(state.isPending(path))
        assertTrue(state.isShown(path))

        state.update(FileSummaries(mapOf(path to "Adds a.")))
        assertFalse(state.isPending(path))
        assertTrue(state.isShown(path))
        assertEquals("Adds a.", state.text(path))

        assertFalse(state.toggle(path) { error("Closing a summary must not request it") })
        assertFalse(state.isShown(path))
        assertTrue(state.toggle(path) { error("Opening an available summary must not request it") })
    }

    @Test
    fun declinedAndCancelledRequestsLeaveRowsVisible() {
        val state = WallSummaryState()
        val path = "b.kt"
        assertFalse(state.toggle(path) { false })
        assertFalse(state.isShown(path))

        state.update(FileSummaries(pending = setOf(path)))
        assertTrue(state.toggle(path) { error("Opening a pending summary must not request it again") })
        state.update(FileSummaries())
        assertFalse(state.isShown(path))

        state.update(FileSummaries(mapOf(path to "Adds b.")))
        assertFalse(state.isShown(path))
    }
}
