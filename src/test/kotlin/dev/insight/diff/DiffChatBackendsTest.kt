package dev.insight.diff

import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.diff.walk.WalkCanvasView
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.model.ReviewFile
import dev.insight.prompts.Prompts
import dev.insight.review.ChatFocus
import dev.insight.review.ReviewNote
import dev.insight.review.WallScope
import dev.insight.review.wall.WALL_CANVAS_CHAT
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffChatBackendsTest {
    private val a = file("src/A.kt", "newA")
    private val b = file("src/B.kt", "newB")
    private val state = DiffReviewState().apply { update(ReviewSnapshot(listOf(a, b), emptyList())) }
    private val requests = mutableListOf<CompletionRequest>()
    private val addedFiles = mutableMapOf<String, String>()
    private var focus: ChatFocus? = null
    private var walkCanvas: WalkCanvasView? = null

    private val backends =
        DiffChatBackends(
            state,
            captureContext = { Context() },
            focus = { focus },
            selectedPaths = { listOf(a.path, b.path) },
            walkCanvas = { walkCanvas },
            completion = {
                { request ->
                    requests += request
                    Completion("Reply.")
                }
            },
            prompts = { Prompts.BUNDLED },
            reviewTools = { emptyList() },
            projectTools = { emptyList() },
            addedFileText = { addedFiles[it] },
            budgetOf = { ChatBudget.of(it) },
            ui = Dispatchers.Unconfined,
        )

    private class Context : DiffReviewContext {
        override suspend fun state(
            offset: Int,
            patchBudget: Int,
        ) = "whole diff state"

        override suspend fun read(
            paths: List<String>,
            offset: Int,
        ) = error("Not read here")

        override suspend fun addNotes(notes: List<ReviewNote>) = error("Not used here")
    }

    private fun file(
        path: String,
        added: String,
    ) = ReviewFile(path, "/p/$path", null, "modified", "@@ -1 +1 @@\n-old\n+$added\n", path)

    private fun ask(backend: ChatBackend): String = runBlockingWithTimeout { backend.reply(listOf(ChatMessage(ChatRole.USER, "Why?"))) {} }

    private fun systemPrompt() =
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

    @Test fun `the review chat sends the whole diff's state with the question`() {
        assertEquals("Reply.", ask(backends.review()))
        assertTrue(question(), question().startsWith("Why?"))
        assertTrue(question(), "Current diff snapshot" in question() && "whole diff state" in question())
    }

    @Test fun `a focused chat pins the focused diff and sends only its files' state`() {
        focus = ChatFocus("A.kt", listOf(a.path))
        ask(backends.review())
        assertTrue("+newA" in systemPrompt())
        assertFalse("+newB" in systemPrompt())
        assertTrue(question(), "Current focus snapshot" in question() && a.path in question())
        assertFalse(question(), b.path in question())
    }

    @Test fun `an empty review answers without the model`() {
        state.update(ReviewSnapshot(emptyList(), emptyList()))
        assertEquals("There are no changed files.", ask(backends.review()))
        assertTrue(requests.isEmpty())
    }

    @Test fun `a wall file's chat pins its own diff`() {
        ask(backends.wall(a.path))
        assertTrue("+newA" in systemPrompt())
        assertFalse("+newB" in systemPrompt())
    }

    @Test fun `a file from outside the change is pinned by its source, or is told to be gone`() {
        addedFiles["src/Extra.kt"] = "class Extra"
        ask(backends.wall("src/Extra.kt"))
        assertTrue("class Extra" in systemPrompt())

        requests.clear()
        assertEquals(
            "src/Gone.kt is no longer part of this change, so there is no diff to discuss.",
            ask(backends.wall("src/Gone.kt")),
        )
        assertTrue(requests.isEmpty())
    }

    @Test fun `the wall's own chat pins the files it shows when asked`() {
        val chat = backends.wall(WALL_CANVAS_CHAT)
        state.pages.showWall(WallScope(listOf("src/Gone.kt"), "Some"))
        assertEquals("The wall shows no changed files, so there is no diff to discuss.", ask(chat))
        assertTrue(requests.isEmpty())

        state.pages.showWall(WallScope(listOf(b.path), "Some"))
        ask(chat)
        assertTrue("+newB" in systemPrompt())
        assertFalse("+newA" in systemPrompt())
    }

    @Test fun `a walkthrough card's chat pins its change until it leaves the diff`() {
        ask(backends.walk("${a.path}#1"))
        assertTrue("newA" in systemPrompt())

        requests.clear()
        assertEquals(
            "This change is no longer part of the diff, so there is nothing to discuss about it.",
            ask(backends.walk("src/Gone.kt#1")),
        )
        assertTrue(requests.isEmpty())
    }

    @Test fun `the walkthrough canvas's chat pins the cards shown when asked`() {
        walkCanvas = WalkCanvasView(listOf("${a.path}#1"), emptyList())
        ask(backends.walk(WALL_CANVAS_CHAT))
        assertTrue("newA" in systemPrompt())
    }
}
