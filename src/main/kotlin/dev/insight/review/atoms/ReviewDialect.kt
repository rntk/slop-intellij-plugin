package dev.insight.review.atoms

import dev.insight.agent.projectContextPrompt
import dev.insight.llm.CODE_AS_DATA
import dev.insight.prompts.PromptTemplates
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource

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
    private val summaryPromptTemplate: String,
) {
    DIFF(
        scopeLabel = "comparison",
        rowNoun = "patch line numbers",
        sourceNoun = "diff",
        sourceHeading = "Diff of",
        emptySourceText = "(no textual changes)",
        readTool = "read_diff_files",
        partLabelKey = "section",
        summaryPromptTemplate = "atom-summary-diff-system.md",
    ) {
        override fun chatPolicyPrompt(): String = PromptTemplates.load("diff-wall-chat-policy.md")

        override fun readOn(
            path: String,
            line: Int,
            offset: Int,
        ): String = "read it with $readTool (path $path${if (offset > 0) ", offset $offset" else ""})."

        override fun mergeQuestion(ref: String): String =
            "Are the two neighbouring diff hunks in the pair with ref `$ref` in `pairs` part of one logical change that one short " +
                "summary should cover together? Answer no when they are separate changes that each deserve their own sentence."
    },
    CODE(
        scopeLabel = "review scope",
        rowNoun = "line numbers",
        sourceNoun = "source",
        sourceHeading = "Source of",
        emptySourceText = "(empty file)",
        readTool = "read_code",
        partLabelKey = "name",
        summaryPromptTemplate = "atom-summary-code-system.md",
    ) {
        override fun chatPolicyPrompt(): String = PromptTemplates.load("atoms-chat-code-policy.md") + "\n\n" + projectContextPrompt

        override fun readOn(
            path: String,
            line: Int,
            offset: Int,
        ): String = "read it with $readTool (path $path, start_line $line)."

        override fun mergeQuestion(ref: String): String =
            "Are the two neighbouring pieces of code in the pair with ref `$ref` in `pairs` so tightly connected that one short " +
                "summary should cover both, such as a helper used only by its neighbour or overloads of one operation? Answer no " +
                "when they do separate things that each deserve their own sentence."
    }, ;

    /** System prompt for summarizing atom units of this dialect. */
    val summarySystemPrompt: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        PromptTemplates.load(summaryPromptTemplate) + "\n\n" + CODE_AS_DATA
    }

    /** Policy prompt appended to an Atoms chat for this dialect. */
    abstract fun chatPolicyPrompt(): String

    /** Instruction telling the chat model how to read further in [path] starting at [line] / [offset]. */
    abstract fun readOn(
        path: String,
        line: Int,
        offset: Int,
    ): String

    /** Decision question asking whether the pair identified by [ref] should be merged into one unit. */
    abstract fun mergeQuestion(ref: String): String
}

/** The dialect of this atom kind: [ReviewDialect.DIFF] for hunks, [ReviewDialect.CODE] otherwise. */
val AtomKind.dialect: ReviewDialect get() = if (this == AtomKind.HUNK) ReviewDialect.DIFF else ReviewDialect.CODE

/** The dialect of this atom. */
val ReviewAtom.dialect: ReviewDialect get() = kind.dialect

/** The dialect of this atom unit. */
val AtomUnit.dialect: ReviewDialect get() = kind.dialect

/** The dialect of this review source: [ReviewDialect.DIFF] for a [PatchSource], [ReviewDialect.CODE] otherwise. */
val ReviewSource.dialect: ReviewDialect get() = if (this is PatchSource) ReviewDialect.DIFF else ReviewDialect.CODE
