package dev.insight.canvas

import dev.insight.agent.CallAllowance
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.ClippedTool
import dev.insight.agent.LimitedTool
import dev.insight.agent.SubagentTool
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.ToolRegistry
import dev.insight.agent.applyTo
import dev.insight.chat.ChatModelTarget
import dev.insight.chat.LlmChatBackend
import dev.insight.chat.chatModelChoices
import dev.insight.chat.configuredModelId
import dev.insight.chat.question
import dev.insight.llm.CompletionFn
import dev.insight.prompts.Prompts
import dev.insight.settings.ChatSettings

/**
 * Limits of the board assistant, an orchestrator that keeps a compact context. Per reply: cards opened ([maxOpened]),
 * requests to card chats ([cardAsks]), tasks handed to a helper ([delegations]) and the helper's rounds, context and
 * answer size. Its own conversation: the board snapshot ([boardChars]), one tool result ([toolResultChars]), one
 * project read loaded from the registry ([projectReadChars]), earlier turns ([historyChars], [historyMessages]) and
 * tool rounds per reply ([toolRounds]); each caps the configured budget, never raises it.
 */
data class CanvasAssistantLimits(
    val maxOpened: Int = CANVAS_OPEN_LIMIT,
    val cardAsks: Int = 3,
    val delegations: Int = 6,
    val subagentRounds: Int = 12,
    val subagentContextChars: Int = 48_000,
    val subagentAnswerChars: Int = 3_000,
    val boardChars: Int = 6_000,
    val toolResultChars: Int = 6_000,
    val projectReadChars: Int = 2_500,
    val historyChars: Int = 12_000,
    val historyMessages: Int = 16,
    val toolRounds: Int = 30,
)

/** [budget] capped by the orchestrator's [limits], so its own context stays small. */
internal fun canvasAssistantBudget(
    budget: ChatBudget,
    limits: CanvasAssistantLimits,
): ChatBudget =
    budget.copy(
        historyChars = minOf(budget.historyChars, limits.historyChars),
        historyMessages = minOf(budget.historyMessages, limits.historyMessages),
        snapshotChars = minOf(budget.snapshotChars, limits.boardChars),
        toolResultChars = minOf(budget.toolResultChars, limits.toolResultChars),
        toolRounds = minOf(budget.toolRounds, limits.toolRounds),
    )

/** What the context sent with the assistant's questions is called. */
internal const val CANVAS_BOARD_LABEL = "Board"

/** The assistant's tools for one reply: [initial] are offered from the start, [registry] holds the rest by topic. */
data class CanvasAssistantTools(
    val initial: List<ChatTool>,
    val registry: ToolRegistry,
)

/** The canvas tools the assistant starts with; the others, and project reads, load with search_tools. */
val CANVAS_ASSISTANT_TOOLS = listOf("focus_card", "open_file", "trace_callers")

/** The registry topic of the orchestrator's own project reads. */
internal const val CANVAS_PROJECT_TOPIC =
    "quick checks of project files: listing files, reading a few lines, searching text; results are cut short, so " +
        "hand broader reading to delegate_task"

/** delegate_task as the board assistant sees it: its way to research, since it reads little itself. */
internal const val CANVAS_DELEGATE_DESCRIPTION =
    "Hand research to a helper that searches and reads project files with its own tools and returns a brief answer " +
        "citing path:line; the reads stay out of this conversation. Use it to find where something is defined, used, " +
        "configured or how a flow works, then show the result on the board. The helper sees only the task, so name " +
        "the symbols, paths and question; give independent questions as separate tasks."

/**
 * The board assistant's tools for one reply. "current" names the focused card of [viewState] at each call, else the
 * root card. Initial: [CANVAS_ASSISTANT_TOOLS], ask_card_chat and, with [subagent], delegate_task, whose helper gets
 * [projectTools] and reports its calls to [onToolCall]. The other canvas tools are registered by topic, with
 * focus_card in place of show_card, and [projectTools] under [CANVAS_PROJECT_TOPIC], each result cut to
 * [CanvasAssistantLimits.projectReadChars]. [prompts] turns tools off or rewords them, for the assistant and for the
 * helper. Create once per reply: allowances count per reply.
 */
internal fun canvasAssistantTools(
    actions: CanvasActions,
    viewState: () -> CanvasViewState,
    projectTools: List<ChatTool>,
    prompts: Prompts,
    subagent: CompletionFn? = null,
    onToolCall: suspend (ToolCallEvent) -> Unit = {},
    limits: CanvasAssistantLimits = CanvasAssistantLimits(),
): CanvasAssistantTools {
    val policy = prompts.tools(CanvasAssistantPrompts.PIPELINE)
    val delegate =
        subagent?.takeIf { policy.isEnabled(SubagentTool.DELEGATE_TASK) }?.let {
            SubagentTool(
                it,
                projectTools,
                systemPrompt = prompts.text(CanvasDelegatePrompts.SYSTEM),
                toolPolicy = prompts.tools(CanvasDelegatePrompts.PIPELINE),
                userPrompt = canvasDelegateTask(prompts),
                description = CANVAS_DELEGATE_DESCRIPTION,
                maxRounds = limits.subagentRounds,
                contextChars = limits.subagentContextChars,
                answerChars = limits.subagentAnswerChars,
                onToolCall = onToolCall,
            )
        }
    val tools = assembleAssistantTools(actions, viewState, projectTools, delegate, limits)
    return CanvasAssistantTools(policy.applyTo(tools.initial), policy.applyTo(tools.registry))
}

