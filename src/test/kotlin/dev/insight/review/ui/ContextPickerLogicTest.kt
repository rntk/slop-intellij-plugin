package dev.insight.review.ui

import dev.insight.agent.SourceSide
import dev.insight.review.errors.ErrorHandlingSide
import org.junit.Assert.assertEquals
import org.junit.Test

class ContextPickerLogicTest {
    private val text = "one\ntwo\nthree\nfour"

    @Test fun `excerpt takes the inclusive line range`() {
        assertEquals("two\nthree", lineExcerpt(text, 2..3))
        assertEquals("one", lineExcerpt(text, 1..1))
    }

    @Test fun `excerpt stops at the end of the text`() {
        assertEquals("four", lineExcerpt(text, 4..9))
        assertEquals("", lineExcerpt(text, 8..9))
    }

    @Test fun `non patch sources read the current side`() {
        assertEquals(SourceSide.CURRENT, errorOccurrenceSourceSide(false, ErrorHandlingSide.BEFORE, hasAfter = false))
    }

    @Test fun `patches read before when the occurrence or the patch lacks an after side`() {
        assertEquals(SourceSide.BEFORE, errorOccurrenceSourceSide(true, ErrorHandlingSide.BEFORE, hasAfter = true))
        assertEquals(SourceSide.BEFORE, errorOccurrenceSourceSide(true, ErrorHandlingSide.AFTER, hasAfter = false))
        assertEquals(SourceSide.AFTER, errorOccurrenceSourceSide(true, ErrorHandlingSide.AFTER, hasAfter = true))
    }
}
