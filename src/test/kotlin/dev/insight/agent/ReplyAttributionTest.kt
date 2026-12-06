package dev.insight.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ReplyAttributionTest {
    private val question = ChatMessage(ChatRole.USER, "Why?")

    @Test
    fun `a conversation with one model reads unchanged`() {
        val messages = listOf(question, ChatMessage(ChatRole.ASSISTANT, "Because.", model = "Fast"), ChatMessage(ChatRole.USER, "And?"))
        assertSame(messages, attributeReplies(messages, "Fast"))
        val unknown = listOf(question, ChatMessage(ChatRole.ASSISTANT, "Because."))
        assertSame(unknown, attributeReplies(unknown, "Fast"))
    }

    @Test
    fun `replies of other models are introduced while the current model's own stay plain`() {
        val messages =
            listOf(
                question,
                ChatMessage(ChatRole.ASSISTANT, "Because.", model = "Fast"),
                ChatMessage(ChatRole.NOTICE, "Stopped.", model = "Fast"),
                ChatMessage(ChatRole.USER, "Comment on that."),
                ChatMessage(ChatRole.ASSISTANT, "It holds.", model = "Deep"),
                ChatMessage(ChatRole.ASSISTANT, "Legacy."),
                ChatMessage(ChatRole.USER, "Agree?"),
            )
        val read = attributeReplies(messages, "Deep")
        assertEquals("[Reply written by another model, Fast]\n\nBecause.", read[1].text)
        assertEquals("Stopped.", read[2].text)
        assertEquals("It holds.", read[4].text)
        assertEquals("Legacy.", read[5].text)
        assertEquals(messages.map { it.role }, read.map { it.role })
        assertEquals(listOf(read[1].text, "It holds.\n\nLegacy."), conversationTurns(read).take(2).map { it.answer })
    }
}
