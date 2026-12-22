package dev.insight.review.atoms

import dev.insight.review.Summary
import org.junit.Assert.assertEquals
import org.junit.Test

class AtomChatFocusTest {
    private val unit = AtomUnit.of(listOf(ReviewAtom("one", "src/A.kt", AtomKind.DECLARATION, "read", 1..2, "fun read()", "")))

    @Test fun `sentence and block chats are titled by their atom and cover its file`() {
        val sentence = AtomChatFocus.Sentence(unit, 0, Summary.plain(" Reads. "))
        val block = AtomChatFocus.Block(unit, null)

        assertEquals("Reads.", sentence.sentence)
        assertEquals(emptyList<IntRange>(), sentence.cited)
        assertEquals("read", sentence.title)
        assertEquals("read", block.title)
        assertEquals(listOf("src/A.kt"), sentence.paths)
        assertEquals(listOf("src/A.kt"), block.paths)
    }

    @Test fun `a sentence outside the summary is empty`() {
        assertEquals("", AtomChatFocus.Sentence(unit, 3, Summary.plain("Reads.")).sentence)
        assertEquals("", AtomChatFocus.Sentence(unit, 0, null).sentence)
    }

    @Test fun `every unit kind has a reader's name`() {
        assertEquals(listOf("Hunk", "Declaration", "File part", "Other lines"), AtomKind.entries.map(::atomKindLabel))
    }

    @Test fun `topic and review chats cover their files and a whole review has a default name`() {
        val topic = AtomChatFocus.Topic("t1", "Input", "Core > Input", listOf("a", "b"), emptyMap(), null)

        assertEquals(listOf("a", "b"), topic.paths)
        assertEquals("topic:t1", topic.key)
        assertEquals("Topic", topic.levelLabel)
        assertEquals("Whole review", AtomChatFocus.Review(null, listOf("a"), emptyMap()).title)
        assertEquals("src", AtomChatFocus.Review("src", listOf("a"), emptyMap()).title)
    }
}
