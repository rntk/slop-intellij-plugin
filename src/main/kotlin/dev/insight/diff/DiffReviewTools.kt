package dev.insight.diff

import dev.insight.agent.ChatTool
import dev.insight.agent.PROJECT_CONTEXT
import dev.insight.agent.SourcePoint
import dev.insight.agent.SourceSide
import dev.insight.agent.ToolInputException
import dev.insight.agent.diffSideArg
import dev.insight.agent.intArg
import dev.insight.agent.objectTool
import dev.insight.agent.pathsArg
import dev.insight.agent.sourcePointTool
import dev.insight.agent.stringArg
import dev.insight.chat.ChatPrompts
import dev.insight.prompts.Prompts
import dev.insight.review.ReviewContext
import dev.insight.review.ReviewSourceRange
import dev.insight.review.addNotesTool
import dev.insight.review.sourceLinesArg

/** One reply's view of a tab. The captured revision is checked by the context, never echoed by the model. */
interface DiffReviewContext : ReviewContext {
    suspend fun pointToCode(point: SourcePoint): String = throw ToolInputException("Source locations are unavailable")

    /** One size-bounded page; [patchBudget] inlines whole patches that also fit the serialized result. */
    suspend fun state(
        offset: Int,
        patchBudget: Int = 0,
    ): String

    suspend fun read(
        paths: List<String>,
        offset: Int,
    ): String

    suspend fun symbols(
        paths: List<String>,
        query: String,
        offset: Int,
    ): String = throw ToolInputException("Symbol discovery is unavailable")

    suspend fun summaries(offset: Int): String = throw ToolInputException("Change summaries are unavailable")

    /** One page of the snapshot patch rows matching [search]; see [diffSearchResult]. */
    suspend fun searchDiffs(search: DiffSearch): String = throw ToolInputException("Diff search is unavailable")

    /** Lines of a changed file's [side] snapshot source; see [diffSourceResult]. */
    suspend fun readSource(
        path: String,
        side: SourceSide,
        start: Int,
        end: Int?,
    ): String = throw ToolInputException("Snapshot source is unavailable")
}

fun diffReviewTools(context: DiffReviewContext): List<ChatTool> =
    listOf(
        sourcePointTool(diff = true, show = context::pointToCode),
        objectTool(DiffToolDefinitions.GET_CURRENT_DIFF) {
            context.state(it.intArg("offset", 0))
        },
        objectTool(DiffToolDefinitions.READ_FILES) {
            val paths = pathsArg(it["paths"], MAX_READ_PATHS)
            val offset = it.intArg("offset", 0)
            if (offset > 0 && paths.size > 1) throw ToolInputException("offset requires exactly one path")
            context.read(paths, offset)
        },
        objectTool(DiffToolDefinitions.FIND_SYMBOLS) {
            context.symbols(pathsArg(it["paths"], 10), if (it.has("query")) it.stringArg("query") else "", it.intArg("offset", 0))
        },
        objectTool(DiffToolDefinitions.SHOW_SOURCE) {
            val lines = it.sourceLinesArg(200)
            context.showSource(ReviewSourceRange(it.stringArg("path"), lines.first, lines.last, it.diffSideArg()))
        },
        addNotesTool(DiffToolDefinitions.ADD_NOTES, context::addNotes),
    )

internal fun diffChatTools(context: DiffReviewContext): List<ChatTool> = diffReviewTools(context) + changeSummaryTools(context)

internal const val DIFF_PAGE_SIZE = 50
internal const val MAX_READ_PATHS = 10

/** The fixed text of the review chat's system prompt; [diffFocusPrompt] follows it. */
internal fun diffReviewPrompt(prompts: Prompts): String =
    listOf(ChatPrompts.VISUAL_ASSISTANT, DiffChatPrompts.REVIEW_SYSTEM, PROJECT_CONTEXT).joinToString("\n\n") { prompts.text(it) }

/** The read-only tools a Charts search explores the diff with. */
internal val DIFF_CHART_SEARCH_TOOLS = DiffToolDefinitions.CHART_SEARCH.map { it.name }.toSet()
