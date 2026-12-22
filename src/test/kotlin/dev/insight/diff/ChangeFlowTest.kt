package dev.insight.diff

import dev.insight.review.ReviewNote
import dev.insight.review.ReviewSymbol
import dev.insight.review.ReviewSymbolEvidence
import dev.insight.review.ui.changeFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Four symbol notes where a → b → c → a is a cycle, a → c shares c, and d is unrelated. */
internal fun changeFlowNotes(): List<ReviewNote> {
    val base = ReviewSymbol("src/a.kt", "/src/a.kt", "a", "A.a", dev.insight.graph.SymbolKind.FUNCTION, 1, 0)

    fun step(
        name: String,
        vararg calls: String,
    ) = ReviewNote(
        listOf("src/a.kt"),
        "$name does work. More detail.",
        "s:$name",
        ReviewSymbolEvidence(
            base.copy(name = name, qualifiedName = "A.$name", offset = name.hashCode()),
            emptyList(),
            calls.map { "src/a.kt#A.$it:1@${it.hashCode()}" }.toSet(),
        ),
    )
    return listOf(step("a", "b", "c", "external"), step("b", "c", "b"), step("c", "a"), step("d"))
}

class ChangeFlowTest {
    @Test
    fun `cycles and shared callees are drawn as repeats and unrelated notes are counted`() {
        val notes = changeFlowNotes()
        val flow = changeFlow(notes)
        assertEquals(
            listOf("a" to 0, "b" to 1, "c" to 2, "a" to 3, "c" to 1),
            flow.rows.map {
                it.note.evidence!!
                    .symbol.name to it.depth
            },
        )
        assertEquals(listOf(false, false, false, true, true), flow.rows.map { it.repeat })
        assertEquals(1, flow.unlinked)
        assertTrue(changeFlow(listOf(notes.first(), ReviewNote(listOf("src/a.kt"), "A file note."))).rows.isEmpty())
    }
}
