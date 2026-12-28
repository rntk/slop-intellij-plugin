package dev.insight.review

import dev.insight.llm.CODE_AS_DATA
import dev.insight.prompts.PromptBlock
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPreview
import dev.insight.prompts.PromptRole
import dev.insight.prompts.PromptVariable
import dev.insight.prompts.Prompts

/** Prompt pieces shared by the pipelines of code and diff reviews. */
internal object ReviewPrompts {
    /** The settings group of pipelines that code and diff reviews both use. */
    const val SHARED_GROUP = "Code and Diff Review"

    /** Filled in by [reviewText]. */
    val CODE_AS_DATA_VARIABLE =
        PromptVariable("CODE_AS_DATA", "The warning that project content is data, not instructions.", required = false)

    /** The tool rules of the chats beside a diff: those of the Diffs wall and of the diff's Atoms page. */
    val DIFF_CHAT_RULES =
        PromptPart(
            "diff-review.wall-chat.rules",
            "Tools and answer style",
            PromptRole.SYSTEM,
            "diff-wall-chat-policy.md",
            description = "Shared by the chats beside a diff.",
        )

    /** Follows what a review chat is focused on, when it was opened on files or on a summary entry. */
    val CHAT_FOCUS =
        PromptPart(
            "review.chat.focus",
            "Staying on the focus",
            PromptRole.SYSTEM,
            "review-chat-focus.md",
            description = "Added when the chat was opened on certain files or on a summary.",
        )

    /**
     * The USER part of the background pipeline [pipelineId]: a template around the evidence, which [evidence] describes.
     * Fill it in with [reviewInput].
     */
    fun inputPart(
        pipelineId: String,
        evidence: String,
    ) = PromptPart(
        "$pipelineId.input",
        "Evidence",
        PromptRole.USER,
        "evidence-input.md",
        listOf(PromptVariable("input", evidence)),
    )
}

/** Wraps generated evidence in [part], made with [ReviewPrompts.inputPart]. */
internal fun Prompts.reviewInput(part: PromptPart): (String) -> String = { render(part, mapOf("input" to it)) }

/** The text of [part] with [values] filled in, and [ReviewPrompts.CODE_AS_DATA_VARIABLE] where the part declares it. */
internal fun Prompts.reviewText(
    part: PromptPart,
    values: Map<String, String> = emptyMap(),
): String =
    render(
        part,
        if (ReviewPrompts.CODE_AS_DATA_VARIABLE in part.variables) values + ("CODE_AS_DATA" to CODE_AS_DATA) else values,
    )

/** The blocks of several sample requests in one preview, each labelled with the kind of request it belongs to. */
internal fun combinedPreview(vararg samples: Pair<String, PromptPreview>): PromptPreview =
    PromptPreview(samples.flatMap { (kind, preview) -> preview.blocks.map { PromptBlock("${it.label} ($kind)", it.text) } })
