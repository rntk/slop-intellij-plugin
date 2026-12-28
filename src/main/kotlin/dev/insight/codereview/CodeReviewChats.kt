package dev.insight.codereview

import com.intellij.openapi.application.EDT
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.applyTo
import dev.insight.chat.LlmChatBackend
import dev.insight.chat.question
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeFile
import dev.insight.model.CodeSnapshot
import dev.insight.prompts.Prompts
import dev.insight.review.ChatFocus
import dev.insight.review.current
import dev.insight.review.wall.WALL_CANVAS_CHAT
import dev.insight.settings.configuredChatBudget
import dev.insight.settings.configuredPrompts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/** Labels the overview sent with a question of the review's chat. */
internal const val CODE_SCOPE_LABEL = "Current code scope"

/** Labels it instead when the chat is narrowed to a focus. */
internal const val CODE_FOCUS_LABEL = "Current focus"

/** The chats of one code review: its own, and those of its Code wall. Each turn captures [state] on [ui] when it starts. */
internal class CodeReviewChats(
    private val state: CodeReviewState,
    private val completion: suspend () -> CompletionFn,
    /** Called on [ui]. */
    private val captureContext: () -> CodeReviewContext,
    private val reviewTools: (CodeReviewContext) -> List<ChatTool>,
    private val wallTools: (CodeReviewContext) -> List<ChatTool>,
    /** What the review's chat is narrowed to, if anything; called on [ui]. */
    private val focus: () -> ChatFocus?,
    /** The files selected in the review; called on [ui]. */
    private val selectedPaths: () -> List<String>,
    /** Reads a project file added to the wall from outside the scope; null when it is gone or cannot be shown as text. */
    private val readAddedFile: suspend (path: String) -> CodeFile?,
    private val budget: (ChatProfile) -> ChatBudget = ::configuredChatBudget,
    private val ui: CoroutineContext = Dispatchers.EDT,
    /** The current prompts; read once per turn. */
    private val prompts: () -> Prompts = ::configuredPrompts,
) {
    /** One turn of the review's chat, over the whole scope or its focus. */
    val review: ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String {
                val (context, scopeName, turnFocus) =
                    withContext(ui) {
                        Triple(
                            captureContext(),
                            codePromptScope(state.snapshot.scope),
                            focus()?.current(state.snapshot.byPath.keys, state.summaries, state.topicSummaries),
                        )
                    }
                if (context.snapshot.files.isEmpty()) return "There are no files in scope."
                val turnPrompts = prompts()
                // Reviews accumulate evidence for many rounds; evict in chunks so the request prefix stays cacheable.
                return LlmChatBackend(
                    completion(),
                    turnPrompts.tools(CodeChatPrompts.REVIEW).applyTo(reviewTools(context)),
                    codeReviewPrompt(scopeName, turnPrompts) + codeFocusPrompt(context.snapshot, turnFocus, turnPrompts),
                    budget(ChatProfile.REVIEW),
                    context =
                        if (turnFocus == null) {
                            { context.overview() }
                        } else {
                            { withContext(ui) { focusOverview(context.snapshot, turnFocus) } }
                        },
                    contextLabel = if (turnFocus == null) CODE_SCOPE_LABEL else CODE_FOCUS_LABEL,
                    userPrompt = turnPrompts.question(CodeChatPrompts.REVIEW_QUESTION),
                ).reply(messages, onToolCall)
            }
        }

    /** The chat of the wall's block of the file [path], or under [WALL_CANVAS_CHAT] the wall's own chat. */
    fun wall(path: String): ChatBackend = if (path == WALL_CANVAS_CHAT) wallCanvas() else wallFile(path)

    /**
     * One turn of a Code wall chat about [path]: that file's source and summary are pinned, and the rest of the scope, its
     * summaries and current project files are read through tools. Canvas notes and source cards are not offered.
     */
    private fun wallFile(path: String): ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String {
                val captured =
                    withContext(ui) {
                        val scopeName = codePromptScope(state.snapshot.scope)
                        val existing = state.snapshot.byPath[path]
                        Triple(captureContext(), existing to state.summaries.fileTexts[path], scopeName)
                    }
                val (context, fileAndSummary, scopeName) = captured
                val (existingFile, summary) = fileAndSummary
                val file =
                    existingFile ?: readAddedFile(path)
                        ?: return "$path is no longer in this review's scope, so there is no source to discuss."
                val complete = completion()
                val budget = budget(ChatProfile.FOCUSED)
                val turnPrompts = prompts()
                return LlmChatBackend(
                    complete,
                    turnPrompts.tools(CodeChatPrompts.WALL_FILE).applyTo(wallTools(context)),
                    codeWallChatPrompt(file, summary, scopeName, turnPrompts, budget.pinnedChars),
                    budget,
                    userPrompt = turnPrompts.question(CodeChatPrompts.WALL_FILE_QUESTION),
                ).reply(messages, onToolCall)
            }
        }

    /**
     * One turn of the Code wall's own chat: the source of every file the wall shows when the question is asked is pinned as far
     * as it fits, and the same tools as a file's chat read the rest.
     */
    private fun wallCanvas(): ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String {
                val (context, files, scopeName) =
                    withContext(ui) {
                        Triple(captureContext(), state.wallFiles, codePromptScope(state.snapshot.scope))
                    }
                if (files.isEmpty()) return "The wall shows no files, so there is no source to discuss."
                val complete = completion()
                val budget = budget(ChatProfile.FOCUSED)
                val turnPrompts = prompts()
                return LlmChatBackend(
                    complete,
                    turnPrompts.tools(CodeChatPrompts.WALL).applyTo(wallTools(context)),
                    codeWallCanvasChatPrompt(files, scopeName, turnPrompts, budget.pinnedChars),
                    budget,
                    userPrompt = turnPrompts.question(CodeChatPrompts.WALL_QUESTION),
                ).reply(messages, onToolCall)
            }
        }

    /**
     * The per-turn overview of a focused chat: only the focused files, with their notes and source blocks. Their source and
     * summaries are already pinned by [codeFocusPrompt]; the rest of the scope is left to the tools.
     */
    private fun focusOverview(
        snapshot: CodeSnapshot,
        focus: ChatFocus,
    ): String {
        val paths = focus.files.toSet()
        return codeOverview(
            snapshot.copy(files = snapshot.files.filter { it.path in paths }),
            selectedPaths().filter { it in paths },
            state.notes.filter { note -> note.paths.any { it in paths } },
            state.sources.filter { it.range.path in paths },
            summaries = null,
        )
    }
}
