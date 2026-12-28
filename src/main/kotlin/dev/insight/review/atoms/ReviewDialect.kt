package dev.insight.review.atoms

import dev.insight.model.PatchSource
import dev.insight.model.ReviewSource

/**
 * The shared dialect of a diff or source-code review across atom summarization, merging, caching, and chat.
 */
enum class ReviewDialect(
    val scopeLabel: String,
    val rowNoun: String,
    val sourceNoun: String,
    val sourceHeading: String,
    val emptySourceText: String,
    val readTool: String,
    val partLabelKey: String,
) {
    DIFF(
        scopeLabel = "comparison",
        rowNoun = "patch line numbers",
        sourceNoun = "diff",
        sourceHeading = "Diff of",
        emptySourceText = "(no textual changes)",
        readTool = "read_diff_files",
        partLabelKey = "section",
    ) {
        override fun readOn(
            path: String,
            line: Int,
            offset: Int,
        ): String = "read it with $readTool (path $path${if (offset > 0) ", offset $offset" else ""})."
    },
    CODE(
        scopeLabel = "review scope",
        rowNoun = "line numbers",
        sourceNoun = "source",
        sourceHeading = "Source of",
        emptySourceText = "(empty file)",
        readTool = "read_code",
        partLabelKey = "name",
    ) {
        override fun readOn(
            path: String,
            line: Int,
            offset: Int,
        ): String = "read it with $readTool (path $path, start_line $line)."
    }, ;

    /** Instruction telling the chat model how to read further in [path] starting at [line] / [offset]. */
    abstract fun readOn(
        path: String,
        line: Int,
        offset: Int,
    ): String
}

/** The dialect of this atom kind: [ReviewDialect.DIFF] for hunks, [ReviewDialect.CODE] otherwise. */
val AtomKind.dialect: ReviewDialect get() = if (this == AtomKind.HUNK) ReviewDialect.DIFF else ReviewDialect.CODE

/** The dialect of this atom. */
val ReviewAtom.dialect: ReviewDialect get() = kind.dialect

/** The dialect of this atom unit. */
val AtomUnit.dialect: ReviewDialect get() = kind.dialect

/** The dialect of this review source: [ReviewDialect.DIFF] for a [PatchSource], [ReviewDialect.CODE] otherwise. */
val ReviewSource.dialect: ReviewDialect get() = if (this is PatchSource) ReviewDialect.DIFF else ReviewDialect.CODE
