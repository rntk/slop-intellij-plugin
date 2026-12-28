package dev.insight.diff

import dev.insight.model.ReviewFile
import dev.insight.prompts.Prompts
import dev.insight.review.ChatFocus
import dev.insight.review.chatFocusPrompt

/** The system prompt of the review chat over [files], opened on [focus] or, without one, about the whole change. */
internal fun diffChatPrompt(
    files: List<ReviewFile>,
    focus: ChatFocus?,
    prompts: Prompts,
): String = diffReviewPrompt(prompts) + diffFocusPrompt(files, focus, prompts)

/**
 * The pinned focus for a turn on [files]: each file's patch; empty without a focus. A patch is not split by line, so a
 * focus on part of a file pins the whole file's diff and says so.
 */
internal fun diffFocusPrompt(
    files: List<ReviewFile>,
    focus: ChatFocus?,
    prompts: Prompts,
): String {
    focus ?: return ""
    val byPath = files.associateBy { it.path }
    val whole =
        focus.lines?.takeIf { focus.files.isNotEmpty() }?.let {
            "\n\nThe file's diff covers the whole file; the focus is lines ${it.first}-${it.last} of it."
        }
    val evidence: (String, IntRange?) -> String? = { path, _ -> byPath[path]?.patch }
    return "\n\n" + chatFocusPrompt(focus, "change", DiffToolDefinitions.READ_FILES.name, prompts, evidence = evidence) + whole.orEmpty()
}
