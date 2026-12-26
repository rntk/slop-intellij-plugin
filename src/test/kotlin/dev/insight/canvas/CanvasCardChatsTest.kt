package dev.insight.canvas

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.ToolInputException
import dev.insight.chat.ChatBackendFactory
import dev.insight.chat.ChatSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel

/** The chats of a canvas's cards without any card shown, as the chat tools use them. */
class CanvasCardChatsTest : BasePlatformTestCase() {
    private val model = CanvasSessionModel(CanvasSession.new("Main.kt"))
    private val scope = CoroutineScope(SupervisorJob())
    private val replies = ArrayDeque<CompletableDeferred<String>>()
    private var made = 0
    private val chats =
        CanvasCardChats(model) { _, restored ->
            made++
            val backend =
                object : ChatBackend {
                    override suspend fun reply(
                        messages: List<ChatMessage>,
                        onToolCall: suspend (ToolCallEvent) -> Unit,
                    ) = replies.first().await()
                }
            ChatSession(project, scope, ChatBackendFactory { backend }, welcome = "Welcome", restored = restored)
        }
    private val root get() = model.card(CANVAS_ROOT)!!

    override fun tearDown() {
        try {
            Disposer.dispose(chats)
            scope.cancel()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testAnAskIsSavedOnTheCardAndToldToItsViewOnce() {
        val card = model.open(CANVAS_ROOT, CardKind.SELECTION, CardAnchor(0, 1, 0), "Main.kt", 0, "x")
        val told = mutableListOf<String>()
        val subscription = chats.subscribe(card.id) { told += it }
        assertNull(chats.existing(card.id, card.activeChatId))

        val ask = ask(card.id, "Why?")
        waitFor { chats.replying(card.id) }
        assertFalse("Tab ids are scoped to their card", chats.replying(CANVAS_ROOT))
        assertNull(chats.existing(CANVAS_ROOT, root.activeChatId))
        replies.first().complete("Because.")
        assertEquals("Because.", answer(ask))

        assertTrue(listOf("Why?", "Because.").all { text -> model.card(card.id)!!.messages.any { it.text == text } })
        assertEquals(setOf(card.activeChatId), told.toSet())
        assertEquals(1, made)

        val before = told.size
        subscription.dispose()
        chats.existing(card.id, card.activeChatId)!!.modelId = "other"
        assertEquals(before, told.size)
    }

    fun testABusyChatRefusesAnotherAskAndAFailedOneSaysWhy() {
        val ask = ask(CANVAS_ROOT, "First")
        waitFor { chats.replying(CANVAS_ROOT) }
        val second = scope.async { runCatching { chats.ask(CANVAS_ROOT, "Second") } }
        waitFor { second.isCompleted }
        assertTrue(runInCanvasBackground { second.await() }.exceptionOrNull() is ToolInputException)

        replies.first().completeExceptionally(IllegalStateException("No model."))
        val answer = answer(ask)
        assertTrue(answer, answer.startsWith("The card's chat did not answer: ") && "No model." in answer)
    }

    fun testClosingATabOrItsCardEndsItsAskAndLeavesTheOthers() {
        val first = root.activeChat
        chats.session(CANVAS_ROOT, first)
        val second = model.addChat(CANVAS_ROOT)!!
        val ask = ask(CANVAS_ROOT, "Tab")
        waitFor { chats.replying(CANVAS_ROOT) }
        chats.update(root)
        assertTrue("The tab is still open", chats.replying(CANVAS_ROOT))
        model.removeChat(CANVAS_ROOT, second.id)
        chats.update(root)
        assertEquals(CLOSED, answer(ask))
        assertNotNull(chats.existing(CANVAS_ROOT, first.id))
        assertNull(chats.existing(CANVAS_ROOT, second.id))

        val cardAsk = ask(CANVAS_ROOT, "Card")
        waitFor { chats.replying(CANVAS_ROOT) }
        chats.close(CANVAS_ROOT)
        assertEquals(CLOSED, answer(cardAsk))
        assertFalse(chats.replying(CANVAS_ROOT))
        assertEquals(CLOSED, answer(ask("gone", "Anyone?")))
    }

    fun testAnAskerThatStopsWaitingStopsTheReplyItAskedFor() {
        val ask = ask(CANVAS_ROOT, "Hold on")
        waitFor { chats.replying(CANVAS_ROOT) }
        ask.cancel()
        waitFor { ask.isCompleted && !chats.replying(CANVAS_ROOT) }
    }

    private fun ask(
        cardId: String,
        text: String,
    ): Deferred<String> {
        replies.addFirst(CompletableDeferred())
        return scope.async { chats.ask(cardId, text) }
    }

    private fun answer(ask: Deferred<String>): String {
        waitFor { ask.isCompleted }
        return runInCanvasBackground { ask.await() }
    }

    private fun waitFor(done: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching("The chat should get there", done, 30)

    private companion object {
        const val CLOSED = "The card's chat was closed before it answered."
    }
}
