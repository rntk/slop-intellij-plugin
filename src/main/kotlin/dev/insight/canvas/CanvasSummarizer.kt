package dev.insight.canvas

import com.intellij.openapi.progress.ProcessCanceledException
import dev.insight.agent.ChatTool
import dev.insight.agent.ProjectToolDefinitions
import dev.insight.agent.ToolChatRunner
import dev.insight.agent.applyTo
import dev.insight.agent.describeChatFailure
import dev.insight.llm.CODE_AS_DATA
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.llm.CompletionRequest
import dev.insight.llm.FinishReason
import dev.insight.llm.LlmMessage
import dev.insight.prompts.Prompts
import kotlinx.coroutines.CancellationException

/**
 * What a card's summary is written from: a [kind] of card naming [name] (a symbol of [symbolKind] in [container], or
 * null for a selection) at 0-based document line [firstLine] of [path], with its [text]. [language] is the file's
 * language when known; [chain] is how the developer reached the code (see [canvasReadingPath]), or empty.
 */
data class CanvasSummaryInput(
    val kind: CardKind,
    val name: String?,
    val path: String,
    val firstLine: Int,
    val text: String,
    val symbolKind: String? = null,
    val container: String? = null,
    val language: String? = null,
    val chain: String = "",
) {
    val lastLine: Int get() = firstLine + text.count { it == '\n' }

    companion object {
        /** The input for [card], with [chain] its root-first chain (see [CanvasSessionModel.chain]). */
        fun of(
            card: CanvasCard,
            rootPath: String,
            chain: List<CanvasCard>,
            language: String? = null,
        ) = CanvasSummaryInput(
            if (card.wholeFile) CardKind.SYMBOL else card.kind,
            card.title,
            card.filePath,
            card.firstLine,
            card.text,
            if (card.wholeFile) "FILE" else card.symbol?.kind,
            if (card.wholeFile) null else card.symbol?.container,
            language,
            canvasReadingPath(rootPath, chain),
        )
    }
}

/**
 * How the developer reached the last card of [chain] (root-first) from the file they opened, [rootPath]: one numbered
 * step per card, each saying where in the previous step's code it was opened and, when that code is at hand, quoting
 * the line. Empty when the card was opened at its own declaration in the opened file, since the path then says nothing.
 */
fun canvasReadingPath(
    rootPath: String,
    chain: List<CanvasCard>,
): String {
    // The root heads the steps as the file the developer opened.
    @Suppress("NAME_SHADOWING")
    val chain = chain.filter { it.kind != CardKind.ROOT }
    val current = chain.lastOrNull() ?: return ""
    if (chain.size == 1 && openedInside(current, rootPath)) return ""
    val steps =
        listOf("$rootPath, the file the developer opened") +
            chain.mapIndexed { index, card ->
                val parent = chain.getOrNull(index - 1)
                val parentPath = parent?.filePath ?: rootPath
                val what = if (index == chain.lastIndex) "this ${readingKind(card)}" else readingName(card)
                val how =
                    when {
                        card.kind == CardKind.SELECTION && !card.wholeFile -> "selected in the code of step ${index + 1}"
                        openedInside(card, parentPath) -> "opened at its declaration"
                        else ->
                            "opened from a reference at $parentPath:${card.anchor.line + 1}" +
                                parent?.let { shownLine(it.text, it.firstLine, card.anchor.line) }?.let { ": `$it`" }.orEmpty()
                    }
                "$what, $how"
            }
    return steps.withIndex().joinToString("\n") { (index, step) -> "${index + 1}. $step" }
}

/** Whether [card] was opened from within its own source in [parentPath], such as by clicking its declaration. */
private fun openedInside(
    card: CanvasCard,
    parentPath: String,
) = card.filePath == parentPath && card.anchor.line in card.firstLine..card.lastLine

/** `function`, `class`, `selection` or `file`. */
private fun readingKind(card: CanvasCard) =
    when {
        card.wholeFile -> "file"
        card.kind == CardKind.SELECTION || card.symbol == null -> "selection"
        else ->
            card.symbol.kind
                .lowercase()
                .ifEmpty { "symbol" }
    }

/** ``function `run` in App (src/App.kt:10-12)``, `selection (src/App.kt:11)` or `file src/App.kt`. */
private fun readingName(card: CanvasCard): String {
    val symbol = card.symbol
    return when {
        card.wholeFile -> "file ${card.filePath}"
        card.kind == CardKind.SELECTION || symbol == null -> "selection (${card.location})"
        else ->
            "${readingKind(card)} `${symbol.name}`" +
                symbol.container
                    .takeIf { it.isNotBlank() }
                    ?.let { " in $it" }
                    .orEmpty() +
                " (${card.location})"
    }
}

/** A summary could not be written; [message] is meant for the card. */
class CanvasSummaryException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Characters of a card's text sent for its summary; the rest is left out with a notice. */
const val CANVAS_SUMMARY_TEXT_LIMIT = 16_000

/**
 * The messages asking for [input]'s summary, with advice for [toolNames] the request actually offers.
 * [sourceOnly] leaves out the card context for declaration summaries.
 */
