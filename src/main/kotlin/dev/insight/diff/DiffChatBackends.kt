package dev.insight.diff

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.applyTo
import dev.insight.chat.LlmChatBackend
import dev.insight.chat.question
import dev.insight.diff.walk.WalkCanvasView
import dev.insight.diff.walk.WalkChatPrompts
import dev.insight.diff.walk.Walkthrough
import dev.insight.diff.walk.walkCanvasChatPrompt
import dev.insight.diff.walk.walkCardChatPrompt
import dev.insight.diff.walk.walkChatTools
import dev.insight.linkedtext.findReportSourceFileSuspending
import dev.insight.llm.CompletionFn
import dev.insight.model.ReviewFile
import dev.insight.prompts.Prompts
import dev.insight.review.ChatFocus
import dev.insight.review.current
import dev.insight.review.ui.readVirtualFileTextSuspending
import dev.insight.review.wall.MAX_ADDED_FILE_BYTES
import dev.insight.review.wall.WALL_CANVAS_CHAT
import dev.insight.settings.configuredChatBudget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * The backends of a diff review's chats: the review's own, and those of its Diffs wall and Walkthrough. Each turn captures what
 * it needs from [state] on the EDT ([ui]), so its answer describes the change as it was when the question was asked.
 */
internal class DiffChatBackends(
    private val state: DiffReviewState,
    /** Captures the snapshot for one turn's tools. */
    private val captureContext: () -> DiffReviewContext,
    /** What the review's chat is focused on, or null for the whole change. */
    private val focus: () -> ChatFocus?,
    private val selectedPaths: () -> List<String>,
    /** The cards on the Walkthrough's canvas, or null while there is none. */
    private val walkCanvas: () -> WalkCanvasView?,
    private val completion: suspend () -> CompletionFn,
    /** The prompts in effect, read once per turn. */
    private val prompts: () -> Prompts,
    /** The review chat's tools over a captured context. */
    private val reviewTools: (DiffReviewContext) -> List<ChatTool>,
    /** The tools reading current project files. */
    private val projectTools: () -> List<ChatTool>,
    /** The text of a project file added to the wall from outside the change, or null when it cannot be shown. */
    private val addedFileText: suspend (path: String) -> String?,
    private val budgetOf: (ChatProfile) -> ChatBudget = ::configuredChatBudget,
    private val ui: CoroutineContext = Dispatchers.EDT,
) {
    /** One turn of the review's chat, about its focus or else the whole change. */
    fun review(): ChatBackend =
        backend { messages, onToolCall ->
            val prompts = prompts()
            val (context, snapshot, turnFocus) =
                withContext(ui) {
                    Triple(
                        captureContext(),
                        state.snapshot,
                        focus()?.current(
                            state.snapshot.files.mapTo(hashSetOf()) { it.path },
                            state.summaries,
                            state.topicSummaries,
                            state.groupingSummaries,
                        ),
                    )
                }
            val files = snapshot.files
            if (files.isEmpty()) return@backend "There are no changed files."
            // Reviews accumulate evidence for many rounds; evict in chunks so the request prefix stays cacheable.
            val budget = budgetOf(ChatProfile.REVIEW)
            LlmChatBackend(
                completion(),
                prompts.tools(DiffChatPrompts.REVIEW).applyTo(reviewTools(context)),
                diffChatPrompt(files, turnFocus, prompts),
                budget,
                context =
                    if (turnFocus == null) {
                        { context.state(0, budget.snapshotChars) }
                    } else {
                        { withContext(ui) { focusState(snapshot, turnFocus) } }
                    },
                contextLabel = if (turnFocus == null) DIFF_CONTEXT_LABEL else DIFF_FOCUS_LABEL,
                userPrompt = prompts.question(DiffChatPrompts.REVIEW_QUESTION),
            ).reply(messages, onToolCall)
        }

    /**
     * One turn of a Diffs wall chat: the wall's own under [WALL_CANVAS_CHAT], else the chat about the file at [path]. Both read
     * the rest of the change, both sides of its files and current project files through tools. Canvas notes and source cards are
     * not offered.
     */
    fun wall(path: String): ChatBackend = if (path == WALL_CANVAS_CHAT) wallCanvas() else wallFile(path)

    /** Pins the file's diff and summary, or the source of a file that was added to the wall from outside the change. */
    private fun wallFile(path: String): ChatBackend =
        backend { messages, onToolCall ->
            val prompts = prompts()
            val budget = budgetOf(ChatProfile.FOCUSED)
            // The prompt of a changed file; an added file's is null here, as its source is read off the EDT.
            val (context, changedPrompt, comparison) =
                withContext(ui) {
                    val comparison = state.snapshot.comparison.summary
                    val file = state.snapshot.files.firstOrNull { it.path == path }
                    Triple(
                        captureContext(),
                        file?.let { wallChatPrompt(it, state.summaries.fileTexts[path], comparison, prompts, budget.pinnedChars) },
                        comparison,
                    )
                }
            val prompt =
                changedPrompt
                    ?: addedFileText(path)?.let { wallAddedSourceChatPrompt(path, it, comparison, prompts, budget.pinnedChars) }
                    ?: return@backend "$path is no longer part of this change, so there is no diff to discuss."
            LlmChatBackend(
                completion(),
                prompts.tools(DiffChatPrompts.WALL_FILE).applyTo(wallChatTools(context) + projectTools()),
                prompt,
                budget,
                userPrompt = prompts.question(DiffChatPrompts.WALL_FILE_QUESTION),
            ).reply(messages, onToolCall)
        }

    /** Pins the diffs of every file the wall shows when the question is asked. */
    private fun wallCanvas(): ChatBackend =
        backend { messages, onToolCall ->
            val prompts = prompts()
            val (context, files, comparison) =
                withContext(ui) {
                    Triple(captureContext(), state.wallFiles, state.snapshot.comparison.summary)
                }
            if (files.isEmpty()) return@backend "The wall shows no changed files, so there is no diff to discuss."
            val complete = completion()
            val budget = budgetOf(ChatProfile.FOCUSED)
            LlmChatBackend(
                complete,
                prompts.tools(DiffChatPrompts.WALL_CANVAS).applyTo(wallChatTools(context) + projectTools()),
                wallCanvasChatPrompt(files, comparison, prompts, budget.pinnedChars),
                budget,
                userPrompt = prompts.question(DiffChatPrompts.WALL_CANVAS_QUESTION),
            ).reply(messages, onToolCall)
        }

    /**
     * One turn of a Walkthrough chat under [key]: a hunk card's chat pins that hunk, its steps and the hunks linked to it; the
     * canvas's own chat pins the steps and every card the canvas shows when the question is asked. Both read the rest of the
     * walkthrough, both sides of the changed files and current project files through read-only tools.
     */
    fun walk(key: String): ChatBackend =
        backend { messages, onToolCall ->
            val prompts = prompts()
            val budget = budgetOf(ChatProfile.FOCUSED)
            // Only immutable state is captured on the EDT; the prompt is formatted off it, as a hunk may be huge.
            val (files, walk, comparison, view) =
                withContext(ui) {
                    val view = if (key == WALL_CANVAS_CHAT) walkCanvas() ?: WalkCanvasView(emptyList(), emptyList()) else null
                    WalkChatCapture(state.snapshot.files, state.shownWalkthrough, state.snapshot.comparison.summary, view)
                }
            val prompt =
                withContext(Dispatchers.Default) {
                    if (view != null) {
                        walkCanvasChatPrompt(walk, view, comparison, prompts, budget.pinnedChars)
                    } else {
                        walkCardChatPrompt(walk, key, comparison, prompts, budget.pinnedChars)
                    }
                } ?: return@backend "This change is no longer part of the diff, so there is nothing to discuss about it."
            val complete = completion()
            val (pipeline, question) =
                if (view != null) {
                    WalkChatPrompts.CANVAS to WalkChatPrompts.CANVAS_QUESTION
                } else {
                    WalkChatPrompts.CARD to WalkChatPrompts.CARD_QUESTION
                }
            val tools = walkChatTools(files, walk, projectTools()).configured(prompts.tools(pipeline))
            LlmChatBackend(
                complete,
                tools.tools,
                prompt,
                budget,
                registry = tools.registry,
                userPrompt = prompts.question(question),
            ).reply(messages, onToolCall)
        }

    /**
     * The per-turn state of a focused chat: only the focused files, with their notes and source blocks. Their patches are
     * already pinned by [diffFocusPrompt], so none are repeated; the rest of the diff is left to the tools.
     */
    private fun focusState(
        snapshot: ReviewSnapshot,
        focus: ChatFocus,
    ): String {
        val paths = focus.files.toSet()
        return diffStateResult(
            snapshot.copy(files = snapshot.files.filter { it.path in paths }),
            selectedPaths().filter { it in paths },
            state.notes,
            0,
            0,
            state.sources.filter { it.range.path in paths },
        )
    }

    private fun backend(turn: suspend (messages: List<ChatMessage>, onToolCall: suspend (ToolCallEvent) -> Unit) -> String): ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String = turn(messages, onToolCall)
        }
}

/** What a Walkthrough chat turn reads on the EDT before its prompt is formatted off it; [view] only for the canvas's chat. */
private data class WalkChatCapture(
    val files: List<ReviewFile>,
    val walk: Walkthrough,
    val comparison: String,
    val view: WalkCanvasView?,
)

/** The text of the project file at [path], or null when it is missing, binary or too large to discuss. */
internal suspend fun addedWallFileText(
    project: Project,
    path: String,
): String? =
    findReportSourceFileSuspending(project, path, null)
        ?.takeIf { it.isValid && !it.isDirectory && !it.fileType.isBinary && it.length <= MAX_ADDED_FILE_BYTES }
        ?.let { readVirtualFileTextSuspending(it) }
