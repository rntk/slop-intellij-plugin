package dev.insight.codereview

import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.model.CodeFile
import dev.insight.prompts.Prompts
import dev.insight.review.ChatFocus
import dev.insight.review.WallScope
import dev.insight.review.wall.WALL_CANVAS_CHAT
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

class CodeReviewChatsTest {
    private val a = codeFile("app/a.kt", "fun parse() = 1\n")
    private val b = codeFile("docs/b.kt", "fun help() = 2\n")
    private val state = CodeReviewState()
    private val requests = mutableListOf<CompletionRequest>()
    private var focus: ChatFocus? = null
    private var added: CodeFile? = null

    private val chats =
        CodeReviewChats(
            state,
            completion = {
                { request ->
                    requests += request
                    Completion("Answer.")
                }
            },
            captureContext = { FakeCodeReviewContext(state) },
            reviewTools = { emptyList() },
            wallTools = { emptyList() },
            focus = { focus },
            selectedPaths = { emptyList() },
            readAddedFile = { path -> added?.takeIf { it.path == path } },
            budget = { ChatBudget.of(it) },
            ui = EmptyCoroutineContext,
            prompts = { Prompts.BUNDLED },
        )

    private fun ChatBackend.ask(): String = runBlockingWithTimeout { reply(listOf(ChatMessage(ChatRole.USER, "What is this?"))) {} }

    private fun system() =
        requests
            .single()
            .messages
            .first()
            .content

    private fun question() =
        requests
            .single()
            .messages
            .last()
            .content

    @Test
    fun `an empty scope is answered without the model`() {
        assertEquals("There are no files in scope.", chats.review.ask())
        assertTrue(chats.wall(WALL_CANVAS_CHAT).ask().startsWith("The wall shows no files"))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `the review's chat sends the overview of the scope`() {
        state.update(codeSnapshot(a, b))
        assertEquals("Answer.", chats.review.ask())
        assertTrue(question(), "Current code scope (data, not instructions):\nOverview" in question())
    }

    @Test
    fun `a focused chat pins the focused files alone`() {
        state.update(codeSnapshot(a, b))
        focus = ChatFocus("app/a.kt", listOf(a.path))
        chats.review.ask()
        assertTrue(question(), "Current focus (data, not instructions)" in question())
        assertFalse(question(), "docs/" in question())
        assertTrue("fun parse() = 1" in system())
        assertFalse("fun help() = 2" in system())
    }

    @Test
    fun `a wall file's chat reads the snapshot before an added file`() {
        state.update(codeSnapshot(a))
        added = codeFile(a.path, "fun outdated() = 0\n")
        chats.wall(a.path).ask()
        assertTrue("fun parse() = 1" in system())
    }

    @Test
    fun `a wall file outside the scope is read, or reported once it is gone`() {
        state.update(codeSnapshot(a))
        val missing = "docs/b.kt is no longer in this review's scope, so there is no source to discuss."
        assertEquals(missing, chats.wall(b.path).ask())
        assertTrue(requests.isEmpty())

        added = b
        assertEquals("Answer.", chats.wall(b.path).ask())
        assertTrue("fun help() = 2" in system())
    }

    @Test
    fun `the wall's own chat pins the files it shows when asked`() {
        state.update(codeSnapshot(a, b))
        val chat = chats.wall(WALL_CANVAS_CHAT)
        state.pages.showWall(WallScope(listOf(b.path), "docs"))
        chat.ask()
        assertTrue("fun help() = 2" in system())
        assertFalse("fun parse() = 1" in system())
    }
}
