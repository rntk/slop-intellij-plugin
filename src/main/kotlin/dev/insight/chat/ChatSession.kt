package dev.insight.chat

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.agent.CapturedTextPool
import dev.insight.agent.ChatConversation
import dev.insight.agent.ChatMessage
import dev.insight.agent.FileTrace
import dev.insight.agent.FileTraceContext
import dev.insight.codereview.projectTextSpill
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
        state.restore(restored)
    }

    private val state = ChatTurnState(welcome)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var turn: Job? = null
    final override val busy: Boolean get() = state.busy
    final override val messages: List<ChatMessage> get() = state.messages
    internal val fileTraces = mutableListOf<FileTrace>()

    /** Replaced rather than cleared, so a cancelled turn still capturing files can only write into its old pool. */
    private var traceTexts = CapturedTextPool(projectTextSpill(project))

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
        get() = chatBackendLabel(modelId)

    /** Replies run on the default dispatcher. UI callers and notifications run on the EDT. */
    final override fun send(text: String) {
        if (state.discarded || state.busy || text.isBlank()) return
        // The whole transcript goes to the backend: it replays the conversation and digests tool events, never sending them as messages.
        val turnModel = this.model?.let { ChatTurnModel(it.id, it.label) }
        val started = state.beginTurn(text, turnModel) ?: return
        val fileTrace =
            FileTrace(started.prompt, traceTexts) {
                withContext(NonCancellable + Dispatchers.EDT) { if (!state.discarded) notifyViews() }
            }
        fileTraces += fileTrace
        notifyViews()
        val selection = turnModel?.id?.let(::ChatModelSelection) ?: EmptyCoroutineContext
        turn =
            scope.launch(Dispatchers.EDT) {
                try {
                    suspend fun requestReply(): String =
                        withContext(Dispatchers.Default + FileTraceContext(fileTrace) + selection) {
                            val backend = withContext(Dispatchers.IO) { backendFactory.create() }
                            backend.reply(started.request) { event ->
                                withContext(Dispatchers.EDT) {
                                    if (!state.apply(started, ChatTurnEvent.ToolCall(event))) return@withContext
                                    fileTrace.tool(event)
                                    notifyViews()
                                }
                            }
                        }
                    val reply =
                        replyProgressTitle(started.prompt)?.let { title ->
                            withBackgroundProgress(project, title) { requestReply() }
                        } ?: requestReply()
                    state.apply(started, ChatTurnEvent.Reply(reply))
                } catch (e: CancellationException) {
                    // The IDE cancels the progress scope; Stop/discard cancel this entire turn instead.
                    state.apply(started, ChatTurnEvent.Cancelled(external = coroutineContext.isActive))
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Chat reply failed", e)
                    state.apply(started, ChatTurnEvent.Failed(e))
                } finally {
                    fileTrace.finish()
                    // After restart or discard, busy and turn belong to the next conversation (or were already released).
                    if (state.apply(started, ChatTurnEvent.Finished)) {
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
        state.stop()
        notifyViews()
    }

    fun clear() {
        if (!state.clear()) return
        backendFactory.clear()
        onClear()
        fileTraces.clear()
        traceTexts = CapturedTextPool(projectTextSpill(project))
        notifyViews()
    }

    final override fun restart(welcome: String) {
        if (!state.restart(welcome)) return
        turn?.cancel()
        turn = null
        backendFactory.clear()
        onClear()
        fileTraces.clear()
        traceTexts = CapturedTextPool(projectTextSpill(project))
        notifyViews()
    }

    /** Permanently releases an owned conversation, including a turn cancelled before it starts. */
    final override fun discard() {
        state.discard()
        backendFactory.dispose()
        turn?.cancel()
        turn = null
        fileTraces.clear()
        traceTexts = CapturedTextPool(projectTextSpill(project))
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

    private companion object {
        val LOG = logger<ChatSession>()
    }
}
