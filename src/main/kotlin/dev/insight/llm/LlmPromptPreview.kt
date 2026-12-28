package dev.insight.llm

import dev.insight.prompts.PromptBlock
import dev.insight.prompts.PromptPreview

/** The preview of an LLM pipeline: one block per message, labelled with its role. */
fun List<LlmMessage>.toPromptPreview(): PromptPreview =
    PromptPreview(
        map {
            PromptBlock(
                it.role.name
                    .lowercase()
                    .replaceFirstChar(Char::uppercase),
                it.content,
            )
        },
    )