/** [canvasAssistantTools] before any customization; [delegate] is the delegate_task tool, if offered. */
internal fun assembleAssistantTools(
    actions: CanvasActions,
    viewState: () -> CanvasViewState,
    projectTools: List<ChatTool>,
    delegate: ChatTool?,
    limits: CanvasAssistantLimits,
): CanvasAssistantTools {
    val canvas =
        CanvasToolContext(
            actions,
            { viewState().focusedCardId?.takeIf { actions.session.card(it) != null } ?: CANVAS_ROOT },
            "the focused card",
        )
    val registry = canvasToolRegistry(canvas, canvasOpenAllowance(limits.maxOpened), show = FocusCardTool(canvas))
    if (projectTools.isNotEmpty()) {
        val instead = if (delegate != null) "hand broader reads to delegate_task" else "narrow the read"
        registry.register(CANVAS_PROJECT_TOPIC, projectTools.map { ClippedTool(it, limits.projectReadChars, instead) })
    }
    val ask =
        LimitedTool(
            AskCardChatTool(canvas),
            CallAllowance(limits.cardAsks, "This reply has asked card chats ${limits.cardAsks} times, the most one reply may."),
        )
    val limited =
        delegate?.let {
            LimitedTool(
                it,
                CallAllowance(limits.delegations, "This reply has delegated ${limits.delegations} tasks, the most one reply may."),
            )
        }
    val initial = CANVAS_ASSISTANT_TOOLS.mapNotNull { registry[it] } + listOfNotNull(ask, limited)
    return CanvasAssistantTools(initial, registry)
}

/**
 * The board assistant's chat backend, an orchestrator: each reply builds fresh [canvasAssistantTools] and runs one
 * [LlmChatBackend] turn with the texts and tools of [prompts] within [budget] capped by [limits] ([canvasAssistantBudget]),
 * sending [canvasBoardContext] of [viewState] with the question. [viewState] and [projectTools] are read off the EDT.
 * Create one per turn, with that turn's [prompts]. [subagent] answers delegated tasks, possibly with another model than [complete]; null leaves delegate_task out.
 */
class CanvasAssistantBackend(
    private val complete: CompletionFn,
    private val projectTools: () -> List<ChatTool>,
    private val actions: CanvasActions,
    private val viewState: () -> CanvasViewState,
    private val prompts: Prompts,
    budget: ChatBudget = ChatBudget.of(ChatProfile.ASSISTANT),
    private val subagent: CompletionFn? = complete,
    private val limits: CanvasAssistantLimits = CanvasAssistantLimits(),
) : ChatBackend {
    private val budget = canvasAssistantBudget(budget, limits)

    override suspend fun reply(
        messages: List<ChatMessage>,
        onToolCall: suspend (ToolCallEvent) -> Unit,
    ): String {
        val tools = canvasAssistantTools(actions, viewState, projectTools(), prompts, subagent, onToolCall, limits)
        return LlmChatBackend(
            complete,
            tools.initial,
            prompts.text(CanvasAssistantPrompts.SYSTEM),
            budget,
            context = { canvasBoardContext(actions.session, viewState(), budget.snapshotChars) },
            contextLabel = CANVAS_BOARD_LABEL,
            registry = tools.registry,
            userPrompt = prompts.question(CanvasAssistantPrompts.QUESTION),
        ).reply(messages, onToolCall)
    }
}

/** The subagent model choice that follows the orchestrator's model. */
internal const val SAME_AS_ORCHESTRATOR = "Same as orchestrator"

/** What the subagent model picker names: the model [subagentId] picks while configured, else [SAME_AS_ORCHESTRATOR]. */
internal fun subagentModelLabel(
    state: ChatSettings.State,
    subagentId: String?,
): String =
    "Subagents: " +
        (configuredModelId(state, subagentId)?.let { id -> state.models.first { it.id == id }.label } ?: SAME_AS_ORCHESTRATOR.lowercase())

/**
 * The model the board assistant's subagents answer with, chosen in its panel: a model id, or null for the
 * orchestrator's. Kept in memory, as the orchestrator's choice is. [effectiveId] is read off the EDT per reply.
 */
internal class SubagentModelTarget(
    private val settings: () -> ChatSettings.State = { ChatSettings.getInstance().state },
) : ChatModelTarget {
    @Volatile
    override var selectedId: String? = null
        private set

    override fun select(id: String?) {
        selectedId = id
    }

    /** The configured model to hand subagents, null for the orchestrator's. */
    val effectiveId: String? get() = configuredModelId(settings(), selectedId)

    override val text: String get() = subagentModelLabel(settings(), selectedId)
    override val toolTip: String
        get() = "Model delegated tasks run with: ${text.removePrefix("Subagents: ")}. The orchestrator plans and shows results."
    override val accessibleName: String get() = "Subagent model: ${text.removePrefix("Subagents: ")}"
    override val title: String get() = "Subagents Answer With"

    override fun choices(state: ChatSettings.State) = chatModelChoices(state, selectedId, SAME_AS_ORCHESTRATOR)
}
