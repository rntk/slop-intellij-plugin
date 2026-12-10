package dev.insight.review.ui

import dev.insight.codereview.CodeFile
import dev.insight.review.ReviewedFiles
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.atoms.AtomEntry
import dev.insight.review.atoms.AtomKind
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.ReviewAtom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class AtomViewedStateTest {
    private fun unit(
        id: String,
        text: String = "fun $id() {}",
        path: String = "A.kt",
    ) = AtomUnit.of(listOf(ReviewAtom(id, path, AtomKind.DECLARATION, id, 1..1, text)))

    private fun entry(
        id: String,
        vararg sentences: String,
        text: String = "fun $id() {}",
    ): AtomEntry {
        val summary = if (sentences.isEmpty()) null else Summary(sentences.map { SummarySegment(it) })
        return AtomEntry(unit(id, text), summary)
    }

    @Test
    fun `unmodified state follows shared flag and ignores blank segments`() {
        val multi = AtomEntry(unit("a"), Summary(listOf(SummarySegment("First."), SummarySegment("  "), SummarySegment("Second."))))
        val emptySummary = AtomEntry(unit("b"), Summary(listOf(SummarySegment("   "))))
        val unsummarized = entry("c")
        assertEquals(listOf(0, 2), multi.sentenceIndices())
        assertEquals(emptyList<Int>(), emptySummary.sentenceIndices())
        assertEquals(emptyList<Int>(), unsummarized.sentenceIndices())

        for (shared in listOf(false, true)) {
            val state = AtomFileViewed(shared)
            assertEquals(shared, state.viewed(multi, null))
            assertEquals(shared, state.viewed(multi, 0))
            assertEquals(shared, state.viewed(multi, 2))
            assertEquals(shared, state.viewed(emptySummary, null))
            assertEquals(shared, state.viewed(unsummarized, null))
            assertEquals(shared, state.fileViewed(listOf(multi, emptySummary, unsummarized)))
            assertEquals(shared, state.fileViewed(emptyList()))
        }
    }

    @Test
    fun `sentence toggles produce mixed block and file state until all sentences agree`() {
        val first = entry("a", "One.", "Two.")
        val second = entry("b", "Three.")
        val entries = listOf(first, second)
        val state = AtomFileViewed(shared = false)

        // Toggling one sentence leaves the block and file mixed (null).
        assertNull(state.toggle(first, 0, entries))
        assertEquals(true, state.viewed(first, 0))
        assertEquals(false, state.viewed(first, 1))
        assertNull(state.viewed(first, null))
        assertNull(state.fileViewed(entries))

        // Toggling the second sentence makes the block uniformly true, while the file remains mixed.
        assertNull(state.toggle(first, 1, entries))
        assertEquals(true, state.viewed(first, null))
        assertNull(state.fileViewed(entries))

        // Toggling a sentence back to the block default removes its override; block returns to mixed.
        assertNull(state.toggle(first, 0, entries))
        assertEquals(false, state.viewed(first, 0))
        assertEquals(true, state.viewed(first, 1))
        assertNull(state.viewed(first, null))
    }

    @Test
    fun `block toggle clears sentence overrides and promotes to shared mark when unanimous`() {
        val first = entry("a", "One.", "Two.")
        val second = entry("b", "Three.")
        val entries = listOf(first, second)
        val state = AtomFileViewed(shared = false)

        // Make first mixed, then toggle the whole block -> marks the whole block true.
        assertNull(state.toggle(first, 0, entries))
        assertNull(state.toggle(first, null, entries))
        assertEquals(true, state.viewed(first, null))
        assertEquals(true, state.viewed(first, 0))
        assertEquals(true, state.viewed(first, 1))

        // Completing the remaining entry promotes the shared mark to true.
        assertEquals(true, state.toggle(second, null, entries))
        assertEquals(true, state.fileViewed(entries))

        // Toggling back to shared=false returns null because it matches shared.
        assertNull(state.toggle(second, null, entries))
        assertNull(state.fileViewed(entries))

        // Starting from shared=true, making every entry false promotes false.
        val sharedTrue = AtomFileViewed(shared = true)
        assertNull(sharedTrue.toggle(first, null, entries))
        assertEquals(false, sharedTrue.toggle(second, null, entries))
        assertEquals(false, sharedTrue.fileViewed(entries))
    }

    @Test
    fun `changing unit content or segment text resets viewed overrides to default`() {
        val original = entry("a", "One.", "Two.")
        val state = AtomFileViewed(shared = false)

        state.toggle(original, 0, listOf(original))
        assertEquals(true, state.viewed(original, 0))

        // Edited sentence text in the same unit drops that sentence's mark.
        val editedSentence = entry("a", "One (edited).", "Two.")
        assertEquals(false, state.viewed(editedSentence, 0))

        // Edited unit body changes unit.key and drops block overrides.
        state.toggle(original, null, listOf(original))
        assertEquals(true, state.viewed(original, null))
        val editedUnit = entry("a", "One.", "Two.", text = "fun a() = 42")
        assertEquals(false, state.viewed(editedUnit, null))
    }

    @Test
    fun `toggleFile flips false, mixed, and true states and resets block overrides`() {
        val first = entry("a", "One.", "Two.")
        val second = entry("b", "Three.")
        val entries = listOf(first, second)
        val state = AtomFileViewed(shared = false)

        // Mixed file flips to true.
        state.toggle(first, 0, entries)
        assertNull(state.fileViewed(entries))
        assertEquals(true, state.toggleFile(entries))
        assertEquals(true, state.fileViewed(entries))
        assertEquals(true, state.viewed(first, null))
        assertEquals(true, state.viewed(second, null))

        // True file flips to false and leaves no stale sentence overrides.
        assertEquals(false, state.toggleFile(entries))
        assertEquals(false, state.fileViewed(entries))
        assertEquals(false, state.viewed(first, 0))
        assertEquals(false, state.viewed(first, 1))
    }

    @Test
    fun `forFile caches by fingerprint and reviewed revisions and clears on reset`() {
        val a1 = CodeFile("A.kt", "/src/A.kt", "fun a() = 1")
        val a2 = CodeFile("A.kt", "/src/A.kt", "fun a() = 2")
        val b = CodeFile("B.kt", "/src/B.kt", "fun b() = 1")
        val reviewed = ReviewedFiles().apply { restore(listOf(a1, b)) }
        val viewedState = AtomViewedState()

        val initialA = viewedState.forFile(a1, reviewed)
        val initialB = viewedState.forFile(b, reviewed)
        assertEquals(false, initialA.shared)
        assertSame(initialA, viewedState.forFile(a1, reviewed))

        // Mark A reviewed -> A rebuilds with shared = true, B keeps its cached instance.
        reviewed.set(listOf(a1.path), true)
        val markedA = viewedState.forFile(a1, reviewed)
        assertNotSame(initialA, markedA)
        assertEquals(true, markedA.shared)
        assertSame(initialB, viewedState.forFile(b, reviewed))

        // Fingerprint change invalidates A.
        val updatedA = viewedState.forFile(a2, reviewed)
        assertNotSame(markedA, updatedA)

        // Reset clears all cached entries across files.
        reviewed.reset(listOf(a2, b))
        val afterResetA = viewedState.forFile(a2, reviewed)
        val afterResetB = viewedState.forFile(b, reviewed)
        assertNotSame(updatedA, afterResetA)
        assertNotSame(initialB, afterResetB)
        assertEquals(false, afterResetA.shared)
        assertEquals(false, afterResetB.shared)

        // Null ReviewedFiles still caches by file fingerprint.
        val noReviewed = AtomViewedState()
        val firstNull = noReviewed.forFile(a1, null)
        assertSame(firstNull, noReviewed.forFile(a1, null))
        assertNotSame(firstNull, noReviewed.forFile(a2, null))
    }
}
