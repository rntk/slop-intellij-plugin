package dev.insight.codereview

import dev.insight.agent.ChatTool
import dev.insight.agent.sourcePointDefinition
import dev.insight.llm.JsonSchemas
import dev.insight.llm.LlmTool
import dev.insight.review.ReviewNote
import dev.insight.review.addNotesTool
import dev.insight.review.pathListSchema

/** The definitions of the snapshot tools, for declaring them without a review. */
internal object CodeToolDefinitions {
    private val directory = "directory" to JsonSchemas.string(description = "Project-relative folder in scope. Omit for the whole scope.")
    private val glob =
        "glob" to
            JsonSchemas.string(
                description =
                    "File-name pattern such as *.kt or *Test.java; a pattern with / matches the project-relative " +
                        "path, such as src/**/*.kt.",
            )
    val offset =
        "offset" to JsonSchemas.integer(minimum = 0, description = "Start of the page; use next_offset from the previous page.")

    val LIST_FILES =
        LlmTool(
            "list_code_files",
            "List the files in the review's scope (up to $CODE_FILES_PAGE per page) with their line counts and, for large " +
                "files, how many parts they are summarized in. If next_offset is present, call again with it.",
            JsonSchemas.obj(directory, glob, offset, required = emptyList(), additionalProperties = false),
        )

    val READ_CODE =
        LlmTool(
            READ_CODE_TOOL,
            "Read numbered lines of 1–$CODE_READ_RANGES files in scope, up to $CODE_READ_LINES lines per range. " +
                "A range that was cut returns next_start_line: call again from there to continue. Ranges in not_read did not fit in this result; request them again.",
            JsonSchemas.obj(
                "ranges" to
                    JsonSchemas.array(
                        JsonSchemas.obj(
                            "path" to JsonSchemas.string(minLength = 1, description = "Project-relative file path in scope."),
                            "start_line" to JsonSchemas.integer(minimum = 1, description = "First line, one-based (default 1)."),
                            "end_line" to
                                JsonSchemas.integer(
                                    minimum = 1,
                                    description = "Last line, inclusive. Omit to read up to $CODE_READ_LINES lines.",
                                ),
                            required = listOf("path"),
                            additionalProperties = false,
                        ),
                        minItems = 1,
                        maxItems = CODE_READ_RANGES,
                    ),
                additionalProperties = false,
            ),
        )

    val SEARCH_CODE =
        LlmTool(
            "search_code",
            "Search the files in scope line by line, like grep. Plain queries match case-insensitively; with regex: true " +
                "the query is a Java regular expression (add (?i) to ignore case). Returns up to $CODE_SEARCH_PAGE " +
                "matching lines per page " +
                "with path, line and text (long lines are clipped). If next_offset is present, call again with it.",
            JsonSchemas.obj(
                "query" to
                    JsonSchemas.string(
                        minLength = 1,
                        description = "Text to find, or a Java regular expression when regex is true.",
                    ),
                "regex" to JsonSchemas.boolean(description = "Treat query as a regular expression (default false)."),
                directory,
                glob,
                offset,
                required = listOf("query"),
                additionalProperties = false,
            ),
        )

    val GET_SUMMARIES =
        LlmTool(
            "get_code_summaries",
            "Page through the summary tree written on /summaries: the whole scope, folders, " +
                "groups that split large folders, files, and the parts of large files by line range, each with " +
                "its summary where one exists. " +
                "Pass path (a folder or file) to read only its subtree. If next_offset is present, call again with it and the same path.",
            JsonSchemas.obj(
                "path" to
                    JsonSchemas.string(
                        minLength = 1,
                        description = "Project-relative folder or file whose subtree to read. Omit for the whole tree.",
                    ),
                offset,
                required = emptyList(),
                additionalProperties = false,
            ),
        )

    private fun pathList(max: Int) = pathListSchema(max, "Project-relative file paths in scope, as listed by list_code_files.")

    val FIND_SYMBOLS =
        LlmTool(
            "find_code_symbols",
            "Find declarations in 1–10 files in scope. Returns exact selectors, kinds and lines for add_code_notes. " +
                "Files edited since the snapshot cannot be resolved. Use next_offset to continue; query optionally filters names.",
            JsonSchemas.obj(
                "paths" to pathList(10),
                "query" to JsonSchemas.string(minLength = 1),
                offset,
                required = listOf("paths"),
                additionalProperties = false,
            ),
        )

    val SHOW_SOURCE =
        LlmTool(
            "show_code_source",
            "Show a separate read-only source code block on the canvas for a file in scope. Uses the exact snapshot " +
                "code with syntax highlighting and original line numbers, never model-authored code. Lines are one-based and inclusive " +
                "(maximum $CODE_SOURCE_LINES lines / $CODE_SOURCE_CHARS characters). Repeating the same path and range reuses its card. " +
                "Does not count as an explanatory note.",
            JsonSchemas.obj(
                "path" to JsonSchemas.string(minLength = 1),
                "start_line" to JsonSchemas.integer(minimum = 1),
                "end_line" to JsonSchemas.integer(minimum = 1),
                additionalProperties = false,
            ),
        )

    fun addNotes(add: suspend (List<ReviewNote>) -> String): ChatTool =
        addNotesTool("add_code_notes", "find_code_symbols", "code", ::pathList, "paths", add)

    val ADD_NOTES = addNotes { error("Declared without a review") }.definition

    /** Those of [codeReviewTools], in its order. */
    val REVIEW =
        listOf(sourcePointDefinition(), LIST_FILES, READ_CODE, SEARCH_CODE, FIND_SYMBOLS, SHOW_SOURCE, ADD_NOTES, GET_SUMMARIES)

    /** Those of [codeWallChatTools], in its order. */
    val WALL_CHAT = listOf(sourcePointDefinition(), LIST_FILES, READ_CODE, SEARCH_CODE, GET_SUMMARIES)

    /** Those a Charts search explores the scope with, in the order of [codeReviewTools]. */
    val CHART_SEARCH = listOf(LIST_FILES, READ_CODE, SEARCH_CODE)
}
