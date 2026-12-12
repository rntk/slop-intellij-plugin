package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import dev.insight.InsightBundle
import dev.insight.agent.ChatBackend
import dev.insight.review.atoms.AtomChatFocus
import dev.insight.review.wall.WallChats
import kotlinx.coroutines.CoroutineScope
import java.util.concurrent.ConcurrentHashMap

/**
 * A review's Atoms chats, one set of conversations per [AtomChatFocus.key], kept for the review's life so they outlast the
 * page's rebuilds, scopes and runs. [backend] answers one turn about a focus; it is called off the EDT. EDT otherwise.
 */
internal class AtomChats(
    project: Project,
    scope: CoroutineScope,
    backend: (AtomChatFocus) -> ChatBackend,
) : Disposable {
    /** The latest focus opened under each key; a turn reads it, so a reopened chat answers about what the page shows now. */
    private val focuses = ConcurrentHashMap<String, AtomChatFocus>()

    val chats: WallChats =
        WallChats(
            project,
            scope,
            backend = { key -> backend(focuses[key] ?: error("No Atoms chat focus for $key")) },
            welcome = { key -> atomChatWelcome(focuses[key]) },
            subject = { key ->
                focuses[key]?.let { InsightBundle.message("atoms.chat.subject", it.levelLabel.lowercase(), it.title) }
                    ?: InsightBundle.message("atoms.chat.subject.default")
            },
        )

    init {
        Disposer.register(this, chats)
    }

    /** Makes [focus] the subject of its key's chats. */
    fun register(focus: AtomChatFocus) {
        focuses[focus.key] = focus
    }

    /** Whether [key] has a conversation with a question in it, or one that is answering. */
    fun hasConversation(key: String): Boolean = focuses.containsKey(key) && chats.hasConversation(key)

    fun busy(key: String): Boolean = focuses.containsKey(key) && chats.busy(key)

    fun questions(key: String): Int = if (focuses.containsKey(key)) chats.followUpCount(key) else 0

    /** Calls [listener] on the EDT with the key whose chats changed. */
    fun subscribe(listener: (String) -> Unit): Disposable = chats.subscribe(listener)

    /** Stops every active chat turn, as when the review's revision changes. */
    fun stop() = chats.stop()

    override fun dispose() = Unit
}

/** What the Atoms page needs to open chats: the review's [chats], and the dock that shows one. */
internal class AtomChatPort(
    val chats: AtomChats,
    /** Shows the chat about a focus in the page's chat pane and moves the keyboard to its input. */
    val open: (AtomChatFocus) -> Unit,
    /** The key of the chat the pane shows now; null while it is closed. */
    val shownKey: () -> String?,
)

/** How a chat button reads for its key: nothing yet, an earlier conversation, a reply running, or the chat shown now. */
internal data class AtomChatMarker(
    val talked: Boolean,
    val busy: Boolean,
    val open: Boolean,
    val questions: Int,
)

internal fun AtomChatPort.marker(key: String) =
    AtomChatMarker(chats.hasConversation(key), chats.busy(key), shownKey() == key, chats.questions(key))
