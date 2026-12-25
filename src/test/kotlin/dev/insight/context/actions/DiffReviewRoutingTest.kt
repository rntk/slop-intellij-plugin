package dev.insight.context.actions

import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.REVIEW_CONTEXT_FILES
import dev.insight.model.ReviewFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffReviewRoutingTest {
    private val file = ReviewFile("a.kt", "/repo/a.kt", null, "modified", "@@", "1")

    @Test fun `picks from a diff are asked in the Diff Review`() {
        assertTrue(usesDiffReview(ContextOrigin.DIFFS_WALL, ContextData()))
        assertTrue(usesDiffReview(ContextOrigin.IDE_DIFF, ContextData()))
        assertTrue(usesDiffReview(ContextOrigin.OTHER, ContextData().put(ContextKeys.REVIEW_FILE, file)))
        assertTrue(usesDiffReview(ContextOrigin.OTHER, ContextData().put(REVIEW_CONTEXT_FILES, listOf(file))))
    }

    @Test fun `picks of source code are asked in the Code Review`() {
        assertFalse(usesDiffReview(ContextOrigin.EDITOR, ContextData()))
        assertFalse(usesDiffReview(ContextOrigin.OTHER, ContextData()))
    }
}
