package dev.insight.settings

import kotlinx.coroutines.ThreadContextElement
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The model a chat turn answers with. Added to the turn's coroutine context, it makes [ChatSettings.createClient] and the
 * configured context budgets resolve that model on every thread the turn resumes on, so chat backends stay model-agnostic.
 */
class ChatModelSelection(
    val modelId: String,
) : AbstractCoroutineContextElement(Key),
    ThreadContextElement<String?> {
    companion object Key : CoroutineContext.Key<ChatModelSelection> {
        private val selected = ThreadLocal<String?>()

        /** The model selected for the running chat turn, or null outside one. */
        fun current(): String? = selected.get()
    }

    override fun updateThreadContext(context: CoroutineContext): String? = selected.get().also { selected.set(modelId) }

    override fun restoreThreadContext(
        context: CoroutineContext,
        oldState: String?,
    ) = selected.set(oldState)
}
