package dev.insight.canvas

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.ToolInputException
import dev.insight.chat.ChatSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The chat sessions of a canvas's cards, one per tab, whether the reader or a chat tool asks. [create] makes one from the
 * messages restored to it on first use (a send, an ask, a model switch), so a card nobody chats with holds none. Their
 * messages are kept in [model]. EDT, except [ask].
 */
internal class CanvasCardChats(
    private val model: CanvasSessionModel,
    private val create: (cardId: String, restored: List<ChatMessage>) -> ChatSession,
) : Disposable {
    private class Conversation(
        val session: ChatSession,
        val subscription: Disposable,
    )

    // By card, then by tab, as tab ids are scoped to their card.
    private val conversations = HashMap<String, LinkedHashMap<String, Conversation>>()
    private val listeners = HashMap<String, (chatId: String) -> Unit>()

    // Each result is the turn's messages, or null if its conversation closed.
    private val pendingAsks = mutableMapOf<ChatSession, CompletableDeferred<List<ChatMessage>?>>()
    private var disposed = false

    /** The session of tab [chatId] of card [cardId] if it has been made. */
    fun existing(
        cardId: String,
        chatId: String,
    ): ChatSession? = conversations[cardId]?.get(chatId)?.session

    /** The session of tab [saved] of card [cardId], made from its messages if it has not been yet. */
    fun session(
        cardId: String,
        saved: CanvasChat,
    ): ChatSession =
        conversations
            .getOrPut(cardId) { linkedMapOf() }
            .getOrPut(saved.id) {
                val session = create(cardId, saved.messages.toChatMessages())
                Conversation(
                    session,
                    session.subscribe {
                        model.setMessages(cardId, savedMessages(session.messages), saved.id, streaming = session.busy)
                        listeners[cardId]?.invoke(saved.id)
                    },
                )
            }.session

    /** Whether a reply runs in any of card [cardId]'s tabs. */
    fun replying(cardId: String): Boolean = conversations[cardId]?.values.orEmpty().any { it.session.busy }

    /** Calls [listener] with the tab whose session changed on card [cardId], once its messages are saved; one per card. */
    fun subscribe(
        cardId: String,
        listener: (chatId: String) -> Unit,
    ): Disposable {
        listeners[cardId] = listener
        return Disposable { listeners.remove(cardId, listener) }
    }

    /**
     * Asks card [cardId]'s selected chat [text] and waits for the turn to end; returns the reply, or a note when it failed
     * or was stopped. Throws [ToolInputException] while the chat is busy.
     */
    suspend fun ask(
        cardId: String,
        text: String,
    ): String =
        withContext(Dispatchers.EDT) {
            val saved = model.card(cardId)?.activeChat
            if (disposed || saved == null) return@withContext CLOSED_ASK
            val session = session(cardId, saved)
            if (session.busy) throw ToolInputException("That card's chat is still answering; try again later.")
            val before = session.messages.size
            val done = CompletableDeferred<List<ChatMessage>?>()
            pendingAsks[session] = done
            val subscription =
                session.subscribe {
                    if (!session.busy) done.complete(session.messages.drop(before))
                }
            try {
                session.send(text)
                if (!session.busy) done.complete(session.messages.drop(before))
                val added = done.await() ?: return@withContext CLOSED_ASK
                val reply = added.lastOrNull { it.role == ChatRole.ASSISTANT }
                val notice = added.lastOrNull { it.role == ChatRole.NOTICE }?.text
                reply?.text ?: ("The card's chat did not answer" + notice?.let { ": $it" }.orEmpty() + ".")
            } catch (e: CancellationException) {
                // The asker stopped waiting, as when Stop ends the assistant's reply.
                if (!done.isCompleted && session.busy) session.stop()
                throw e
            } finally {
                subscription.dispose()
                pendingAsks.remove(session, done)
            }
        }

    /** Ends the sessions of tabs that [card] no longer has. */
    fun update(card: CanvasCard) {
        val open = conversations[card.id] ?: return
        val removed = open.keys.filter { id -> card.chats.none { it.id == id } }
        removed.forEach { id -> open.remove(id)?.let(::discard) }
    }

    /** Ends the sessions of removed card [cardId]. */
    fun close(cardId: String) {
        conversations.remove(cardId)?.values?.forEach(::discard)
    }

    override fun dispose() {
        disposed = true
        conversations.keys.toList().forEach(::close)
    }

    private fun discard(conversation: Conversation) {
        conversation.subscription.dispose()
        try {
            conversation.session.discard()
        } finally {
            pendingAsks.remove(conversation.session)?.complete(null)
        }
    }

    private companion object {
        const val CLOSED_ASK = "The card's chat was closed before it answered."
    }
}
