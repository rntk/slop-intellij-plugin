package dev.insight.chat

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.agent.ChatConversation
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.FileTrace
import dev.insight.agent.FileTraceContext
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.attributeReplies
import dev.insight.agent.describeChatFailure
import dev.insight.settings.ChatModelSelection
import dev.insight.settings.ChatSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.EmptyCoroutineContext

/** An independently owned conversation, reusable across the IDE UI. */
open class ChatSession(
    private val project: Project,
    private val scope: CoroutineScope,
    private val backendFactory: ChatBackendFactory,
    welcome: String? = null,
    private val onClear: () -> Unit = {},
) : ChatConversation {
    /**
     * Restores messages after the welcome notice, dropping any saved copy of that notice. The model sees USER and ASSISTANT
     * messages. Save them from a `subscribe` listener.
     */
    constructor(
        project: Project,
        scope: CoroutineScope,
        backendFactory: ChatBackendFactory,
        welcome: String? = null,
        onClear: () -> Unit = {},
        restored: List<ChatMessage>,
    ) : this(project, scope, backendFactory, welcome, onClear) {
        history += restored.dropWhile { it.role == ChatRole.NOTICE && it.text == history.firstOrNull()?.text }
    }

    private val history =
        mutableListOf(
            ChatMessage(
                ChatRole.NOTICE,
                welcome ?: "Welcome to Insight. Ask about this project.",
            ),
        )
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var turn: Job? = null

    /** Bumped by restart and discard, so a cancelled turn that finishes late can't touch the conversation that replaced it. */
    private var generation = 0
    private var discarded = false
    final override var busy: Boolean = false
        private set
    final override val messages: List<ChatMessage> get() = history.toList()
    internal val fileTraces = mutableListOf<FileTrace>()

    /**
     * The id of the model this conversation's next turns use; null follows the default model in settings, as does an id no longer
     * configured. Earlier replies stay in the conversation, so another model can continue it or comment on them. EDT.
     */
    var modelId: String? = null
        set(value) {
            if (field == value) return
            field = value
            notifyViews()
        }

    /** The model the next turn uses, or null when no model is configured. */
    private val model: ChatSettings.ModelState? get() = ChatSettings.getInstance().state.model(modelId)

    /** The name of the model the next turn uses, for the chat status line. */
    val backendLabel: String
        get() = model?.label ?: "No LLM model configured"

    /** Replies run on the default dispatcher. UI callers and notifications run on the EDT. */
    final override fun send(text: String) {
        if (discarded || busy || text.isBlank()) return
        history += ChatMessage(ChatRole.USER, text.trim())
        val fileTrace =
            FileTrace(text.trim()) {
                withContext(NonCancellable + Dispatchers.EDT) { if (!discarded) notifyViews() }
            }
        fileTraces += fileTrace
        busy = true
        notifyViews()
        // The whole transcript goes to the backend: it replays the conversation and digests tool events, never sending them as messages.
        val turnModel = this.model
        val author = turnModel?.label
        val request = author?.let { attributeReplies(messages, it) } ?: messages
        val selection = turnModel?.id?.let(::ChatModelSelection) ?: EmptyCoroutineContext
        val turnGeneration = generation

        fun current() = turnGeneration == generation
        turn =
            scope.launch(Dispatchers.EDT) {
                try {
                    suspend fun requestReply(): String =
                        withContext(Dispatchers.Default + FileTraceContext(fileTrace) + selection) {
                            val backend = withContext(Dispatchers.IO) { backendFactory.create() }
                            backend.reply(request) { event ->
                                withContext(Dispatchers.EDT) {
                                    if (!current()) return@withContext
                                    fileTrace.tool(event)
                                    history += ChatMessage(ChatRole.TOOL, describe(event), toolCall = event)
                                    notifyViews()
                                }
                            }
                        }
                    val reply =
                        replyProgressTitle(text.trim())?.let { title ->
                            withBackgroundProgress(project, title) { requestReply() }
                        } ?: requestReply()
                    if (current()) history += ChatMessage(ChatRole.ASSISTANT, reply, model = author)
                } catch (e: CancellationException) {
                    // The IDE cancels the progress scope; Stop/discard cancel this entire turn instead.
                    if (coroutineContext.isActive && current()) history += ChatMessage(ChatRole.NOTICE, "Stopped.")
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Chat reply failed", e)
                    if (current()) history += ChatMessage(ChatRole.NOTICE, "The response failed: ${describeChatFailure(e)}")
                } finally {
                    fileTrace.finish()
                    // After restart or discard, busy and turn belong to the next conversation (or were already released).
                    if (current()) {
                        busy = false
                        turn = null
                        notifyViews()
                    }
                }
            }
    }

    /** Cancels the running turn, including its in-flight HTTP request. */
    fun stop() {
        val running = turn ?: return
        running.cancel()
        history += ChatMessage(ChatRole.NOTICE, "Stopped.")
        notifyViews()
    }

    fun clear() {
        if (busy) return
        backendFactory.clear()
        onClear()
        history.clear()
        fileTraces.clear()
        notifyViews()
    }

    final override fun restart(welcome: String) {
        if (discarded) return
        generation++
        turn?.cancel()
        turn = null
        busy = false
        backendFactory.clear()
        onClear()
        history.clear()
        history += ChatMessage(ChatRole.NOTICE, welcome)
        fileTraces.clear()
        notifyViews()
    }

    /** Permanently releases an owned conversation, including a turn cancelled before it starts. */
    final override fun discard() {
        discarded = true
        generation++
        backendFactory.dispose()
        turn?.cancel()
        turn = null
        busy = false
        history.clear()
        fileTraces.clear()
        listeners.clear()
    }

    final override fun subscribe(listener: () -> Unit): Disposable {
        listeners += listener
        return Disposable { listeners -= listener }
    }

    private fun notifyViews() = listeners.forEach { it() }

    /**
     * The whole turn, including tool calls and retries, shares one native IDE progress task.
     * Returns null when the backend owns the reply's progress.
     */
    protected open fun replyProgressTitle(text: String): String? = "Insight chat"

    private fun describe(event: ToolCallEvent): String {
        val arguments =
            event.arguments
                .entrySet()
                .joinToString(", ") { (key, value) ->
                    "$key=${if (value.isJsonPrimitive) value.asString else value.toString()}"
                }.let { if (it.length > 120) it.take(119) + "…" else it }
        val outcome = if (event.failed) " — ${event.result.lineSequence().first().take(160)}" else ""
        return "${event.name}($arguments)$outcome"
    }

    private companion object {
        val LOG = logger<ChatSession>()
    }
}
