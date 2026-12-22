package dev.insight.review.ui

import com.intellij.testFramework.ApplicationRule
import dev.insight.review.ReviewTopics
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.atoms.AtomKind
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.ReviewAtom
import org.junit.Assert.assertEquals
import org.junit.ClassRule
import org.junit.Test

class AtomsHeaderTest {
    companion object {
        @ClassRule
        @JvmField
        val application = ApplicationRule()
    }

    @Test
    fun `status reads the run's state and the button what it would do`() {
        val unit = AtomUnit.of(listOf(ReviewAtom("a", "src/A.kt", AtomKind.DECLARATION, "a", 1..2, "line 1\nline 2")))
        val none = AtomsContent(emptyList(), null, ReviewTopics(emptyList()))
        assertEquals("Generate", AtomsHeader.buttonText(none))
        assertEquals("Atoms (experimental) · 0 files · not summarized yet", AtomsHeader.statusText(none))
        val partial = none.copy(summaries = AtomSummaries(listOf(unit)), progress = "Summarizing — 0 of 1 units")
        assertEquals("Continue", AtomsHeader.buttonText(partial))
        assertEquals(
            "Atoms (experimental) · 0 files · 0 of 1 unit summarized · Summarizing — 0 of 1 units",
            AtomsHeader.statusText(partial),
        )
        assertEquals("Stop", AtomsHeader.buttonText(partial.copy(running = true)))
        val done = none.copy(summaries = AtomSummaries(listOf(unit), mapOf(unit.id to Summary(listOf(SummarySegment("x"))))))
        assertEquals("Regenerate", AtomsHeader.buttonText(done))
        // Even when the filtered store is complete, new or edited files keep the button on Continue.
        val uncovered = done.copy(allFilesCovered = false)
        assertEquals("Continue", AtomsHeader.buttonText(uncovered))
    }
}
