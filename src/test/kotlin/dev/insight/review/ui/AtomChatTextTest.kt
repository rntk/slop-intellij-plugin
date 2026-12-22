package dev.insight.review.ui

import dev.insight.review.atoms.AtomChatFocus
import dev.insight.review.atoms.AtomKind
import dev.insight.review.atoms.AtomPhase
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.ReviewAtom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AtomChatTextTest {
    private val unit = AtomUnit.of(listOf(ReviewAtom("one", "src/A.kt", AtomKind.HUNK, "parse", 1..2, "+x", "@@")))
    private val sentence = AtomChatFocus.Sentence(unit, 0, null)
    private val block = AtomChatFocus.Block(unit, null)
    private val file = AtomChatFocus.File("src/A.kt", emptyList(), null)
    private val topic = AtomChatFocus.Topic("t", "Input", "Input", listOf("a"), emptyMap(), null, "Group")
    private val review = AtomChatFocus.Review(null, listOf("a", "b"), emptyMap())

    @Test fun `the placeholder names what the chat is about`() {
        assertEquals(
            listOf(
                "Ask about this sentence, e.g. “Is this accurate?”",
                "Ask about this hunk…",
                "Ask about A.kt…",
                "Ask about this group…",
                "Ask about everything shown…",
            ),
            listOf(sentence, block, file, topic, review).map(::atomChatPlaceholder),
        )
    }

    @Test fun `the location line is the path, the folder or the file count`() {
        assertEquals("src/A.kt", atomChatWhere(sentence))
        assertEquals("src/A.kt", atomChatWhere(block))
        assertEquals("src", atomChatWhere(file))
        assertNull(atomChatWhere(AtomChatFocus.File("A.kt", emptyList(), null)))
        assertEquals("1 file", atomChatWhere(topic))
        assertEquals("2 files", atomChatWhere(review))
    }

    @Test fun `a new chat's welcome names its subject`() {
        assertEquals(atomChatWelcome(null), atomChatWelcome(review))
        assertEquals("Ask about A.kt.", atomChatWelcome(file).substringBefore(" Its"))
        assertEquals("Ask about parse.", atomChatWelcome(block).substringBefore(" Its"))
        assertEquals("Ask about the group Input.", atomChatWelcome(topic).substringBefore(" Its"))
        assertEquals("Ask about this sentence.", atomChatWelcome(sentence).substringBefore(" It,"))
    }

    @Test fun `run progress counts pairs or units once their total is known`() {
        assertEquals("Merging related atoms", atomProgressText(AtomPhase.MERGE, 0, 0))
        assertEquals("Merging related atoms — 3 of 12 pairs", atomProgressText(AtomPhase.MERGE, 3, 12))
        assertEquals("Summarizing", atomProgressText(AtomPhase.SUMMARIZE, 0, 0))
        assertEquals("Summarizing — 4 of 20 units", atomProgressText(AtomPhase.SUMMARIZE, 4, 20))
    }
}