internal fun canvasSummaryMessages(
    input: CanvasSummaryInput,
    prompts: Prompts,
    toolNames: Set<String> = emptySet(),
    sourceOnly: Boolean = false,
): List<LlmMessage> {
    val (text, truncated) = boundCardText(input.text, CANVAS_SUMMARY_TEXT_LIMIT)
    val numbered = text.split('\n').withIndex().joinToString("\n") { (index, line) -> "${input.firstLine + index + 1}: $line" }
    val instruction =
        when (input.kind) {
            CardKind.ATTACHMENT -> prompts.render(CanvasSummaryPrompts.ATTACHMENT)
            CardKind.SELECTION -> prompts.render(CanvasSummaryPrompts.SELECTION)
            CardKind.SYMBOL, CardKind.ROOT ->
                prompts.render(CanvasSummaryPrompts.SYMBOL, mapOf("kind" to (input.symbolKind?.lowercase() ?: "symbol")))
        }
    val readFile = ProjectToolDefinitions.READ_FILE.name
    val context =
        if (sourceOnly) {
            ""
        } else {
            val contextTools = listOf(readFile, ProjectToolDefinitions.SEARCH_TEXT.name).filter { it in toolNames }
            val toolAdvice = if (contextTools.isEmpty()) "" else " Use ${contextTools.joinToString(" and ")} when more context is needed."
            prompts.render(CanvasSummaryPrompts.CONTEXT, mapOf("toolAdvice" to toolAdvice))
        }
    val system =
        prompts.render(
            CanvasSummaryPrompts.SYSTEM,
            mapOf(
                "instruction" to instruction,
                "context" to if (context.isBlank()) "" else "$context ",
                "CODE_AS_DATA" to CODE_AS_DATA,
            ),
        )
    val user =
        buildString {
            append("Kind: ${if (input.kind == CardKind.SELECTION) "selection" else input.symbolKind?.lowercase() ?: "symbol"}\n")
            input.name?.let { append("Name: $it\n") }
            input.container?.takeIf { it.isNotBlank() }?.let { append("Declared in: $it\n") }
            append("Location: ${input.path}:${input.firstLine + 1}-${input.lastLine + 1}\n")
            input.language?.let { append("Language: $it\n") }
            if (input.chain.isNotBlank()) {
                append(
                    "\nHow the developer reached this code (one path to it; it may have other callers):\n${input.chain}\n",
                )
            }
            append("\nCode:\n$numbered\n")
            if (truncated) {
                val next = if (!sourceOnly && readFile in toolNames) "; use $readFile to read more." else "."
                append("[The code continues beyond line ${input.firstLine + text.count { it == '\n' } + 1}$next]\n")
            }
        }
    return listOf(
        LlmMessage.system(system),
        LlmMessage.user(prompts.render(CanvasSummaryPrompts.INPUT, mapOf("input" to user))),
    )
}

/** Writes card summaries with an injected completion port; no IDE or UI dependencies. */
class CanvasSummarizer(
    private val complete: CompletionFn,
    private val prompts: Prompts,
    private val maxTokens: Int? = 4_800,
    private val tools: List<ChatTool> = emptyList(),
    private val maxContextChars: Int = 64_000,
) {
    /**
     * The summary of [input], trimmed. [onProgress] reports what is being summarized. Cancellation propagates; any other
     * failure, an empty answer or a cut-off one becomes a [CanvasSummaryException].
     */
    suspend fun summarize(
        input: CanvasSummaryInput,
        onProgress: (String) -> Unit = {},
    ): String = summarize(input, sourceOnly = false, onProgress)

    internal suspend fun summarizeDeclaration(
        input: CanvasSummaryInput,
        onProgress: (String) -> Unit,
    ): String = summarize(input, sourceOnly = true, onProgress)

    private suspend fun summarize(
        input: CanvasSummaryInput,
        sourceOnly: Boolean,
        onProgress: (String) -> Unit,
    ): String {
        if (input.text.isBlank()) throw CanvasSummaryException("There is no code to summarize.")
        onProgress("Summarizing ${input.name ?: "selection"}…")
        val completion =
            try {
                val offered = if (sourceOnly) emptyList() else prompts.tools(CanvasSummaryPrompts.CARD_PIPELINE).applyTo(tools)
                val messages = canvasSummaryMessages(input, prompts, offered.mapTo(HashSet()) { it.definition.name }, sourceOnly)
                if (offered.isEmpty()) {
                    complete(CompletionRequest(messages, temperature = 0.2, maxTokens = maxTokens))
                } else {
                    val result =
                        ToolChatRunner(
                            { complete(it.copy(temperature = 0.2, maxTokens = maxTokens)) },
                            offered,
                            maxToolRounds = 8,
                            maxContextChars = maxContextChars,
                        ).run(messages) { onProgress("Reading context: ${it.name}…") }
                    Completion(result.reply, finishReason = result.finishReason)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProcessCanceledException) {
                throw e
            } catch (e: Exception) {
                throw CanvasSummaryException("The summary failed: ${describeChatFailure(e)}", e)
            }
        val text = completion.content.trim()
        if (completion.finishReason == FinishReason.TRUNCATED) throw CanvasSummaryException("The summary was cut off; try again.")
        if (completion.finishReason ==
            FinishReason.CONTENT_FILTER
        ) {
            throw CanvasSummaryException("The model declined to summarize this code.")
        }
        if (text.isEmpty()) throw CanvasSummaryException("The model returned an empty summary.")
        return text
    }
}
