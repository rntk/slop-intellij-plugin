package dev.insight.chat

import com.google.gson.JsonObject
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.ToolCallEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTurnStateTest {
    @Test fun `late completion after restart neither appends a reply nor clears the new turn busy flag`() {
        val state = ChatTurnState("Welcome")
        val first = state.beginTurn("First question", ChatTurnModel("a", "Fast"))!!
        assertTrue(state.busy)

        assertTrue(state.restart("New focus"))
        assertFalse(state.busy)

        val second = state.beginTurn("Second question", ChatTurnModel("a", "Fast"))!!
        assertTrue(state.busy)
        assertNull("Overlapping turn must be rejected while busy", state.beginTurn("Overlapping question"))

        val tool = ToolCallEvent("read_file", JsonObject().apply { addProperty("path", "a.kt") }, "fun a()", false)
        assertFalse(state.apply(first, ChatTurnEvent.ToolCall(tool)))
        assertFalse(state.apply(first, ChatTurnEvent.Reply("Stale reply")))
        assertFalse(state.apply(first, ChatTurnEvent.Cancelled(external = true)))
        assertFalse(state.apply(first, ChatTurnEvent.Failed(IllegalStateException("stale"))))
        assertFalse(state.apply(first, ChatTurnEvent.Finished))

        assertTrue("The old turn must not release the new one", state.busy)
        assertEquals(listOf("New focus", "Second question"), state.messages.map { it.text })

        assertTrue(state.apply(second, ChatTurnEvent.Reply("Fresh reply")))
        assertTrue(state.apply(second, ChatTurnEvent.Finished))
        assertFalse(state.busy)
        assertEquals(listOf("New focus", "Second question", "Fresh reply"), state.messages.map { it.text })
    }

    @Test fun `discard invalidates in-flight turns and blocks further turns or restarts`() {
        val state = ChatTurnState("Welcome")
        val turn = state.beginTurn("Private topic")!!
        state.discard()

        assertTrue(state.discarded)
        assertFalse(state.busy)
        assertTrue(state.messages.isEmpty())
        assertFalse(state.apply(turn, ChatTurnEvent.Reply("Late reply")))
        assertFalse(state.apply(turn, ChatTurnEvent.Finished))
        assertNull(state.beginTurn("After discard"))
        assertFalse(state.restart("Again"))
        assertTrue(state.messages.isEmpty())
    }

    @Test fun `model attribution tags replies and annotates earlier models on switch`() {
        val state = ChatTurnState("Welcome")
        val fast = state.beginTurn("First", ChatTurnModel("a", "Fast"))!!
        assertTrue(state.apply(fast, ChatTurnEvent.Reply("Reply 1")))
        assertTrue(state.apply(fast, ChatTurnEvent.Finished))

        val deep = state.beginTurn("Comment on that", ChatTurnModel("b", "Deep"))!!
        assertTrue(state.apply(deep, ChatTurnEvent.Reply("Reply 2")))
        assertTrue(state.apply(deep, ChatTurnEvent.Finished))

        assertEquals(listOf("Fast", "Deep"), state.messages.filter { it.role == ChatRole.ASSISTANT }.map { it.model })
        assertEquals("[Reply written by another model, Fast]\n\nReply 1", deep.request.single { it.role == ChatRole.ASSISTANT }.text)
    }

    @Test fun `restored messages deduplicate matching welcome and preserve transcript`() {
        val state =
            ChatTurnState(
                welcome = "Ask about run.",
                restored =
                    listOf(
                        ChatMessage(ChatRole.NOTICE, "Ask about run."),
                        ChatMessage(ChatRole.USER, "Why?"),
                        ChatMessage(ChatRole.ASSISTANT, "Because."),
                    ),
            )
        assertEquals(listOf("Ask about run.", "Why?", "Because."), state.messages.map { it.text })
        val turn = state.beginTurn("  And?  ")!!
        assertEquals("And?", turn.prompt)
        assertEquals(listOf("Ask about run.", "Why?", "Because.", "And?"), turn.request.map { it.text })
    }

    @Test fun `the transcript keeps only the start of a long tool result`() {
        val state = ChatTurnState("Welcome")
        val turn = state.beginTurn("Q")!!
        val event = ToolCallEvent("read_file", JsonObject(), "x".repeat(MAX_STORED_TOOL_RESULT_CHARS + 10), false, listOf("extra"))
        assertTrue(state.apply(turn, ChatTurnEvent.ToolCall(event)))
        val stored = state.messages.last().toolCall!!
        assertEquals("x".repeat(MAX_STORED_TOOL_RESULT_CHARS) + "\n[10 more characters not kept in the transcript]", stored.result)
        assertEquals(listOf("extra"), stored.loaded)
    }

    @Test fun `cancellation, failure, tool calls, and clear respect busy state`() {
        val state = ChatTurnState("Welcome")
        val first = state.beginTurn("Q1")!!
        assertFalse("clear is ignored while busy", state.clear())

        val failedTool = ToolCallEvent("run_cmd", JsonObject().apply { addProperty("cmd", "test") }, "boom\nline2", true)
        assertTrue(state.apply(first, ChatTurnEvent.ToolCall(failedTool)))
        assertEquals("run_cmd(cmd=test) — boom", state.messages.last().text)

        assertTrue(state.apply(first, ChatTurnEvent.Cancelled(external = true)))
        assertEquals("Stopped.", state.messages.last().text)
        assertTrue(state.apply(first, ChatTurnEvent.Finished))
        assertFalse(state.busy)

        val second = state.beginTurn("Q2")!!
        assertTrue(state.apply(second, ChatTurnEvent.Cancelled(external = false)))
        assertEquals(1, state.messages.count { it.text == "Stopped." })
        assertTrue(state.apply(second, ChatTurnEvent.Failed(IllegalArgumentException("bad input"))))
        assertEquals(ChatRole.NOTICE, state.messages.last().role)
        assertTrue(
            state.messages
                .last()
                .text
                .startsWith("The response failed: "),
        )
        assertTrue(state.apply(second, ChatTurnEvent.Finished))

        assertTrue(state.clear())
        assertTrue(state.messages.isEmpty())
        assertNotNull(state.beginTurn("Q3"))
    }
}
