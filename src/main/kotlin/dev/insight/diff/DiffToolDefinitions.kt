package dev.insight.diff

import dev.insight.agent.SourceSide
import dev.insight.agent.sourcePointDefinition
import dev.insight.llm.JsonSchemas
import dev.insight.llm.LlmTool
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.addNotesDefinition
import dev.insight.review.pathListSchema

/** The definitions of the snapshot tools, for declaring them without a review. */
internal object DiffToolDefinitions {
    val GET_CURRENT_DIFF =
        LlmTool(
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
        )

    val READ_FILES =
        LlmTool(
            "read_diff_files",
            "Read the unified diffs of 1–$MAX_READ_PATHS files, including removed lines. Each patch line starts with its " +
                "number in the whole patch and \"|\"; first_line and last_line give the numbers on this page. " +
                "A long patch returns next_offset " +
                "(a character offset): call again with only that path and offset to continue. Files in not_read did not fit in this result; request them again.",
            JsonSchemas.obj(
                "paths" to snapshotPaths(MAX_READ_PATHS),
                "offset" to JsonSchemas.integer(minimum = 0, description = "Only with a single path: continue its patch from next_offset."),
                required = listOf("paths"),
                additionalProperties = false,
            ),
        )

    val SEARCH =
        LlmTool(
            "search_diff",
            "Search the patches of the changed files line by line, like grep over the diff. Plain queries match " +
                "case-insensitively; with regex: true the query is a Java regular expression (add (?i) to " +
                "ignore case). Markers and hunk " +
                "headers are not searched. Each match gives its patch line (as read_diff_files numbers it), " +
                "its kind and its before/after " +
                "line. Returns up to $SEARCH_PAGE matches per page; if next_offset is present, call again with it.",
            JsonSchemas.obj(
                "query" to
                    JsonSchemas.string(
                        minLength = 1,
                        description = "Text to find, or a Java regular expression when regex is true.",
                    ),
                "regex" to JsonSchemas.boolean(description = "Treat query as a regular expression (default false)."),
                "paths" to
                    pathListSchema(
                        MAX_READ_PATHS,
                        "Only these changed files, exactly as listed in the snapshot. Omit to search every changed file.",
                    ),
                "lines" to
                    JsonSchemas.enum(
                        DiffSearchLines.entries.map { it.label },
                        description = "any (default): added, removed and context lines; changed: added and removed; added; removed.",
                    ),
                "offset" to JsonSchemas.integer(minimum = 0, description = "First match of the page; use next_offset."),
                required = listOf("query"),
                additionalProperties = false,
            ),
        )

    val READ_SOURCE =
        LlmTool(
            "read_diff_source",
            "Read numbered lines of a changed file's snapshot source, beyond the context lines of its diff. " +
                "side after (default) is the new version, before the old one. Lines are one-based and " +
                "inclusive; without end_line up to " +
                "$SOURCE_LINES lines are returned. If next_start_line is present, call again from it to continue.",
            JsonSchemas.obj(
                "path" to JsonSchemas.string(minLength = 1, description = "A changed file, exactly as listed in the snapshot."),
                "side" to SourceSide.diffSchema(),
                "start_line" to JsonSchemas.integer(minimum = 1, description = "First line; 1 by default."),
                "end_line" to JsonSchemas.integer(minimum = 1, description = "Last line, inclusive."),
                required = listOf("path"),
                additionalProperties = false,
            ),
        )

    val GET_SUMMARIES =
        LlmTool(
            "get_change_summaries",
            "Page through the summary tree of the change, written on /summaries: the root, " +
                "folders, groups that split folders with more than ${ReviewSummaryTree.MAX_CHILDREN} entries, and files, " +
                "each with its summary where one exists. If next_offset is present, call again with it.",
            JsonSchemas.obj(
                "offset" to JsonSchemas.integer(minimum = 0, description = "First node of the page; use next_offset."),
                required = emptyList(),
                additionalProperties = false,
            ),
        )

    val FIND_SYMBOLS =
        LlmTool(
            "find_diff_symbols",
            "Find current-source declarations in 1–10 included files. Returns exact selectors, kinds and lines for add_diff_notes. " +
                "Deleted, unavailable or edited-since-snapshot source cannot be resolved. Use next_offset to continue; query optionally filters names.",
            JsonSchemas.obj(
                "paths" to snapshotPaths(10),
                "query" to JsonSchemas.string(minLength = 1),
                "offset" to JsonSchemas.integer(minimum = 0),
                required = listOf("paths"),
                additionalProperties = false,
            ),
        )

    val SHOW_SOURCE =
        LlmTool(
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
        )

    val ADD_NOTES = addNotesDefinition("add_diff_notes", FIND_SYMBOLS.name, "diffs", ::snapshotPaths, "paths in current source")

    /** Those of [diffChatTools], in its order. */
    val REVIEW_CHAT =
        listOf(sourcePointDefinition(diff = true), GET_CURRENT_DIFF, READ_FILES, FIND_SYMBOLS, SHOW_SOURCE, ADD_NOTES, GET_SUMMARIES)

    /** Those of [wallChatTools], in its order. */
    val WALL_CHAT = listOf(sourcePointDefinition(diff = true), GET_CURRENT_DIFF, READ_FILES, SEARCH, READ_SOURCE, GET_SUMMARIES)

    /** Those a Charts search explores the diff with, in the order of [diffReviewTools]. */
    val CHART_SEARCH = listOf(GET_CURRENT_DIFF, READ_FILES)

    private fun snapshotPaths(max: Int) = pathListSchema(max, "File paths exactly as listed in the snapshot.")
}
