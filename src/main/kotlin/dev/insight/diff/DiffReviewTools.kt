package dev.insight.diff

import dev.insight.agent.ChatTool
import dev.insight.agent.SourcePoint
import dev.insight.agent.SourceSide
import dev.insight.agent.ToolInputException
import dev.insight.agent.diffSideArg
import dev.insight.agent.intArg
import dev.insight.agent.objectTool
import dev.insight.agent.pathsArg
import dev.insight.agent.sourcePointTool
import dev.insight.agent.stringArg
import dev.insight.llm.JsonSchemas
import dev.insight.prompts.PromptTemplates
import dev.insight.review.ReviewContext
import dev.insight.review.ReviewSourceRange
import dev.insight.review.addNotesTool
import dev.insight.review.pathListSchema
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

fun diffReviewTools(context: DiffReviewContext): List<ChatTool> {
    fun pathList(max: Int) = pathListSchema(max, "File paths exactly as listed in the snapshot.")
    return listOf(
        sourcePointTool(diff = true, show = context::pointToCode),
        objectTool(
            "get_current_diff",
            "List the changed files under review (up to $DIFF_PAGE_SIZE per page), the user's selected files and existing canvas notes. " +
                "Selected paths and note excerpts may be omitted to fit the result limit; counts include omitted entries. " +
                "If next_offset is present, call again with it to get the next page.",
            JsonSchemas.obj(
                "offset" to
                    JsonSchemas.integer(
                        minimum = 0,
                        description = "Start of the page; use next_offset from the previous page.",
                    ),
                required = emptyList(),
                additionalProperties = false,
            ),
        ) {
            context.state(it.intArg("offset", 0))
        },
        objectTool(
            "read_diff_files",
            "Read the unified diffs of 1–$MAX_READ_PATHS files, including removed lines. Each patch line starts with its " +
                "number in the whole patch and \"|\"; first_line and last_line give the numbers on this page. " +
                "A long patch returns next_offset " +
                "(a character offset): call again with only that path and offset to continue. Files in not_read did not fit in this result; request them again.",
            JsonSchemas.obj(
                "paths" to pathList(MAX_READ_PATHS),
                "offset" to JsonSchemas.integer(minimum = 0, description = "Only with a single path: continue its patch from next_offset."),
                required = listOf("paths"),
                additionalProperties = false,
            ),
        ) {
            val paths = pathsArg(it["paths"], MAX_READ_PATHS)
            val offset = it.intArg("offset", 0)
            if (offset > 0 && paths.size > 1) throw ToolInputException("offset requires exactly one path")
            context.read(paths, offset)
        },
        objectTool(
            "find_diff_symbols",
            "Find current-source declarations in 1–10 included files. Returns exact selectors, kinds and lines for add_diff_notes. " +
                "Deleted, unavailable or edited-since-snapshot source cannot be resolved. Use next_offset to continue; query optionally filters names.",
            JsonSchemas.obj(
                "paths" to pathList(10),
                "query" to JsonSchemas.string(minLength = 1),
                "offset" to JsonSchemas.integer(minimum = 0),
                required = listOf("paths"),
                additionalProperties = false,
            ),
        ) {
            context.symbols(pathsArg(it["paths"], 10), if (it.has("query")) it.stringArg("query") else "", it.intArg("offset", 0))
        },
        objectTool(
            "show_diff_source",
            "Show a separate read-only source code block on the canvas for an included file. " +
                "Uses exact snapshot source with syntax highlighting and original line numbers, never model-authored code. " +
                "Lines are one-based and inclusive (maximum 200 lines / 20000 characters). side defaults to after; " +
                "use before for removed code. Repeating the same path, side and range reuses its card. Does not count as an explanatory note.",
            JsonSchemas.obj(
                "path" to JsonSchemas.string(minLength = 1),
                "start_line" to JsonSchemas.integer(minimum = 1),
                "end_line" to JsonSchemas.integer(minimum = 1),
                "side" to SourceSide.diffSchema(),
                required = listOf("path", "start_line", "end_line"),
                additionalProperties = false,
            ),
        ) {
            val lines = it.sourceLinesArg(200)
            context.showSource(ReviewSourceRange(it.stringArg("path"), lines.first, lines.last, it.diffSideArg()))
        },
        addNotesTool("add_diff_notes", "find_diff_symbols", "diffs", ::pathList, "paths in current source", context::addNotes),
    )
}

internal fun diffChatTools(context: DiffReviewContext): List<ChatTool> = diffReviewTools(context) + changeSummaryTools(context)

internal const val DIFF_PAGE_SIZE = 50
internal const val MAX_READ_PATHS = 10

internal fun diffReviewPrompt() =
    dev.insight.chat.visualCodeAssistantPrompt + "\n\n" + PromptTemplates.load("diff-review-system.md") + "\n\n" +
        dev.insight.agent.projectContextPrompt

/** The read-only tools a Charts search explores the diff with. */
internal val DIFF_CHART_SEARCH_TOOLS = setOf("get_current_diff", "read_diff_files")
