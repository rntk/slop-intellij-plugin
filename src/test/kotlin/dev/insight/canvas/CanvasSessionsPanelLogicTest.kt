package dev.insight.canvas

import org.junit.Assert.assertEquals
import org.junit.Test

class CanvasSessionsPanelLogicTest {
    @Test fun `selection keeps the previous session when it is still listed`() {
        assertEquals(2, selectionIndexAfterFilter(listOf("a", "b", "c"), "c"))
    }

    @Test fun `selection falls back to the first session or none`() {
        assertEquals(0, selectionIndexAfterFilter(listOf("a", "b"), "gone"))
        assertEquals(0, selectionIndexAfterFilter(listOf("a", "b"), null))
        assertEquals(-1, selectionIndexAfterFilter(emptyList(), "a"))
    }

    @Test fun `texts reflect whether anything is saved`() {
        assertEquals("No saved canvas sessions", sessionsEmptyText(anySaved = false))
        assertEquals("No matching file names", sessionsEmptyText(anySaved = true))
        assertEquals("2 of 5 sessions", sessionsStatusText(2, 5))
        assertEquals("Session source is no longer available: a/B.kt", sessionSourceUnavailableText("a/B.kt"))
    }
}
