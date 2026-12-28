package dev.insight.codereview

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.OnePixelSplitter
import com.intellij.util.ui.JBUI
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolCallEvent
import dev.insight.chat.ChatSession
import dev.insight.llm.CompletionFn
import dev.insight.review.wall.WallChatPanel
import dev.insight.review.wall.WallChats
import dev.insight.settings.configuredChatBudget
import dev.insight.settings.configuredPrompts
import dev.insight.ui.keepFocusWithin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.swing.JComponent

private const val DEFAULT_CHAT_PROPORTION = 0.68f

/**
 * The block chats of a [HeatBoard]: one conversation list per block, the dock that shows them, and the split it opens in
 * beside the document. [liveTarget] describes a block as scored now, by [HeatBlock.key], or is null once it left the scope.
 */
internal class HeatChatPane(
    private val project: Project?,
    private val id: String,
    private val scope: () -> CoroutineScope,
    private val completion: suspend () -> CompletionFn?,
    private val tools: () -> List<ChatTool>,
    private val liveTarget: (key: String) -> HeatChatTarget?,
    private val onReveal: (HeatBlock) -> Unit,
    /** Runs when a chat opens, closes, or gets a message. */
    private val onChanged: () -> Unit,
    /** The view that keeps the focus when the dock closes. */
    private val focusHost: JComponent,
) : Disposable {
    private val targets = ConcurrentHashMap<String, HeatChatTarget>()
    private var chats: WallChats? = null
    private var dock: CodeHeatmapChatDock? = null
    private var split: OnePixelSplitter? = null
    private var proportion: Float? = null

    val isOpen: Boolean get() = dock?.let { split?.secondComponent === it } == true

    /** The block whose chat is open, by [HeatBlock.key]. */
    val shownKey: String? get() = dock?.currentKey?.takeIf { isOpen }

    /** [document] in a new split, with the chat still beside it when it was open. */
    fun beside(document: JComponent): JComponent {
        val open = isOpen
        detach()
        return OnePixelSplitter(false, proportion ?: DEFAULT_CHAT_PROPORTION)
            .apply {
                name = "$id-chat-split"
                firstComponent = document
                setHonorComponentsMinimumSize(true)
                if (open) secondComponent = dock
            }.also { split = it }
    }

    /** Takes the chat off the page, for when there is no document to show it beside. */
    fun detach() {
        hideDock()
        split = null
    }

    fun open(key: String) {
        val chats = ensureChats() ?: return
        val target = liveTarget(key) ?: return
        targets[key] = target
        val dock =
            dock ?: CodeHeatmapChatDock(chats, onClose = ::close, onReveal = onReveal, id = id).also {
                Disposer.register(this, it)
                dock = it
            }
        split?.takeIf { it.secondComponent !== dock }?.let {
            it.secondComponent = dock
            it.proportion = proportion ?: defaultProportion(it.width)
        }
        dock.show(target)
        onChanged()
    }

    fun close() {
        if (!isOpen) return
        keepFocusWithin(focusHost) {
            hideDock()
            split?.revalidate()
            split?.repaint()
            dock?.clear()
        }
        onChanged()
    }

    /** Refreshes the open chat's score, threshold, and query. */
    fun refreshShown() {
        val fresh = shownKey?.let(liveTarget) ?: return
        targets[fresh.key] = fresh
        dock?.refreshContext(fresh)
    }

    /** Follows a new scope: drops the chats' blocks that left it, and closes the dock when its block did. */
    fun refreshScope() {
        for (key in targets.keys.toList()) {
            val fresh = liveTarget(key)
            if (fresh != null) targets[key] = fresh else targets.remove(key)
        }
        val fresh = shownKey?.let(targets::get)
        if (fresh != null) {
            dock?.refreshContext(fresh)
        } else {
            hideDock()
            dock?.clear()
        }
    }

    fun clear() {
        targets.clear()
        dock?.clear()
    }

    /** Stops the replies being written. */
    fun stop() {
        chats?.stop()
    }

    /** The blocks with a conversation, by [HeatBlock.key]. */
    fun chatted(): Set<String> {
        val chats = chats ?: return emptySet()
        return chats.keys.filter { chats.hasConversation(it) }.toSet()
    }

    private fun hideDock() {
        val split = split ?: return
        if (isOpen) proportion = split.proportion
        split.secondComponent = null
    }

    private fun ensureChats(): WallChats? {
        val proj = project ?: return null
        chats?.let { return it }
        val created =
            WallChats(
                proj,
                scope(),
                backend = ::backend,
                welcome = { key -> targets[key]?.let(::heatChatWelcome) ?: "Ask about this block." },
                subject = { key -> targets[key]?.block?.name ?: "block" },
            )
        Disposer.register(this, created)
        Disposer.register(created, created.subscribe { onChanged() })
        chats = created
        return created
    }

    private fun backend(key: String): ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String {
                val target =
                    withContext(Dispatchers.EDT) {
                        (liveTarget(key) ?: targets[key])?.also { targets[key] = it }
                    } ?: return "The selected block is no longer available."
                val complete = completion() ?: return "No LLM model is configured. Set one up in Insight Chat settings."
                val budget = configuredChatBudget(ChatProfile.FOCUSED)
                return codeHeatmapChatBackend(target, complete, tools(), configuredPrompts(), budget).reply(messages, onToolCall)
            }
        }

    private fun defaultProportion(width: Int): Float =
        if (width <= 0) DEFAULT_CHAT_PROPORTION else (1f - JBUI.scale(CodeHeatmapChatDock.WIDTH).toFloat() / width).coerceIn(0.4f, 0.85f)

    internal fun window(): WallChatPanel? = if (isOpen) dock?.activeWindow() else null

    internal fun activeSession(): ChatSession? = shownKey?.let { chats?.active(it) }

    internal fun target(key: String): HeatChatTarget? = targets[key]

    internal fun targetKeys(): Set<String> = targets.keys.toSet()

    internal fun dockTarget(): HeatChatTarget? = dock?.currentTarget()

    override fun dispose() {
        targets.clear()
        split?.secondComponent = null
        split = null
    }
}
