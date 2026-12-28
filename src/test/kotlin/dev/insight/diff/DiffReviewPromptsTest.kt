package dev.insight.diff

import dev.insight.model.ReviewFile
import dev.insight.prompts.Prompts
import dev.insight.review.ChatFocus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffReviewPromptsTest {
    @Test fun `focused diff pins whole patches and claims line focus only while the file remains`() {
        val file = ReviewFile("a.kt", "/project/a.kt", null, "MODIFIED", "@@ -1 +1 @@\n-old\n+new", "fingerprint")
        val other = file.copy(path = "b.kt", patch = "unrelated patch")
        assertEquals("", diffFocusPrompt(listOf(file), null, Prompts.BUNDLED))
        val prompt = diffFocusPrompt(listOf(file, other), ChatFocus("part", listOf(file.path), 4..6), Prompts.BUNDLED)
        assertTrue(prompt.contains(file.patch))
        assertTrue(prompt.contains("The file's diff covers the whole file; the focus is lines 4-6 of it."))
        assertFalse(prompt.contains(other.patch))
        val removed = diffFocusPrompt(emptyList(), ChatFocus("gone", emptyList(), 4..6), Prompts.BUNDLED)
        assertFalse(removed.contains("The file's diff covers the whole file"))
    }
}
