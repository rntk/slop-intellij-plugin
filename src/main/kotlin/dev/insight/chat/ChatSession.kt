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

/** An independently owned conversation, reusable by the sidebar and chart. */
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

    private val chart = backendFactory.chartContext()
    private val history =
        mutableListOf(
            ChatMessage(
                ChatRole.NOTICE,
                welcome ?: if (chart == null) {
                    "Welcome to Insight. Ask about this project."
                } else {
                    "Ask about this flow chart. I show the answer on the chart: paths, entry points, data flows and the steps involved."
                },
            ),
        )
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var turn: Job? = null
    private var discarded = false
    final override var busy: Boolean = false
        private set
    final override val messages: List<ChatMessage> get() = history.toList()
    internal val fileTraces = mutableListOf<FileTrace>()

    /** Follow-up questions the latest reply suggested; cleared when a message is sent or the chat is cleared. */
    var followups: List<String> = emptyList()
        private set

    /** Written by suggest_followups during a turn, published when the reply succeeds. */
    @Volatile private var proposed: List<String> = emptyList()

    /** The chart this session explains, for resolving references in replies (EDT); null when references are unsupported. */
    internal val chartReferences: ChartReferences? get() = chart as? ChartReferences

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
        followups = emptyList()
        proposed = emptyList()
        busy = true
        chart?.beginReply()
        notifyViews()
        // The whole transcript goes to the backend: it replays the conversation and digests tool events, never sending them as messages.
        val turnModel = this.model
        val author = turnModel?.label
        val request = author?.let { attributeReplies(messages, it) } ?: messages
        val selection = turnModel?.id?.let(::ChatModelSelection) ?: EmptyCoroutineContext
        turn =
            scope.launch(Dispatchers.EDT) {
                try {
                    suspend fun requestReply(): String =
                        withContext(Dispatchers.Default + FileTraceContext(fileTrace) + selection) {
                            val backend = withContext(Dispatchers.IO) { backendFactory.create { proposed = it } }
                            backend.reply(request) { event ->
                                withContext(Dispatchers.EDT) {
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
                    history += ChatMessage(ChatRole.ASSISTANT, reply, chartReferences?.revision, chartReferences?.storyId, model = author)
                    followups = proposed
                } catch (e: CancellationException) {
                    // The IDE cancels the progress scope; Stop/discard cancel this entire turn instead.
                    if (coroutineContext.isActive) history += ChatMessage(ChatRole.NOTICE, "Stopped.")
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Chat reply failed", e)
                    history += ChatMessage(ChatRole.NOTICE, "The response failed: ${describeChatFailure(e)}")
                } finally {
                    fileTrace.finish()
                    if (discarded) {
                        history.clear()
                        fileTraces.clear()
                        followups = emptyList()
                        proposed = emptyList()
                    }
                    busy = false
                    turn = null
                    notifyViews()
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

    /** Whether the chart changes of the latest reply can be undone; EDT. */
    val chartRestorable: Boolean get() = !busy && chart?.restorable == true

    fun restoreChart() {
        if (busy || chart == null) return
        history +=
            ChatMessage(
                ChatRole.NOTICE,
                if (chart.restore()) {
                    "Chart restored to before the last reply."
                } else {
                    "Nothing to restore: this chat made no chart change since, or another chat or a rebuild changed the chart after it."
                },
            )
        notifyViews()
    }

    /** Shows the function a reply referenced on the chart, or a notice when it is stale or unknown; EDT. */
    fun openReference(
        revision: Int,
        node: Int,
    ) {
        val notice = chartReferences?.openReference(revision, node) ?: return
        history += ChatMessage(ChatRole.NOTICE, notice)
        notifyViews()
    }

    /** Steps the active story on the chart to [beat] (1-based), or shows a notice when it cannot; EDT. */
    fun openBeat(
        revision: Int,
        beat: Int,
        storyId: Int? = null,
    ) {
        val notice = chartReferences?.openBeat(revision, beat, storyId) ?: return
        history += ChatMessage(ChatRole.NOTICE, notice)
        notifyViews()
    }

    fun clear() {
        if (busy) return
        backendFactory.clear()
        onClear()
        history.clear()
        fileTraces.clear()
        followups = emptyList()
        notifyViews()
    }

    /** Permanently releases an owned conversation, including a turn cancelled before it starts. */
    final override fun discard() {
        discarded = true
        backendFactory.dispose()
        turn?.cancel()
        turn = null
        busy = false
        history.clear()
        fileTraces.clear()
        followups = emptyList()
        proposed = emptyList()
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
